package net.balancinglight.voxelr.core.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.pipeline.LightDataStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

//
public final class VoxelWorld {

    private final SparseVoxelGrid grid = new SparseVoxelGrid();

    private final Queue<BlockDiff> pendingDiffs = new ArrayDeque<>(16384);


    private final ExecutorService chunkLoadExecutor;
    private final ChunkRequestManager chunkRequestManager;
    private final Set<Long> loadingChunks = ConcurrentHashMap.newKeySet();
    private final Set<Long> waterColumns = ConcurrentHashMap.newKeySet();
    // Columns whose baked tint may still reflect a neighbouring chunk that was
    // not resident when the column was baked (the biome-blend fallback clamps
    // to the chunk edge then). A column leaves provisionalTintColumns once it
    // has been re-baked with all 8 neighbours present; tintRebakeQueue holds the
    // columns waiting for that re-bake (drained on the render thread).
    private final Set<Long> provisionalTintColumns = ConcurrentHashMap.newKeySet();
    private final Set<Long> tintRebakeQueue = ConcurrentHashMap.newKeySet();

    // Per-column captured biome data, read from the LevelChunk at ingest. This
    // is the *only* biome source the tint bake uses. Reading neighbours from
    // the vanilla client chunk cache was a race: VoxelR ingests server chunks
    // the client cache does not yet hold, and the client cache can gain a
    // neighbour later with no ingest event to trigger a re-bake, so columns
    // baked early kept a wrong (clamped) blend forever. Capturing the biome
    // ourselves makes the result independent of arrival order.
    private final Map<Long, BiomeSnapshot> biomeSnapshots = new ConcurrentHashMap<>();

    /** One column's captured tint inputs: the surface biome of each 4x4-block
     *  cell (index {@code qz*4+qx}) and the per-block surface height. */
    private static final class BiomeSnapshot {
        final Holder<Biome>[] cells;  // 16
        final short[] surfaceY;       // 256, index lz*16+lx
        BiomeSnapshot(Holder<Biome>[] cells, short[] surfaceY) {
            this.cells = cells;
            this.surfaceY = surfaceY;
        }
    }

    // Per-voxel light data (GPU-backed; extraction is queued here and flushed
    // on the render thread via flushLightComputation).
    private final LightDataStore lightDataStore = new LightDataStore();
    // CPU offset table from BlockShapeData (indexed by block state id):
    // -1 = full-cube/opaque (blocks sky), >= 0 = partial AABB, < -1 = cross.
    private volatile int[] cpuOffsets;
    // CPU emission table from BlockShapeData (indexed by block state id):
    // low nibble = emission level 0..15 (0 = not a source).
    private volatile byte[] cpuEmission;
    // Data-only API source of nearby emissive blocks (SSBO binding 19). The
    // core never shades with it; packs may trace lights from it.
    private final LightSourceStore lightSourceStore = new LightSourceStore();
    // Client-side sky/block layer reads (multiplayer only): in singleplayer
    // every column is lit from the server capture (see below), so this path
    // only runs when the requester is inactive and the client's own light
    // storage is the only source available.
    private final Set<Long> pendingLightSections = ConcurrentHashMap.newKeySet();
    // Edited sections keep re-extracting briefly (multiplayer path) so
    // late-arriving vanilla light updates converge.
    private final Map<Long, Integer> lightEditRetry = new HashMap<>();

    // Server-side light capture: chunks are loaded from the server (via the
    // chunk requester beyond sim distance, and via ingestChunk for vanilla
    // loads), whose light engine holds complete light for every loaded column.
    // Snapshots are taken on the server thread (where the light engine is safe
    // to read) and applied on the render thread, so in singleplayer light is
    // 100% server-side and matches vanilla exactly at every distance.
    private final java.util.concurrent.ConcurrentLinkedQueue<ServerLightSnapshot> lightSnapshotQueue =
        new java.util.concurrent.ConcurrentLinkedQueue<>();
    // Columns queued for a server re-capture (block edits). Each edit arms a
    // batch keyed by the edited column; the batch captures the 3x3 column
    // neighborhood in ONE server task (the server drains its task queue at
    // tick rate, so per-column tasks would backlog by seconds). Retried a
    // few times with spacing so the server's light recompute lands. Render
    // thread only.
    private final Map<Long, Long> pendingServerColumns = new HashMap<>();
    private final Map<Long, Integer> pendingServerColumnAttempts = new HashMap<>();
    private static final int EDIT_CAPTURE_BATCH_RETRIES = 4;
    private static final long EDIT_CAPTURE_BATCH_DELAY_NANOS = 800_000_000L;
    // Per-column request cooldown: coalesces duplicate load/retry captures so
    // the server task queue never backs up behind a flood of requests.
    private final ConcurrentHashMap<Long, Long> lastRequestNanos = new ConcurrentHashMap<>();
    private static final long REQUEST_COOLDOWN_NANOS = 500_000_000L;
    // Columns whose initial server capture yielded nothing (the light engine
    // raced the chunk load, or the column was not fully lit yet). Re-requested
    // each frame until light arrives or attempts are exhausted. Safe from both
    // the server and render threads.
    private final ConcurrentHashMap<Long, Integer> captureRetries = new ConcurrentHashMap<>();
    private static final int SERVER_CAPTURE_RETRIES = 40;
    private static final int CAPTURE_RETRY_LIMIT = 10;
    // Drain cap: must comfortably exceed snapshot production (up to 128
    // chunks/tick x 24 sections = ~3k/frame worst case) or the queue backlogs
    // and far chunks never get light. Per-section apply is ~1us — cheap.
    private static final int MAX_LIGHT_SNAPSHOTS_PER_FRAME = 4096;

    private static final int MAX_LIGHT_EXTRACTIONS_PER_FRAME = 24;
    private static final int LIGHT_EDIT_RETRY_FRAMES = 20;
    private static final long EDIT_DEDUP_NANOS = 300_000_000L;
    // Edit-light diagnostics: records sections touched by recent block edits
    // so the snapshot-applier can report whether a re-capture actually changed
    // anything (and whether a snapshot ever arrived). Render-thread only.
    private static final long EDIT_DIAG_WINDOW_NANOS = 5_000_000_000L;
    private final Map<Long, Long> recentEditSections = new HashMap<>();
    private final Map<Long, int[]> recentEditPos = new HashMap<>();
    private final Map<Long, Boolean> recentEditDiagDone = new HashMap<>();

    // Temporary diagnostics for live light-update debugging (rate-limited).
    private static long lastDiagNanos = 0;

    private static boolean diagTick() {
        long n = System.nanoTime();
        if (n - lastDiagNanos < 1_000_000_000L) return false;
        lastDiagNanos = n;
        return true;
    }

    public VoxelWorld() {
        int threads = VoxelRConfig.get().diffWorkerThreads;
        if (threads <= 0) threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);

        this.chunkLoadExecutor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "VoxelR-chunk-load");
            t.setDaemon(true);
            return t;
        });

        this.chunkRequestManager = new ChunkRequestManager(this);
        VoxelRMod.LOGGER.debug("[VoxelR] VoxelWorld init — {} chunk-load thread(s).", threads);
    }

    private static final int MAX_PENDING_DIFFS = 262144;

    private final Map<Long, Long> lastDiffNanos = new HashMap<>();
    /** Last enqueued block-state id per position. Lets the dedup window tell a
     *  genuine second edit (break→place) from a duplicate fire of the same edit
     *  (setBlock + blockChanged both report the same new state). */
    private final Map<Long, Short> lastDiffIds = new HashMap<>();

    public void setLightTables(int[] offsets, byte[] emission) {
        this.cpuOffsets = offsets;
        this.cpuEmission = emission;
    }

    /** True when the integrated server is present (singleplayer): server light
     *  captures work, the client's own light storage is unused. */
    private static boolean isSingleplayer() {
        return Minecraft.getInstance().getSingleplayerServer() != null;
    }

    public void onBlockUpdate(int worldX, int worldY, int worldZ,
                               net.minecraft.world.level.block.state.BlockState newState) {
        short id = !newState.isAir() ? BlockStateToId.toId(newState) : 0;
        // ClientLevel.setBlock and LevelRenderer.blockChanged both fire for one
        // real edit — dedup within a short window.
        long posKey = BlockPos.asLong(worldX, worldY, worldZ);
        long now = System.nanoTime();
        synchronized (lastDiffNanos) {
            // Dedup ONLY an exact repeat (same position AND same resulting id)
            // inside the window. The previous time-only check swallowed real
            // second edits: a break→place or place→break within 300 ms was
            // dropped, leaving the CPU grid stuck at the intermediate state and
            // the renderer showing a ghost block.
            Long prevNanos = lastDiffNanos.get(posKey);
            Short prevId = lastDiffIds.get(posKey);
            if (prevNanos != null && prevId != null
                    && prevId.shortValue() == id
                    && now - prevNanos < EDIT_DEDUP_NANOS) {
                return;
            }
            // The maps are otherwise never pruned. Clearing loses dedup for one
            // window only; a duplicate enqueue applies the same id twice, which
            // is idempotent.
            if (lastDiffNanos.size() > 65536) {
                lastDiffNanos.clear();
                lastDiffIds.clear();
            }
            lastDiffNanos.put(posKey, now);
            lastDiffIds.put(posKey, id);
        }
        // Keep the data-only light-source list in sync with real block edits.
        // (Placed after the dedup so the duplicate setBlock/blockChanged event
        // for one edit does not copy the column list twice.)
        lightSourceStore.updateBlock(worldX, worldY, worldZ, newState);
        synchronized (pendingDiffs) {
            if (pendingDiffs.size() >= MAX_PENDING_DIFFS) {
                pendingDiffs.poll(); // drop oldest to prevent OOM
            }
            pendingDiffs.add(new BlockDiff(worldX, worldY, worldZ, id));
        }
        if (diagTick()) {
            VoxelRMod.LOGGER.info("[VoxelR][diag] blockDiff at ({},{},{}) id={} pendingDiffSize={}",
                worldX, worldY, worldZ, id, pendingDiffs.size());
        }
    }

    public int flushPendingDiffs() {
        int budget  = VoxelRConfig.get().maxDiffWritesPerFrame;
        int applied = 0;
        synchronized (pendingDiffs) {
            while (!pendingDiffs.isEmpty() && applied < budget) {
                BlockDiff d = pendingDiffs.poll();
                grid.setBlock(d.x, d.y, d.z, d.blockId);
                if (cpuOffsets != null) {
                    int bx = d.x >> 4;
                    int by = d.y >> 4;
                    int bz = d.z >> 4;
                    // Re-extract the 3x3x3 section neighborhood from the client
                    // light engine and keep it re-extracting briefly so
                    // late-arriving vanilla light updates converge. Edits are
                    // always near the player, so the client light engine holds
                    // the post-edit light — this is the same-thread "dirty
                    // section" flow, no server task round-trip involved. The
                    // server batch capture below stays as a convergence
                    // fallback for anything the client hasn't lit yet.
                    for (int ox = -1; ox <= 1; ox++) {
                        for (int oy = -1; oy <= 1; oy++) {
                            for (int oz = -1; oz <= 1; oz++) {
                                int kx = bx + ox, ky = by + oy, kz = bz + oz;
                                long key = SectionPos.asLong(kx, ky, kz);
                                pendingLightSections.add(key);
                                lightEditRetry.put(key, LIGHT_EDIT_RETRY_FRAMES);
                            }
                        }
                    }
                    // Re-capture the 3x3 column neighborhood from the server
                    // light engine — as one batched task per edit, retried a
                    // few times so the server's light recompute lands.
                    long center = ChunkPos.pack(bx, bz);
                    if (pendingServerColumns.putIfAbsent(center, 0L) == null) {
                        pendingServerColumnAttempts.put(center, 0);
                    }
                    // Track the edited section for the light-edit diagnostic
                    // (render-thread only; keyed like the light store).
                    long now = System.nanoTime();
                    long skey = LightSectionData.packKey(bx, by, bz);
                    recentEditSections.put(skey, now);
                    recentEditPos.put(skey, new int[] { d.x, d.y, d.z });
                    recentEditDiagDone.remove(skey);
                }
                applied++;
            }
        }
        if (applied > 0 && diagTick()) {
            VoxelRMod.LOGGER.info("[VoxelR][diag] diff flush applied={} pendingSections={}",
                applied, pendingLightSections.size());
        }
        return applied;
    }

    /**
     * Extracts light into the GPU store. Must run on the render thread.
     * Reads vanilla's own baked light layers where they exist (exact values,
     * same source Sodium uses); missing sections fall back to a per-column
     * heightmap for sky (so the whole render distance is lit, not just the
     * area vanilla baked) and uniform 0 for block light. Edited sections are
     * re-extracted over a short window to catch late vanilla updates.
     * Returns how many sections were extracted.
     */
    public int flushLightComputation(int budget) {
        if (activeLightOverride > 0) return 0;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return 0;
        if (cpuOffsets == null) return 0;
        if (budget <= 0) budget = MAX_LIGHT_EXTRACTIONS_PER_FRAME;

        int processed = 0;
        boolean singleplayer = isSingleplayer();

        // Re-request columns whose initial capture found no light yet.
        for (Long col : captureRetries.keySet()) {
            requestServerLight(Minecraft.getInstance().getSingleplayerServer(), level,
                (int) ((long) col >> 32), (int) (long) col);
        }

        // Pending server re-captures (block edits): each retry is ONE batched
        // server task covering the whole 3x3 neighborhood, spaced ~0.8s apart
        // so the server's light recompute for the edit lands before the final
        // snapshot. The server drains its task queue at tick rate, so
        // bursting per-column tasks would apply stale light seconds later.
        long now = System.nanoTime();
        for (java.util.Iterator<Map.Entry<Long, Long>> it = pendingServerColumns.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Long> e = it.next();
            long center = e.getKey();
            int attempts = pendingServerColumnAttempts.getOrDefault(center, 0);
            if (attempts < EDIT_CAPTURE_BATCH_RETRIES
                    && now - e.getValue() >= attempts * EDIT_CAPTURE_BATCH_DELAY_NANOS) {
                requestServerLightBatch(Minecraft.getInstance().getSingleplayerServer(), level,
                    (int) (center >> 32), (int) center);
                pendingServerColumnAttempts.put(center, attempts + 1);
                e.setValue(now);
            }
            if (attempts >= EDIT_CAPTURE_BATCH_RETRIES) {
                it.remove();
                pendingServerColumnAttempts.remove(center);
            }
        }

        // Apply server-side light snapshots captured from the server light
        // engine (byte-exact vanilla values, works beyond sim distance).
        int snapshotsApplied = 0;
        ServerLightSnapshot snap;
        while ((snap = lightSnapshotQueue.poll()) != null && snapshotsApplied < MAX_LIGHT_SNAPSHOTS_PER_FRAME) {
            snapshotsApplied++;
            LightSectionData ls = lightDataStore.getOrCreate(snap.sx, snap.sy, snap.sz);
            boolean changed = false;
            if (snap.skyNib != null) changed |= applyNibbleSnapshot(ls, true, snap.skyNib);
            if (snap.blockNib != null) changed |= applyNibbleSnapshot(ls, false, snap.blockNib);
            if (changed) lightDataStore.markDirty(ls);
            diagEditSnapshot(snap, ls, changed);
        }
        expireEditDiag();

        // Client-side layer reads for edited sections (all modes): edits are
        // near the player, so the client light engine already holds the
        // post-edit light — this is the same-thread dirty-section flow and
        // applies within a frame or two of the edit. Sections beyond the
        // client's coverage stay dark here; the server snapshot fill covers
        // everything else (loads, far edits).
        java.util.List<Long> batch = new java.util.ArrayList<>(budget);
        var iter = pendingLightSections.iterator();
        while (iter.hasNext() && batch.size() < budget) {
            batch.add(iter.next());
            iter.remove();
        }
        for (long key : batch) {
            extractSectionData(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), level);
            processed++;
            Integer retry = lightEditRetry.get(key);
            if (retry != null) {
                if (retry > 1) {
                    lightEditRetry.put(key, retry - 1);
                    pendingLightSections.add(key);
                } else {
                    lightEditRetry.remove(key);
                }
            }
        }

        // Singleplayer: light beyond edits is entirely server-captured (the
        // chunk requester captures while holding its ticket); the client's own
        // light storage has nothing for far chunks.
        if (singleplayer) return processed;

        if ((pendingLightSections.size() > 0 || lightSnapshotQueue.size() > 0 || pendingServerColumns.size() > 0
                || captureRetries.size() > 0) && diagTick()) {
            VoxelRMod.LOGGER.info("[VoxelR][diag] light work pending secs={} snapshotsQ={} appliedSnap={} captureCols={} retryCols={} processed={}",
                pendingLightSections.size(), lightSnapshotQueue.size(), snapshotsApplied, pendingServerColumns.size(), captureRetries.size(), processed);
        }
        return processed;
    }

    /**
     * Requests a server-side light snapshot for a whole column. Safe to call
     * from any thread (the chunk requester's worker threads included): the
     * actual capture is queued onto the server thread via {@code execute}.
     */
    public void requestServerLight(MinecraftServer server, ClientLevel clientLevel, int cx, int cz) {
        if (server == null || clientLevel == null) return;
        long key = ChunkPos.pack(cx, cz);
        long now = System.nanoTime();
        Long last = lastRequestNanos.putIfAbsent(key, now);
        if (last != null) {
            if (now - last < REQUEST_COOLDOWN_NANOS) return;
            lastRequestNanos.replace(key, last, now);
        }
        ServerLevel serverWorld = server.getLevel(clientLevel.dimension());
        if (serverWorld == null) return;
        server.execute(() -> {
            try {
                captureColumn(serverWorld, cx, cz);
            } catch (Exception e) {
                VoxelRMod.LOGGER.warn("[VoxelR] server light capture failed ({},{}): {}",
                    cx, cz, e.getMessage());
            }
        });
    }

    /**
     * Requests a server-side light snapshot for the 3x3 column neighborhood
     * around (ccx, ccz) in ONE server task. Used for block edits: one task per
     * retry keeps the server's task queue short, so the snapshot reaches the
     * render thread within a tick or two instead of queueing behind a backlog.
     */
    public void requestServerLightBatch(MinecraftServer server, ClientLevel clientLevel, int ccx, int ccz) {
        if (server == null || clientLevel == null) return;
        ServerLevel serverWorld = server.getLevel(clientLevel.dimension());
        if (serverWorld == null) return;
        server.execute(() -> {
            try {
                for (int ox = -1; ox <= 1; ox++) {
                    for (int oz = -1; oz <= 1; oz++) {
                        captureColumn(serverWorld, ccx + ox, ccz + oz);
                    }
                }
            } catch (Exception e) {
                VoxelRMod.LOGGER.warn("[VoxelR] server light batch capture failed ({}): {}",
                    ccx + "," + ccz, e.getMessage());
            }
        });
    }

    /**
     * Runs on the server thread. Reads the server light engine's baked sky and
     * block layers for every section of the column and snapshots the raw
     * nibbles (cloned — the server mutates its own arrays afterwards).
     * If the whole column has no light data yet (light engine still catching
     * up, or chunk data dropped), the column is re-armed so a later capture
     * attempt can fill it in.
     */
    private void captureColumn(ServerLevel serverWorld, int cx, int cz) {
        LevelLightEngine le = serverWorld.getChunkSource().getLightEngine();
        boolean hasSky = le.getLayerListener(LightLayer.SKY) instanceof LightEngine;
        boolean hasBlock = le.getLayerListener(LightLayer.BLOCK) instanceof LightEngine;
        int minSec = serverWorld.dimensionType().minY() >> 4;
        int maxSec = (serverWorld.dimensionType().minY() + serverWorld.dimensionType().height()) >> 4;
        int added = 0;
        for (int cy = minSec; cy < maxSec; cy++) {
            SectionPos sp = SectionPos.of(cx, cy, cz);
            byte[] sky = hasSky ? cloneLayer(le.getLayerListener(LightLayer.SKY).getDataLayerData(sp)) : null;
            byte[] block = hasBlock ? cloneLayer(le.getLayerListener(LightLayer.BLOCK).getDataLayerData(sp)) : null;
            if (sky == null && block == null) continue;
            lightSnapshotQueue.add(new ServerLightSnapshot(cx, cy, cz, sky, block));
            added++;
        }
        long col = ChunkPos.pack(cx, cz);
        if (added == 0) {
            int n = captureRetries.merge(col, 1, Integer::sum);
            if (n >= CAPTURE_RETRY_LIMIT) {
                captureRetries.remove(col);
                if (diagTick()) {
                    VoxelRMod.LOGGER.warn("[VoxelR] server light capture found nothing after {} tries at ({},{}) — this column may stay dark",
                        n, cx, cz);
                }
            }
        } else {
            captureRetries.remove(col);
        }
    }

    /**
     * Server-thread capture. Caller must keep the chunk ticket held (the light
     * data lives in the server light engine and dies with the chunk).
     */
    public void captureLightColumn(ServerLevel serverWorld, int cx, int cz) {
        captureColumn(serverWorld, cx, cz);
    }

    private static byte[] cloneLayer(DataLayer layer) {
        return layer == null ? null : layer.getData().clone();
    }

    private boolean applyNibbleSnapshot(LightSectionData ls, boolean sky, byte[] nib) {
        int[] uni = new int[1];
        if (LightSectionData.isUniform(nib, uni)) {
            return sky ? ls.setSkyUniform(uni[0]) : ls.setBlockUniform(uni[0]);
        }
        return sky ? ls.setSkyData(nib) : ls.setBlockData(nib);
    }

    /**
     * One-line diagnostic for a light snapshot that landed in a recently-edited
     * section: the captured nibble at the edited block vs what the store had
     * vs vanilla's own light value there, plus whether the apply changed
     * anything. Logged once per edited section. This tells us whether edit
     * re-captures read stale server light, read fresh light but the apply is
     * a no-op, or never arrive at all.
     */
    private void diagEditSnapshot(ServerLightSnapshot snap, LightSectionData ls, boolean changed) {
        if (!recentEditSections.containsKey(ls.key)) return;
        if (recentEditDiagDone.getOrDefault(ls.key, false)) return;
        int[] pos = recentEditPos.get(ls.key);
        if (pos == null) return;
        if (System.nanoTime() - recentEditSections.get(ls.key) > EDIT_DIAG_WINDOW_NANOS) return;
        recentEditDiagDone.put(ls.key, true);

        int lx = pos[0] & 15, ly = pos[1] & 15, lz = pos[2] & 15;
        int v = (ly << 8) | (lz << 4) | lx;
        int byteIdx = v >> 1, shift = (v & 1) * 4;
        int snapSky = snap.skyNib == null ? -1 : (snap.skyNib[byteIdx] >>> shift) & 0xF;
        int snapBlock = snap.blockNib == null ? -1 : (snap.blockNib[byteIdx] >>> shift) & 0xF;
        int storeSky = ls.hasSkyData() ? storeNibbleAt(ls.getSkyData(), byteIdx, shift) : ls.getSkyUniform();
        int storeBlock = ls.hasBlockData() ? storeNibbleAt(ls.getBlockData(), byteIdx, shift) : ls.getBlockUniform();
        ClientLevel level = Minecraft.getInstance().level;
        int vSky = -1, vBlock = -1;
        if (level != null) {
            vSky = layerValueAt(level.getLightEngine(), LightLayer.SKY, pos[0], pos[1], pos[2]);
            vBlock = layerValueAt(level.getLightEngine(), LightLayer.BLOCK, pos[0], pos[1], pos[2]);
        }
        VoxelRMod.LOGGER.info("[VoxelR][diag] edit-light at ({},{},{}): snap sky={} block={} | store sky={} block={} | vanilla sky={} block={} | applied={}",
            pos[0], pos[1], pos[2], snapSky, snapBlock, storeSky, storeBlock, vSky, vBlock, changed);
    }

    private static int storeNibbleAt(java.nio.ByteBuffer buf, int byteIdx, int shift) {
        buf.rewind();
        return (buf.get(byteIdx) >>> shift) & 0xF;
    }

    /** Flags edited sections that never received a light snapshot, then expires them. */
    private void expireEditDiag() {
        long now = System.nanoTime();
        for (java.util.Iterator<Map.Entry<Long, Long>> it = recentEditSections.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Long> e = it.next();
            if (now - e.getValue() > EDIT_DIAG_WINDOW_NANOS) {
                if (!recentEditDiagDone.getOrDefault(e.getKey(), false)
                        && recentEditPos.get(e.getKey()) != null) {
                    int[] pos = recentEditPos.get(e.getKey());
                    VoxelRMod.LOGGER.warn("[VoxelR][diag] edit at ({},{},{}) got NO light snapshot within 5s — capture never reached it",
                        pos[0], pos[1], pos[2]);
                }
                it.remove();
                recentEditPos.remove(e.getKey());
                recentEditDiagDone.remove(e.getKey());
            }
        }
    }

    public int getPendingLightColumnCount() { return pendingServerColumns.size() + captureRetries.size(); }
    public int getPendingLightSectionCount() { return pendingLightSections.size(); }

    // ------------------------------------------------------------------
    // Debug: Shift+F7 emitter light override.
    // Re-propagates fake block light on the CPU where every light-emitting
    // block (torch, glowstone, lava, ...) emits a chosen level. Lets us tell
    // whether low torch brightness is a data problem or a rendering problem.
    // ------------------------------------------------------------------

    private static final class BlockLightBackup {
        byte[] data;
        int uniform;
        boolean hadData;
    }

    private final Map<Long, BlockLightBackup> lightOverrideBackups = new HashMap<>();
    private int activeLightOverride = 0;

    public int getActiveLightOverride() { return activeLightOverride; }

    public void applyBlockLightOverride(int level, int[] shapeOffsets, byte[] emission) {
        if (level < 1 || level > 15) {
            clearBlockLightOverride();
            return;
        }
        if (activeLightOverride == level) return;
        if (activeLightOverride == 0) {
            for (LightSectionData s : lightDataStore.getSections().values()) {
                BlockLightBackup b = new BlockLightBackup();
                b.hadData = s.hasBlockData();
                if (b.hadData) {
                    b.data = new byte[LightSectionData.LIGHT_BYTES];
                    s.getBlockData().rewind();
                    s.getBlockData().get(b.data);
                } else {
                    b.uniform = s.getBlockUniform();
                }
                lightOverrideBackups.put(s.key, b);
            }
        }
        activeLightOverride = level;
        runLightOverride(level, shapeOffsets, emission);
    }

    public void clearBlockLightOverride() {
        if (activeLightOverride == 0 && lightOverrideBackups.isEmpty()) return;
        activeLightOverride = 0;
        for (Map.Entry<Long, BlockLightBackup> e : lightOverrideBackups.entrySet()) {
            LightSectionData s = lightDataStore.getSection(e.getKey());
            if (s == null) continue;
            BlockLightBackup b = e.getValue();
            if (b.hadData) s.setBlockData(b.data);
            else s.setBlockUniform(b.uniform);
            // Queue for upload (setBlockData only marks dirty).
            lightDataStore.markDirty(s);
        }
        lightOverrideBackups.clear();
        VoxelRMod.LOGGER.info("[VoxelR] light override cleared (real block light restored)");
    }

    private static int getNibble(byte[] d, int idx) {
        int b = d[idx >> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0xF) : (b >> 4);
    }

    private static void setNibble(byte[] d, int idx, int v) {
        int i = idx >> 1;
        int b = d[i] & 0xFF;
        if ((idx & 1) == 0) b = (b & 0xF0) | (v & 0xF);
        else b = (b & 0x0F) | ((v & 0xF) << 4);
        d[i] = (byte) b;
    }

    private void runLightOverride(int level, int[] shapeOffsets, byte[] emission) {
        ClientLevel lvl = Minecraft.getInstance().level;
        if (lvl == null || shapeOffsets == null || emission == null) return;

        Map<Long, LightSectionData> sections = lightDataStore.getSections();
        java.util.List<LightSectionData> secList = new java.util.ArrayList<>(sections.size());
        Map<Long, byte[]> fake = new java.util.HashMap<>(sections.size());
        Map<Long, Integer> secId = new java.util.HashMap<>(sections.size());
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        for (LightSectionData s : sections.values()) {
            secId.put(s.key, secList.size());
            secList.add(s);
            fake.put(s.key, new byte[LightSectionData.LIGHT_BYTES]);
        }

        for (LightSectionData s : sections.values()) {
            ChunkNode node = grid.getNode(s.cx, s.cy, s.cz);
            byte[] d = fake.get(s.key);
            if (node == null) continue;
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        short id = node.getBlock(lx, ly, lz);
                        if (id < 0 || id >= emission.length || emission[id] == 0) continue;
                        int idx = (ly << 8) | (lz << 4) | lx;
                        setNibble(d, idx, level);
                        queue.add(((long) secId.get(s.key) << 16) | (idx << 4) | level);
                    }
                }
            }
        }

        int[] dxs = { 1, -1, 0, 0, 0, 0 };
        int[] dys = { 0, 0, 1, -1, 0, 0 };
        int[] dzs = { 0, 0, 0, 0, 1, -1 };
        int propagated = 0;
        while (!queue.isEmpty() && propagated < 4_000_000) {
            long q = queue.poll();
            propagated++;
            int cid = (int) (q >>> 16);
            int idx = (int) ((q >>> 4) & 0xFFF);
            int lev = (int) (q & 0xF);
            if (lev <= 0) continue;
            LightSectionData cur = secList.get(cid);
            ChunkNode curNode = grid.getNode(cur.cx, cur.cy, cur.cz);
            int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
            for (int d = 0; d < 6; d++) {
                int nx = lx + dxs[d], ny = ly + dys[d], nz = lz + dzs[d];
                int ncx = cur.cx, ncy = cur.cy, ncz = cur.cz;
                if (nx < 0) { nx = 15; ncx--; } else if (nx > 15) { nx = 0; ncx++; }
                if (ny < 0) { ny = 15; ncy--; } else if (ny > 15) { ny = 0; ncy++; }
                if (nz < 0) { nz = 15; ncz--; } else if (nz > 15) { nz = 0; ncz++; }
                long nkey = LightSectionData.packKey(ncx, ncy, ncz);
                Integer nId = secId.get(nkey);
                if (nId == null) continue;
                byte[] nd = fake.get(nkey);
                ChunkNode nnode = grid.getNode(ncx, ncy, ncz);
                if (nnode != null) {
                    short nid = nnode.getBlock(nx, ny, nz);
                    if (nid != 0 && nid < shapeOffsets.length && shapeOffsets[nid] == -1) continue;
                }
                int nidx = (ny << 8) | (nz << 4) | nx;
                int nv = lev - 1;
                if (nv > getNibble(nd, nidx)) {
                    setNibble(nd, nidx, nv);
                    queue.add(((long) nId << 16) | (nidx << 4) | nv);
                }
            }
        }

        int updated = 0;
        for (LightSectionData s : sections.values()) {
            byte[] d = fake.get(s.key);
            if (d == null) continue;
            int[] uni = new int[1];
            if (LightSectionData.isUniform(d, uni)) {
                s.setBlockUniform(uni[0]);
            } else {
                s.setBlockData(d);
            }
            // setBlockData/setBlockUniform only mark dirty — queue for upload.
            lightDataStore.markDirty(s);
            updated++;
        }
        VoxelRMod.LOGGER.info("[VoxelR] light override: all emitters emit level {} ({} sections, {} cells propagated)",
            level, updated, propagated);
    }

    /** Vanilla sky/block light values at a block, for debugging. -1 = no layer. */
    public int[] getVanillaLightAt(int bx, int by, int bz) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return new int[] { -1, -1 };
        LevelLightEngine le = level.getLightEngine();
        return new int[] {
            layerValueAt(le, LightLayer.SKY, bx, by, bz),
            layerValueAt(le, LightLayer.BLOCK, bx, by, bz)
        };
    }

    /**
     * Debug readout for the block under the crosshair: vanilla's own values
     * vs. what VoxelR has stored for the section. Format:
     * V:[vanillaSky, vanillaBlock] us:[ourSky, ourBlock] slot
     */
    public String getLightDebugAt(int bx, int by, int bz) {
        int[] v = getVanillaLightAt(bx, by, bz);
        int sx = bx >> 4, sy = by >> 4, sz = bz >> 4;
        LightSectionData ls = lightDataStore.get(sx, sy, sz);
        if (ls == null) {
            return String.format("V:[%d,%d] us:[--,--] noStore", v[0], v[1]);
        }
        int lx = bx & 15, ly = by & 15, lz = bz & 15;
        int idx = (ly << 8) | (lz << 4) | lx;
        int byteIdx = idx >> 3, shift = (idx & 7) * 4;
        int skyV, blkV;
        if (ls.hasSkyData()) {
            java.nio.ByteBuffer d = ls.getSkyData();
            d.rewind();
            skyV = (d.get(byteIdx) >>> shift) & 0xF;
        } else {
            skyV = ls.getSkyUniform();
        }
        if (ls.hasBlockData()) {
            java.nio.ByteBuffer d = ls.getBlockData();
            d.rewind();
            blkV = (d.get(byteIdx) >>> shift) & 0xF;
        } else {
            blkV = ls.getBlockUniform();
        }
        String slot = ls.getSsboOffset() >= 0 ? "slot" : "";
        return String.format("V:[%d,%d] us:[%d,%d] %s", v[0], v[1], skyV, blkV, slot);
    }

    private int layerValueAt(LevelLightEngine le, LightLayer layer, int bx, int by, int bz) {
        if (!(le.getLayerListener(layer) instanceof LightEngine)) return -1;
        // Mirror vanilla getLightValue: a missing SKY layer renders as full light.
        if (layer == LightLayer.SKY) {
            DataLayer d = skyLayerOrFallback(le, Minecraft.getInstance().level, bx >> 4, by >> 4, bz >> 4);
            return d == null ? 15 : d.get(bx & 15, by & 15, bz & 15);
        }
        DataLayer d = le.getLayerListener(layer).getDataLayerData(SectionPos.of(bx >> 4, by >> 4, bz >> 4));
        return d == null ? 0 : d.get(bx & 15, by & 15, bz & 15);
    }

    /**
     * Extracts light for one section into the GPU light store. Vanilla's own
     * baked layers are used wherever they exist (exact vanilla values, same
     * source Sodium reads). Sections with no baked layer (beyond the client's
     * sim-distance cap) stay dark here — the server-side snapshot captured
     * alongside the chunk request replaces them with exact values within a
     * tick or two. Returns true if anything changed.
     */
    private boolean extractSectionData(int sx, int sy, int sz, ClientLevel level) {
        LightSectionData ls = lightDataStore.getOrCreate(sx, sy, sz);
        boolean changed = false;

        LevelLightEngine le = level.getLightEngine();
        if (le == null) return false;

        boolean hasSky = le.getLayerListener(LightLayer.SKY) instanceof LightEngine;
        boolean hasBlock = le.getLayerListener(LightLayer.BLOCK) instanceof LightEngine;

        if (hasBlock) {
            DataLayer block = le.getLayerListener(LightLayer.BLOCK).getDataLayerData(SectionPos.of(sx, sy, sz));
            changed |= ls.setBlockFromLayer(block); // null -> uniform 0
        } else {
            changed |= ls.setBlockUniform(0);
        }

        if (hasSky) {
            DataLayer sky = le.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(sx, sy, sz));
            changed |= ls.setSkyFromLayer(sky); // null -> uniform 0
        } else {
            changed |= ls.setSkyUniform(0);
        }

        if (changed) {
            lightDataStore.markDirty(ls);
            if (diagTick()) {
                VoxelRMod.LOGGER.info("[VoxelR][diag] section ({},{},{}) CHANGED sky={} block={}",
                    sx, sy, sz,
                    ls.hasSkyData() ? "data" : ("u" + ls.getSkyUniform()),
                    ls.hasBlockData() ? "data" : ("u" + ls.getBlockUniform()));
            }
        }
        return changed;
    }

    /**
     * Sky light for a section, mirroring vanilla
     * SkyLightSectionStorage#getLightValue semantics: an absent layer is NOT
     * "dark" — vanilla renders missing sky layers as full sky light (15), or
     * reuses the first stored layer above the queried one. We replicate that
     * so far-away/unprocessed chunks render lit instead of black.
     */
    private DataLayer skyLayerOrFallback(LevelLightEngine le, ClientLevel level, int sx, int sy, int sz) {
        DataLayer l = le.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(sx, sy, sz));
        if (l != null) return l;
        int maxSec = (level.dimensionType().minY() + level.dimensionType().height()) >> 4;
        for (int y = sy + 1; y < maxSec; y++) {
            DataLayer a = le.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(sx, y, sz));
            if (a != null) return a;
        }
        return new DataLayer(15);
    }

    public void loadChunk(LevelChunk chunk) {
        if (VoxelRConfig.get().freezeChunkLoading) return;
        ChunkPos pos = chunk.getPos();
        if (hasChunkLoaded((int)pos.x(), (int)pos.z())) return;
        chunkLoadExecutor.submit(() -> {
            try {
                // ingestChunk owns the in-flight guard now; the caller must NOT
                // pre-add the key or the guard rejects the real ingest (see
                // ingestChunk). Duplicate vanilla callbacks just re-run and the
                // guard makes all but one bail harmlessly.
                ingestChunk(chunk, pos);
                // Vanilla-loaded columns are held by vanilla tickets — light
                // data persists, so capturing from the server engine is safe.
                requestServerLight(Minecraft.getInstance().getSingleplayerServer(),
                    Minecraft.getInstance().level, (int) pos.x(), (int) pos.z());
            }
            catch (Exception e) { VoxelRMod.LOGGER.error("[VoxelR] Error ingesting chunk {}", pos, e); }
        });
    }

    public void loadChunkFromServer(LevelChunk chunk) {
        if (VoxelRConfig.get().freezeChunkLoading) return;
        ChunkPos pos = chunk.getPos();
        if (hasChunkLoaded((int)pos.x(), (int)pos.z())) return;
        chunkLoadExecutor.submit(() -> {
            try {
                ingestChunk(chunk, pos);
                requestServerLight(Minecraft.getInstance().getSingleplayerServer(),
                    Minecraft.getInstance().level, (int) pos.x(), (int) pos.z());
                VoxelRMod.LOGGER.debug("[VoxelR] Server-loaded chunk ingested: {}", pos);
            } catch (Exception e) {
                VoxelRMod.LOGGER.error("[VoxelR] Error ingesting server chunk {}", pos, e);
            }
        });
    }

    /**
     * Ingests one column into the voxel grid. Returns {@code true} when this
     * call ran the ingest, {@code false} when it was skipped because another
     * ingest for the same column is already in flight (or the client level is
     * not ready). Callers use the return value to decide whether to keep their
     * own "submitted" bookkeeping.
     *
     * <p>The {@code loadingChunks} guard lives ONLY here now. Previously
     * {@link #loadChunk}/{@link #loadChunkFromServer} added the same key before
     * dispatching, so this re-add always failed and the vanilla hook path
     * ingested nothing; when it raced {@link ChunkRequestManager} both paths
     * could bail and the column was never retried — a permanent hole with no
     * blocks and no light ("empty to the void").
     */
    boolean ingestChunk(LevelChunk chunk, ChunkPos pos) {
        long colKey = ChunkPos.pack((int)pos.x(), (int)pos.z());
        if (!loadingChunks.add(colKey)) return false;
        try {
        // Another worker may have finished this column between the caller's
        // hasChunkLoaded() check and now; skip the redundant re-ingest.
        if (hasChunkLoaded((int)pos.x(), (int)pos.z())) return true;
        ClientLevel clientLevel = Minecraft.getInstance().level;
        if (clientLevel == null) return false;

        int minSec = clientLevel.dimensionType().minY() >> 4;
        int maxSec = (clientLevel.dimensionType().minY() + clientLevel.dimensionType().height()) >> 4;

        int chunkBaseX = (int)pos.x() * 16;
        int chunkBaseZ = (int)pos.z() * 16;

        // Capture this column's biome data from the LevelChunk itself before
        // baking: the bake reads all of its biome samples (including the ones
        // that fall in neighbouring chunks) out of this store, so it never has
        // to touch the vanilla client chunk cache.
        captureBiomeSnapshot(chunk, pos, clientLevel);

        // Bake the per-block biome tint once for the whole chunk column. All Y
        // sections share it (tint only depends on x/z), so this is one
        // 1024-short (2 KB) array per column, matching vanilla's per-block
        // BlockTintCache resolution.
        short[] columnTint = computeColumnTint(pos, clientLevel, chunk);
        if (columnTint == null) columnTint = computeColumnTintSafe(chunk, pos);

        // Emissive blocks in this column, rebuilt from scratch on every ingest
        // (the column may be reloaded). Published once at the end, so readers
        // never see a half-built list.
        List<LightSourceStore.Source> columnSources = new ArrayList<>();

        short[] sectionIds = new short[ChunkNode.BLOCKS_PER_NODE];
        for (int cy = minSec; cy < maxSec; cy++) {
            var section = chunk.getSection(chunk.getSectionIndexFromSectionY(cy));
            if (section == null || section.hasOnlyAir()) continue;

            ChunkNode node = grid.getNode((int)pos.x(), cy, (int)pos.z(), true);
            node.setColumnTint(columnTint);

            boolean sectionHasWater = false;
            java.util.Arrays.fill(sectionIds, (short) 0);
            for (int lx = 0; lx < 16; lx++) {
                for (int ly = 0; ly < 16; ly++) {
                    for (int lz = 0; lz < 16; lz++) {
                        var state = section.getBlockState(lx, ly, lz);
                        if (!state.isAir()) {
                            short id = BlockStateToId.toId(state);
                            sectionIds[(ly << 8) | (lz << 4) | lx] = id;
                            // Collect this block as a point light when it emits.
                            // cpuEmission is indexed by runtime state id; fall
                            // back to the live BlockState call when it is not
                            // available (e.g. very early in startup).
                            int sid = id & 0xFFFF;
                            byte[] em = cpuEmission;
                            int emitLevel = (em != null && sid < em.length) ? (em[sid] & 0xF) : 0;
                            if (emitLevel == 0) {
                                try {
                                    emitLevel = state.getLightEmission();
                                } catch (Exception ignored) {
                                    emitLevel = 0;
                                }
                            }
                            if (emitLevel > 0) {
                                columnSources.add(LightSourceStore.make(state, emitLevel,
                                    chunkBaseX + lx, cy * 16 + ly, chunkBaseZ + lz));
                            }
                            if (!sectionHasWater) {
                                var block = state.getBlock();
                                sectionHasWater = (block == Blocks.WATER);
                            }
                        }
                    }
                }
            }
            node.setBlockIds(sectionIds);
            if (sectionHasWater) {
                waterColumns.add(ChunkPos.pack((int)pos.x(), (int)pos.z()));
            }

            // Compact uniform sections to save memory and enable fast-path skips
            node.compactUniform();

            // Compute biome colors for this section at the section centre.
            //
            // IMPORTANT: read the biome out of THIS chunk, never through
            // ClientLevel.getBiome(). ClientLevel.getUncachedNoiseBiome() is a
            // stub that always returns Biomes.PLAINS, so any lookup that misses
            // the client chunk cache silently paints whole regions (savanna,
            // desert, ocean, ...) with the plains tint. ChunkAccess.getNoiseBiome
            // reads the chunk's own biome sections (the data sent by the
            // server), takes absolute quart coordinates, and clamps Y, so it is
            // the correct and safe source here.
            try {
                int qx = (chunkBaseX + 8) >> 2;
                int qy = (cy * 16 + 8) >> 2;
                int qz = (chunkBaseZ + 8) >> 2;
                var biome = chunk.getNoiseBiome(qx, qy, qz).value();
                node.setBiomeColors(
                    biome.getFoliageColor(),
                    biome.getGrassColor(chunkBaseX + 8.0, chunkBaseZ + 8.0),
                    biome.getWaterColor(),
                    biome.getDryFoliageColor()
                );
            } catch (Exception e) {
                // Keep defaults if biome lookup fails
            }

            node.markDirty();
            grid.notifyNodeModified();
        }

        lightSourceStore.putColumn(pos, columnSources);

        // Queue one extraction pass per section of the fresh column (runs on
        // the render thread, so fresh chunks cost one frame of latency).
        // Singleplayer skips this entirely — light there is server-captured
        // (vanilla paths call requestServerLight after ingest; the requester
        // captures while its ticket is held), the client's own light storage
        // has nothing for these chunks.
        if (!isSingleplayer()) {
            for (int cy = minSec; cy < maxSec; cy++) {
                pendingLightSections.add(SectionPos.asLong((int)pos.x(), cy, (int)pos.z()));
            }
        }
        markTintNeighbourhood(pos);
        return true;
        } finally { loadingChunks.remove(colKey); }
    }

    /**
     * Called from {@link #ingestChunk} after a chunk lands. The biome-blend bake
     * clamps to this chunk's own edge for any sample whose owning chunk has not
     * been captured yet, so a column baked before a neighbour arrived keeps a
     * wrong blend. Mark such columns provisional, and re-queue any
     * already-provisional neighbour that can now bake correctly because this
     * chunk's biome data just became available. Completeness is judged from
     * {@link #biomeSnapshots} (our own capture), deliberately NOT from the
     * client chunk cache, which is the race this fixes.
     */
    private void markTintNeighbourhood(ChunkPos pos) {
        int cx = (int)pos.x(), cz = (int)pos.z();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                int nx = cx + dx, nz = cz + dz;
                long key = ChunkPos.pack(nx, nz);
                if (provisionalTintColumns.contains(key) && hasFullBiomeNeighbourhood(nx, nz)) {
                    tintRebakeQueue.add(key);
                }
            }
        }
        long self = ChunkPos.pack(cx, cz);
        if (hasFullBiomeNeighbourhood(cx, cz)) provisionalTintColumns.remove(self);
        else provisionalTintColumns.add(self);
    }

    /** True when this column and its 8 neighbours all have captured biome data. */
    private boolean hasFullBiomeNeighbourhood(int cx, int cz) {
        if (!biomeSnapshots.containsKey(ChunkPos.pack(cx, cz))) return false;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                if (!biomeSnapshots.containsKey(ChunkPos.pack(cx + dx, cz + dz))) return false;
            }
        }
        return true;
    }

    /**
     * Safety net for columns that completed after the ingest trigger already
     * fired (or whose trigger was missed): hand a bounded batch back to the
     * re-bake queue. Cheap — incomplete neighbourhoods just fail the
     * completeness test in {@link #rebakeDirtyTints} and stay provisional.
     */
    public void requeueProvisionalTints(int budget) {
        if (provisionalTintColumns.isEmpty()) return;
        int n = 0;
        for (Long k : provisionalTintColumns) {
            if (hasFullBiomeNeighbourhood((int) (k >> 32), (int) (long) k)) tintRebakeQueue.add(k);
            if (++n >= budget) break;
        }
    }

    /** The baked tint of any node in a column, or null if the column is absent. */
    public short[] getColumnTintFor(int cx, int cz) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return null;
        int minSec = level.dimensionType().minY() >> 4;
        int maxSec = (level.dimensionType().minY() + level.dimensionType().height()) >> 4;
        for (int cy = minSec; cy < maxSec; cy++) {
            ChunkNode n = grid.getNode(cx, cy, cz);
            if (n != null && n.getColumnTint() != null) return n.getColumnTint();
        }
        return null;
    }

    /**
     * Re-bakes queued columns whose 3x3 biome neighbourhood is now fully
     * captured and applies the result to every node of the column. Runs on the
     * render thread. Returns the columns whose tint actually changed so the
     * caller can re-upload them. A still-incomplete neighbourhood is left in
     * {@link #provisionalTintColumns} (a later ingest or the periodic sweep
     * re-queues it), so this never loops or spins. The re-bake reads ONLY
     * {@link #biomeSnapshots}, so it is deterministic regardless of the order
     * chunks arrived in.
     */
    public java.util.List<long[]> rebakeDirtyTints(int budget) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null || tintRebakeQueue.isEmpty()) return java.util.Collections.emptyList();
        java.util.List<Long> batch = new java.util.ArrayList<>(Math.max(1, budget));
        for (Long k : tintRebakeQueue) {
            batch.add(k);
            if (batch.size() >= budget) break;
        }
        if (batch.isEmpty()) return java.util.Collections.emptyList();
        java.util.List<long[]> changed = new java.util.ArrayList<>();
        int minSec = level.dimensionType().minY() >> 4;
        int maxSec = (level.dimensionType().minY() + level.dimensionType().height()) >> 4;
        for (Long k : batch) {
            tintRebakeQueue.remove(k);
            long key = k;
            int cx = (int) (key >> 32), cz = (int) (long) key;
            short[] stored = getColumnTintFor(cx, cz);
            if (stored == null) continue;
            if (!hasFullBiomeNeighbourhood(cx, cz)) continue;
            short[] fresh = computeColumnTint(new ChunkPos(cx, cz), level, null);
            provisionalTintColumns.remove(key);
            if (fresh == null || java.util.Arrays.equals(stored, fresh)) continue;
            for (int cy = minSec; cy < maxSec; cy++) {
                ChunkNode n = grid.getNode(cx, cy, cz);
                if (n != null) n.setColumnTint(fresh);
            }
            changed.add(new long[] { cx, cz });
        }
        return changed;
    }

    /**
     * Captures one column's biome data (surface biome per 4x4-block cell plus
     * the per-block surface height) from its {@link LevelChunk} and stores it
     * under the column key. This is the data {@link #computeColumnTint} blends
     * from, for this column <em>and</em> for its neighbours when they sample
     * into it — so the bake never reads the vanilla client chunk cache, which
     * is the source of the arrival-order race.
     */
    private BiomeSnapshot captureBiomeSnapshot(LevelChunk chunk, ChunkPos pos, ClientLevel level) {
        int minY = level.getMinY();
        int maxY = minY + level.getHeight() - 1;
        int baseQx = pos.getMinBlockX() >> 2;
        int baseQz = pos.getMinBlockZ() >> 2;
        Holder<Biome>[] cells = new Holder[16];
        short[] surface = new short[256];
        for (int c4 = 0; c4 < 4; c4++) {
            for (int r4 = 0; r4 < 4; r4++) {
                int lx = r4 * 4 + 2;
                int lz = c4 * 4 + 2;
                int sy = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
                if (sy < minY) sy = minY;
                if (sy > maxY) sy = maxY;
                cells[c4 * 4 + r4] = chunk.getNoiseBiome(baseQx + r4, sy >> 2, baseQz + c4);
                for (int bz = 0; bz < 4; bz++) {
                    for (int bx = 0; bx < 4; bx++) {
                        surface[(c4 * 4 + bz) * 16 + (r4 * 4 + bx)] = (short) sy;
                    }
                }
            }
        }
        BiomeSnapshot snap = new BiomeSnapshot(cells, surface);
        biomeSnapshots.put(ChunkPos.pack((int)pos.x(), (int)pos.z()), snap);
        return snap;
    }

    /**
     * Bakes the per-block biome tint for one chunk column: 16x16 blocks x 4
     * classes, RGB565, 1024 shorts (2 KB).
     *
     * <p>All biome samples are read from {@link #biomeSnapshots}, captured at
     * ingest straight from each chunk's own biome sections. The vanilla client
     * chunk cache is only consulted as a transient fallback for a neighbour
     * that has not been captured yet; such columns are marked provisional and
     * re-baked once the neighbour is captured (see {@code markTintNeighbourhood}
     * and {@code rebakeDirtyTints}), so the final tint is independent of the
     * order chunks arrived in.
     *
     * <p>Fuzzy-zoom is vanilla's own BiomeManager, so the per-block dither and
     * the (2r+1)^2 Biome Blend average match vanilla exactly across chunk and
     * biome borders.
     */
    private short[] computeColumnTint(ChunkPos pos, ClientLevel level, LevelChunk fallbackChunk) {
        long selfKey = ChunkPos.pack((int)pos.x(), (int)pos.z());
        BiomeSnapshot selfSnap = biomeSnapshots.get(selfKey);
        if (selfSnap == null && fallbackChunk != null) {
            selfSnap = captureBiomeSnapshot(fallbackChunk, pos, level);
        }
        if (selfSnap == null) {
            return fallbackChunk != null ? computeColumnTintSafe(fallbackChunk, pos) : null;
        }
        try {
            int radius = Minecraft.getInstance().options.biomeBlendRadius().get();
            if (radius < 0) radius = 0;
            int minY = level.getMinY();
            int maxY = minY + level.getHeight() - 1;

            int baseX = pos.getMinBlockX();
            int baseZ = pos.getMinBlockZ();
            int samples = (radius * 2 + 1) * (radius * 2 + 1);
            short[] out = new short[1024];

            final BiomeSnapshot snap0 = selfSnap;
            final int ccx = (int)pos.x(), ccz = (int)pos.z();
            // Blend + fuzzy-zoom can only reach the 3x3 chunk neighbourhood
            // (biome blend radius tops out at 7, so a sample is at most
            // r+2 <= 9 blocks past a chunk edge). Resolve those nine snapshots
            // once instead of a map lookup per sample.
            final BiomeSnapshot[] ring = new BiomeSnapshot[9];
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    ring[(dz + 1) * 3 + (dx + 1)] = biomeSnapshots.get(ChunkPos.pack(ccx + dx, ccz + dz));
                }
            }
            int qMinX = pos.getMinBlockX() >> 2;
            int qMaxX = (pos.getMinBlockX() + 15) >> 2;
            int qMinZ = pos.getMinBlockZ() >> 2;
            int qMaxZ = (pos.getMinBlockZ() + 15) >> 2;
            BiomeManager biomeManager = level.getBiomeManager().withDifferentSource(
                (qx, qy, qz) -> {
                    int dx = (qx >> 2) - ccx, dz = (qz >> 2) - ccz;
                    BiomeSnapshot snap = (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1)
                        ? ring[(dz + 1) * 3 + (dx + 1)] : null;
                    if (snap != null) return snap.cells[((qz & 3) << 2) | (qx & 3)];
                    // Neighbour not captured yet: transient fallback only (the
                    // column is provisional and will be re-baked).
                    ChunkAccess owner = level.getChunk(qx >> 2, qz >> 2, ChunkStatus.FULL, false);
                    if (owner != null) return owner.getNoiseBiome(qx, qy, qz);
                    return snap0.cells[((Math.max(qMinZ, Math.min(qz, qMaxZ)) & 3) << 2)
                        | (Math.max(qMinX, Math.min(qx, qMaxX)) & 3)];
                });
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();

            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int bx = baseX + lx;
                    int bz = baseZ + lz;
                    int sy = snap0.surfaceY[lz * 16 + lx];
                    if (sy < minY) sy = minY;
                    if (sy > maxY) sy = maxY;

                    long fR = 0, fG = 0, fB = 0;
                    long gR = 0, gG = 0, gB = 0;
                    long wR = 0, wG = 0, wB = 0;
                    long dR = 0, dG = 0, dB = 0;
                    for (int oz = -radius; oz <= radius; oz++) {
                        for (int ox = -radius; ox <= radius; ox++) {
                            int sx = bx + ox;
                            int sz = bz + oz;
                            mp.set(sx, sy, sz);
                            Biome biome = biomeManager.getBiome(mp).value();
                            int fc = biome.getFoliageColor();
                            int gc = biome.getGrassColor(sx, sz);
                            int wc = biome.getWaterColor();
                            int dc = biome.getDryFoliageColor();
                            fR += (fc >> 16) & 255; fG += (fc >> 8) & 255; fB += fc & 255;
                            gR += (gc >> 16) & 255; gG += (gc >> 8) & 255; gB += gc & 255;
                            wR += (wc >> 16) & 255; wG += (wc >> 8) & 255; wB += wc & 255;
                            dR += (dc >> 16) & 255; dG += (dc >> 8) & 255; dB += dc & 255;
                        }
                    }
                    int idx = (lz * 16 + lx) * 4;
                    out[idx]     = packRgb565((int) (fR / samples), (int) (fG / samples), (int) (fB / samples));
                    out[idx + 1] = packRgb565((int) (gR / samples), (int) (gG / samples), (int) (gB / samples));
                    out[idx + 2] = packRgb565((int) (wR / samples), (int) (wG / samples), (int) (wB / samples));
                    out[idx + 3] = packRgb565((int) (dR / samples), (int) (dG / samples), (int) (dB / samples));
                }
            }
            return out;
        } catch (Exception e) {
            // Never hand back a null tint when we can avoid it: a null column
            // is never uploaded and would leave that chunk on the shader's
            // coarse per-section fallback forever. Fall back to a
            // coarse-but-always-available tint read straight from the source
            // chunk's own biome sections.
            return fallbackChunk != null ? computeColumnTintSafe(fallbackChunk, pos) : null;
        }
    }

    /**
     * Coarse last-resort tint: 4x4-block biome cells read from the owning
     * chunk's own biome sections (no fuzzy zoom, no neighbour access), so it
     * cannot fail once the chunk exists. Used only when the accurate per-block
     * path throws; the result is a valid full column the shader uploads
     * normally, just at cell resolution.
     */
    private static short[] computeColumnTintSafe(LevelChunk chunk, ChunkPos pos) {
        short[] out = new short[1024];
        try {
            int baseX = pos.getMinBlockX();
            int baseZ = pos.getMinBlockZ();
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int bx = baseX + lx;
                    int bz = baseZ + lz;
                    Biome b = chunk.getNoiseBiome(bx >> 2, 0, bz >> 2).value();
                    int fc = b.getFoliageColor();
                    int gc = b.getGrassColor(bx, bz);
                    int wc = b.getWaterColor();
                    int dc = b.getDryFoliageColor();
                    int idx = (lz * 16 + lx) * 4;
                    out[idx]     = packRgb565((fc >> 16) & 255, (fc >> 8) & 255, fc & 255);
                    out[idx + 1] = packRgb565((gc >> 16) & 255, (gc >> 8) & 255, gc & 255);
                    out[idx + 2] = packRgb565((wc >> 16) & 255, (wc >> 8) & 255, wc & 255);
                    out[idx + 3] = packRgb565((dc >> 16) & 255, (dc >> 8) & 255, dc & 255);
                }
            }
        } catch (Exception ignored) {
            // Left as zeros -> the shader's corrected per-section fallback.
        }
        return out;
    }

    private static short packRgb565(int r, int g, int b) {
        return (short) (((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3));
    }

    public void unloadChunk(ChunkPos pos) {
        if (VoxelRConfig.get().freezeChunkLoading) return;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;
        long colKey = ChunkPos.pack((int)pos.x(), (int)pos.z());
        waterColumns.remove(colKey);
        biomeSnapshots.remove(colKey);
        provisionalTintColumns.remove(colKey);
        tintRebakeQueue.remove(colKey);
        pendingLightSections.removeIf(key -> SectionPos.x(key) == (int)pos.x() && SectionPos.z(key) == (int)pos.z());
        lightEditRetry.keySet().removeIf(key -> SectionPos.x(key) == (int)pos.x() && SectionPos.z(key) == (int)pos.z());
        pendingServerColumns.keySet().removeIf(key ->
            (int) ((long) key >> 32) == (int) pos.x() && (int) (long) key == (int) pos.z());
        pendingServerColumnAttempts.keySet().removeIf(key ->
            (int) ((long) key >> 32) == (int) pos.x() && (int) (long) key == (int) pos.z());
        lightDataStore.removeColumn((int)pos.x(), (int)pos.z());
        lightSourceStore.removeColumn(pos);
        int minY = level.dimensionType().minY() >> 4;
        int maxY = (level.dimensionType().minY() + level.dimensionType().height()) >> 4;
        for (int cy = minY; cy < maxY; cy++) {
            grid.removeNode((int)pos.x(), cy, (int)pos.z());
        }
        chunkRequestManager.onChunkUnloaded((int)pos.x(), (int)pos.z());
    }

    public void onWorldUnload() {
        synchronized (pendingDiffs) { pendingDiffs.clear(); }
        grid.clear();
        chunkRequestManager.reset();
        loadingChunks.clear();
        waterColumns.clear();
        biomeSnapshots.clear();
        provisionalTintColumns.clear();
        tintRebakeQueue.clear();
        pendingLightSections.clear();
        lightEditRetry.clear();
        lightSnapshotQueue.clear();
        pendingServerColumns.clear();
        pendingServerColumnAttempts.clear();
        lastRequestNanos.clear();
        captureRetries.clear();
        lightDataStore.clear();
        lightSourceStore.clear();
        VoxelRMod.LOGGER.info("[VoxelR] World unloaded — grid cleared.");
    }

    public void shutdown() {
        chunkLoadExecutor.shutdownNow();
        chunkRequestManager.shutdown();
        VoxelRMod.LOGGER.info("[VoxelR] VoxelWorld shut down.");
    }

    public boolean hasChunkLoaded(int cx, int cz) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return false;
        int minY = level.dimensionType().minY() >> 4;
        int maxY = (level.dimensionType().minY() + level.dimensionType().height()) >> 4;
        for (int cy = minY; cy < maxY; cy++) {
            if (grid.getNode(cx, cy, cz) != null) return true;
        }
        return false;
    }

    public ChunkRequestManager getChunkRequestManager() { return chunkRequestManager; }
    public SparseVoxelGrid     getGrid()                { return grid; }
    public LightDataStore      getLightDataStore()      { return lightDataStore; }
    public LightSourceStore    getLightSourceStore()    { return lightSourceStore; }
    public int  getPendingDiffCount() {
        synchronized (pendingDiffs) { return pendingDiffs.size(); }
    }

    public boolean hasWaterColumn(int cx, int cz) {
        return waterColumns.contains(ChunkPos.pack(cx, cz));
    }

    // Water check
    public boolean hasWaterInView(int originCx, int originCz, int sizeX, int sizeZ) {
        for (long packed : waterColumns) {
            int cx = (int)(packed >> 32);
            int cz = (int)(packed);
            int dx = cx - originCx;
            int dz = cz - originCz;
            if (dx >= 0 && dx < sizeX && dz >= 0 && dz < sizeZ) return true;
        }
        return false;
    }

    private record BlockDiff(int x, int y, int z, short blockId) {}

    /** Light layer snapshot captured on the server thread, applied on the render thread. */
    private record ServerLightSnapshot(int sx, int sy, int sz, byte[] skyNib, byte[] blockNib) {}
}

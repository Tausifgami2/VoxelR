package net.balancinglight.voxelr.core.render;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.core.world.ChunkNode;
import net.balancinglight.voxelr.core.world.SparseVoxelGrid;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.system.MemoryUtil.memSet;

/**
 * CPU-side column height map: for every 16×16 world column, the world Y of the
 * topmost non-air block (water included — the ray march records water on the
 * way down, so skipping above water would lose the tint).
 *
 * <p>The compute shader uses this to jump sky rays across whole air columns:
 * any cell strictly above the column's topmost block is guaranteed air. The
* map is rebuilt from the live node set on every spatial-index rebuild (see
 * {@link #beginRebuild}). An earlier version only ever merged {@code max} and
 * never lowered a column when a node was freed or re-meshed shorter. A
 * stale-high entry stays <em>correct</em> (it over-estimates, so the jump is
 * still safe) but it is not free: that column's sky jump is suppressed and its
 * rays march cell-by-cell to maxSteps. Measured at rd=129 that ratcheting
 * accounted for a 13x tail of rays taking 4096+ steps each, i.e. the FPS
 * collapse seen above render distance 127.
 *
 * <p>GPU encoding: one uint per column, value = maxY + 64 (maxY ∈ [-64, 320]),
 * followed by the macro grid: one uint per 16×16-chunk block (sizeX/16 ×
 * sizeZ/16) holding the maximum of the block's column heights.
 * {@link #EMPTY} marks entries with no data at all; the shader treats them as
 * empty air (matching the spatial index's EMPTY_KEY behavior for unloaded
 * chunks, so a missing entry can never claim a column is empty when the march
 * would treat it as solid).
 */
public final class ColumnHeightMap {

    /** GPU value for columns without any block data. */
    public static final int EMPTY = 0xFFFFFFFF;

    /** Sentinel for "this node's top has not been measured yet". Distinct from
     *  -1, which legitimately means "measured, and entirely air". */
    public static final int UNMEASURED = Integer.MIN_VALUE;

    private final Map<Long, Integer> heights = new HashMap<>();
    private final Map<Long, Integer> opaqueTops = new HashMap<>();

    /** Block-state id -> tint class (3 = water), from AtlasUVBuffer. Used to
     *  exclude water from the {@code opaqueTops} map (the ray jump below the
     *  water surface must land on the first NON-water block). Null-safe: when
     *  null, everything non-air counts as opaque, so opaqueTops trails heights
     *  and the water-column jump simply never fires (graceful no-op). */
    private java.nio.ByteBuffer tintData;

    public void setTintData(java.nio.ByteBuffer tintData) {
        this.tintData = tintData;
    }

    /** Block-state id -> kind (0 = opaque, 1 = cutout/cross, 2 = water), from
     *  AtlasUVBuffer. Cutout/cross blocks (seagrass, kelp, flowers, grass) are
     *  NOT full cubes, so a ray passes straight through them; excluding them
     *  keeps the water floor at the true seabed instead of the top of a kelp
     *  stalk, which would stop the post-water jump near the surface and force
     *  the march to walk down through every water cell. */
    private byte[] transparencyData;

    public void setTransparencyData(byte[] transparencyData) {
        this.transparencyData = transparencyData;
    }

    private long lastStatsLogNanos = 0L;

    /** Computes and caches this node's two tops. Split out so both the upload
     *  path and the rebuild path can measure, and so the rebuild can lazily
     *  measure a node that was uploaded after the spatial pass started. */
    private void measure(ChunkNode node) {
        int localMax = topmostLocalY(node);
        node.setCachedTopY(localMax >= 0 ? node.cy * 16 + localMax : -1);
        // Only record the water-excluded floor once the tint table is available.
        // Before that, "non-water" is unknowable and recording would poison the
        // column (merge is max, so a water surface would never come back down).
        if (tintData != null) {
            int opaqueMax = topmostOpaqueLocalY(node);
            node.setCachedOpaqueTopY(opaqueMax >= 0 ? node.cy * 16 + opaqueMax : -1);
        }
    }

    /** Records the topmost non-air layer of a node into its 16×16 column.
     *  Called on the render thread when the node's GPU upload succeeds. */
    public void onNodeUploaded(ChunkNode node) {
        measure(node);
        long key = pack(node.cx, node.cz);
        int worldTop = node.getCachedTopY();
        if (worldTop >= 0) {
            heights.merge(key, worldTop, Math::max);
        }
        int worldOpaque = node.getCachedOpaqueTopY();
        if (worldOpaque >= 0) {
            opaqueTops.merge(key, worldOpaque, Math::max);
        }
    }

    /** Drops all entries (world unload). */
    public void clear() {
        heights.clear();
        opaqueTops.clear();
    }

    /** Clears the per-column maxima ahead of a rebuild from the live node set.
     *  Called once per spatial-index rebuild, immediately before each live node
     *  is handed to {@link #noteLiveNode}. */
    public void beginRebuild() {
        heights.clear();
        opaqueTops.clear();
    }

    /** Re-contributes one live node's tops to the per-column maxima. Uses the
     *  value cached at upload time, so this is two int loads plus a map merge
     *  per node rather than a 4096-voxel rescan. A node whose top has not been
     *  measured yet (uploaded after this rebuild started) is measured now, so a
     *  live column is never mistaken for empty - that would let the sky jump
     *  skip real terrain. */
    public void noteLiveNode(ChunkNode node) {
        if (node.getCachedTopY() == UNMEASURED) {
            measure(node);
        }
        long key = pack(node.cx, node.cz);
        int top = node.getCachedTopY();
        if (top >= 0) {
            heights.merge(key, top, Math::max);
        }
        int opaque = node.getCachedOpaqueTopY();
        if (opaque >= 0) {
            opaqueTops.merge(key, opaque, Math::max);
        }
    }

    public int size() {
        return heights.size();
    }

    /** World Y of the topmost non-air block in the given chunk column, or -1
     *  when the column has no recorded top. Read-only; used by the Java-side
     *  SVO-benefit estimator to reproduce the fine sky jump. */
    public int columnTop(int cx, int cz) {
        Integer v = heights.get(pack(cx, cz));
        return v == null ? -1 : v;
    }

    /** World Y of the topmost non-water block in the given chunk column, or -1.
     *  Used by the SVO-benefit estimator to reproduce the water-floor jump. */
    public int columnOpaqueFloor(int cx, int cz) {
        Integer v = opaqueTops.get(pack(cx, cz));
        return v == null ? -1 : v;
    }

    /** Recomputes one chunk column's two tops from the live node set.
     *  A block edit can <em>lower</em> a column, which the merge-only
     *  {@link #onNodeUploaded} path cannot express; call this after an edit so
     *  the sky/water jumps stay exact without a full spatial-index rebuild.
     *  Returns {topmostNonAirY, topmostNonWaterY}; -1 means no entry. */
    public int[] recomputeColumn(int cx, int cz, SparseVoxelGrid grid, int minCy, int maxCy) {
        long key = pack(cx, cz);
        heights.remove(key);
        opaqueTops.remove(key);
        int top = -1;
        int opaque = -1;
        for (int cy = minCy; cy <= maxCy; cy++) {
            ChunkNode node = grid.getNode(cx, cy, cz);
            if (node == null) continue;
            // Match buildSpatialIndex: only GPU-resident sections contribute to
            // the map (an unallocated node is not rendered, so its top must not
            // suppress or redirect a jump).
            if (!node.isAllocatedOnGpu()) continue;
            if (node.getCachedTopY() == UNMEASURED) measure(node);
            int t = node.getCachedTopY();
            if (t >= 0) {
                heights.merge(key, t, Math::max);
                if (t > top) top = t;
            }
            int o = node.getCachedOpaqueTopY();
            if (o >= 0) {
                opaqueTops.merge(key, o, Math::max);
                if (o > opaque) opaque = o;
            }
        }
        return new int[] { top, opaque };
    }

    /** Fills the GPU region buffer (one uint per column, value = maxY + 64,
     *  {@link #EMPTY} elsewhere), followed by the macro grid: one uint per
     *  16×16-chunk block (sizeX/16 × sizeZ/16), holding the maximum of the
     *  block's column heights, and finally the intermediate 64-block tier
     *  (one uint per 4×4 chunks, rounded up), the maximum over that block. */
    public void fill(ByteBuffer buf, int sizeX, int sizeZ, int originCx, int originCz) {
        memSet(buf, 255); // 0xFF per byte = EMPTY per uint
        // Macro grid: one cell per 16x16 chunks of the region, rounded UP.
        //
        // This MUST be (size + 15) >> 4, not size >> 4. The fill loop below
        // covers every chunk dx in [0, sizeX), and a floor-rounded grid only has
        // floor(sizeX/16) cells per axis, so the last partial row of chunks
        // computes mi = (dx>>4)*macroSizeZ + (dz>>4) one row past the end. When
        // sizeX is an exact multiple of 16 the two agree and the bug hides;
        // VoxelRenderer sizes the region as rd*2+16, so only every 8th render
        // distance (multiples of 8) landed on a multiple of 16 and survived.
        //
        // On the Java side that overrun throws ArrayIndexOutOfBoundsException
        // (observed: length 361, index 368 at rd=150). On the GPU side
        // voxel.comp indexes the same grid out of an SSBO with no bounds check,
        // so it silently read a plausible height from the NEXT region and the
        // sky-jump either over-jumped a real surface or refused to jump at all
        // and marched every cell — the "jittery terrain, FPS collapse" symptom.
        int macroSizeX = (sizeX + 15) >> 4;
        int macroSizeZ = (sizeZ + 15) >> 4;
        int macroTotal = macroSizeX * macroSizeZ;
        int[] macro = new int[macroTotal];
        java.util.Arrays.fill(macro, -1);
        // Intermediate air tier, 64-block (4x4-chunk) cells. The grid is rounded
        // UP so every in-range chunk maps to a cell; a floor-sized grid would leave
        // edge chunks out of every cell and make that cell's max too low, which
        // would let a ray jump over a real surface. The shader's
        // macro2SizeZ / >>2 / ~63 / +64 must match this stride.
        int macro2SizeX = (sizeX + 3) >> 2;
        int macro2SizeZ = (sizeZ + 3) >> 2;
        int[] macro2 = new int[macro2SizeX * macro2SizeZ];
        java.util.Arrays.fill(macro2, -1);
        int total = sizeX * sizeZ;
        for (Map.Entry<Long, Integer> e : heights.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
                int idx = dx * sizeZ + dz;
            int h = e.getValue();
            buf.putInt(idx * 4, h + 64);
            int mi = (dx >> 4) * macroSizeZ + (dz >> 4);
            if (h > macro[mi]) macro[mi] = h;
            int m2i = (dx >> 2) * macro2SizeZ + (dz >> 2);
            if (h > macro2[m2i]) macro2[m2i] = h;
        }
        int fineBytes = total * 4;
        for (int i = 0; i < macro.length; i++) {
            if (macro[i] >= 0) buf.putInt(fineBytes + i * 4, macro[i] + 64);
        }
        // Region 4: the intermediate 64-block air tier, packed right after the
        // fine opaque-floor grid (region 2). Same encoding as the other grids;
        // the sky march strides a whole 64-block cell while the ray stays above
        // every surface in it.
        int macro2Base = (total + macroTotal + total) * 4;
        for (int i = 0; i < macro2.length; i++) {
            if (macro2[i] >= 0) buf.putInt(macro2Base + i * 4, macro2[i] + 64);
        }
        long now = System.nanoTime();
        if (now - lastStatsLogNanos > 2_000_000_000L) {
            lastStatsLogNanos = now;
            int waterCols = 0;
            long depthSum = 0;
            int depthMax = 0;
            for (Map.Entry<Long, Integer> e : opaqueTops.entrySet()) {
                Integer h = heights.get(e.getKey());
                if (h != null && e.getValue() < h) {
                    int d = h - e.getValue();
                    waterCols++;
                    depthSum += d;
                    if (d > depthMax) depthMax = d;
                }
            }
            VoxelRMod.LOGGER.info("[VoxelR] heightmap: cols={} floors={} waterCols={} avgWaterDepth={} maxWaterDepth={}",
                heights.size(), opaqueTops.size(), waterCols,
                waterCols == 0 ? 0.0 : (double) depthSum / waterCols, depthMax);
        }
    }

    /** Writes a second fine grid (opaque-floor tops, water excluded) into the
     *  padding the renderer reserves after the macro grid. Same encoding as
     *  {@link #fill}: value = maxY + 64, {@link #EMPTY} for no data. */
    public void fillOpaque(ByteBuffer buf, int sizeX, int sizeZ, int originCx, int originCz) {
        int total = sizeX * sizeZ;
        // Must match fill()'s ceil-rounded macro grid, or `base` lands before
        // the real region start and this write corrupts the macro grid's tail.
        int macroTotal = ((sizeX + 15) >> 4) * ((sizeZ + 15) >> 4);
        int base = (total + macroTotal) * 4;
        // Default all empty: reserve the region first.
        for (int i = 0; i < total; i++) {
            buf.putInt(base + i * 4, EMPTY);
        }
        for (Map.Entry<Long, Integer> e : opaqueTops.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
                int idx = dx * sizeZ + dz;
            buf.putInt(base + idx * 4, e.getValue() + 64);
        }
    }

    /** Replicates the shader's per-entry read and validates that every region of
     *  the packed layout round-trips against the source maps; a mismatch means
     *  the CPU fill and the GPU decode disagree and would silently corrupt the
     *  render. Must run after ALL grids are written (see
     *  {@code VoxelRenderer.uploadHeightmapToGpu}); calling it from
     *  {@link #fill} would read the later regions before they exist. */
    public void validate(ByteBuffer buf, int sizeX, int sizeZ, int originCx, int originCz) {
        int errors = 0;
        int total = sizeX * sizeZ;
        int fineBytes = total * 4;
        for (Map.Entry<Long, Integer> e : heights.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
                int idx = dx * sizeZ + dz;
            int expected = e.getValue() + 64;
            int got = buf.getInt(idx * 4);
            if (got != expected) {
                errors++;
                if (errors <= 3) {
                    VoxelRMod.LOGGER.error("[VoxelR] Heightmap validation: column ({},{}) expected {} got {}",
                        cx, cz, expected, got);
                }
            }
        }
        // Same ceil rounding as fill(): validate() recomputes the grid to predict
        // what fill() wrote, so a floor divide here would make it expect values at
        // indices fill() never wrote and report phantom mismatches.
        int macroSizeX = (sizeX + 15) >> 4;
        int macroSizeZ = (sizeZ + 15) >> 4;
        int[] macro = new int[macroSizeX * macroSizeZ];
        java.util.Arrays.fill(macro, -1);
        for (Map.Entry<Long, Integer> e : heights.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
            if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
            int mi = (dx >> 4) * macroSizeZ + (dz >> 4);
            if (e.getValue() > macro[mi]) macro[mi] = e.getValue();
        }
        for (int i = 0; i < macro.length; i++) {
            int expected = macro[i] >= 0 ? macro[i] + 64 : EMPTY;
            int got = buf.getInt(fineBytes + i * 4);
            if (got != expected) {
                errors++;
                if (errors <= 3) {
                    VoxelRMod.LOGGER.error("[VoxelR] Heightmap validation: macro block {} expected {} got {}",
                        i, expected, got);
                }
            }
        }
        // Fine opaque-floor grid (region 2): the water jump trusts it, so a slip
        // here would let the ray stop on water or skip the seabed.
        int opaqueFineBaseBytes = (total + macroSizeX * macroSizeZ) * 4;
        for (Map.Entry<Long, Integer> e : opaqueTops.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
            if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
            int idx = dx * sizeZ + dz;
            int expected = e.getValue() + 64;
            int got = buf.getInt(opaqueFineBaseBytes + idx * 4);
            if (got != expected) {
                errors++;
                if (errors <= 3) {
                    VoxelRMod.LOGGER.error("[VoxelR] Heightmap validation: opaque floor ({},{}) expected {} got {}",
                        cx, cz, expected, got);
                }
            }
        }
        // Intermediate 64-block air tier (region 4): the sky march strides on
        // this, so a slip would let a ray jump over a surface below the macro top.
        int macro2SizeX = (sizeX + 3) >> 2;
        int macro2SizeZ = (sizeZ + 3) >> 2;
        int[] macro2 = new int[macro2SizeX * macro2SizeZ];
        java.util.Arrays.fill(macro2, -1);
        for (Map.Entry<Long, Integer> e : heights.entrySet()) {
            long key = e.getKey();
            int cx = (int) (key >> 32);
            int cz = (int) (long) key;
            int dx = cx - originCx;
            int dz = cz - originCz;
            if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) continue;
            int m2i = (dx >> 2) * macro2SizeZ + (dz >> 2);
            if (e.getValue() > macro2[m2i]) macro2[m2i] = e.getValue();
        }
        int macro2BaseBytes = (2 * total + macroSizeX * macroSizeZ) * 4;
        for (int i = 0; i < macro2.length; i++) {
            int expected = macro2[i] >= 0 ? macro2[i] + 64 : EMPTY;
            int got = buf.getInt(macro2BaseBytes + i * 4);
            if (got != expected) {
                errors++;
                if (errors <= 3) {
                    VoxelRMod.LOGGER.error("[VoxelR] Heightmap validation: macro2 {} expected {} got {}",
                        i, expected, got);
                }
            }
        }
        if (errors > 0) {
            VoxelRMod.LOGGER.error("[VoxelR] Heightmap validation: {} entries mismatch the packed layout!", errors);
        }
    }

    /** Topmost layer (0-15) of the node that contains a non-air block,
     *  or -1 if the node is all air. Scans top-down with early exit. */
    private static int topmostLocalY(ChunkNode node) {
        if (node.isUniform()) {
            return node.getUniformBlockId() != 0 ? 15 : -1;
        }
        for (int ly = 15; ly >= 0; ly--) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    if (node.getBlock(lx, ly, lz) != 0) return ly;
                }
            }
        }
        return -1;
    }

    /** Topmost layer (0-15) containing a non-air, NON-water block (the opaque
     *  floor for the water-column jump), or -1 if the node has none. Water is
     *  identified from {@link #tintData} (tint class 3). When tintData is
     *  null, everything non-air counts as opaque, i.e. this matches heights
     *  and the water jump is a no-op. */
    private int topmostOpaqueLocalY(ChunkNode node) {
        return node.isUniform() ? opaqueTopUniform(node) : opaqueTopScanned(node);
    }

    private int opaqueTopScanned(ChunkNode node) {
        for (int ly = 15; ly >= 0; ly--) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    if (isOpaqueFloor(node.getBlock(lx, ly, lz))) return ly;
                }
            }
        }
        return -1;
    }

    private int opaqueTopUniform(ChunkNode node) {
        short uid = node.getUniformBlockId();
        if (!isOpaqueFloor(uid)) return -1;
        return 15;
    }

    private boolean isWater(short id) {
        if (tintData == null) return false;
        return (tintData.getInt((id & 0xFFFF) * 4) & 0xFF) == 3;
    }

    /** True for any block that is not water and not air — including cutout/cross
     *  blocks such as kelp and seagrass — so the water-column jump stops at their
     *  tops instead of skipping past them. Falls back to "any non-water" only if
     *  the transparency table has not been published yet (the caller gates on it). */
    private boolean isOpaqueFloor(short id) {
        if (id == 0) return false;
        int u = id & 0xFFFF;
        if (transparencyData != null) {
            // Exclude water (kind 2) but include cutout/cross (kind 1) so
            // kelp/seagrass tops terminate the water-column jump instead of
            // letting it skip past visible underwater plants.
            return transparencyData[u] != 2;
        }
        return !isWater(id);
    }

    private static long pack(int cx, int cz) {
        // Full 32-bit fields, sign preserved: negative chunk coords must
        // round-trip exactly, or columns in the -x/-z quadrants decode to
        // huge positive values and get dropped from the GPU region.
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }
}

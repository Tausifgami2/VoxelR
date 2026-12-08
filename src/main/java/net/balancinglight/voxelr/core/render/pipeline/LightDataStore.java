package net.balancinglight.voxelr.core.render.pipeline;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.Map;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.world.LightSectionData;
import net.balancinglight.voxelr.util.GlUtil;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * GPU storage for per-section sky/block light data.
 *
 * <p>Two SSBOs (sky, block), each slot = 2048 bytes, indexed by the same
 * slot space. A separate {@code LightInfo} SSBO (one uint per region
 * section, indexed exactly like the spatial index) encodes for every
 * section: uniform sky/block values (used when no data is present) and a
 * data slot + presence flags.
 *
 * <p>Word layout (bit 31 = MSB):
 * <pre>
 *   [31] hasSkyData   [30] hasBlockData   [29..24] reserved
 *   [23..8] slot (16 bits, 0xFFFF = none)  [7..4] blockUniform
 *   [3..0] skyUniform
 * </pre>
 */
public final class LightDataStore {

    public static final int BINDING_SKY_LIGHT   = 16;
    public static final int BINDING_BLOCK_LIGHT = 17;
    public static final int BINDING_LIGHT_INFO  = 18;

    private static final int LIGHT_BYTES = LightSectionData.LIGHT_BYTES;
    public static final int LIGHT_BYTES_PER_SECTION = LIGHT_BYTES;
    private static final int UINTS_PER_SECTION = LIGHT_BYTES / 4;

    private int skyBuf = -1;
    private int blockBuf = -1;
    private int infoBuf = -1;
    private int infoSize = 0;
    private int bufTexSky = 0;
    private int bufTexBlock = 0;
    private int bufTexInfo = 0;

    private long capacity = 0L;
    private long maxCapacity = 0L;
    private long nextSlot = 0L;
    private final Queue<Long> freeSlots = new ArrayDeque<>(4096);

    private final Map<Long, LightSectionData> sections = new ConcurrentHashMap<>();
    private final Queue<LightSectionData> dirtyQueue = new ConcurrentLinkedQueue<>();

    private boolean initialized = false;
    private long lastWarnFrame = 0L;
    private volatile boolean infoDirty = false;

    /**
     * Pending info-word writes: section key → {cx, cy, cz, word}. A block/light
     * edit only flips a handful of sections between uniform and data, but the
     * old path re-uploaded the whole region-sized info buffer (~10 MB at high
     * render distance) and forced a full spatial rebuild. Writing just these
     * words keeps an edit O(sections touched) instead of O(region).
     * Render-thread only.
     */
    private final Map<Long, int[]> dirtyInfo = new ConcurrentHashMap<>();

    /**
     * Allocates the light buffers small and lets them grow on demand up to the
     * budget passed in (which the caller derives from {@code ssboPreallocMb}).
     * The budget is additionally clamped here by two hard ceilings: the 22-bit
     * slot field in the light-info word, and {@code GL_MAX_TEXTURE_BUFFER_SIZE}
     * (the light buffers are exposed as buffer textures). Starting small keeps
     * the baseline VRAM allocation tiny; growth was the missing piece that made
     * light die at high render distance (the black-outline bug).
     */
    public void initialize(long minCapacity, long budgetMaxSlots) {
        if (initialized) return;
        long start = Math.max(minCapacity, 16384L);
        long infoCap = 0x400000L; // 22-bit slot field
        long texCap = Math.max(16384L,
            (long) glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE) / (LIGHT_BYTES / 4L));
        long cap = Math.min(budgetMaxSlots, Math.min(infoCap, texCap));
        this.maxCapacity = Math.max(start, cap);
        allocateBuffers(Math.min(start, this.maxCapacity));
        initialized = true;
        VoxelRMod.LOGGER.info("[VoxelR] LightDataStore ready: {} slots now ({} MB/type), cap {} slots "
                + "({} MB/type; budget {} / info {} / tex {})",
                capacity, capacity * LIGHT_BYTES / (1024 * 1024), this.maxCapacity,
                this.maxCapacity * LIGHT_BYTES / (1024 * 1024),
                budgetMaxSlots, infoCap, texCap);
    }

    private void allocateBuffers(long slots) {
        if (skyBuf >= 0) glDeleteBuffers(skyBuf);
        if (blockBuf >= 0) glDeleteBuffers(blockBuf);
        skyBuf = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, skyBuf);
        glBufferData(GL_COPY_WRITE_BUFFER, slots * LIGHT_BYTES, GL_DYNAMIC_DRAW);
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_SKY_LIGHT, skyBuf);
        }
        blockBuf = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, blockBuf);
        glBufferData(GL_COPY_WRITE_BUFFER, slots * LIGHT_BYTES, GL_DYNAMIC_DRAW);
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_BLOCK_LIGHT, blockBuf);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        capacity = slots;
        // Safety: the buffers are freshly allocated — anything previously
        // uploaded would read garbage, so re-queue all sections.
        for (LightSectionData s : sections.values()) {
            markDirty(s);
        }
        if (bufTexSky != 0) wrapBufferTextures();
    }

    /**
     * Grows the light buffers to hold at least {@code needed} slots. Growth is
     * incremental with a bounded overshoot — {@code +max(64k slots, 12.5%)} —
     * rather than doubling, so a grow from e.g. 1800 MB to fit 2000 MB lands at
     * ~2050 MB instead of 3600 MB. The replacement buffers are allocated and the
     * old contents copied BEFORE the swap, so a failed allocation never destroys
     * the live light data. Slot offsets are preserved (whole-buffer copy), so no
     * section needs re-marking; only the buffer textures are re-wrapped.
     * Render-thread only (called from {@link #uploadDirty}).
     */
    private boolean grow(long needed) {
        if (capacity >= maxCapacity) return false;
        long step = Math.max(16384L, capacity / 8L); // +12.5%, min 16k slots (~64 MB total)
        long target = Math.min(maxCapacity, Math.max(needed, capacity + step));
        if (target <= capacity) return false;

        int newSky = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, newSky);
        glBufferData(GL_COPY_WRITE_BUFFER, target * LIGHT_BYTES, GL_DYNAMIC_DRAW);
        int newBlock = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, newBlock);
        glBufferData(GL_COPY_WRITE_BUFFER, target * LIGHT_BYTES, GL_DYNAMIC_DRAW);
        int err = glGetError();
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        if (err != GL_NO_ERROR) {
            glDeleteBuffers(newSky);
            glDeleteBuffers(newBlock);
            this.maxCapacity = capacity; // don't retry a size the driver rejected
            VoxelRMod.LOGGER.warn("[VoxelR] Light store grow to {} slots FAILED (0x{}); staying at {}",
                target, Integer.toHexString(err), capacity);
            return false;
        }

        long oldBytes = capacity * LIGHT_BYTES;
        if (skyBuf >= 0 && oldBytes > 0) {
            glBindBuffer(GL_COPY_READ_BUFFER, skyBuf);
            glBindBuffer(GL_COPY_WRITE_BUFFER, newSky);
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, oldBytes);
        }
        if (blockBuf >= 0 && oldBytes > 0) {
            glBindBuffer(GL_COPY_READ_BUFFER, blockBuf);
            glBindBuffer(GL_COPY_WRITE_BUFFER, newBlock);
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, oldBytes);
        }
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        int oldSky = skyBuf, oldBlock = blockBuf;
        skyBuf = newSky;
        blockBuf = newBlock;
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_SKY_LIGHT, skyBuf);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_BLOCK_LIGHT, blockBuf);
        }
        if (oldSky >= 0) glDeleteBuffers(oldSky);
        if (oldBlock >= 0) glDeleteBuffers(oldBlock);
        capacity = target;
        if (bufTexSky != 0) wrapBufferTextures();
        VoxelRMod.LOGGER.info("[VoxelR] Light store grew to {} slots ({} MB/type, cap {})",
            capacity, capacity * LIGHT_BYTES / (1024 * 1024), maxCapacity);
        return true;
    }

    /**
     * Wraps the light buffers in buffer textures. The textures are bound on
     * units 1-3 (compute path) and 16-18 (fragment paths), since the compute
     * shader only uses units 0-3 while the fragment shaders already occupy
     * units 0-15.
     */
    public void createBufferTextures() {
        if (bufTexSky != 0) { glDeleteTextures(bufTexSky); glDeleteTextures(bufTexBlock); glDeleteTextures(bufTexInfo); }
        bufTexSky = glGenTextures();
        bufTexBlock = glGenTextures();
        bufTexInfo = glGenTextures();
        wrapBufferTextures();
    }

    private void bindLightTexture(int unit, int tex, int buf) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_BUFFER, tex);
        glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, buf);
    }

    private void wrapBufferTextures() {
        if (skyBuf < 0 || blockBuf < 0) return;
        bindLightTexture(1, bufTexSky, skyBuf);
        bindLightTexture(2, bufTexBlock, blockBuf);
        bindLightTexture(16, bufTexSky, skyBuf);
        bindLightTexture(17, bufTexBlock, blockBuf);
        glActiveTexture(GL_TEXTURE0);
    }

    /**
     * Re-binds the light buffer textures to their units. Must be called
     * right before every draw/dispatch: vanilla's own rendering between
     * frames clobbers texture units 1-3 (its lightmap goes to unit 2).
     */
    public void bindForRender() {
        if (bufTexSky == 0 || skyBuf < 0) return;
        bindLightTexture(1, bufTexSky, skyBuf);
        bindLightTexture(2, bufTexBlock, blockBuf);
        bindLightTexture(16, bufTexSky, skyBuf);
        bindLightTexture(17, bufTexBlock, blockBuf);
        if (bufTexInfo != 0 && infoBuf >= 0) {
            bindLightTexture(3, bufTexInfo, infoBuf);
            bindLightTexture(18, bufTexInfo, infoBuf);
        }
        glActiveTexture(GL_TEXTURE0);
    }

    public LightSectionData getOrCreate(int cx, int cy, int cz) {
        long key = LightSectionData.packKey(cx, cy, cz);
        return sections.computeIfAbsent(key, k -> new LightSectionData(cx, cy, cz));
    }

    public LightSectionData get(int cx, int cy, int cz) {
        return sections.get(LightSectionData.packKey(cx, cy, cz));
    }

    public LightSectionData getSection(long key) {
        return sections.get(key);
    }

    public Map<Long, LightSectionData> getSections() {
        return sections;
    }

    public void markDirty(LightSectionData s) {
        if (s == null) return;
        if (!s.isQueued()) {
            s.markQueued();
            dirtyQueue.add(s);
        }
    }

    /**
     * Uploads all dirty sections. Must run on the render thread.
     * Allocates GPU slots for sections that carry any data.
     */
    public void uploadDirty() {
        if (!initialized) return;
        LightSectionData s;
        while ((s = dirtyQueue.poll()) != null) {
            s.clearQueued();
            s.clearDirty();
            boolean needsSlot = s.hasSkyData() || s.hasBlockData();
            if (!needsSlot) {
                if (s.isAllocatedOnGpu()) {
                    freeSlot(s);
                    markInfoDirty(s);
                }
                continue;
            }
            if (!s.isAllocatedOnGpu()) {
                Long recycled = freeSlots.poll();
                long slot = (recycled != null) ? recycled : nextSlot++;
                if (slot >= capacity) {
                    // Grow on demand instead of dropping the section's light
                    // (the high-render-distance black-outline bug). Content and
                    // slot offsets are preserved across the grow.
                    if (!grow(slot + 1L)) {
                        nextSlot--;
                        warnFull();
                        continue;
                    }
                }
                s.setSsboOffset(slot * LIGHT_BYTES);
                markInfoDirty(s);
            }
            long base = s.getSsboOffset();
            if (s.hasSkyData()) {
                ByteBuffer d = s.getSkyData();
                d.rewind();
                glBindBuffer(GL_COPY_WRITE_BUFFER, skyBuf);
                glBufferSubData(GL_COPY_WRITE_BUFFER, base, d);
            }
            if (s.hasBlockData()) {
                ByteBuffer d = s.getBlockData();
                d.rewind();
                glBindBuffer(GL_COPY_WRITE_BUFFER, blockBuf);
                glBufferSubData(GL_COPY_WRITE_BUFFER, base, d);
            }
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
            // The data bytes living in the sky/block SSBOs do not affect the
            // light-info buffer; only the info word (slot presence/uniforms)
            // matters. Avoid a full spatial-index rebuild for data-only uploads.
            if (s.consumeInfoChanged()) {
                markInfoDirty(s);
            }
        }
    }

    /** Records one section's info word for the next targeted write. */
    private void markInfoDirty(LightSectionData s) {
        infoDirty = true;
        dirtyInfo.put(s.key, new int[] { s.cx, s.cy, s.cz, infoWord(s) });
    }

    /** Encodes a section's info word exactly as {@link #buildLightInfo} does. */
    private int infoWord(LightSectionData s) {
        int word = (s.getSkyUniform() & 0xF) | ((s.getBlockUniform() & 0xF) << 4);
        if (s.isAllocatedOnGpu()) {
            long slot = s.getSsboOffset() / LIGHT_BYTES;
            if (slot <= 0x3FFFFFL) {
                word |= ((int) slot & 0xFFFF) << 8;
                word |= ((int) (slot >>> 16) & 0x3F) << 24;
                if (s.hasSkyData()) word |= 0x80000000;
                if (s.hasBlockData()) word |= 0x40000000;
            }
        }
        return word;
    }

    /**
     * Writes only the info words that changed since the last call. Call after
     * {@link #uploadDirty()} (and after any full rebuild, which clears the
     * pending set). Sections outside the current region are dropped — the next
     * full rebuild will place them. Returns the number of words written.
     */
    public int writeDirtyInfo(int originCx, int originCy, int originCz,
                              int sizeX, int sizeY, int sizeZ) {
        if (infoBuf < 0 || dirtyInfo.isEmpty()) return 0;
        int written = 0;
        ByteBuffer word = memAlloc(4);
        glBindBuffer(GL_COPY_WRITE_BUFFER, infoBuf);
        java.util.Iterator<Map.Entry<Long, int[]>> it = dirtyInfo.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, int[]> e = it.next();
            it.remove();
            int[] p = e.getValue();
            int dx = p[0] - originCx;
            int dy = p[1] - originCy;
            int dz = p[2] - originCz;
            if (dx < 0 || dx >= sizeX || dy < 0 || dy >= sizeY || dz < 0 || dz >= sizeZ) continue;
            int idx = ((dx * sizeZ + dz) * sizeY + dy);
            word.putInt(0, p[3]);
            glBufferSubData(GL_COPY_WRITE_BUFFER, (long) idx * 4L, word);
            written++;
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        memFree(word);
        if (dirtyInfo.isEmpty()) infoDirty = false;
        return written;
    }

    public boolean isInfoDirty() { return infoDirty || !dirtyInfo.isEmpty(); }

    private void warnFull() {
        long now = System.nanoTime();
        if (now - lastWarnFrame < 1_000_000_000L) return;
        lastWarnFrame = now;
        VoxelRMod.LOGGER.warn("[VoxelR] Light SSBO full ({} slots)! Section light dropped — raise ssboPreallocMb",
                capacity);
    }

    /** Consumes the info-dirty flag; call after the light-info buffer was rebuilt. */
    public void consumeInfoDirty() {
        infoDirty = false;
        dirtyInfo.clear();
    }

    private void freeSlot(LightSectionData s) {
        long slot = s.getSsboOffset() / LIGHT_BYTES;
        s.setSsboOffset(-1L);
        freeSlots.add(slot);
    }

    /**
     * Fills the light-info buffer for the current spatial region.
     * Caller supplies a buffer of {@code total * 4} bytes pre-filled with
     * the default word (sky=15, block=0, no slot).
     */
    public void buildLightInfo(ByteBuffer buf, int originCx, int originCy, int originCz,
                               int sizeX, int sizeY, int sizeZ) {
        for (LightSectionData s : sections.values()) {
            int dx = s.cx - originCx;
            int dz = s.cz - originCz;
            int dy = s.cy - originCy;
            if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ || dy < 0 || dy >= sizeY) continue;
            int idx = ((dx * sizeZ + dz) * sizeY + dy);
            buf.putInt(idx * 4, infoWord(s));
        }
    }

    /** Creates (or reuses, if same size) the LightInfo SSBO and binds it. Returns buffer id. */
    public int createInfoBuffer(int total) {
        if (infoBuf >= 0 && infoSize == total) {
            return infoBuf;
        }
        if (infoBuf >= 0) { glDeleteBuffers(infoBuf); }
        infoBuf = glGenBuffers();
        infoSize = total;
        glBindBuffer(GL_COPY_WRITE_BUFFER, infoBuf);
        glBufferData(GL_COPY_WRITE_BUFFER, (long) total * 4L, GL_DYNAMIC_DRAW);
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_LIGHT_INFO, infoBuf);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        if (bufTexInfo != 0) {
            bindLightTexture(3, bufTexInfo, infoBuf);
            bindLightTexture(18, bufTexInfo, infoBuf);
            glActiveTexture(GL_TEXTURE0);
        }
        return infoBuf;
    }

    public int getInfoBuffer() { return infoBuf; }
    public int getSkyBuffer() { return skyBuf; }
    public int getBlockBuffer() { return blockBuf; }

    public void removeColumn(int cx, int cz) {
        sections.values().removeIf(s -> {
            if (s.cx == cx && s.cz == cz) {
                // Clear this section's info word too: its slot is about to be
                // recycled, and a stale word would make the shader read another
                // section's light. Default word = 0 (dark, no slot), matching
                // the zero-filled rebuild buffer.
                dirtyInfo.put(s.key, new int[] { s.cx, s.cy, s.cz, 0 });
                if (s.isAllocatedOnGpu()) {
                    long slot = s.getSsboOffset() / LIGHT_BYTES;
                    if (slot < capacity) freeSlots.add(slot);
                    s.setSsboOffset(-1L);
                }
                s.free();
                return true;
            }
            return false;
        });
    }

    public int getSectionCount() { return sections.size(); }

    public void clear() {
        for (LightSectionData s : sections.values()) s.free();
        sections.clear();
        dirtyQueue.clear();
        freeSlots.clear();
        dirtyInfo.clear();
        nextSlot = 0L;
    }

    public void destroy() {
        clear();
        if (skyBuf >= 0) { glDeleteBuffers(skyBuf); skyBuf = -1; }
        if (blockBuf >= 0) { glDeleteBuffers(blockBuf); blockBuf = -1; }
        if (infoBuf >= 0) { glDeleteBuffers(infoBuf); infoBuf = -1; }
        if (bufTexSky != 0) { glDeleteTextures(bufTexSky); glDeleteTextures(bufTexBlock); glDeleteTextures(bufTexInfo); }
        bufTexSky = bufTexBlock = bufTexInfo = 0;
        infoSize = 0;
        capacity = 0L;
        initialized = false;
    }

    public long getCapacity() { return capacity; }
    public long getAllocatedSlotCount() { return nextSlot - freeSlots.size(); }
}

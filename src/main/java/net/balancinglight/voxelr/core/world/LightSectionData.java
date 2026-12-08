package net.balancinglight.voxelr.core.world;

import java.nio.ByteBuffer;
import net.minecraft.world.level.chunk.DataLayer;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * Per-chunk-section light data (sky + block) extracted from the vanilla
 * light engine. A 16x16x16 section stores 4 bits per voxel = 2048 bytes.
 *
 * <p>Buffers are null when the section's light is uniform; the uniform
 * value is then stored in {@code skyUniform}/{@code blockUniform} so only
 * genuinely varying sections consume GPU light slots.
 */
public final class LightSectionData {

    public static final int LIGHT_BYTES = 2048;
    public static final int VOXELS_PER_SECTION = 16 * 16 * 16;

    public final int cx, cy, cz;
    public final long key;

    private ByteBuffer skyData;
    private ByteBuffer blockData;

    private int skyUniform = 0;
    private int blockUniform = 0;

    private volatile boolean dirty = false;
    private volatile boolean queued = false;
    // Set when the light-info word changes (slot presence or a uniform value).
    // Data-byte-only re-uploads must NOT set this — the spatial-info buffer
    // doesn't hold the data bytes, so a data re-upload must not trigger a full
    // spatial-index rebuild.
    private volatile boolean infoChanged = false;
    // Monotonic revision bumped on ANY real change (uniform or data). The GL
    // path consumes dirty/queued/infoChanged exclusively; the RT scene watches
    // this counter to mirror data bytes into its own light buffers WITHOUT
    // stealing the GL flags. Each consumer keeps its own last-seen value.
    private volatile int dataRevision = 0;
    private long ssboOffset = -1L;

    public LightSectionData(int cx, int cy, int cz) {
        this.cx = cx;
        this.cy = cy;
        this.cz = cz;
        this.key = packKey(cx, cy, cz);
    }

    public static long packKey(int cx, int cy, int cz) {
        return (ChunkPos_pack(cx, cz) << 8) | (cy & 0xFFL);
    }

    private static long ChunkPos_pack(int x, int z) {
        return (x & 0xFFFFFFFFL) | ((long) z << 32);
    }

    public boolean setSkyUniform(int value) {
        value &= 0xF;
        boolean dataWasSet = skyData != null;
        if (skyData != null) {
            memFree(skyData);
            skyData = null;
        }
        boolean changed = dataWasSet || skyUniform != value;
        skyUniform = value;
        if (changed) {
            dirty = true;
            infoChanged = true;
            dataRevision++;
        }
        return changed;
    }

    public boolean setBlockUniform(int value) {
        value &= 0xF;
        boolean dataWasSet = blockData != null;
        if (blockData != null) {
            memFree(blockData);
            blockData = null;
        }
        boolean changed = dataWasSet || blockUniform != value;
        blockUniform = value;
        if (changed) {
            dirty = true;
            infoChanged = true;
            dataRevision++;
        }
        return changed;
    }

    public boolean setSkyData(byte[] data) {
        boolean newData = skyData == null;
        if (skyData == null) skyData = memAlloc(LIGHT_BYTES);
        else if (sameData(skyData, data)) return false;
        skyData.rewind();
        skyData.put(data, 0, LIGHT_BYTES);
        skyData.flip();
        dirty = true;
        if (newData) infoChanged = true;
        dataRevision++;
        return true;
    }

    public boolean setBlockData(byte[] data) {
        boolean newData = blockData == null;
        if (blockData == null) blockData = memAlloc(LIGHT_BYTES);
        else if (sameData(blockData, data)) return false;
        blockData.rewind();
        blockData.put(data, 0, LIGHT_BYTES);
        blockData.flip();
        dirty = true;
        if (newData) infoChanged = true;
        dataRevision++;
        return true;
    }

    private static boolean sameData(ByteBuffer buf, byte[] data) {
        buf.rewind();
        for (int i = 0; i < LIGHT_BYTES; i++) {
            if (buf.get(i) != data[i]) return false;
        }
        return true;
    }

    /**
     * Sets sky light from the vanilla light engine layer.
     * Uniform layers are compacted into {@code skyUniform} (no GPU slot
     * consumed); {@code null} means "no data" → uniform 0.
     */
    public boolean setSkyFromLayer(DataLayer layer) {
        return applyLayer(true, layer);
    }

    /** See {@link #setSkyFromLayer(DataLayer)}. */
    public boolean setBlockFromLayer(DataLayer layer) {
        return applyLayer(false, layer);
    }

    private boolean applyLayer(boolean sky, DataLayer layer) {
        if (layer == null) {
            return setUniform(sky, 0);
        }
        if (layer.isDefinitelyHomogenous()) {
            return setUniform(sky, layer.get(0, 0, 0));
        }
        byte[] raw = layer.getData();
        byte[] copy = raw.clone();
        int[] out = new int[1];
        if (isUniform(copy, out)) {
            return setUniform(sky, out[0]);
        }
        return sky ? setSkyData(copy) : setBlockData(copy);
    }

    private boolean setUniform(boolean sky, int value) {
        if (sky) {
            return setSkyUniform(value);
        }
        return setBlockUniform(value);
    }

    public boolean hasSkyData() { return skyData != null; }
    public boolean hasBlockData() { return blockData != null; }
    public int getSkyUniform() { return skyUniform; }
    public int getBlockUniform() { return blockUniform; }
    public ByteBuffer getSkyData() { return skyData; }
    public ByteBuffer getBlockData() { return blockData; }
    /** Monotonic revision of uniform+data state; increments on every change. */
    public int getDataRevision() { return dataRevision; }

    public boolean isDirty() { return dirty; }
    public void markDirty() { dirty = true; }
    public void clearDirty() { dirty = false; }

    public boolean consumeInfoChanged() {
        boolean v = infoChanged;
        infoChanged = false;
        return v;
    }

    public boolean isQueued() { return queued; }
    public void markQueued() { queued = true; }
    public void clearQueued() { queued = false; }

    public long getSsboOffset() { return ssboOffset; }
    public void setSsboOffset(long offset) { this.ssboOffset = offset; }
    public boolean isAllocatedOnGpu() { return ssboOffset >= 0L; }

    /** Uniform check: all 4096 nibbles identical? */
    public static boolean isUniform(byte[] data, int[] outValue) {
        int first = data[0] & 0xF;
        if (data[0] != data[1] && first != (data[0] >> 4)) {
            outValue[0] = -1;
            return false;
        }
        for (int i = 0; i < LIGHT_BYTES; i++) {
            int lo = data[i] & 0xF;
            int hi = (data[i] >> 4) & 0xF;
            if (lo != first || hi != first) {
                outValue[0] = -1;
                return false;
            }
        }
        outValue[0] = first;
        return true;
    }

    public void free() {
        if (skyData != null) { memFree(skyData); skyData = null; }
        if (blockData != null) { memFree(blockData); blockData = null; }
        dirty = false;
        queued = false;
        infoChanged = false;
    }
}

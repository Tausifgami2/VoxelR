package net.balancinglight.voxelr.core.world;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * One 16x16x16 section of the sparse voxel grid.
 *
 * Block data is off-heap (LWJGL ByteBuffer) — 260k+ sections each holding a
 * short[4096] would hammer the GC.
 *
 * The CPU copy uses the same packed layout as the GPU: ~2084 B when the
 * section has <=16 distinct ids (almost all terrain), raw 8192 B "spill"
 * when it has more. Byte layout:
 *   [ 0..   3] palette count, 1..16 (spill is tracked by the packed flag, not here)
 *   [ 4..  35] 16 x u16 palette entries
 *   [36..2083] 4096 x 4-bit indices, even cell = low nibble, odd = high
 */
public final class ChunkNode {

    public static final int BLOCKS_PER_NODE = 16 * 16 * 16;
    /** Raw/spill payload: 4096 shorts. */
    public static final int BYTES_PER_NODE = BLOCKS_PER_NODE * 2;

    public static final int PALETTE_HEADER_BYTES  = 4;
    public static final int PALETTE_TABLE_BYTES   = 16 * 2;
    public static final int PALETTE_INDEX_BYTES   = BLOCKS_PER_NODE / 2;
    public static final int PALETTE_SLOT_BYTES    =
        PALETTE_HEADER_BYTES + PALETTE_TABLE_BYTES + PALETTE_INDEX_BYTES; // 2084
    public static final int PALETTE_SLOT_UINTS    = PALETTE_SLOT_BYTES / 4; // 521
    /** A spill node needs 8192 B, so it grabs 4 consecutive GPU slots. */
    public static final int RAW_SPILL_SLOTS       = 4;
    /** 4-bit indices, so the palette can't exceed 16. */
    public static final int MAX_PALETTE           = 16;

    private static final int PALETTE_TABLE_OFF = PALETTE_HEADER_BYTES;
    private static final int INDEX_OFF         = PALETTE_HEADER_BYTES + PALETTE_TABLE_BYTES;

    public final int cx, cy, cz;

    /** Offset into the block SSBO, -1 = not uploaded. */
    private volatile long ssboOffset = -1L;

    /** GPU slots this node owns: 1 packed/air, 4 for a spill. */
    private volatile int slotSpan = 1;

    private volatile long boxBase = -1L;

    private final AtomicBoolean dirty = new AtomicBoolean(false);

    // when uniform the whole section is uniformBlockId and blockData is null
    private volatile boolean uniform = true;
    private volatile short uniformBlockId = 0;
    private volatile int solidBlockCount = 0;

    /** Topmost non-air Y in world space, filled in once at upload by the
     *  heightmap. -1 = measured and all air, MIN_VALUE = not measured yet. */
    private volatile int cachedTopY = Integer.MIN_VALUE;
    /** Same, but water/cutout don't count (the ray's post-water landing floor). */
    private volatile int cachedOpaqueTopY = Integer.MIN_VALUE;

    /** Off-heap block data; null while uniform. packed picks 2084 B palette vs
     *  8192 B raw spill. */
    private ByteBuffer blockData = null;
    private volatile boolean packed = true;

    /** Baked biome tint for this section's chunk column, shared by every
     *  section in that column. */
    private volatile short[] columnTint;

    private int foliageColor = 0xFF6AAF35;
    private int grassColor = 0xFF7CBD49;
    private int waterColor = 0xFF2E6EB5;
    private int dryFoliageColor = 0xFFB6603A;

    public ChunkNode(int cx, int cy, int cz) {
        this.cx = cx;
        this.cy = cy;
        this.cz = cz;
    }

    // ---- block data (packed palette, raw spill fallback) ----

    public void setBlock(int lx, int ly, int lz, short blockId) {
        if (uniform && blockId == uniformBlockId) return;
        ensurePacked();

        int i = localIndex(lx, ly, lz);
        short old = packed ? decodePacked(i) : blockData.getShort(i * 2);
        if (old == blockId && !uniform) return;
        if (old == blockId) {
            // same value but we're mid-way to non-uniform; nothing to change
            return;
        }

        if (!packed) {
            blockData.putShort(i * 2, blockId);
        } else {
            int k = paletteIndexOf(blockId);
            if (k < 0) {
                int pc = blockData.getInt(0);
                if (pc < MAX_PALETTE) {
                    blockData.putShort(PALETTE_TABLE_OFF + pc * 2, blockId);
                    blockData.putInt(0, pc + 1);
                    k = pc;
                } else {
                    spillToRaw();
                    blockData.putShort(i * 2, blockId);
                    k = -1;
                }
            }
            if (k >= 0) writeIndex(i, k);
        }

        if (old == 0 && blockId != 0) solidBlockCount++;
        else if (old != 0 && blockId == 0) solidBlockCount--;

        dirty.set(true);
        boxBase = -1L;
        if (uniform) uniform = false;

        if (solidBlockCount == 0) {
            uniform = true;
            uniformBlockId = 0;
            freeBlockData();
        }
    }

    /**
     * Bulk load: replaces the payload from 4096 ids indexed
     * {@code (ly<<8)|(lz<<4)|lx}. Builds the palette in one pass — a lot
     * cheaper than 4096 {@link #setBlock} calls.
     */
    public void setBlockIds(short[] ids) {
        if (blockData != null) { memFree(blockData); blockData = null; }
        packed = true;
        cachedTopY = Integer.MIN_VALUE;
        cachedOpaqueTopY = Integer.MIN_VALUE;

        short[] pal = new short[MAX_PALETTE];
        int pc = 0;
        int solid = 0;
        boolean tooMany = false;
        for (int i = 0; i < BLOCKS_PER_NODE; i++) {
            short s = ids[i];
            if (s != 0) solid++;
            boolean found = false;
            for (int k = 0; k < pc; k++) {
                if (pal[k] == s) { found = true; break; }
            }
            if (!found) {
                if (pc < MAX_PALETTE) pal[pc++] = s;
                else tooMany = true;
            }
        }
        solidBlockCount = solid;

        if (solid == 0) {
            uniform = true;
            uniformBlockId = 0;
            return;
        }
        if (pc == 1 && !tooMany) {
            uniform = true;
            uniformBlockId = pal[0];
            return;
        }

        uniform = false;
        boxBase = -1L;
        if (!tooMany) {
            ByteBuffer b = memAlloc(PALETTE_SLOT_BYTES);
            b.putInt(0, pc);
            for (int k = 0; k < MAX_PALETTE; k++) {
                b.putShort(PALETTE_TABLE_OFF + k * 2, k < pc ? pal[k] : (short) 0);
            }
            for (int i = 0; i < PALETTE_INDEX_BYTES; i++) b.put(INDEX_OFF + i, (byte) 0);
            for (int i = 0; i < BLOCKS_PER_NODE; i++) {
                short s = ids[i];
                int k = 0;
                for (int kk = 0; kk < pc; kk++) { if (pal[kk] == s) { k = kk; break; } }
                int off = INDEX_OFF + (i >> 1);
                int by = b.get(off) & 0xFF;
                if ((i & 1) == 0) by = (by & 0xF0) | (k & 0x0F);
                else by = (by & 0x0F) | ((k & 0x0F) << 4);
                b.put(off, (byte) by);
            }
            blockData = b;
            packed = true;
        } else {
            ByteBuffer b = memAlloc(BYTES_PER_NODE);
            for (int i = 0; i < BLOCKS_PER_NODE; i++) b.putShort(i * 2, ids[i]);
            blockData = b;
            packed = false;
        }
    }

    public short getBlock(int lx, int ly, int lz) {
        if (uniform) return uniformBlockId;
        if (blockData == null) return 0;
        int i = localIndex(lx, ly, lz);
        if (!packed) return blockData.getShort(i * 2);
        return decodePacked(i);
    }

    /** Expands this node into the raw 4096-short (8192 B) view; {@code out}
     *  must have room for {@link #BYTES_PER_NODE}. Used by the GPU upload,
     *  heightmap, RT snapshot and the palette packer. */
    public void materializeRaw(ByteBuffer out) {
        if (uniform) {
            short id = uniformBlockId;
            for (int i = 0; i < BLOCKS_PER_NODE; i++) out.putShort(i * 2, id);
            return;
        }
        if (blockData == null) {
            for (int i = 0; i < BLOCKS_PER_NODE; i++) out.putShort(i * 2, (short) 0);
            return;
        }
        if (!packed) {
            memCopy(memAddress(blockData), memAddress(out), BYTES_PER_NODE);
            return;
        }
        for (int i = 0; i < BLOCKS_PER_NODE; i++) out.putShort(i * 2, decodePacked(i));
    }

    public boolean isUniform() { return uniform; }
    public short getUniformBlockId() { return uniformBlockId; }

    public boolean isAir() { return uniform && uniformBlockId == 0; }
    public int getSolidBlockCount() { return solidBlockCount; }

    /** 1 when uniform, palette size when packed, >16 when spilled. */
    public int distinctStateCount() {
        if (uniform || blockData == null) return 1;
        if (packed) return blockData.getInt(0);
        return MAX_PALETTE + 1;
    }

    /** CPU bytes this section currently holds; 0 when uniform. */
    public int storageBytes() {
        if (blockData == null) return 0;
        return packed ? PALETTE_SLOT_BYTES : BYTES_PER_NODE;
    }

    public long getSsboOffset() { return ssboOffset; }
    public void setSsboOffset(long offset) { this.ssboOffset = offset; }
    public boolean isAllocatedOnGpu() { return ssboOffset >= 0; }

    public int getSlotSpan() { return slotSpan; }
    public void setSlotSpan(int span) { this.slotSpan = Math.max(1, span); }

    public long getBoxBase() { return boxBase; }
    public void setBoxBase(long base) { this.boxBase = base; }
    public boolean hasBoxBase() { return boxBase >= 0; }

    public boolean isDirty() { return dirty.get(); }

    public int getCachedTopY() { return cachedTopY; }
    public void setCachedTopY(int y) { this.cachedTopY = y; }
    public int getCachedOpaqueTopY() { return cachedOpaqueTopY; }
    public void setCachedOpaqueTopY(int y) { this.cachedOpaqueTopY = y; }
    public void clearDirty() { dirty.set(false); }
    public void markDirty() { dirty.set(true); }

    public void compactUniform() {
        if (uniform) return;
        if (blockData == null) { uniform = true; uniformBlockId = 0; return; }
        if (packed) {
            if (blockData.getInt(0) == 1) {
                uniform = true;
                uniformBlockId = blockData.getShort(PALETTE_TABLE_OFF);
                freeBlockData();
            }
            return;
        }
        int cnt = solidBlockCount;
        if (cnt == 0) {
            uniform = true;
            uniformBlockId = 0;
            freeBlockData();
            return;
        }
        if (cnt != BLOCKS_PER_NODE) return;
        short first = blockData.getShort(0);
        for (int i = 1; i < BLOCKS_PER_NODE; i++) {
            if (blockData.getShort(i * 2) != first) return;
        }
        uniform = true;
        uniformBlockId = first;
        freeBlockData();
    }

    public void freeBlockData() {
        if (blockData != null) {
            memFree(blockData);
            blockData = null;
        }
        packed = true;
    }

    public short[] getColumnTint() { return columnTint; }
    public void setColumnTint(short[] t) { this.columnTint = t; }

    public int getFoliageColor() { return foliageColor; }
    public int getGrassColor()   { return grassColor; }
    public int getWaterColor()   { return waterColor; }
    public int getDryFoliageColor() { return dryFoliageColor; }

    public void setBiomeColors(int foliage, int grass, int water, int dryFoliage) {
        this.foliageColor = foliage;
        this.grassColor = grass;
        this.waterColor = water;
        this.dryFoliageColor = dryFoliage;
    }

    private void ensurePacked() {
        if (blockData != null) return;
        ByteBuffer b = memAlloc(PALETTE_SLOT_BYTES);
        b.putInt(0, 1);
        b.putShort(PALETTE_TABLE_OFF, uniformBlockId);
        for (int k = 1; k < MAX_PALETTE; k++) b.putShort(PALETTE_TABLE_OFF + k * 2, (short) 0);
        for (int i = 0; i < PALETTE_INDEX_BYTES; i++) b.put(INDEX_OFF + i, (byte) 0);
        blockData = b;
        packed = true;
        solidBlockCount = (uniformBlockId != 0) ? BLOCKS_PER_NODE : 0;
    }

    private void spillToRaw() {
        ByteBuffer b = memAlloc(BYTES_PER_NODE);
        for (int i = 0; i < BLOCKS_PER_NODE; i++) b.putShort(i * 2, decodePacked(i));
        memFree(blockData);
        blockData = b;
        packed = false;
    }

    private int paletteIndexOf(short id) {
        int pc = blockData.getInt(0);
        for (int k = 0; k < pc; k++) {
            if (blockData.getShort(PALETTE_TABLE_OFF + k * 2) == id) return k;
        }
        return -1;
    }

    private short decodePacked(int cell) {
        int k = readIndex(cell);
        return blockData.getShort(PALETTE_TABLE_OFF + k * 2);
    }

    private int readIndex(int cell) {
        int b = blockData.get(INDEX_OFF + (cell >> 1)) & 0xFF;
        return ((cell & 1) == 0) ? (b & 0x0F) : ((b >> 4) & 0x0F);
    }

    private void writeIndex(int cell, int k) {
        int off = INDEX_OFF + (cell >> 1);
        int b = blockData.get(off) & 0xFF;
        if ((cell & 1) == 0) b = (b & 0xF0) | (k & 0x0F);
        else b = (b & 0x0F) | ((k & 0x0F) << 4);
        blockData.put(off, (byte) b);
    }

    /** 64-bit occupancy mask, 1 bit per 4x4x4 sub-block. Bit index is
     *  {@code (ly/4)*16 + (lz/4)*4 + (lx/4)}, set if the sub-block has any
     *  non-air. */
    public long computeOccupancyMask() {
        if (uniform) {
            return uniformBlockId != 0 ? -1L : 0L;
        }
        if (blockData == null) return 0L;
        long mask = 0L;
        for (int sy = 0; sy < 4; sy++) {
            int ly = sy * 4;
            for (int sz = 0; sz < 4; sz++) {
                int lz = sz * 4;
                for (int sx = 0; sx < 4; sx++) {
                    int lx = sx * 4;
                    int subIdx = sy * 16 + sz * 4 + sx;
                    boolean hasBlock = false;
                    outer:
                    for (int dy = 0; dy < 4; dy++) {
                        for (int dz = 0; dz < 4; dz++) {
                            for (int dx = 0; dx < 4; dx++) {
                                int idx = ((ly + dy) << 8) | ((lz + dz) << 4) | (lx + dx);
                                short s = packed ? decodePacked(idx) : blockData.getShort(idx * 2);
                                if (s != 0) { hasBlock = true; break outer; }
                            }
                        }
                    }
                    if (hasBlock) mask |= (1L << subIdx);
                }
            }
        }
        return mask;
    }

    private static int localIndex(int lx, int ly, int lz) {
        return (ly << 8) | (lz << 4) | lx;
    }

    @Override
    public String toString() {
        return String.format("ChunkNode[%d,%d,%d, uniform=%s, gpu=%s, dirty=%s]",
                cx, cy, cz, uniform, isAllocatedOnGpu(), isDirty());
    }
}

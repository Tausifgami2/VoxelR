package net.balancinglight.voxelr.vk;

/** CPU accessor over the shared GL block-shape tables (the same int[]/float[]
 *  BlockShapeData uploads as SSBO bindings 7/8 and voxel.comp reads via
 *  shapeOffsets[bi] / shapeData[off]).
 *
 *  Semantics are identical to the GL path:
 *    offsets[id] == -1   -> full cube (or air) -> ONE block-sized AABB primitive
 *    offsets[id] >= 0    -> AABB shaped block; data[off] = n, then n x
 *                           {minX,minY,minZ,maxX,maxY,maxZ,faceMask}
 *    offsets[id] < -1    -> triangle (cross) block; triBase = -off - 2;
 *                           data[triBase] = n, data[triBase+1] = flags, then n x
 *                           {v0x,v0y,v0z,u0,v0, v1x,v1y,v1z,u1,v1, v2x,v2y,v2z,u2,v2}
 */
public final class VkShapeData {

    public static final int SHAPE_FULL = 0;
    public static final int SHAPE_AABB = 1;
    public static final int SHAPE_TRI  = 2;

    public static final int AABB_FLOATS = 7;
    public static final int TRI_FLOATS  = 15;

    private int[]   offsets;
    private float[] data;

    public void set(int[] offsets, float[] data) {
        this.offsets = offsets;
        this.data = data;
    }

    public boolean hasData() { return offsets != null && data != null; }

    public int[] offsets() { return offsets; }
    public float[] data() { return data; }

    public int kind(int blockId) {
        if (offsets == null || blockId < 0 || blockId >= offsets.length) return SHAPE_FULL;
        int o = offsets[blockId];
        if (o >= 0) return SHAPE_AABB;
        if (o < -1) return SHAPE_TRI;
        return SHAPE_FULL;
    }

    // ---- AABB shaped blocks -------------------------------------------------

    public int aabbCount(int blockId) {
        int o = offsets[blockId];
        if (o < 0) return 0;
        return (int) data[o];
    }

    /** First float of box `index` (minX); 7 consecutive floats: minX..maxZ,mask. */
    public int aabbDataOffset(int blockId, int index) {
        return offsets[blockId] + 1 + index * AABB_FLOATS;
    }

    public void aabbAt(int blockId, int index, float[] out, int off) {
        int base = aabbDataOffset(blockId, index);
        for (int i = 0; i < AABB_FLOATS; i++) out[off + i] = data[base + i];
    }

    // ---- Triangle (cross) blocks -------------------------------------------

    public int triCount(int blockId) {
        int o = offsets[blockId];
        if (o > -2) return 0;
        return (int) data[-o - 2];
    }

    public float triFlags(int blockId) {
        int o = offsets[blockId];
        if (o > -2) return 0f;
        return data[-o - 2 + 1];
    }

    /** First float of triangle `index` (v0x); TRI_FLOATS consecutive floats. */
    public int triDataOffset(int blockId, int index) {
        return -offsets[blockId] - 2 + 2 + index * TRI_FLOATS;
    }

    public void triAt(int blockId, int index, float[] out, int off) {
        int base = triDataOffset(blockId, index);
        for (int i = 0; i < TRI_FLOATS; i++) out[off + i] = data[base + i];
    }
}
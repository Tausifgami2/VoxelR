package net.balancinglight.voxelr.core.render.pipeline;

import net.balancinglight.voxelr.core.world.ChunkNode;
import org.lwjgl.system.MemoryUtil;

/**
 * Packs a 16x16x16 node's 4096 block-state ids into a 2084-byte palette slot.
 *
 * <p>Layout (byte offsets within the slot):
 * <pre>
 *   [  0 ..   3] header: uint palette count, 1..16. A 0 here marks a raw spill
 *                  node, whose 8192 B payload starts at byte 4.
 *   [  4 ..  35] 16 x uint16 palette entries (entry k at byte 4 + k*2)
 *   [ 36 .. 2083] 4096 x 4-bit indices, two per byte
 *                  even cell index -> LOW nibble, odd cell index -> HIGH nibble
 * </pre>
 *
 * <p>The slot is self-describing on purpose: the shader decides packed vs raw
 * from this header alone, so the block payload can never disagree with a flag
 * held in a separate buffer.
 *
 * <p>A node qualifies when it holds at most 16 distinct block states. Nodes
 * above that are left to {@link #encodeRaw} and are never packed here.
 *
 * <p>The shader mirrors this exactly in {@code readBlockId}; any change to one
 * side must be mirrored in {@link #verify}.
 */
public final class NodePalettizer {

    /** Byte offset of the palette table (past the 4-byte header). */
    public static final int PALETTE_TABLE_OFF = ChunkNode.PALETTE_HEADER_BYTES;

    /** Byte offset of the 4-bit index array. */
    public static final int INDEX_OFF = ChunkNode.PALETTE_HEADER_BYTES + ChunkNode.PALETTE_TABLE_BYTES;

    /** Total packed stride per node, in bytes. */
    public static final int PACKED_STRIDE_BYTES = ChunkNode.PALETTE_SLOT_BYTES;

    /** Max distinct block states representable by a 4-bit index. */
    public static final int MAX_PALETTE = 16;

    private static int mismatchCount = 0;
    private static int checkedCount = 0;
    private static final int MAX_SELF_CHECKS = 64;

    private static int packedCount = 0;
    private static int rawCount = 0;

    private NodePalettizer() {}

    /**
     * Counts distinct block states in a node, treating a uniform node as a
     * single distinct state.
     */
    public static int distinctStates(ChunkNode node) {
        return node.distinctStateCount();
    }

    /**
     * Counts distinct block states in an explicit source buffer.
     *
     * <p>{@code src} is the upload path's source of truth, which is not always
     * the node's own block data: uniform nodes have theirs freed before upload,
     * and some builds pass filtered data. Both the packed and legacy paths must
     * encode this same buffer, otherwise the two disagree on block ids.
     *
     * @param src 4096 shorts, or null for a uniform node
     */
    public static int distinctStates(java.nio.ShortBuffer src) {
        if (src == null) return 1;
        return distinctStates(src, 0, ChunkNode.BLOCKS_PER_NODE);
    }

    /** Distinct states over {@code count} cells starting at {@code from}. */
    public static int distinctStates(java.nio.ShortBuffer src, int from, int count) {
        if (src == null) return 1;
        // Linear probe over a tiny 16-entry table. A HashSet here would
        // allocate once per node across hundreds of thousands of uploads.
        short[] seen = new short[MAX_PALETTE];
        int n = 0;
        for (int i = from; i < from + count; i++) {
            short s = src.get(i);
            boolean found = false;
            for (int k = 0; k < n; k++) {
                if (seen[k] == s) { found = true; break; }
            }
            if (!found) {
                if (n == MAX_PALETTE) return MAX_PALETTE + 1; // bail early, too many
                seen[n++] = s;
            }
        }
        return n;
    }

    /**
     * Encodes into the 2084-byte slot at {@code dstAddr} from an explicit
     * source buffer.
     *
     * @param src        4096 shorts of block ids, or null for a uniform node
     * @param uniformId  value used for every cell when {@code src} is null
     * @return the palette count written (1..16), or 0 if the node exceeds
     *         {@link #MAX_PALETTE} distinct states and must go raw.
     */
    public static int encode(ChunkNode node, long dstAddr, java.nio.ShortBuffer src, short uniformId) {
        if (distinctStates(src) > MAX_PALETTE) return 0;

        short[] palette = new short[MAX_PALETTE];
        int pc = 0;

        if (src == null) {
            // Uniform node: one palette entry, every cell indexes it.
            palette[0] = uniformId;
            pc = 1;
        } else {
            for (int i = 0; i < ChunkNode.BLOCKS_PER_NODE && pc < MAX_PALETTE; i++) {
                short s = src.get(i);
                boolean found = false;
                for (int k = 0; k < pc; k++) {
                    if (palette[k] == s) { found = true; break; }
                }
                if (!found) palette[pc++] = s;
            }
        }

        for (int k = 0; k < MAX_PALETTE; k++) {
            MemoryUtil.memPutShort(dstAddr + PALETTE_TABLE_OFF + k * 2L, k < pc ? palette[k] : (short) 0);
        }
        MemoryUtil.memPutInt(dstAddr, pc);

        long indexBase = dstAddr + INDEX_OFF;
        for (int i = 0; i < ChunkNode.BLOCKS_PER_NODE; i++) {
            short s = (src == null) ? uniformId : src.get(i);
            int ix = 0;
            for (int k = 0; k < pc; k++) {
                if (palette[k] == s) { ix = k; break; }
            }
            long pos = indexBase + (i >> 1);
            if ((i & 1) == 0) {
                MemoryUtil.memPutByte(pos, (byte) (ix & 0x0F));
            } else {
                byte cur = MemoryUtil.memGetByte(pos);
                MemoryUtil.memPutByte(pos, (byte) ((cur & 0x0F) | ((ix & 0x0F) << 4)));
            }
        }

        packedCount++;
        verify(node, dstAddr, pc, src, uniformId);
        return pc;
    }

    /** Raw spill from an explicit source buffer; see {@link #encode}. */
    public static void encodeRaw(ChunkNode node, long dstAddr, java.nio.ShortBuffer src, short uniformId) {
        MemoryUtil.memPutInt(dstAddr, 0);
        long payload = dstAddr + ChunkNode.PALETTE_HEADER_BYTES;
        if (src == null) {
            for (int i = 0; i < ChunkNode.BLOCKS_PER_NODE; i++) {
                MemoryUtil.memPutShort(payload + i * 2L, uniformId);
            }
        } else {
            for (int i = 0; i < ChunkNode.BLOCKS_PER_NODE; i++) {
                MemoryUtil.memPutShort(payload + i * 2L, src.get(i));
            }
        }
        rawCount++;
    }

    /**
     * Decodes the slot exactly as the shader does and compares against the
     * node's source data. Any disagreement means the shader will read wrong
     * block ids, so it is counted and logged loudly rather than thrown.
     * Bounded to the first {@link #MAX_SELF_CHECKS} nodes to keep init cheap.
     */
    private static void verify(ChunkNode node, long dstAddr, int pc, java.nio.ShortBuffer sb, short uniformId) {
        if (checkedCount >= MAX_SELF_CHECKS) return;
        checkedCount++;

        for (int cell = 0; cell < ChunkNode.BLOCKS_PER_NODE; cell++) {
            int idxByte = INDEX_OFF + (cell >> 1);
            int nib = cell & 1;
            int w = MemoryUtil.memGetInt(dstAddr + (idxByte & ~3));
            int idx = (w >>> (((idxByte & 3) * 8) + nib * 4)) & 0x0F;

            // Palette entry `idx` lives at PALETTE_TABLE_OFF + idx*2. Reading a
            // uint grabs entries 2k and 2k+1, so the containing uint starts at
            // PALETTE_TABLE_OFF + (idx>>1)*4 -- the *4 is required, since a uint
            // is 4 bytes, not 1. This matches the shader's
            // `base + 1u + (pidx >> 1u)` (uint index, not byte index).
            int pw = MemoryUtil.memGetInt(dstAddr + ChunkNode.PALETTE_HEADER_BYTES + (idx >> 1) * 4);
            int decoded = (pw >>> ((idx & 1) * 16)) & 0xFFFF;

            short expect = (sb == null) ? uniformId : sb.get(cell);
            if (decoded != (expect & 0xFFFF)) {
                mismatchCount++;
                if (mismatchCount <= 8) {
                    net.balancinglight.voxelr.VoxelRMod.LOGGER.error(
                        "[VoxelR][palette] ENCODE MISMATCH cell={} decoded={} expected={} pc={}",
                        cell, decoded, expect & 0xFFFF, pc);
                }
                return;
            }
        }
    }

    public static int getMismatchCount() { return mismatchCount; }
    public static int getCheckedCount()  { return checkedCount; }
    public static int getPackedCount()   { return packedCount; }
    public static int getRawCount()      { return rawCount; }
}

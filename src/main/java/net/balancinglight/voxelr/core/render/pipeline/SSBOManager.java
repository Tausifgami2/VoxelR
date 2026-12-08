package net.balancinglight.voxelr.core.render.pipeline;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.world.ChunkNode;
import net.balancinglight.voxelr.util.GlUtil;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.Queue;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL43.*;

public final class SSBOManager {

    public static final int BINDING_VOXEL_DATA  = 0;
    public static final int BINDING_VOXEL_DATA1 = 2;
    public static final int BINDING_NODE_META   = 1;
    public static final int ADDITIONAL_PAIR_BASE_BINDING = 10;
    public static final int MAX_SSBO_PAIRS = 4;

    public static final int BUF_TEX_UNIT_VD0_PAIR0_BUF0 = 1;
    public static final int BUF_TEX_UNIT_VD0_PAIR0_BUF1 = 2;

    private static final int NODE_META_STRIDE = 4 * Integer.BYTES;

    private int[][] voxelSsboIds;
    private int metaSsboId   = -1;
    private int numPairs;

    private int[][] bufTexVoxelIds;
    private int     bufTexOccupancyMasksId;

    private long capacityNodes;
    private long slotsPerBuffer;
    private long ssboSizeBytes;

    private final Queue<Long> freeSlots = new ArrayDeque<>(4096);
    private long nextSlot = 0L;
    private long allocatedNodes = 0L;

    /**
     * Palette packing is compute-path only. The legacy fragment shaders still
     * hardcode the 8192 B stride, so the renderer clears this flag when the
     * march runs on a fragment variant rather than corrupting their reads.
     */
    private boolean paletteEnabled = false;
    private boolean packedStatsLogged = false;

    /** Device slot stride in bytes. Single source of truth for all slot math. */
    public int slotBytes() {
        return paletteEnabled ? ChunkNode.PALETTE_SLOT_BYTES : ChunkNode.BYTES_PER_NODE;
    }

    public boolean isPaletteEnabled() { return paletteEnabled; }

    /** Set once at init, before any allocation happens. */
    public void setPaletteEnabled(boolean enabled) { this.paletteEnabled = enabled; }

    private ByteBuffer metaBuf = null;
    private ByteBuffer packedStaging = null;

    private boolean initialized = false;
    private long lastFullWarningFrame = -1L;

    public void initialize() {
        if (initialized) return;

        long driverLimit = glGetInteger(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
        if (driverLimit <= 0) {
            long texBufBytes = (long) glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE) * 4L;
            driverLimit = Math.min(texBufBytes,
                VoxelRConfig.get().ssboPreallocMb * 1024L * 1024L);
        }
        long configBytes = VoxelRConfig.get().ssboPreallocMb * 1024L * 1024L;

        int maxPairsFromBindings;
        if (GlUtil.SSBO_ENABLED) {
            int maxBindings = glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS);
            maxPairsFromBindings = 1;
            if (maxBindings > ADDITIONAL_PAIR_BASE_BINDING) {
                maxPairsFromBindings += (maxBindings - ADDITIONAL_PAIR_BASE_BINDING) / 2;
            }
        } else {
            maxPairsFromBindings = Math.min(4, MAX_SSBO_PAIRS);
        }

        numPairs = Math.min(maxPairsFromBindings, MAX_SSBO_PAIRS);
        int slotB = slotBytes();
        long perBufBytes = Math.min(driverLimit, configBytes / (numPairs * 2L));
        slotsPerBuffer = perBufBytes / slotB;
        perBufBytes = slotsPerBuffer * slotB; // round down

        capacityNodes = numPairs * slotsPerBuffer * 2L;
        ssboSizeBytes = capacityNodes * slotB;

        VoxelRMod.LOGGER.info("[VoxelR] Allocating {} SSBO pair(s) — {} MB total / {} MB config ({} nodes, {} slots/buf, {} MB/buf, driver limit {} MB, stride {} B{})",
                numPairs, ssboSizeBytes / (1024*1024), configBytes / (1024*1024),
                capacityNodes, slotsPerBuffer, perBufBytes / (1024*1024), driverLimit / (1024*1024),
                slotB, paletteEnabled ? " PALETTE" : "");

        voxelSsboIds = new int[numPairs][2];
        for (int p = 0; p < numPairs; p++) {
            for (int b = 0; b < 2; b++) {
                int id = glGenBuffers();
                glBindBuffer(GL_COPY_WRITE_BUFFER, id);
                glBufferData(GL_COPY_WRITE_BUFFER, perBufBytes, GL_DYNAMIC_DRAW);
                if (GlUtil.SSBO_ENABLED) {
                    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, getBinding(p, b), id);
                }
                voxelSsboIds[p][b] = id;
            }
        }

        bufTexVoxelIds = new int[numPairs][2];
        bufTexOccupancyMasksId = 0;

        long metaSize = capacityNodes * NODE_META_STRIDE;
        metaSsboId = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, metaSsboId);
        glBufferData(GL_COPY_WRITE_BUFFER, metaSize, GL_DYNAMIC_DRAW);
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_NODE_META, metaSsboId);
        }

        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        metaBuf = MemoryUtil.memAlloc(NODE_META_STRIDE);
        initialized = true;
        VoxelRMod.LOGGER.info("[VoxelR] SSBOs ready: {} pairs, {} total nodes", numPairs, capacityNodes);
    }

    private int getBinding(int pairIdx, int bufIdx) {
        if (pairIdx == 0) {
            return bufIdx == 0 ? BINDING_VOXEL_DATA : BINDING_VOXEL_DATA1;
        }
        return ADDITIONAL_PAIR_BASE_BINDING + (pairIdx - 1) * 2 + bufIdx;
    }

    public long allocateSlot(ChunkNode node) {
        return allocateSlot(node, node.distinctStateCount() > NodePalettizer.MAX_PALETTE);
    }

    /**
     * @param src upload source of truth (null = uniform node), so span sizing
     *            matches what {@link #uploadNode} will actually encode.
     */
    public long allocateSlot(ChunkNode node, ShortBuffer src) {
        return allocateSlot(node, paletteEnabled && NodePalettizer.distinctStates(src) > NodePalettizer.MAX_PALETTE);
    }

    private long allocateSlot(ChunkNode node, boolean needsSpan) {
        if (!initialized) throw new IllegalStateException("SSBOManager not initialized");

        // A raw spill node needs 8192 contiguous bytes = 4 consecutive slots.
        // Spans are only ever taken from the bump pointer: recycling 4 slots
        // from freeSlots could return non-adjacent indices and the shader's
        // span read would cross into a neighbour's data.
        int slots = needsSpan ? ChunkNode.RAW_SPILL_SLOTS : 1;

        long slot;
        if (needsSpan) {
            // The shader addresses a raw node as base..base+2048 within the
            // single buffer that owns the base slot (it has no way to express
            // "continue in the next SSBO"). A span that straddled a buffer
            // boundary would read the wrong buffer for the upper cells, so skip
            // forward to the next buffer when the tail is too short.
            long bufStart = (nextSlot / slotsPerBuffer) * slotsPerBuffer;
            if (bufStart + slotsPerBuffer - nextSlot < ChunkNode.RAW_SPILL_SLOTS) {
                nextSlot = bufStart + slotsPerBuffer; // start of the next buffer
            }
            slot = nextSlot;
            nextSlot += ChunkNode.RAW_SPILL_SLOTS;
        } else {
            Long recycled = freeSlots.poll();
            slot = (recycled != null) ? recycled : nextSlot++;
        }

        if (slot + slots > capacityNodes) {
            while (nextSlot < slot + slots) {
                if (!grow()) {
                    nextSlot = slot;
                    long now = System.nanoTime();
                    if (now - lastFullWarningFrame > 1_000_000_000L) {
                        lastFullWarningFrame = now;
                        VoxelRMod.LOGGER.warn("[VoxelR] SSBO full! Cannot allocate node ({},{},{})",
                                node.cx, node.cy, node.cz);
                    }
                    return -1L;
                }
            }
        }

        long byteOffset = slot * slotBytes();
        node.setSsboOffset(byteOffset);
        node.setSlotSpan(slots);
        allocatedNodes++;
        int flags = 1 | (node.getSolidBlockCount() << 16);
        writeNodeMeta(slot, node.cx, node.cy, node.cz, flags);
        return byteOffset;
    }

    private boolean grow() {
        if (numPairs >= MAX_SSBO_PAIRS) return false;
        int slotB = slotBytes();
        long perBufBytes = slotsPerBuffer * slotB;
        long usedBytes = capacityNodes * slotB;
        long configBytes = VoxelRConfig.get().ssboPreallocMb * 1024L * 1024L;
        if (usedBytes + perBufBytes * 2 > configBytes) return false;

        int newPairIdx = numPairs;
        int nextBind0 = getBinding(newPairIdx, 0);
        int nextBind1 = getBinding(newPairIdx, 1);
        if (GlUtil.SSBO_ENABLED && nextBind1 >= glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS)) return false;

        int[][] newIds = new int[numPairs + 1][2];
        for (int p = 0; p < numPairs; p++) {
            newIds[p][0] = voxelSsboIds[p][0];
            newIds[p][1] = voxelSsboIds[p][1];
        }
        for (int b = 0; b < 2; b++) {
            int id = glGenBuffers();
            glBindBuffer(GL_COPY_WRITE_BUFFER, id);
            glBufferData(GL_COPY_WRITE_BUFFER, perBufBytes, GL_DYNAMIC_DRAW);
            if (GlUtil.SSBO_ENABLED) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, b == 0 ? nextBind0 : nextBind1, id);
            }
            newIds[newPairIdx][b] = id;
        }
        voxelSsboIds = newIds;
        numPairs++;

        long oldMetaSize = capacityNodes * NODE_META_STRIDE;
        long newCapacity = capacityNodes + slotsPerBuffer * 2;
        long newMetaSize = newCapacity * NODE_META_STRIDE;
        int newMetaBuf = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, newMetaBuf);
        glBufferData(GL_COPY_WRITE_BUFFER, newMetaSize, GL_DYNAMIC_DRAW);
        if (metaSsboId >= 0) {
            glBindBuffer(GL_COPY_READ_BUFFER, metaSsboId);
            glBindBuffer(GL_COPY_WRITE_BUFFER, newMetaBuf);
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, oldMetaSize);
            glDeleteBuffers(metaSsboId);
        }
        metaSsboId = newMetaBuf;
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_NODE_META, metaSsboId);
        }

        capacityNodes = newCapacity;
        ssboSizeBytes = capacityNodes * slotBytes();

        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        VoxelRMod.LOGGER.info("[VoxelR] SSBO grew: {} pairs, {} total nodes", numPairs, capacityNodes);
        return true;
    }

    public void freeSlot(ChunkNode node) {
        if (!node.isAllocatedOnGpu()) return;
        int slotB = slotBytes();
        long slot = node.getSsboOffset() / slotB;
        int span = node.getSlotSpan();
        for (int i = 0; i < span; i++) freeSlots.add(slot + i);
        node.setSlotSpan(1);
        node.setSsboOffset(-1L);
        allocatedNodes = Math.max(0L, allocatedNodes - 1);
    }

    public void updateNodeMeta(ChunkNode node) {
        if (!node.isAllocatedOnGpu()) return;
        long slot = node.getSsboOffset() / slotBytes();
        int flags = 1 | (node.getSolidBlockCount() << 16);
        writeNodeMeta(slot, node.cx, node.cy, node.cz, flags);
    }

    public void uploadNode(ChunkNode node, ByteBuffer reusableBuf, ByteBuffer filteredData) {
        // The upload source of truth is the materialized raw buffer the caller
        // passes in (the CPU copy is palette-packed and cannot be read directly).
        ByteBuffer srcBuf = filteredData;
        ShortBuffer src = null;
        short uniformId = node.getUniformBlockId();
        if (srcBuf != null) {
            src = srcBuf.asShortBuffer();
            if (src.capacity() < ChunkNode.BLOCKS_PER_NODE) src = null;
        }
        // A uniform/air node legitimately has no buffer: every cell is
        // uniformId. Any other node with no buffer is corrupt or half-freed,
        // and encoding it would write uniformId across real blocks — the node
        // would look like solid terrain with the wrong material, which is far
        // worse than a missing chunk. The march treats an unallocated slot as
        // absent, so skipping the upload leaves a visible hole instead of a
        // convincing lie.
        if (src == null && !node.isUniform() && !node.isAir()) {
            VoxelRMod.LOGGER.warn("[VoxelR] Refusing to upload non-uniform node ({},{},{}) with no "
                + "block data; leaving it unallocated.", node.cx, node.cy, node.cz);
            return;
        }

        if (!node.isAllocatedOnGpu()) {
            long off = allocateSlot(node, src);
            if (off < 0) return;
        } else if (paletteEnabled) {
            // A node can cross the 16-distinct threshold after an edit, which
            // changes its required span. Re-seat it so the payload can never
            // spill past the slots it owns.
            boolean needsSpan = NodePalettizer.distinctStates(src) > NodePalettizer.MAX_PALETTE;
            if (needsSpan != (node.getSlotSpan() > 1)) {
                // freeSlot() rather than a hand-rolled recycle, because it does
                // two things together: returns EVERY slot the node owns (a 4-slot
                // raw node must give back 4, not 1) AND decrements
                // allocatedNodes. Releasing the slots by hand and re-allocating
                // skipped the decrement, so the node was counted twice — once for
                // the old span and once for the new — and the count only ever grew.
                freeSlot(node);
                // On failure the node is now correctly unallocated and the count
                // already reflects that, so there is nothing to unwind.
                if (allocateSlot(node, src) < 0) return;
            }
        }

        int slotB = slotBytes();
        long byteOffset = node.getSsboOffset();
        long slot = byteOffset / slotB;
        long pairIdx = slot / (slotsPerBuffer * 2);
        long slotInPair = slot % (slotsPerBuffer * 2);
        int bufIdx = slotInPair < slotsPerBuffer ? 0 : 1;
        long localSlot = bufIdx == 0 ? slotInPair : slotInPair - slotsPerBuffer;
        int bufId = voxelSsboIds[(int)pairIdx][bufIdx];
        long bufOffset = localSlot * slotB;

        if (paletteEnabled) {
            uploadPackedNode(node, slot, slotB, src, uniformId);
            updateNodeMeta(node);
            return;
        }

        glBindBuffer(GL_COPY_WRITE_BUFFER, bufId);
        if (srcBuf != null) {
            ByteBuffer buf = reusableBuf != null ? reusableBuf : MemoryUtil.memAlloc(8192);
            buf.clear();
            MemoryUtil.memCopy(MemoryUtil.memAddress(srcBuf), MemoryUtil.memAddress(buf), ChunkNode.BYTES_PER_NODE);
            buf.limit(8192);
            glBufferSubData(GL_COPY_WRITE_BUFFER, bufOffset, buf);
            if (reusableBuf == null) MemoryUtil.memFree(buf);
        } else if (node.isUniform()) {
            short id = uniformId;
            ByteBuffer buf = reusableBuf != null ? reusableBuf : MemoryUtil.memAlloc(8192);
            buf.clear();
            ShortBuffer sb = buf.asShortBuffer();
            for (int i = 0; i < ChunkNode.BLOCKS_PER_NODE; i++) sb.put(id);
            buf.limit(8192);
            glBufferSubData(GL_COPY_WRITE_BUFFER, bufOffset, buf);
            if (reusableBuf == null) MemoryUtil.memFree(buf);
        }

        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        updateNodeMeta(node);
    }

    /**
     * Encodes a node into its slot(s) and uploads them.
     *
     * <p>The encode target is a persistent off-heap staging buffer sized for
     * the largest case (a raw spill node: 4-byte header + 8192 B payload). A
     * raw node's payload is 4 + 8192 = 8196 B, which is under the 4-slot span
     * of 4 x 2084 = 8336 B, so the whole node is contiguous in staging and can
     * be pushed one slot at a time. Slot 0 carries the header that tells the
     * shader whether to decode packed or raw.
     *
     * <p>Spans may cross a pair or buffer boundary, so each slot is bound and
     * uploaded independently.
     */
    private void uploadPackedNode(ChunkNode node, long slot, int slotB,
                                 ShortBuffer src, short uniformId) {
        int span = node.getSlotSpan();
        long stagingAddr = ensurePackedStaging();

        int pc = NodePalettizer.encode(node, stagingAddr, src, uniformId);
        if (pc == 0) {
            // Should not happen: the span was sized before we got here. Fall
            // back to raw rather than leaving a stale packed header behind.
            NodePalettizer.encodeRaw(node, stagingAddr, src, uniformId);
            node.setSlotSpan(ChunkNode.RAW_SPILL_SLOTS);
            span = ChunkNode.RAW_SPILL_SLOTS;
        }

        int uploadSpan = Math.max(span, node.getSlotSpan());
        for (int s = 0; s < uploadSpan; s++) {
            long dstSlot = slot + s;
            long dstPair = dstSlot / (slotsPerBuffer * 2);
            long dstInPair = dstSlot % (slotsPerBuffer * 2);
            int dstBuf = dstInPair < slotsPerBuffer ? 0 : 1;
            long dstLocal = dstBuf == 0 ? dstInPair : dstInPair - slotsPerBuffer;
            long dstOffset = dstLocal * (long) slotB;

            glBindBuffer(GL_COPY_WRITE_BUFFER, voxelSsboIds[(int) dstPair][dstBuf]);
            ByteBuffer view = packedStaging.duplicate();
            view.position(s * slotB);
            view.limit((s + 1) * slotB);
            glBufferSubData(GL_COPY_WRITE_BUFFER, dstOffset, view);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        maybeLogPackedStats(node);
    }

    /** Allocates the off-heap staging buffer for palette encoding, once. */
    private long ensurePackedStaging() {
        if (packedStaging == null) {
            int slotB = slotBytes();
            int size = ChunkNode.RAW_SPILL_SLOTS * slotB;
            packedStaging = MemoryUtil.memAlloc(size);
        }
        return MemoryUtil.memAddress(packedStaging);
    }

    private void maybeLogPackedStats(ChunkNode node) {
        if (packedStatsLogged) return;
        long allocated = getAllocatedNodeCount();
        if (allocated < 512) return; // wait for a representative sample
        packedStatsLogged = true;

        int packed = NodePalettizer.getPackedCount();
        int raw = NodePalettizer.getRawCount();
        int total = Math.max(1, packed + raw);
        int slotB = slotBytes();
        long newBytes = (long) packed * slotB + (long) raw * ChunkNode.RAW_SPILL_SLOTS * slotB;
        long oldBytes = (long) total * ChunkNode.BYTES_PER_NODE;
        VoxelRMod.LOGGER.info(
            "[VoxelR][palette] {} nodes encoded: {} packed ({}) / {} raw spill ({}%)",
            total, packed, pct(packed, total), raw, pct(raw, total));
        VoxelRMod.LOGGER.info(
            "[VoxelR][palette] block data {} MB -> {} MB (saves {} MB, {}%)",
            oldBytes / (1024 * 1024), newBytes / (1024 * 1024),
            (oldBytes - newBytes) / (1024 * 1024), pct(oldBytes - newBytes, oldBytes));
        if (NodePalettizer.getMismatchCount() > 0) {
            VoxelRMod.LOGGER.error("[VoxelR][palette] {} ENCODE MISMATCHES in the first {} checked nodes - "
                + "block data may be wrong. Set blockPalette=false to fall back.",
                NodePalettizer.getMismatchCount(), NodePalettizer.getCheckedCount());
        }
    }

    private static String pct(long part, long whole) {
        return whole <= 0 ? "0.0%" : String.format("%.1f%%", 100.0 * part / whole);
    }

    public void bindForRender() {
        if (!GlUtil.SSBO_ENABLED) return;
        for (int p = 0; p < numPairs; p++) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, getBinding(p, 0), voxelSsboIds[p][0]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, getBinding(p, 1), voxelSsboIds[p][1]);
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING_NODE_META, metaSsboId);
    }

    public void reset() {
        freeSlots.clear();
        nextSlot = 0L;
        allocatedNodes = 0L;
        packedStatsLogged = false;
        VoxelRMod.LOGGER.info("[VoxelR] SSBOManager reset for new world.");
    }

    public void createBufferTextures(int occupancySsboId) {
        if (bufTexVoxelIds == null) return;
        for (int p = 0; p < numPairs; p++) {
            for (int b = 0; b < 2; b++) {
                int bufId = voxelSsboIds[p][b];
                if (bufId < 0) continue;
                int texId = glGenTextures();
                glActiveTexture(GL_TEXTURE1 + unitForPair(p, b));
                glBindTexture(GL_TEXTURE_BUFFER, texId);
                glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, bufId);
                bufTexVoxelIds[p][b] = texId;
            }
        }

        if (occupancySsboId >= 0) {
            bufTexOccupancyMasksId = glGenTextures();
            glActiveTexture(GL_TEXTURE15);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexOccupancyMasksId);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, occupancySsboId);
        }
    }

    public static int unitForPair(int pair, int buf) {
        if (pair == 0) {
            return buf == 0 ? BUF_TEX_UNIT_VD0_PAIR0_BUF0 : BUF_TEX_UNIT_VD0_PAIR0_BUF1;
        }
        return BUF_TEX_UNIT_VD0_PAIR0_BUF1 + 1 + (pair - 1) * 2 + buf;
    }

    public void bindBufferTextures() {
        if (bufTexVoxelIds != null) {
            for (int p = 0; p < numPairs; p++) {
                for (int b = 0; b < 2; b++) {
                    int texId = bufTexVoxelIds[p][b];
                    if (texId > 0) {
                        int unit = unitForPair(p, b);
                        glActiveTexture(GL_TEXTURE0 + unit);
                        glBindTexture(GL_TEXTURE_BUFFER, texId);
                    }
                }
            }
        }
        if (bufTexOccupancyMasksId > 0) {
            glActiveTexture(GL_TEXTURE15);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexOccupancyMasksId);
        }
        glActiveTexture(GL_TEXTURE0);
    }

    public void destroy() {
        if (bufTexVoxelIds != null) {
            for (int p = 0; p < numPairs; p++) {
                for (int b = 0; b < 2; b++) {
                    if (bufTexVoxelIds[p][b] > 0) glDeleteTextures(bufTexVoxelIds[p][b]);
                }
            }
            bufTexVoxelIds = null;
        }
        if (bufTexOccupancyMasksId > 0) { glDeleteTextures(bufTexOccupancyMasksId); bufTexOccupancyMasksId = 0; }

        if (voxelSsboIds != null) {
            for (int p = 0; p < numPairs; p++) {
                if (voxelSsboIds[p][0] >= 0) glDeleteBuffers(voxelSsboIds[p][0]);
                if (voxelSsboIds[p][1] >= 0) glDeleteBuffers(voxelSsboIds[p][1]);
            }
            voxelSsboIds = null;
        }
        if (metaSsboId >= 0) { glDeleteBuffers(metaSsboId); metaSsboId = -1; }
        if (metaBuf != null) { MemoryUtil.memFree(metaBuf); metaBuf = null; }
        freeSlots.clear();
        nextSlot = 0L;
        allocatedNodes = 0L;
        if (packedStaging != null) { MemoryUtil.memFree(packedStaging); packedStaging = null; }
        initialized = false;
        VoxelRMod.LOGGER.info("[VoxelR] SSBOManager destroyed.");
    }

    public long getCapacityNodes()       { return capacityNodes; }
    public long getSlotsPerBuffer()      { return slotsPerBuffer; }

    /**
     * Live node count. Tracked explicitly rather than derived from
     * nextSlot - freeSlots.size(): a raw spill node owns 4 slots but is still
     * one node, so slot arithmetic would over-report nodes by ~40%.
     */
    public long getAllocatedNodeCount()  { return allocatedNodes; }

    /** Device slots in use, including the 4-slot raw spans. */
    public long getUsedSlots()           { return nextSlot - freeSlots.size(); }
    public int  getNumPairs()            { return numPairs; }
    public boolean isInitialized()       { return initialized; }

    private void writeNodeMeta(long slot, int cx, int cy, int cz, int flags) {
        metaBuf.clear();
        metaBuf.putInt(cx).putInt(cy).putInt(cz).putInt(flags).flip();
        glBindBuffer(GL_COPY_WRITE_BUFFER, metaSsboId);
        glBufferSubData(GL_COPY_WRITE_BUFFER, slot * NODE_META_STRIDE, metaBuf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    public void dumpMetaDiagnostic() {
        try {
            long count = getAllocatedNodeCount();
            if (count <= 0) return;
            int entries = (int) Math.min(count, 5L);
            ByteBuffer buf = MemoryUtil.memAlloc(entries * NODE_META_STRIDE);
            glBindBuffer(GL_COPY_READ_BUFFER, metaSsboId);
            glGetBufferSubData(GL_COPY_READ_BUFFER, 0L, buf);
            buf.rewind();
            for (int i = 0; i < entries; i++) {
                int cx = buf.getInt();
                int cy = buf.getInt();
                int cz = buf.getInt();
                int flags = buf.getInt();
                VoxelRMod.LOGGER.info("[VoxelR] Meta slot {}: cx={}, cy={}, cz={}, flags={}",
                    i, cx, cy, cz, flags);
            }
            MemoryUtil.memFree(buf);
            glBindBuffer(GL_COPY_READ_BUFFER, 0);
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] dumpMetaDiagnostic failed: {}", e.getMessage());
        }
    }
}

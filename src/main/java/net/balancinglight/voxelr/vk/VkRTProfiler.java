package net.balancinglight.voxelr.vk;

import net.balancinglight.voxelr.VoxelRMod;
import org.lwjgl.system.MemoryUtil;

/**
 * Vulkan-side RT pipeline profiler, gated behind the same F12 key as the GL
 * profiler (VoxelRenderer.dumpDebugInfo). Mirrors the GL profiler's design: a
 * short capture window where per-frame shader counters (rays / candidates /
 * hits / SSBO reads) accumulate into the coherent stats buffer, CPU phases are
 * bracketed around the synchronous submitAndWait calls, and the whole set is
 * dumped to the log as an A-Z breakdown (total frame time, per-phase split,
 * rays, candidates, hits, read counts, bandwidth / stalls).
 *
 * The per-frame shader atomics are gated behind pc.uTestNoStats. Because the
 * runtime profile can run with rtNoStats=true (stats skipped for fps), a
 * capture forces uTestNoStats=0 for the captured frames so the counters run.
 * Steady-state (non-captured) frames are left untouched.
 *
 * All timing is host-side wall clock around blocking submitAndWait calls, so it
 * measures CPU time spent waiting on the GPU per phase (the same thing the GL
 * profiler's CPU phases report). Zero-cost no-op whenever no capture is active.
 */
public final class VkRTProfiler {

    // Phase indices (matched to the report order).
    static final int PHASE_BLAS  = 0; // buildDirtySections (AABB gen + BLAS submit+wait)
    static final int PHASE_TLAS  = 1; // rebuildTlas (instance list + TLAS submit+wait)
    static final int PHASE_REC   = 2; // trace command recording (vkCmdDispatch/TraceRays)
    static final int PHASE_READ  = 3; // postFrame stats readback
    static final int PHASE_TOTAL = 4; // whole render()+readback window
    static final int PHASE_COUNT = 5;

    /** How many consecutive captured frames to average. 1 => single frame (like GL). */
    private static final int CAPTURE_FRAMES = 5;

    // Bytes per read for the SSBO bandwidth estimate.
    private static final long BOX_READ_BYTES   = 32; // two vec4 (aabb min+max) tested per candidate box
    private static final long BLOCK_READ_BYTES = 2;  // a short (block state id)
    private static final long LIGHT_READ_BYTES = 4;
    private static final long UV_READ_BYTES    = 16; // one vec4 UV row

    // New counter offsets the shader writes at the tail of the stats struct,
    // just beyond the existing 296 bytes of fields (struct is 368 bytes).
    static final int OFF_BOX_READS   = 296;
    static final int OFF_BLOCK_READS = 300;
    static final int OFF_LIGHT_READS = 304;
    static final int OFF_UV_READS    = 308;

    private boolean pendingCapture; // F12 asked for a capture
    private boolean capturing;      // a capture window is open
    private int capturedRemaining;
    private int capturedDone;

    // Per-captured-frame phase accumulators (reset at the start of each frame).
    private final long[] phaseNanos = new long[PHASE_COUNT];
    private int curPhase = -1;
    private long phaseStart;
    private long frameStartNanos; // PHASE_TOTAL: whole render()+readback window
    private boolean foldedThisFrame;

    // Totals across the capture window.
    private final long[] totalPhaseNanos = new long[PHASE_COUNT];
    private long totalRays, totalCands, totalHits;
    private long totalBoxReads, totalBlockReads, totalLightReads, totalUvReads;
    private long frameW, frameH;

    // Vulkan->GL interop timing (submit + present), accumulated across the window.
    private long totalSubmitNanos, totalPresentNanos;
    private int interopSamples;

    /**
     * Called by the renderer after the interop present each frame. submitNs =
     * trace submitAndWait time, presentNs = GL overlay draw of the imported
     * image (the Vulkan-GL cross-API cost). Only accumulated during a capture.
     */
    public void recordInterop(long submitNs, long presentNs) {
        if (!capturing) return;
        totalSubmitNanos += submitNs;
        totalPresentNanos += presentNs;
        interopSamples++;
    }

    /** F12 handler: arm the profiler for the next frame(s). */
    public void capture() {
        pendingCapture = true;
        VoxelRMod.LOGGER.info("[VoxelR][rt-prof] Capture armed for next frame.");
    }

    /** True when a capture is armed (used to force stats on for the frame). */
    boolean capturePending() {
        return pendingCapture || capturing;
    }

    /** Called at the very start of VkRTScene.render(). True => active capture. */
    boolean beginFrame() {
        if (pendingCapture && !capturing) {
            capturing = true;
            capturedRemaining = CAPTURE_FRAMES;
            capturedDone = 0;
            for (int i = 0; i < PHASE_COUNT; i++) totalPhaseNanos[i] = 0;
            totalRays = totalCands = totalHits = 0;
            totalBoxReads = totalBlockReads = totalLightReads = totalUvReads = 0;
            totalSubmitNanos = totalPresentNanos = 0;
            interopSamples = 0;
            VoxelRMod.LOGGER.info("[VoxelR][rt-prof] Capture started ({} frames).", CAPTURE_FRAMES);
        }
        if (!capturing) return false;
        if (capturedRemaining <= 0) {
            finish();
            return false;
        }
        pendingCapture = false;
        capturedRemaining--;
        capturedDone++;
        for (int i = 0; i < PHASE_COUNT; i++) phaseNanos[i] = 0;
        curPhase = -1;
        foldedThisFrame = false;
        frameStartNanos = System.nanoTime();
        return true;
    }

    void beginPhase(int idx) {
        if (!capturing) return;
        finishPhase();
        curPhase = idx;
        phaseStart = System.nanoTime();
    }

    void endPhase() {
        if (capturing) finishPhase();
    }

    private void finishPhase() {
        if (curPhase < 0) return;
        phaseNanos[curPhase] += System.nanoTime() - phaseStart;
        curPhase = -1;
    }

    /** Called by postFrame() with the raw stats pointer + trace resolution. */
    void onReadback(long addr, int w, int h) {
        if (!capturing || addr == 0) return;
        long rays = u(addr + 0);
        long cands = u(addr + 4);
        totalRays += rays;
        totalCands += cands;
        totalHits += u(addr + 8);
        // Box-pool reads: each RQ candidate triggers a uBoxPool min/max read, so
        // the per-candidate box traffic is exactly one candidate -> one box pair.
        // When the finer shader box-read counter is present (offset 296), prefer it.
        long box = u(addr + OFF_BOX_READS);
        totalBoxReads += (box != 0) ? box : cands;
        totalBlockReads += u(addr + OFF_BLOCK_READS);
        totalLightReads += u(addr + OFF_LIGHT_READS);
        totalUvReads += u(addr + OFF_UV_READS);
        frameW = w;
        frameH = h;
    }

    private static long u(long addr) {
        return MemoryUtil.memGetInt(addr) & 0xFFFFFFFFL;
    }

    /** Called at the very end of postFrame(); folds the frame into totals. */
    void endFrame() {
        if (!capturing || foldedThisFrame) return;
        foldedThisFrame = true;
        finishPhase();
        totalPhaseNanos[PHASE_TOTAL] += System.nanoTime() - frameStartNanos;
        for (int i = 0; i < PHASE_COUNT - 1; i++) {
            totalPhaseNanos[i] += phaseNanos[i];
        }
        if (capturedRemaining == 0) finish();
    }

    private void finish() {
        capturing = false;
        pendingCapture = false;
        dump();
    }

    /** Emit the full A-Z report to the log (mirrors the GL profiler's style). */
    private void dump() {
        int n = Math.max(1, capturedDone);
        long rays = totalRays / n, cands = totalCands / n, hits = totalHits / n;
        long pixels = frameW * frameH;

        VoxelRMod.LOGGER.info("========= VoxelR RT Pipeline Profiler =========");
        VoxelRMod.LOGGER.info("Captured frames: {} | res: {}x{} | rays/frame: {}",
            n, frameW, frameH, rays);

        VoxelRMod.LOGGER.info("Timing (avg per frame, CPU wall-time waiting on GPU):");
        VoxelRMod.LOGGER.info("  Total RT frame:  {} ms", fmt(avgMs(PHASE_TOTAL)));
        VoxelRMod.LOGGER.info("  BLAS build:      {} ms", fmt(avgMs(PHASE_BLAS)));
        VoxelRMod.LOGGER.info("  TLAS build:      {} ms", fmt(avgMs(PHASE_TLAS)));
        VoxelRMod.LOGGER.info("  Trace record:    {} ms", fmt(avgMs(PHASE_REC)));
        VoxelRMod.LOGGER.info("  Stats readback:  {} ms", fmt(avgMs(PHASE_READ)));
        double unaccounted = avgMs(PHASE_TOTAL) - avgMs(PHASE_BLAS) - avgMs(PHASE_TLAS)
                           - avgMs(PHASE_REC) - avgMs(PHASE_READ);
        VoxelRMod.LOGGER.info("  Other/unaccount: {} ms", fmt(Math.max(0.0, unaccounted)));

        int iv = Math.max(1, interopSamples);
        VoxelRMod.LOGGER.info("Vulkan<->GL interop (avg per frame):");
        VoxelRMod.LOGGER.info("  Trace submit+wait: {} ms", fmt(totalSubmitNanos / (double) iv / 1e6));
        VoxelRMod.LOGGER.info("  GL present/blit:   {} ms", fmt(totalPresentNanos / (double) iv / 1e6));
        VoxelRMod.LOGGER.info("  Cross-API total:   {} ms", fmt((totalSubmitNanos + totalPresentNanos) / (double) iv / 1e6));

        VoxelRMod.LOGGER.info("Ray pipeline counters (avg per frame):");
        VoxelRMod.LOGGER.info("  Rays:            {}", rays);
        VoxelRMod.LOGGER.info("  Candidates:      {}", cands);
        VoxelRMod.LOGGER.info("    cands/ray:     {}", fmt(pixels > 0 ? (double) cands / pixels : 0.0));
        VoxelRMod.LOGGER.info("  Hits:            {}", hits);
        VoxelRMod.LOGGER.info("    hit rate:      {}%", fmt(rays > 0 ? (double) hits * 100.0 / rays : 0.0));

        VoxelRMod.LOGGER.info("SSBO / memory traffic (avg per frame):");
        long boxReads = totalBoxReads / n, blockReads = totalBlockReads / n;
        long lightReads = totalLightReads / n, uvReads = totalUvReads / n;
        VoxelRMod.LOGGER.info("  Box-pool reads:  {} (est from candidates)", boxReads);
        VoxelRMod.LOGGER.info("  Block reads:     {}", blockReads);
        VoxelRMod.LOGGER.info("  Light reads:     {}", lightReads);
        VoxelRMod.LOGGER.info("  UV/atlas reads:  {}", uvReads);
        long bytes = boxReads * BOX_READ_BYTES + blockReads * BLOCK_READ_BYTES
                   + lightReads * LIGHT_READ_BYTES + uvReads * UV_READ_BYTES;
        double traceSec = avgMs(PHASE_REC) / 1000.0;
        double gbs = traceSec > 0.0 ? bytes / traceSec / 1e9 : 0.0;
        VoxelRMod.LOGGER.info("  Est. SSBO bytes: {} MB | {} GB/s", fmt(bytes / 1e6), fmt(gbs));
        VoxelRMod.LOGGER.info("==============================================");
    }

    private double avgMs(int phase) {
        return totalPhaseNanos[phase] / (double) Math.max(1, capturedDone) / 1e6;
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }
}

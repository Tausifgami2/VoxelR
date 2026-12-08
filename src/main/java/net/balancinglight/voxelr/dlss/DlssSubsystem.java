package net.balancinglight.voxelr.dlss;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.vk.VulkanCore;

/**
 * Central DLSS state for the mod — the Unreal-style "subsystem" that owns the
 * configured mode, the derived internal render size and the temporal jitter
 * sequence, and delegates the actual work to a {@link DlssBackend}.
 *
 * <p>Completely inert unless {@code vkDlss} is enabled AND a mode other than
 * {@code "off"} is selected AND the native backend is available. Nothing here
 * touches the RT scene / BVH — this is the interop-only path.
 */
public final class DlssSubsystem {

    private static final DlssSubsystem INSTANCE = new DlssSubsystem();

    public static DlssSubsystem get() { return INSTANCE; }

    private DlssMode mode         = DlssMode.OFF;
    private boolean  requested    = false;
    private boolean  initialized  = false;
    private DlssBackend backend;
    private String   status       = "off";

    private int nativeWidth, nativeHeight;
    private int internalWidth, internalHeight;
    private int jitterIndex;
    private int jitterSequenceLength = 8;
    private float jitterX, jitterY;
    /** Last value actually handed to NGX in {@link #evaluate} (after sign/swap). */
    private float reportedJitterX, reportedJitterY;
    /**
     * Stage-2 gate: NGX evaluate is not wired yet, so until then the temporal
     * jitter must stay at exactly zero (otherwise the image would wobble with no
     * reconstruction). The renderer always feeds {@code u_Jitter} from here.
     */
    private boolean reconstructionReady = false;

    /**
     * NGX jitter-sign convention — LOCKED (no debug cycling).
     *
     * <p>DLSS's {@code InJitterOffset} is <b>the jitter applied to the projection
     * matrix</b> (Guide §3.7.3: "Represent the jitter applied to the projection
     * matrix for viewport jitter"), i.e. the <b>image/content displacement</b> in
     * render-resolution pixels, y-down. That is the NEGATIVE of the sample
     * position offset. Our raygen (voxel.comp) casts invocation {@code n} at
     * {@code pixel + 0.5 + u_Jitter}, which shifts the image content by
     * {@code -u_Jitter}; the value DLSS must be told is therefore
     * {@code -u_Jitter}.
     *
     * <p>Cross-checked against the reference implementation: dxvk-remix
     * {@code RtCamera::applyAndGetJitter} (rtx_camera.cpp) adds
     * {@code pixelJitter} to the projection with {@code ratioY = -ratioX} so the
     * content shifts by {@code +pixelJitter} in y-down pixel space, and reports
     * that same value to NGX (rtx_dlss.cpp: "The DLSS y coordinate is pointing
     * down"). Our {@code u_Jitter} is the sample offset, so
     * {@code report = -u_Jitter = (-jitterX, -jitterY)}.
     *
     * <p>This is also consistent with the old offline-oracle ranking over its
     * three tested modes (mode1 X-flip 0.90 &gt; mode2 Y-flip 0.79 &gt; mode0
     * none 0.73): each individual flip helped, so flipping both (mode 3) is the
     * natural optimum.
     *
     * <p>Bit0 = negate reported X, bit1 = negate reported Y. Bit2 would swap.
     */
    private static final int JITTER_MODE = 3; // report -u_Jitter (content shift)

    /**
     * Motion-vector axis-sign debug (bit0 = flip X, bit1 = flip Y).
     *
     * <p>The march emits {@code (prevNdc - curNdc) * 0.5 * screenSize}
     * (voxel.comp). Because {@code curNdc.y} is a monotone function of the
     * image row index, that expression is already the delta in the image's own
     * row/column index units (the shader's own note derives {@code (+1, +1)}),
     * so no axis flip should be needed for DLSS's index space — i.e. mode 0,
     * <b>not</b> the legacy mode 1. This is independent of the jitter sign
     * (jitter is a pre-correction, MV is a measured displacement) and does not
     * affect a static frame (MV == 0 there). It is pending an offline pan
     * measurement before the default is changed; B cycles it live.
     */
    private int mvMode = 0; // 0:(+1,+1) — matches the shader's own derivation
                            // (voxel.comp MV block) and the note below. The legacy
                            // default 1:(+1,-1) was never validated. B cycles it.
                            // See DLSS_TEMPORAL_SMEAR_INVESTIGATION.md (S2).

    /**
     * Blob/smear isolator (H). When on, DLSS history is discarded every frame,
     * so the output is a pure single-frame spatial upscale with zero temporal
     * accumulation. This is the decisive split for the localized "blob":
     * <ul>
     *   <li>blob <b>vanishes</b> with this on  -> it is stale/blurred temporal
     *       history (reprojection / MV / depth), NOT the spatial upscale;</li>
     *   <li>blob <b>stays</b> with this on      -> it is NOT accumulation; it is
     *       either the input data or the single-frame spatial upscaler.</li>
     * </ul>
     * Crucially this isolates "reset" from "setting change": every other debug
     * key also resets history, which is a confound.
     */
    private boolean resetEveryFrame = false;

    /**
     * Blob/smear isolator (J). When on, the march writes motion vectors of zero
     * (u_MvSign -> (0,0)). If a moving/zooming blob changes or clears with this
     * on, reprojection motion vectors are implicated.
     */
    private boolean forceMvZero = false;

    /**
     * Sub-pixel jitter amplitude — LOCKED. DLSS expects jitter offsets in pixel
     * space inside {@code [-0.5, +0.5]} (Programming Guide §8.4.1: anything
     * outside the blue scatter border shows as red pixels and is a bug). The
     * old debug list contained a {@code 2.0} multiplier that pushed offsets to
     * {@code [-1, +1]}, which is exactly what produced the red scatter dots.
     */
    private static final float JITTER_SCALE = 1.0f;

    /**
     * Debug present view (F6), to isolate each DLSS input channel:
     * <pre>
     *   0 = DLSS output (normal)
     *   1 = raw internal color (nearest upscale, no DLSS)  -> "is the input already soft?"
     *   2 = motion vectors as color                          -> "are MVs zero when static?"
     *   3 = depth as grayscale                               -> "is depth sane?"
     *   4 = DLSS output with the sharpen pass disabled       -> "how much does our sharpen help?"
     * </pre>
     */
    private int debugView = 0;

    /**
     * Alpha-path isolator (U). When on, the core march writes alpha = 1 for
     * every pixel (instead of the binary hit/sky alpha) and the DLSS present
     * skips its SRC_ALPHA blend. DLSS temporally filters the RGBA colour, so a
     * lagging accumulator on the hard 0/1 alpha edge can produce a soft,
     * trailing transparent band at silhouettes. Forcing opaque shows whether
     * that band is the alpha path or the colour path.
     */
    private boolean debugOpaqueAlpha = false;

    /**
     * Live render-preset override (L). Preset 0 = engine default (preset K /
     * transformer for Quality); the others change the temporal accumulator's
     * aggressiveness directly (E/F = legacy CNN, J = less ghosting but more
     * flicker, K = stable, L/M = perf). Cycling recreates the NGX feature, so it
     * takes effect immediately with no restart. {@code -1} = use the config value.
     */
    private static final int[] PRESET_CYCLE = { -1, 0, 5, 6, 10, 11, 12, 13 };
    private int presetCycleIdx = 0;

    /**
     * Ray Reconstruction (DLSS-D) enable. Live-toggled with a debug key so the
     * SR and RR paths can be A/B'd on the same scene without a restart; the
     * initial value comes from {@code dlssRr} in the config. When true, the
     * renderer emits the RR G-buffer and the interop binds the RR images; the
     * feature is (re)created as Ray Reconstruction.
     */
    private boolean rrEnabled = false;
    private boolean rrConfigApplied = false;

    /** RR render-preset override (live). -1 = use the config value. */
    private int rrPresetOverride = -1;

    private DlssSubsystem() {}

    // ---- Configuration -------------------------------------------------

    /** Sync from config. Cheap; safe to call every frame. */
    public synchronized void configure() {
        VoxelRConfig cfg = VoxelRConfig.get();
        // Adopt the configured RR preference exactly once so the live debug key
        // can then flip it without being overwritten every frame.
        if (!rrConfigApplied) { rrEnabled = cfg.dlssRr; rrConfigApplied = true; }
        boolean req = cfg.vkDlss;
        DlssMode m = DlssMode.fromKey(cfg.dlssMode);
        if (req != requested || m != mode) {
            boolean nowActive = req && m.isActive();
            requested = req;
            mode = m;
            internalWidth = 0; // force recompute on next resize check
            reconstructionReady = false; // history invalid across mode changes
            if (!nowActive) {
                if (backend != null) { backend.shutdown(); backend = null; }
                initialized = false;
                status = req ? "mode off" : "vkDlss off";
                return;
            }
            if (backend != null) backend.requestReset();
        }
        if (!requested || !mode.isActive()) {
            status = requested ? "mode off" : "vkDlss off";
        }
    }

    /** True when vkDlss is on and a non-"off" mode is selected. */
    public synchronized boolean isRequested() { return requested && mode.isActive(); }

    /** Bring up the backend (idempotent). Returns whether DLSS is usable. */
    public synchronized boolean initialize(VulkanCore core) {
        configure();
        if (!isRequested()) {
            status = requested ? "mode off" : "vkDlss off";
            return false;
        }
        if (initialized) return isActive();
        initialized = true;
        backend = new NgxDlssBackend(core);
        boolean ok = backend.initialize();
        status = ok ? (backend.name() + " ready (" + mode.key + ")")
                    : (backend.name() + " unavailable");
        internalWidth = 0; // recompute using NGX optimal size now that it is up
        if (ok && nativeWidth > 0) recomputeInternal();
        VoxelRMod.LOGGER.info("[VoxelR][dlss] {}", statusString());
        return ok;
    }

    /** True when the upscaler will actually run this frame. */
    public synchronized boolean isActive() {
        return requested && mode.isActive() && backend != null && backend.isAvailable();
    }

    /**
     * Live bring-up: (re)create the backend from the currently-live Vulkan core
     * so DLSS can be switched on from the settings screen (or any caller) without
     * a restart. Idempotent — a no-op once the backend is up. Returns true when
     * DLSS is usable afterwards; false when the mode is off or the device is not
     * up yet (in which case {@code vkDlss} persists and it comes up next launch).
     */
    public synchronized boolean ensureBackend() {
        if (!isRequested()) return false;
        if (backend != null && backend.isAvailable()) return true;
        VulkanCore core = VulkanCore.get();
        if (core == null) return false;
        return initialize(core);
    }

    public synchronized DlssMode mode() { return mode; }

    // ---- Interop targets + evaluate (stage 2) --------------------------

    /**
     * Ensure the interop textures + upscaler feature exist for the given sizes.
     * Returns true when the frame should be routed through DLSS.
     */
    public synchronized boolean ensureTargets(int internalW, int internalH, int nativeW, int nativeH) {
        if (!isActive()) return false;
        return backend.ensureTargets(internalW, internalH, nativeW, nativeH,
                mode.perfQuality, effectivePreset(), rrEnabled && NgxDlssNative.rrAvailable());
    }

    /** The RR preset actually used: the live override, else the config value. */
    public synchronized int effectiveRrPreset() {
        if (rrPresetOverride >= 0) return rrPresetOverride;
        return rrPresetFromConfig(VoxelRConfig.get().dlssRrPreset);
    }

    /** Map the config string to an {@code NVSDK_NGX_RayReconstruction_Hint_Render_Preset}. */
    public static int rrPresetFromConfig(String s) {
        if (s == null) return 5; // E (transformer) — the Radiance/MCVR default.
        switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "d": return 4;
            case "e": return 5;
            case "f": return 6;
            default:  return 5;
        }
    }

    /** True when Ray Reconstruction is requested AND the driver supports it. */
    public synchronized boolean isRrRequested() {
        return rrEnabled && NgxDlssNative.rrAvailable();
    }

    /** The preset actually used: the live L override, else the config value. */
    public synchronized int effectivePreset() {
        int ov = PRESET_CYCLE[presetCycleIdx];
        return ov >= 0 ? ov : presetFromConfig(VoxelRConfig.get().dlssPreset);
    }

    /** Advance the live render-preset override; returns the new NGX preset code. */
    public synchronized int cycleDebugPreset() {
        presetCycleIdx = (presetCycleIdx + 1) % PRESET_CYCLE.length;
        return effectivePreset();
    }

    public synchronized String debugPresetString() {
        int p = effectivePreset();
        String name;
        switch (p) {
            case 5:  name = "E (legacy CNN)"; break;
            case 6:  name = "F (legacy CNN)"; break;
            case 10: name = "J (transformer)"; break;
            case 11: name = "K (transformer, default)"; break;
            case 12: name = "L (ultra-perf)"; break;
            case 13: name = "M (perf)"; break;
            default: name = "engine default"; break;
        }
        return "PRESET = " + name + " (code " + p + "; feature re-created)";
    }

    /** Map the config string to an {@code NVSDK_NGX_DLSS_Hint_Render_Preset}. */
    public static int presetFromConfig(String s) {
        if (s == null) return 0;
        switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "e": return 5;
            case "f": return 6;
            case "j": return 10;
            case "k": return 11;
            case "l": return 12;
            case "m": return 13;
            default:  return 0; // engine default (preset K for Quality)
        }
    }

    public synchronized int colorTexture()  { return backend != null ? backend.interopColorTexture()  : 0; }
    public synchronized int depthTexture()  { return backend != null ? backend.interopDepthTexture()  : 0; }
    public synchronized int motionTexture() { return backend != null ? backend.interopMotionTexture() : 0; }
    public synchronized int outputTexture() { return backend != null ? backend.interopOutputTexture() : 0; }
    public synchronized int diffuseTexture()     { return backend != null ? backend.interopDiffuseTexture()     : 0; }
    public synchronized int specularTexture()    { return backend != null ? backend.interopSpecularTexture()    : 0; }
    public synchronized int normalRoughTexture() { return backend != null ? backend.interopNormalRoughTexture() : 0; }
    public synchronized int linearDepthTexture() { return backend != null ? backend.interopLinearDepthTexture() : 0; }

    /** True when the live feature is Ray Reconstruction (the RR inputs are consumed). */
    public synchronized boolean backendIsRr() { return backend != null && backend.isRr(); }

    // ---- Ray Reconstruction live toggle --------------------------------

    /** Toggle SR <-> RR live; recreates the feature on the next ensureTargets. */
    public synchronized boolean toggleRr() {
        rrEnabled = !rrEnabled;
        // RR and SR can require different optimal input sizes; force the render
        // size to be recomputed (RR uses the DLSSD optimal-settings callback).
        internalWidth = 0;
        requestReset();
        return rrEnabled;
    }

    /**
     * Called by the backend when an RR create/eval fails. Rather than tearing
     * DLSS down for the session, drop back to Super Resolution and recompute the
     * (possibly different) SR optimal size on the next frame.
     */
    public synchronized void onRrBringUpFailed() {
        rrEnabled = false;
        internalWidth = 0;
        requestReset();
    }

    public synchronized String rrString() {
        return "Ray Reconstruction = " + (rrEnabled ? "ON" : "OFF")
            + (rrEnabled && !NgxDlssNative.rrAvailable() ? " (driver reports RR unavailable!)" : "")
            + " preset=" + effectiveRrPreset() + " (feature re-created)";
    }

    /**
     * Upscale this frame's interop inputs. On the first success the temporal
     * jitter is un-gated (reconstruction is now proven in-game).
     */
    public synchronized boolean evaluate(float sharpness, float frameTimeMs) {
        return evaluate(sharpness, frameTimeMs, null, null);
    }

    /**
     * Upscale this frame's interop inputs. On the first success the temporal
     * jitter is un-gated (reconstruction is now proven in-game). The two
     * matrices (world->view, view->clip; 16 floats column-major) are required by
     * Ray Reconstruction and ignored by SuperResolution.
     */
    public synchronized boolean evaluate(float sharpness, float frameTimeMs,
                                         float[] worldToView, float[] viewToClip) {
        if (!isActive()) return false;
        // Report the applied PROJECTION jitter (content displacement) to NGX,
        // i.e. the negative of our sample offset. JITTER_MODE pins the sign; see
        // its field comment for the reference derivation.
        float sgnX = ((JITTER_MODE & 1) != 0) ? -1f : 1f;
        float sgnY = ((JITTER_MODE & 2) != 0) ? -1f : 1f;
        float rx = jitterX * sgnX;
        float ry = jitterY * sgnY;
        if ((JITTER_MODE & 4) != 0) { float t = rx; rx = ry; ry = t; }
        reportedJitterX = rx;
        reportedJitterY = ry;
        boolean ok = backend.evaluate(rx, ry, sharpness, frameTimeMs, worldToView, viewToClip);
        if (ok && !reconstructionReady) {
            reconstructionReady = true;
            VoxelRMod.LOGGER.info("[VoxelR][dlss] reconstruction live ({}x{} -> {}x{})",
                internalWidth(), internalHeight(), nativeWidth, nativeHeight);
        }
        return ok;
    }

    /** Discard temporal history on the next evaluate. */
    public synchronized void requestReset() {
        if (backend != null) backend.requestReset();
    }

    /** Read + reset the per-evaluate timing stats, or {@code null} when inert. */
    public synchronized long[] consumeTimings() {
        return backend != null ? backend.consumeTimings() : null;
    }

    // ---- Temporal jitter ----------------------------------------------

    /** Advance the Halton sample index and recompute the pixel jitter. */
    public synchronized void beginFrame() {
        if (!isActive() || !reconstructionReady) { jitterX = 0f; jitterY = 0f; return; }
        int i = jitterIndex % Math.max(1, jitterSequenceLength);
        float hx = halton(i + 1, 2) - 0.5f;
        float hy = halton(i + 1, 3) - 0.5f;
        // DLSS uses a y-down screen convention, so flip the vertical sample.
        // JITTER_SCALE is 1.0, keeping hx/hy inside [-0.5, 0.5] as DLSS requires.
        jitterX = hx * JITTER_SCALE;
        jitterY = -hy * JITTER_SCALE;
        jitterIndex++;
    }

    public synchronized float jitterX() { return jitterX; }
    public synchronized float jitterY() { return jitterY; }

    /** Last jitter actually reported to NGX (after JITTER_MODE sign/swap). */
    public synchronized float reportedJitterX() { return reportedJitterX; }
    public synchronized float reportedJitterY() { return reportedJitterY; }
    /** Human-readable jitter sign mode + reported value, for diagnostics. */
    public synchronized String jitterReportString() {
        return String.format(java.util.Locale.ROOT,
            "mode=%d applied=(%.4f,%.4f) reported=(%.4f,%.4f)",
            JITTER_MODE, jitterX, jitterY, reportedJitterX, reportedJitterY);
    }

    /**
     * Negative texture LOD bias to apply to the block atlas while DLSS is
     * active (DLSS Programming Guide §3.5):
     * {@code bias = log2(renderW / displayW) - 1 + epsilon}. Returns 0 when the
     * upscaler is inert or the feature is disabled so the atlas is sampled with
     * its vanilla (unbiased) gradients.
     */
    public synchronized float atlasLodBias() {
        if (!isActive()) return 0f;
        VoxelRConfig cfg = VoxelRConfig.get();
        if (!cfg.dlssMipBias || nativeWidth <= 0) return 0f;
        float ratio = (float) internalWidth() / (float) nativeWidth;
        if (ratio <= 0f) return 0f;
        return (float) (Math.log(ratio) / Math.log(2.0)) - 1.0f + cfg.dlssMipBiasEpsilon;
    }

    // ---- Motion-vector sign debug (live cycle, B) ----------------------

    public synchronized float mvSignX() {
        if (forceMvZero) return 0f;
        return (mvMode == 2 || mvMode == 3) ? -1f : 1f;
    }
    public synchronized float mvSignY() {
        if (forceMvZero) return 0f;
        return (mvMode == 1 || mvMode == 3) ? -1f : 1f;
    }

    // ---- Blob/smear isolators (live, H and J) --------------------------

    public synchronized boolean resetEveryFrame() { return resetEveryFrame; }

    /** Toggle per-frame history reset; returns the new state. */
    public synchronized boolean toggleResetEveryFrame() {
        resetEveryFrame = !resetEveryFrame;
        if (resetEveryFrame) requestReset();
        return resetEveryFrame;
    }

    public synchronized String resetEveryFrameString() {
        return resetEveryFrame
            ? "RESET EVERY FRAME = ON (no temporal accumulation)"
            : "RESET EVERY FRAME = OFF (normal accumulation)";
    }

    /** Toggle forced zero motion vectors; returns the new state. */
    public synchronized boolean toggleForceMvZero() {
        forceMvZero = !forceMvZero;
        requestReset();
        return forceMvZero;
    }

    public synchronized String forceMvZeroString() {
        return forceMvZero
            ? "MV FORCED ZERO = ON (reprojection disabled)"
            : "MV FORCED ZERO = OFF";
    }

    /** Advance to the next MV sign combination; returns the new mode. */
    public synchronized int cycleMvMode() {
        mvMode = (mvMode + 1) & 3;
        requestReset(); // apply the new sign from a clean history
        return mvMode;
    }

    public synchronized String mvModeString() {
        return "MV signs (" + (int) mvSignX() + "," + (int) mvSignY() + ")";
    }

    /** True when the alpha-path isolator forces opaque output. */
    public synchronized boolean debugOpaqueAlpha() { return debugOpaqueAlpha; }

    /** Toggle forced-opaque alpha; returns the new state. */
    public synchronized boolean toggleDebugOpaqueAlpha() {
        debugOpaqueAlpha = !debugOpaqueAlpha;
        requestReset();
        return debugOpaqueAlpha;
    }

    public synchronized String debugOpaqueAlphaString() {
        return debugOpaqueAlpha
            ? "OPAQUE ALPHA = ON (alpha pinned to 1, present blend off)"
            : "OPAQUE ALPHA = OFF (normal binary alpha + blend)";
    }

    // ---- Debug present view (live cycle, F6) ---------------------------

    public synchronized int debugView() { return debugView; }

    /** Advance to the next debug present view; returns the new view id. */
    public synchronized int cycleDebugView() {
        debugView = (debugView + 1) % 5;
        requestReset(); // resuming DLSS after a bypass starts from clean history
        return debugView;
    }

    public synchronized String debugViewString() {
        switch (debugView) {
            case 1:  return "view=RAW internal (nearest, no DLSS)";
            case 2:  return "view=MOTION vectors";
            case 3:  return "view=DEPTH";
            case 4:  return "view=DLSS output, sharpen OFF";
            default: return "view=DLSS output (normal)";
        }
    }

    /** Enable temporal reconstruction (stage 2). Until then jitter stays zero. */
    public synchronized void setReconstructionReady(boolean ready) {
        reconstructionReady = ready;
        internalWidth = 0; // force a render-size recompute with the new state
    }

    public synchronized boolean reconstructionReady() { return reconstructionReady; }

    /** Reset the temporal history (e.g. on teleport / dimension change). */
    public synchronized void resetHistory() { jitterIndex = 0; }

    // ---- Resolution ----------------------------------------------------

    /** Update the native output size; recomputes the internal render size. */
    public synchronized void onResize(int nativeW, int nativeH) {
        if (nativeW <= 0 || nativeH <= 0) return;
        if (nativeW != nativeWidth || nativeH != nativeHeight) {
            nativeWidth = nativeW;
            nativeHeight = nativeH;
            if (backend != null) backend.onResize(nativeW, nativeH);
            internalWidth = 0;
        }
        if (internalWidth <= 0) recomputeInternal();
    }

    public synchronized int internalWidth()  { return internalWidth  > 0 ? internalWidth  : nativeWidth; }
    public synchronized int internalHeight() { return internalHeight > 0 ? internalHeight : nativeHeight; }
    public synchronized int nativeWidth()    { return nativeWidth; }
    public synchronized int nativeHeight()   { return nativeHeight; }

    private void recomputeInternal() {
        if (!isActive() || mode.renderScale >= 0.999f) {
            internalWidth  = nativeWidth;
            internalHeight = nativeHeight;
            jitterSequenceLength = 8;
            return;
        }
        float ratio = 1.0f / Math.max(1.0e-3f, mode.renderScale);
        jitterSequenceLength = Math.max(1, Math.round(8.0f * ratio * ratio));

        int w = 0, h = 0;
        int[] opt = null;
        boolean rr = isRrRequested();
        if (backend != null && backend.isAvailable()) {
            if (rr) {
                opt = backend.rrOptimalRenderSize(nativeWidth, nativeHeight, mode.perfQuality);
                int[] srOpt = backend.optimalRenderSize(nativeWidth, nativeHeight, mode.perfQuality);
                VoxelRMod.LOGGER.info("[VoxelR][dlss] optimal size ({}x{} q={}): RR={} SR={}",
                    nativeWidth, nativeHeight, mode.perfQuality,
                    opt == null ? "n/a" : opt[0] + "x" + opt[1],
                    srOpt == null ? "n/a" : srOpt[0] + "x" + srOpt[1]);
                // If the RR query is unavailable, fall back to the SR optimal size
                // so RR create still receives a driver-blessed input size.
                if (opt == null) opt = srOpt;
            } else {
                opt = backend.optimalRenderSize(nativeWidth, nativeHeight, mode.perfQuality);
            }
        }
        if (opt != null && opt[0] > 0 && opt[1] > 0) { w = opt[0]; h = opt[1]; }
        if (w <= 0 || h <= 0) {
            w = Math.max(1, Math.round(nativeWidth  * mode.renderScale));
            h = Math.max(1, Math.round(nativeHeight * mode.renderScale));
        }
        internalWidth  = w;
        internalHeight = h;
    }

    // ---- Teardown / status --------------------------------------------

    public synchronized void shutdown() {
        if (backend != null) backend.shutdown();
        backend = null;
        initialized = false;
        status = "shut down";
    }

    public synchronized String statusString() {
        StringBuilder sb = new StringBuilder();
        sb.append("vkDlss=").append(requested ? "on" : "off")
          .append(" mode=").append(mode.key)
          .append(" active=").append(isActive());
        if (isActive()) {
            sb.append(" internal=").append(internalWidth()).append('x').append(internalHeight())
              .append(" native=").append(nativeWidth).append('x').append(nativeHeight)
              .append(" preset=").append(VoxelRConfig.get().dlssPreset);
        }
        sb.append(" [").append(status).append(']');
        return sb.toString();
    }

    /** Vanilla radical-inverse in the given base, index starting at 0. */
    private static float halton(int index, int base) {
        float f = 1.0f, r = 0.0f;
        int i = index;
        while (i > 0) {
            f /= base;
            r += f * (i % base);
            i /= base;
        }
        return r;
    }
}

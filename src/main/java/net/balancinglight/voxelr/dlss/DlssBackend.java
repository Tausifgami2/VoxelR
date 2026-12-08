package net.balancinglight.voxelr.dlss;

/**
 * Backend seam for the temporal upscaler, Unreal-style: the renderer talks to
 * this interface only, never to NGX directly. Swapping in FSR / a future Vulkan
 * rewrite means adding another implementation without touching the renderer.
 *
 * <p>Lifecycle: {@link #initialize()} once (bound to the live Vulkan device),
 * {@link #onResize(int, int)} whenever the native output size changes, then
 * {@link #shutdown()} at teardown. Everything is idempotent.
 */
public interface DlssBackend {

    /** Human-readable backend name for logs ("NGX/DLSS"). */
    String name();

    /** True once {@link #initialize()} has succeeded and the backend is usable. */
    boolean isAvailable();

    /** One-time bring-up bound to the current Vulkan device. Idempotent. */
    boolean initialize();

    /** Release all backend resources (feature, params, library handles). */
    void shutdown();

    /** Native output size changed; recreate internal resources. */
    void onResize(int nativeWidth, int nativeHeight);

    /**
     * NGX-reported optimal internal render size for the given native size and
     * quality mode, or {@code null} when unavailable. Returned as {@code [w, h]}.
     */
    int[] optimalRenderSize(int nativeWidth, int nativeHeight, int perfQuality);

    /**
     * RR-specific NGX optimal internal render size (DLSSD optimal-settings
     * callback). RR can require a larger input than SR for the same output and
     * quality; using the SR size is a documented InvalidParameter on create.
     * Returned as {@code [w, h]}, or {@code null} when unavailable.
     */
    int[] rrOptimalRenderSize(int nativeWidth, int nativeHeight, int perfQuality);

    // ---- Interop render targets + feature (stage 2) --------------------

    /**
     * Ensure the interop color/depth/motion/output textures and the upscaler
     * feature exist for the given sizes. Returns true when frames may be
     * routed through the upscaler. Idempotent.
     */
    boolean ensureTargets(int internalWidth, int internalHeight,
                          int nativeWidth, int nativeHeight, int perfQuality, int preset,
                          boolean rr);

    /** GL texture id of the internal-resolution color input (0 when unavailable). */
    int interopColorTexture();

    /** GL texture id of the internal-resolution depth input (0 when unavailable). */
    int interopDepthTexture();

    /** GL texture id of the internal-resolution motion-vector input (0 when unavailable). */
    int interopMotionTexture();

    /** GL texture id of the native-resolution reconstructed output (0 when unavailable). */
    int interopOutputTexture();

    /** GL texture id of the internal-resolution diffuse-albedo input (RR; 0 when unavailable). */
    int interopDiffuseTexture();

    /** GL texture id of the internal-resolution specular-albedo input (RR; 0 when unavailable). */
    int interopSpecularTexture();

    /** GL texture id of the internal-resolution world-normal + roughness input (RR; 0 when unavailable). */
    int interopNormalRoughTexture();

    /** GL texture id of the internal-resolution linear view-space depth input (RR; 0 when unavailable). */
    int interopLinearDepthTexture();

    /** True when the live feature is Ray Reconstruction (so the RR inputs are consumed). */
    boolean isRr();

    /**
     * Run one upscale of the current interop inputs. Returns true on success.
     * The caller has already rendered the inputs into the interop textures; the
     * backend handles all cross-API synchronisation. The two matrices (16
     * floats, column-major) are required by Ray Reconstruction and ignored by
     * SuperResolution.
     */
    boolean evaluate(float jitterX, float jitterY, float sharpness, float frameTimeMs,
                     float[] worldToView, float[] viewToClip);

    /** Discard temporal history on the next evaluate (teleport / resize). */
    void requestReset();

    /**
     * Read + reset the accumulated per-evaluate timing as
     * {@code [frames, glFinishNs, recordNs, submitWaitNs, evaluateNs]}, or
     * {@code null} when the backend has no live interop. Diagnostic only.
     */
    long[] consumeTimings();
}

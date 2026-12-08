package net.balancinglight.voxelr.dlss;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.vk.VulkanCore;

/**
 * {@link DlssBackend} backed by NVIDIA NGX via the bundled native shim.
 *
 * <p>Stage 1 only proves the device + NGX handshake: load the shim, locate
 * {@code nvngx.dll}, initialise NGX on the live Vulkan device and query whether
 * super-sampling is available. Feature create / evaluate (interop images, MV,
 * jitter, reset) land in stage 2 without changing this seam.
 */
public final class NgxDlssBackend implements DlssBackend {

    /** VoxelR's own NGX application id: the ASCII bytes of "VOXELR"
     *  (V=56 O=4F X=58 E=45 L=4C R=52). Any non-zero value works with the plain
     *  Init path; this one is self-documenting and not borrowed from anyone. */
    private static final long APP_ID = 0x564F58454C52L;

    private final VulkanCore core;
    private boolean initialized;
    private boolean available;
    private String  status = "not initialized";
    private int     nativeW, nativeH;
    private DlssInterop interop;

    public NgxDlssBackend(VulkanCore core) {
        this.core = core;
    }

    @Override public String  name()        { return "NGX/DLSS"; }
    @Override public boolean isAvailable() { return available; }
    public  String  status()               { return status; }

    @Override
    public boolean initialize() {
        if (initialized) return available;
        initialized = true;

        if (core == null || core.getDevice() == null
                || core.getInstance() == null || core.getPhysicalDevice() == null) {
            status = "no live Vulkan device";
            return false;
        }
        if (NgxDlssNative.ensureLoaded() == null) {
            status = "native shim unavailable: " + NgxDlssNative.loadError();
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] {}", status);
            return false;
        }

        // Optional override; a non-zero rc is non-fatal because the shim also
        // auto-discovers nvngx.dll at init time.
        // Default to the bring-your-own-DLL folder when the config leaves it
        // empty; the user drops nvngx*.dll there.
        String cfgPath = VoxelRConfig.get().dlssDll;
        if (cfgPath == null || cfgPath.isBlank()) {
            cfgPath = net.balancinglight.voxelr.util.DllFolders.dlssDir().toString();
        }
        int loadRc = NgxDlssNative.load(cfgPath);

        long inst = core.getInstance().address();
        long pd   = core.getPhysicalDevice().address();
        long dev  = core.getDevice().address();
        int rc = NgxDlssNative.init(APP_ID, System.getProperty("user.dir"), inst, pd, dev);
        if (rc != 0) {
            status = String.format("NGX_VULKAN_Init failed: 0x%08X (%s)", rc, NgxDlssNative.status());
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] {}", status);
            return false;
        }

        available = NgxDlssNative.queryAvailable();
        status = NgxDlssNative.status();
        VoxelRMod.LOGGER.info("[VoxelR][dlss] NGX init ok (loadRc={}), DLSS available={}, status={}",
            loadRc, available, status);
        return available;
    }

    @Override
    public void shutdown() {
        if (interop != null) {
            interop.destroy();
            interop = null;
        }
        if (initialized) {
            NgxDlssNative.shutdown();
        }
        initialized = false;
        available = false;
        status = "shut down";
    }

    @Override
    public void onResize(int nativeWidth, int nativeHeight) {
        this.nativeW = nativeWidth;
        this.nativeH = nativeHeight;
        // The interop targets + feature are (re)created lazily by ensureTargets.
    }

    @Override
    public int[] optimalRenderSize(int nativeWidth, int nativeHeight, int perfQuality) {
        if (!available) return null;
        return NgxDlssNative.optimalSize(nativeWidth, nativeHeight, perfQuality);
    }

    @Override
    public int[] rrOptimalRenderSize(int nativeWidth, int nativeHeight, int perfQuality) {
        if (!available) return null;
        return NgxDlssNative.rrOptimalSize(nativeWidth, nativeHeight, perfQuality);
    }

    // ---- Interop render targets + feature ------------------------------

    @Override
    public boolean ensureTargets(int internalWidth, int internalHeight,
                                 int nativeWidth, int nativeHeight, int perfQuality, int preset,
                                 boolean rr) {
        if (!available) return false;
        this.nativeW = nativeWidth;
        this.nativeH = nativeHeight;
        if (interop == null) interop = new DlssInterop(core);
        // Flags: NONE. We march display-referred LDR color, so the HDR flags are
        // deliberately NOT set. In particular AutoExposure is only valid together
        // with IsHDR (HDR radiance that has not been pre-exposed); enabling it on
        // LDR makes DLSS estimate + re-apply exposure to an already tone-mapped
        // image, double-exposing and low-passing it.
        //
        // MVLowRes is always set. Tested both ways: with our MV image this flag
        // gives noticeably more coherent history than the no-flag path, so it is
        // the fixed default (the old live G toggle has been removed).
        int createFlags = DlssInterop.FLAG_MV_LOW_RES;
        boolean ok = interop.ensure(internalWidth, internalHeight, nativeWidth, nativeHeight,
                perfQuality, preset, createFlags, rr);
        if (!ok) {
            if (rr) {
                // An RR create/eval failure must NOT disable DLSS for the session:
                // revert to Super Resolution and let the subsystem recompute the
                // (possibly different) SR optimal size next frame.
                VoxelRMod.LOGGER.warn("[VoxelR][dlss] RR bring-up failed; reverting to SR ({})",
                    NgxDlssNative.status());
                interop.destroy();
                interop = null;
                DlssSubsystem.get().onRrBringUpFailed();
                return false;
            }
            // An SR failure is still fatal for the session: retrying every frame
            // would thrash GL/VK resources.
            status = "interop unavailable";
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] interop bring-up failed; DLSS disabled for this session ({})",
                NgxDlssNative.status());
            interop.destroy();
            interop = null;
            available = false;
        }
        return ok;
    }

    @Override public int interopColorTexture()  { return interop != null ? interop.colorTexture()  : 0; }
    @Override public int interopDepthTexture()  { return interop != null ? interop.depthTexture()  : 0; }
    @Override public int interopMotionTexture() { return interop != null ? interop.motionTexture() : 0; }
    @Override public int interopOutputTexture() { return interop != null ? interop.outputTexture() : 0; }
    @Override public int interopDiffuseTexture()     { return interop != null ? interop.diffuseTexture()     : 0; }
    @Override public int interopSpecularTexture()    { return interop != null ? interop.specularTexture()    : 0; }
    @Override public int interopNormalRoughTexture() { return interop != null ? interop.normalRoughTexture() : 0; }
    @Override public int interopLinearDepthTexture() { return interop != null ? interop.linearDepthTexture() : 0; }
    @Override public boolean isRr() { return interop != null && interop.isRr(); }

    @Override
    public boolean evaluate(float jitterX, float jitterY, float sharpness, float frameTimeMs,
                            float[] worldToView, float[] viewToClip) {
        if (interop == null) return false;
        return interop.evaluate(jitterX, jitterY, sharpness, frameTimeMs, worldToView, viewToClip);
    }

    @Override
    public void requestReset() {
        if (interop != null) interop.requestReset();
    }

    @Override
    public long[] consumeTimings() {
        return interop != null ? interop.takeStats() : null;
    }
}

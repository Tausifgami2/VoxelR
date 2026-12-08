package net.balancinglight.voxelr.dlss;

import com.sun.jna.Library;
import com.sun.jna.Native;
import net.balancinglight.voxelr.VoxelRMod;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * JNA binding to the bundled {@code voxelr_ngx.dll} native shim.
 *
 * <p>The shim wraps NVIDIA NGX (DLSS) with a small flat C surface so we can call
 * it from Java without JNI headers — the same approach {@code NvPerfProbe} uses
 * for {@code nvperf_grfx_host.dll}. The shim itself is built by
 * {@code native/build-native.ps1} from
 * {@code native/voxelr_ngx.cpp} and shipped as a resource.
 *
 * <p>Every entry point is best-effort: a missing DLL or a non-NVIDIA machine
 * leaves {@link #isLoaded()} false and the whole DLSS path inert.
 */
public final class NgxDlssNative {

    private static final String RESOURCE = "/native/windows-x64/voxelr_ngx.dll";

    /** Flat C surface exposed by {@code voxelr_ngx.dll}. */
    public interface Lib extends Library {
        /** Point the shim at nvngx.dll (full path or directory); "" = auto-discover. */
        int  voxelr_ngx_load(String dllPathOrDirUtf8);
        /** NGX_VULKAN_Init. Returns 0 on success, else the raw NGX result code. */
        int  voxelr_ngx_init(long appId, String logDirUtf8,
                             long vkInstance, long vkPhysicalDevice, long vkDevice);
        /** 1 when DLSS super-sampling is available on the live device. */
        int  voxelr_ngx_query_available();
        /** Optimal internal render size for [outW,outH] at a perf-quality value. 0 = ok. */
        int  voxelr_ngx_optimal_size(int outWidth, int outHeight, int perfQuality,
                                     int[] outRenderWidth, int[] outRenderHeight);
        /**
         * Create (or recreate) the DLSS super-sampling feature. The Vulkan device
         * and command buffer are passed as raw handles. Returns 0 on success, else
         * a raw NGX result code.
         */
        int  voxelr_ngx_create(long vkDevice, long vkCmd,
                               int renderWidth, int renderHeight,
                               int targetWidth, int targetHeight,
                               int perfQuality, int createFlags);
        /**
         * Evaluate the live DLSS feature. Images/views are raw Vulkan handles;
         * formats are {@code VkFormat} enums. Returns 0 on success.
         */
        int  voxelr_ngx_evaluate(long vkCmd,
                                 long colorImg, long colorView, int colorFormat,
                                 long depthImg, long depthView, int depthFormat,
                                 long mvImg, long mvView, int mvFormat,
                                 long outImg, long outView, int outFormat,
                                 int renderWidth, int renderHeight,
                                 int targetWidth, int targetHeight,
                                 float jitterX, float jitterY, int reset,
                                 float mvScaleX, float mvScaleY,
                                 float sharpness, float frameTimeMs);
        /** Release the DLSS feature (NGX stays initialized for a later re-create). */
        void voxelr_ngx_release_feature();
        /** Set the DLSS render preset hint (0=default, 5=E, 6=F, 10=J, 11=K, 12=L, 13=M). */
        int  voxelr_ngx_set_preset(int preset);
        /** 1 when the driver/feature DLL reported Ray Reconstruction (DLSS-D) support. */
        int  voxelr_ngx_rr_available();
        /** RR-specific optimal internal render size (DLSSD optimal-settings callback). 0 = ok. */
        int  voxelr_ngx_rr_optimal_size(int outWidth, int outHeight, int perfQuality,
                                        int[] outRenderWidth, int[] outRenderHeight);
        /** 1 when the live feature is Ray Reconstruction, 0 for SuperResolution. */
        int  voxelr_ngx_is_rr();
        /** Set the RR render-preset hint (0=default, 4=D, 5=E, 6=F). Takes effect on next create. */
        int  voxelr_ngx_set_rr_preset(int preset);
        /** Create (or recreate) the DLSS Ray Reconstruction feature. Returns 0 on success. */
        int  voxelr_ngx_create_rr(long vkDevice, long vkCmd,
                                  int renderWidth, int renderHeight,
                                  int targetWidth, int targetHeight,
                                  int perfQuality, int createFlags);
        /** Evaluate the live RR feature. Images/views are raw Vulkan handles. Returns 0 on success. */
        int  voxelr_ngx_evaluate_rr(long vkCmd,
                                    long colorImg, long colorView, int colorFormat,
                                    long depthImg, long depthView, int depthFormat,
                                    long mvImg, long mvView, int mvFormat,
                                    long outImg, long outView, int outFormat,
                                    long diffuseImg, long diffuseView, int diffuseFormat,
                                    long specularImg, long specularView, int specularFormat,
                                    long normalImg, long normalView, int normalFormat,
                                    long roughImg, long roughView, int roughFormat,
                                    int renderWidth, int renderHeight,
                                    int targetWidth, int targetHeight,
                                    float jitterX, float jitterY, int reset,
                                    float mvScaleX, float mvScaleY, float frameTimeMs,
                                    float[] worldToView, float[] viewToClip);
        /** Shut NGX down and drop the loaded library handle. */
        void voxelr_ngx_shutdown();
        /** Last status / error string (static buffer, copied by JNA). */
        String voxelr_ngx_status();
    }

    private static Lib lib;
    private static boolean triedLoad;
    private static String loadError = "not attempted";

    private NgxDlssNative() {}

    public static synchronized boolean isLoaded() {
        return lib != null;
    }

    public static synchronized String loadError() {
        return loadError;
    }

    /** Extract + load the shim once. Returns the live binding or null. */
    public static synchronized Lib ensureLoaded() {
        if (lib != null) return lib;
        if (triedLoad) return null;
        triedLoad = true;
        try {
            Path dll = extractShim();
            if (dll == null) {
                loadError = "voxelr_ngx.dll not bundled in the mod jar";
                VoxelRMod.LOGGER.warn("[VoxelR][dlss] {}", loadError);
                return null;
            }
            lib = Native.load(dll.toAbsolutePath().toString(), Lib.class);
            loadError = null;
            VoxelRMod.LOGGER.info("[VoxelR][dlss] native shim loaded: {}", dll);
            return lib;
        } catch (Throwable t) {
            loadError = t.toString();
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] failed to load native shim: {}", t.toString());
            return null;
        }
    }

    /** Copy the bundled shim out of the jar to a stable temp path. */
    private static Path extractShim() throws Exception {
        try (InputStream is = NgxDlssNative.class.getResourceAsStream(RESOURCE)) {
            if (is == null) return null;
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "voxelr-native");
            Files.createDirectories(dir);
            Path out = dir.resolve("voxelr_ngx.dll");
            Files.copy(is, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return out;
        }
    }

    // ---- Thin wrappers (null-safe) -------------------------------------

    public static int load(String dllPathOrDir) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try { return l.voxelr_ngx_load(dllPathOrDir == null ? "" : dllPathOrDir); }
        catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    public static int init(long appId, String logDir,
                           long vkInstance, long vkPhysicalDevice, long vkDevice) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try { return l.voxelr_ngx_init(appId, logDir == null ? "" : logDir,
                                       vkInstance, vkPhysicalDevice, vkDevice); }
        catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    public static boolean queryAvailable() {
        Lib l = ensureLoaded();
        if (l == null) return false;
        try { return l.voxelr_ngx_query_available() != 0; }
        catch (Throwable t) { loadError = t.toString(); return false; }
    }

    /** @return {w, h} or null when the query failed. */
    public static int[] optimalSize(int outWidth, int outHeight, int perfQuality) {
        Lib l = ensureLoaded();
        if (l == null) return null;
        try {
            int[] w = new int[1];
            int[] h = new int[1];
            int rc = l.voxelr_ngx_optimal_size(outWidth, outHeight, perfQuality, w, h);
            if (rc != 0 || w[0] <= 0 || h[0] <= 0) return null;
            return new int[] { w[0], h[0] };
        } catch (Throwable t) { loadError = t.toString(); return null; }
    }

    /** Create (or recreate) the DLSS feature. @return 0 on success. */
    public static int create(long vkDevice, long vkCmd,
                             int renderWidth, int renderHeight,
                             int targetWidth, int targetHeight,
                             int perfQuality, int createFlags) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try {
            return l.voxelr_ngx_create(vkDevice, vkCmd, renderWidth, renderHeight,
                    targetWidth, targetHeight, perfQuality, createFlags);
        } catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    /** Evaluate the live DLSS feature. @return 0 on success. */
    public static int evaluate(long vkCmd,
                               long colorImg, long colorView, int colorFormat,
                               long depthImg, long depthView, int depthFormat,
                               long mvImg, long mvView, int mvFormat,
                               long outImg, long outView, int outFormat,
                               int renderWidth, int renderHeight,
                               int targetWidth, int targetHeight,
                               float jitterX, float jitterY, int reset,
                               float mvScaleX, float mvScaleY,
                               float sharpness, float frameTimeMs) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try {
            return l.voxelr_ngx_evaluate(vkCmd,
                    colorImg, colorView, colorFormat,
                    depthImg, depthView, depthFormat,
                    mvImg, mvView, mvFormat,
                    outImg, outView, outFormat,
                    renderWidth, renderHeight, targetWidth, targetHeight,
                    jitterX, jitterY, reset, mvScaleX, mvScaleY, sharpness, frameTimeMs);
        } catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    /** Set the DLSS render-preset hint (0 = engine default). Takes effect on next create. */
    public static void setPreset(int preset) {
        Lib l = ensureLoaded();
        if (l == null) return;
        try { l.voxelr_ngx_set_preset(preset); }
        catch (Throwable t) { loadError = t.toString(); }
    }

    /** True when the driver reports Ray Reconstruction (DLSS-D) support. */
    public static boolean rrAvailable() {
        Lib l = ensureLoaded();
        if (l == null) return false;
        try { return l.voxelr_ngx_rr_available() != 0; }
        catch (Throwable t) { loadError = t.toString(); return false; }
    }

    /** RR-specific optimal render size. @return {w, h} or null when the query failed. */
    public static int[] rrOptimalSize(int outWidth, int outHeight, int perfQuality) {
        Lib l = ensureLoaded();
        if (l == null) return null;
        try {
            int[] w = new int[1];
            int[] h = new int[1];
            int rc = l.voxelr_ngx_rr_optimal_size(outWidth, outHeight, perfQuality, w, h);
            if (rc != 0 || w[0] <= 0 || h[0] <= 0) return null;
            return new int[] { w[0], h[0] };
        } catch (Throwable t) { loadError = t.toString(); return null; }
    }

    /** True when the live feature is Ray Reconstruction. */
    public static boolean isRr() {
        Lib l = lib;
        if (l == null) return false;
        try { return l.voxelr_ngx_is_rr() != 0; }
        catch (Throwable t) { return false; }
    }

    /** Set the RR render-preset hint (0 = engine default). Takes effect on next create. */
    public static void setRrPreset(int preset) {
        Lib l = ensureLoaded();
        if (l == null) return;
        try { l.voxelr_ngx_set_rr_preset(preset); }
        catch (Throwable t) { loadError = t.toString(); }
    }

    /** Create (or recreate) the DLSS Ray Reconstruction feature. @return 0 on success. */
    public static int createRr(long vkDevice, long vkCmd,
                               int renderWidth, int renderHeight,
                               int targetWidth, int targetHeight,
                               int perfQuality, int createFlags) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try {
            return l.voxelr_ngx_create_rr(vkDevice, vkCmd, renderWidth, renderHeight,
                    targetWidth, targetHeight, perfQuality, createFlags);
        } catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    /** Evaluate the live RR feature. @return 0 on success. */
    public static int evaluateRr(long vkCmd,
                                 long colorImg, long colorView, int colorFormat,
                                 long depthImg, long depthView, int depthFormat,
                                 long mvImg, long mvView, int mvFormat,
                                 long outImg, long outView, int outFormat,
                                 long diffuseImg, long diffuseView, int diffuseFormat,
                                 long specularImg, long specularView, int specularFormat,
                                 long normalImg, long normalView, int normalFormat,
                                 long roughImg, long roughView, int roughFormat,
                                 int renderWidth, int renderHeight,
                                 int targetWidth, int targetHeight,
                                 float jitterX, float jitterY, int reset,
                                 float mvScaleX, float mvScaleY, float frameTimeMs,
                                 float[] worldToView, float[] viewToClip) {
        Lib l = ensureLoaded();
        if (l == null) return -1;
        try {
            return l.voxelr_ngx_evaluate_rr(vkCmd,
                    colorImg, colorView, colorFormat,
                    depthImg, depthView, depthFormat,
                    mvImg, mvView, mvFormat,
                    outImg, outView, outFormat,
                    diffuseImg, diffuseView, diffuseFormat,
                    specularImg, specularView, specularFormat,
                    normalImg, normalView, normalFormat,
                    roughImg, roughView, roughFormat,
                    renderWidth, renderHeight, targetWidth, targetHeight,
                    jitterX, jitterY, reset, mvScaleX, mvScaleY, frameTimeMs,
                    worldToView, viewToClip);
        } catch (Throwable t) { loadError = t.toString(); return -1; }
    }

    /** Release the DLSS feature without shutting NGX down. */
    public static void releaseFeature() {
        Lib l = lib;
        if (l == null) return;
        try { l.voxelr_ngx_release_feature(); }
        catch (Throwable t) { VoxelRMod.LOGGER.warn("[VoxelR][dlss] releaseFeature: {}", t.toString()); }
    }

    public static void shutdown() {
        Lib l = lib;
        if (l == null) return;
        try { l.voxelr_ngx_shutdown(); }
        catch (Throwable t) { VoxelRMod.LOGGER.warn("[VoxelR][dlss] shutdown: {}", t.toString()); }
    }

    public static String status() {
        Lib l = lib;
        if (l == null) return loadError == null ? "native shim not loaded" : loadError;
        try { return l.voxelr_ngx_status(); }
        catch (Throwable t) { return t.toString(); }
    }
}

package net.balancinglight.voxelr.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.balancinglight.voxelr.VoxelRMod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class VoxelRConfig {

    private static final Gson   GSON        = new GsonBuilder().setPrettyPrinting().create();
    private static final String CONFIG_FILE = "VoxelR.json";
    private static VoxelRConfig instance;

    // ---- Renderer ----
    public boolean enabled           = true;

    /** Render path: "compute" (default), "fragment" (legacy), "auto" (compute if supported).
     *  Compute is the default so a fresh install works out of the box; it falls
     *  back to fragment automatically if the GPU/driver lacks compute support. */
    public String renderPath         = "compute";

    /** Phase 2 shader pack to apply on top of the core march; "" = core only.
     *  F7 cycles available packs and updates this field. */
    public String activePack         = "";

    /** Render distance in chunks. ChunkRequestManager loads up to this distance. */
    public int renderDistance        = 32;

    /** Vanilla simulation distance — keep small. VoxelR extends render beyond this. */
    public int simulationDistance    = 12;

    public boolean gpuFrustumCulling = true;
    public boolean sparseGrid        = true;

    /** When true, interpolates light across block faces (vanilla smooth lighting). Off = flat per-face light. */
    public boolean smoothLighting    = true;

    // ---- Debug ----
    public boolean showDebugOverlay  = false;
    public boolean showGpuTiming     = false;
    public boolean logSsboEvents     = false;

    /**
     * When true, loads the developer tooling: the NVPerf hardware-counter SDK
     * (JNA + native {@code nvperf_grfx_host} DLL, its structs), the
     * {@code VOXELR_PROFILE} march variant, perf captures, and the F7/F8/F9
     * visual debug views. When false (default) none of it is initialised or
     * loaded at startup, and the per-frame debug key polling is skipped.
     */
    public boolean devtools          = false;

    // When true, cancels vanilla chunk rendering so only VoxelR blocks are visible.
    public boolean hideVanillaTerrain = true;

    // ---- Memory / Chunk Management ----
    public boolean memoryShrinkEnabled   = true;
    public double  memoryShrinkThreshold = 0.88;
    public double  memoryRestoreThreshold = 0.60;
    public double  memoryShrinkFactor    = 0.70;
    /** When true, chunks outside render distance are unloaded from the sparse grid. */
    public boolean chunkUnloadEnabled    = true;

    /** When true, freezes chunk loading/unloading to prevent boundary stutter. */
    public boolean freezeChunkLoading    = false;

    /** When true, disables fog so all loaded chunks are visible at full opacity. */
    public boolean hideFog               = false;

    // ---- Performance ----
    public int maxDiffWritesPerFrame = 65536;
    public int ssboPreallocMb        = 4096;
    public int diffWorkerThreads     = 0; // 0 = auto

    /**
     * Pack node block data into 4-bit palette slots (2084 B/slot instead of
     * 8192 B). Cuts block-buffer VRAM ~64% at typical coverage. Compute path
     * only: the legacy fragment shaders still assume the 8192 B stride, so this
     * is forced off when the march runs on a fragment variant.
     */
    public boolean blockPalette      = true;

    // ---- Vulkan RT sub-device (P0) ----
    /** Render API for the march: "gl" (current GL compute, default), "vulkan" (RT cores, once P1 lands). */
    public String rtApi        = "gl";
    /** P0 visual proof: overlay the Vulkan->GL imported test image (animated pattern). */
    public boolean vkDebugTest = false;

    // ---- DLSS (temporal super-resolution, Vulkan/NGX) ----
    /**
     * Master switch for the DLSS upscaler. Brings up the Vulkan sub-device and
     * NVIDIA NGX, then upscales the DDA march output. Deliberately INDEPENDENT of
     * {@link #vkDebugTest}: this path never builds the RT scene / BVH (no RT
     * cores, no BLAS/TLAS), it only uses the device + GL/VK interop. False keeps
     * the feature completely inert.
     */
    public boolean vkDlss = false;
    /** DLSS quality mode: "off" | "dlaa" | "quality" | "balanced" | "performance" | "ultra". */
    public String  dlssMode = "quality";
    /**
     * DLSS render-preset hint. "default" keeps the engine default (preset K, the
     * transformer model, for Quality/DLAA/Balanced). "e"/"f" select the older,
     * much cheaper CNN model; "j"/"k"/"l"/"m" pick transformer variants. The
     * preset directly controls the per-frame DLSS GPU cost.
     */
    public String  dlssPreset = "default";
    /**
     * Diagnostic only. When true, the DLSS evaluate records the full interop
     * path (glFinish → barrier → submit → wait) but SKIPS the NGX dispatch, so
     * the measured cost is the pure GL↔VK interop bubble with zero DLSS compute.
     * The presented image will be stale/garbage while this is on. Real cost minus
     * this = the exact DLSS model cost.
     */
    public boolean dlssProbeMode = false;
    /**
     * Sharpening strength applied to the presented image when DLSS is active
     * (0 = off, ~0.3-0.8 for a clearly crisper reconstruction). This drives our
     * own unsharp-mask pass in the present blit; the matching NGX Sharpness
     * parameter is also forwarded but is deprecated and ignored by modern
     * runtimes, so this is what actually has an effect.
     */
    public float   dlssSharpness = 0.5f;
    /**
     * Apply NVIDIA's recommended negative texture LOD bias while DLSS is active
     * (DLSS Programming Guide §3.5): {@code bias = log2(renderW/displayW) - 1}.
     * This samples the block atlas at roughly display resolution instead of the
     * lower internal resolution, recovering close-range texture crispness.
     */
    public boolean dlssMipBias = true;
    /**
     * Extra offset added to the automatic DLSS LOD bias (the guide's "epsilon").
     * Positive values reduce the bias (softer, more stable); negative sharpens
     * further. Range roughly -1..+1.
     */
    public float   dlssMipBiasEpsilon = 0f;
    /**
     * Let DLSS estimate exposure internally
     * ({@code NVSDK_NGX_DLSS_Feature_Flags_AutoExposure}). This flag is only
     * valid together with {@code IsHDR}: it expects HDR radiance that has not
     * been pre-exposed. We output display-referred LDR, so it must stay off on
     * the current path — enabling it double-exposes an already tone-mapped
     * image and softens it. Reserved for a future HDR/float render path.
     */
    public boolean dlssAutoExposure = false;
    /**
     * Use DLSS Ray Reconstruction (DLSS-D) instead of SuperResolution: the same
     * temporal upscaler but fed the G-buffer (diffuse/specular albedo, world
     * normals, roughness) and a linear view-space depth buffer. RR includes a
     * ray-reconstruction denoiser; the core march is deterministic here, so this
     * is an experiment to see whether RR's temporal path removes the residual
     * temporal blur seen with SR. Live-toggled with a debug key.
     */
    public boolean dlssRr = false;
    /** RR render-preset hint: "d" | "e" (transformer, default) | "f". */
    public String  dlssRrPreset = "e";
    /**
     * Optional explicit path to the NGX loader DLL ("nvngx.dll") or a directory
     * to search for it. Empty = auto-discover (nvidia driver store, Remix deps).
     */
    public String  dlssDll = "";
    /** Max ray length (world blocks) for the RT trace. Shorter = fewer AABB
     *  candidates per ray and less TLAS traversal; the visible world out to the
     *  render distance needs roughly renderDistance*16*1.5. Default 256 covers
     *  ~16 chunks, so out-to-fog rays stop early. */
    public float   rtMaxDist   = 256f;
    /** Resolution test (range is 512..say 2048): dispatch this many rays grid
     *  (e.g. 2048 = 4.2M rays) even though the 512x512 interop image is the
     *  only stored view region. Use to find whether fps is RT-core bound or
     *  host-pipeline bound. 0/512 = normal single 512x512 dispatch. */
    public int     rtTestRes   = 0;
    /** Isolation test: skip the per-ray stats atomics (host-visible)
     *  accumulation). Set true to tell whether the atomics (not the RT cores)
     *  cap fps at high ray counts. */
    public boolean rtNoStats   = false;
    /** BLAS builds per frame: how many section BLASes one frame may build
     *  (all synchronous, one submitAndWait). Higher = faster initial world
     *  build (428k sections / batch size = number of frames to finish), at
     *  the cost of a longer single-frame stall. Default 256. */
    public int     rtBuildBatch = 256;
    /** Isolation test: skip sampleBlock's per-hit uBlockData read (pick a
     *  flat per-section color instead). Set true to tell whether the 3.5 GB
     *  host-visible block-payload reads (not the RT cores) cap fps when
     *  looking at dense terrain (e.g. straight down). */
    public boolean rtNoSample   = false;

    /** RT textures: sample the block atlas in the ray-query trace. Off =
     *  flat atlas-derived colors (cheaper; A/B test for the texture fetch). */
    public boolean rtTextures   = true;

    /** RT trace path: "query" = ray-query compute dispatch (correct nearest
     *  hit kept manually; visits every candidate), "pipeline" =
     *  VK_KHR_ray_tracing_pipeline (hardware nearest-hit: the driver finds
     *  the closest hit and runs the closest-hit shader once per ray).
     *  Falls back to "query" if the pipeline path cannot initialize. */
    public String rtTrace      = "query";

    // -------------------------------------------------------------------------

    private VoxelRConfig() {}

    public static VoxelRConfig get() {
        if (instance == null) load();
        return instance;
    }

    /** Independent copy, for edit-then-apply settings screens. */
    public static VoxelRConfig copyOf(VoxelRConfig src) {
        return GSON.fromJson(GSON.toJson(src), VoxelRConfig.class);
    }

    public static void load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE);
        if (Files.exists(path)) {
            try {
                String json = Files.readString(path);
                VoxelRConfig loaded = GSON.fromJson(json, VoxelRConfig.class);
                // Raw tree so newly-added fields can keep their declared default
                // when the on-disk config predates them (GSON leaves absent
                // numeric/boolean fields at 0/false, not the initializer).
                JsonObject root = GSON.fromJson(json, JsonObject.class);
                // Merge with defaults so new fields always get their default value
                instance = new VoxelRConfig();
                instance.enabled = loaded.enabled;
                instance.renderPath = loaded.renderPath == null ? "compute" : loaded.renderPath;
                instance.activePack = loaded.activePack == null ? "" : loaded.activePack;
                instance.renderDistance = loaded.renderDistance;
                instance.simulationDistance = loaded.simulationDistance;
                instance.gpuFrustumCulling = loaded.gpuFrustumCulling;
                instance.smoothLighting = loaded.smoothLighting;
                instance.showDebugOverlay = loaded.showDebugOverlay;
                instance.showGpuTiming = loaded.showGpuTiming;
                instance.logSsboEvents = loaded.logSsboEvents;
                instance.devtools = root.has("devtools") ? loaded.devtools : instance.devtools;
                instance.hideVanillaTerrain = root.has("hideVanillaTerrain") ? loaded.hideVanillaTerrain : instance.hideVanillaTerrain;
                instance.memoryShrinkEnabled = loaded.memoryShrinkEnabled;
                instance.memoryShrinkThreshold = loaded.memoryShrinkThreshold;
                instance.memoryRestoreThreshold = loaded.memoryRestoreThreshold;
                instance.memoryShrinkFactor = loaded.memoryShrinkFactor;
                instance.chunkUnloadEnabled = loaded.chunkUnloadEnabled;
                instance.freezeChunkLoading = loaded.freezeChunkLoading;
                instance.hideFog = loaded.hideFog;
                instance.maxDiffWritesPerFrame = loaded.maxDiffWritesPerFrame;
                instance.ssboPreallocMb = loaded.ssboPreallocMb;
                instance.diffWorkerThreads = loaded.diffWorkerThreads;
                instance.blockPalette = loaded.blockPalette;
                instance.rtApi = loaded.rtApi == null ? "gl" : loaded.rtApi;
                instance.vkDebugTest = loaded.vkDebugTest;
                instance.vkDlss = loaded.vkDlss;
                instance.dlssMode = loaded.dlssMode == null ? "quality" : loaded.dlssMode;
                instance.dlssPreset = loaded.dlssPreset == null ? "default" : loaded.dlssPreset;
                instance.dlssProbeMode = loaded.dlssProbeMode;
                instance.dlssSharpness = root.has("dlssSharpness") ? loaded.dlssSharpness : instance.dlssSharpness;
                instance.dlssMipBias = root.has("dlssMipBias") ? loaded.dlssMipBias : instance.dlssMipBias;
                instance.dlssMipBiasEpsilon = root.has("dlssMipBiasEpsilon") ? loaded.dlssMipBiasEpsilon : instance.dlssMipBiasEpsilon;
                instance.dlssAutoExposure = root.has("dlssAutoExposure") ? loaded.dlssAutoExposure : instance.dlssAutoExposure;
                instance.dlssDll = loaded.dlssDll == null ? "" : loaded.dlssDll;
                instance.rtMaxDist = loaded.rtMaxDist > 0f ? loaded.rtMaxDist : 256f;
                instance.rtTestRes = loaded.rtTestRes > 0 ? loaded.rtTestRes : 0;
                instance.rtNoStats = loaded.rtNoStats;
                instance.rtBuildBatch = loaded.rtBuildBatch > 0 ? loaded.rtBuildBatch : 256;
                instance.rtNoSample = loaded.rtNoSample;
                instance.rtTextures = loaded.rtTextures;
                instance.rtTrace = loaded.rtTrace == null ? "query" : loaded.rtTrace;
                // Persist newly-added fields (e.g. devtools) so they show up in
                // VoxelR.json for the user to flip.
                if (!root.has("devtools")) save();
            } catch (IOException e) {
                VoxelRMod.LOGGER.warn("[VoxelR] Failed to load config: {}", e.getMessage());
                instance = new VoxelRConfig();
            }
        } else {
            instance = new VoxelRConfig();
            save();
        }
    }

    public static void save() {
        if (instance == null) return;
        Path path = FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE);
        try {
            Files.writeString(path, GSON.toJson(instance));
        } catch (IOException e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Failed to save config: {}", e.getMessage());
        }
    }
}

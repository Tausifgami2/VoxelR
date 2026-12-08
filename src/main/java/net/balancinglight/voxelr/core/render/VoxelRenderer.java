package net.balancinglight.voxelr.core.render;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTerrainRenderContext;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.model.effects.SpearAnimations;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.Fluids;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SwingAnimationType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.glfw.GLFW;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.api.VoxelRAPI;
import net.balancinglight.voxelr.api.event.RenderContext;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.pipeline.AtlasUVBuffer;

import net.balancinglight.voxelr.core.render.pipeline.BlockMaterialTable;
import net.balancinglight.voxelr.core.render.pipeline.BlockShapeData;
import net.balancinglight.voxelr.core.render.pipeline.LightDataStore;
import net.balancinglight.voxelr.core.render.pipeline.SSBOManager;
import net.balancinglight.voxelr.core.render.shader.ShaderProgram;
import net.balancinglight.voxelr.core.world.ChunkNode;
import net.balancinglight.voxelr.core.world.BlockStateToId;
import net.balancinglight.voxelr.core.world.LightSectionData;
import net.balancinglight.voxelr.core.world.LightSourceStore;
import net.balancinglight.voxelr.core.world.VoxelWorld;
import net.balancinglight.voxelr.util.GlUtil;
import net.balancinglight.voxelr.vk.VkInteropTest;
import net.balancinglight.voxelr.vk.VkRTScene;
import net.balancinglight.voxelr.vk.VkShapeData;
import net.balancinglight.voxelr.vk.VulkanCore;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL32.*;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.opengl.GL40.*;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL43.*;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.lwjgl.system.MemoryUtil;

public final class VoxelRenderer {

    private final VoxelWorld world;
    private final java.util.Random flickerRandom = new java.util.Random();
    private float blockLightFlicker;

    // Weather-reactive pack uniforms (api-1 packs opt in; inactive shaders get
    // location -1 and are ignored). State is accumulated across frames so
    // wetness genuinely PERSISTS after rain ends instead of snapping back.
    private float weatherWetness = 0.0f;
    private double lastWeatherSeconds = -1.0;
    private boolean wasUnderwater;
    private double lastSurfaceBreakSecs = -1.0;

    private final SSBOManager          ssboManager          = new SSBOManager();
    private final AtlasUVBuffer        atlasUVBuffer        = new AtlasUVBuffer();
    private final BlockShapeData        blockShapeData      = new BlockShapeData();
    private static final int MAX_NODE_UPLOADS_PER_FRAME = Integer.MAX_VALUE;
    private ChunkNode[] leftoverDirtyNodes = new ChunkNode[0];

    private ShaderProgram voxelShader;
    private ShaderProgram voxelShaderNoWater;
    private ShaderProgram voxelShaderFallback;
    // Bake-time march variants [rt 0/1][post 0/1]. Phase 0 core strip: every
    // index compiles to the same "voxel_compute_core" program (no #defines) —
    // this table is the seed of the Phase-2 shader-pack variant baking, where
    // each slot will map to a pack's march + its own defines. Only [1][1] is
    // built at init; the R/P hot-swap was removed with the post + reflection
    // experiments.
    private final ShaderProgram[][] computeVariants = new ShaderProgram[2][2];
    private int compileVariantRt   = -1;
    private int compileVariantPost = -1;
    // Phase 2 shader pack: when activePack is set, its compiled program
    // replaces the core march entirely; the core variant stays as fallback.
    private ShaderProgram packProgram;
    private net.balancinglight.voxelr.core.render.shader.pack.ShaderPack activePack;
    private String lastPackError;
    // Multi-pass: pack-declared "passes" running before/after the main march at
    // their own resolution. Empty (and completely inert, zero buffers/dispatches
    // allocated) whenever the active pack declares no passes.
    private final List<ComputePass> activePasses = new ArrayList<>();
    // Post passes sample the main march output through this full-res copy
    // (samplers u_MainColor / u_MainDepth). The main output cannot be sampled
    // in place by a later pass, so one copy is made per frame when needed.
    // Allocated only when a post pass exists (zero overhead otherwise).
    private int mainBodyColorTex = 0;
    private int mainBodyDepthTex = 0;
    private int mainBodyWidth = 0;
    private int mainBodyHeight = 0;
    private ShaderProgram blitShader;
    private boolean useWaterShader = true;
    private boolean useSSBO = true;
    private boolean useBufferTextures = false;
    private boolean useCompute = false;
    private int     bufTexSpatialIdx = 0;
    private int     bufTexChunkColors = 0;

    // Compute shader output textures
    private int computeColorTex = 0;
    private int computeDepthTex = 0;
    // DLSS motion-vector target (RG16F). >0 only on the DLSS path, where it
    // aliases the interop image; the legacy path leaves it 0 and never writes MVs.
    private int computeMvTex = 0;
    // Ray Reconstruction G-buffer targets (bindings 5-8). Aliased from the DLSS
    // interop images only when RR is active; 0 otherwise (stores are gated by
    // u_WriteGBuffer).
    private int computeDiffuseTex = 0;
    private int computeSpecularTex = 0;
    private int computeNormalRoughTex = 0;
    private int computeLinearDepthTex = 0;
    // World->view and view->clip matrices for RR, captured once per frame before
    // setCommonUniforms clobbers the shared cached matrices.
    private final float[] rrWorldToView = new float[] {
        1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f };
    private final float[] rrViewToClip = new float[] {
        1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f };
    private final Matrix4f rrViewMatTmp = new Matrix4f();
    // True when the compute color/depth/mv textures are owned by the DLSS
    // interop layer (must not be deleted by us) rather than GL-allocated here.
    private boolean computeTexturesInteropOwned = false;
    // Previous frame's view-projection, fed to the shader for motion vectors.
    private final float[] prevFrameVp = new float[] {
        1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f };
    // P0 interop proof: Vulkan-written image imported as a GL texture (debug
    // corner overlay when vkDebugTest is on). Null when unavailable.
    private VkInteropTest interopTest;
    // P1 ray-tracing scene: BLAS-per-section + TLAS + ray-query compute that
    // traces into the interop image. Null when unavailable.
    private VkRTScene rtScene;
    private final VkShapeData shapeData = new VkShapeData();
    // R32F buffer texture with the RT first-non-air distance (512x512), read
    // by voxel.comp to jump the march over empty space. 0 = unavailable.
    private int prepassTexId = 0;
    private int computeFbo = 0;
    private int computeTexWidth = 0;
    private int computeTexHeight = 0;
    /** Blit target used to fold a pack's final post-pass display image into the
     *  DLSS interop color texture (format-converting RGBA16F->RGBA8). Lazily
     *  created, only touched on the DLSS+post-pass path. */
    private int interopBlitFbo = 0;

    private boolean initialized      = false;
    private boolean initFailed       = false;
    private long    frameIndex       = 0L;
    private int     visibleNodeCount = 0;
    private long    lastAllocatedCount = 0L;
    private boolean metaDumped = false;
    private boolean lightDebugDumped = false;
    private boolean debugSkinUv = false;
    private boolean f9Held = false;
    private boolean f4Held = false;
    private int     debugCountersSsbo = -1;
    // Data-only light-source list (see LightSourceStore). Exposed as an RGBA32F
// buffer texture on unit 19 (two texels per source), NOT an SSBO: the march
// already sits at the driver's bindable-storage-buffer cap, and a buffer
// texture costs none. Unit 19 is above the 0-18 units the legacy fragment
// path uses.
private static final int LIGHT_SOURCE_UNIT   = 19;
    private static final int MAX_LIGHT_SOURCES   = 64;
    private int     lightSourceBuf    = -1;
    private int     lightSourceTex    = 0;
    private int     lightSourceCount  = 0;
    private FloatBuffer lightSourceUpload;
    private int     playerProxySsbo   = -1;
    private int     playerProxyTex    = -1;
    private int     materialTex       = 0;
    private int     materialBuf       = 0;
    private int     waterIdTex        = 0;
    private int     waterIdBuf        = 0;
    private int     skinTexId         = 0;
    private Identifier skinTexRes     = null;
    private float   skinTexLegacy     = 0.0f;
    private boolean skinSlim          = false;
    private boolean skinUploadAttempted  = false;
    private int     uploadedSkinTex  = 0;
    private int     capeTexId         = 0;
    private Identifier capeTexRes     = null;
    // Cape sprite rect (u0,v0,u1,v1) in the player's cape texture; all zero = no cape.
    private final float[] playerCapeRect = new float[4];
    private int     playerBoxCount    = 0;
    private float   playerBoxMinY     = Float.MAX_VALUE;
    private float   playerBoxMaxY     = -Float.MAX_VALUE;
    private int     playerMeshSsbo    = -1;
    private int     playerMeshTex     = -1;
    // Exact-mesh buffer: slot0 meta vec4(cubeCount,minY,maxY,0), then one
    // header vec4(part,flags,0,0) + 8 corner vec4 per cube, max 64 cubes.
    // Dedicated buffer, read by the shader as a buffer texture (unit 12):
    // playerCubes @0 vec4[577], then playerUvRects vec4[64] @9232. A dedicated
    // allocation so the world-loader's heightmap realloc (which zeroes the
    // binding-16 buffer) can never touch it.
    private static final int PLAYER_MAX_CUBES    = 64;
    private static final int PLAYER_CUBE_FLOATS  = (1 + 9 * PLAYER_MAX_CUBES) * 4;  // 2308
    private static final int PLAYER_RECT_FLOATS  = PLAYER_MAX_CUBES * 4;            // 256
    private static final int PLAYER_PROXY_BYTES  = (PLAYER_CUBE_FLOATS + PLAYER_RECT_FLOATS) * 4; // 10256
    // Binding-16 buffer (std430), four regions in order:
    //   @0    10 prof uints                       (40 bytes)
    //   @40   one-shot F4 step histogram, 20 uints (80 bytes)
    //   @120  F4 spin forensics,     29 uints     (116 bytes)
    //   @236  F4 per-skip-tier,      21 uints     (84 bytes)
    //   @320  heightmap[]            (runtime-sized)
    // The shader block in voxel.comp must list these in the same order; changing
    // any count here requires the matching change there or the readback shifts.
    private static final int HIST_BASE          = 40;
    // F4 spin-forensics region at byte 120: 20 scalar uints (xHit..spThin) then
    // spTbin[8] then nudgeIneffective = 29 uints total = 116 bytes.
    // Verified against the shader block declaration order in voxel.comp.
    private static final int FORENSICS_BASE     = 120;
    // Per-skip-tier effectiveness at byte 236: 21 uints (7 tiers x
    // attempts/fires/savedX16) = 84 bytes, so heightmap[] starts at 320.
    // Index order must match the shader ProfCounters block.
    private static final int TIER_STATS_BASE    = 236;
    private static final int TIER_STATS_UINTS   = 21;
    private static final int HEIGHTMAP_BYTES_OFF = TIER_STATS_BASE + TIER_STATS_UINTS * 4;
    private static final int HEIGHTMAP_BASE      = HEIGHTMAP_BYTES_OFF;
    // Whole profiler head read back on F4 capture: everything before heightmap[].
    private static final int PROFILE_BYTES      = HEIGHTMAP_BYTES_OFF;
    // Cube header .y flags: outer overlay layer, held item, cape.
    private static final float PLAYER_FLAG_OUTER = 1.0f;
    private static final float PLAYER_FLAG_ITEM  = 2.0f;
    private static final float PLAYER_FLAG_CAPE  = 4.0f;
    // Arm the player-proxy bake only once VoxelR has uploaded a real world
    // (>=1k nodes). During world join the player/render state is unstable
    // (C2M streams chunks on worker threads), and a bake in that window just
    // fails or zeroes the buffer. Waiting on OUR OWN node count is simpler and
    // more robust than inspecting Minecraft's world-load state.
    private static final long PLAYER_BAKE_ARM_NODES = 1000;
    private boolean playerBakeArmed  = false;
    private FloatBuffer playerBoxBuffer = MemoryUtil.memAllocFloat((1 + 9 * PLAYER_MAX_CUBES) * 4);
    private FloatBuffer playerUvBuffer  = MemoryUtil.memAllocFloat(PLAYER_MAX_CUBES * 4);
    private FloatBuffer playerBoxZeroes;
    // Held-item sprite rects (u0,v0,u1,v1) in the blocks atlas; all zero = empty hand.
    private final float[] playerItemRect0 = new float[4];
    private final float[] playerItemRect1 = new float[4];
    private int     itemAtlasId       = 0;
    private boolean profilePending   = false;
    private boolean profileHistogramArmed = false;
    private ShaderProgram profileMarchProgram = null;
    /** GLSL compile error from the VOXELR_PROFILE variant, or null if it compiled.
     *  Gradle cannot compile GLSL, so shader errors only surface in-game; keeping
     *  this lets the F4 dump say "this capture is void" instead of printing zeros
     *  that read like a legitimate measurement. */
    private String profileCompileError = null;
    // GL_TIME_ELAPSED query ids: [0]=uploads [1]=pre-march [2]=ray march [3]=blit [4]=post
    private int[]   profileQueries    = null;
    private long[]  profileGpuNanos   = new long[5];
    private long    profileCpuFrameNanos = 0L;
    private long    profileCpuStartNanos = 0L;
    private boolean profileFrameActive = false;
    private boolean profileFrameCaptured = false;
    // CPU-side phase timings: [0]=uploads [1]=spatial index [2]=bind/pre-march
    // [3]=draw opaque [4]=post
    private long[]  profileCpuPhaseNanos = new long[6];
    private int     cpuPhaseCur = -1;
    private long    cpuPhaseStart = 0L;
    private long    lastDebugLog = 0L;
    private RenderContext cachedRenderContext = null;
    private boolean frameDrawn = false;
    private int     rayMarchVao = -1;

    // DLSS per-frame cost rolled up over ~1 s for the periodic diagnostic log.
    private int     dlssTimingFrames = 0;
    private long    dlssTimingGlFinish = 0L;
    private long    dlssTimingRecord = 0L;
    private long    dlssTimingWait = 0L;
    private long    dlssTimingEval = 0L;
    private long    dlssTimingWindowStart = 0L;

    // Real frame time handed to NGX (DLSS uses it to weight history). Previously
    // hardcoded to 16 ms, which at 120-160 fps told DLSS to accumulate as if the
    // frame rate were 60 - i.e. to over-blend, the exact "blurrier while still"
    // symptom. Measured from the wall clock instead.
    private long    dlssLastFrameNanos = 0L;

    // Aux FBO that mirrors the main render target (same color + depth textures),
    // so depth writes actually land in the depth buffer entities test against.
    private int     mainTargetFbo = -1;
    private int     mainTargetColorId = -1;
    private int     mainTargetDepthId = -1;
    private int     mainTargetWidth = -1;
    private int     mainTargetHeight = -1;

    private int chunkColorSsbo = -1;
    /** Per-block biome tint per chunk column: 16x16 blocks x 4 classes x RGB565
     *  = 1024 shorts = 512 uints (2 KB). */
    private static final int TINT_UINTS_PER_COLUMN = 512;
    // TEST: pin the tint table side to the rd=120 value for every render
    // distance, so the modulo index into the tint table is byte-identical at
    // rd=45 and rd=120. If rd=45 comes good with this, the index/N was the
    // bug; if not, the index is exonerated. (256 is already a power of two.)
    private static final int PINNED_TINT_N = 256;
    private static int pow2ceil(int v) {
        int p = 1;
        while (p < v) p <<= 1;
        return p;
    }
    /** First uint of the tint region inside chunkColorSsbo (= capacity*4). */
    private int cellTintUintOffset = 0;
    /** Side of the modulo-indexed chunk-column tint table (columns). */
    private int tintTableN = 0;
    private int occupancySsbo = -1;
    private int spatialIndexSsbo = -1;
    private int spatialIndexSizeX = 0;
    private int spatialIndexSizeZ = 0;
    private int spatialIndexSizeY = 0;
    private int lastWaterFlagCount = -1;
    private int spatialOriginCx = 0;
    private int spatialOriginCz = 0;
    private int spatialOriginCy = -4;
    private int lastSpatialCx = Integer.MAX_VALUE;
    private int lastSpatialCz = Integer.MAX_VALUE;
    private boolean spatialIndexDirty = true;
    // Column height map: topmost non-air Y per 16x16 column, used by the
    // compute shader to jump sky rays across whole air columns.
    private final ColumnHeightMap columnHeightMap = new ColumnHeightMap();
    private int heightmapCapacityBytes = 0;
    // Info-only rebuilds (new light slots) are throttled: slot allocation
    // happens every frame during the initial fill, and a full spatial-index
    // rebuild per frame tanks FPS. Camera moves/geometry changes still
    // rebuild immediately.
    private long lastSpatialRebuildNanos = 0;
    private static final long INFO_REBUILD_INTERVAL_NANOS = 300_000_000L;
    private final Matrix4f frustumMtx = new Matrix4f();

    private final float[] cachedVpResult = new float[16];
    private final float[] cachedInvVp = new float[16];
    private final float[] cachedInvDirVp = new float[16];
    // DLSS MV basis: clip->prevClip = prevVP * inverse(VP), built once per frame
    // in DOUBLE precision then stored as float. Double matters: in float32 the
    // product of two ~300-unit-translated matrices is NOT identity (it is off by
    // ~1e-4, i.e. ~0.06 px), which is exactly the static smear/shake. In double
    // it is identity to ~1e-13, so a static camera yields MV ~0.
    private final float[] cachedClipToPrevVp = new float[16];
    private final Matrix4f cachedPrevVpMat = new Matrix4f();
    private final Matrix4d cachedVpMatD = new Matrix4d();
    private final Matrix4d cachedClipToPrevMatD = new Matrix4d();
    private final double[] cachedClipToPrevVpD = new double[16];
    private final Matrix4f cachedVpMat = new Matrix4f();
    private final Matrix4f cachedInvVpMat = new Matrix4f();
    private final Matrix4f cachedDirVpMat = new Matrix4f();
    private final Matrix4f cachedInvDirVpMat = new Matrix4f();

    // RT scene camera: inverse view-projection of the real game camera,
    // rebuilt each frame in updateRtCamera().
    private final Matrix4f rtViewMat = new Matrix4f();
    private final Matrix4f rtVpMat = new Matrix4f();
    private final float[] rtInvVpResult = new float[16];

    public VoxelRenderer(VoxelWorld world) {
        this.world = world;
    }

    private void initialize() {
        if (initialized || initFailed) return;

        VoxelRMod.LOGGER.info("[VoxelR] Initializing GPU renderer…");
        GlUtil.logGpuInfo();

        var support = GlUtil.checkSupport();
        if (!support.canRender()) {
            VoxelRMod.LOGGER.error("[VoxelR] No render path available (SSBO={} BufTex={}) — renderer disabled.",
                support.ssbo, support.bufferTextures);
            initFailed = true;
            return;
        }

        useSSBO = support.ssbo;
        useBufferTextures = support.bufferTextures && !useSSBO;

        GlUtil.SSBO_ENABLED = useSSBO;
        if (!useSSBO) {
            GlUtil.BUFFER_TARGET = GL_COPY_WRITE_BUFFER;
        }

        VoxelRMod.LOGGER.info("[VoxelR] Render path: {}",
            useSSBO ? "SSBO (standard)" : useBufferTextures ? "Buffer Textures (fallback)" : "NONE");

        // Try compute shader path (requires GL 4.3+ compute)
        String renderPath = VoxelRConfig.get().renderPath == null ? "compute" : VoxelRConfig.get().renderPath.toLowerCase();
        boolean wantCompute = "auto".equals(renderPath) ? (useSSBO && support.compute) : "compute".equals(renderPath);

        // Palette packing changes the node slot stride, so it has to be decided
        // before the march is compiled (the shader bakes in the stride) and
        // before SSBOManager.initialize() sizes the buffers. Compute-only: the
        // fragment variants still assume the 8192 B stride, so a config that
        // asks for both resolves to legacy here.
        boolean computeOk = wantCompute && useSSBO && support.compute;
        boolean paletteWanted = computeOk && VoxelRConfig.get().blockPalette;
        ssboManager.setPaletteEnabled(paletteWanted);
        if (VoxelRConfig.get().blockPalette && !computeOk) {
            VoxelRMod.LOGGER.info("[VoxelR] blockPalette ignored: the packed 2084 B slot layout "
                + "is compute-only and renderPath=\"{}\" does not select it.", renderPath);
        }

        if (computeOk) {
            try {
                // Build the march variant for the current config now (loading
                // hitch at init instead of mid-game). Phase 0 core strip: every
                // variant index maps to the same "voxel_compute_core" program,
                // built here at (1,1).
                computeVariants[1][1] = buildComputeVariant(1, 1);
                useCompute = true;
                VoxelRMod.LOGGER.info("[VoxelR] Compute shader path enabled (renderPath=\"{}\").",
                    renderPath);
            } catch (Exception e) {
                VoxelRMod.LOGGER.warn("[VoxelR] Compute shader failed, falling back to fragment: {}", e.getMessage());
                useCompute = false;
                // Fragment expects the 8192 B stride; buffers must not be
                // allocated with the packed stride.
                ssboManager.setPaletteEnabled(false);
            }
        } else {
            VoxelRMod.LOGGER.info("[VoxelR] Compute shader path skipped (renderPath=\"{}\").", renderPath);
        }

        // Blit shader for compositing compute output to main framebuffer
        if (useCompute) {
            try {
                blitShader = new ShaderProgram("blit");
                blitShader.link("voxelr:shaders/program/blit.vert", "voxelr:shaders/program/blit.frag");
                blitShader.use();
                blitShader.setUniform1i("u_ColorTex", 0);
                blitShader.setUniform1i("u_DepthTex", 1);
                blitShader.stop();
            } catch (Exception e) {
                VoxelRMod.LOGGER.warn("[VoxelR] Blit shader failed, disabling compute path: {}", e.getMessage());
                useCompute = false;
                ssboManager.setPaletteEnabled(false);
            }
        }

        // Apply the configured shader pack on top of the core march (Phase 2).
        // Compile happens now on the render thread; failure keeps the core.
        if (useCompute) {
            String wanted = VoxelRConfig.get().activePack == null ? "" : VoxelRConfig.get().activePack;
            if (!wanted.isBlank()) {
                applyPack(wanted);
            }
        }

        ssboManager.initialize();

        // P0 interop proof-of-life: Vulkan compute writes an image, exported
        // to GL as a shared texture, drawn as a corner overlay. Only when the
        // vkDebugTest flag is on; a failure logs and disables itself.
        if (VoxelRConfig.get().vkDebugTest && VulkanCore.isLoaded()) {
            var win = Minecraft.getInstance().getWindow();
            interopTest = VkInteropTest.tryCreate(win.getWidth(), win.getHeight());
        }
        if (interopTest != null) {
            rtScene = VkRTScene.tryCreate(interopTest);
            if (rtScene != null) {
                interopTest.setFrameSource(rtScene);
                // RT prepass: first-non-air distance per pixel, imported as a
                // R32F buffer texture the DDA march reads to jump empty space.
                prepassTexId = rtScene.getPrepassGlTex();
                if (prepassTexId > 0) {
                    VoxelRMod.LOGGER.info("[VoxelR] RT prepass bound: texture {}", prepassTexId);
                }
            }
        }
        // RT-as-renderer: with rtApi=vulkan the interop overlay becomes
        // fullscreen so the ray-traced image IS the visible frame.
        if (interopTest != null && "vulkan".equals(VoxelRConfig.get().rtApi)) {
            interopTest.setOverlayFullscreen(true);
        }
        blockShapeData.initialize();
        shapeData.set(blockShapeData.getCpuOffsets(), blockShapeData.getCpuShape());
        int shapeAabb = 0, shapeTri = 0;
        for (int i = 0; i < blockShapeData.getCpuOffsets().length; i++) {
            int k = shapeData.kind(i);
            if (k == VkShapeData.SHAPE_AABB) shapeAabb++;
            else if (k == VkShapeData.SHAPE_TRI) shapeTri++;
        }
        VoxelRMod.LOGGER.info("[VoxelR] VkShapeData: {} AABB-shaped + {} triangle/cross block types for RT", shapeAabb, shapeTri);
        if (rtScene != null) rtScene.setShapeData(shapeData);
        world.setLightTables(blockShapeData.getCpuOffsets(), blockShapeData.getCpuEmission());
        // Light store: small baseline, grows on demand within the pre-alloc
        // budget (halved across the sky/block buffers). The store additionally
        // clamps this by the 22-bit info-slot field and GL_MAX_TEXTURE_BUFFER_SIZE.
        long lightBudgetSlots = VoxelRConfig.get().ssboPreallocMb * 1024L * 1024L
            / (2L * LightDataStore.LIGHT_BYTES_PER_SECTION);
        world.getLightDataStore().initialize(16384L, lightBudgetSlots);
        // Light buffer textures are needed by the fragment shaders (which
        // hit the fragment-stage SSBO binding limit) on every path.
        world.getLightDataStore().createBufferTextures();
        if (useBufferTextures) {
            blockShapeData.createBufferTextures();
        }
        // Every path (SSBO or not) exposes the emission table as a buffer
        // texture on unit 9 so packs can read it without consuming a
        // bindable storage-buffer slot.
        blockShapeData.createEmissionBufferTexture();

        // Per-block PBR material table (Phase 4): one buffer texture on unit 6
        // with (refl, gloss, metal, tint) per block id. Built once, and only on
        // the compute path — the fragment shaders never read materials, so when
        // shaders are off this costs nothing at all. On the compute path it is
        // pure data (the default march never calls voxelr_material), so there is
        // no per-frame GPU work, just the static buffer. See BlockMaterialTable.
        if (useCompute) {
            int[] materialTable = BlockMaterialTable.createBufferTexture();
            if (materialTable != null) {
                materialTex = materialTable[0];
                materialBuf = materialTable[1];
            }
        }

        // Storage binding 16 carries the column height map + macro grid in
        // its tail (uploadHeightmapToGpu), read by the march every frame.
        // The light data on bindings 16-18 is read via buffer textures,
        // never this SSBO.
        debugCountersSsbo = glGenBuffers();
        ByteBuffer zeroCounters = MemoryUtil.memCalloc(16);
        glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
        glBufferData(GL_COPY_WRITE_BUFFER, zeroCounters, GL_DYNAMIC_COPY);
        MemoryUtil.memFree(zeroCounters);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        // Data-only light-source list (buffer texture unit 19): two RGBA32F texels per
        // entry — [x,y,z,radius] and [r,g,b,intensity]. Rewritten each frame with
        // the nearest emitters around the camera; packs do the tracing.
        lightSourceBuf = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, lightSourceBuf);
        glBufferData(GL_COPY_WRITE_BUFFER, (long) MAX_LIGHT_SOURCES * 8L * 4L, GL_DYNAMIC_DRAW);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        lightSourceTex = glGenTextures();
        glActiveTexture(GL_TEXTURE0 + LIGHT_SOURCE_UNIT);
        glBindTexture(GL_TEXTURE_BUFFER, lightSourceTex);
        glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32F, lightSourceBuf);
        glActiveTexture(GL_TEXTURE0);
        lightSourceUpload = MemoryUtil.memAllocFloat(MAX_LIGHT_SOURCES * 8);

        // Dedicated player-proxy buffer (read by the shader as a buffer texture
        // on unit 12): allocated ONCE at a fixed size, so the world-loader's
        // heightmap realloc of the binding-16 buffer can never touch it.
        playerProxySsbo = glGenBuffers();
        ByteBuffer zeroPlayer = MemoryUtil.memCalloc(PLAYER_PROXY_BYTES);
        glBindBuffer(GL_COPY_WRITE_BUFFER, playerProxySsbo);
        glBufferData(GL_COPY_WRITE_BUFFER, zeroPlayer, GL_DYNAMIC_COPY);
        MemoryUtil.memFree(zeroPlayer);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        playerProxyTex = glGenTextures();
        glActiveTexture(GL_TEXTURE12);
        glBindTexture(GL_TEXTURE_BUFFER, playerProxyTex);
        glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32F, playerProxySsbo);
        glActiveTexture(GL_TEXTURE0);

        profileQueries = new int[5];
        IntBuffer qbuf = MemoryUtil.memAllocInt(5);
        glGenQueries(qbuf);
        qbuf.get(profileQueries);
        MemoryUtil.memFree(qbuf);

        rayMarchVao = glGenVertexArrays();

        if (useSSBO) {
            voxelShader = new ShaderProgram("voxel");
            voxelShader.link("voxelr:shaders/program/voxel.vert", "voxelr:shaders/program/voxel.frag");
            voxelShader.use();
            voxelShader.setUniform1i("u_Atlas", 0);
            voxelShader.setUniform1i("buf_skyLight", 16);
            voxelShader.setUniform1i("buf_blockLight", 17);
            voxelShader.setUniform1i("buf_lightInfo", 18);
            voxelShader.stop();

            voxelShaderNoWater = new ShaderProgram("voxel_nowater");
            voxelShaderNoWater.link("voxelr:shaders/program/voxel.vert", "voxelr:shaders/program/voxel_nowater.frag");
            voxelShaderNoWater.use();
            voxelShaderNoWater.setUniform1i("u_Atlas", 0);
            voxelShaderNoWater.setUniform1i("buf_skyLight", 16);
            voxelShaderNoWater.setUniform1i("buf_blockLight", 17);
            voxelShaderNoWater.setUniform1i("buf_lightInfo", 18);
            voxelShaderNoWater.stop();
        }
        if (useBufferTextures) {
            voxelShaderFallback = new ShaderProgram("voxel_fallback");
            voxelShaderFallback.link(
                "voxelr:shaders/program/voxel_fallback.vert",
                "voxelr:shaders/program/voxel_fallback.frag");
            voxelShaderFallback.use();
            voxelShaderFallback.setUniform1i("u_Atlas", 0);
            voxelShaderFallback.setUniform1i("buf_vd0", 1);
            voxelShaderFallback.setUniform1i("buf_vd1", 2);
            voxelShaderFallback.setUniform1i("buf_vd2", 3);
            voxelShaderFallback.setUniform1i("buf_vd3", 4);
            voxelShaderFallback.setUniform1i("buf_vd4", 5);
            voxelShaderFallback.setUniform1i("buf_vd5", 6);
            voxelShaderFallback.setUniform1i("buf_vd6", 7);
            voxelShaderFallback.setUniform1i("buf_vd7", 8);
            voxelShaderFallback.setUniform1i("buf_spatialIdx", 9);
            voxelShaderFallback.setUniform1i("buf_atlasUVs", 10);
            voxelShaderFallback.setUniform1i("buf_tintType", 11);
            voxelShaderFallback.setUniform1i("buf_chunkColors", 12);
            voxelShaderFallback.setUniform1i("buf_shapeOffsets", 13);
            voxelShaderFallback.setUniform1i("buf_shapeData", 14);
            voxelShaderFallback.setUniform1i("buf_occupancyMasks", 15);
            voxelShaderFallback.setUniform1i("buf_skyLight", 16);
            voxelShaderFallback.setUniform1i("buf_blockLight", 17);
            voxelShaderFallback.setUniform1i("buf_lightInfo", 18);
            voxelShaderFallback.stop();
        }

        long capacityNodes = ssboManager.getCapacityNodes();
        // Layout: capacityNodes * 4 uints of per-section colours, immediately
        // followed by a modulo-indexed chunk-column table of per-block biome
        // tint (TINT_UINTS_PER_COLUMN uints per column). Keeping both in one
        // buffer avoids a 17th SSBO binding in the compute shader (NVIDIA caps
        // a stage at 16).
        //
        // Tint only depends on x/z, so it is stored once per chunk column and
        // shared by all its Y-sections. The table is sized from the live render
        // distance (diameter + margin) so it stays small at small distances and
        // never wraps for the loaded region.
        int rd = effectiveRenderDistance();
        tintTableN = Math.max(PINNED_TINT_N, pow2ceil(2 * rd + 16));
        long tintUints = (long) tintTableN * tintTableN * TINT_UINTS_PER_COLUMN;
        cellTintUintOffset = (int) (capacityNodes * 4L);
        long chunkColorUints = capacityNodes * 4L + tintUints;
        chunkColorSsbo = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, chunkColorSsbo);
        glBufferData(GL_COPY_WRITE_BUFFER, chunkColorUints * 4L, GL_DYNAMIC_DRAW);
        // Zero-fill so a column whose tint has not been uploaded yet reads 0
        // and falls back to its per-section colour.
        glClearBufferData(GL_COPY_WRITE_BUFFER, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
        if (useSSBO) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, chunkColorSsbo);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        VoxelRMod.LOGGER.info("[VoxelR] ChunkColor SSBO: {} MB (colors {} MB + tint {} MB, {}x{} columns)",
            chunkColorUints * 4L / (1024L * 1024L),
            capacityNodes * 4L * 4L / (1024L * 1024L),
            tintUints * 4L / (1024L * 1024L), tintTableN, tintTableN);

        occupancySsbo = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, occupancySsbo);
        glBufferData(GL_COPY_WRITE_BUFFER, capacityNodes * 2L * 4L, GL_DYNAMIC_DRAW);
        if (useSSBO) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 9, occupancySsbo);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        VoxelRMod.LOGGER.info("[VoxelR] Occupancy SSBO: {} slots x 2 uints = {} KB",
            capacityNodes, capacityNodes * 2L * 4L / 1024);

        if (useBufferTextures) {
            ssboManager.createBufferTextures(occupancySsbo);

            bufTexChunkColors = glGenTextures();
            glActiveTexture(GL_TEXTURE12);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexChunkColors);
            // View only the per-section colour region, not the much larger
            // tint region appended after it (keeps us well under
            // GL_MAX_TEXTURE_BUFFER_SIZE).
            glTexBufferRange(GL_TEXTURE_BUFFER, GL_R32UI, chunkColorSsbo, 0L, capacityNodes * 4L * 4L);

        }

        initialized = true;

        if (VoxelRAPI.isAvailable()) {
            VoxelRAPI.get().events().RENDERER_READY.invoker().onRendererReady();
        }

        GlUtil.checkGlError("renderer_init");
        VoxelRMod.LOGGER.info("[VoxelR] GPU renderer initialized.");
    }

    private void beginPhase(int idx) {
        if (profileFrameActive && profileQueries != null) {
            glBeginQuery(GL_TIME_ELAPSED, profileQueries[idx]);
        }
    }

    private void endPhase(int idx) {
        if (profileFrameActive && profileQueries != null) {
            glEndQuery(GL_TIME_ELAPSED);
        }
    }

    // CPU-side counterpart of beginPhase/endPhase: accumulates wall-clock time
    // into profileCpuPhaseNanos. Nested windows (readback inside draw) are
    // handled by closing the outer phase when a nested one starts.
    private void beginCpuPhase(int idx) {
        if (!profileFrameActive) return;
        long now = System.nanoTime();
        if (cpuPhaseCur >= 0) {
            profileCpuPhaseNanos[cpuPhaseCur] += now - cpuPhaseStart;
        }
        cpuPhaseCur = idx;
        cpuPhaseStart = now;
    }

    private void endCpuPhase(int idx) {
        if (!profileFrameActive) return;
        long now = System.nanoTime();
        if (cpuPhaseCur >= 0) {
            profileCpuPhaseNanos[cpuPhaseCur] += now - cpuPhaseStart;
        } else {
            // A nested phase (readback) closed our window: the remainder since
            // that close still belongs to this phase.
            profileCpuPhaseNanos[idx] += now - cpuPhaseStart;
        }
        cpuPhaseCur = -1;
        cpuPhaseStart = now;
    }

    private void readProfileQueries() {
        if (profileQueries == null) return;
        LongBuffer lb = MemoryUtil.memAllocLong(1);
        for (int i = 0; i < profileQueries.length; i++) {
            glGetQueryObjectui64v(profileQueries[i], GL_QUERY_RESULT, lb);
            profileGpuNanos[i] = lb.get(0);
        }
        MemoryUtil.memFree(lb);
    }

    public void buildAtlasUVBuffer() {
        if (!initialized) return;
        if (!atlasUVBuffer.isBuilt()) {
            VoxelRMod.LOGGER.info("[VoxelR] Building atlas UV buffer...");
            atlasUVBuffer.build();
            if (useBufferTextures) {
                atlasUVBuffer.createBufferTextures();
            }
        }
        // Publish the tint table to the height map BEFORE any node upload, or
        // the first frame's nodes (all of them: MAX_NODE_UPLOADS_PER_FRAME is
        // unbounded) record their water surface as the opaque floor, and the
        // max-merge makes that wrong-high value permanent.
        if (atlasUVBuffer.isBuilt()) {
            columnHeightMap.setTintData(atlasUVBuffer.getTintData());
            columnHeightMap.setTransparencyData(atlasUVBuffer.getTransparencyData());
        }
        if (rtScene != null) {
            rtScene.uploadColorLut(atlasUVBuffer.getColorLut());
            rtScene.uploadTintData(atlasUVBuffer.getTintData());
            rtScene.uploadTransparencyData(atlasUVBuffer.getTransparencyData());
            rtScene.uploadTextureResources(atlasUVBuffer.getUvData(),
                atlasUVBuffer.getAtlasPixels(), atlasUVBuffer.getAtlasWidth(), atlasUVBuffer.getAtlasHeight());
        }
    }

    public void onBeforeChunks(LevelTerrainRenderContext ctx) {
        if (!VoxelRConfig.get().enabled) return;
        if (!initialized && !initFailed) initialize();
        if (!initialized || initFailed) return;

        frameIndex++;
        if (frameDrawn) return;
        frameDrawn = true;

        // Keep the per-block biome tint table sized to the live render distance
        // — the config screen changes it without re-running initialize().
        ensureTintTableSize();

        if (profilePending && !profileFrameActive) {
            profileFrameActive = true;
            profileCpuStartNanos = System.nanoTime();
            Arrays.fill(profileCpuPhaseNanos, 0L);
            cpuPhaseCur = -1;
        }

        // GL NVPerf DDA range-profiler hook — only when devtools is enabled, so
        // the NVPerf class / native DLL is never loaded in normal play.
        if (VoxelRConfig.get().devtools) {
            net.balancinglight.voxelr.vk.NvPerfProbe.glOnFrameStart();
        }

        boolean devtools = VoxelRConfig.get().devtools;
        long window = devtools ? GLFW.glfwGetCurrentContext() : 0L;
        // F9: skin-UV debug — paints the player proxy's raw sampled region
        // (and UV gradient) instead of the final albedo, so we can see what
        // the shader actually samples on the skin atlas.
        boolean f9 = devtools && GLFW.glfwGetKey(window, GLFW.GLFW_KEY_F9) == GLFW.GLFW_PRESS;
        if (f9 && !f9Held) {
            debugSkinUv = !debugSkinUv;
            VoxelRMod.LOGGER.info("[VoxelR] debugSkinUv={}", debugSkinUv);
        }
        f9Held = f9;

        // F4 is now the live DLSS jitter-combination cycler (see VoxelRClient).
        // The old raw-F4 step-histogram capture was unbound because the two
        // collided: each F4 press armed a one-shot profiled dispatch (extra
        // stutter + log spam) on top of cycling the jitter, which made the
        // jitter debug impossible to read. Rebind to a free key if it's needed.

        if (!atlasUVBuffer.isBuilt()) {
            buildAtlasUVBuffer();
        }

        long alloc = ssboManager.getAllocatedNodeCount();
        if (VoxelRConfig.get().devtools && alloc != lastAllocatedCount) {
            lastAllocatedCount = alloc;
            VoxelRMod.LOGGER.info("[VoxelR] Nodes allocated on GPU: {}", alloc);
        }

        beginPhase(0); // uploads: diffs, light, dirty nodes, spatial index
        beginCpuPhase(0);
        world.flushPendingDiffs();
        // Pure-RT mode (rtApi=vulkan) renders only the Vulkan ray-query frame;
        // the DDA march and its lighting are not displayed, so skip the light
        // engine + spatial index work that would otherwise run every frame.
        boolean rtRenderer = hasRtRenderer();
        // Light computation feeds BOTH the DDA march and the Vulkan RT light
        // window (rebuildLightInfo reads the same store), so it must run in
        // every mode. Only the GL SSBO upload is DDA-specific.
        world.flushLightComputation(24);
        if (!rtRenderer) {
            world.getLightDataStore().uploadDirty();
        }
        uploadDirtyNodes(rtRenderer);
        drainTintRebakes();
        endCpuPhase(0);

        if (VoxelRConfig.get().devtools && (frameIndex & 0xFF) == 0) {
            VoxelRMod.LOGGER.info("[VoxelR] light: sections={} slots={} pendingCols={} pendingSecs={}",
                    world.getLightDataStore().getSectionCount(),
                    world.getLightDataStore().getAllocatedSlotCount(),
                    world.getPendingLightColumnCount(),
                    world.getPendingLightSectionCount());
        }

        beginCpuPhase(1);
        if (!rtRenderer) {
            buildSpatialIndex();
            flushLightInfoUpdates();
        }
        endCpuPhase(1);
        endPhase(0);
        if (VoxelRConfig.get().devtools && !lightDebugDumped && frameIndex > 60) {
            lightDebugDumped = true;
            dumpLightDebug();
        }
        useWaterShader = !rtRenderer && world.hasWaterInView(spatialOriginCx, spatialOriginCz, spatialIndexSizeX, spatialIndexSizeZ);

        if (VoxelRConfig.get().devtools && !metaDumped && ssboManager.getAllocatedNodeCount() > 0) {
            metaDumped = true;
            ssboManager.dumpMetaDiagnostic();
        }

        Camera cam = getCamera();
        float[] vp = extractViewProjection();

        beginPhase(1); // pre-march: bindings + API events
        beginCpuPhase(2);
        if (!rtRenderer) {
            ssboManager.bindForRender();
            atlasUVBuffer.bind();
        }

        long allocNodes = ssboManager.getAllocatedNodeCount();

        if (VoxelRAPI.isAvailable()) {
            RenderContext rctx = buildRenderContext(cam, vp, getTickDelta());
            cachedRenderContext = rctx;
            VoxelRAPI.get().events().BEFORE_OPAQUE_PASS.invoker()
                .onBeforeOpaquePass(rctx);
        }
        endCpuPhase(2);
        endPhase(1);

        beginCpuPhase(3);
        drawOpaquePass(cam, vp);
        endCpuPhase(3);

        beginPhase(4); // post: logging + API events
        beginCpuPhase(4);
        if (frameIndex - lastDebugLog >= 120) {
            lastDebugLog = frameIndex;
            int nodeCount = (int) ssboManager.getAllocatedNodeCount();
            int opaqueDraws = visibleNodeCount;
            VoxelRMod.LOGGER.info("[VoxelR] frame={} nodes={} opaqueCmds={}",
                frameIndex, nodeCount, opaqueDraws);
        }

        if (VoxelRAPI.isAvailable()) {
            VoxelRAPI.get().events().AFTER_OPAQUE_PASS.invoker()
                .onAfterOpaquePass(cachedRenderContext);
        }
        endCpuPhase(4);
        endPhase(4);

        if (profileFrameActive) {
            profileCpuFrameNanos = System.nanoTime() - profileCpuStartNanos;
            readProfileQueries();
            profileFrameActive = false;
            profileFrameCaptured = true;
            profilePending = false;
        }
    }

    public void onAfterTranslucent(LevelRenderContext ctx) {
    }

    public void onFrameEnd(LevelRenderContext ctx) {
        if (!initialized || initFailed) return;
        frameDrawn = false;
        if (!useCompute) {
            ShaderProgram activeShader = useSSBO ? (useWaterShader ? voxelShader : voxelShaderNoWater) : voxelShaderFallback;
            if (activeShader != null) activeShader.stop();
        }
        if (VoxelRAPI.isAvailable() && cachedRenderContext != null) {
            VoxelRAPI.get().events().AFTER_FRAME.invoker().onAfterFrame(cachedRenderContext);
            float dt = (float) cachedRenderContext.getPartialTick();
            for (var pass : VoxelRAPI.get().render().getCustomPasses()) {
                pass.execute(dt);
            }
        }

        // GL NVPerf DDA range-profiler hook: PopRange + EndPass + decode after all
        // of the frame's GL work on the render thread — devtools only.
        if (VoxelRConfig.get().devtools) {
            net.balancinglight.voxelr.vk.NvPerfProbe.glOnFrameEnd();
        }
    }

    private int getMainTargetFbo() {
        try {
            RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
            GlTexture color = (GlTexture) target.getColorTexture();
            GlTexture depth = (GlTexture) target.getDepthTexture();
            if (depth == null) return 0;
            if (mainTargetFbo == -1) mainTargetFbo = glGenFramebuffers();
            // MC deletes and recreates the main target's color/depth textures on
            // every window resize (RenderTarget.destroyBuffers + createBuffers),
            // which detaches them from this wrapper FBO — and GL recycles ids, so
            // an id-only cache can miss the stale attachment (windowed-mode
            // terrain turned invisible until restart). Re-attach unconditionally;
            // rebinding an unchanged attachment is a no-op.
            glBindFramebuffer(GL_FRAMEBUFFER, mainTargetFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color.id, 0);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth.id, 0);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            mainTargetColorId = color.id;
            mainTargetDepthId = depth.id;
            mainTargetWidth = target.width;
            mainTargetHeight = target.height;
            return mainTargetFbo;
        } catch (Exception e) {
            return 0;
        }
    }

    private static float getTickDelta() {
        try {
            return Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true);
        } catch (Exception e) {
            return 1.0f;
        }
    }

    private static Camera getCamera() {
        return Minecraft.getInstance().gameRenderer.getMainCamera();
    }

    private float[] extractViewProjection() {
        var camState = Minecraft.getInstance().gameRenderer.getGameRenderState()
                         .levelRenderState.cameraRenderState;
        var pos = camState.pos;
        cachedVpMat.set(camState.viewRotationMatrix);
        cachedVpMat.translate(-(float)pos.x, -(float)pos.y, -(float)pos.z);
        cachedInvVpMat.set(camState.projectionMatrix).mul(cachedVpMat);
        cachedInvVpMat.get(cachedVpResult);
        // Capture the (world->view) and (view->clip) matrices for Ray
        // Reconstruction before setCommonUniforms reuses cachedVpMat.
        rrViewMatTmp.set(cachedVpMat);
        rrViewMatTmp.get(rrWorldToView);
        camState.projectionMatrix.get(rrViewToClip);
        return cachedVpResult;
    }



    private void buildSpatialIndex() {
        Camera cam = getCamera();
        int playerCx = ((int)Math.floor(cam.position().x)) >> 4;
        int playerCz = ((int)Math.floor(cam.position().z)) >> 4;

        boolean cameraMoved = playerCx != lastSpatialCx || playerCz != lastSpatialCz;

        // Light-info changes no longer rebuild the whole region: each changed
        // section's word is written in place by flushLightInfoUpdates(). Only
        // geometry changes (bulk edits / streaming) and camera moves need the
        // full ~10 MB rebuild. This is what used to make a single light-block
        // placement freeze every time.
        if (!cameraMoved && !spatialIndexDirty && spatialIndexSsbo >= 0)
            return;

        lastSpatialRebuildNanos = System.nanoTime();
        lastSpatialCx = playerCx;
        lastSpatialCz = playerCz;
        spatialIndexDirty = false;

        int rd = effectiveRenderDistance();
        int sizeX = rd * 2 + 16;
        int sizeZ = rd * 2 + 16;
        if (sizeX < 64) sizeX = 64;
        if (sizeZ < 64) sizeZ = 64;
        int sizeY = 24;

        if (spatialIndexSsbo < 0 || spatialIndexSizeX != sizeX || spatialIndexSizeZ != sizeZ) {
            destroySpatialIndex();
            spatialIndexSizeX = sizeX;
            spatialIndexSizeZ = sizeZ;
            spatialIndexSizeY = sizeY;
            int total = sizeX * sizeZ * sizeY;
            spatialIndexSsbo = glGenBuffers();
            glBindBuffer(GL_COPY_WRITE_BUFFER, spatialIndexSsbo);
            glBufferData(GL_COPY_WRITE_BUFFER, (long) total * 4L, GL_DYNAMIC_DRAW);
            if (GlUtil.SSBO_ENABLED) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, spatialIndexSsbo);
            }
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        }

        spatialOriginCx = playerCx - sizeX / 2;
        spatialOriginCz = playerCz - sizeZ / 2;
        spatialOriginCy = -4;

        int total = sizeX * sizeZ * sizeY;
        ByteBuffer buf = MemoryUtil.memAlloc(total * 4);
        MemoryUtil.memSet(buf, 255);
        buf.position(0);
        ByteBuffer tintData = atlasUVBuffer.getTintData();
        int waterFlagCount = 0;
        // Rebuild the column height maxima from exactly the nodes that are live
        // in this spatial index. The incremental path (onNodeUploaded) only ever
        // raises a column via merge(max) and never lowers it when a node is
        // freed or re-meshed shorter, so a stale-high mTop permanently blocks
        // the sky jump for that column and its rays march to maxSteps. This
        // loop already visits every live node, so re-contributing the cached
        // tops here is nearly free and makes the heightmap exact per rebuild.
        columnHeightMap.beginRebuild();
        for (ChunkNode node : world.getGrid().getAllNodes()) {
            int dx = node.cx - spatialOriginCx;
            int dz = node.cz - spatialOriginCz;
            int dy = node.cy - spatialOriginCy;
            if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ || dy < 0 || dy >= sizeY) continue;
            int idx = ((dx * sizeZ + dz) * sizeY + dy);
            int slot = (int)(node.getSsboOffset() / ssboManager.slotBytes());
if (slot >= 0) {
                    columnHeightMap.noteLiveNode(node);
                    int value = slot;
                // Flag homogeneous water chunks so the marcher can jump the
                // whole 16^3 once the surface tint is recorded (see voxel.comp
                // WATER_CHUNK_FLAG). Bit 31 must not collide with real slot
                // values; slots are far below 2^31 in practice. Matches the
                // shader's water test (tintType[bi] == 3, from block paths).
                if (node.isUniform()) {
                    short uid = node.getUniformBlockId();
                    if (uid != 0 && tintData != null && (tintData.getInt((uid & 0xFFFF) * 4) & 0xFF) == 3) {
                        value |= 0x80000000;
                        waterFlagCount++;
                    }
                }
                buf.putInt(idx * 4, value);
            }
        }
        if (waterFlagCount != lastWaterFlagCount) {
            lastWaterFlagCount = waterFlagCount;
            VoxelRMod.LOGGER.info("[VoxelR][water-skip] {} uniform-water chunks flagged", waterFlagCount);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, spatialIndexSsbo);
        buf.rewind();
        glBufferSubData(GL_COPY_WRITE_BUFFER, 0, buf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        MemoryUtil.memFree(buf);

        // Per-section light info (uniform sky/block values + data slot).
        // Default word: sky=0, block=0, no slot — sections without light
        // data are dark, matching the vanilla light engine semantics.
        ByteBuffer lbuf = MemoryUtil.memAlloc(total * 4);
        MemoryUtil.memSet(lbuf, 0);
        lbuf.position(0);
        world.getLightDataStore().buildLightInfo(
            lbuf, spatialOriginCx, spatialOriginCy, spatialOriginCz,
            sizeX, sizeY, sizeZ);
        int lightInfoBuf = world.getLightDataStore().createInfoBuffer(total);
        glBindBuffer(GL_COPY_WRITE_BUFFER, lightInfoBuf);
        lbuf.rewind();
        glBufferSubData(GL_COPY_WRITE_BUFFER, 0, lbuf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        MemoryUtil.memFree(lbuf);
        world.getLightDataStore().consumeInfoDirty();

        uploadHeightmapToGpu();

        if (useBufferTextures) {
            if (bufTexSpatialIdx > 0) { glDeleteTextures(bufTexSpatialIdx); bufTexSpatialIdx = 0; }
            bufTexSpatialIdx = glGenTextures();
            glActiveTexture(GL_TEXTURE9);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexSpatialIdx);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, spatialIndexSsbo);
            glActiveTexture(GL_TEXTURE0);
        }
    }

    private void destroySpatialIndex() {
        if (bufTexSpatialIdx > 0) { glDeleteTextures(bufTexSpatialIdx); bufTexSpatialIdx = 0; }
        if (spatialIndexSsbo >= 0) { glDeleteBuffers(spatialIndexSsbo); spatialIndexSsbo = -1; }
        spatialIndexSizeX = spatialIndexSizeZ = spatialIndexSizeY = 0;
        heightmapCapacityBytes = 0;
    }

    /** (Re)allocates the prof-counters SSBO to hold the column height map and
     *  uploads the map (one uint per 16x16 column, value = maxY + 64,
     *  0xFFFFFFFF for empty columns), followed by the macro grid (one uint per
     *  16x16-chunk block: the maximum of its columns). Both live in the
     *  tail of the binding-16 buffer (prof counters @0, F4 histogram @40,
     *  grids from @120).
     *  The player proxy lives in its own dedicated buffer so this realloc
     *  can never wipe it. */
    private void uploadHeightmapToGpu() {
        if (debugCountersSsbo < 0) return;
        int total = spatialIndexSizeX * spatialIndexSizeZ;
        // Macro grid is ceil-rounded, matching ColumnHeightMap.fill and the
        // shader's macroCount. If this stays floor-rounded while the others
        // round up, the packed regions desync and the shader's fineCount +
        // macroCount offsets read the wrong grid — silent corruption, worse
        // than the crash this replaced.
        int macroTotal = ((spatialIndexSizeX + 15) >> 4) * ((spatialIndexSizeZ + 15) >> 4);
        int macro2Total = ((spatialIndexSizeX + 3) >> 2) * ((spatialIndexSizeZ + 3) >> 2);
        // + total: a second fine grid (opaque-floor tops, water excluded)
        // used by the water-column jump in the march; + macro2Total: the
        // intermediate 64-block air tier.
        int slots = total + macroTotal + total + macro2Total;
        int needBytes = HEIGHTMAP_BASE + slots * 4;
        if (needBytes > heightmapCapacityBytes) {
            ByteBuffer zero = MemoryUtil.memCalloc(needBytes);
            glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
            glBufferData(GL_COPY_WRITE_BUFFER, zero, GL_DYNAMIC_COPY);
            MemoryUtil.memFree(zero);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
            heightmapCapacityBytes = needBytes;
        }
        ByteBuffer buf = MemoryUtil.memAlloc(slots * 4);
        columnHeightMap.setTintData(atlasUVBuffer != null ? atlasUVBuffer.getTintData() : null);
        columnHeightMap.fill(buf, spatialIndexSizeX, spatialIndexSizeZ, spatialOriginCx, spatialOriginCz);
        columnHeightMap.fillOpaque(buf, spatialIndexSizeX, spatialIndexSizeZ, spatialOriginCx, spatialOriginCz);
        columnHeightMap.validate(buf, spatialIndexSizeX, spatialIndexSizeZ, spatialOriginCx, spatialOriginCz);
        glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, HEIGHTMAP_BASE, buf);
        MemoryUtil.memFree(buf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    private void dumpLightDebug() {
        Camera cam = getCamera();
        int scx = ((int) Math.floor(cam.position().x)) >> 4;
        int scy = ((int) Math.floor(cam.position().y)) >> 4;
        int scz = ((int) Math.floor(cam.position().z)) >> 4;
        VoxelRMod.LOGGER.info("[VoxelR] light debug: cameraSection=({},{},{}) origin=({},{},{}) size=({},{},{})",
                scx, scy, scz, spatialOriginCx, spatialOriginCz, spatialOriginCy,
                spatialIndexSizeX, spatialIndexSizeZ, spatialIndexSizeY);
        int dx = scx - spatialOriginCx;
        int dz = scz - spatialOriginCz;
        for (int oy = -3; oy <= 3; oy++) {            int dy = (scy + oy) - spatialOriginCy;
            if (dx < 0 || dx >= spatialIndexSizeX || dz < 0 || dz >= spatialIndexSizeZ || dy < 0 || dy >= spatialIndexSizeY)
                continue;
            int idx = ((dx * spatialIndexSizeZ + dz) * spatialIndexSizeY + dy);
            ByteBuffer rb = MemoryUtil.memAlloc(4);
            glBindBuffer(GL_COPY_WRITE_BUFFER, world.getLightDataStore().getInfoBuffer());
            glGetBufferSubData(GL_COPY_WRITE_BUFFER, (long) idx * 4L, rb);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
            int w = rb.getInt(0);
            MemoryUtil.memFree(rb);
            LightSectionData ls = world.getLightDataStore().get(scx, scy + oy, scz);
            String cpu = ls == null ? "none" : String.format("skyU=%d blockU=%d skyData=%s blockData=%s slot=%d",
                    ls.getSkyUniform(), ls.getBlockUniform(), ls.hasSkyData(), ls.hasBlockData(),
                    ls.isAllocatedOnGpu() ? ls.getSsboOffset() / LightSectionData.LIGHT_BYTES : -1);
            VoxelRMod.LOGGER.info("[VoxelR] light debug: section=({},{},{}) idx={} word=0x{} skyU={} blockU={} slot={} hasSky={} hasBlock={} | cpu: {}",
                    scx, scy + oy, scz, idx,
                    String.format("%08X", w),
                    w & 0xF, (w >> 4) & 0xF, (w >> 8) & 0xFFFF,
                    (w & 0x80000000) != 0, (w & 0x40000000) != 0, cpu);
        }

        int bx = (int) Math.floor(cam.position().x);
        int by = (int) Math.floor(cam.position().y);
        int bz = (int) Math.floor(cam.position().z);
        int vIdx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
        int gSky = -1, gBlock = -1;
        LightSectionData ls = world.getLightDataStore().get(scx, scy, scz);
        if (ls != null && ls.isAllocatedOnGpu()) {
            long byteOff = ls.getSsboOffset() + (long) (vIdx >> 3) * 4L;
            ByteBuffer rb = MemoryUtil.memAlloc(4);
            glBindBuffer(GL_COPY_WRITE_BUFFER, world.getLightDataStore().getSkyBuffer());
            glGetBufferSubData(GL_COPY_WRITE_BUFFER, byteOff, rb);
            int sw = rb.getInt(0);
            rb.rewind();
            glBindBuffer(GL_COPY_WRITE_BUFFER, world.getLightDataStore().getBlockBuffer());
            glGetBufferSubData(GL_COPY_WRITE_BUFFER, byteOff, rb);
            int bw = rb.getInt(0);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
            MemoryUtil.memFree(rb);
            gSky = (sw >> ((vIdx & 7) * 4)) & 0xF;
            gBlock = (bw >> ((vIdx & 7) * 4)) & 0xF;
        }
        int[] vanilla = world.getVanillaLightAt(bx, by, bz);
        VoxelRMod.LOGGER.info("[VoxelR] light debug: camBlock=({},{},{}) gpu sky={} block={} | vanilla sky={} block={}",
                bx, by, bz, gSky, gBlock, vanilla[0], vanilla[1]);
    }

    private void uploadDirtyNodes(boolean rtRenderer) {
        ChunkNode[] pendingFree = world.getGrid().drainPendingFreeSlots();
        ChunkNode[] freshDirty = world.getGrid().drainDirtyNodes();

        ChunkNode[] allDirty;
        if (leftoverDirtyNodes.length > 0) {
            allDirty = new ChunkNode[leftoverDirtyNodes.length + freshDirty.length];
            System.arraycopy(leftoverDirtyNodes, 0, allDirty, 0, leftoverDirtyNodes.length);
            System.arraycopy(freshDirty, 0, allDirty, leftoverDirtyNodes.length, freshDirty.length);
            leftoverDirtyNodes = new ChunkNode[0];
        } else {
            allDirty = freshDirty;
        }

        if (allDirty.length == 0 && pendingFree.length == 0) return;
        // A handful of edited sections must NOT trigger the O(renderDistance^2)
        // full rebuild: buildSpatialIndex reallocates and reuploads ~10 MB of
        // spatial index + light info and walks every node, which is the
        // per-edit freeze at high render distance. Do single-entry writes for
        // small deltas; reserve the full rebuild for bulk changes (initial
        // load, chunk streaming).
        boolean bulk = allDirty.length + pendingFree.length > 256;
        if (bulk) spatialIndexDirty = true;
        VoxelRMod.LOGGER.debug("[VoxelR] dirty={} pendingFree={} bulk={} batch={}",
                allDirty.length, pendingFree.length, bulk,
                Math.min(allDirty.length, MAX_NODE_UPLOADS_PER_FRAME));

        java.util.Set<Long> freedColumns = null;
        for (ChunkNode node : pendingFree) {
            if (!rtRenderer && !bulk) {
                writeSpatialIndexEntry(node, true);
                if (freedColumns == null) freedColumns = new java.util.HashSet<>();
                freedColumns.add(((long) node.cx << 32) | (node.cz & 0xFFFFFFFFL));
            }
            if (rtScene != null) rtScene.onNodeRemoved(node);
            if (!rtRenderer && node.isAllocatedOnGpu()) {
                ssboManager.freeSlot(node);
                if (VoxelRAPI.isAvailable())
                    VoxelRAPI.get().events().CHUNK_NODE_FREED.invoker()
                        .onChunkNodeFreed(node.cx, node.cy, node.cz);
            }
        }
        // An unloaded section's (possibly high) top is still recorded in the
        // column heightmap — the map is only lowered by a recompute, and the
        // 16x16-/4x4-chunk macro tiers hold a max over their whole cell. A
        // stale-high top left behind by an unload makes neighbouring rays jump
        // over real terrain (whole regions vanish while moving). Recompute each
        // freed column once; bulk frames get an exact full rebuild instead.
        if (freedColumns != null) {
            for (long col : freedColumns) {
                recomputeAndUploadColumn((int) (col >> 32), (int) col);
            }
        }

        int batchSize = Math.min(allDirty.length, MAX_NODE_UPLOADS_PER_FRAME);
        ByteBuffer reuseBuf = MemoryUtil.memAlloc(8192);
        java.util.Set<Long> tintColumnsUploaded = null;
        for (int i = 0; i < batchSize; i++) {
            ChunkNode node = allDirty[i];
            if (node.isAir()) {
                if (!rtRenderer && node.isAllocatedOnGpu()) {
                    ssboManager.freeSlot(node);
                    if (VoxelRAPI.isAvailable())
                        VoxelRAPI.get().events().CHUNK_NODE_FREED.invoker()
                            .onChunkNodeFreed(node.cx, node.cy, node.cz);
                }
                world.getGrid().removeNode(node.cx, node.cy, node.cz);
                if (rtScene != null) rtScene.onNodeRemoved(node);
                if (!rtRenderer && !bulk) {
                    writeSpatialIndexEntry(node, true);
                    recomputeAndUploadColumn(node);
                }
                continue;
            }
            boolean wasNew = !node.isAllocatedOnGpu();
            if (rtScene != null) rtScene.onNodeChanged(node);
            if (node.isUniform()) {
                // CPU-side off-heap cleanup (not GL): safe to run in RT mode.
                node.freeBlockData();
            }
            if (!rtRenderer) {
                reuseBuf.clear();
                node.materializeRaw(reuseBuf);
                reuseBuf.limit(8192);
                reuseBuf.position(0);
                ssboManager.uploadNode(node, reuseBuf, reuseBuf);
                VoxelRMod.LOGGER.debug("[VoxelR] uploadDirtyNodes: node ({},{},{}) allocated={}",
                    node.cx, node.cy, node.cz, node.isAllocatedOnGpu());

                if (node.isAllocatedOnGpu()) {
                    int slot = (int)(node.getSsboOffset() / ssboManager.slotBytes());
                    uploadChunkColors(slot, node.getFoliageColor(), node.getGrassColor(),
                        node.getWaterColor(), node.getDryFoliageColor());
                    // Per-block tint is shared by every section of a chunk
                    // column; upload it once per column per batch. Only a node
                    // that actually carries tint may claim the column's key —
                    // otherwise a tint-less section (e.g. a block edit on a
                    // formerly-air section) would block this batch's real upload.
                    if (node.getColumnTint() != null) {
                        long tkey = ((long) node.cx << 32) | (node.cz & 0xFFFFFFFFL);
                        if (tintColumnsUploaded == null) tintColumnsUploaded = new java.util.HashSet<>();
                        if (tintColumnsUploaded.add(tkey)) {
                            uploadColumnTint(node.cx, node.cz, node);
                        }
                    }
                    uploadOccupancyMask(slot, node);
                    columnHeightMap.onNodeUploaded(node);
                    if (!bulk) {
                        // Data-only edit: refresh just this column + index entry.
                        // writeSpatialIndexEntry runs AFTER uploadNode so a
                        // palette re-seat (slot change) is picked up correctly.
                        recomputeAndUploadColumn(node);
                        writeSpatialIndexEntry(node, false);
                    }
                } else if (!bulk) {
                    // uploadNode left this section unallocated: SSBO full, or a
                    // palette re-seat (crossing the 16-distinct span threshold)
                    // that could not re-allocate. buildSpatialIndex omits
                    // unallocated nodes, so do the same here — otherwise the
                    // index would still point at the node's old slot, which may
                    // already have been recycled by another section.
                    writeSpatialIndexEntry(node, true);
                    recomputeAndUploadColumn(node);
                }

                if (wasNew && node.isAllocatedOnGpu()) {
                    if (VoxelRAPI.isAvailable())
                        VoxelRAPI.get().events().CHUNK_NODE_ALLOCATED.invoker()
                            .onChunkNodeAllocated(node.cx, node.cy, node.cz);
                }
            }
        }
        MemoryUtil.memFree(reuseBuf);

        if (batchSize < allDirty.length) {
            leftoverDirtyNodes = new ChunkNode[allDirty.length - batchSize];
            System.arraycopy(allDirty, batchSize, leftoverDirtyNodes, 0, leftoverDirtyNodes.length);
        }

        GlUtil.checkGlError("upload_dirty_nodes");
    }

    /** Writes only the light-info words whose section changed this frame.
     *  A placed light flips a few sections between uniform and data; without
     *  this the whole region info buffer (~10 MB at high RD) was re-uploaded. */
    private void flushLightInfoUpdates() {
        if (spatialIndexSizeX <= 0 || spatialIndexSizeY <= 0) return;
        world.getLightDataStore().writeDirtyInfo(
                spatialOriginCx, spatialOriginCy, spatialOriginCz,
                spatialIndexSizeX, spatialIndexSizeY, spatialIndexSizeZ);
    }

    /** Recompute + GPU-upload the height-map entries for one chunk column.
     *  Used by small block edits so they never need a full spatial rebuild. */
    private void recomputeAndUploadColumn(ChunkNode node) {
        recomputeAndUploadColumn(node.cx, node.cz);
    }

    /** Same, by column coordinates — used when the section was already removed
     *  from the grid (chunk unload) and no node reference is available. */
    private void recomputeAndUploadColumn(int cx, int cz) {
        if (spatialIndexSizeY <= 0) return;
        columnHeightMap.recomputeColumn(cx, cz, world.getGrid(),
                spatialOriginCy, spatialOriginCy + spatialIndexSizeY - 1);
        uploadHeightmapColumn(cx, cz);
    }

    /** Targeted height-map write for one chunk column: the fine top, the
     *  water-excluded floor, and the enclosing 16x16- and 4x4-chunk maxima.
     *  Mirrors the packed layout written by ColumnHeightMap.fill/fillOpaque
     *  (relative to HEIGHTMAP_BASE, in uint slots). No-op until the map
     *  buffer exists. */
    private void uploadHeightmapColumn(int cx, int cz) {
        if (debugCountersSsbo < 0 || heightmapCapacityBytes <= 0) return;
        int sizeX = spatialIndexSizeX;
        int sizeZ = spatialIndexSizeZ;
        if (sizeX <= 0 || sizeZ <= 0) return;
        int dx = cx - spatialOriginCx;
        int dz = cz - spatialOriginCz;
        if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) return;

        int total = sizeX * sizeZ;
        int macroSizeZ = (sizeZ + 15) >> 4;
        int macroTotal = ((sizeX + 15) >> 4) * macroSizeZ;
        int macro2SizeZ = (sizeZ + 3) >> 2;

        int fine = columnHeightMap.columnTop(cx, cz);
        int opaque = columnHeightMap.columnOpaqueFloor(cx, cz);

        // 16x16-chunk macro max, in-region columns only (matches fill()).
        // The cell is indexed region-relative (dx >> 4), so the scan must cover
        // that same cell: origin + (dx & ~15). Using (cx >> 4) << 4 aligns to
        // ABSOLUTE chunks, but spatialOriginCx is not 16-aligned — that scanned
        // a shifted window and could under-estimate the max, letting rays jump
        // over real terrain (whole macro cells vanish while moving).
        int mcx = spatialOriginCx + (dx & ~15);
        int mcz = spatialOriginCz + (dz & ~15);
        int macroMax = -1;
        for (int ax = 0; ax < 16; ax++) {
            int cx2 = mcx + ax;
            int ddx = cx2 - spatialOriginCx;
            if (ddx < 0 || ddx >= sizeX) continue;
            for (int az = 0; az < 16; az++) {
                int cz2 = mcz + az;
                int ddz = cz2 - spatialOriginCz;
                if (ddz < 0 || ddz >= sizeZ) continue;
                int t = columnHeightMap.columnTop(cx2, cz2);
                if (t > macroMax) macroMax = t;
            }
        }
        // 4x4-chunk intermediate max (same region-relative alignment as fill()).
        int m2cx = spatialOriginCx + (dx & ~3);
        int m2cz = spatialOriginCz + (dz & ~3);
        int macro2Max = -1;
        for (int ax = 0; ax < 4; ax++) {
            int cx2 = m2cx + ax;
            int ddx = cx2 - spatialOriginCx;
            if (ddx < 0 || ddx >= sizeX) continue;
            for (int az = 0; az < 4; az++) {
                int cz2 = m2cz + az;
                int ddz = cz2 - spatialOriginCz;
                if (ddz < 0 || ddz >= sizeZ) continue;
                int t = columnHeightMap.columnTop(cx2, cz2);
                if (t > macro2Max) macro2Max = t;
            }
        }

        int idx = dx * sizeZ + dz;
        int mi = (dx >> 4) * macroSizeZ + (dz >> 4);
        int m2i = (dx >> 2) * macro2SizeZ + (dz >> 2);

        ByteBuffer b = MemoryUtil.memAlloc(4);
        glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
        writeHeightmapWord(b, idx, fine);
        writeHeightmapWord(b, total + macroTotal + idx, opaque);
        writeHeightmapWord(b, total + mi, macroMax);
        writeHeightmapWord(b, 2 * total + macroTotal + m2i, macro2Max);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        MemoryUtil.memFree(b);
    }

    private void writeHeightmapWord(ByteBuffer scratch, long slot, int worldY) {
        int value = (worldY >= 0) ? (worldY + 64) : 0xFFFFFFFF;
        scratch.putInt(0, value);
        glBufferSubData(GL_COPY_WRITE_BUFFER, HEIGHTMAP_BASE + slot * 4L, scratch);
    }

    /** Targeted spatial-index write for one section. {@code removed} writes the
     *  empty sentinel (0xFFFFFFFF) that the full rebuild memSets. No-op until
     *  the index exists, or when the section lies outside the current region. */
    private void writeSpatialIndexEntry(ChunkNode node, boolean removed) {
        if (spatialIndexSsbo < 0) return;
        int sizeX = spatialIndexSizeX;
        int sizeZ = spatialIndexSizeZ;
        int sizeY = spatialIndexSizeY;
        if (sizeX <= 0 || sizeZ <= 0 || sizeY <= 0) return;
        int dx = node.cx - spatialOriginCx;
        int dz = node.cz - spatialOriginCz;
        int dy = node.cy - spatialOriginCy;
        if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ
                || dy < 0 || dy >= sizeY) return;

        int value;
        if (removed) {
            value = 0xFFFFFFFF;
        } else {
            long off = node.getSsboOffset();
            if (off < 0) return;
            value = (int) (off / ssboManager.slotBytes());
            if (node.isUniform()) {
                short uid = node.getUniformBlockId();
                ByteBuffer tint = atlasUVBuffer != null ? atlasUVBuffer.getTintData() : null;
                if (uid != 0 && tint != null
                        && (tint.getInt((uid & 0xFFFF) * 4) & 0xFF) == 3) {
                    value |= 0x80000000;
                }
            }
        }
        int idx = (dx * sizeZ + dz) * sizeY + dy;
        ByteBuffer b = MemoryUtil.memAlloc(4);
        b.putInt(0, value);
        glBindBuffer(GL_COPY_WRITE_BUFFER, spatialIndexSsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, (long) idx * 4L, b);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        MemoryUtil.memFree(b);
    }

    private void uploadChunkColors(int slot, int foliageARGB, int grassARGB,
                                   int waterARGB, int dryFoliageARGB) {
        if (chunkColorSsbo < 0) return;
        long base = (long) slot * 4L * 4L;
        ByteBuffer buf = MemoryUtil.memAlloc(16);
        buf.putInt(packRgb565(foliageARGB));
        buf.putInt(packRgb565(grassARGB));
        buf.putInt(packRgb565(waterARGB));
        buf.putInt(packRgb565(dryFoliageARGB));
        buf.flip();
        glBindBuffer(GL_COPY_WRITE_BUFFER, chunkColorSsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, base, buf);
        MemoryUtil.memFree(buf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    /**
     * Uploads one chunk column's per-block biome tint (2 KB) into the
     * modulo-indexed table appended to chunkColorSsbo. Indexed by chunk
     * coordinates so every section of the column shares it.
     */
    private void uploadColumnTint(int cx, int cz, ChunkNode node) {
        uploadColumnTint(cx, cz, node.getColumnTint());
    }

    private void uploadColumnTint(int cx, int cz, short[] t) {
        if (chunkColorSsbo < 0 || tintTableN <= 0) return;
        if (t == null || t.length < TINT_UINTS_PER_COLUMN * 2) return;
        int mx = ((cx % tintTableN) + tintTableN) % tintTableN;
        int mz = ((cz % tintTableN) + tintTableN) % tintTableN;
        int column = mz * tintTableN + mx;
        ByteBuffer buf = MemoryUtil.memAlloc(TINT_UINTS_PER_COLUMN * 4);
        for (int i = 0; i < TINT_UINTS_PER_COLUMN; i++) {
            int lo = t[i * 2] & 0xFFFF;
            int hi = t[i * 2 + 1] & 0xFFFF;
            buf.putInt((hi << 16) | lo);
        }
        buf.flip();
        long base = (cellTintUintOffset + (long) column * TINT_UINTS_PER_COLUMN) * 4L;
        glBindBuffer(GL_COPY_WRITE_BUFFER, chunkColorSsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, base, buf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        MemoryUtil.memFree(buf);
    }

    /** Re-bakes columns whose neighbour chunks arrived only after they were
     *  first baked (see {@code VoxelWorld.rebakeDirtyTints}) and re-uploads any
     *  whose tint actually changed. Without this, columns streamed in before
     *  their neighbours keep the clamped biome blend forever — wrong water and
     *  foliage tint, and render-distance dependent because the chunk arrival
     *  order changes. */
    private void drainTintRebakes() {
        // Periodic safety sweep: re-queue provisional columns so any whose
        // neighbourhood completed without an ingest trigger still get fixed.
        if ((frameIndex % 60) == 0) world.requeueProvisionalTints(512);
        java.util.List<long[]> changed = world.rebakeDirtyTints(48);
        for (long[] c : changed) {
            int cx = (int) c[0], cz = (int) c[1];
            uploadColumnTint(cx, cz, world.getColumnTintFor(cx, cz));
        }
    }

    /**
     * The render distance every part of VoxelR must agree on: the chunk
     * requester loads a radius of {@code max(configRd, vanillaRd)} columns, so
     * the spatial window and the tint table have to be sized from the same
     * value or the loader can produce columns outside both.
     */
    private static int effectiveRenderDistance() {
        int rdCfg = VoxelRConfig.get().renderDistance;
        int rdVanilla = 0;
        var options = Minecraft.getInstance().options;
        if (options != null) rdVanilla = options.getEffectiveRenderDistance();
        return Math.max(Math.max(rdCfg, rdVanilla), 64);
    }

    /**
     * Keeps the modulo-indexed per-block tint table large enough for the
     * columns that are actually loaded. The table is sized once at
     * {@link #initialize()} from the render distance, but the config screen
     * lets the player change the render distance live and both
     * {@code buildSpatialIndex()} and the chunk requester follow the live
     * value. Without this the loaded region can grow past the table and two
     * columns alias the same slot, so one column's biome blend/tint smears
     * over another's ("weird colours in a weird shape"). We grow only (never
     * shrink) so a slider drag does not thrash the buffer.
     */
    private void ensureTintTableSize() {
        if (chunkColorSsbo < 0) return;
        // INVARIANT: the tint-table side must be a power of two — the shader
        // indexes it with a bit-mask (see posMod in voxel.comp). pow2ceil keeps
        // that invariant. The 256 floor is already implied (effectiveRenderDistance
        // is >= 64 => 2*64+16 = 144 => pow2ceil = 256) but is kept explicit.
        int needed = Math.max(PINNED_TINT_N, pow2ceil(2 * effectiveRenderDistance() + 16));
        if (needed <= tintTableN) return;
        rebuildTintTable(needed);
    }

    /**
     * Reallocates the colour+tint SSBO with a new tint-table side and replays
     * every live column into it so the re-based modulo index is immediately
     * consistent. Render-thread / GL-context only.
     *
     * <p>The replacement is allocated <em>before</em> the live table is
     * deleted, and the allocation is verified with {@code glGetError} plus a
     * {@code GL_BUFFER_SIZE} query. Deleting first, as an earlier version did,
     * meant a failed or silently-short {@code glBufferData} destroyed the only
     * good table and left the renderer reading a zero/oversized region —
     * visible as the biome tint vanishing and whole areas going dull.
     */
    private void rebuildTintTable(int n) {
        long capacityNodes = ssboManager.getCapacityNodes();
        long tintUints = (long) n * n * TINT_UINTS_PER_COLUMN;
        long chunkColorUints = capacityNodes * 4L + tintUints;
        long bytes = chunkColorUints * 4L;
        // GL_MAX_SHADER_STORAGE_BLOCK_SIZE for this GPU class is ~2 GB. Refuse
        // a growth that cannot be allocated rather than corrupting the table
        // with a failed glBufferData.
        if (bytes > 1_800_000_000L) {
            VoxelRMod.LOGGER.warn("[VoxelR] Tint table growth to {}x{} ({} MB) refused: exceeds SSBO budget.",
                n, n, bytes / (1024L * 1024L));
            return;
        }
        long t0 = System.nanoTime();

        // Clear any stale error so the check below only reports our own.
        drainGlErrors();
        int newSsbo = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, newSsbo);
        glBufferData(GL_COPY_WRITE_BUFFER, bytes, GL_DYNAMIC_DRAW);
        int allocErr = glGetError();
        if (allocErr == GL_NO_ERROR) {
            int[] sizeOut = new int[1];
            glGetBufferParameteriv(GL_COPY_WRITE_BUFFER, GL_BUFFER_SIZE, sizeOut);
            if (sizeOut[0] != bytes) {
                allocErr = GL_INVALID_VALUE; // driver returned a short buffer
            }
        }
        if (allocErr == GL_NO_ERROR) {
            // Zero-fill so a not-yet-uploaded column reads 0 and falls back to
            // its per-section colour instead of inheriting stale data.
            glClearBufferData(GL_COPY_WRITE_BUFFER, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
            allocErr = glGetError();
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        if (allocErr != GL_NO_ERROR) {
            glDeleteBuffers(newSsbo);
            VoxelRMod.LOGGER.error("[VoxelR] Tint table growth to {}x{} ({} MB) FAILED ({}) — "
                + "keeping the previous {}x{} table so the world keeps its tint.",
                n, n, bytes / (1024L * 1024L), GlUtil.errorName(allocErr), tintTableN, tintTableN);
            return;
        }

        // Allocation is good: swap the new table in and drop the old one.
        int oldSsbo = chunkColorSsbo;
        chunkColorSsbo = newSsbo;
        tintTableN = n;
        cellTintUintOffset = (int) (capacityNodes * 4L);
        if (useSSBO) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, chunkColorSsbo);
        }
        if (oldSsbo >= 0) glDeleteBuffers(oldSsbo);
        if (useBufferTextures) {
            if (bufTexChunkColors > 0) { glDeleteTextures(bufTexChunkColors); bufTexChunkColors = 0; }
            bufTexChunkColors = glGenTextures();
            glActiveTexture(GL_TEXTURE12);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexChunkColors);
            glTexBufferRange(GL_TEXTURE_BUFFER, GL_R32UI, chunkColorSsbo, 0L, capacityNodes * 4L * 4L);
            glActiveTexture(GL_TEXTURE0);
        }
        reuploadAllColumnColors();
        spatialIndexDirty = true;
        VoxelRMod.LOGGER.info("[VoxelR] Tint table grown to {}x{} ({} MB) in {} ms — live columns re-uploaded.",
            n, n, bytes / (1024L * 1024L), (System.nanoTime() - t0) / 1_000_000L);
    }

    /** Drains pending GL errors so a later allocation check only reports errors
     *  this code caused. Bounded so a broken driver cannot spin forever. */
    private static void drainGlErrors() {
        for (int i = 0; i < 16; i++) {
            if (glGetError() == GL_NO_ERROR) return;
        }
    }

    /** Re-uploads the per-section colours and per-block tint of every live
     *  GPU-allocated node into the (possibly just reallocated) colour SSBO. */
    private void reuploadAllColumnColors() {
        if (chunkColorSsbo < 0) return;
        java.util.Set<Long> tintColumns = new java.util.HashSet<>();
        for (ChunkNode node : world.getGrid().getAllNodes()) {
            if (!node.isAllocatedOnGpu()) continue;
            int slot = (int)(node.getSsboOffset() / ssboManager.slotBytes());
            if (slot < 0) continue;
            uploadChunkColors(slot, node.getFoliageColor(), node.getGrassColor(),
                node.getWaterColor(), node.getDryFoliageColor());
            if (node.getColumnTint() != null) {
                long tkey = ((long) node.cx << 32) | (node.cz & 0xFFFFFFFFL);
                if (tintColumns.add(tkey)) uploadColumnTint(node.cx, node.cz, node);
            }
        }
    }

    private void uploadOccupancyMask(int slot, ChunkNode node) {
        if (occupancySsbo < 0) return;
        long mask = node.computeOccupancyMask();
        long base = (long) slot * 2L * 4L;
        ByteBuffer buf = MemoryUtil.memAlloc(8);
        buf.putInt((int)(mask & 0xFFFFFFFFL));
        buf.putInt((int)(mask >>> 32));
        buf.flip();
        glBindBuffer(GL_COPY_WRITE_BUFFER, occupancySsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, base, buf);
        MemoryUtil.memFree(buf);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    private static int packRgb565(int argb) {
        int r = ((argb >> 16) & 0xFF) >> 3;
        int g = ((argb >>  8) & 0xFF) >> 2;
        int b = ( argb        & 0xFF) >> 3;
        return (r << 11) | (g << 5) | b;
    }

    private void drawOpaquePass(Camera cam, float[] vp) {
        // DLSS: sync config, track the native output size and advance the temporal
        // sample. Jitter stays exactly zero until stage 2 wires NGX evaluate, so
        // nothing downstream changes while the upscaler is only probing.
        var dlssSub  = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
        var dlssWin  = Minecraft.getInstance().getWindow();
        dlssSub.configure();
        dlssSub.onResize(dlssWin.getWidth(), dlssWin.getHeight());
        dlssSub.beginFrame();

        int mainFbo = getMainTargetFbo();
        if (mainFbo > 0 && mainTargetWidth > 0 && mainTargetHeight > 0) {
            // Be explicit about the draw region: after a window resize the GL
            // viewport can lag behind the main target's size.
            glViewport(0, 0, mainTargetWidth, mainTargetHeight);
        }

        if (rtScene != null && interopTest != null) {
            // Window resize: rebuild the interop image + prepass at the new
            // size BEFORE the trace below (must not run mid-frame). Uses the
            // actual window size: mainTargetWidth/-Height stay -1 until the
            // main render target is up, so the image would never grow.
            var win = Minecraft.getInstance().getWindow();
            rtScene.updateResolution(win.getWidth(), win.getHeight());
            prepassTexId = rtScene.getPrepassGlTex();
        }

        if (useCompute) {
            // Compute path: dispatch compute shader, then blit to main framebuffer
            drawCompute(cam, vp, mainFbo);
            return;
        }

        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        glBlendEquation(GL_FUNC_ADD);
        glDepthFunc(GL_LEQUAL);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_BACK);
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);

        if (useBufferTextures) {
            drawFallback(cam, vp, mainFbo);
        } else {
            drawSSBO(cam, vp, mainFbo);
        }

        glCullFace(GL_BACK);
        if (mainFbo > 0) glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);

        if (rtScene != null) {
            updateRtCamera();
        }
        if (interopTest != null) interopTest.tickAndDraw();
        recordInteropTiming();

        visibleNodeCount = (int) ssboManager.getAllocatedNodeCount();
    }

    /** Feed the real game camera (position + inverse of projection*viewRotation)
     *  to the RT scene. The inverse deliberately contains NO camera translation:
     *  the shader unprojects straight to a direction (same convention as the
     *  DDA's u_InverseDirProjection). Subtracting the f32 camera inside the
     *  shader would fold ~1000-valued rounding into the ~1-valued near vector
     *  and shift far hits by up to a block (blur/shake/holes at distance). */
    private void updateRtCamera() {
        if (rtScene == null) return;
        var cs = Minecraft.getInstance().gameRenderer.getGameRenderState()
                    .levelRenderState.cameraRenderState;
        rtViewMat.set(cs.viewRotationMatrix);
        rtVpMat.set(cs.projectionMatrix).mul(rtViewMat).invert();
        rtVpMat.get(rtInvVpResult);
        rtScene.setCamera(cs.pos.x, cs.pos.y, cs.pos.z, rtInvVpResult);
        rtScene.setLightDataStore(world.getLightDataStore());

        // Vanilla light parameters for the RT light window (binding 12). Fed
        // every frame here because on the RT path setCommonUniforms is not
        // always reached; defaults keep the scene lit if anything goes wrong.
        var mc = Minecraft.getInstance();
        float fogBlocks = VoxelRConfig.get().renderDistance * 16.0f;
        float ambient = 1.0f;
        float skyFactor = 1.0f;
        float skyR = 1.0f, skyG = 1.0f, skyB = 1.0f;
        float dimAmbient = 0.0f;
        if (mc.level != null) {
            float skyDarken = mc.level.getSkyDarken();
            ambient = 0.3f + 0.7f * (1.0f - skyDarken);
            skyFactor = Math.max(1.0f - skyDarken, 0.24f);
            skyR = 1.0f + skyDarken * (0.48f - 1.0f);
            skyG = 1.0f + skyDarken * (0.48f - 1.0f);
            skyB = 1.0f;
            dimAmbient = mc.level.dimensionType().ambientLight();
            try {
                var probe = mc.gameRenderer.getMainCamera().attributeProbe();
                if (probe != null) {
                    float dt = getTickDelta();
                    skyFactor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, dt);
                    int skyColor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, dt);
                    skyR = ((skyColor >> 16) & 255) / 255.0f;
                    skyG = ((skyColor >> 8) & 255) / 255.0f;
                    skyB = (skyColor & 255) / 255.0f;
                    logSkyProbeDiag(skyDarken, "probe=ok", skyFactor, skyR, skyG, skyB, ambient);
                } else {
                    logSkyProbeDiag(skyDarken, "probe=null", skyFactor, skyR, skyG, skyB, ambient);
                }
            } catch (Exception e) {
                logSkyProbeDiag(skyDarken, "probe EX=" + e.getClass().getSimpleName()
                    + ":" + (e.getMessage() == null ? "" : e.getMessage()),
                    skyFactor, skyR, skyG, skyB, ambient);
            }
        }
        rtScene.setLightUniforms(
            1.5f + blockLightFlicker, skyFactor, dimAmbient,
            ((Double) mc.options.gamma().get()).floatValue(),
            skyR, skyG, skyB, ambient,
            fogBlocks * 0.75f, fogBlocks,
            VoxelRConfig.get().hideFog, VoxelRConfig.get().smoothLighting);
    }

    /** One-shot-per-state debug: why the RT sky params look night-frozen. Prints
     *  raw getSkyDarken() plus whether the EnvironmentAttributes probe supplied
     *  day values, on the first few distinct sky states. REMOVE for release. */
    private boolean skyProbeDiagLogged = false;
    private final java.util.LinkedHashSet<String> skyProbeDiagStates = new java.util.LinkedHashSet<>();

    private void logSkyProbeDiag(float skyDarken, String probeInfo,
                                 float skyFactor, float skyR, float skyG, float skyB, float ambient) {
        String key = String.format("%.2f/%.2f/%.2f/%.2f", skyFactor, skyR, skyG, skyB);
        boolean newState = skyProbeDiagStates.add(key);
        if (!newState && skyProbeDiagLogged) return;
        skyProbeDiagLogged = true;
        if (skyProbeDiagStates.size() > 12) return;
        VoxelRMod.LOGGER.warn("[VoxelR] SKY-DIAG getSkyDarken={} {} sf={} col=({},{},{}) amb={}",
            skyDarken, probeInfo, skyFactor, skyR, skyG, skyB, ambient);
    }

    private void drawSSBO(Camera cam, float[] vp, int mainFbo) {
        blockShapeData.bindOffsets(7);
        blockShapeData.bindShape(8);

        ssboManager.bindForRender();
        if (spatialIndexSsbo >= 0) {
            if (GlUtil.SSBO_ENABLED) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, spatialIndexSsbo);
            }
        }
        atlasUVBuffer.bind();
        atlasUVBuffer.bindTintSsbo();

        if (mainFbo != 0) glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
        doRayMarchSSBO(cam, vp, mainFbo);
    }

    private void drawFallback(Camera cam, float[] vp, int mainFbo) {
        blockShapeData.bindBufferTextures();
        atlasUVBuffer.bindBufferTextures();

        ssboManager.bindBufferTextures();
        if (bufTexSpatialIdx > 0) {
            glActiveTexture(GL_TEXTURE9);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexSpatialIdx);
        }
        if (bufTexChunkColors > 0) {
            glActiveTexture(GL_TEXTURE12);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexChunkColors);
        }
        glActiveTexture(GL_TEXTURE0);

        if (mainFbo != 0) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
        }
        doRayMarchFallback(cam, vp, mainFbo);
    }

    private void setCommonUniforms(ShaderProgram shader, Camera cam, float[] vp, float dt) {
        shader.setUniformMatrix4fv("u_ViewProjection", false, vp);
        cachedVpMat.set(vp);
        cachedInvVpMat.set(cachedVpMat).invert();
        cachedInvVpMat.get(cachedInvVp);
        shader.setUniformMatrix4fv("u_InverseViewProjection", false, cachedInvVp);

        // DLSS MV basis: one clip->prev-clip matrix = prevVP * inverse(VP),
        // computed in DOUBLE precision (see the field comment) and applied to
        // the clip position in the shader. Replaces the old per-pixel
        // unproject+reproject round-trip (see voxel.comp MV block).
        cachedPrevVpMat.set(prevFrameVp);
        cachedVpMatD.set(cachedVpMat).invert();
        cachedClipToPrevMatD.set(cachedPrevVpMat).mul(cachedVpMatD);
        cachedClipToPrevMatD.get(cachedClipToPrevVpD);
        for (int i = 0; i < 16; i++) cachedClipToPrevVp[i] = (float) cachedClipToPrevVpD[i];
        shader.setUniformMatrix4fv("u_ClipToPrevClip", false, cachedClipToPrevVp);

        cachedDirVpMat.set(cam.getViewRotationProjectionMatrix(cachedDirVpMat));
        cachedInvDirVpMat.set(cachedDirVpMat).invert();
        cachedInvDirVpMat.get(cachedInvDirVp);
        shader.setUniformMatrix4fv("u_InverseDirProjection", false, cachedInvDirVp);

        // Temporal jitter for DLSS (pixels). Zero unless a reconstruction backend
        // is active and wired; harmless when the shader has no u_Jitter.
        var dlssJit = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
        shader.setUniform2f("u_Jitter", dlssJit.jitterX(), dlssJit.jitterY());
        // Motion-vector axis signs (debug; normally (1,1)). Cycled live with B.
        shader.setUniform2f("u_MvSign", dlssJit.mvSignX(), dlssJit.mvSignY());
        // Alpha-path isolator (U): force opaque alpha in the core march. No-op
        // on shaders that don't declare it (packs that provide voxelr_main).
        shader.setUniform1i("u_ForceOpaqueAlpha", dlssJit.debugOpaqueAlpha() ? 1 : 0);
        // Negative atlas LOD bias while DLSS is active (§3.5); 0 otherwise.
        shader.setUniform1f("u_AtlasLodBias", dlssJit.atlasLodBias());

        // Motion-vector inputs for DLSS: previous frame's VP (reprojection basis)
        // and the write gate. Both are no-ops on shaders that do not declare them.
        shader.setUniformMatrix4fv("u_PrevViewProjection", false, prevFrameVp);
        shader.setUniform1i("u_WriteMotion", computeMvTex > 0 ? 1 : 0);

        // Ray Reconstruction G-buffer inputs (no-ops unless the shader declares
        // them AND RR is active). World->view matrix + write gate. The re-trace
        // reach reuses u_FogFar, so no separate far value is needed here.
        shader.setUniformMatrix4fv("u_ViewMatrix", false, rrWorldToView);
        shader.setUniform1i("u_WriteGBuffer", computeLinearDepthTex > 0 ? 1 : 0);

        shader.setUniform3f("u_CameraPos",
            (float) cam.position().x,
            (float) cam.position().y,
            (float) cam.position().z);
        var player = Minecraft.getInstance().player;
        if (player != null) {
            shader.setUniform3f("u_PlayerPos",
                (float) player.position().x,
                (float) player.position().y,
                (float) player.position().z);
            shader.setUniform3f("u_PlayerShirt", 0.25f, 0.42f, 0.66f);
            shader.setUniform3f("u_PlayerSkin", 0.90f, 0.64f, 0.46f);
        }
        float fogBlocks = VoxelRConfig.get().renderDistance * 16.0f;
        shader.setUniform1f("u_FogNear", fogBlocks * 0.75f);
        shader.setUniform1f("u_FogFar",  fogBlocks);
        shader.setUniform1i("u_Atlas", 0);
        // Data-only light-source list: valid entry count for this frame (buffer
        // texture on unit 19). Zero when the pack never declares the list.
        shader.setUniform1i("u_LightCount", lightSourceCount);
        shader.setUniform1i("buf_LightSources", LIGHT_SOURCE_UNIT);
        // Per-block-state emission table, bound as a buffer texture on unit 9.
        shader.setUniform1i("buf_BlockEmission", BlockShapeData.BUF_TEX_UNIT_EMISSION);
        shader.setUniform1ui("u_WaterBlockId",
            atlasUVBuffer != null ? atlasUVBuffer.getWaterBlockId() : 0);
        shader.setUniform1ui("u_MaxSlots", (int) ssboManager.getSlotsPerBuffer());
        shader.setUniform1ui("u_TintBase", cellTintUintOffset);
        shader.setUniform1ui("u_TintN", tintTableN);
        shader.setUniform1ui("u_HideFog", VoxelRConfig.get().hideFog ? 1 : 0);
        // Vanilla fog parity: read the exact FogData vanilla's FogRenderer just
        // produced this frame — dimension fog color + weather/darkness and the
        // environmental haze range. Vanilla's formula is used as-is, but the
        // render-distance term (and the haze tail) are anchored to VoxelR's own
        // render distance so long-range terrain is never fogged out at the
        // game's 32-chunk edge.
        float fogEnvStart = 0.0f;
        // Vanilla's ratio at the edge: the environmental haze ends at 2x the
        // render-distance edge (1024 vs 512 at 32 chunks). Anchoring the haze
        // range to VoxelR's own edge keeps it a smooth, monotonic ramp instead
        // of the old hard 80% plateau at 1024 blocks that read as an overlay.
        float fogEnvEnd = fogBlocks * 2.0f;
        float fogRenderEnd = fogBlocks;
        float fogRenderStart = fogBlocks - Math.min(Math.max(fogBlocks / 10.0f, 4.0f), 64.0f);
        float fogR = 0.63f, fogG = 0.73f, fogB = 0.92f, fogA = 1.0f;
        try {
            var fogData = Minecraft.getInstance().gameRenderer
                    .getGameRenderState().levelRenderState.cameraRenderState.fogData;
            if (fogData != null && fogData.color != null && fogData.environmentalEnd > 0.0f) {
                // The long-range atmospheric layer is the only environment whose
                // range is measured in kilometres (default 0..1024). Water,
                // blindness/darkness and the Nether all end well inside the
                // vanilla view (<=96), so an absolute threshold cleanly tells
                // them apart regardless of the player's vanilla render setting.
                if (fogData.environmentalEnd >= 512.0f) {
                    // Long-range atmospheric haze. Stretch its range so it
                    // reaches half strength exactly at VoxelR's render edge,
                    // matching vanilla's environmental value at its own edge.
                    // The render-distance term then fades the last ~64 blocks
                    // from that half value to full fog, so far terrain dissolves
                    // into the sky exactly like vanilla's edge - without fogging
                    // everything past 32 chunks into a flat wall.
                    float scale = (fogBlocks * 2.0f) / fogData.environmentalEnd;
                    fogEnvStart = fogData.environmentalStart * scale;
                    fogEnvEnd = fogBlocks * 2.0f;
                } else {
                    // Short-range fog (water, blindness, the Nether's 10..96,
                    // custom dimension fog): keep vanilla's exact range.
                    fogEnvStart = fogData.environmentalStart;
                    fogEnvEnd = fogData.environmentalEnd;
                }
                fogR = fogData.color.x;
                fogG = fogData.color.y;
                fogB = fogData.color.z;
                fogA = fogData.color.w;
            }
        } catch (Exception ignored) {
        }
        shader.setUniform1f("u_FogEnvStart", fogEnvStart);
        shader.setUniform1f("u_FogEnvEnd", fogEnvEnd);
        shader.setUniform1f("u_FogRenderStart", fogRenderStart);
        shader.setUniform1f("u_FogRenderEnd", fogRenderEnd);
        shader.setUniform4f("u_FogColor", fogR, fogG, fogB, fogA);
        // Grass-block side overlay (vanilla's second tinted model layer). The
        // atlas builder supplies the sprite rect; all-zero disables it.
        float[] sideOverlay = atlasUVBuffer != null ? atlasUVBuffer.getSideOverlayUv() : null;
        if (sideOverlay != null) {
            shader.setUniform4f("u_GrassOverlay",
                sideOverlay[0], sideOverlay[1], sideOverlay[2], sideOverlay[3]);
        } else {
            shader.setUniform4f("u_GrassOverlay", 0.0f, 0.0f, 0.0f, 0.0f);
        }
        shader.setUniform1ui("u_SmoothLighting", VoxelRConfig.get().smoothLighting ? 1 : 0);
        float ambient = 1.0f;
        float skyDarken = 0.0f;
        float skyFactor = 1.0f;
        float skyR = 1.0f, skyG = 1.0f, skyB = 1.0f;
        var mc = Minecraft.getInstance();
        if (mc.level != null) {
            skyDarken = mc.level.getSkyDarken();
            ambient = 0.3f + 0.7f * (1.0f - skyDarken);
            skyFactor = Math.max(1.0f - skyDarken, 0.24f);
            skyR = 1.0f + skyDarken * (0.48f - 1.0f);
            skyG = 1.0f + skyDarken * (0.48f - 1.0f);
            skyB = 1.0f;
            try {
                var probe = mc.gameRenderer.getMainCamera().attributeProbe();
                skyFactor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, dt);
                int skyColor = probe.getValue(EnvironmentAttributes.SKY_LIGHT_COLOR, dt);
                skyR = ((skyColor >> 16) & 255) / 255.0f;
                skyG = ((skyColor >> 8) & 255) / 255.0f;
                skyB = (skyColor & 255) / 255.0f;
            } catch (Exception ignored) {
            }
        }
        shader.setUniform1f("u_AmbientLight", ambient);
        shader.setUniform1f("u_SkyFactor", skyFactor);
        shader.setUniform3f("u_SkyLightColor", skyR, skyG, skyB);
        shader.setUniform3f("u_AmbientColor", 1.0f, 1.0f, 1.0f);
        blockLightFlicker += (flickerRandom.nextFloat() - flickerRandom.nextFloat())
            * flickerRandom.nextFloat() * flickerRandom.nextFloat() * 0.1f;
        blockLightFlicker *= 0.9f;
        shader.setUniform1f("u_BlockFactor", 1.5f + blockLightFlicker);
        shader.setUniform1f("u_BrightnessFactor", ((Double) mc.options.gamma().get()).floatValue());

        float dimAmbient = 0.0f;
        if (mc.level != null) {
            dimAmbient = mc.level.dimensionType().ambientLight();
        }
        shader.setUniform1f("u_DimAmbient", dimAmbient);

        shader.setUniform3i("u_SpatialOrigin", spatialOriginCx, spatialOriginCz, spatialOriginCy);
        shader.setUniform3i("u_SpatialSize", spatialIndexSizeX, spatialIndexSizeZ, spatialIndexSizeY);

        // Celestial directions + time for the fragment fallback shaders' 3-term
        // lighting (sun/moon/sky ambient). Inactive uniforms on the compute
        // core (which no longer declares u_SunDir/u_Time) get location -1 and
        // are silently ignored.
        float sunAngle = 0.0f, moonAngle = 0.0f;
        float[] sunDir = { 0.0f, 1.0f, 0.0f };
        float[] moonDir = { 0.0f, -1.0f, 0.0f };
        if (mc.level != null) {
            try {
                var probe = cam.attributeProbe();
                sunAngle = probe.getValue(EnvironmentAttributes.SUN_ANGLE, getTickDelta()) * (float) (Math.PI / 180.0);
                moonAngle = probe.getValue(EnvironmentAttributes.MOON_ANGLE, getTickDelta()) * (float) (Math.PI / 180.0);
            } catch (Exception ignored) {
            }
            sunDir[0] = (float) -Math.sin(sunAngle);
            sunDir[1] = (float) Math.cos(sunAngle);
            moonDir[0] = (float) -Math.sin(moonAngle);
            moonDir[1] = (float) Math.cos(moonAngle);
        }
        shader.setUniform3f("u_SunDir", sunDir[0], sunDir[1], sunDir[2]);
        shader.setUniform3f("u_MoonDir", moonDir[0], moonDir[1], moonDir[2]);
        float voxelGameTime = mc.level != null ? (float) mc.level.getGameTime() : 0.0f;
        shader.setUniform1f("u_Time", (voxelGameTime + getTickDelta()) / 20.0f);

        setWeatherUniforms(shader, cam, (voxelGameTime + getTickDelta()) / 20.0f);
    }

    // Weather pack uniforms — generic across packs (any pack can declare and
    // read them; core shaders that don't get location -1 and are skipped).
    //   u_Weather        0 = clear, 1 = rain, 2 = thunder
    //   u_RainFactor     0..1 smooth rain amount (Level::getRainLevel)
    //   u_Wetness        0..1 ramps up while raining (~2 min to full), decays
    //                    after rain ends (~4 min to dry) — the "glossy blocks
    //                    that stay wet after the storm" feature.
    //   u_Underwater     1 when the player's eye is inside water (world lookup)
    //   u_SurfaceBreakAge seconds since the last underwater→above transition,
    //                     clamped to 9999 when there hasn't been one. Drives
    //                     the exit-water splash / screen-clear effect.
    private void setWeatherUniforms(ShaderProgram shader, Camera cam, float secs) {
        var mc = Minecraft.getInstance();
        var level = mc.level;
        boolean raining = level != null && level.isRaining();
        boolean thundering = raining && level != null && level.isThundering();
        int weather = !raining ? 0 : (thundering ? 2 : 1);
        float rainFactor = level != null ? level.getRainLevel(getTickDelta()) : 0.0f;

        double sec = secs;
        if (lastWeatherSeconds < 0.0) {
            lastWeatherSeconds = sec;
        }
        double dsec = Math.max(sec - lastWeatherSeconds, 0.0);
        lastWeatherSeconds = sec;
        if (raining) {
            weatherWetness = Math.min(1.0f, weatherWetness + (float) (dsec / 120.0));
        } else {
            weatherWetness = Math.max(0.0f, weatherWetness - (float) (dsec / 240.0));
        }

        boolean underwater = false;
        var player = mc.player;
        if (player != null && level != null) {
            BlockPos eye = BlockPos.containing(player.getEyePosition());
            underwater = level.getFluidState(eye).is(Fluids.WATER);
        }
        if (wasUnderwater && !underwater) {
            lastSurfaceBreakSecs = sec;
        }
        wasUnderwater = underwater;

        float surfaceBreakAge = (lastSurfaceBreakSecs < 0.0)
            ? 9999.0f
            : (float) (sec - lastSurfaceBreakSecs);

        shader.setUniform1i("u_Weather", weather);
        shader.setUniform1f("u_RainFactor", rainFactor);
        shader.setUniform1f("u_Wetness", weatherWetness);
        shader.setUniform1i("u_Underwater", underwater ? 1 : 0);
        shader.setUniform1f("u_SurfaceBreakAge", surfaceBreakAge);
    }

    private void bindAtlasTexture() {
        atlasUVBuffer.bindAtlasTexture();
    }

    private void doRayMarchSSBO(Camera cam, float[] vp, int targetFbo) {
        ShaderProgram shader = useWaterShader ? voxelShader : voxelShaderNoWater;
        shader.use();
        setCommonUniforms(shader, cam, vp, getTickDelta());

        if (targetFbo > 0) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
            glClear(GL_DEPTH_BUFFER_BIT);
        }

        bindAtlasTexture();
        world.getLightDataStore().bindForRender();
        glBindVertexArray(rayMarchVao);
        beginPhase(2); // ray march
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        endPhase(2);
        glBindVertexArray(0);
        shader.stop();
        atlasUVBuffer.unbindAtlasTexture();
    }

    private void doRayMarchFallback(Camera cam, float[] vp, int targetFbo) {
        voxelShaderFallback.use();
        setCommonUniforms(voxelShaderFallback, cam, vp, getTickDelta());

        if (targetFbo > 0) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
            glClear(GL_DEPTH_BUFFER_BIT);
        }

        bindAtlasTexture();
        world.getLightDataStore().bindForRender();
        glBindVertexArray(rayMarchVao);
        beginPhase(2); // ray march
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        endPhase(2);
        glBindVertexArray(0);
        voxelShaderFallback.stop();
        atlasUVBuffer.unbindAtlasTexture();
    }

    private void ensureComputeTextures() {
        var mc = Minecraft.getInstance();
        int winW = mc.getWindow().getWidth();
        int winH = mc.getWindow().getHeight();
        if (winW <= 0 || winH <= 0) return;

        // DLSS: the compute targets alias the interop images at internal
        // resolution (color/depth/mv) and the march is dispatched low-res.
        var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
        int w = winW, h = winH;
        boolean interop = false;
        if (dlss.isActive()) {
            dlss.onResize(winW, winH);
            int iw = dlss.internalWidth();
            int ih = dlss.internalHeight();
            if (dlss.ensureTargets(iw, ih, winW, winH)
                    && dlss.colorTexture() > 0 && dlss.depthTexture() > 0
                    && dlss.motionTexture() > 0) {
                w = iw; h = ih; interop = true;
            }
        }

        // Ray Reconstruction G-buffer targets: refresh every frame (cheap) so a
        // live SR<->RR toggle takes effect without a texture rebuild. Cleared
        // whenever RR is off so the shader never stores into a stale image.
        if (interop && dlss.isRrRequested()
                && dlss.diffuseTexture() > 0 && dlss.specularTexture() > 0
                && dlss.normalRoughTexture() > 0 && dlss.linearDepthTexture() > 0) {
            computeDiffuseTex     = dlss.diffuseTexture();
            computeSpecularTex    = dlss.specularTexture();
            computeNormalRoughTex = dlss.normalRoughTexture();
            computeLinearDepthTex = dlss.linearDepthTexture();
        } else {
            computeDiffuseTex = 0; computeSpecularTex = 0;
            computeNormalRoughTex = 0; computeLinearDepthTex = 0;
        }

        if (computeColorTex > 0 && w == computeTexWidth && h == computeTexHeight
                && interop == computeTexturesInteropOwned
                && (!interop || computeColorTex == dlss.colorTexture())) {
            return;
        }
        // Drop our GL-owned targets (never the interop-owned ones).
        if (!computeTexturesInteropOwned) {
            if (computeColorTex > 0) { glDeleteTextures(computeColorTex); computeColorTex = 0; }
            if (computeDepthTex > 0) { glDeleteTextures(computeDepthTex); computeDepthTex = 0; }
            if (computeMvTex > 0)    { glDeleteTextures(computeMvTex);    computeMvTex = 0; }
        }
        if (computeFbo > 0) { glDeleteFramebuffers(computeFbo); computeFbo = 0; }

        computeTexWidth = w;
        computeTexHeight = h;
        computeTexturesInteropOwned = interop;
        computeFbo = glGenFramebuffers();

        if (interop) {
            computeColorTex = dlss.colorTexture();
            computeDepthTex = dlss.depthTexture();
            computeMvTex    = dlss.motionTexture();
            VoxelRMod.LOGGER.info("[VoxelR] Compute targets -> DLSS interop {}x{} (color={} depth={} mv={})",
                w, h, computeColorTex, computeDepthTex, computeMvTex);
            return;
        }

        // Native (DLSS-off) path: there is no motion-vector target, so the
        // shader must not compute or store MVs. Clear any stale interop id left
        // over from a previous DLSS-on session (live M toggle) — the backend
        // already deleted those GL textures, so without this reset
        // u_WriteMotion stays 1 and the MV image bind points at a dead name.
        computeMvTex = 0;

        // Color texture (RGBA8, writable by compute shader)
        computeColorTex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, computeColorTex);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glBindTexture(GL_TEXTURE_2D, 0);

        // Depth texture (R32F, writable by compute shader)
        computeDepthTex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, computeDepthTex);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_R32F, w, h);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glBindTexture(GL_TEXTURE_2D, 0);

        VoxelRMod.LOGGER.debug("[VoxelR] Compute textures created: {}x{}", w, h);
    }

    // Player skin texture for reflection proxies (lazily resolved once the
    // game has loaded it; 0 = not yet). The shader falls back to the
    // constant proxy colors if anything here fails.
    // Path 2 skin resolver: decode the skin PNG straight from the resource
    // manager and upload our own GL texture (no reliance on the game's async
    // texture pipeline, so the proxy ALWAYS paints real skin texels).
    private void uploadSkinFromResource(Identifier res) {
        try {
            var mc = Minecraft.getInstance();
            var opt = mc.getResourceManager().getResource(res);
            if (opt.isEmpty()) {
                return;
            }
            java.awt.image.BufferedImage img;
            try (java.io.InputStream is = opt.get().open()) {
                img = javax.imageio.ImageIO.read(is);
            }
            if (img == null) {
                return;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            byte[] px = new byte[w * h * 4];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int a = img.getRGB(x, y);
                    int o = (y * w + x) * 4;
                    px[o] = (byte) ((a >> 16) & 0xFF);
                    px[o + 1] = (byte) ((a >> 8) & 0xFF);
                    px[o + 2] = (byte) (a & 0xFF);
                    px[o + 3] = (byte) ((a >> 24) & 0xFF);
                }
            }
            int id = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, id);
            java.nio.ByteBuffer buf = org.lwjgl.system.MemoryUtil.memAlloc(px.length);
            buf.put(px);
            buf.flip();
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, buf);
            org.lwjgl.system.MemoryUtil.memFree(buf);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glGenerateMipmap(GL_TEXTURE_2D);
            glBindTexture(GL_TEXTURE_2D, 0);
            uploadedSkinTex = id;
            skinTexId = id;
            skinTexLegacy = h < 64 ? 1.0f : 0.0f;
        } catch (Throwable ignored) { }
    }

    private void refreshPlayerSkin() {
        try {
            var mc = Minecraft.getInstance();
            var p = mc.player;
            if (p == null) {
                skinTexId = 0;
                skinTexRes = null;
                return;
            }
            Identifier res = p.getSkin().body().texturePath();
            if (res == null) {
                skinTexId = 0;
                skinTexRes = null;
                return;
            }
            skinSlim = p.getSkin().model() == net.minecraft.world.entity.player.PlayerModelType.SLIM;
            if (!res.equals(skinTexRes)) {
                skinTexRes = res;
                skinTexId = 0;
                if (uploadedSkinTex > 0) {
                    glDeleteTextures(uploadedSkinTex);
                    uploadedSkinTex = 0;
                }
                skinUploadAttempted = false;
            }
            if (skinTexId == 0) {
                // Path 1 (preferred): decode + upload the resource PNG onto
                // our own texture. Guarantees real skin texels on unit 8
                // regardless of the game's async texture pipeline, and works
                // for all pack-provided skins (defaults included).
                if (!skinUploadAttempted) {
                    skinUploadAttempted = true;
                    uploadSkinFromResource(res);
                }
                // Path 2: the texture manager's registered texture (covers
                // downloaded, non-pack skins).
                if (skinTexId == 0) {
                    var tex = mc.getTextureManager().getTexture(res);
                    if (tex != null && tex.getTexture() instanceof GlTexture gt && !gt.isClosed()) {
                        skinTexId = gt.glId();
                    }
                }
                // Path 3: previously uploaded texture for this res.
                if (skinTexId == 0 && uploadedSkinTex > 0) {
                    skinTexId = uploadedSkinTex;
                }
            }
            // Player cape texture (part 14). Re-resolved lazily like the skin.
            Identifier cres = p.getSkin().cape().texturePath();
            if (!java.util.Objects.equals(cres, capeTexRes)) {
                capeTexRes = cres;
                capeTexId = 0;
            }
            if (capeTexId == 0) {
                var tex = mc.getTextureManager().getTexture(cres);
                if (tex != null && tex.getTexture() instanceof GlTexture gt && !gt.isClosed()) {
                    capeTexId = gt.glId();
                }
            }
        } catch (Exception ignored) {
            skinTexId = 0;
        }
    }

    // Bake the local player's REAL player model into AABBs (byte offset 32 of
    // the binding-16 buffer). Each box occupies two vec4s: [minX, minY, minZ,
    // partId] and [maxX, maxY, maxZ, 0]. The compute shader ray-boxes these
    // boxes exactly like the vanilla model is drawn (including the pivot
    // sweep). Pose, overlay visibility and held items come from the vanilla
    // render-state pipeline, so the figure is an exact mirror of the player.
    private void uploadPlayerBoxes(float tickDelta) {
        playerBoxCount = 0;
        playerBoxMinY = Float.MAX_VALUE;
        playerBoxMaxY = -Float.MAX_VALUE;
        try {
            Minecraft mc = Minecraft.getInstance();
            AbstractClientPlayer player = mc.player;
            if (player == null) return;
            var dispatcher = mc.getEntityRenderDispatcher();
            if (dispatcher == null) return;
            var renderer = dispatcher.getPlayerRenderer(player);
            if (renderer == null) return;
            PlayerModel model = renderer.getModel();
            if (model == null) return;

            // Real pose: run the exact vanilla pipeline the avatar renderer
            // uses (26.1.2 render-state refactor). setupAnim fills every part
            // rotation (walk, head, held-item arm poses, sneak, swim,
            // fall-flying) AND the per-part visibility flags (hat/jacket/
            // sleeves/pants) from the state.
            AvatarRenderState state = renderer.createRenderState();
            renderer.extractRenderState(player, state, tickDelta);
            model.setupAnim(state);
            // The bake must include the outer overlay layer (hat/jacket/sleeves/
            // pants) unconditionally: vanilla gates those ModelParts on the
            // player's per-layer skin toggles/flags that only get flipped during
            // a real render pass, and setupAnim leaves them hidden here. Force
            // every layer's ModelPart visible so its cubes are always baked.
            // The shader alpha-blends the atlas overlay region, so an
            // unworn/empty layer still falls back to the base skin.
            model.head.visible = true;
            model.hat.visible = true;
            model.body.visible = true;
            model.jacket.visible = true;
            model.rightArm.visible = true;
            model.rightSleeve.visible = true;
            model.leftArm.visible = true;
            model.leftSleeve.visible = true;
            model.rightLeg.visible = true;
            model.rightPants.visible = true;
            model.leftLeg.visible = true;
            model.leftPants.visible = true;

            // Mirror the vanilla render chain exactly (LivingEntityRenderer):
            // lerped entity pos + render offset (sneak) -> body yaw -> -1,-1,1
            // flip -> the 1.501 model drop (EntityModel.MODEL_Y_OFFSET).
            // NOTE: use state.x/y/z (EntityRenderer lerps xOld/yOld/zOld ->
            // getX/Y/Z with the SAME partialTick) so the reflected figure moves
            // smoothly between ticks like the real player, instead of snapping
            // on each tick like the raw per-tick getX/Y/Z would.
            PoseStack stack = new PoseStack();
            stack.translate(state.x, state.y, state.z);
            Vec3 offset = renderer.getRenderOffset(state);
            stack.translate(offset.x, offset.y, offset.z);
            stack.mulPose(Axis.YP.rotationDegrees(180.0f - state.bodyRot));
            stack.scale(-1.0f, -1.0f, 1.0f);
            stack.translate(0.0f, -1.501f, 0.0f);

            FloatBuffer out = playerBoxBuffer;
            int[] idx = {0};
            model.root().visit(stack, (pose, partName, cubeIndex, cube) -> {
                if (idx[0] >= PLAYER_MAX_CUBES) return;
                String n = partName.toLowerCase();
                int part;
                ModelPart gate;
                if (n.contains("head") || n.contains("hat")) {
                    part = 0;
                    gate = n.contains("hat") ? model.hat : model.head;
                } else if (n.contains("body") || n.contains("jacket")) {
                    part = 1;
                    gate = n.contains("jacket") ? model.jacket : model.body;
                } else if (n.contains("arm") || n.contains("sleeve")) {
                    if (n.contains("right")) {
                        part = 2;
                        gate = n.contains("sleeve") ? model.rightSleeve : model.rightArm;
                    } else {
                        part = 3;
                        gate = n.contains("sleeve") ? model.leftSleeve : model.leftArm;
                    }
                } else if (n.contains("leg") || n.contains("pant")) {
                    if (n.contains("right")) {
                        part = 4;
                        gate = n.contains("pant") ? model.rightPants : model.rightLeg;
                    } else {
                        part = 5;
                        gate = n.contains("pant") ? model.leftPants : model.leftLeg;
                    }
                } else {
                    return; // unknown part, skip
                }
                // Outer overlay parts (hat/jacket/sleeves/pants) ALWAYS bake:
                // in the 26.1.2 render-state pipeline their ModelPart starts
                // hidden and is only flipped visible inside vanilla's render
                // call, which this bake never invokes — so gating on visible
                // would silently drop the whole outer layer. The shader
                // alpha-blends the atlas overlay layer, so a cube whose overlay
                // region is empty/transparent contributes nothing.
                boolean outer = n.contains("hat") || n.contains("jacket")
                        || n.contains("sleeve") || n.contains("pant");
                if (!outer && !gate.visible) return;
                Matrix4f m = pose.pose();
                // Exact cube: 8 transformed corners, ray-triangulated by the
                // shader. Each cube = header vec4(part) + 8 corner vec4.
                int i = idx[0]++;
                int off = (1 + i * 9) * 4;
                out.put(off, part);
                out.put(off + 1, outer ? PLAYER_FLAG_OUTER : 0.0f);
                putCubeRect(i, defaultFigureRect(part, outer));
                float minY = 1e9f, maxY = -1e9f;
                Vector4f v = new Vector4f();
                for (int j = 0; j < 8; j++) {
                    v.x = (j & 1) != 0 ? cube.maxX : cube.minX;
                    v.y = ((j >> 1) & 1) != 0 ? cube.maxY : cube.minY;
                    v.z = ((j >> 2) & 1) != 0 ? cube.maxZ : cube.minZ;
                    v.x /= 16.0f; v.y /= 16.0f; v.z /= 16.0f;
                    v.w = 1.0f;
                    m.transform(v);
                    int c = off + 4 + j * 4;
                    out.put(c, v.x); out.put(c + 1, v.y); out.put(c + 2, v.z); out.put(c + 3, 0.0f);
                    minY = Math.min(minY, v.y);
                    maxY = Math.max(maxY, v.y);
                }
                playerBoxMinY = Math.min(playerBoxMinY, minY);
                playerBoxMaxY = Math.max(playerBoxMaxY, maxY);
            });

            // Held items: replicate ItemInHandLayer.submitArmWithItem's chain
            // per hand and box the item's model AABB (hand-local space). A
            // failing item must NOT zero the whole figure — skip just that hand.
            try {
                bakeHandItem(state, model, stack, HumanoidArm.RIGHT,
                    state.rightHandItemState, state.rightHandItemStack, 12, playerItemRect0, out, idx);
            } catch (Throwable t) {
                VoxelRMod.LOGGER.error("[VoxelR] Item bake (right) failed: {}", t.toString());
            }
            try {
                bakeHandItem(state, model, stack, HumanoidArm.LEFT,
                    state.leftHandItemState, state.leftHandItemStack, 13, playerItemRect1, out, idx);
            } catch (Throwable t) {
                VoxelRMod.LOGGER.error("[VoxelR] Item bake (left) failed: {}", t.toString());
            }

            // Cape (part 14): a single back panel that swings around the
            // shoulder pivot like CapeLayer (flap/lean from the render state).
            if (state.showCape && capeTexId != 0) {
                playerCapeRect[0] = 1.0f / 64.0f;
                playerCapeRect[1] = 0.0f;
                playerCapeRect[2] = 13.0f / 64.0f;
                playerCapeRect[3] = 0.5f;
                if (idx[0] < PLAYER_MAX_CUBES) {
                    PoseStack cp = new PoseStack();
                    cp.last().pose().set(stack.last().pose());
                    cp.pushPose();
                    cp.translate(0.0f, 1.5f, -0.1875f);
                    cp.mulPose(Axis.XP.rotationDegrees(6.0f + state.capeLean + state.capeFlap));
                    cp.mulPose(Axis.ZP.rotationDegrees(state.capeLean2 * 0.5f));
                    cp.translate(0.0f, -1.5f, 0.1875f);
                    Matrix4f m = cp.last().pose();
                    float[] xs = {-0.375f, 0.375f};
                    float[] ys = {0.5f, 1.5f};
                    float[] zs = {-0.25f, -0.125f};
                    int i = idx[0]++;
                    int off = (1 + i * 9) * 4;
                    out.put(off, 14);
                    out.put(off + 1, PLAYER_FLAG_CAPE);
                    putCubeRect(i, playerCapeRect[0], playerCapeRect[1], playerCapeRect[2], playerCapeRect[3]);
                    float minY = 1e9f, maxY = -1e9f;
                    Vector4f v = new Vector4f();
                    for (int j = 0; j < 8; j++) {
                        v.x = xs[j & 1]; v.y = ys[(j >> 1) & 1]; v.z = zs[(j >> 2) & 1];
                        v.w = 1.0f;
                        m.transform(v);
                        int c = off + 4 + j * 4;
                        out.put(c, v.x); out.put(c + 1, v.y); out.put(c + 2, v.z); out.put(c + 3, 0.0f);
                        minY = Math.min(minY, v.y);
                        maxY = Math.max(maxY, v.y);
                    }
                    cp.popPose();
                    playerBoxMinY = Math.min(playerBoxMinY, minY);
                    playerBoxMaxY = Math.max(playerBoxMaxY, maxY);
                }
            } else {
                playerCapeRect[0] = playerCapeRect[1] = playerCapeRect[2] = playerCapeRect[3] = 0.0f;
            }
            playerBoxCount = idx[0];
        } catch (Throwable t) {
            playerBoxCount = 0;
        }
    }

    // --- Player-proxy UV table (one rect per cube, API) ------------------------
    // U/V are normalized texture coords: the real skin/cape for figure cubes,
    // the blocks atlas for held items. Rect on classic 64x64 skin front faces;
    // packs can fully ignore these and sample the real textures themselves.
    private static final float SKIN_S = 1.0f / 64.0f;

    private void putCubeRect(int i, float u0, float v0, float u1, float v1) {
        int o = i * 4;
        playerUvBuffer.put(o, u0);
        playerUvBuffer.put(o + 1, v0);
        playerUvBuffer.put(o + 2, u1);
        playerUvBuffer.put(o + 3, v1);
    }

    private void putCubeRect(int i, float[] r) { putCubeRect(i, r[0], r[1], r[2], r[3]); }

    private float[] defaultFigureRect(int part, boolean outer) {
        switch (part) {
            case 0: return new float[]{ outer ? 40 * SKIN_S : 8 * SKIN_S, 8 * SKIN_S,
                                        outer ? 48 * SKIN_S : 16 * SKIN_S, 16 * SKIN_S };
            case 1: return new float[]{ 20 * SKIN_S, 20 * SKIN_S, 28 * SKIN_S, 32 * SKIN_S };
            case 2: return new float[]{ (outer ? 48 : 44) * SKIN_S, 20 * SKIN_S,
                                        (outer ? 52 : 48) * SKIN_S, 32 * SKIN_S };
            case 3: return new float[]{ (outer ? 52 : 36) * SKIN_S, 20 * SKIN_S,
                                        (outer ? 56 : 40) * SKIN_S, 32 * SKIN_S };
            case 4: return new float[]{ (outer ? 0 : 4) * SKIN_S, 20 * SKIN_S,
                                        (outer ? 4 : 8) * SKIN_S, 32 * SKIN_S };
            case 5: return new float[]{ (outer ? 12 : 8) * SKIN_S, 20 * SKIN_S,
                                        (outer ? 16 : 12) * SKIN_S, 32 * SKIN_S };
            default: return new float[]{ 8 * SKIN_S, 8 * SKIN_S, 16 * SKIN_S, 16 * SKIN_S };
        }
    }

    // Push the baked cube list + UV rects into the dedicated player-proxy
    // buffer (read by the shader as a buffer texture). Called only from the
    // gated dispatch path.
    private void uploadPlayerCubes() {
        if (playerProxySsbo <= 0) return;
        if (playerBoxCount > 0 && playerBoxCount <= PLAYER_MAX_CUBES) {
            playerBoxBuffer.put(0, (float) playerBoxCount);
            playerBoxBuffer.put(1, playerBoxMinY == Float.MAX_VALUE ? 0.0f : playerBoxMinY);
            playerBoxBuffer.put(2, playerBoxMaxY == -Float.MAX_VALUE ? 0.0f : playerBoxMaxY);
            playerBoxBuffer.put(3, 0.0f);
            int used = (1 + playerBoxCount * 9) * 4;
            if (used > playerBoxBuffer.capacity()) used = playerBoxBuffer.capacity();
            glBindBuffer(GL_COPY_WRITE_BUFFER, playerProxySsbo);
            playerBoxBuffer.position(0).limit(used);
            glBufferSubData(GL_COPY_WRITE_BUFFER, 0, playerBoxBuffer);
            playerBoxBuffer.position(0);
            playerUvBuffer.position(0).limit(playerBoxCount * 4);
            glBufferSubData(GL_COPY_WRITE_BUFFER, PLAYER_CUBE_FLOATS * 4, playerUvBuffer);
            playerUvBuffer.position(0);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        } else {
            if (playerBoxZeroes == null) {
                playerBoxZeroes = MemoryUtil.memAllocFloat((1 + 9 * PLAYER_MAX_CUBES) * 4);
                MemoryUtil.memSet(playerBoxZeroes, 0);
            }
            glBindBuffer(GL_COPY_WRITE_BUFFER, playerProxySsbo);
            playerBoxZeroes.position(0).limit(playerBoxZeroes.capacity());
            glBufferSubData(GL_COPY_WRITE_BUFFER, 0, playerBoxZeroes);
            playerBoxZeroes.position(0);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        }
    }

    // Binds real skin/cape textures for packs sampling the model and exposes
    // the reference uniforms all in the player-proxy block. Only called on the
    // gated dispatch path, so vanilla/other packs pay nothing.
    private void bindPlayerProxyTextures(ShaderProgram shader) {
        glActiveTexture(GL_TEXTURE8);
        if (skinTexId > 0) {
            glBindTexture(GL_TEXTURE_2D, skinTexId);
            shader.setUniform1i("buf_PlayerSkin", 8);
            shader.setUniform1i("u_PlayerHasSkin", 1);
        } else {
            shader.setUniform1i("buf_PlayerSkin", 8);
            shader.setUniform1i("u_PlayerHasSkin", 0);
        }
        glActiveTexture(GL_TEXTURE11);
        if (capeTexId > 0) {
            glBindTexture(GL_TEXTURE_2D, capeTexId);
            shader.setUniform1i("buf_PlayerCape", 11);
            shader.setUniform1i("u_PlayerHasCape", 1);
        } else {
            shader.setUniform1i("buf_PlayerCape", 11);
            shader.setUniform1i("u_PlayerHasCape", 0);
        }
        glActiveTexture(GL_TEXTURE0);
        shader.setUniform1i("u_PlayerBoxCount", playerBoxCount);
        shader.setUniform2f("u_PlayerBoxBoundsY",
            playerBoxMinY == Float.MAX_VALUE ? 0.0f : playerBoxMinY,
            playerBoxMaxY == -Float.MAX_VALUE ? 0.0f : playerBoxMaxY);
        shader.setUniform1i("u_PlayerSlim", skinSlim ? 1 : 0);
        shader.setUniform1i("u_PlayerSkinLegacy", skinTexLegacy > 0.5 ? 1 : 0);
    }

    // Bake one held item (part id 12/13) through the vanilla ItemInHandLayer
    // transform chain, and capture its sprite rect in the blocks atlas for the
    // shader to paint. Clears the rect when the hand is empty.
    private void bakeHandItem(AvatarRenderState state, PlayerModel model, PoseStack base,
                              HumanoidArm arm, ItemStackRenderState itemState, ItemStack itemStack,
                              int partId, float[] rect, FloatBuffer out, int[] idx) {
        rect[0] = rect[1] = rect[2] = rect[3] = 0.0f;
        if (idx[0] >= PLAYER_MAX_CUBES) return;
        if (itemState == null || itemState.isEmpty()) return;
        if (itemStack == null || itemStack.isEmpty()) return;
        AABB bb = itemState.getModelBoundingBox();
        if (bb == null) return;
        try {
            Material.Baked mat = itemState.pickParticleMaterial(RandomSource.create());
            if (mat != null && mat.sprite() != null) {
                TextureAtlasSprite sprite = mat.sprite();
                rect[0] = sprite.getU0();
                rect[1] = sprite.getV0();
                rect[2] = sprite.getU1();
                rect[3] = sprite.getV1();
            }
        } catch (Throwable ignored) { }
        if (!(rect[2] > rect[0])) return; // no sprite -> skip the box

        PoseStack poseStack = base;
        poseStack.pushPose();
        model.translateToHand(state, arm, poseStack);
        poseStack.mulPose(Axis.XP.rotationDegrees(-90.0f));
        poseStack.mulPose(Axis.YP.rotationDegrees(180.0f));
        if (state.attackTime > 0.0f && state.attackArm == arm
                && state.swingAnimationType == SwingAnimationType.STAB) {
            SpearAnimations.thirdPersonAttackItem(state, poseStack);
        }
        poseStack.translate((arm == HumanoidArm.LEFT ? -1.0f : 1.0f) / 16.0f, 0.125f, -0.625f);
        Matrix4f m = poseStack.last().pose();
        double[] xs = {bb.minX, bb.maxX};
        double[] ys = {bb.minY, bb.maxY};
        double[] zs = {bb.minZ, bb.maxZ};
        // Exact cube (no AABB inflation or shrink): the hand pose is baked
        // into the corner transform, so held items render tilted, not blocky.
        int i = idx[0]++;
        int off = (1 + i * 9) * 4;
        out.put(off, partId);
        out.put(off + 1, PLAYER_FLAG_ITEM);
        putCubeRect(i, rect[0], rect[1], rect[2], rect[3]);
        float minY = 1e9f, maxY = -1e9f;
        Vector4f v = new Vector4f();
        for (int j = 0; j < 8; j++) {
            v.x = (float) xs[j & 1];
            v.y = (float) ys[(j >> 1) & 1];
            v.z = (float) zs[(j >> 2) & 1];
            v.w = 1.0f;
            m.transform(v);
            int c = off + 4 + j * 4;
            out.put(c, v.x); out.put(c + 1, v.y); out.put(c + 2, v.z); out.put(c + 3, 0.0f);
            minY = Math.min(minY, v.y);
            maxY = Math.max(maxY, v.y);
        }
        poseStack.popPose();
        playerBoxMinY = Math.min(playerBoxMinY, minY);
        playerBoxMaxY = Math.max(playerBoxMaxY, maxY);
    }

    /**
     * Compile the core march shader. Experimental effects were stripped from
     * voxel.comp, so there are no #define-flipped variants anymore; the rt/post
     * parameters are kept so callers (toggles/compile screen) stay wired, and
     * every requested "variant" is the same single core program.
     */
    /**
     * Splices {@code #define PALETTE_BLOCKS 1} into the core march source when
     * node slots use the packed 2084 B layout.
     *
     * <p>The define must land at the PACK_HEADER_SPLICE marker so GLSL's
     * {@code #version} line stays first, and it must agree with
     * {@link SSBOManager#slotBytes()} — a mismatch would make the shader read
     * block ids from the wrong offsets. {@code voxel.comp} guards the define
     * with {@code #ifndef}, so a stale/unspliced source still compiles as the
     * legacy 8192 B layout rather than failing.
     *
     * <p>Every path that compiles {@code voxel.comp} must go through here:
     * the core variant, the F4 profile variant, and shader packs.
     */
    private String withPaletteDefine(String core) {
        StringBuilder defs = new StringBuilder();
        if (ssboManager.isPaletteEnabled()) defs.append("#define PALETTE_BLOCKS 1\n");
        // DLSS/RR code is compiled in only when DLSS is enabled at startup.
        // Enabling/disabling vkDlss therefore requires a restart (the march is
        // recompiled without the DLSS blocks when off).
        if (VoxelRConfig.get().vkDlss) defs.append("#define VOXELR_DLSS 1\n");
        if (defs.length() == 0) return core;
        String marker = "// vvv PACK_HEADER_SPLICE vvv";
        int idx = core.indexOf(marker);
        if (idx < 0) {
            VoxelRMod.LOGGER.warn("[VoxelR] PACK_HEADER_SPLICE marker missing; "
                + "shader defines not injected (palette/DLSS)");
            return core;
        }
        return core.substring(0, idx) + defs + core.substring(idx);
    }

    private ShaderProgram buildComputeVariant(int rt, int post) {
        ShaderProgram p = new ShaderProgram("voxel_compute_core");
        p.linkComputeSource(withPaletteDefine(
            ShaderProgram.readResource("voxelr:shaders/program/voxel.comp")));
        p.use();
        p.setUniform1i("u_Atlas", 0);
        p.setUniform1i("buf_skyLight", 1);
        p.setUniform1i("buf_blockLight", 2);
        p.setUniform1i("buf_lightInfo", 3);
        p.setUniform1i("buf_Materials", BlockMaterialTable.TEXTURE_UNIT);
        p.stop();
        VoxelRMod.LOGGER.info("[VoxelR] Core march compiled");
        return p;
    }

    /** Compiles the core march with {@code #define VOXELR_PROFILE} so it writes
     *  the one-shot F4 step histogram (binding-16 SSBO head). Cached; on any
     *  compile failure the caller falls back to the normal variant. Spliced at
     *  the PACK_HEADER_SPLICE marker so the {@code #version} line stays first. */
    private ShaderProgram profileMarchProgram() {
        if (profileMarchProgram != null) return profileMarchProgram;
        try {
            String core = withPaletteDefine(
                ShaderProgram.readResource("voxelr:shaders/program/voxel.comp"));
            String marker = "// vvv PACK_HEADER_SPLICE vvv";
            int idx = core.indexOf(marker);
            String source = idx >= 0
                ? core.substring(0, idx) + "#define VOXELR_PROFILE 1\n" + core.substring(idx)
                : core;
            ShaderProgram p = new ShaderProgram("voxel_compute_profile");
            p.linkComputeSource(source);
            p.use();
            p.setUniform1i("u_Atlas", 0);
            p.setUniform1i("buf_skyLight", 1);
            p.setUniform1i("buf_blockLight", 2);
            p.setUniform1i("buf_lightInfo", 3);
            p.setUniform1i("buf_Materials", BlockMaterialTable.TEXTURE_UNIT);
            p.stop();
            profileMarchProgram = p;
            VoxelRMod.LOGGER.info("[VoxelR] Profiled march variant compiled (VOXELR_PROFILE)");
            return p;
        } catch (Exception e) {
            VoxelRMod.LOGGER.error("[VoxelR] Profiled march compile FAILED: {}", e.getMessage());
            // Remember the failure: F4 still runs and dumps a zeroed buffer, which
            // is indistinguishable from a real measurement unless we flag it.
            profileCompileError = e.getMessage();
            return null;
        }
    }

    /** Zeroes the profiler head (everything before heightmap[]), so the world
     *  grids are never touched. */
    private void zeroProfileCounters() {
        if (debugCountersSsbo < 0) return;
        ByteBuffer zero = MemoryUtil.memCalloc(PROFILE_BYTES);
        glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
        glBufferSubData(GL_COPY_WRITE_BUFFER, 0, zero);
        MemoryUtil.memFree(zero);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    private static double histAvg(long num, long den) {
        return den == 0 ? 0.0 : (double) num / den;
    }

    private static double histPct(long num, long den) {
        return den == 0 ? 0.0 : 100.0 * (double) num / den;
    }

    private static String histBar(long n, long max) {
        if (max <= 0) return "";
        int len = (int) Math.round(40.0 * n / max);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < len; i++) b.append('#');
        return b.toString();
    }

    /** Reads + logs the one-shot F4 step histogram. Integer-exact: rays must
     *  equal the screen size (it counts only in-bounds lanes). */
    private void logProfileHistogram() {
        if (debugCountersSsbo < 0 || computeColorTex <= 0) return;
        ByteBuffer rb = MemoryUtil.memAlloc(PROFILE_BYTES);
        glBindBuffer(GL_COPY_WRITE_BUFFER, debugCountersSsbo);
        glGetBufferSubData(GL_COPY_WRITE_BUFFER, 0, rb);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        long pRays = Integer.toUnsignedLong(rb.getInt(HIST_BASE));
        long pSteps = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 4));
        long pBlock = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 8));
        long pHits = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 12));
        long pMisses = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 16));
        long pStepsHit = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 20));
        long pStepsMiss = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 24));
        long pExtra = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 28));
        long pWarps = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 32));
        long pWaterSteps = Integer.toUnsignedLong(rb.getInt(0));
        long pWaterRays = Integer.toUnsignedLong(rb.getInt(4));
        long pShades = Integer.toUnsignedLong(rb.getInt(8));
        long pMacro2Sky = Integer.toUnsignedLong(rb.getInt(12));
        long pMacroSky = Integer.toUnsignedLong(rb.getInt(16));
        long pFineWater = Integer.toUnsignedLong(rb.getInt(20));
        long pWaterBlock = Integer.toUnsignedLong(rb.getInt(24));
        long pAscent = Integer.toUnsignedLong(rb.getInt(28));
        long pCanceled = Integer.toUnsignedLong(rb.getInt(32));
        long pNonFinite = Integer.toUnsignedLong(rb.getInt(36));
        long[] hist = new long[11];
        for (int i = 0; i < 11; i++) hist[i] = Integer.toUnsignedLong(rb.getInt(HIST_BASE + 36 + i * 4));
        // Spin forensics, in the same order as the SSBO block in voxel.comp.
        long xHit = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 0));
        long xMaxDist = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 4));
        long xYBound = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 8));
        long xBudget = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 12));
        long xNonFin = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 16));
        long stallIters = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 20));
        long stallRays = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 24));
        long spSteps = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 28));
        long spTSum = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 32));
        long spMaxTSum = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 36));
        long spMaxStepsSum = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 40));
        long spDescend = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 44));
        long spAscend = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 48));
        long spFlat = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 52));
        long spOutRegion = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 56));
        long spEmptySlot = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 60));
        long spHmMissing = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 64));
        long spCanceled = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 68));
        long spStallIters = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 72));
        long spThin = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 76));
        long[] spTbin = new long[8];
        for (int i = 0; i < 8; i++) spTbin[i] = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 80 + i * 4));
        long nudgeIneffective = Integer.toUnsignedLong(rb.getInt(FORENSICS_BASE + 112));
        // Per-skip-tier effectiveness: [0..6] attempts, [7..13] fires,
        // [14..20] savedX16, in tier index order.
        long[] tierAttempts = new long[7];
        long[] tierFires = new long[7];
        long[] tierSavedX16 = new long[7];
        for (int i = 0; i < 7; i++) {
            tierAttempts[i] = Integer.toUnsignedLong(rb.getInt(TIER_STATS_BASE + i * 4));
            tierFires[i] = Integer.toUnsignedLong(rb.getInt(TIER_STATS_BASE + 28 + i * 4));
            tierSavedX16[i] = Integer.toUnsignedLong(rb.getInt(TIER_STATS_BASE + 56 + i * 4));
        }
        MemoryUtil.memFree(rb);

        long expected = (long) computeTexWidth * (long) computeTexHeight;
        long pAir = pSteps - pBlock;
        long laneIters = pExtra + pSteps;
        long maxHist = 0;
        for (long h : hist) maxHist = Math.max(maxHist, h);

        String[] labels = {"0", "1-15", "16-31", "32-63", "64-127", "128-255",
                "256-511", "512-1023", "1024-2047", "2048-4095", "4096+"};
        StringBuilder sb = new StringBuilder("\n[VoxelR] ===== STEP HISTOGRAM (one-shot F4 @ ")
                .append(computeTexWidth).append('x').append(computeTexHeight).append(") =====");
        sb.append("\n  rays        = ").append(pRays)
          .append("  (expect ").append(expected).append(" = screen, ")
          .append(pRays == expected ? "OK" : "MISMATCH!").append(')');
        if (pRays == 0) {
            // A zeroed dump means the profiled march never ran, so every number
            // below is meaningless. The overwhelmingly likely cause is a GLSL
            // compile error in the VOXELR_PROFILE variant: gradle cannot compile
            // GLSL, so a shader-only mistake still builds and deploys cleanly and
            // only shows up here. Say so loudly instead of printing zeros that
            // look like a legitimate measurement of "no rays".
            sb.append("\n  ################################################################");
            sb.append("\n  #  THIS CAPTURE IS INVALID - THE PROFILED MARCH NEVER RAN.        #");
            sb.append("\n  #  Every value below is a zeroed buffer, not a measurement.       #");
            sb.append("\n  #  Look above for 'Profiled march compile FAILED' and the GLSL   #");
            sb.append("\n  #  error lines. The shader only compiles in-game, so a shader     #");
            sb.append("\n  #  error passes 'gradle build' and still deploys.                #");
            sb.append("\n  ################################################################");
            if (profileCompileError != null) {
                sb.append("\n  compile error: ").append(profileCompileError);
            }
        } else if (profileCompileError == null && pRays != expected) {
            sb.append("\n  NOTE: rays != screen area. Either the dispatch covered a partial")
              .append("\n        frame, or a shader pack replaced the default march.");
        }
        sb.append("\n  warps       = ").append(pWarps);
        sb.append("\n  stepsTotal  = ").append(pSteps)
          .append("  (mean ").append(String.format("%.2f", histAvg(pSteps, pRays))).append("/ray)");
        sb.append("\n  stepsBlock  = ").append(pBlock)
          .append("  (").append(String.format("%.1f", histPct(pBlock, pSteps))).append("% of steps, ")
          .append(String.format("%.2f", histAvg(pBlock, pRays))).append("/ray)");
        sb.append("\n  stepsAir    = ").append(pAir)
          .append("  (").append(String.format("%.1f", histPct(pAir, pSteps))).append("%)");
        sb.append("\n  hits=").append(pHits).append("  misses=").append(pMisses)
          .append("  (mean steps/hit ").append(String.format("%.2f", histAvg(pStepsHit, pHits)))
          .append(", mean steps/miss ").append(String.format("%.2f", histAvg(pStepsMiss, pMisses))).append(')');
        sb.append("\n  divergence dead-work = ").append(pExtra).append(" of ").append(laneIters)
          .append(" lane-iters (").append(String.format("%.1f", histPct(pExtra, laneIters))).append("%)");
        sb.append("\n  waterRays   = ").append(pWaterRays)
          .append("  (").append(String.format("%.1f", histPct(pWaterRays, pRays))).append("% of rays, mean water-steps/water-ray ")
          .append(String.format("%.2f", histAvg(pWaterSteps, pWaterRays))).append(')');
        sb.append("\n  shades      = ").append(pShades)
          .append("  (").append(String.format("%.2f", histAvg(pShades, pRays))).append("/ray, ")
          .append(String.format("%.2f", histAvg(pShades, pHits))).append("/hit)");
        sb.append("\n  macro2SkyJumps = ").append(pMacro2Sky)
          .append("  macroSkyJumps = ").append(pMacroSky)
          .append("  fineWaterJumps = ").append(pFineWater)
          .append("  (macro2Sky/ray ").append(String.format("%.2f", histAvg(pMacro2Sky, pRays)))
          .append(", macroSky/ray ").append(String.format("%.2f", histAvg(pMacroSky, pRays)))
          .append(", fineWater/waterRay ").append(String.format("%.2f", histAvg(pFineWater, pWaterRays))).append(')');
        sb.append("\n  waterBlockSteps = ").append(pWaterBlock)
          .append("  (").append(String.format("%.2f", histAvg(pWaterBlock, pWaterRays))).append("/waterRay)")
          .append("  postWaterNonBlock = ")
          .append(pWaterSteps > pWaterBlock ? pWaterSteps - pWaterBlock : 0)
          .append(" (").append(String.format("%.2f", histAvg(pWaterSteps - pWaterBlock, pWaterRays))).append("/waterRay)");
        sb.append("\n  STRIDE DIAG: ascendRays = ").append(pAscent)
          .append("  canceledStrides = ").append(pCanceled)
          .append("  (canceledStrides should be ~0; a large value means a tier")
          .append("\n                 stride was suppressed and the ray fell back")
          .append(" to 1-block steps.)");
        sb.append("\n  nonFiniteRays = ").append(pNonFinite)
          .append("  (rays that ended the march on a NaN/Inf t; must be 0.")
          .append(" Nonzero = jitter/FPS-cliff rays.)");

        // ---- per-skip-tier effectiveness ------------------------------------
        String[] tierNames = {"macro256", "macro64", "fine16", "fineWater",
                              "chunkEmpty*", "water*", "submask"};
        long tierFireTotal = 0;
        double tierSavedBlocksTotal = 0.0;
        sb.append("\n  ===== PER-SKIP-TIER (attempts / fires / savings) =====");
        sb.append("\n  tier        attempts      fires   fire%      skipBlk   netIters   avgLen");
        for (int i = 0; i < 7; i++) {
            long att = tierAttempts[i];
            long fir = tierFires[i];
            double skipBlocks = tierSavedX16[i] / 16.0;
            // A jump of d blocks replaces d one-block iterations with one, so the
            // net iteration saving is sum(d) - fires.
            long netIters = (long) Math.floor(skipBlocks) - fir;
            double avgLen = fir == 0 ? 0.0 : skipBlocks / fir;
            tierFireTotal += fir;
            tierSavedBlocksTotal += skipBlocks;
            sb.append(String.format("%n    %-11s %10d %10d %6.1f%% %12.0f %11d %8.2f",
                    tierNames[i], att, fir, histPct(fir, att), skipBlocks, netIters, avgLen));
        }
        sb.append("\n  total jumps = ").append(tierFireTotal)
          .append("   skipped blocks = ").append(String.format("%.0f", tierSavedBlocksTotal))
          .append("   net iterations avoided = ")
          .append((long) Math.floor(tierSavedBlocksTotal) - tierFireTotal);
        sb.append("\n  NOTE: attempts = eligibility test TRUE, fires = jump taken.");
        sb.append("\n        netIters = skipBlk - fires (a d-block jump replaces d 1-block steps).");
        sb.append("\n        A tier with high attempts but low fires is being clamped/cancelled;");
        sb.append("\n        a tier with low fires/ray is not paying for its per-iteration cost.");
        sb.append("\n        * chunkEmpty and water were removed from voxel.comp (net loss:");
        sb.append("\n          near-zero fires, ~0 iterations saved). Their rows are always 0.");

        // ---- spin forensics -------------------------------------------------
        long reasonSum = xHit + xMaxDist + xYBound + xBudget + xNonFin;
        sb.append("\n  ===== SPIN FORENSICS =====");
        sb.append("\n  ROOT CAUSE (fixed): jump t-nudges were a fixed +1e-4, which stops");
        sb.append("\n  advancing t in float32 once t >= 2048 (ulp 2.44e-4). u_FogFar = rd*16,");
        sb.append("\n  so t=2048 is exactly rd=128. Past it every stride guard (a strict");
        sb.append("\n  'tJump > t') rejected the tier the ray had just used, the ray fell");
        sb.append("\n  back to 1-block stepping, burned maxSteps, and reported a MISS.");
        sb.append("\n  exit=budget should now be ~0 and ineffectiveNudges must be 0.");
        sb.append("\n  exit reasons (sum ").append(reasonSum).append(" vs rays ").append(pRays)
          .append(reasonSum == pRays ? ", OK" : ", MISMATCH!").append("):");
        sb.append("\n    hit       = ").append(xHit)
          .append("  (").append(String.format("%.2f", histPct(xHit, pRays))).append("%)");
        sb.append("\n    maxDist   = ").append(xMaxDist)
          .append("  (").append(String.format("%.2f", histPct(xMaxDist, pRays))).append("%) <- healthy long rays");
        sb.append("\n    yBound    = ").append(xYBound)
          .append("  (").append(String.format("%.2f", histPct(xYBound, pRays))).append("%)");
        sb.append("\n    BUDGET    = ").append(xBudget)
          .append("  (").append(String.format("%.2f", histPct(xBudget, pRays))).append("%) <- SPIN, stalled");
        sb.append("\n    nonFinite = ").append(xNonFin);
        sb.append("\n  STALLED STRIDES: stallRays = ").append(stallRays)
          .append("  stallIters = ").append(stallIters)
          .append("  (t advanced < 0.5 on those iterations)");
        if (xBudget > 0) {
            sb.append("\n  spin population (").append(xBudget).append(" rays):");
            sb.append("\n    mean steps   = ").append(String.format("%.1f", histAvg(spSteps, xBudget)));
            sb.append("\n    mean budget  = ").append(String.format("%.1f", histAvg(spMaxStepsSum, xBudget)));
            sb.append("\n    mean final t = ").append(String.format("%.2f", spTSum / 16.0 / xBudget))
              .append("  of mean maxDist ").append(String.format("%.2f", spMaxTSum / 16.0 / xBudget))
              .append("  (=> reached ")
              .append(String.format("%.1f", 100.0 * (spTSum / 16.0) / Math.max(spMaxTSum / 16.0, 1.0)))
              .append("% of the distance they were allowed)");
            sb.append("\n    descend=").append(spDescend)
              .append("  ascend=").append(spAscend)
              .append("  flat=").append(spFlat);
            sb.append("\n    outOfRegion=").append(spOutRegion)
              .append("  emptySlot=").append(spEmptySlot)
              .append("  hmMissing=").append(spHmMissing);
            sb.append("\n    canceledStrides=").append(spCanceled)
              .append("  stallIters=").append(spStallIters)
              .append("  thinAirRays=").append(spThin);
            sb.append("\n    ineffectiveNudges=").append(nudgeIneffective)
              .append("  (must be 0; a jump nudge that failed to advance t)");
            sb.append("\n    gave up at t/maxDist (8 buckets):");
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%n      %3d%%-%3d%%  %10d  %s",
                    i * 12, (i + 1) * 12, spTbin[i], histBar(spTbin[i], xBudget)));
            }
            long spinTailShare = 0;
            for (int i = 6; i < 8; i++) spinTailShare += spTbin[i];
            sb.append("\n    NOTE: bins 6-7 (>=75% of maxDist) = ").append(spinTailShare)
              .append(" rays that travelled nearly the full distance and still ran out of budget.");
        } else {
            sb.append("\n  no spin rays: every ray exited on a legitimate condition.");
        }
        if (pWarps > 0) {
            sb.append("\n  mean lane-iters/warp  = ")
              .append(String.format("%.2f", histAvg(pSteps + pExtra, pWarps)))
              .append("  (mean warp max-steps ").append(String.format("%.2f", histAvg(pSteps + pExtra, pRays)))
              .append(')');
        }
        sb.append("\n  histogram (steps per ray):");
        for (int i = 0; i < 11; i++) {
            sb.append(String.format("%n    %-9s %10d  %s", labels[i], hist[i], histBar(hist[i], maxHist)));
        }
        if (pSteps == 0) {
            sb.append("\n  !!! pSteps=0 — a shader pack likely overrides voxelr_trace/voxelr_main;");
            sb.append("\n      profiling then only measures the pack's own march. Use the default pack.");
        }
        VoxelRMod.LOGGER.info(sb.toString());
    }

    /**
     * One-shot F4 companion: run the Java-side data-node occupancy estimator that
     * asks whether an implicit 3D hierarchy (shallow SVO) would cut DDA steps on
     * the live world, and by how much. Independent of the GPU march above, so it
     * is a pure data-side prediction rather than a second measurement.
     */
    private void logSvoEstimate(Camera cam) {
        try {
            float fogBlocks = VoxelRConfig.get().renderDistance * 16.0f;
            java.nio.ByteBuffer tint = atlasUVBuffer != null ? atlasUVBuffer.getTintData() : null;
            String report = net.balancinglight.voxelr.core.world.SvoBenefitEstimator.analyze(
                    world.getGrid(), columnHeightMap,
                    spatialOriginCx, spatialOriginCz, spatialIndexSizeX, spatialIndexSizeZ,
                    cam.position().x, cam.position().y, cam.position().z,
                    cachedInvDirVp, fogBlocks, tint);
            VoxelRMod.LOGGER.info(report);
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR] SVO estimator failed: {}", t.toString());
        }
    }

    // ---- Phase 2 shader packs --------------------------------------------------

    /** Apply a shader pack ("", blank or "default" → core march). Must run on the
     *  render thread. On failure the previous program stays active and
     *  {@link #getLastPackError()} carries the GL info log. */
    public boolean applyPack(String packName) {
        lastPackError = null;
        if (packName == null || packName.isBlank() || "default".equalsIgnoreCase(packName)) {
            if (packProgram != null) {
                packProgram.destroy();
                packProgram = null;
            }
            destroyPasses();
            activePack = null;
            return true;
        }
        net.balancinglight.voxelr.core.render.shader.pack.ShaderPack pack =
            net.balancinglight.voxelr.core.render.shader.pack.ShaderPackManager.load(packName);
        if (pack == null) {
            lastPackError = "Pack not found: " + packName;
            VoxelRMod.LOGGER.warn("[VoxelR] {}", lastPackError);
            return false;
        }
        ShaderProgram p = null;
        try {
            String core = withPaletteDefine(
                ShaderProgram.readResource("voxelr:shaders/program/voxel.comp"));
            String source = pack.assemble(core);
            p = new ShaderProgram("voxel_pack_" + pack.name());
            p.linkComputeSource(source);
            p.use();
            p.setUniform1i("u_Atlas", 0);
            p.setUniform1i("buf_skyLight", 1);
            p.setUniform1i("buf_blockLight", 2);
            p.setUniform1i("buf_lightInfo", 3);
            p.setUniform1i("buf_Materials", BlockMaterialTable.TEXTURE_UNIT);
            if (p.getUniformLocation("playerProxy") >= 0) {
                p.setUniform1i("playerProxy", 12);
            }
            // Multi-pass: build every enabled pass program on top of the same
            // core prelude. Each pass owns its resolution-scaled color/hit/depth
            // images and is dispatched by the host; the pack reads pass outputs
            // through sampler uniforms u_PassColor_<id> / u_PassHit_<id> bound to
            // fixed texture units below. Zero declared passes → nothing happens.
            List<ComputePass> newPasses = buildPasses(pack, core);
            // buildPasses() leaves no program active — re-bind the main program
            // or the per-pass sampler uniforms below silently fail (GL ignores
            // glUniform1i with no active program) and stay at unit 0 = the atlas.
            p.use();
            if (!newPasses.isEmpty()) {
                for (int i = 0; i < newPasses.size(); i++) {
                    String id = newPasses.get(i).entry.id;
                    p.setUniform1i("u_PassColor_" + id, passColorUnit(i));
                    p.setUniform1i("u_PassHit_" + id, passHitUnit(i));
                }
            }
            p.stop();
            destroyPasses();
            if (packProgram != null) packProgram.destroy();
            packProgram = p;
            activePasses.addAll(newPasses);
            activePack = pack;
            VoxelRMod.LOGGER.info("[VoxelR] Pack '{}' applied (api={}, overrides={}, features={}, passes={})",
                pack.name(), pack.api(), pack.overrides(), pack.features(), newPasses.size());
            return true;
        } catch (Exception e) {
            if (p != null) p.destroy();
            lastPackError = e.getMessage();
            VoxelRMod.LOGGER.error("[VoxelR] Pack '{}' FAILED to compile: {}", packName, e.getMessage());
            return false;
        }
    }

    // ---- Multi-pass (pack-declared "passes") ---------------------------------
    // Texture units reserved for reading pass outputs. In use elsewhere: 0 atlas,
    // 1-3 light data, 8 player skin, 11 cape, 12 player-proxy buffer, 15
    // occupancy. Free: 4-7, 9-10, 13-14. Passes use pairs (4,5),(6,7),(9,10);
    // the post-main body copy uses 13 (color) and 14 (depth).
    private static final int MAIN_COLOR_UNIT = 13;
    private static final int MAIN_DEPTH_UNIT = 14;
    /** Reserved for a pass's OWN self-feedback sampler (see PassEntry.selfFeedback).
     *  Only ever one pass at a time is dispatching, so a single shared unit is fine —
     *  it's rebound to whichever pass's own texture right before that pass's dispatch.
     *  Unit 15 also hosts the fallback fragment shader's occupancy texel-buffer, but
     *  that shader re-binds its buffers via bindBufferTextures() each frame it runs, so
     *  a pass briefly reusing the unit is harmless. */
    private static final int SELF_FEEDBACK_UNIT = 15;

    private static int passColorUnit(int index) {
        if (index == 0) return 4;
        if (index == 1) return 6;
        return 9;
    }

    private static int passHitUnit(int index) { return passColorUnit(index) + 1; }

    /** Compile every enabled pass program for a pack (pre first, then post, each
     *  keeping manifest order). Programs only — the textures are allocated lazily
     *  on the render thread by {@link #ensurePassTextures()} so a pack that is
     *  applied but never rendered costs nothing extra. */
    private List<ComputePass> buildPasses(
            net.balancinglight.voxelr.core.render.shader.pack.ShaderPack pack, String core) {
        java.util.List<net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.PassEntry> enabled = new ArrayList<>();
        for (net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.PassEntry pe : pack.passes()) {
            if (pe.enabled) enabled.add(pe);
        }
        if (enabled.isEmpty()) return List.of();
        if (enabled.size() > net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.MAX_PASSES) {
            throw new IllegalArgumentException("Pack declares " + enabled.size()
                + " enabled passes; the host supports at most "
                + net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.MAX_PASSES);
        }
        java.util.List<net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.PassEntry> ordered = new ArrayList<>();
        for (var pe : enabled) if (!pe.post()) ordered.add(pe);
        for (var pe : enabled) if (pe.post()) ordered.add(pe);

        List<ComputePass> result = new ArrayList<>();
        try {
            for (int i = 0; i < ordered.size(); i++) {
                var pe = ordered.get(i);
                String passSource = pack.assemblePass(core, pe);
                ShaderProgram prog = new ShaderProgram("voxel_pack_" + pack.name() + "_pass_" + pe.id);
                prog.linkComputeSource(passSource);
                prog.use();
                prog.setUniform1i("u_Atlas", 0);
                prog.setUniform1i("buf_skyLight", 1);
                prog.setUniform1i("buf_blockLight", 2);
                prog.setUniform1i("buf_lightInfo", 3);
                prog.setUniform1i("buf_Materials", BlockMaterialTable.TEXTURE_UNIT);
                if (prog.getUniformLocation("playerProxy") >= 0) {
                    prog.setUniform1i("playerProxy", 12);
                }
                for (int j = 0; j < i; j++) {
                    String id = ordered.get(j).id;
                    prog.setUniform1i("u_PassColor_" + id, passColorUnit(j));
                    prog.setUniform1i("u_PassHit_" + id, passHitUnit(j));
                }
                if (pe.post()) {
                    prog.setUniform1i("u_MainColor", MAIN_COLOR_UNIT);
                    prog.setUniform1i("u_MainDepth", MAIN_DEPTH_UNIT);
                }
                if (pe.selfFeedback) {
                    prog.setUniform1i("u_PassSelf", SELF_FEEDBACK_UNIT);
                }
                prog.stop();
                result.add(new ComputePass(pe, prog));
                VoxelRMod.LOGGER.info("[VoxelR]   pass '{}' ({} res={}) linked",
                    pe.id, pe.post() ? "post" : "pre", pe.res);
            }
            return result;
        } catch (Exception e) {
            for (ComputePass cp : result) {
                try { cp.program.destroy(); } catch (Exception ignore) { }
            }
            throw e;
        }
    }

    private void destroyPasses() {
        for (ComputePass cp : activePasses) {
            if (cp.program != null) {
                try { cp.program.destroy(); } catch (Exception ignore) { }
            }
            destroyPassTextures(cp);
        }
        activePasses.clear();
        destroyMainBodyTextures();
    }

    private static void destroyPassTextures(ComputePass cp) {
        if (cp.colorTex > 0) { glDeleteTextures(cp.colorTex); cp.colorTex = 0; }
        if (cp.hitTex > 0) { glDeleteTextures(cp.hitTex); cp.hitTex = 0; }
        if (cp.depthTex > 0) { glDeleteTextures(cp.depthTex); cp.depthTex = 0; }
        if (cp.prevTex > 0) { glDeleteTextures(cp.prevTex); cp.prevTex = 0; }
        cp.width = 0;
        cp.height = 0;
    }

    private void destroyMainBodyTextures() {
        if (mainBodyColorTex > 0) { glDeleteTextures(mainBodyColorTex); mainBodyColorTex = 0; }
        if (mainBodyDepthTex > 0) { glDeleteTextures(mainBodyDepthTex); mainBodyDepthTex = 0; }
        mainBodyWidth = 0;
        mainBodyHeight = 0;
    }

    private static int createComputeTexture(int internalFormat, int w, int h) {
        int tex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, tex);
        glTexStorage2D(GL_TEXTURE_2D, 1, internalFormat, w, h);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glBindTexture(GL_TEXTURE_2D, 0);
        return tex;
    }

    /** Zero-fill a render-sized texture (RGBA16F is color-renderable) via an
     *  offscreen FBO. glTexStorage2D leaves texels undefined; the self-feedback
     *  prev-texture must start fully zeroed so the sim's first frame is
     *  NaN-free. Runs only when a pass (re)allocates its textures. */
    private static void clearTextureToZero(int tex, int w, int h) {
        int fbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
        glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
        glClear(GL_COLOR_BUFFER_BIT);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glDeleteFramebuffers(fbo);
    }

    private void ensurePassTextures() {
        if (activePasses.isEmpty()) return;
        // Size pass textures to the RENDER resolution (the compute/interop
        // resolution), NOT the window: under DLSS the window is native but the
        // march — and therefore the upscaler's input — is internal-res, so a
        // pass must match the march it composites with. Identical when DLSS is
        // off (render res == window), so the normal path is byte-for-byte the
        // same. Fall back to the window only before the first compute alloc.
        int w = computeTexWidth;
        int h = computeTexHeight;
        if (w <= 0 || h <= 0) {
            var mc = Minecraft.getInstance();
            w = mc.getWindow().getWidth();
            h = mc.getWindow().getHeight();
        }
        if (w <= 0 || h <= 0) return;
        for (ComputePass cp : activePasses) {
            int pw = Math.max(1, (int) Math.floor(w * cp.entry.res));
            int ph = Math.max(1, (int) Math.floor(h * cp.entry.res));
            if (cp.colorTex > 0 && cp.width == pw && cp.height == ph) continue;
            destroyPassTextures(cp);
            cp.width = pw;
            cp.height = ph;
            cp.colorTex = createComputeTexture(GL_RGBA16F, pw, ph);
            cp.hitTex = createComputeTexture(GL_RGBA32F, pw, ph);
            cp.depthTex = createComputeTexture(GL_R32F, pw, ph);
            if (cp.entry.selfFeedback) {
                cp.prevTex = createComputeTexture(GL_RGBA16F, pw, ph);
                // glTexStorage2D leaves contents undefined; zero it once so the
                // sim's first read sees a fresh, NaN-free state (its a=0 flag
                // then forces dt=0 on the very first frame, which is correct).
                clearTextureToZero(cp.prevTex, pw, ph);
            }
        }
        ensureMainBodyTextures(w, h);
    }

    /** Full-res copy of the main march output, sampled by post passes. Allocated
     *  only when a post pass is active; freed otherwise. */
    private void ensureMainBodyTextures(int w, int h) {
        if (!hasPostPass()) {
            destroyMainBodyTextures();
            return;
        }
        if (w <= 0 || h <= 0) return;
        if (mainBodyColorTex > 0 && mainBodyDepthTex > 0
                && mainBodyWidth == w && mainBodyHeight == h) return;
        destroyMainBodyTextures();
        mainBodyColorTex = createComputeTexture(GL_RGBA8, w, h);
        mainBodyDepthTex = createComputeTexture(GL_R32F, w, h);
        mainBodyWidth = w;
        mainBodyHeight = h;
    }

    private boolean hasPostPass() { return lastPostPass() != null; }

    private ComputePass lastPostPass() {
        ComputePass last = null;
        for (ComputePass cp : activePasses) if (cp.entry.post()) last = cp;
        return last;
    }

    /** Passes with an index below the first post pass — i.e. everything that
     *  already ran before the main march this frame. */
    private int prePassCount() {
        for (int i = 0; i < activePasses.size(); i++) {
            if (activePasses.get(i).entry.post()) return i;
        }
        return activePasses.size();
    }

    private void copyMainBody() {
        if (!hasPostPass() || mainBodyColorTex <= 0 || mainBodyDepthTex <= 0) return;
        glCopyImageSubData(computeColorTex, GL_TEXTURE_2D, 0, 0, 0, 0,
            mainBodyColorTex, GL_TEXTURE_2D, 0, 0, 0, 0, computeTexWidth, computeTexHeight, 1);
        glCopyImageSubData(computeDepthTex, GL_TEXTURE_2D, 0, 0, 0, 0,
            mainBodyDepthTex, GL_TEXTURE_2D, 0, 0, 0, 0, computeTexWidth, computeTexHeight, 1);
    }

    /**
     * Fold the pack's final display image (the last post pass, i.e. exactly what
     * {@link #blitComputeToMain} would present) into the DLSS interop color and
     * depth textures, so post-pass effects (volumetrics, haze, bloom, ...) are
     * part of what the upscaler sees instead of being dropped. Post passes write
     * GL-only textures that NGX cannot read; this is the bridge. It is generic:
     * any pack whose display comes from a post pass benefits, no pack-specific
     * code. No-op unless a post pass is active, so the single-pass path (and the
     * pack-less core) is untouched. Color is a format-converting blit
     * (RGBA16F pass output -> RGBA8 interop); the interop depth is left as the
     * main march's depth, which the composite is built over.
     */
    private void feedDisplayToInterop() {
        ComputePass src = lastPostPass();
        if (src == null || src.colorTex <= 0 || src.depthTex <= 0) return;
        int w = computeTexWidth, h = computeTexHeight;
        if (w <= 0 || h <= 0 || computeColorTex <= 0 || blitShader == null) return;

        // --- color: RGBA16F -> RGBA8 via the blit shader (glCopyImageSubData
        // cannot convert formats). Render a fullscreen quad into an FBO attached
        // to the interop color image.
        if (interopBlitFbo == 0) interopBlitFbo = glGenFramebuffers();
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, interopBlitFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, computeColorTex, 0);
        glViewport(0, 0, w, h);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, src.colorTex);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, src.depthTex);
        glActiveTexture(GL_TEXTURE0);

        blitShader.use();
        blitShader.setUniform1i("u_ColorTex", 0);
        blitShader.setUniform1i("u_DepthTex", 1);
        blitShader.setUniform1f("u_Sharpen", 0.0f);
        blitShader.setUniform1i("u_DebugMode", 0);
        glBindVertexArray(rayMarchVao);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glBindVertexArray(0);
        blitShader.stop();
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);

        // --- depth: leave computeDepthTex as the main march's depth. Post passes
        // write into their OWN depth images and never touch the interop depth,
        // and a pack's composite is not required to re-emit depth, so copying the
        // pass output could clobber the upscaler's depth with undefined data. The
        // march depth already matches the geometry the composite is built over,
        // so DLSS reprojects/occludes correctly. Nothing to do here.
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);

        // Restore the drawOpaquePass state the present/blit paths expect.
        glViewport(0, 0, Math.max(1, mainTargetWidth), Math.max(1, mainTargetHeight));
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        glBlendEquation(GL_FUNC_ADD);
    }

    /** Gather the nearest emissive blocks around the camera and upload them for
     *  this frame's dispatches. Data only — the core never lights anything from
     *  this list; packs query it through {@code voxelr_lightSource()}. */
    private void updateLightSources(Camera cam) {
        if (lightSourceBuf < 0 || lightSourceUpload == null) {
            lightSourceCount = 0;
            return;
        }
        var pos = cam.position();
        List<LightSourceStore.Source> sources = world.getLightSourceStore().nearest(
            (float) pos.x, (float) pos.y, (float) pos.z,
            64.0f, MAX_LIGHT_SOURCES);
        lightSourceCount = sources.size();
        if (lightSourceCount == 0) return;

        lightSourceUpload.clear();
        for (int i = 0; i < lightSourceCount; i++) {
            LightSourceStore.Source s = sources.get(i);
            lightSourceUpload.put(s.x).put(s.y).put(s.z).put(s.radius);
            lightSourceUpload.put(s.r).put(s.g).put(s.b).put(s.intensity);
        }
        lightSourceUpload.flip();
        glBindBuffer(GL_COPY_WRITE_BUFFER, lightSourceBuf);
        glBufferSubData(GL_COPY_WRITE_BUFFER, 0, lightSourceUpload);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
    }

    /** Bind every SSBO/texture the compute shaders share: shape data, spatial
     *  index, atlas + tints, height-map tail, the player-proxy buffer texture
     *  and the light data. The main march and every pass all trace the same
     *  world, so they bind the same scene. */
    private void bindSceneForCompute() {
        blockShapeData.bindOffsets(7);
        blockShapeData.bindShape(8);
        blockShapeData.bindEmissionTexture();
        ssboManager.bindForRender();
        if (spatialIndexSsbo >= 0 && GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, spatialIndexSsbo);
        }
        atlasUVBuffer.bind();
        atlasUVBuffer.bindTintSsbo();
        // chunkColorSsbo is bound to binding 6 in initialize()
        // occupancySsbo is bound to binding 9 in initialize()
        // Always bound: the height map lives in this buffer's tail and the
        // shader reads it every frame, profiling or not.
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 16, debugCountersSsbo);
        if (lightSourceTex > 0) {
            glActiveTexture(GL_TEXTURE0 + LIGHT_SOURCE_UNIT);
            glBindTexture(GL_TEXTURE_BUFFER, lightSourceTex);
        }
        if (playerProxyTex > 0) {
            glActiveTexture(GL_TEXTURE12);
            glBindTexture(GL_TEXTURE_BUFFER, playerProxyTex);
            glActiveTexture(GL_TEXTURE0);
        }
        bindAtlasTexture();
        world.getLightDataStore().bindForRender();
        // Per-block PBR material buffer texture (unit 6), read by voxelr_material
        // under VOXELR_PBR. A BUFFER texture shares the unit with any 2D pass
        // color bound there (separate target bindings), so re-binding is safe.
        if (materialTex > 0) {
            glActiveTexture(GL_TEXTURE0 + BlockMaterialTable.TEXTURE_UNIT);
            glBindTexture(GL_TEXTURE_BUFFER, materialTex);
            glActiveTexture(GL_TEXTURE0);
        }
    }

    /** Bind passes 0..limit-1 color/hit outputs to their fixed sampler units. */
    private void bindPassOutputTextures(int limit) {
        int n = Math.min(limit, activePasses.size());
        if (n == 0) return;
        for (int i = 0; i < n; i++) {
            ComputePass cp = activePasses.get(i);
            if (cp.colorTex <= 0) continue;
            glActiveTexture(GL_TEXTURE0 + passColorUnit(i));
            glBindTexture(GL_TEXTURE_2D, cp.colorTex);
            glActiveTexture(GL_TEXTURE0 + passHitUnit(i));
            glBindTexture(GL_TEXTURE_2D, cp.hitTex);
        }
        glActiveTexture(GL_TEXTURE0);
    }

    /** Run the enabled pre or post passes. Pre passes run before the main march
     *  and can feed it buffers; post passes run after it (sampling u_MainColor /
     *  u_MainDepth and every earlier pass). Each pass is dispatched at its own
     *  resolution into its own color/hit/depth images. */
    private void dispatchPasses(Camera cam, float[] vp, boolean post) {
        if (activePasses.isEmpty()) return;
        boolean any = false;
        for (ComputePass cp : activePasses) if (cp.entry.post() == post) { any = true; break; }
        if (!any) return;
        ensurePassTextures();
        if (playerProxySsbo > 0) {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
        }
        for (int i = 0; i < activePasses.size(); i++) {
            ComputePass cp = activePasses.get(i);
            if (cp.entry.post() != post) continue;
            if (cp.colorTex <= 0) continue;
            bindSceneForCompute();
            glBindImageTexture(2, cp.colorTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA16F);
            glBindImageTexture(3, cp.hitTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA32F);
            glBindImageTexture(4, cp.depthTex, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
            ShaderProgram prog = cp.program;
            prog.use();
            setCommonUniforms(prog, cam, vp, getTickDelta());
            if (post && mainBodyColorTex > 0) {
                glActiveTexture(GL_TEXTURE0 + MAIN_COLOR_UNIT);
                glBindTexture(GL_TEXTURE_2D, mainBodyColorTex);
                glActiveTexture(GL_TEXTURE0 + MAIN_DEPTH_UNIT);
                glBindTexture(GL_TEXTURE_2D, mainBodyDepthTex);
                glActiveTexture(GL_TEXTURE0);
            }
            bindPassOutputTextures(i);
            if (cp.entry.selfFeedback) {
                // Double-buffered previous state: the pass reads prevTex (the
                // state IT wrote last frame, copied out after that dispatch)
                // via u_PassSelf, and writes this frame's sim output into
                // colorTex. Sampling colorTex (its own concurrent write target)
                // in the same dispatch is undefined in GL and corrupted the
                // state into vanishing; prevTex isolates writes from reads.
                glActiveTexture(GL_TEXTURE0 + SELF_FEEDBACK_UNIT);
                glBindTexture(GL_TEXTURE_2D, cp.prevTex);
                glActiveTexture(GL_TEXTURE0);
            }
            beginPhase(2);
            glDispatchCompute((cp.width + 7) / 8, (cp.height + 7) / 8, 1);
            endPhase(2);
            glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
            if (cp.entry.selfFeedback) {
                // Make colorTex's fresh sim output THIS pass's next-frame state.
                glCopyImageSubData(cp.colorTex, GL_TEXTURE_2D, 0, 0, 0, 0,
                    cp.prevTex, GL_TEXTURE_2D, 0, 0, 0, 0, cp.width, cp.height, 1);
                glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);
            }
            prog.stop();
            atlasUVBuffer.unbindAtlasTexture();
        }
    }

    /** P-key cycle: default → first pack → … → last pack → default. Returns the
     *  newly attempted pack name ("" = core default). */
    public String cyclePack() {
        List<net.balancinglight.voxelr.core.render.shader.pack.ShaderPack> packs =
            net.balancinglight.voxelr.core.render.shader.pack.ShaderPackManager.scan();
        if (packs.isEmpty()) {
            applyPack("");
            return "";
        }
        // State machine: -1 = "(default)", 0..n-1 = the discovered packs.
        int state = -1;
        if (activePack != null) {
            for (int i = 0; i < packs.size(); i++) {
                if (packs.get(i).name().equals(activePack.name())) { state = i; break; }
            }
        }
        int next = (state + 1) % (packs.size() + 1);
        if (next == packs.size()) {           // wrapped to "(default)"
            applyPack("");
            return "";
        }
        String target = packs.get(next).name();
        applyPack(target);
        return target;
    }

    /** Names a renderer user can cycle to; "" is the core default. */
    public List<String> listPacks() {
        return net.balancinglight.voxelr.core.render.shader.pack.ShaderPackManager.scan()
            .stream().map(p -> p.name()).toList();
    }

    public String getActivePackName() { return activePack != null ? activePack.name() : ""; }
    public String getLastPackError()  { return lastPackError; }

    /** Queue a variant for the loading screen; true if real work is pending. */
    public boolean queueVariantCompile(boolean rt, boolean post) {
        int r = rt ? 1 : 0;
        int p = post ? 1 : 0;
        if (computeVariants[r][p] != null) return false;  // already built — instant toggle
        compileVariantRt = r;
        compileVariantPost = p;
        return true;
    }

    /**
     * Compile the queued variant on the render thread (called by the compile
     * screen). Returns true when no work remains (compiled or failed).
     */
    public boolean compileQueuedVariant() {
        if (compileVariantRt < 0) return true;
        int r = compileVariantRt;
        int p = compileVariantPost;
        compileVariantRt = -1;
        compileVariantPost = -1;
        if (computeVariants[r][p] != null) return true;
        try {
            computeVariants[r][p] = buildComputeVariant(r, p);
        } catch (Exception e) {
            VoxelRMod.LOGGER.error("[VoxelR] Variant rt={} post={} compile FAILED: {}", r, p, e.getMessage());
            computeVariants[r][p] = null;
        }
        return true;
    }

    /** The march variant matching the current config; lazy-compiles as last resort. */
    private ShaderProgram activeComputeVariant() {
        if (activePack != null && packProgram != null) return packProgram;
        int r = 1;
        int p = 1;
        ShaderProgram v = computeVariants[r][p];
        if (v == null) {
            VoxelRMod.LOGGER.warn("[VoxelR] Variant rt={} post={} missing, compiling synchronously…", r, p);
            try {
                v = buildComputeVariant(r, p);
                computeVariants[r][p] = v;
            } catch (Exception e) {
                VoxelRMod.LOGGER.error("[VoxelR] Variant compile failed: {}", e.getMessage());
                v = computeVariants[1][1];
            }
        }
        return v;
    }

    private void dispatchCompute(Camera cam, float[] vp) {
        ensureComputeTextures();
        if (computeColorTex <= 0 || computeDepthTex <= 0) return;

        int w = computeTexWidth;
        int h = computeTexHeight;

        bindSceneForCompute();

        // Bind output images for compute shader
        glBindImageTexture(0, computeColorTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
        glBindImageTexture(1, computeDepthTex, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
        // Binding 2 (motion vectors) is only bound on the DLSS path; the shader
        // guards its store with u_WriteMotion so the legacy path never touches it.
        if (computeMvTex > 0) {
            glBindImageTexture(2, computeMvTex, 0, false, 0, GL_WRITE_ONLY, GL_RG16F);
        }
        // Bindings 3-6 (Ray Reconstruction G-buffer) are only bound when RR is
        // active; the shader guards the stores with u_WriteGBuffer. NVIDIA reports
        // GL_MAX_IMAGE_UNITS = 8, so image bindings must stay in 0-7.
        if (computeDiffuseTex > 0) {
            glBindImageTexture(3, computeDiffuseTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
            glBindImageTexture(4, computeSpecularTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
            glBindImageTexture(5, computeNormalRoughTex, 0, false, 0, GL_WRITE_ONLY, GL_RGBA16F);
            glBindImageTexture(6, computeLinearDepthTex, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
        }

        ShaderProgram activeCompute = activeComputeVariant();
        // One-shot F4 capture: swap in the profiled march for this single
        // dispatch, zeroing the histogram head first. Active packs are bypassed
        // (the profiled program is the core default march — that is what FPS
        // tests measure), logged below if the user cares.
        boolean captureHistogram = VoxelRConfig.get().devtools && profileHistogramArmed;
        profileHistogramArmed = false;
        if (captureHistogram) {
            ShaderProgram prof = profileMarchProgram();
            if (prof != null) {
                if (activePack != null) {
                    VoxelRMod.LOGGER.info("[VoxelR] Histogram: pack '{}' active — profiling the CORE default march this frame.", activePack.name());
                }
                activeCompute = prof;
                zeroProfileCounters();
            }
        }
        activeCompute.use();
        setCommonUniforms(activeCompute, cam, vp, getTickDelta());
        // Store this frame's VP as the basis for next frame's motion vectors.
        if (vp != null && vp.length >= 16) {
            System.arraycopy(vp, 0, prevFrameVp, 0, 16);
        }

        // Multi-pass: pre passes ran before the march; their outputs are sampled
        // via the fixed unit slots (u_PassColor_<id> / u_PassHit_<id>).
        ensurePassTextures();
        bindPassOutputTextures(prePassCount());

        // Player-proxy API (opt-in): bake + upload the live animated model ONLY
        // when the active program actually uses the player API (its uniforms
        // are linked in-use). Packs that never call it leave every reference
        // inactive, so this whole branch is skipped — zero per-frame cost.
        if (activeCompute.getUniformLocation("u_PlayerBoxCount") >= 0) {
            if (!playerBakeArmed && ssboManager.getAllocatedNodeCount() >= PLAYER_BAKE_ARM_NODES) {
                playerBakeArmed = true;
            }
            if (playerBakeArmed) {
                refreshPlayerSkin();
                uploadPlayerBoxes(getTickDelta());
                uploadPlayerCubes();
                bindPlayerProxyTextures(activeCompute);
            }
        }

        // Make the player-proxy upload visible to the buffer texture fetch.
        if (playerProxySsbo > 0) {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
        }

        // Dispatch 8x8 workgroups
        beginPhase(2); // ray march
        glDispatchCompute((w + 7) / 8, (h + 7) / 8, 1);
        endPhase(2);

        // Memory barrier: ensure compute writes are visible to subsequent texture reads
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);

        // One-shot F4: make the histogram SSBO atomics visible, then read + log.
        if (captureHistogram) {
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            logProfileHistogram();
            logSvoEstimate(cam);
        }

        activeCompute.stop();
        atlasUVBuffer.unbindAtlasTexture();
    }

    private void blitComputeToMain(Camera cam, float[] vp, int mainFbo) {
        if (computeColorTex <= 0 || computeDepthTex <= 0 || blitShader == null) return;

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);

        // Display source: the last enabled post pass when any exists, otherwise
        // the march output itself. A post pass is the final image; its output is
        // already blurred/upsampled on screen, so the blit is 1:1 from it.
        ComputePass displaySource = lastPostPass();
        if (displaySource != null && displaySource.colorTex > 0
                && displaySource.depthTex > 0) {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, displaySource.colorTex);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, displaySource.depthTex);
        } else {
            // Bind compute output textures
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, computeColorTex);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, computeDepthTex);
        }
        glActiveTexture(GL_TEXTURE0);

        blitShader.use();
        blitShader.setUniform1i("u_ColorTex", 0);
        blitShader.setUniform1i("u_DepthTex", 1);
        blitShader.setUniform1f("u_Sharpen", 0.0f);
        blitShader.setUniform1i("u_DebugMode", 0);

        // Match the fragment-path blend: alpha-0 sky pixels let the vanilla sky
        // (drawn earlier into the main target) show through.
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        glBlendEquation(GL_FUNC_ADD);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);

        glBindVertexArray(rayMarchVao);
        beginPhase(3); // blit
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        endPhase(3);
        glBindVertexArray(0);

        blitShader.stop();

        // Leave GL state exactly as the fragment path does, so any later draw
        // that skips re-applying its pipeline (cached RenderPipeline state)
        // still sees LEQUAL instead of the blit's GL_ALWAYS.
        glDepthFunc(GL_LEQUAL);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);
    }

    /** True when the Vulkan ray-query compute is the visible renderer. */
    private boolean hasRtRenderer() {
        return "vulkan".equals(VoxelRConfig.get().rtApi)
            && interopTest != null && rtScene != null;
    }

    /** True when the GL DDA march is the active render path (F12 -> GL capture). */
    public boolean isDdaMarchActive() {
        return initialized && !hasRtRenderer();
    }

    private void drawCompute(Camera cam, float[] vp, int mainFbo) {
        // Pure RT rendering: rtApi=vulkan means the Vulkan ray-query compute
        // IS the renderer. It traces every ray on the RT cores (skipping empty
        // air), resolves the first non-air block, fetches the block id from the
        // per-section block buffer, shades it with the atlas-derived color LUT
        // and writes the finished frame into the imported interop image — all
        // in one Vulkan dispatch, no GL<->Vulkan per-frame data handoff beyond
        // that shared image. So here we only present it fullscreen.
        boolean rtRenderer = hasRtRenderer();
        if (rtScene != null) {
            updateRtCamera();
        }
        if (interopTest != null) interopTest.tick();
        if (rtRenderer) {
            presentRtFrame(mainFbo);
            recordInteropTiming();
            visibleNodeCount = (int) ssboManager.getAllocatedNodeCount();
            return;
        }
        // RT prepass path: the trace writes the per-pixel first-non-air
        // distance the DDA march below reads this same frame to jump empty
        // space. tick() submits and WAITS for Vulkan, so the data is fresh.
        // Multi-pass frame order: pre passes → main march → copy of the main
        // output (for post passes) → post passes → blit to the main target.
        //
        // Resolve the render targets up front (idempotent) so pass textures are
        // sized to the RENDER resolution — the internal, DLSS-fed resolution when
        // the upscaler is live — before the pre passes allocate.
        ensureComputeTextures();
        updateLightSources(cam);
        dispatchPasses(cam, vp, false);
        dispatchCompute(cam, vp);

        // DLSS: when the upscaler is live the (internal-res, interop-aliased)
        // frame is fed to DLSS and the reconstructed native-res image is
        // presented. If a pack's display comes from a post pass, that pass is run
        // and its result folded into the interop inputs first (see
        // feedDisplayToInterop) so post-pass effects are upscaled, not dropped.
        var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
        boolean dlssPath = dlss.isActive() && computeTexturesInteropOwned
                && computeMvTex > 0 && dlss.outputTexture() > 0;
        if (dlssPath) {
            int dv = dlss.debugView();
            if (dv == 1 || dv == 2 || dv == 3) {
                // Debug channel view: skip DLSS, present the raw input directly.
                presentComputeDebug(dv, mainFbo);
            } else {
                // Run the pack's post passes and hand the final display image to
                // the upscaler. Generic — only active when a post pass exists.
                if (hasPostPass()) {
                    copyMainBody();
                    dispatchPasses(cam, vp, true);
                    feedDisplayToInterop();
                }
                // Blob isolator (H): discard DLSS history every frame so the
                // output is a pure single-frame spatial upscale.
                if (dlss.resetEveryFrame()) dlss.requestReset();
                boolean ok = dlss.evaluate(VoxelRConfig.get().dlssSharpness, dlssFrameMs(),
                                           rrWorldToView, rrViewToClip);
                recordDlssTiming(dlss);
                if (ok) {
                    // dv == 4 -> reconstructed output with our sharpen disabled.
                    presentDlssOutput(mainFbo, dv == 4 ? 0.0f : VoxelRConfig.get().dlssSharpness);
                } else {
                    blitComputeToMain(cam, vp, mainFbo);
                }
            }
        } else {
            if (hasPostPass()) {
                copyMainBody();
                dispatchPasses(cam, vp, true);
            }
            blitComputeToMain(cam, vp, mainFbo);
        }
        // Keep the overlay for the debug corner mode only (the DDA result must
        // stay visible for the test); with rtApi=vulkan the RT frame above
        // already is the visible frame.
        if (interopTest != null && !"vulkan".equals(VoxelRConfig.get().rtApi)) {
            interopTest.drawOverlay();
        }
        visibleNodeCount = (int) ssboManager.getAllocatedNodeCount();
    }

    /** Present the native-resolution DLSS output as this frame's visible image. */
    private void presentDlssOutput(int mainFbo, float sharpen) {
        var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
        int outTex = dlss.outputTexture();
        int depthTex = dlss.depthTexture();
        if (outTex <= 0 || blitShader == null) {
            blitComputeToMain(null, null, mainFbo);
            return;
        }

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, outTex);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, depthTex);
        glActiveTexture(GL_TEXTURE0);

        blitShader.use();
        blitShader.setUniform1i("u_ColorTex", 0);
        blitShader.setUniform1i("u_DepthTex", 1);
        blitShader.setUniform1i("u_DebugMode", 0);
        // Sharpening on the reconstructed output (the NGX sharpness param itself
        // is deprecated/inert). Texel size is the output resolution.
        blitShader.setUniform1f("u_Sharpen", sharpen);
        blitShader.setUniform2f("u_TexelSize",
            1.0f / Math.max(1, dlss.nativeWidth()),
            1.0f / Math.max(1, dlss.nativeHeight()));

        if (net.balancinglight.voxelr.dlss.DlssSubsystem.get().debugOpaqueAlpha()) {
            // Alpha-path isolator (U): present the reconstructed frame with no
            // blend so a temporally-lagging alpha edge cannot show as a soft
            // transparent band. Compared A/B against the normal blended present.
            glDisable(GL_BLEND);
        } else {
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        }
        glBlendEquation(GL_FUNC_ADD);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);

        glBindVertexArray(rayMarchVao);
        beginPhase(3); // DLSS present
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        endPhase(3);
        glBindVertexArray(0);

        blitShader.stop();
        glDepthFunc(GL_LEQUAL);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    }

    /**
     * Present a raw compute input channel fullscreen (nearest, internal-res
     * texture upscaled to the main target) so each DLSS input can be inspected
     * in isolation:
     * <ul>
     *   <li>{@code dv == 1}: raw internal color — "is the input already soft?"</li>
     *   <li>{@code dv == 2}: motion vectors (signed: R = +x, G = +y, gray = 0)
     *       — "are MVs exactly zero on a static scene?"</li>
     *   <li>{@code dv == 3}: depth as grayscale — "is depth sane?"</li>
     * </ul>
     */
    private void presentComputeDebug(int dv, int mainFbo) {
        if (blitShader == null) return;
        int tex = computeColorTex;
        if (dv == 2) tex = computeMvTex;
        else if (dv == 3) tex = computeDepthTex;
        if (tex <= 0) return;

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, tex);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, computeDepthTex > 0 ? computeDepthTex : tex);
        glActiveTexture(GL_TEXTURE0);

        blitShader.use();
        blitShader.setUniform1i("u_ColorTex", 0);
        blitShader.setUniform1i("u_DepthTex", 1);
        blitShader.setUniform1f("u_Sharpen", 0.0f);
        blitShader.setUniform1i("u_DebugMode", dv);

        // Raw color keeps the sky alpha-blend; the MV/depth views are opaque
        // so their values show unmodified.
        if (dv == 1) {
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        } else {
            glDisable(GL_BLEND);
        }
        glBlendEquation(GL_FUNC_ADD);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);

        glBindVertexArray(rayMarchVao);
        beginPhase(3); // debug present
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        endPhase(3);
        glBindVertexArray(0);

        blitShader.stop();

        glDepthFunc(GL_LEQUAL);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    }

    /** Present the ray-traced frame (already written by the RT pass into the
     *  imported interop image) as the visible image of this frame. */
    private void presentRtFrame(int mainFbo) {
        if (interopTest == null) return;
        if (mainFbo > 0) glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
        else glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        glViewport(0, 0, Math.max(1, mainTargetWidth), Math.max(1, mainTargetHeight));
        interopTest.drawOverlay();
        // Leave the same conventions the fragment path expects.
        glDepthFunc(GL_LEQUAL);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);
    }

    /** Feed the Vulkan->GL interop timing (submit + present) to the RT profiler. */
    private void recordInteropTiming() {
        if (interopTest == null || rtScene == null) return;
        rtScene.getProfiler().recordInterop(
            interopTest.getLastSubmitNanos(), interopTest.getLastPresentNanos());
    }

    /**
     * Roll up the DLSS per-frame cost and log it about once a second. This is the
     * measurement that tells us whether the low FPS gain is the DLSS dispatch
     * itself, the {@code glFinish} stall, or the Vulkan submit/wait bubble.
     */
    private void recordDlssTiming(net.balancinglight.voxelr.dlss.DlssSubsystem dlss) {
        long[] st = dlss.consumeTimings();
        if (st == null || st[0] <= 0) return;
        dlssTimingFrames    += st[0];
        dlssTimingGlFinish  += st[1];
        dlssTimingRecord    += st[2];
        dlssTimingWait      += st[3];
        dlssTimingEval      += st[4];
        long now = System.nanoTime();
        if (dlssTimingWindowStart == 0L) { dlssTimingWindowStart = now; return; }
        if (now - dlssTimingWindowStart < 1_000_000_000L || dlssTimingFrames <= 0) return;
        double f = dlssTimingFrames;
        VoxelRMod.LOGGER.info(
            "[VoxelR][dlss] cost/frame over {} frames{}: glFinish {} ms | record {} ms | submit+wait {} ms | evaluate total {} ms",
            dlssTimingFrames,
            VoxelRConfig.get().dlssProbeMode ? " [PROBE: no DLSS dispatch]" : "",
            String.format("%.3f", dlssTimingGlFinish / 1e6 / f),
            String.format("%.3f", dlssTimingRecord / 1e6 / f),
            String.format("%.3f", dlssTimingWait / 1e6 / f),
            String.format("%.3f", dlssTimingEval / 1e6 / f));
        dlssTimingFrames = 0; dlssTimingGlFinish = 0; dlssTimingRecord = 0; dlssTimingWait = 0; dlssTimingEval = 0;
        dlssTimingWindowStart = now;
    }

    /** Real frame delta in ms (clamped) so NGX weights history for the actual fps. */
    private float dlssFrameMs() {
        long now = System.nanoTime();
        float ms = dlssLastFrameNanos == 0L ? 16.0f
            : (now - dlssLastFrameNanos) / 1_000_000.0f;
        dlssLastFrameNanos = now;
        return Math.max(1.0f, Math.min(100.0f, ms));
    }

    private RenderContext buildRenderContext(Camera cam, float[] vp, float dt) {
        return new RenderContext(
            frameIndex, visibleNodeCount,
            (int) ssboManager.getAllocatedNodeCount(),
            visibleNodeCount,
            dt,
            (float) cam.position().x,
            (float) cam.position().y,
            (float) cam.position().z
        );
    }

    public void onWorldUnload() {
        world.onWorldUnload();
        ssboManager.reset();
        columnHeightMap.clear();
        if (rtScene != null) rtScene.onWorldUnload();
        VoxelRMod.LOGGER.info("[VoxelR] World unloaded — SSBO reset.");
    }

    public void destroy() {
        if (!initialized) return;
        if (VoxelRAPI.isAvailable())
            VoxelRAPI.get().events().RENDERER_SHUTDOWN.invoker().onRendererShutdown();
        if (materialTex > 0) glDeleteTextures(materialTex);
        if (materialBuf > 0) glDeleteBuffers(materialBuf);
        if (waterIdTex > 0) glDeleteTextures(waterIdTex);
        if (waterIdBuf > 0) glDeleteBuffers(waterIdBuf);
        materialTex = 0;
        materialBuf = 0;
        waterIdTex = 0;
        waterIdBuf = 0;
        atlasUVBuffer.destroy();
        ssboManager.destroy();
        blockShapeData.destroy();
        world.getLightDataStore().destroy();
        if (voxelShader != null) voxelShader.destroy();
        if (voxelShaderNoWater != null) voxelShaderNoWater.destroy();
        if (voxelShaderFallback != null) voxelShaderFallback.destroy();
        for (int r = 0; r < 2; r++) {
            for (int p = 0; p < 2; p++) {
                if (computeVariants[r][p] != null) {
                    computeVariants[r][p].destroy();
                    computeVariants[r][p] = null;
                }
            }
        }
        if (packProgram != null) {
            packProgram.destroy();
            packProgram = null;
        }
        destroyPasses();
        activePack = null;
        if (blitShader != null) blitShader.destroy();
        if (profileMarchProgram != null) { profileMarchProgram.destroy(); profileMarchProgram = null; }
        if (computeFbo > 0) { glDeleteFramebuffers(computeFbo); computeFbo = 0; }
        if (interopBlitFbo > 0) { glDeleteFramebuffers(interopBlitFbo); interopBlitFbo = 0; }
        if (mainTargetFbo >= 0) { glDeleteFramebuffers(mainTargetFbo); mainTargetFbo = -1; }
        mainTargetColorId = -1;
        mainTargetDepthId = -1;
        mainTargetWidth = -1;
        mainTargetHeight = -1;
        if (computeColorTex > 0 && !computeTexturesInteropOwned) { glDeleteTextures(computeColorTex); }
        if (computeDepthTex > 0 && !computeTexturesInteropOwned) { glDeleteTextures(computeDepthTex); }
        if (computeMvTex > 0 && !computeTexturesInteropOwned) { glDeleteTextures(computeMvTex); }
        computeColorTex = 0;
        computeDepthTex = 0;
        computeMvTex = 0;
        computeDiffuseTex = 0;
        computeSpecularTex = 0;
        computeNormalRoughTex = 0;
        computeLinearDepthTex = 0;
        computeTexturesInteropOwned = false;
        if (debugCountersSsbo > 0) { glDeleteBuffers(debugCountersSsbo); debugCountersSsbo = -1; }
        if (lightSourceTex > 0) { glDeleteTextures(lightSourceTex); lightSourceTex = 0; }
        if (lightSourceBuf > 0) { glDeleteBuffers(lightSourceBuf); lightSourceBuf = -1; }
        if (lightSourceUpload != null) { MemoryUtil.memFree(lightSourceUpload); lightSourceUpload = null; }
        lightSourceCount = 0;
        if (playerProxySsbo > 0) { glDeleteBuffers(playerProxySsbo); playerProxySsbo = -1; }
        if (playerProxyTex > 0) { glDeleteTextures(playerProxyTex); playerProxyTex = -1; }
        if (playerMeshSsbo > 0) { glDeleteBuffers(playerMeshSsbo); playerMeshSsbo = -1; }
        if (playerMeshTex > 0) { glDeleteTextures(playerMeshTex); playerMeshTex = -1; }
        if (uploadedSkinTex > 0) { glDeleteTextures(uploadedSkinTex); uploadedSkinTex = 0; }
        if (profileQueries != null) {
            IntBuffer qbuf = MemoryUtil.memAllocInt(profileQueries.length);
            qbuf.put(profileQueries).flip();
            glDeleteQueries(qbuf);
            MemoryUtil.memFree(qbuf);
            profileQueries = null;
        }
        if (bufTexChunkColors > 0) { glDeleteTextures(bufTexChunkColors); bufTexChunkColors = 0; }
        if (rayMarchVao >= 0) { glDeleteVertexArrays(rayMarchVao); rayMarchVao = -1; }
        if (rtScene != null) { rtScene.destroy(); rtScene = null; }
        prepassTexId = 0;
        if (interopTest != null) { interopTest.destroy(); interopTest = null; }
        destroySpatialIndex();
        initialized = false;
        VoxelRMod.LOGGER.info("[VoxelR] Renderer destroyed.");
    }

    public SSBOManager     getSsboManager()        { return ssboManager; }
    public AtlasUVBuffer   getAtlasUVBuffer()      { return atlasUVBuffer; }
    public long            getFrameIndex()          { return frameIndex; }
    public int             getVisibleNodeCount()    { return visibleNodeCount; }
    public boolean         isInitialized()          { return initialized; }
    public boolean         isInitFailed()           { return initFailed; }
    public boolean         isComputePath()          { return useCompute; }

    /** Returns estimated VRAM usage by VoxelR in bytes (buffers + textures). */
    public long getVramBytes() {
        // Uses the live stride: packed nodes report the 2084 B figure, so this
        // must not be hardcoded to the raw 8192 B size.
        long ssboDataVram = ssboManager.getCapacityNodes() * ssboManager.slotBytes();
        long ssboMetaVram = ssboManager.getCapacityNodes() * 4L * 4L;
        long chunkColorVram = ssboManager.getCapacityNodes() * 4L * 4L;
        long occupancyVram = ssboManager.getCapacityNodes() * 2L * 4L;
        long spatialVram = (long) spatialIndexSizeX * spatialIndexSizeZ * spatialIndexSizeY * 4L;
        long lightVram = world.getLightDataStore().getCapacity() * LightDataStore.LIGHT_BYTES_PER_SECTION * 2L;
        long rtVram = (rtScene != null) ? rtScene.getDeviceMemoryBytes() : 0L;
        return ssboDataVram + ssboMetaVram + chunkColorVram + occupancyVram
             + spatialVram + lightVram + rtVram;
    }

    /** True when node slots use the packed 2084 B layout (compute path only). */
    public boolean paletteActive() { return ssboManager.isPaletteEnabled(); }

    /** Returns estimated actual (committed) VRAM — only what's written to, not pre-allocated virtual. */
    public long getActualVramBytes() {
        long nodeCount = ssboManager.getAllocatedNodeCount();
        // Block data: measure real slot usage, not node count. A raw spill node
        // occupies 4 slots, so counting one 2084 B slot per node would
        // under-report the packed footprint.
        long nodeData = paletteActive()
            ? ssboManager.getUsedSlots() * ssboManager.slotBytes()
            : nodeCount * ChunkNode.BYTES_PER_NODE;
        long nodeMeta = nodeCount * 4L * 4L;
        long chunkColor = nodeCount * 4L * 4L;
        long occupancy = nodeCount * 2L * 4L;
        long spatialVram = (long) spatialIndexSizeX * spatialIndexSizeZ * spatialIndexSizeY * 4L;
        long lightData = world.getLightDataStore().getAllocatedSlotCount() * LightDataStore.LIGHT_BYTES_PER_SECTION * 2L;
        long rtVram = (rtScene != null) ? rtScene.getDeviceMemoryBytes() : 0L;
        return nodeData + nodeMeta + chunkColor + occupancy + spatialVram + lightData + rtVram;
    }

    /**
     * Committed VRAM in bytes, split up for a HUD readout:
     * [0]=block data, [1]=node meta, [2]=chunk colours, [3]=occupancy,
     * [4]=spatial index, [5]=light, [6]=RT, [7]=total, [8]=reserved (prealloc).
     */
    public long[] getVramBreakdown() {
        long nodeCount = ssboManager.getAllocatedNodeCount();
        long nodeData = paletteActive()
            ? ssboManager.getUsedSlots() * ssboManager.slotBytes()
            : nodeCount * ChunkNode.BYTES_PER_NODE;
        long nodeMeta  = nodeCount * 4L * 4L;
        long chunkColor = nodeCount * 4L * 4L;
        long occupancy = nodeCount * 2L * 4L;
        long spatial   = (long) spatialIndexSizeX * spatialIndexSizeZ * spatialIndexSizeY * 4L;
        long light     = world.getLightDataStore().getAllocatedSlotCount() * LightDataStore.LIGHT_BYTES_PER_SECTION * 2L;
        long rt        = (rtScene != null) ? rtScene.getDeviceMemoryBytes() : 0L;
        long total     = nodeData + nodeMeta + chunkColor + occupancy + spatial + light + rt;
        return new long[]{ nodeData, nodeMeta, chunkColor, occupancy, spatial, light, rt, total, getVramBytes() };
    }

    public String getDebugInfo() {
        long nodeCount = ssboManager.getAllocatedNodeCount();
        long capacity = ssboManager.getCapacityNodes();
        long actualVram = getActualVramBytes();
        long preallocVram = getVramBytes();
        String path = useCompute ? "Compute" : useBufferTextures ? "BufTex" : "Frag";
        int lightOverride = world.getActiveLightOverride();
        String lightStr = lightOverride > 0 ? "Light: " + lightOverride + "/15 (override)" : "Light: real";
        String dlssStr = "";
        if (VoxelRConfig.get().vkDlss) {
            dlssStr = " | " + net.balancinglight.voxelr.dlss.DlssSubsystem.get().statusString();
        }
        return String.format(
            "Nodes: %d/%d | VRAM: %dMB/%dMB | Pairs: %d | Path: %s | %s | Plr(c=%d)",
            nodeCount, capacity,
            actualVram / (1024*1024), preallocVram / (1024*1024),
            ssboManager.getNumPairs(), path, lightStr,
            playerBoxCount) + dlssStr;
    }

    public void dumpDebugInfo() {
        if (!initialized) return;
        // Also arm the Vulkan RT pipeline profiler (gated behind the same F12).
        if (rtScene != null) rtScene.getProfiler().capture();
        long totalNodes = ssboManager.getAllocatedNodeCount();
        VoxelRMod.LOGGER.info("========= VoxelR Debug =========");
        if (VoxelRConfig.get().vkDlss) {
            var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
            VoxelRMod.LOGGER.info("DLSS: {}", dlss.statusString());
            VoxelRMod.LOGGER.info("DLSS native: {}", net.balancinglight.voxelr.dlss.NgxDlssNative.status());
            VoxelRMod.LOGGER.info("DLSS preset: '{}'", VoxelRConfig.get().dlssPreset);
            if (dlssTimingFrames > 0) {
                double f = dlssTimingFrames;
                VoxelRMod.LOGGER.info("DLSS cost/frame ({} frames{}): glFinish {} ms | record {} ms | submit+wait {} ms | evaluate total {} ms",
                    dlssTimingFrames,
                    VoxelRConfig.get().dlssProbeMode ? " [PROBE: no DLSS dispatch]" : "",
                    String.format("%.3f", dlssTimingGlFinish / 1e6 / f),
                    String.format("%.3f", dlssTimingRecord / 1e6 / f),
                    String.format("%.3f", dlssTimingWait / 1e6 / f),
                    String.format("%.3f", dlssTimingEval / 1e6 / f));
                dlssTimingFrames = 0; dlssTimingGlFinish = 0; dlssTimingRecord = 0; dlssTimingWait = 0; dlssTimingEval = 0;
            }
        }
        VoxelRMod.LOGGER.info("Frame index: {}", frameIndex);
        VoxelRMod.LOGGER.info("Render path: {} | Nodes: {}/{}",
            useCompute ? "Compute" : useBufferTextures ? "BufTex" : "Frag",
            totalNodes, ssboManager.getCapacityNodes());
        if (profileFrameCaptured) {
            profileFrameCaptured = false;
            VoxelRMod.LOGGER.info("Timing (profiled frame):");
            long totalGpu = 0L;
            for (long n : profileGpuNanos) totalGpu += n;
            VoxelRMod.LOGGER.info("  CPU frame (render event): {} ms", String.format("%.2f", profileCpuFrameNanos / 1e6));
            VoxelRMod.LOGGER.info("  GPU total:      {} ms", String.format("%.2f", totalGpu / 1e6));
            VoxelRMod.LOGGER.info("  Uploads:        {} ms", String.format("%.2f", profileGpuNanos[0] / 1e6));
            VoxelRMod.LOGGER.info("  Pre-march:      {} ms", String.format("%.2f", profileGpuNanos[1] / 1e6));
            VoxelRMod.LOGGER.info("  Ray march:      {} ms", String.format("%.2f", profileGpuNanos[2] / 1e6));
            VoxelRMod.LOGGER.info("  Blit:           {} ms", String.format("%.2f", profileGpuNanos[3] / 1e6));
            VoxelRMod.LOGGER.info("  Post:           {} ms", String.format("%.2f", profileGpuNanos[4] / 1e6));
            VoxelRMod.LOGGER.info("CPU phases (profiled frame):");
            VoxelRMod.LOGGER.info("  CPU uploads:        {} ms", String.format("%.2f", profileCpuPhaseNanos[0] / 1e6));
            VoxelRMod.LOGGER.info("  CPU spatial index:  {} ms", String.format("%.2f", profileCpuPhaseNanos[1] / 1e6));
            VoxelRMod.LOGGER.info("  CPU bind/API:       {} ms", String.format("%.2f", profileCpuPhaseNanos[2] / 1e6));
            VoxelRMod.LOGGER.info("  CPU draw+blit:      {} ms", String.format("%.2f", profileCpuPhaseNanos[3] / 1e6));
            VoxelRMod.LOGGER.info("  CPU post:           {} ms", String.format("%.2f", profileCpuPhaseNanos[4] / 1e6));
        } else {
            VoxelRMod.LOGGER.info("No GPU profile data yet - press F12 again to capture a frame.");
        }
        VoxelRMod.LOGGER.info("================================");
        if (!profilePending) {
            profilePending = true;
            VoxelRMod.LOGGER.info("[VoxelR] Profile queued for next frame.");
        }
    }

    /** Host-side state of one pack-declared compute pass. Programs are created
     *  when the pack applies; the color/hit/depth textures are allocated lazily
     *  at dispatch time (so a pass whose pack is applied but not rendered never
     *  consumes memory). */
    private static final class ComputePass {
        final net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.PassEntry entry;
        final ShaderProgram program;
        int colorTex;
        int hitTex;
        int depthTex;
        /** For self-feedback passes only: a separate persistent texture holding
         *  the state this pass wrote LAST frame. The pass samples it via
         *  u_PassSelf instead of its own write target — reading a texture that
         *  other invocations are imageStoring into in the same dispatch is
         *  undefined in GL and corrupts the state within a second or so of
         *  running (observed on real drivers). This texture is copied from
         *  colorTex after each dispatch so "previous state" is always a clean
         *  copy. */
        int prevTex;
        int width;
        int height;

        ComputePass(net.balancinglight.voxelr.core.render.shader.pack.ShaderPack.PassEntry entry,
                ShaderProgram program) {
            this.entry = entry;
            this.program = program;
        }
    }
}

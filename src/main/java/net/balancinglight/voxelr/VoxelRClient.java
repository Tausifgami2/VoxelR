package net.balancinglight.voxelr;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTerrainRenderContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import com.mojang.blaze3d.platform.InputConstants;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.VoxelRenderer;
import net.balancinglight.voxelr.core.world.VoxelWorld;
import net.balancinglight.voxelr.gui.screen.ShaderPackScreen;
import net.balancinglight.voxelr.gui.screen.VoxelROptionsScreen;
import org.lwjgl.glfw.GLFW;

public class VoxelRClient implements ClientModInitializer {

    private static VoxelRClient instance;
    private static VoxelRenderer renderer;
    private static VoxelWorld voxelWorld;

    private Object currentLevel = null; // tracks world changes for SSBO reset

    public static KeyMapping KEY_OPEN_GUI;
    public static KeyMapping KEY_TOGGLE;
    public static KeyMapping KEY_DEBUG_OVERLAY;
    public static KeyMapping KEY_FREEZE_CHUNKS;
    public static KeyMapping KEY_TOGGLE_FOG;
    public static KeyMapping KEY_DUMP_DEBUG;
    public static KeyMapping KEY_PACK_MENU;
    public static KeyMapping KEY_DLSS_MV;
    public static KeyMapping KEY_DLSS_TOGGLE;
    public static KeyMapping KEY_DLSS_VIEW;
    public static KeyMapping KEY_DLSS_RESET;
    public static KeyMapping KEY_DLSS_MVZERO;
    public static KeyMapping KEY_DLSS_ALPHA;
    public static KeyMapping KEY_DLSS_PRESET;
    /** P: toggle SuperResolution <-> Ray Reconstruction (feature re-created). */
    public static KeyMapping KEY_DLSS_RR;

    // FIX: KeyMapping.Category is now a record in MC 26.1.2.
    // Category.create(String, int) was removed. Use Category.register(Identifier).
    private static final KeyMapping.Category VoxelR_CATEGORY =
        KeyMapping.Category.register(Identifier.fromNamespaceAndPath("voxelr", "categories.voxelr"));

    @Override
    public void onInitializeClient() {
        instance = this;
        VoxelRMod.LOGGER.info("[VoxelR] Client initialization starting...");

        registerKeyMappings();

        // Bring-your-own-SDK folders (DLSS / NVPerf). Created empty on first run
        // so users know where to drop NVIDIA's runtime DLLs.
        net.balancinglight.voxelr.util.DllFolders.ensure();

        // Hook VoxelR into vanilla screens (Video Settings entry + warnings).
        net.balancinglight.voxelr.gui.VoxelRGuiHooks.register();

        // In-game HUD: stats panel + terrain loading bar.
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
            net.minecraft.resources.Identifier.fromNamespaceAndPath("voxelr", "hud"),
            new net.balancinglight.voxelr.gui.hud.VoxelRHud());

        voxelWorld = new VoxelWorld();
        renderer   = new VoxelRenderer(voxelWorld);

        // Vulkan sub-device: bring it up if the march may run on Vulkan, the P0
        // interop test overlay is enabled, OR DLSS is requested. Failure is
        // non-fatal — the GL march stays the default path until a Vulkan
        // renderer lands. vkDlss only needs the device + interop, NOT the RT
        // scene / BVH (see VoxelRenderer), so it never spins up RT cores.
        VoxelRConfig bootCfg = VoxelRConfig.get();
        boolean rtDebugPath = !bootCfg.rtApi.equals("gl") || bootCfg.vkDebugTest;
        if (rtDebugPath || bootCfg.vkDlss) {
            net.balancinglight.voxelr.vk.VulkanCore core = net.balancinglight.voxelr.vk.VulkanCore.start();
            if (core != null) {
                if (rtDebugPath && bootCfg.devtools) {
                    // Phase-0: prove NVPerf can profile our Vulkan sub-device (hardware counters).
                    net.balancinglight.voxelr.vk.NvPerfProbe.probe(core);
                    // Step 1: host-only config-image generation.
                    net.balancinglight.voxelr.vk.NvPerfProbe.step1ConfigImage(core);
                }
                if (bootCfg.vkDlss) {
                    // DLSS upscaler: NGX handshake on the live device (interop-only).
                    net.balancinglight.voxelr.dlss.DlssSubsystem.get().initialize(core);
                }
            }
        }

        LevelRenderEvents.AFTER_OPAQUE_TERRAIN.register((LevelTerrainRenderContext ctx) -> {
            if (VoxelRConfig.get().enabled) {
                renderer.onBeforeChunks(ctx);
            }
        });

        // FIX: AFTER_TRANSLUCENT_TERRAIN fires after translucent terrain — maps to v2's AFTER_TRANSLUCENT.
        // Callback provides LevelRenderContext (not LevelTerrainRenderContext).
        LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.register((LevelRenderContext ctx) -> {
            if (VoxelRConfig.get().enabled) renderer.onAfterTranslucent(ctx);
        });

        LevelRenderEvents.END_MAIN.register((LevelRenderContext ctx) -> {
            renderer.onFrameEnd(ctx);
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            // Detect world change and reset SSBO to prevent data mixing
            if (mc.level != currentLevel) {
                if (currentLevel != null && renderer != null) {
                    renderer.onWorldUnload();
                }
                currentLevel = mc.level;
            }

            if (mc.level != null && mc.player != null && !VoxelRConfig.get().freezeChunkLoading) {
                voxelWorld.getChunkRequestManager().tick();
            }

            // Debug stats are drawn by VoxelRHud, not the action bar.

            while (KEY_OPEN_GUI.consumeClick()) {
                // V: open the settings screen directly (same one as Video Settings).
                mc.setScreen(new VoxelROptionsScreen(null, mc.options));
            }
            while (KEY_TOGGLE.consumeClick()) {
                VoxelRConfig cfg = VoxelRConfig.get();
                if (cfg.enabled) {
                    cfg.enabled = false;
                    cfg.hideVanillaTerrain = false;
                    if (mc.player != null)
                        mc.player.sendOverlayMessage(Component.literal("§c[VoxelR] OFF — Vanilla ON"));
                } else {
                    cfg.enabled = true;
                    cfg.hideVanillaTerrain = true;
                    if (mc.player != null)
                        mc.player.sendOverlayMessage(Component.literal("§a[VoxelR] ON — Vanilla OFF"));
                }
                // Our chunk-cancel mixin empties vanilla's visible-sections list,
                // and prepareChunkRenders skips repopulating it while the render
                // state is unchanged — vanilla would stay blank until the camera
                // moves. Force a full refresh so the toggle takes effect at once.
                if (mc.levelRenderer != null) {
                    mc.levelRenderer.allChanged();
                }
                VoxelRConfig.save();
            }
            while (KEY_DEBUG_OVERLAY.consumeClick()) {
                VoxelRConfig cfg = VoxelRConfig.get();
                cfg.showDebugOverlay = !cfg.showDebugOverlay;
                VoxelRConfig.save();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(
                        Component.literal(cfg.showDebugOverlay
                            ? "§a[VoxelR] Debug overlay ON"
                            : "§c[VoxelR] Debug overlay OFF"));
                }
            }
            while (KEY_FREEZE_CHUNKS.consumeClick()) {
                VoxelRConfig cfg = VoxelRConfig.get();
                cfg.freezeChunkLoading = !cfg.freezeChunkLoading;
                VoxelRConfig.save();
                String state = cfg.freezeChunkLoading ? "§efrozen" : "§aunfrozen";
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(
                        Component.literal("[VoxelR] Chunk loading " + state + "§r"));
                }
            }
            while (KEY_TOGGLE_FOG.consumeClick()) {
                VoxelRConfig cfg = VoxelRConfig.get();
                cfg.hideFog = !cfg.hideFog;
                VoxelRConfig.save();
                String state = cfg.hideFog ? "§ehidden" : "§avisible";
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(
                        Component.literal("[VoxelR] Fog " + state + "§r"));
                }
            }
            while (KEY_PACK_MENU.consumeClick()) {
                // P: open the shader pack selection screen (list → select → apply).
                if (renderer != null) {
                    if (!renderer.isComputePath()) {
                        if (mc.player != null) {
                            mc.player.sendOverlayMessage(Component.literal(
                                "§c[VoxelR] Shader packs need renderPath=compute"));
                        }
                        continue;
                    }
                    mc.setScreen(new ShaderPackScreen(null));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_MV.consumeClick()) {
                // B: cycle the DLSS motion-vector axis signs live (wobble that
                // only appears while moving = reprojection-sign issue).
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.cycleMvMode();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.mvModeString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_VIEW.consumeClick()) {
                // F6: cycle the debug present view (raw input / MV / depth /
                // no-sharpen) to isolate each DLSS input channel.
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.cycleDebugView();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.debugViewString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_RESET.consumeClick()) {
                // H: reset DLSS history every frame (no temporal accumulation).
                // Decisive blob test: if the blob vanishes, it is accumulated
                // history (reprojection); if it stays, it is not.
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.toggleResetEveryFrame();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.resetEveryFrameString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_MVZERO.consumeClick()) {
                // J: force motion vectors to zero (reprojection disabled).
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.toggleForceMvZero();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.forceMvZeroString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_ALPHA.consumeClick()) {
                // U: alpha-path isolator. Pins the march output alpha to 1 and
                // disables the DLSS present blend so we can tell whether a soft
                // trailing transparent edge is the alpha path or the colour path.
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.toggleDebugOpaqueAlpha();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.debugOpaqueAlphaString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_PRESET.consumeClick()) {
                // L: cycle the NGX render preset live (feature re-creates). The
                // preset changes the temporal accumulator's aggressiveness, the
                // one accumulation lever we have never swept.
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.cycleDebugPreset();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.debugPresetString()));
                }
            }
            while (VoxelRConfig.get().vkDlss && KEY_DLSS_RR.consumeClick()) {
                // P: toggle SuperResolution <-> Ray Reconstruction live. RR is
                // fed the G-buffer + linear depth and (re)creates the DLSS-D
                // feature; both render at the same internal/native sizes.
                var dlss = net.balancinglight.voxelr.dlss.DlssSubsystem.get();
                dlss.toggleRr();
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(
                        "§b[VoxelR] DLSS " + dlss.rrString()));
                }
            }
            while (KEY_DLSS_TOGGLE.consumeClick()) {
                // DLSS is compiled into the march only when enabled at startup
                // (VOXELR_DLSS), so it cannot be switched live. Persist the
                // requested state and require a restart; nothing DLSS-related
                // runs until then.
                VoxelRConfig cfg = VoxelRConfig.get();
                boolean requested = !cfg.vkDlss;
                cfg.vkDlss = requested;
                VoxelRConfig.save();
                // Keep the live session on its startup value: the march shader and
                // the Vulkan/NGX subsystem were built for the old state.
                cfg.vkDlss = !requested;
                if (mc.player != null) {
                    mc.player.sendOverlayMessage(Component.literal(requested
                        ? "§e[VoxelR] DLSS requested — RESTART required to enable"
                        : "§e[VoxelR] DLSS disabled — RESTART required to apply"));
                }
            }
            while (VoxelRConfig.get().devtools && KEY_DUMP_DEBUG.consumeClick()) {
                // F12: one profiling session per GPU - route to the GL DDA range
                // profiler when the (default) GL march is the active render path,
                // otherwise to the Vulkan hardware session.
                if (renderer != null && renderer.isInitialized() && renderer.isDdaMarchActive()) {
                    net.balancinglight.voxelr.vk.NvPerfProbe.glArmCapture();
                    if (mc.player != null) {
                        mc.player.sendOverlayMessage(
                            Component.literal("§6[VoxelR] DDA (GL) hardware capture queued — check logs"));
                    }
                } else {
                    net.balancinglight.voxelr.vk.NvPerfProbe.requestCapture();
                    if (mc.player != null) {
                        mc.player.sendOverlayMessage(
                            Component.literal("§6[VoxelR] Hardware capture queued — check logs (F12)"));
                    }
                }
            }
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> {
            voxelWorld.shutdown();
            if (renderer != null) renderer.destroy();
            net.balancinglight.voxelr.dlss.DlssSubsystem.get().shutdown();
            net.balancinglight.voxelr.vk.VulkanCore core =
                net.balancinglight.voxelr.vk.VulkanCore.get();
            if (core != null) {
                core.destroy();
                VoxelRMod.LOGGER.info("[VoxelR] Vulkan sub-device destroyed.");
            }
        });

        VoxelRMod.LOGGER.info("[VoxelR] Client initialization complete.");
    }

    /**
     * R/P hot-swap removed with the Phase 0 core strip (post.comp deleted;
     * the march no longer has reflections). The variant-baking machinery
     * (queueVariantCompile / compileQueuedVariant) stays on VoxelRenderer as
     * the seed of the Phase-2 shader-pack compile screen.
     */

    private void registerKeyMappings() {
        KEY_OPEN_GUI = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.open_gui",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_V,
            VoxelR_CATEGORY
        ));
        KEY_TOGGLE = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.toggle",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F6,
            VoxelR_CATEGORY
        ));
        KEY_DEBUG_OVERLAY = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.debug_overlay",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8,
            VoxelR_CATEGORY
        ));
        KEY_FREEZE_CHUNKS = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.freeze_chunks",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F9,
            VoxelR_CATEGORY
        ));
        KEY_TOGGLE_FOG = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.toggle_fog",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F10,
            VoxelR_CATEGORY
        ));
        KEY_DUMP_DEBUG = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dump_debug",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F12,
            VoxelR_CATEGORY
        ));
        KEY_PACK_MENU = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.pack_menu",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_P,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_MV = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_mv",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_TOGGLE = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_toggle",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_VIEW = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_view",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_Y,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_RESET = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_reset",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_MVZERO = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_mvzero",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_ALPHA = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_alpha",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_U,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_PRESET = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_preset",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_L,
            VoxelR_CATEGORY
        ));
        KEY_DLSS_RR = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.voxelr.dlss_rr",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_R,
            VoxelR_CATEGORY
        ));
    }

    public static VoxelRClient getInstance()   { return instance; }
    public static VoxelRenderer getRenderer() { return renderer; }
    public static VoxelWorld getVoxelWorld()     { return voxelWorld; }
}

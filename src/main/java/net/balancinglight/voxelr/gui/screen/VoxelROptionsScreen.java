package net.balancinglight.voxelr.gui.screen;

import com.mojang.serialization.Codec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.dlss.DlssMode;
import net.balancinglight.voxelr.dlss.DlssSubsystem;
import net.balancinglight.voxelr.util.DllFolders;

import java.util.List;
import java.util.function.Consumer;

/**
 * VoxelR settings, built as a vanilla {@link OptionsSubScreen}.
 *
 * Edits go to a draft copy of the config; nothing is applied or saved until
 * "Done". "Cancel" (or Esc) discards the draft.
 */
public class VoxelROptionsScreen extends OptionsSubScreen {

    private final VoxelRConfig draft;

    public VoxelROptionsScreen(Screen lastScreen, Options options) {
        super(lastScreen, options, Component.literal("VoxelR Settings"));
        this.draft = VoxelRConfig.copyOf(VoxelRConfig.get());
    }

    @Override
    protected void addOptions() {
        list.addHeader(Component.literal("VoxelR"));

        list.addBig(bool("Enable VoxelR", "Turns the VoxelR renderer on or off.",
            draft.enabled, v -> {
                draft.enabled = v;
                draft.hideVanillaTerrain = v;   // VoxelR owns terrain whenever it is on
            }));
        list.addBig(intOpt("Render Distance", "How far terrain renders, in chunks.",
            2, 256, draft.renderDistance, v -> draft.renderDistance = v, " chunks"));
        list.addBig(bool("Hide Fog", "Removes distance fog so every loaded chunk is visible.",
            draft.hideFog, v -> draft.hideFog = v));
        list.addBig(bool("Smooth Lighting", "Softer, interpolated block lighting.",
            draft.smoothLighting, v -> draft.smoothLighting = v));

        list.addHeader(Component.literal("Diagnostics"));
        list.addBig(bool("Debug Overlay", "Shows a live stats HUD over the game.",
            draft.showDebugOverlay, v -> draft.showDebugOverlay = v));
        list.addBig(bool("GPU Timing in Overlay", "Adds GPU timing numbers to the debug overlay.",
            draft.showGpuTiming, v -> draft.showGpuTiming = v));
        list.addBig(intOpt("Block Buffer", "VRAM reserved for voxel data, in MB. Lower it if you run out of memory.",
            64, 12288, draft.ssboPreallocMb, v -> draft.ssboPreallocMb = v, " MB"));
        list.addBig(intOpt("Max Updates / Frame", "How many block changes are pushed to the GPU each frame.",
            256, 65536, draft.maxDiffWritesPerFrame, v -> draft.maxDiffWritesPerFrame = v, ""));

        list.addHeader(Component.literal("Chunks"));
        list.addBig(bool("Auto Shrink Render Distance", "Backs off the render distance when memory runs low.",
            draft.memoryShrinkEnabled, v -> draft.memoryShrinkEnabled = v));
        list.addBig(bool("Unload Far Chunks", "Frees chunks that fall outside the render distance.",
            draft.chunkUnloadEnabled, v -> draft.chunkUnloadEnabled = v));
        list.addBig(bool("Freeze Chunk Loading", "Stops loading new chunks (for testing).",
            draft.freezeChunkLoading, v -> draft.freezeChunkLoading = v));

        list.addHeader(Component.literal("Upscaling (experimental)"));
        if (DllFolders.dlssRuntimePresent()) {
            list.addBig(dlssMode());
        } else {
            Button off = Button.builder(
                    Component.literal("DLSS: Off (no DLL)"),
                    b -> {})
                .width(150).build();
            off.active = false;   // grayed out: no runtime DLL, so DLSS cannot work
            off.setTooltip(Tooltip.create(Component.literal(
                "DLSS is off because no NVIDIA DLSS runtime DLL was found.\n\n"
                    + "To enable it (RTX GPU required):\n"
                    + "1. Download nvngx_dlss.dll (and optionally nvngx_dlssd.dll) from NVIDIA's "
                    + "DLSS GitHub repo, under lib/Windows_x86_64/rel.\n"
                    + "2. Put the file(s) in <game folder>/voxelr/dlss_dll/.\n"
                    + "3. Restart Minecraft, then pick a DLSS mode here.\n\n"
                    + "VoxelR does not bundle or redistribute NVIDIA's DLLs.")));
            list.addSmall(List.of(off));
        }

        list.addHeader(Component.literal("Shader Packs"));
        list.addSmall(List.of(
            Button.builder(Component.literal("Shader Packs..."),
                    b -> Minecraft.getInstance().setScreen(
                        new ShaderPackScreen(Minecraft.getInstance().screen)))
                .width(150).build()));
    }

    @Override
    protected void addFooter() {
        // Done applies, Cancel discards.
        this.layout.addToFooter(
            Button.builder(Component.literal("Done"), b -> onClose()).width(100).build(),
            s -> s.alignHorizontallyCenter());
        this.layout.addToFooter(
            Button.builder(Component.literal("Cancel"), b -> cancel()).width(100).build(),
            s -> s.alignHorizontallyRight());
    }

    @Override
    public void onClose() {
        applyDraft();
        super.onClose();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.key() == 256) { // Esc = cancel
            cancel();
            return true;
        }
        return super.keyPressed(event);
    }

    private void cancel() {
        if (this.minecraft != null) this.minecraft.setScreen(this.lastScreen);
    }

    private void applyDraft() {
        VoxelRConfig live = VoxelRConfig.get();
        boolean wasEnabled = live.enabled;
        boolean wasHide    = live.hideVanillaTerrain;

        live.enabled                  = draft.enabled;
        live.hideVanillaTerrain       = live.enabled;   // keep vanilla hidden whenever VoxelR is on
        live.renderDistance           = draft.renderDistance;
        live.hideFog                  = draft.hideFog;
        live.smoothLighting           = draft.smoothLighting;
        live.showDebugOverlay         = draft.showDebugOverlay;
        live.showGpuTiming            = draft.showGpuTiming;
        live.ssboPreallocMb           = draft.ssboPreallocMb;
        live.maxDiffWritesPerFrame    = draft.maxDiffWritesPerFrame;
        live.memoryShrinkEnabled      = draft.memoryShrinkEnabled;
        live.chunkUnloadEnabled       = draft.chunkUnloadEnabled;
        live.freezeChunkLoading       = draft.freezeChunkLoading;
        if (DllFolders.dlssRuntimePresent()) {
            live.dlssMode = draft.dlssMode;
            live.vkDlss   = draft.vkDlss;
        } else {
            live.dlssMode = DlssMode.OFF.key();
            live.vkDlss   = false;
        }
        VoxelRConfig.save();

        // Match the F6 toggle: refresh vanilla's visible sections when the hide
        // state changed, or vanilla stays blank until the camera moves.
        Minecraft mc = Minecraft.getInstance();
        if (mc.levelRenderer != null
                && (live.enabled != wasEnabled || live.hideVanillaTerrain != wasHide)) {
            mc.levelRenderer.allChanged();
        }
        if (live.vkDlss) DlssSubsystem.get().ensureBackend();
    }

    // ---- option builders -------------------------------------------------

    private OptionInstance<Boolean> bool(String label, String tooltip,
                                         boolean value, Consumer<Boolean> set) {
        return OptionInstance.createBoolean(label,
            OptionInstance.cachedConstantTooltip(Component.literal(tooltip)),
            value, set::accept);
    }

    private OptionInstance<Integer> intOpt(String label, String tooltip, int min, int max,
                                           int value, Consumer<Integer> set, String suffix) {
        return new OptionInstance<>(label,
            OptionInstance.cachedConstantTooltip(Component.literal(tooltip)),
            (caption, v) -> Component.literal(caption.getString() + ": " + v + suffix),
            new OptionInstance.IntRange(min, max),
            value, set::accept);
    }

    private OptionInstance<DlssMode> dlssMode() {
        Codec<DlssMode> codec = Codec.STRING.xmap(DlssMode::fromKey, DlssMode::key);
        return new OptionInstance<>("DLSS Mode",
            OptionInstance.cachedConstantTooltip(Component.literal(
                "NVIDIA DLSS upscaling (RTX only). Off by default. Experimental.")),
            (caption, m) -> Component.literal("DLSS Mode: " + dlssModeName(m)),
            new OptionInstance.Enum<>(List.of(DlssMode.values()), codec),
            DlssMode.fromKey(draft.dlssMode),
            m -> {
                draft.dlssMode = m.key();
                draft.vkDlss = m != DlssMode.OFF;
            });
    }

    private static String dlssModeName(DlssMode m) {
        return switch (m) {
            case OFF         -> "Off";
            case DLAA        -> "DLAA";
            case QUALITY     -> "Quality";
            case BALANCED    -> "Balanced";
            case PERFORMANCE -> "Performance";
            case ULTRA       -> "Ultra Performance";
        };
    }
}
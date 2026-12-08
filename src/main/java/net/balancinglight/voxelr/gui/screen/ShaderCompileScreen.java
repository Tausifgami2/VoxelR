package net.balancinglight.voxelr.gui.screen;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.balancinglight.voxelr.core.render.VoxelRenderer;

/**
 * Shader-pack-style loading screen shown while the R/P march variants are
 * (re)compiled on the render thread. Prevents the world from drawing with a
 * mismatched shader mid-toggle and makes the compile hitch look intended.
 */
public class ShaderCompileScreen extends Screen {

    private static final int BG     = 0xE50A0F1A;
    private static final int TEXT   = 0xFFFFFFFF;
    private static final int MUTED  = 0xFF94A3B8;

    private final VoxelRenderer renderer;
    private boolean started = false;
    private boolean finished = false;

    public ShaderCompileScreen(VoxelRenderer renderer) {
        super(Component.literal("Compiling shaders"));
        this.renderer = renderer;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        g.fill(0, 0, width, height, BG);

        int cx = width / 2, cy = height / 2;
        g.text(net.minecraft.client.Minecraft.getInstance().font,
            Component.literal("Compiling voxel shaders…"), cx - 90, cy - 10, TEXT);
        g.text(net.minecraft.client.Minecraft.getInstance().font,
            Component.literal("Ray tracing · Post FX"), cx - 60, cy + 6, MUTED);

        if (!started) {
            started = true;
            // Blocking compile on the render thread (GL context is current).
            // Variants are tiny (one march shader), so this is a brief pause.
            renderer.compileQueuedVariant();
            finished = true;
        }
        super.extractRenderState(g, mx, my, delta);

        if (finished) {
            minecraft.setScreen(null);
        }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose()          { minecraft.setScreen(null); }
}
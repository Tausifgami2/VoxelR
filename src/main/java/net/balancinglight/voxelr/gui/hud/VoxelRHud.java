package net.balancinglight.voxelr.gui.hud;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.balancinglight.voxelr.VoxelRClient;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.VoxelRenderer;
import net.balancinglight.voxelr.core.world.VoxelWorld;
import net.balancinglight.voxelr.util.GpuUsage;

import java.util.ArrayList;
import java.util.List;

/**
 * VoxelR's in-game HUD: an optional stats panel (top-left, FPS/GPU/nodes/VRAM)
 * plus a terrain-loading progress bar (top-centre) while chunks stream in.
 */
public class VoxelRHud implements HudElement {

    private static final int PANEL   = 0xB0000000;
    private static final int ACCENT  = 0xFF4A9EFF;
    private static final int TEXT    = 0xFFE6E6E6;
    private static final int MUTED   = 0xFF9CA3AF;
    private static final int BAR_BG  = 0xFF2B2B2B;
    private static final int LINE_H  = 10;

    /** Roughly how many section nodes a full circle of {@code rd} chunks produces. */
    private static final double NODES_PER_RD_SQ = 29.0;

    private long   lastNodes  = -1;
    private long   lastNanos  = 0;
    private double ratePerSec = 0;

    private long stableNodes = -1;
    private long stableSince = 0;

    private boolean loadingDone = true;
    private Object  lastLevel;
    private int     lastRd = -1;

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;

        VoxelRConfig cfg = VoxelRConfig.get();

        // New world or render distance -> loading may restart.
        if (lastLevel != mc.level || lastRd != cfg.renderDistance) {
            lastLevel = mc.level;
            lastRd = cfg.renderDistance;
            loadingDone = false;
            stableSince = 0;
            stableNodes = -1;
            ratePerSec = 0;
            lastNodes = -1;
        }
        // Overlay off + load finished -> zero per-frame work.
        if (!cfg.showDebugOverlay && loadingDone) return;

        VoxelRenderer renderer = VoxelRClient.getRenderer();
        VoxelWorld world = VoxelRClient.getVoxelWorld();

        long nodes = 0;
        if (world != null && world.getGrid() != null) {
            nodes = world.getGrid().getNodeCount();
        } else if (renderer != null && renderer.getSsboManager() != null) {
            nodes = renderer.getSsboManager().getAllocatedNodeCount();
        }

        if (cfg.showDebugOverlay) drawDebug(g, mc, renderer, world, nodes);
        drawLoadingBar(g, mc, cfg, world, nodes);
    }

    private void drawDebug(GuiGraphicsExtractor g, Minecraft mc, VoxelRenderer renderer,
                           VoxelWorld world, long nodes) {
        var font = mc.font;
        List<Component> lines = new ArrayList<>();
        lines.add(Component.literal("VoxelR"));

        int gpu = GpuUsage.get();
        lines.add(Component.literal("FPS " + mc.getFps() + "   GPU " + (gpu >= 0 ? gpu + "%" : "n/a")));

        if (renderer != null && renderer.getSsboManager() != null) {
            long cap = renderer.getSsboManager().getCapacityNodes();
            long pct = cap > 0 ? nodes * 100 / cap : 0;
            lines.add(Component.literal("Nodes " + nodes + " / " + cap + "  (" + pct + "%)"));
            lines.add(Component.literal("Visible " + renderer.getVisibleNodeCount()));
        } else {
            lines.add(Component.literal("Nodes " + nodes));
        }
        if (world != null) {
            long q = world.getChunkRequestManager() != null ? world.getChunkRequestManager().getQueueSize() : 0;
            lines.add(Component.literal("Pending " + world.getPendingDiffCount() + "   Queue " + q));
        }
        lines.add(Component.literal("Render distance " + VoxelRConfig.get().renderDistance + " chunks"));

        if (renderer != null && renderer.getSsboManager() != null && renderer.getSsboManager().isInitialized()) {
            long[] v = renderer.getVramBreakdown();
            lines.add(Component.literal("VRAM " + mb(v[7]) + " MB / reserve " + mb(v[8]) + " MB"));
            lines.add(Component.literal("  blocks " + mb(v[0]) + "  light " + mb(v[5]) + "  spatial " + mb(v[4])));
            lines.add(Component.literal("  meta " + mb(v[1]) + "  colours " + mb(v[2])
                + "  occ " + mb(v[3]) + "  rt " + mb(v[6])));
        }

        int pad = 4;
        int wMax = 0;
        for (Component c : lines) wMax = Math.max(wMax, font.width(c));
        int x = 4, y = 4;
        g.fill(x, y, x + wMax + pad * 2, y + lines.size() * LINE_H + pad * 2, PANEL);
        g.fill(x, y, x + wMax + pad * 2, y + 1, ACCENT);
        for (int i = 0; i < lines.size(); i++) {
            int color = i == 0 ? ACCENT : (lines.get(i).getString().startsWith("  ") ? MUTED : TEXT);
            g.text(font, lines.get(i), x + pad, y + pad + i * LINE_H, color);
        }
    }

    private void drawLoadingBar(GuiGraphicsExtractor g, Minecraft mc, VoxelRConfig cfg,
                                VoxelWorld world, long nodes) {
        int rd = cfg.renderDistance;
        double expected = NODES_PER_RD_SQ * (double) rd * rd;
        if (expected <= 0) return;

        long now = System.nanoTime();
        if (lastNodes >= 0 && now > lastNanos) {
            double dt = (now - lastNanos) / 1e9;
            if (dt > 0.25) {
                double inst = (nodes - lastNodes) / dt;
                ratePerSec = ratePerSec <= 0 ? inst : ratePerSec * 0.8 + inst * 0.2;
                lastNodes = nodes;
                lastNanos = now;
            }
        } else {
            lastNodes = nodes;
            lastNanos = now;
        }

        // Real "done" signal: request queue empty and the node count stopped growing.
        boolean queueIdle = world != null && world.getChunkRequestManager() != null
            && world.getChunkRequestManager().getQueueSize() == 0;
        if (nodes == stableNodes && queueIdle) {
            if (stableSince == 0) stableSince = now;
        } else {
            stableSince = 0;
            stableNodes = nodes;
        }
        boolean stalled = stableSince != 0 && (now - stableSince) > 1_500_000_000L;

        double progress = Math.min(1.0, nodes / expected);
        if (progress >= 0.99 || stalled) {
            loadingDone = true;
            return;
        }

        int w = mc.getWindow().getGuiScaledWidth();
        int barW = 240, barH = 8;
        int x = (w - barW) / 2, y = 8;

        g.fill(x - 1, y - 1, x + barW + 1, y + barH + 1, 0xC0000000);
        g.fill(x, y, x + barW, y + barH, BAR_BG);
        g.fill(x, y, x + (int) (barW * progress), y + barH, ACCENT);

        StringBuilder sb = new StringBuilder("Loading terrain  ").append((int) (progress * 100)).append('%');
        if (ratePerSec > 1 && nodes < expected) {
            long secs = (long) ((expected - nodes) / ratePerSec);
            sb.append("   ~").append(secs >= 60 ? (secs / 60) + "m " + (secs % 60) + "s" : secs + "s").append(" left");
        }
        Component c = Component.literal(sb.toString());
        g.text(mc.font, c, (w - mc.font.width(c)) / 2, y + barH + 3, TEXT);
    }

    private static long mb(long bytes) { return bytes >> 20; }
}

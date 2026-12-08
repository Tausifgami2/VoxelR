package net.balancinglight.voxelr.gui.screen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.balancinglight.voxelr.VoxelRClient;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.VoxelRenderer;
import net.balancinglight.voxelr.core.render.shader.pack.ShaderPack;
import net.balancinglight.voxelr.core.render.shader.pack.ShaderPackManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Shader pack picker, kept deliberately vanilla: native buttons in a column and
 * plain text for the details, on the screen's own background.
 */
public class ShaderPackScreen extends Screen {

    private static final int HEADER_H = 34;
    private static final int FOOTER_H = 40;
    private static final int ROW_H    = 20;
    private static final int ROW_GAP  = 2;
    private static final int MUTED    = 0xFF9CA3AF;
    private static final int TEXT     = 0xFFFFFFFF;
    private static final String DEFAULT_LABEL = "(default)";

    private final Screen parent;
    private final List<ShaderPack> packs = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();

    private String selected = "";
    private String active = "";
    private int scrollOffset = 0;
    private int listX, listTop, listBottom, listW;

    public ShaderPackScreen(Screen parent) {
        super(Component.literal("VoxelR Shader Packs"));
        this.parent = parent;
    }

    private static final class Row {
        final Button button;
        final String label;
        final String value;
        Row(Button button, String label, String value) {
            this.button = button; this.label = label; this.value = value;
        }
    }

    @Override
    protected void init() {
        packs.clear();
        packs.addAll(ShaderPackManager.scan());
        rows.clear();

        VoxelRenderer renderer = VoxelRClient.getRenderer();
        selected = renderer != null ? renderer.getActivePackName() : "";
        active = selected;
        scrollOffset = 0;

        listW = 220;
        listX = width / 2 - 232;
        listTop = HEADER_H + 8;
        listBottom = height - FOOTER_H - 6;

        addRow(DEFAULT_LABEL, "");
        for (ShaderPack p : packs) addRow(p.name(), p.name());
        layoutRows();

        addRenderableWidget(Button.builder(Component.literal("Apply Selected"), b -> apply())
            .bounds(width / 2 - 122, height - FOOTER_H + 10, 120, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
            .bounds(width / 2 + 4, height - FOOTER_H + 10, 118, 20).build());

        refreshLabels();
    }

    private void addRow(String label, String value) {
        Button b = Button.builder(Component.literal(label), btn -> {
            selected = value;
            refreshLabels();
        }).bounds(listX, 0, listW, ROW_H).build();
        rows.add(new Row(b, label, value));
        addRenderableWidget(b);
    }

    private void layoutRows() {
        int y = listTop - scrollOffset;
        for (Row r : rows) {
            r.button.setY(y);
            r.button.visible = (y + ROW_H > listTop) && (y < listBottom);
            r.button.active = r.button.visible;
            y += ROW_H + ROW_GAP;
        }
    }

    private void refreshLabels() {
        for (Row r : rows) {
            String prefix = (r.value.equals(active) && !active.isEmpty() ? "● " : "")
                          + (r.value.equals(selected) && !selected.isEmpty() ? "▸ " : "");
            r.button.setMessage(Component.literal(prefix + r.label));
        }
    }

    private void apply() {
        VoxelRenderer renderer = VoxelRClient.getRenderer();
        if (renderer == null || !renderer.isComputePath()) { applyFailed = true; applyMsg = "needs renderPath=compute"; return; }
        boolean ok = renderer.applyPack(selected);
        VoxelRConfig.get().activePack = renderer.getActivePackName();
        VoxelRConfig.save();
        active = renderer.getActivePackName();
        applyFailed = !ok;
        applyMsg = ok ? "Applied " + ((selected == null || selected.isEmpty()) ? DEFAULT_LABEL : selected)
                      : "Failed: " + (renderer.getLastPackError() == null ? "unknown" : renderer.getLastPackError());
        refreshLabels();
    }

    private boolean applyFailed = false;
    private String  applyMsg = null;

    @Override
    public boolean mouseScrolled(double mx, double my, double dx, double dy) {
        int contentH = rows.size() * (ROW_H + ROW_GAP);
        int max = Math.max(0, contentH - (listBottom - listTop));
        scrollOffset = Math.max(0, Math.min(max, scrollOffset - (int) (dy * (ROW_H + ROW_GAP))));
        layoutRows();
        return true;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        super.extractRenderState(g, mx, my, delta); // vanilla background + widgets (rows/footer)

        var font = Minecraft.getInstance().font;
        Component title = getTitle();
        g.text(font, title, width / 2 - font.width(title) / 2, 12, TEXT);

        int dx = width / 2 + 6;
        int dw = width / 2 - 14;
        int dy = listTop + 2;

        String selName = (selected == null || selected.isEmpty()) ? DEFAULT_LABEL : selected;
        g.text(font, Component.literal(selName), dx, dy, TEXT); dy += 16;

        ShaderPack sel = null;
        if (!selected.isEmpty()) {
            for (ShaderPack p : packs) if (p.name().equals(selected)) { sel = p; break; }
        }
        if (sel != null) {
            g.text(font, Component.literal("API v" + sel.api() + " - external"), dx, dy, MUTED); dy += 12;
            for (String line : wrap(font, "overrides: " + String.join(", ", sel.overrides()), dw)) {
                g.text(font, Component.literal(line), dx, dy, MUTED); dy += 11;
            }
            if (!sel.features().isEmpty()) {
                for (String line : wrap(font, "features: " + String.join(", ", sel.features()), dw)) {
                    g.text(font, Component.literal(line), dx, dy, MUTED); dy += 11;
                }
            }
            if (sel.description() != null && !sel.description().isEmpty()) {
                dy += 5;
                for (String line : wrap(font, sel.description(), dw)) {
                    g.text(font, Component.literal(line), dx, dy, 0xFFD6D6D6); dy += 11;
                }
            }
        } else {
            g.text(font, Component.literal("Core march (no hook overrides)."), dx, dy, MUTED);
        }

        if (rows.size() == 1) {
            g.text(font, Component.literal("No packs installed."), listX + 4, listTop + 8, MUTED);
            g.text(font, Component.literal("Drop a folder with manifest.json into"), listX + 4, listTop + 22, MUTED);
            g.text(font, Component.literal("config/voxelr/packs/<name>/"), listX + 4, listTop + 34, 0xFF9CC8FF);
        }

        if (rows.size() > 1 && rows.size() * (ROW_H + ROW_GAP) > (listBottom - listTop)) {
            g.text(font, Component.literal("scroll for more"), width / 2 - 232, height - FOOTER_H - 14, MUTED);
        }

        if (applyMsg != null) {
            g.text(font, Component.literal(applyMsg),
                width / 2 - 232, height - FOOTER_H + 22 + 12, applyFailed ? 0xFFF26A6A : 0xFF55D98A);
        }
    }

    private static List<String> wrap(net.minecraft.client.gui.Font font, String text, int maxW) {
        List<String> lines = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String word : text.split(" ")) {
            String test = cur.isEmpty() ? word : cur + " " + word;
            if (font.width(test) > maxW && !cur.isEmpty()) {
                lines.add(cur.toString());
                cur.setLength(0);
            }
            cur.append(cur.isEmpty() ? word : " " + word);
        }
        if (cur.length() > 0) lines.add(cur.toString());
        return lines;
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose()          { minecraft.setScreen(parent); }
}
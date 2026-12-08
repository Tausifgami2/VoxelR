package net.balancinglight.voxelr.gui.widget;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** VoxelR entry button with a blue accent, used in the video settings footer. */
public class VoxelRAccentButton extends Button {

    private static final int NORMAL  = 0xFF1E5FB4;
    private static final int HOVER   = 0xFF2E7BD6;
    private static final int PRESSED = 0xFF144A8C;
    private static final int BORDER  = 0xFF9CC8FF;

    public VoxelRAccentButton(int x, int y, int width, int height,
                              Component label, OnPress onPress) {
        super(x, y, width, height, label, onPress, DEFAULT_NARRATION);
    }

    @Override
    public void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int bg = !isActive() ? PRESSED : (isHovered() ? HOVER : NORMAL);
        int x = getX(), y = getY(), w = getWidth(), h = getHeight();

        g.fill(x, y, x + w, y + h, bg);
        g.fill(x,         y,         x + w, y + 1,     BORDER);
        g.fill(x,         y + h - 1, x + w, y + h,     BORDER);
        g.fill(x,         y,         x + 1, y + h,     BORDER);
        g.fill(x + w - 1, y,         x + w, y + h,     BORDER);

        var font = Minecraft.getInstance().font;
        g.text(font, getMessage(),
            x + w / 2 - font.width(getMessage()) / 2, y + (h - 8) / 2, 0xFFFFFFFF);
    }
}

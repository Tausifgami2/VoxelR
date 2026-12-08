package net.balancinglight.voxelr.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import net.balancinglight.voxelr.gui.screen.VoxelROptionsScreen;
import net.balancinglight.voxelr.gui.widget.VoxelRAccentButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds a blue-accented "VoxelR Settings..." button to the video settings footer,
 * aligned to the right. require=0 so a signature change just skips the hook.
 */
@Mixin(VideoSettingsScreen.class)
public abstract class MixinVideoSettingsScreen {

    @Inject(method = "addOptions", at = @At("TAIL"), require = 0)
    private void voxelr_addEntry(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        VoxelRAccentButton btn = new VoxelRAccentButton(0, 0, 150, 20,
            Component.literal("VoxelR Settings..."),
            b -> mc.setScreen(new VoxelROptionsScreen(mc.screen, mc.options)));
        btn.setTooltip(Tooltip.create(Component.literal("VoxelR renderer settings")));
        ((OptionsSubScreen) (Object) this).layout.addToFooter(btn, s -> s.alignHorizontallyRight());
    }
}

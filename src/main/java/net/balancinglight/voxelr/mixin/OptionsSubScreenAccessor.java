package net.balancinglight.voxelr.mixin;

import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@code OptionsSubScreen.list} (the options list widgets are added to).
 * Needed because an {@code @Shadow} on a subclass target can't reach the
 * superclass field.
 */
@Mixin(OptionsSubScreen.class)
public interface OptionsSubScreenAccessor {
    @Accessor("list")
    OptionsList voxelr_getList();
}

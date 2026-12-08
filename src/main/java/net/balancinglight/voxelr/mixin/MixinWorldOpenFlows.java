package net.balancinglight.voxelr.mixin;

import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.balancinglight.voxelr.core.world.WorldBackup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts singleplayer world opening to offer a backup prompt.
 * require=0 so a signature change just skips the hook instead of crashing.
 */
@Mixin(WorldOpenFlows.class)
public abstract class MixinWorldOpenFlows {

    @Inject(method = "openWorld", at = @At("HEAD"), cancellable = true, require = 0)
    private void voxelr_backupPrompt(String levelId, Runnable onFail, CallbackInfo ci) {
        if (WorldBackup.intercept((WorldOpenFlows) (Object) this, levelId, onFail)) {
            ci.cancel();
        }
    }
}

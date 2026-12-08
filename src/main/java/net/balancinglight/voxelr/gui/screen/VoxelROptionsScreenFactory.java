package net.balancinglight.voxelr.gui.screen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * ModMenu entry point for the VoxelR settings screen.
 * ModMenu loads this class by name from fabric.mod.json, so it only needs a
 * {@code create(Screen)} method; no compile-time ModMenu dependency.
 */
public class VoxelROptionsScreenFactory {
    public Screen create(Screen parent) {
        return new VoxelROptionsScreen(parent, Minecraft.getInstance().options);
    }
}

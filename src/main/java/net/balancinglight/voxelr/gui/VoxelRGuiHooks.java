package net.balancinglight.voxelr.gui;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;

/**
 * Wires VoxelR into vanilla screens:
 * <ul>
 *   <li>a "VoxelR Settings..." button on the video settings screen, and</li>
 *   <li>a one-time warning the first time multiplayer is opened.</li>
 * </ul>
 */
public final class VoxelRGuiHooks {

    private static boolean multiplayerWarned = false;

    private VoxelRGuiHooks() {}

    public static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
            if (screen instanceof JoinMultiplayerScreen && !multiplayerWarned) {
                multiplayerWarned = true;
                client.setScreen(confirm(
                    "VoxelR - Multiplayer",
                    "VoxelR's multiplayer support is experimental and can be very glitchy "
                        + "(it can only load as far as the server sends chunks). Singleplayer is recommended.\n\n"
                        + "Join multiplayer anyway?",
                    "Join anyway", "Go back",
                    ok -> client.setScreen(ok ? screen : new TitleScreen())));
            }
        });
    }

    private static ConfirmScreen confirm(String title, String message,
                                         String yes, String no, BooleanConsumer callback) {
        return new ConfirmScreen(callback,
            Component.literal(title), Component.literal(message),
            Component.literal(yes), Component.literal(no));
    }
}

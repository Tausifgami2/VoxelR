package net.balancinglight.voxelr.core.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/**
 * Prompts to back up a singleplayer world before VoxelR loads it.
 *
 * VoxelR is experimental, so a "back up & play / play without backup" prompt
 * is shown when an existing world is opened. The backup runs off-thread and the
 * world only opens once it finishes (or immediately if the user skips it).
 */
public final class WorldBackup {

    /** Set while re-invoking openWorld so we don't prompt again. */
    private static boolean bypass = false;

    private WorldBackup() {}

    /**
     * @return true if the caller should cancel and wait for the prompt.
     */
    public static boolean intercept(WorldOpenFlows flows, String levelId, Runnable onFail) {
        if (bypass || !VoxelRConfig.get().enabled) return false;

        Minecraft mc = Minecraft.getInstance();
        LevelStorageSource ls = mc.getLevelSource();
        if (ls == null || levelId == null || !ls.levelExists(levelId)) return false;

        ConfirmScreen prompt = new ConfirmScreen(backup -> {
            if (!backup) {
                open(flows, levelId, onFail);
                return;
            }
            Thread t = new Thread(() -> {
                boolean ok = copyWorld(ls, levelId);
                mc.execute(() -> {
                    toast(mc, ok ? "World backed up." : "Backup failed - see the log.");
                    open(flows, levelId, onFail);
                });
            }, "VoxelR-world-backup");
            t.setDaemon(true);
            t.start();
        },
            Component.literal("VoxelR - Back up this world?"),
            Component.literal("VoxelR is experimental and can glitch. It is worth backing up this world before loading it.\n\nBack up before playing?"),
            Component.literal("Back up & play"),
            Component.literal("Play without backup"));

        mc.setScreen(prompt);
        return true;
    }

    private static void open(WorldOpenFlows flows, String levelId, Runnable onFail) {
        bypass = true;
        try {
            flows.openWorld(levelId, onFail);
        } finally {
            bypass = false;
        }
    }

    private static boolean copyWorld(LevelStorageSource ls, String levelId) {
        try {
            Path src  = ls.getLevelPath(levelId);
            Path base = ls.getBaseDir();
            Path root = (base.getParent() != null ? base.getParent() : base).resolve("voxelr-backups");
            Path dst  = root.resolve(levelId + "-" + System.currentTimeMillis());
            copyDir(src, dst);
            return true;
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR] world backup failed: {}", t.toString());
            return false;
        }
    }

    private static void copyDir(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = dst.resolve(src.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void toast(Minecraft mc, String msg) {
        try {
            SystemToast.add(mc.getToastManager(), SystemToast.SystemToastId.WORLD_BACKUP,
                Component.literal("VoxelR"), Component.literal(msg));
        } catch (Throwable ignored) {
        }
    }
}

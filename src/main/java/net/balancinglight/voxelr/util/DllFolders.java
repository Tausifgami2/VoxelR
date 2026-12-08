package net.balancinglight.voxelr.util;

import net.balancinglight.voxelr.VoxelRMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runtime folders for the NVIDIA DLLs the user has to supply themselves.
 *
 * VoxelR can't ship the DLSS or NVPerf SDK — those are NVIDIA's, and their
 * headers are marked proprietary/confidential — so the mod ships only its own
 * integration and reads the SDK DLLs out of these folders instead. They're
 * created on first launch, each with a README saying what to drop in.
 */
public final class DllFolders {

    private static final Path ROOT   = FabricLoader.getInstance().getGameDir().resolve("voxelr");
    private static final Path DLSS   = ROOT.resolve("dlss_dll");
    private static final Path NVPERF = ROOT.resolve("nvperf_dll");

    private DllFolders() {}

    /** Folder the DLSS runtime DLLs (nvngx*.dll) are read from. */
    public static Path dlssDir() { return DLSS; }

    /** Folder the NVPerf host DLL (nvperf_grfx_host.dll) is read from. */
    public static Path nvperfDir() { return NVPERF; }

    /**
     * True when the user has put at least one DLSS runtime DLL in {@link #dlssDir()}.
     * Used by the settings screen to disable the DLSS option instead of letting
     * people pick a mode that cannot work.
     */
    public static boolean dlssRuntimePresent() {
        return Files.exists(DLSS.resolve("nvngx.dll"))
            || Files.exists(DLSS.resolve("nvngx_dlss.dll"))
            || Files.exists(DLSS.resolve("nvngx_dlssd.dll"));
    }

    /** Create both folders and their READMEs if missing. Safe to call every launch. */
    public static void ensure() {
        writeReadme(DLSS, DLSS_README);
        writeReadme(NVPERF, NVPERF_README);
    }

    private static void writeReadme(Path dir, String text) {
        try {
            Files.createDirectories(dir);
            Path readme = dir.resolve("README.txt");
            if (!Files.exists(readme)) Files.writeString(readme, text);
        } catch (IOException e) {
            VoxelRMod.LOGGER.warn("[VoxelR] could not create {}: {}", dir, e);
        }
    }

    private static final String DLSS_README = """
        VoxelR - DLSS runtime DLLs (bring your own)
        ===========================================

        VoxelR does not ship NVIDIA's DLSS runtime, so it can't be bundled in the
        mod. To use DLSS (set "vkDlss": true in config/VoxelR.json) put NVIDIA's
        DLSS SDK runtime DLLs in this folder:

            nvngx.dll          the NGX dispatcher (preferred if present)
            nvngx_dlss.dll     DLSS Super Resolution
            nvngx_dlssd.dll    DLSS Ray Reconstruction (optional)

        Get them from NVIDIA's official DLSS repository (github.com/NVIDIA/DLSS,
        folder lib/Windows_x86_64/rel). The mod only loads them at runtime - it
        never redistributes them.

        Leave this folder empty and DLSS simply stays disabled.
        """;

    private static final String NVPERF_README = """
        VoxelR - NVPerf SDK (bring your own)
        ====================================

        Developer tooling only. The hardware-counter capture needs NVIDIA's
        Nsight Perf host DLL. Drop it here:

            nvperf_grfx_host.dll

        and set "devtools": true in config/VoxelR.json. Get the DLL from NVIDIA's
        Nsight Perf SDK. VoxelR does not ship or redistribute it; the profiling
        path stays inert while this folder is empty.
        """;
}

package net.balancinglight.voxelr.util;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.PointerByReference;

/**
 * GPU utilisation (%) read from NVIDIA's NVML (nvml.dll, installed with the
 * driver). Polled on a daemon thread. Returns -1 when NVML isn't available
 * (non-NVIDIA GPU, or the library can't be loaded) so the HUD can show "n/a".
 */
public final class GpuUsage {

    private static volatile int util = -1;
    private static volatile boolean started = false;
    private static Nvml nvml;
    private static Pointer device;

    private GpuUsage() {}

    /** Latest GPU utilisation in percent, or -1 if unavailable. */
    public static int get() {
        ensure();
        return util;
    }

    public interface Nvml extends Library {
        int nvmlInit_v2();
        int nvmlDeviceGetHandleByIndex_v2(int index, PointerByReference device);
        int nvmlDeviceGetUtilizationRates(Pointer device, NvmlUtilization rates);

        @Structure.FieldOrder({"gpu", "memory"})
        class NvmlUtilization extends Structure {
            public int gpu;
            public int memory;
        }
    }

    private static synchronized void ensure() {
        if (started) return;
        started = true;
        try {
            nvml = Native.load("nvml", Nvml.class);
            if (nvml.nvmlInit_v2() != 0) { nvml = null; return; }
            PointerByReference ref = new PointerByReference();
            if (nvml.nvmlDeviceGetHandleByIndex_v2(0, ref) != 0) { nvml = null; return; }
            device = ref.getValue();
            Thread t = new Thread(GpuUsage::loop, "VoxelR-gpu-usage");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            nvml = null;
        }
    }

    private static void loop() {
        while (true) {
            try {
                Nvml.NvmlUtilization u = new Nvml.NvmlUtilization();
                if (nvml.nvmlDeviceGetUtilizationRates(device, u) == 0) util = u.gpu;
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}

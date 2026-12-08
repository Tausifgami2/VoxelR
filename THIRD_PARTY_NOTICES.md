# Third-party notices

VoxelR ships its own code plus a few third-party libraries. Some optional
features talk to NVIDIA technologies at runtime. NVIDIA's runtime DLLs and SDK
headers/source are **not** bundled, redistributed, or included in this repository.

## NVIDIA DLSS (NGX)

The optional DLSS upscaler (`"vkDlss": true`) uses NVIDIA's DLSS / NGX runtime.
VoxelR does **not** ship `nvngx.dll`, `nvngx_dlss.dll`, or `nvngx_dlssd.dll`, and
it does not ship the DLSS SDK headers. The user supplies the runtime DLLs in
`voxelr/dlss_dll/` (created on first launch). DLSS stays disabled while that
folder is empty. The NVIDIA DLSS SDK is governed by NVIDIA's own license.

VoxelR's own integration (`voxelr_ngx.cpp` and the `dlss/` Java package) is
original code. It is built against NVIDIA's NGX headers (fetched at build time by
`native/build-native.ps1`), so the compiled bridge may contain NVIDIA
header-defined helper code. The header files themselves are not distributed.

## NVIDIA Nsight Perf (NVPerf)

The optional developer profiler (`"devtools": true`) uses NVIDIA's Nsight Perf
SDK. VoxelR does **not** ship `nvperf_grfx_host.dll` or the NVPerf SDK headers;
the user supplies the DLL in `voxelr/nvperf_dll/`. The profiler stays inert
while that folder is empty. The NVPerf SDK is governed by NVIDIA's own license.
The Java/JNA structures used to call it are VoxelR's own declarations.

## NVIDIA NVML

The debug HUD reads GPU utilization through NVML (`nvml.dll`, installed with the
NVIDIA driver) via JNA. It is optional and reports `n/a` when NVML is absent.

## Khronos / Vulkan

The Vulkan headers used to build (not redistribute) the native shim are from the
Khronos Group. Individual headers are `Apache-2.0 OR MIT`; see the SPDX header in
each file.

## LWJGL and JNA

The mod bundles the LWJGL Vulkan/shaderc bindings (BSD-3-Clause) and JNA
(Apache-2.0 / LGPL-2.1) as build dependencies. Their licenses apply to those
libraries.
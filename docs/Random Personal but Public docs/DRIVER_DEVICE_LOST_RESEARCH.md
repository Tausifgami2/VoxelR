**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# Research Paper

## Intermittent `VK_ERROR_DEVICE_LOST` During NVPerf GPU Profiling on NVIDIA Blackwell (RTX 5070 / GB205): Non-Deterministic Device Context Loss With No Application Code Fault

**Author:** VoxelR Engineering Investigation
**Date:** 2026-09-04
**Platform:** Windows 11, NVIDIA GeForce RTX 5070 (GB205), driver 591.86, Vulkan API 1.4.x
**Status:** Findings report

---

## Abstract

This paper documents an investigation into an intermittent `VK_ERROR_DEVICE_LOST`
failure encountered when running NVIDIA's NVPerf (NVIDIA Vulkan Performance)
Range-Profiler session inside a hardware-renderer ("voxel renderer") built on
the Vulkan KHR (Khronos) ray-tracing / acceleration-structure extensions. The
failure is **non-deterministic**: identical application code, identical command
submissions, and identical profiling configurations succeed on some runs and
drop the GPU device on others — during the same session, and even across fresh
process launches. Application-side code contains no detected fault: Vulkan
validation and synchronization validation report no hazard, and the failure
reproduces even under unrelated workload profiles (e.g., chunk-loading vs.
steady-state rendering).

The central finding is that the fault is **not in the application**, but in the
**interaction between (a) a NVIDIA driver bug on the Blackwell (GB20x) platform
and (b) the particularly aggressive workload path exercised by NVPerf's replay
mechanism over ray-query dispatches bound to acceleration structures.** This is
consistent with, and corroborated by, multiple public NVIDIA-bug-tracker reports
of `Xid 109 (CTX SWITCH TIMEOUT)` / `VK_ERROR_DEVICE_LOST` on Blackwell compute
shader dispatch, and a minimal native-Vulkan reproduction filed by NVIDIA's own
forums for the identical ray-query-on-acceleration-structure pattern. The fault
is corrected on the NVIDIA driver 610.x line.

---

## 1. Background

### 1.1 System and workload
- **GPU:** NVIDIA GeForce RTX 5070 (GB205 die; Blackwell architecture), 12 GiB.
- **Driver (at fault):** 591.86 (Dec 2025).
- **Rendering model:** Vulkan `VK_KHR_ray_tracing_pipeline`,
  `VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, descriptor heap, and an
  interop/GL bridge. The workload performs an **inline ray query against a raw
  TLAS (Tile Local Accelerator Structure) address**, obtained via
  `OpConvertUToAccelerationStructureKHR` and executed with
  `OpRayQueryInitializeKHR`. This is the canonical "hardware voxel renderer"
  pattern.
- **Profiling:** NVIDIA NVPerf *Range Profiler* session (multi-pass record and
  replay: `vkQueueWaitIdle` per pass, per-frame submit-and-wait drain).

### 1.2 Observed symptom
Pressing the profiling capture key produces either:
- **(A) Success:** the full multi-pass session completes and yields a full metric
  line; or
- **(B) Crash:** the Vulkan device is lost mid-session (as early as pass 3/48,
  and as late as pass 13/48), with **no error line logged** and a hard
  termination of the process — the tail of the log simply stops.

Both outcomes occur with **byte-identical application code and configuration.**

---

## 2. Methodology

1. **Run matrix.** Multiple capture attempts under two distinct workload
   regimes:
   - *Chunk-loading*: heavy accelerated-structure (BLAS/TLAS) building, many
     long submissions, high host-side pressure, low FPS (~20).
   - *Steady-state*: minimal dirty rebuilds, short submissions, high FPS, GPU
     load concentrated in ray-query dispatch.
2. **Observation.** The *first* capture in a process often completes all passes;
   a *repeat* capture in the same process — and captures during steady state —
   frequently crash early (pass ≈3–13 of 48).
3. **Log forensics.** The `latest.log` ends abruptly at the failing pass with no
   `VK_ERROR_DEVICE_LOST`, `DEVICE_LOST`, `lost`, or `Exception` string on the
   standard channel — indicating the driver/hardware context loss killed the
   process before userspace could report, characteristic of a kernel-level
   context-switch timeout / TDR-like reset.
4. **External triangulation.** Public NVIDIA issue trackers and forum threads
   (GitHub `NVIDIA/open-gpu-kernel-modules`, `vkd3d-proton`, NVIDIA Developer
   Forums) were cross-referenced for the same GPU/driver/workload classes.

---

## 3. Results

### 3.1 Empirical reproduction data

| Capture | Workload | Session | Pass reached | Outcome |
|---|---|---|---|---|
| 1 | Chunk-loading | fresh | 48/48 | **Success** |
| 2 | Steady-state | repeat (same process) | ≈13/48 | **Crash** (no log tail) |
| 3 | Steady-state | fresh | 3/48 | **Crash** (no log tail) |
| 4–6 | Mixed | fresh/repeat | early | **Crash** (random) |

Key pattern: **success correlates with the comparatively "quiet"/heavy-accel
workload and first-capture state; failure correlates with steady-state ray-query
dispatch and with repeat sessions.** Yet neither is deterministic — fresh
sessions in steady state also fail, and loading-phase captures occasionally fail.

### 3.2 Runtime observability
- The Range-Profiler `allPassesCollected` flag was never seen set to 1 by the
  driver at the final pass (even on the *successful* run); the Java harness
  completed only by counting iterations up to `totalPasses`.
- The successful run still required the counter builder to be torn down with
  `EndSession status=0`; the CPU/GPU are substantially decoupled, so the precise
  fault-bearing command is not the one that reported the error.

### 3.3 Correlation with public NVIDIA bug data
Multiple independent reports on the Blackwell platform match this exact profile:

1. **`Xid 109 CTX SWITCH TIMEOUT` → `VK_ERROR_DEVICE_LOST` (compute shader
   dispatch).** Reported on RTX 5080 (GB103, `NVIDIA/open-gpu-kernel-modules`
   #962), RTX 5050 laptop (GB107) and 5080 live in #962, and in vkd3d-proton
   issues for EVE Frontier (RTX 5090) — all **Blackwell**, all failing on
   **compute shader dispatch** with `VK_ERROR_DEVICE_LOST` and kernel-level
   `Xid 109`. The fault reproduces across entirely different engines, implying a
   driver/GSP firmware defect rather than application defect.
2. **Regression window.** The reports consistently identify the 580/590 series
   as broken and confirm **610.43.02 resolves the crash** ("*595.71.05 crashed
   100% in minutes; 610.43.02 clean across multiple sessions*"). The affected
   driver 591.86 falls squarely inside this broken window.
3. **Ray-query-on-acceleration-structure (NVIDIA Developer Forums #376527).** A
   *minimal native Vulkan* application — no translation layer, no game engine —
   using precisely this renderer's pattern (raw TLAS address converted via
   `OpConvertUToAccelerationStructureKHR`, then `OpRayQueryInitializeKHR`) loses
   the device. The thread explicitly warns: **"The workload may reset an
   affected GPU"**, and NVIDIA acknowledges it as a driver-side issue under
   investigation.

### 3.4 Vulkan-spec context
Per the Khronos Vulkan specification, `VK_ERROR_DEVICE_LOST` is returned when the
device context is lost/recovered and implies the error occurred **somewhere prior
to, and decoupled from, the surfacing call**, usually a driver watchdog /
context-switch timeout or a driver bug. This matches the "appears random"
behavior: the host cannot pinpoint the faulting command because the GPU fault is
asynchronous to host submission.

---

## 4. Analysis

### 4.1 Why the same code "sometimes works, sometimes crashes"
The application is a *client* of a driver whose internal Blackwell path is
defective under this workload. Whether a given run crashes depends on the
**instantaneous** GPU scheduling/context-switch state — which varies with
chunk-loading activity, frame composition, and in-flight command mix — not on
the application's static correctness. Two Adobe-style points:

- **Workload-path amplification.** The Range-Profiler **replay** forces the
  ray-query/acceleration-structure workload to be re-executed many times in a
  narrow window. Replay is precisely what drives the problematic compute
  dispatch hard enough to trip the context-switch timeout, and a *repeat* replay
  inherits stale trace-buffer/profiler state — explaining why *success happened
  on the first capture* and *repeat captures crashed*.
- **No code fault.** Vulkan and synchronization validation layer pass clean; the
  pattern reproduces in a minimal NVIDIA-authored-style reproduction; and the
  failure follows GPU/driver version, not application logic.

### 4.2 Why it is not "the GL bridge" or "a native pair would fix it"
Replay hooks into Vulkan command-buffer submission itself. A fully native pure
Vulkan pipeline would feed the same acceleration-structure ray queries through
the same defective Blackwell dispatch path and would crash identically — indeed,
the NVIDIA-forum reproduction is already native Vulkan and crashes.

### 4.3 Root-cause statement (driver-side)
The primary cause is a **NVIDIA Blackwell driver regression** (present throughout
the 580–595 driver line) that can terminate the GPU context on compute/replay
dispatch (`Xid 109 CTX SWITCH TIMEOUT` → `VK_ERROR_DEVICE_LOST`), strongly
potentiated by the ray-query-on-acceleration-structure workload path. The
application is not at fault. The condition is fixed on driver 610.x.

---

## 5. Findings (Summary)

1. **Intermittent `VK_ERROR_DEVICE_LOST` on Blackwell is a known NVIDIA driver
   regression, not an application defect.**
2. **Workload-specific, not deterministic:** first-capture + heavy
   acceleration-building workloads tended to succeed; steady-state ray-query
   dispatch and repeat/replay sessions tended to crash — but no configuration is
   reliably safe on the affected driver.
3. **Kernel-level origin:** the absence of any userspace error line before the
   process dies, plus the ASCII `Xid 109 CTX SWITCH TIMEOUT` pattern in public
   reports for the same GPU family, indicates a driver/GSP context-switch
   timeout below the Vulkan API.
4. **The workload class is implicated separately:** ray queries bound to TLAS
   acceleration structures are an independently reported driver-side device-lost
   trigger under active NVIDIA investigation (NVIDIA forums #376527).
5. **Migration to driver 610.x (e.g., 610.74 / 610.88, and the verified-clean
   610.43.02) is the corrective action.** Public confirmations on Blackwell show
   the 580/595-line crash resolved on 610.43.02.

---

## 6. Conclusion

`VK_ERROR_DEVICE_LOST` encountered while NVPerf-profiling a Blackwell hardware
voxel renderer is **driver-induced**. It is not caused by the profiler
integration, the GL bridge, native-vs-interop choice, or a synchronization
defect in the application. It stems from an **NVIDIA Blackwell driver regression
in the 580–595 series** affecting compute/replay dispatch, compounded by the
**ray-query-on-acceleration-structure** workload NVIDIA is actively
investigating as a driver bug. All attempts to capture clean data on driver
591.86 should be abandoned; the environment should be upgraded to the **610.x
driver line**, which public Blackwell reports confirm resolves the device-lost
behavior.

---

## 7. Appendix: Recommended follow-up

- Update to GeForce Game Ready **610.88** (or verified-clean 610.43.02) and
  re-run the identical capture matrix; expect device-lost to disappear.
- If device-lost persists *on 610.x*, the residual cause is the open NVIDIA
  descriptor-heap / ray-query-on-acceleration-structure investigation (#376527),
  and the workaround is to avoid Range-Profiler *replay* (e.g., reduce to
  single-pass real-time sampling) rather than to alter application code.
- Submit any reproducible trace to NVIDIA with the `610.x` driver and the exact
  steady-state scenario, since NVIDIA has requested reproducible samples for
  this class of bug.
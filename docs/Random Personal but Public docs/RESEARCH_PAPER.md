**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# VoxelR: NvPerf Vulkan SDK GPU-Profiler Integration and the Diagnosis of a Memory-Latency-Bound Ray-Tracing Path

**Series:** VoxelR Performance Research
**Platform under test:** RTX 5070 (Blackwell), GB205, Vulkan 1.2 via LWJGL 3.4.1, JNA
**Subject:** Real-time ray-traced voxel renderer at 2560×1440, BVH fully built (428k nodes, 20M AABBs, no LOD)
**Date:** 2026-09-03

---

## Abstract

VoxelR is a Minecraft-class voxel renderer that replaces the rasterization pipeline with a ray-traced
acceleration-structure path. This paper documents (1) the integration of the NVIDIA Nsight Perf (NvPerf)
Vulkan SDK as an in-mod GPU hardware profiler, (2) the family of native-level bugs encountered and how each
was diagnosed and fixed, and (3) the steady-state performance analysis that the profiler then made possible.

The analysis establishes that, with the BVH fully built (`[query]` compute ray-query path, 2560×1440, ~3.7M
rays/frame), the GPU is **memory-latency bound, not throughput bound**. The RT cores sit at ~31% utilization,
the shading pipes are nearly idle, and the number of active issue events per frame (~7.8×10^5) is roughly an
order of magnitude below the ray count — i.e. warps spend most of their time stalled on VRAM loads
(`smsp__average_warp_latency_per_inst_issued ≈ 1.3`, `smsp__warps_issue_stalled_long_scoreboard ≈ 4.9×10^6`).
This points to a deficiency in *memory-level parallelism (MLP)* and resident-warp concurrency, not raw
compute capacity. Two concrete optimization levers follow: eliminate redundant TLAS re-traversal in the
refinement stage, and raise concurrent in-flight rays to hide traversal latency.

---

## 1. Introduction

### 1.1 Motivation

A classic rasterizer draws polygons. A voxel world of the scale VoxelR targets has no polygons to speak of —
it has an enormous number of discrete blocks. The ray-traced approach inverts the cost structure: instead of
rasterizing millions of triangles, the GPU answers *distance queries* against an acceleration structure. This
is why VoxelR sustains ~550 FPS at 2560×1440 with a 428k-node / 20M-AABB acceleration structure and no LOD —
a workload that a conventional (Sodium-style) rasterizer would struggle with even on far stronger hardware.

Quantifying *why* and *where* the GPU is inefficient is the job of a hardware profiler. The commercial answer
(Nsight Graphics / Nsight Compute) is an external application; for this project we needed an **in-process**
profiler that runs inside the mod, captures on demand, and reports raw GPU performance counters back to the
mod itself. The NVIDIA NvPerf SDK exposes exactly that via the Vulkan Queue profiler.

### 1.2 System

| Component | Value |
|---|---|
| GPU | RTX 5070 (GB205, Blackwell) |
| CPU | AMD Ryzen 7 9700X |
| API | Vulkan 1.2 (LWJGL 3.4.1) |
| Foreign-interface | JNA (Java Native Access) |
| Profiler | NvPerf Vulkan SDK (`nvperf` redist) |
| Render path | Compute ray-query (`GL_EXT_ray_query`, `[query]`) |

---

## 2. SDK Integration: How the Profiler Was Added

### 2.1 The NvPerf Vulkan Queue Profiler Model

The NvPerf Vulkan SDK profiles GPU work *on the queue* through a session/pass model:

1. **`NVPW_InitializeHost`** — load the host-side `nvperf_grfx_host.dll`.
2. **`NVPW_InitializeTarget`** + **`NVPW_VK_LoadDriver`** — load the client target library and bind it to the
   active Vulkan driver/loader.
3. **Device enumeration** — `NVPW_VK_Device_GetDeviceIndex`, `NVPW_Device_GetNames` to obtain the chip name
   (e.g. GB205) that selects the correct metrics file.
4. **Metrics evaluation** — `NVPW_MetricsEvaluator_...` maps readable metric names
   (e.g. `rtcore__throughput`) onto (a) a metric type (count / ratio / throughput), (b) a metric index, and
   (c) the set of underlying **raw hardware counters** that must actually be sampled.
5. **Raw counter config** — `NVPW_RawCounterConfig_AddRawCounters` requests the individual hardware counters
   (`NVPW_RawCounterConfig_BeginPassGroup`).
6. **CounterDataBuilder** — `NVPW_CounterDataBuilder_*` computes the *prefix* for the counter-data image and
   the image + scratch buffer sizes.
7. **The session itself** — `NVPW_VK_Profiler_Queue_BeginSession` → many frames of
   `..._Queue_BeginPass`/`..._Queue_EndPass` → `..._Queue_DecodeCounters` → `..._Queue_EndSession`.
8. **Evaluation** — `NVPW_MetricsEvaluator_EvaluateToGpuValues` converts the raw counter image back into the
   readable metric values.
9. A background thread (`nvperf-spgo`) continuously calls
   `NVPW_VK_Queue_ServicePendingGpuOperations` to service the SDK's deferred GPU bookkeeping.

Each *pass* re-runs the traced frame once; the 9 requested metrics require **9 passes** to sample (different
raw counters land on different SM/L2/DRAM hardware domains and cannot all be read in a single traversal).

### 2.2 The Number of Passes

The metrics split across the domains into **9 passes** (`sNumPasses = 9`). Each pass re-submits the same frame
under the profiler; the values are then averaged/merged across passes to form a single coherent metric set.

### 2.3 Range Markers

To profile only the mod's Vulkan work (and not the whole Minecraft frame), the profiler pushes a `"frame"`
range-marker command buffer before the frame's submits (`..._CommandBuffer_PushRange`) and pops it after
(`..._CommandBuffer_PopRange`), so the counters measure exactly the RT scene's dispatch.

### 2.4 Trigger / Cooldown

Capture is triggerable on demand (F12), gated by a 2-second cooldown so the profiler + queue can settle fully
between sessions.

---

## 3. Bugs Encountered and Their Diagnosis

The integration was a long chain of native-level failures. Each is listed with its symptom and fix.

### 3.1 Bootstrap / JNA structure lifecycle

- **`NVPA_Bool` defined as `boolean`** — JNA's default `boolean` is 4 bytes on Windows while the SDK's
  `NVPA_Bool` is a single byte; passing 4-byte fields where the SDK expects 1-byte produced memory
  corruption / status errors. **Fix:** type the field as `byte`.
- **Nested JNA structures not auto-written** — several SDK calls receive a child struct via a `pOptions`
  / `pRequests` pointer field; JNA does **not** auto-write a nested `Structure` whose pointer is passed to
  native through another struct's pointer member, so the native side saw all-zero fields (`NULL` prefix)
  → *Invalid memory access*. **Fix:** hand-build the child descriptors in a raw `Memory` block and keep the
  backing memory alive for the duration of the call (`keepAlive` list).

### 3.2 Raw counter name resolution (status=8)

- Feeding readable metric names directly into `AddRawCounters` returned **status=8**. The SDK requires the
  *hex* raw-counter identifiers, which only the `MetricsEvaluator` can produce. **Fix:** use
  `NVPW_MetricsEvaluator_ConvertMetricNameToMetricEvalRequest` /
  `GetMetricRawDependencies` to resolve each readable name into its underlying raw dependence names, then
  add *those* to the config. Names that fail to resolve are skipped gracefully and logged.

### 3.3 Metric name discovery

- Choosing metric names by guessing proved fragile — some names (e.g. an attempted achieved-occupancy
  `sm__warps_active.avg.pct_of_peak_sustained_active`) resolved but were **not** honored as a ratio by this
  SDK build, silently falling back to a raw count (so the "percentage" column printed a raw count). **Fix:**
  added a `step1DumpMetricsNames` pass that dumps every evaluator-recognized metric name to a CSV + log,
  giving ground truth for which names and submetrics are actually usable, and constraining the candidate
  list to names that resolve with the intended type/submetric. (`smsp__average_warp_latency_per_inst_issued`
  resolves correctly as a ratio with submetric 20 / PCT_OF_PEAK_SUSTAINED_ELAPSED.)

### 3.4 SPGO deadlock

- The background `nvperf-spgo` thread blocked in
  `NVPW_VK_Queue_ServicePendingGpuOperations` (parameterised to block until `EndSession`). A naive loop
  entangled the thread with session teardown. **Fix:** parameterise the call to return on session end and
  drain final pending GPU ops after the session ends.

### 3.5 Repeated-capture native crash (the "second capture dies" bug)

- **Symptom:** the *first* capture always succeeded; the *second* capture crashed with a native access
  violation (process exit `0xcfffffff`) during the second session's pass-2 decode, with no Java stack trace.
- **Diagnosis (from crash dumps):** the `nvperf-spgo` teardown was ordered incorrectly and joined with only a
  fixed 1 s timeout. During the first capture's teardown the SPGO thread re-entered
  `ServicePendingGpuOperations` against the *already-ended* session (a spurious `status=19` in the log), and —
  more critically — if the thread did not exit within the 1 s join window, session memory was freed while the
  thread was still executing inside the SDK. The resulting use-after-free corrupted the SDK's internal state
  and surfaced on the *next* capture.
- **Fix:** (a) set `spgoRunning = false` **before** `EndSession` so the thread exits immediately when
  `EndSession` unblocks it (no re-entry against the ended session); (b) replace the single 1 s `join` with a
  **polling 8 s join** that blocks until the thread is genuinely dead before any session memory is freed; and
  (c) run a final non-blocking drain after the loop so leftover GPU ops flush before teardown. Verified: three
  consecutive steady-state captures completed cleanly with `EndSession status=0`.

### 3.6 Unrelated startup crash (jemalloc) — worth separating

- A *separate* crash signature (also an access violation) appeared ~6-7 s after launch, *before* any capture,
  inside `jemalloc.dll` while freeing a JNA `Struct` during `VulkanCore.doInit()`. This is a
  **startup/init-time** foreign-allocation issue, distinct from the capture bug, and must not be conflated
  with the profiler work.

---

## 4. Steady-State Analysis: What We Just Found

### 4.1 Conditions

- BVH **fully built and steady** (`sections=428711, pending=0, aabbs=20.2M`, `blasUsed=1373MB`).
- Render path: **compute ray-query** (`[query]`), 2560×1440 → ~3.69×10^6 rays/frame.
- Two reproducible captures (10:25:14 / 10:25:21), all 9 passes + drain clean.

### 4.2 Metric readings (steady state)

| Metric | Value | Interpretation |
|---|---|---|
| `frame` (GPU, submit+drain) | 2.64 / 2.68 ms | host-visible submit+wail-idle over-estimate |
| `rtcore__throughput` | 30.9% / 30.8% | RT cores ~31% busy — large idle headroom |
| `smsp__average_warp_latency_per_inst_issued` | 131.7% / 133.9% | ~1.3 cycles stall per issued instruction — memory-latency dominated |
| `smsp__warps_issue_stalled_long_scoreboard` | 4.9×10^6 | dedicated VRAAM-load stall counter, high |
| `smsp__issue_active` | 7.78×10^5 / frame | active issue events — **~0.2 per ray** |
| `sm__inst_executed_pipe_alu` / `fma` | 1.77×10^6 / 4.84×10^5 | shading pipes nearly idle |
| `sm__inst_executed_pipe_adu` | 3.5×10^4 | essentially no address-unit work |
| `sm__inst_executed_pipe_aluheavy` | 8.9×10^5 | moderate |
| `lts__t_bytes` | 3.7×10^6 | modest L2 traffic |
| `dram__bytes` | 4.7×10^6 | low DRAM traffic — **not bandwidth-bound** |

### 4.3 The core finding: memory-latency bound, starved for concurrency

Taken together:

- **RT cores at ~31%** and **shading pipes idle** → the GPU is *not* throughput-saturated.
- **Low DRAM/L2 traffic** → *not* bandwidth-bound.
- **`long_scoreboard` stalls high + warp-latency-per-inst ~1.3 + `issue_active` ~0.2/ray** → the dominant cost
  is **waiting for VRAM loads** on dependent BVH-node and candidate fetches, with too few resident warps and
  too little memory-level parallelism to hide it.

A key correction during the analysis: at 2560×1440 the workload is **~3.69M rays**, not 512×512 (262k). That
makes the concurrency picture more severe — ~0.2 active issues per ray means most warps are stalled, not
issuing, despite an abundance of in-flight work.

### 4.4 Why the 550 FPS host frame exceeds the GPU busy time

The `frame` value is measured as `vkQueueSubmit` + `vkQueueWaitIdle` (a full queue drain), so it overstates a
clean per-frame GPU time and can include queued/background work and the profiler's own marker buffers. The
on-screen ~550 FPS (≈1.8 ms) is CPU/render-thread paced while the GPU is only intermittently busy — again
consistent with the GPU being latency-bound rather than saturated.

---

## 5. Implication for Optimization (the recorded levers)

Because the bottleneck is MLP / concurrency, not compute, the following are the highest-value targets:

- **Lever B — remove the redundant TLAS re-traverse.** The primary ray's refinement stage
  (`while (bestT < uMaxDist) { ... rayQueryInitializeEXT(...) ... }`) re-initializes and re-walks the whole
  acceleration structure on every improvement. Each re-walk is repeated dependent BVH traversal, multiplied
  across all ~3.7M rays. Eliminating or bounding it is *pure eliminated work* with no occupancy trade-off.
- **Lever A — raise resident in-flight rays.** Have each thread carry multiple independent rays/traversals
  and interleave them, so the SM has enough concurrent work to hide the ~1.3-cycle-per-instruction latency.
  With RT at 31% and shading pipes idle, this is expected to move both `rtcore__throughput` and the stall
  counters simultaneously.

These levers are also the architecture that lets subsequent features (transparency, secondary effects,
compositing) ride the still-idle shader/RT capacity without dropping the frame rate — the shading work is
instruction-bound, whereas the current bottleneck is latency, not instructions.

---

## 6. Conclusion

The NvPerf Vulkan SDK is now a functioning in-mod hardware profiler after resolving a long chain of native
integration bugs — from byte-width layout errors and missing `autoWrite` of nested JNA structs, to raw-counter
name resolution (status=8) and a subtle, non-deterministic use-after-free that killed the *second* capture.
With the profiler stable, the first rigorous steady-state measurement shows VoxelR's ray-traced path on the
RTX 5070 is **memory-latency-bound at ~31% RT utilization with idle shading pipes** — there is substantial
headroom, and the correct next step is to eliminate redundant BVH traversal and increase in-flight ray
concurrency rather than to reduce compute work.

---

## Appendix A: Reproducible steady-state data

```
10:25:14  frame=GPU 2.643 ms, rtcore__throughput=30.91%,
          smsp__warps_issue_stalled_long_scoreboard=5.000e+06,
          lts__t_bytes=3.711e+06, dram__bytes=4.463e+06,
          sm__inst_executed_pipe_alu=1.774e+06, fma=4.842e+05,
          adu=3.481e+04, aluheavy=8.863e+05,
          sm__warps_active=4.976e+07,
          smsp__average_warp_latency_per_inst_issued=131.73%,
          smsp__issue_active=7.781e+05

10:25:21  frame=GPU 2.681 ms, rtcore__throughput=30.80%,
          smsp__warps_issue_stalled_long_scoreboard=4.931e+06,
          lts__t_bytes=3.749e+06, dram__bytes=4.709e+06,
          sm__inst_executed_pipe_alu=1.774e+06, fma=4.842e+05,
          adu=3.481e+04, aluheavy=8.862e+05,
          sm__warps_active=4.993e+07,
          smsp__average_warp_latency_per_inst_issued=133.91%,
          smsp__issue_active=7.781e+05
```

## Appendix B: Key source locations

- Profiler integration: `src/.../vk/NvPerfProbe.java` (session, passes, teardown at the SPGO block)
- Ray-query compute shader (hot path): `src/.../vk/VkRTScene.java` (`compileRayQueryModule`, `main()`
  refinement loop at ~line 3691)
- Dispatch / trace size: `src/.../vk/VkRTScene.java` (`traceW/traceH`, `vkCmdDispatch`)

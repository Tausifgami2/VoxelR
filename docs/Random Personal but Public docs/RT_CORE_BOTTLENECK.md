**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# VoxelR RT Core — Bottleneck Analysis & Test Plan (Shareable)

**Author**: VoxelR dev + collaborator
**Status**: Work in progress — reading for a "does RT have potential?" decision
**GPU**: RTX 5070, 12GB
**Game res**: native 1440p (no upscaling intended)
**Context**: VoxelR is a Minecraft-style voxel renderer on Fabric. It has a proven
compute **DDA** renderer (full textures, lighting) doing **~230 fps at 120 chunks**,
and we are validating a Vulkan **hardware ray-tracing** (RT core) replacement to see
if/when RT cores can beat the DDA.

---

## 1. The two renderers (only one runs at a time)

| | DDA (current game renderer) | RT (experimental, this doc) |
|---|---|---|
| How it finds blocks | Software grid march (`voxel.comp`): cheap integer steps to first solid cell, then stop | Vulkan ray query against a BVH of AABBs (one box per solid block) |
| Textures | Full atlas textures + tints + AO | Flat per-block color LUT (placeholder) |
| Measured | **~230 fps @ 120 chunks** | **~400 fps @ 14 chunks** (512×512 internal) |

The RT renderer is a *proof that RT cores can find blocks*. It is NOT yet textured.
The goal of this test is: **what is the theoretical ceiling of the RT path when
tuned correctly**, because the DDA already beats the current RT build.

---

## 2. The bottleneck we hit (root cause)

**Symptom**: RT at only 512×512 (262,144 rays/frame) and 14 chunks sits at
**~400 fps**, while the hardware should be nearly idle at this ray count. NVIDIA
lists the RTX 5070 at ~94 RT TFLOPS, but that is the RT-core throughput spec, not
a measured ray-box ops/s figure — don't read it as a per-AABB rate.

**Cause A — non-opaque AABBs force shader verification of every candidate.**

Our BVH uses `VK_GEOMETRY_TYPE_AABBS`. In Vulkan, AABB geometry is *procedural /
non-opaque by default*, which means:

1. The RT core traverses the tree very fast and reports EVERY box the ray might
   overlap as a **candidate** (logged `cands/ray ≈ 21–25`).
2. Per the spec, for AABBs the driver does **not** give a valid intersection T —
   the *shader* must re-test each candidate (slab test) + load box/block metadata
   from memory.
3. Because candidates are not opaque, traversal cannot early-terminate at the
   nearest hit — it walks the whole thing.

Result: per ray the shader does ~22 memory loads + math even for a ray that hits
terrain at distance 3. That is **memory-latency + branch-divergence bound**, not
RT-core bound. The RT cores finish their traversal in microseconds and sit idle
waiting for the CU cores to chew through verification work the API forced on us.

**Cause B — empty space is inside the boxes.**

Even when a ray misses everything (sky rays), the candidate loop still enumerates
the boxes it passed near. So ~97.5% of the per-candidate work is wasted empty-space
churn.

**Measured data (from `latest.log`)**:

```
frames=13440 rays=3523215360 cands/ray=21.927 hits/ray=0.594
frames=14400 rays=3774873600 cands/ray=22.313 hits/ray=0.601
```

- rays/frame = 262,144 (512×512) — confirmed.
- candidates/ray ≈ 22 → **~5.8M candidate verifications/frame**.
- hits/ray ≈ 0.60 → only 60% of rays even hit; the other 40% waste all candidate
  work (Cause B).

---

## 3. Why we believe the ceiling is high (the theory)

- The RT core's fixed-function traversal **does** intersect the ray against each
  box — it must, to decide whether to report it. So the traversal hardware is real;
  the bottleneck is the verification work, not the traversal.
- Vulkan only forces shader verification because non-opaque geometry might be
  see-through (alpha/transparency), which hardware can't decide. **If geometry is
  flagged `force-opaque`, the spec says the candidate is "immediately confirmed as
  a valid hit"** and traversal can terminate at the nearest hit — exactly like
  triangles.
- "Opaque" here does NOT mean "solid vs air". It means "the driver may auto-confirm
  a hit without asking the shader". In a voxel world ~90% of blocks are opaque, so
  force-opaque is the *correct* flag, not a hack.
- Conclusion: **most of our 400 fps limit is NOT the RT cores — it's the API's
  non-opaque verification tax that we enabled by using un-flagged AABBs.**

---

## 4. The experiment (what we are about to run)

**Change**: flag every AABB instance `VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR`
in `VkRTScene.rebuildTlas()`, and switch the trace shader to a committed-hit path
using `gl_RayFlagsTerminateOnFirstHitEXT` so traversal stops at the nearest opaque
hit, with the old slab-test kept as a fallback.

**What this tests**: "If the RT cores get their desired environment (opaque
nearest-hit geometry), what fps do we get at N resolution?" That is the
**theoretical ceiling** for the all-AABB approach.

**Metrics to record** (read from the existing stats log):
- `cands/ray` — expect **~22 → ~1–3** if early termination works on the 5070.
- `fps` at fixed 512×512 then at 1080p/1440p internal.
- Visual artifacts: water, glass, leaves will now render as solid surfaces (known
  trade-off; handled later by marking only those non-opaque).

**Expected outcomes**:
- Good ($\rightarrow$ candidates ≈ 1–2, fps rises a lot): the whole cost was the
  verification tax. Next step = raise internal resolution to native 1440p and/or add
  per-section AABBs for empty-space skip.
- Bad ($\rightarrow$ candidates stay ~22 or artifacts appear): NVIDIA driver does
  not early-out on opaque AABBs for ray queries → we switch to **triangles** (next
  section) or to per-section AABBs + software DDA.

---

## 5. The alternative if force-opaque AABBs don't pay off: triangles

With `VK_GEOMETRY_TYPE_TRIANGLES`, the RT core computes the actual intersection in
hardware and (for opaque triangles) auto-confirms the nearest hit — full 94T speed,
shader involved only for the committed hit, no per-candidate re-verification.

**Q: are opaque and non-opaque triangles both tested by RT cores?**
Yes. The intersection test itself always runs in the RT core for both. Opacity only
changes the next step:
- **opaque triangle** → auto-confirm nearest hit, terminate traversal (no shader);
- **non-opaque triangle** → RT core still finds the hit, but the driver asks the
  shader "keep or discard?" (one quick check per candidate, not a re-test).

So a triangle geometry never needs a software re-implementation of the math —
the shader just confirms/rejects candidates. That is the fundamental difference vs
AABBs (which default to full shader verification).

Trade-off vs AABBs:
- Larger BLAS (12 triangles/block, or fewer with visible-face extraction).
- Cleaner hit data (primitive → block id directly; the `+dir*0.05` nudge becomes
  unnecessary).

---

## 6. How to reproduce / verify yourself

1. Set `rtApi = "vulkan"` and a sane `rtMaxDist` in `voxelr.toml`.
2. Run, teleport to a terrain area, read `RT stats:` lines from
   `logs/latest.log`.
3. Report: `cands/ray`, `hits/ray`, and fps (log frame counter deltas over 30s).
4. Compare with the DDA build at the same render distance.

**Resolution test (`rtTestRes` in `voxelr.toml`, new)**: set it to 512 (base),
1024, 2048 — the trace dispatches that many rays/frame over the *same* 512×512
stored view. If fps stays flat while `rtTestRes` doubles, fps is **host-bound**
(vkQueueWaitIdle + GL overlay + MC render thread), not RT-core bound. If fps
drops proportionally, the cores are the limit and the per-ray win from
force-opaque matters.

Relevant files:
- `src/main/java/net/balancinglight/voxelr/vk/VkRTScene.java` — scene, AABB build,
  TLAS, ray-query shader (all RT logic).
- `src/main/java/net/balancinglight/voxelr/vk/VkInteropTest.java` — 512×512 VkImage
  → GL texture overlay.
- `src/main/java/net/balancinglight/voxelr/config/VoxelRConfig.java` — `rtApi`,
  `rtMaxDist`, `vkDebugTest`.
- `src/main/resources/assets/voxelr/shaders/program/voxel.comp` — the DDA march
  (the one to beat).

---

## 7. Findings so far (log of changes/progress)

1. Fixed RT image upside-down (removed `ndc.y = -ndc.y`; row 0 = bottom matches DDA).
2. Fixed "mostly void" by nudging the hit point forward before reading the block
   (`hitPos + dir*0.05`) — hit was on the block's own AABB boundary, stepping back
   read the empty cell in front.
3. Removed `coherent` from stats buffer + batched the per-candidate atomic into a
   single add → big fps jump (60-90 → ~400).
4. Gated DDA-only per-frame work (light computation, spatial index) so the RT path
   doesn't waste the frame.
5. Made ray max-distance configurable (`rtMaxDist`, was hardcoded 2000 → 256)
   — minimal visual change, small perf gain (candidates stayed ~22 because the
   world fits within 256 blocks anyway).
6. **Now**: forcing AABBs opaque + TerminateOnFirstHit (this test) → **`cands/ray`
   dropped ~22 → ~0.64 (~34× less shader work), fps unchanged (~373)**. This
   proves the RT trace was *never* the fps cap at 512×512 — the wall is the
   per-frame host pipeline (vkQueueWaitIdle + GL overlay + MC render thread).
7. Added `rtTestRes` (config) to over-dispatch rays to prove host- vs
   RT-core-bound.

---

## 8. Next steps after this test (ordered)

1. Measure the force-opaque result (Section 4).
2. If it works: raise internal resolution toward native 1440p; consider
   per-section AABBs to skip empty space even for sky rays.
3. Handle genuine see-through blocks (water → solid slab ok; glass/leaves → mark
   those few non-opaque only, they pay the tax alone).
4. Add real textures (UV sampling from the atlas) to replace the flat LUT.
5. Final decision gate: RT fps at 120 chunks + native res + textures vs DDA's
   230 fps — whichever wins becomes the march.

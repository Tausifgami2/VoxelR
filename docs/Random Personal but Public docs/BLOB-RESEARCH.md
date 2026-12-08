**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# The Blob — VoxelR Vulkan RT Artifact Investigation (LIVE)

**Perf status (2026-08-30, LATEST):** **650-700 fps with the blob fix active** (up from
300-350, and *above* the pre-blob-hunt "600 fps" we remembered). The fps gap was
NEVER the fix — it was the diagnostics tower still compiled into the hot path:
(a) 6 unconditional same-address `stats.uCamX/uCamY/...` global stores per ray (~2M
same-cacheline writes/frame), moved into the one-shot dump latch; (b) the raw `uBlockData`
read per hit (fed only the seam counter), now skipped when `rtNoStats:true`. After
removing those two, the perf-mode hot path ≈ the pre-diagnostic reference (`as reffernce\`,
structurally identical: phase-1 bound + bounded refinement) PLUS only the fix tax: 2 box-pool
reads + 1 slab verify per hit and the ~1% pool scan. Reference vs fixed build compared in
§12.

**Status (2026-08-30):** **FIXED — blobs are gone.** `grid=` mismatch collapsed
from 1.08% (136/12641) to ~0.007% (~1/13600), and we visually confirmed zero blobs
in the post-fix run. The winning mechanism: **pool-owner re-commit** — `bestT` is provably
the true first-solid distance (the reference DDA agrees to the exact float on every line),
so when the driver's `prim` maps to the wrong pool row, the shader scans the slot's pool
for the ONE box whose slab-t equals bestT and re-derives block/cell/face from it. All
post-fix dumps show `HIT:t=bestT` with `frT==dist`. See §11 for the evidence chain and
remaining (non-blocking) notes.

**Status (2026-08-30):** blob divergences are **deterministic in place**
(`grid=136/12641 ≈ 1.08%` per frame, byte-identical at a static camera) — NOT a
publish/churn race in steady state. New always-on `RT BLOB-DUMP` evidence shows the
section meta is coherent (shader == host on `slot=609 pool base=22856/155`) while the
shader's box-pool reads at the same index appeared to differ per frame — a signature of
**two blob rays racing the old non-atomic `uMisLatched==0` latch and MIXING their dump
fields**, not real incoherence. Fix deployed 2026-08-30: atomic latch (`atomicAdd(...)==0`)
so exactly one ray owns the snapshot. A clean single-ray dump will split the remaining
branch: coherent-ray-but-wrong-prim (real mapping bug) vs stale box-buffer view (hand-off
bug).

**Status (2026-08-28):** the `prim→box` theory is **CONFIRMED — the blob IS
wrong-cell rays.** Two new diagnostics land it:

1. **Grid mismatch counter** (`grid=M/N`): every 16th ray across the whole frame is run
   against the reference `ddaRef`; M/N (~0.5–0.9%, e.g. `136/14560`) resolve to a
   DIFFERENT cell/block than ground truth. That small scattered fraction is exactly the
   "small but many blobs" we described.
2. **Per-ray magenta paint**: every ray whose cell/block disagrees with the reference is
   painted magenta. We see **the blob area shows pink** → the blobs ARE the
   wrong-cell rays, confirmed visually, no aiming needed.

The earlier "box[base+bestPrim] re-probe flag=2" was **tautological** (re-testing the exact
box that PRODUCED bestT must of course agree) and did NOT exonerate the theory — it could
never catch a wrong ray, because the winning box is chosen from that same box. Per-pixel
probes only ever inspected one ray at a time and couldn't sample the ~0.5% blob population.

**The earlier "box hundreds of blocks from the hit" was a PROBE ARTIFACT:** the `box=` field
prints `uRfBMin*`, which are overwritten by EVERY `considerCandidate` call including the
**down-probe** (which runs and writes its own winning box), so `box=` showed a stale/wrong
box. It was never evidence against the hit.

**Root cause (CONFIRMED this session):** a ~0.5–0.9% minority of rays resolve to a
DIFFERENT cell/block than the reference `ddaRef` ground truth. These are the "small but
many" blobs; they paint magenta when diffed per-ray. All prior single-pixel probes missed
them because they only inspected ONE ray per frame and could never land on the rare wrong
ray. The mechanism is on the hit/`prim→box` path (wrong-cell rays), now being narrowed to
exactly which step (wrong slot, wrong prim index, or wrong box bounds for the rare ray).

Face theory (earlier sessions) and:

---

## 1. Executive Summary

The "blob" is a camera-attached, stretched/wrongly-textured region in the Vulkan
ray-traced image. The evidence chain over many sessions:

1. Block sampling exonerated (`rtNoSample`): blob persists with block reads disabled.
2. Not a texture/UV/atlas bug: blob persists with flat LUT colors.
3. Not specific to the TLAS path alone: an early full pool-walk still blobbed (shared data).
4. **The break is the `prim → uBoxPool` mapping.** With clean in-bounds instrumentation
   we proved: block id resolves CORRECTLY (RT = raw = reference DDA all agree), slot is
   valid (`inSlot=1`), box is valid, but the **face** from slab-testing `box[prim]` is
   wrong (`cFace=4` vs reference DDA `face=5`), and `onFace=0` (the hit point is NOT on
   `box[prim]`'s face).
5. A worker-buffer bug in our own instrumentation (stats SSBO `range(96)` + 192 B buffer
   vs probe offsets up to 260) produced false "shader reads zero" signals for several
   frames; that bug is **fixed** and the real data now confirms the face mismatch.

The block that a ray resolves is right; the surface normal/face it shades with is wrong
on blobby rays → wrong atlas face-U/V → the stretched "blob" texture artifact (and in
some cases a wrong inset axis → wrong cell).

---

## 2. Symptom Catalog (verbatim report)

- "Blanket"/"overlay blob" stretched-texture region where the player stands.
- **During BVH/TLAS build: blobs rapidly change location**; once built they become
  static at fixed world positions.
- Placing a block in the area triggers an update → blobs **move / change shape** again
  (rebuild re-orders primitives).
- Static at the same world positions after restart **at the same render distance**
  (deterministic given the same AABB set). Different render distance → different AABB set
  → blobs at different places.
- Change shape with the player's head position / view.
- Cured when affected sections leave the render radius and come back.
- Renders with the texture of the region it covers (same section slot).

The "moves during build / freezes when built / re-moves on block place / deterministic
per render distance" pattern is exactly what a **deterministic but build-sensitive
AABB primitive-index mapping** does: any rebuild that re-inserts/re-orders AABBs shifts
the box each `prim` resolves to.

---

## 3. Data Flow

```
world-gen/client thread ── ingestChunk → node.setBlock×4096 → compactUniform
                                                              → node.markDirty
render thread:
  uploadDirtyNodes → ssbo upload + onNodeChanged → pending
  buildDirtySections (pass 1..5):
    buildBoxes(sb) = box list (single source of truth)
    → writeAabbs (24 B/box staging → device copy)         [BLAS input]
    → appendBoxesToPool (32 B/box, grow-only, base saved) [pool input]
    → allocBlockSlot → meta[slot] = {origin, boxBase, boxCount} + payload upload
    → create BLAS (per section) → submitAndWait → swap
  rebuildTlas: instances {transform, customIndex=slot} → TLAS
trace shader (query mode), per pixel:
  rayQuery over TLAS → candidates {slot=customIndex, prim=primitiveIndex}
  → considerCandidate: verify against uBoxPool[boxBase+prim] (slab test) → bestT
  → sampleBlock: hitPos → clamped local cell → block id
  → shadeBlock: block id → LUT/flat OR atlas UV (fract(hitPos)) → shade; face affects UV
```

---

## 4. Confirmed Findings (this session — clean, in-bounds instrumentation)

With the stats SSBO extended to 288 B and the descriptor range corrected to the whole
buffer, the probes finally returned REAL data. Representative lines:

```
REF:cell=3775 face=5 blk=259 t=83.62 primBlk=259 ... box=[-292,67,-102]-[-291,69,-98]
cPrim=125 cFace=4 inSlot=1 pool=9481/153
```

Reads as:
- `c:block=259`, `primBlk=259` (RT raw), `REF blk=259` (reference DDA) — **all agree.**
  Block ID resolution is CORRECT in the agreeing cases.
- `inSlot=1` — the hit point IS inside the section's world volume (slot identity valid).
- `box=[-292,67,-102]-[-291,69,-98]` — a valid, tight box; `pool=9481/153` with
  `cPrim=125 < 153` (in range).
- **`cFace=4` vs `REF face=5` was NORMAL, not a bug** — `bestFace`/`cFace` is the boxHit
  ENTRY face (`d.z>0?4`, entering the -z side), while `REF face` from `ddaRef` is the
  EXIT face (`lastFace`, step.z>0 → 5). They are opposite by design. **The face is not
  the bug.** (Confirmed by the failed face-override test.)
- **`onFace=0` is the REAL anomaly** — for many committed rays the reported winning box's
  surface does NOT contain the committed hit point. In frame-480: box `[-446,79,-129]-
  [-445,80,-128]` (y∈[79,80]) but `hitPos.y≈75`; `onFace=0`. That means `bestT`/`hitPos`
  do not lie on the winning `box[base+bestPrim]`.

### Root cause (CONFIRMED 2026-08-28 — wrong-cell rays on ~0.5–0.9% of rays)
`rayQueryGetIntersectionPrimitiveIndexEXT` (the driver's AABB `prim`) does not reliably
index our `uBoxPool`. On a small minority of rays `prim` maps to a box that the ray does not
actually hit (ordering/identity mismatch between the BLAS geometry and the pool), so the
committed `bestT`/`hitPos` resolves to the WRONG cell/block. Confirmed by two independent
diagnostics: (a) the grid mismatch counter (per-16th-ray `ddaRef` diff → ~0.5–0.9% wrong),
and (b) painting every wrong-cell ray magenta → we see pink exactly on the blobs.

- **A full-frame per-ray `ddaRef` diff is now the trusted ground-truth oracle.**
- The face theory and the "onFace=0" reading were red herrings; the block id often came out
  right only because a wrong hit can still land near the correct 1×1 cell.
- Exact sub-mechanism to be named next: is `prim` wrong (ordering), or is `bestSlot` right
  but the pool box for `prim` wrong (append ordering), for that rare ray?

---

## 5. Fix Attempt & Revert (2026-08-28) — face theory REFUTED

Attempted to derive the face from the ray's dominant axis instead of `boxHit` (to bypass
a suspected broken `prim→box` face mapping). **We saw blobs cover ~every
block** — a massive regression. Why it fails: for terrain viewed from above, the visible
surface is the TOP (+y) face, but a ray whose dominant axis is z or x (|z| or |x| > |y|)
gets forced to a SIDE face under the heuristic → every block's top surfaces mis-textured.

This conclusively proves `boxHit`'s slab-derived `bestFace` was correct and is NOT the
blob's cause. The override is REVERTED and redep​loyed (baseline restored).

Still valid this session (real bugs regardless of the blob): the stats SSBO was only
`range(96)`/192 B while probes wrote up to offset 260 → OOB UB → false zero reads. Now
288 B + `VK_WHOLE_SIZE` descriptor range + 288 B reset.

---

## 6. Hypothesis Timeline (how we got here)

1. Suspected greedy-merge / box-tightness mismatch → **refuted**: mode 3 (per-block
   1×1×1 AABBs) STILL blobbed. The break is upstream of box tightness.
2. Suspected block-id resolution bug → **refuted**: probes often agree block is correct.
3. Suspected slot identity (customIndex) bug → **refuted**: `inSlot=1`, host meta valid.
4. Suspected face/normal (from prim's box) bug → **REFUTED** by face-override regression:
   `bestFace` (boxHit entry face) is correct; `cFace` vs `REF face` differ only by the
   entry/exit convention. Face is NOT the cause.
5. **Current (CONFIRMED):** wrong `t`/`hitPos` from a broken `prim → uBoxPool` index
   mapping on a ~0.5–0.9% minority of rays → wrong-cell rays = the blobs. Nailed by the
   grid counter + per-ray magenta diff. Being narrowed to slot-vs-prim-vs-box-bounds now.

---

## 7. Ruled Out (complete list with evidence)

| Theory | Evidence |
|--------|----------|
| Presentation/re-present path | Blob persisted with re-present disabled |
| Fixed-range fog | Beige wall != blob; blob persisted without fog |
| Atlas/texture/UV sampling | Blob persists with flat LUT (1.3) and with block reads dead (1.10) |
| Block-id sampling | Blob persists with `uBlockData` dead |
| Generic texture/atlas bug | texel-exact on correct hits (0.2) |
| Interop/GL overlay mismatch | DIM check never fired; GL aliases same memory |
| Greedy-merge / box tightness | Mode 3 (per-block AABBs) still blobbed |
| Slot identity / customIndex | `inSlot=1`; host meta valid for reported slot |
| Block-id / cell resolution | RT block == raw == reference DDA (all agree on 259) |
| Shader `SectionMeta` binding broken | Was OUR `range(96)` UB; fixed, reads valid — not the cause |
| Build batch size | Unchanged result |
| AABB stride / alignment | 24 B BLAS / 32 B pool verified correct |
| Torn/mid-write snapshots (race) | Earlier claim; superseded |
| **Face / normal (boxHit, prim-derived)** | **REFUTED** — dominant-axis face override made EVERY block blob; boxHit `bestFace` was correct |

---

## 8. Next Steps / Verification

1. **DONE — theory confirmed.** Grid counter (`grid=M/N`, ~0.5–0.9% mismatches) + per-ray
   magenta paint (`ddaRef` diff). We confirmed the blob area shows pink → blobs are
   wrong-cell rays.
2. **NEXT — name the exact mechanism on a real wrong (pink) ray.** Make the single-ray
   probe fire on the FIRST mismatched ray each frame (gate the BOX-SOURCE diagnostic on
   `mis && firstMis-latch`), and dump for that ray: `bestSlot`, `prim` (driver),
   `box[base+prim]` bounds, whether the ray actually intersects that box (→ slots that
   don't), `bestT`, `sampleBlock` cell, and the reference `ddaRef` cell. This splits
   "wrong slot" vs "wrong prim index" vs "wrong box bounds for the prim."
3. **Then the fix** (still to decide by evidence): do NOT trust `prim`'s pool index —
   re-verify each candidate by scanning the slot's real boxes, or map via the hit cell, or
   fix BLAS-AABB-order to match pool-append-order.
4. Remove temp diagnostics (grid counter, magenta paint, probe dump) once fixed — keep the
   corrected stats SSBO (368 B, whole-range descriptor).

## 9b. Diagnostic tools now in place (this session)

- **Stats SSBO**: 368 B (92 uint), descriptor `VK_WHOLE_SIZE`, reset 368 B. Fields through
  `uGridRays`(offset 264) and `uGridMismatch`(268).
- **Grid counter**: every 16th pixel ×16th row that hits terrain runs `ddaRef`; counts
  rays and mismatches → `grid=M/N`.
- **Magenta paint**: every hit ray whose cell/block ≠ reference is painted magenta
  (applied AFTER shading so it shows; distinct from the red `block==0` paint).

---

## 9. Open / Minor Anomalies (non-blocking)

- `hitPos.y` historically read ~+0.7–0.8 off in some frames — consistent with a wrong
  hit `t` (wrong `prim→box`), which is the leading blob theory.
- The stats SSBO bug (range 96) had silently corrupted probes above offset 96; now fixed
  (288 B, whole-range).

---

## 10. Session 2026-08-30 — deterministic mismatch, read exonerated, atomic-latch dump

### What was tested this session
1. **Phase 2 unified read landed (`slab t/face` + box-derived `cell`/`block`).** Result:
   **blob count UNCHANGED** → the *read* is exonerated; the blob is upstream
   (hit / `prim→box` mapping). Kept in place (it is the correct algorithm regardless).
2. **Startup/steady-state stats run** (`rtNoStats:false`, static cam `(-132,166,-194)`):
   - rays ≈ 3.48M/frame; ~1.95 candidates/ray, ~0.9 hits/ray.
   - `grid=136/12641` ≈ **1.08% mismatch**, byte-identical EVERY frame at a static
     camera → deterministic in place, not a churn/race artifact. Blob population ≈ 1.08%.
   - `repair:seam=8534/12641` (67% of grid rays have raw-vs-final cell divergence) —
     structural seam counter, harmless.
3. **`uSeam` atomicAdd storm** was the 400→200 fps hit (fires per ray, ~1M/frame after
   Phase 2 because `rawBlock != block` fires structurally now). GATED to the 1/256
   grid-sample pixels → fps restored to ~300 WITH blobs.
4. **NEW always-on `RT BLOB-DUMP` logger** (postFrame): fires every frame `uMisLatched==1`
   even under `rtNoStats:true` (`redAir`=`block==0` latch). Cross-checks host meta row
   (`META_BYTES_PER_SLOT=32`, base@+16, cnt@+20) and host box-pool row
   (`(base+prim)*BOX_BYTES`, `BOX_BYTES=32`) against shader fields. Deployed 22:50.

### The smoking-gun lines (23:01, frames 2392–2397)
```
slot=609 prim=0 pool=22856/155   cpuMeta base/cnt=22856/155   (agree — meta coherent)
cpuBox=[-144.0,64.0,-192.0 -128.0,65.0,-176.0]  (constant, real 16×1×16 slab)
box=[...] changes EVERY FRAME at the same index → other real boxes ([-1188,79,606..],
      [-140,85,710..], [-773,114,660..], [-1000,134,438..], [-1235,77,1189..])
boxhit=HIT:t!=bestT  onFace=0  hitY=70–72 (not inside any box y-range)
ref:found=1 … t=95.23 == dist=95.23  (DDA AGREES on t, but ref cell=1958/blk=9 vs
      RT cell=166/blk=1, ref face=2 vs RT face=3)
```

**Reading:** a coherent host buffer can never show different content per frame at one
index → the old latch is a TOCTOU (`uMisLatched==0u` check then write; two blob rays
both pass, so the 26 dump fields are a MIX of two rays). The mix explains every
"impossible" value (meta/pool from ray B consistent, box/cell/ref from ray A). The same
two-rays-race ALSO explains the in-place deterministic 1.08% and our
"moves during build / freezes after" pattern (two overlapping sections' boundary rays).

**Fix deployed this session:** lock the latch with an atomic —
`needDump && atomicAdd(stats.uMisLatched,1u)==0u` → exactly ONE ray writes the fields
(jar 23:08). Next dump will be a single clean snapshot that splits the remaining branch:
- (A) fields fully self-consistent (`box==cpuBox`, `HIT:t=bestT`, `onFace=1`) → clean ray,
  so the mapping bug shows underneath → inspect THAT ray's prim vs pool row.
- (B) still incoherent single-ray → GPU reads a different box buffer than the host →
  harden box-pool buffer hand-off (defer-destroy old generation + HOST→SHADER barrier).

### Rule (reiterated this session)
Blobs **move during BVH building** and **freeze to static world positions once built**
(same render distance → same positions). Any candidate mechanism must survive this:
it is tied to **section-build/publish timing**, not per-frame churn.

### Standing facts
- Decision: do NOT build an optimized/compaction DDA as the plan (only a last-resort
  fallback). Warp lockstep penalty: 1.2% broken rays ≈ 32% of warps slowed
  (`1-(1-0.012)^32`). DDA cannot repair wrong-`slot` (rfFail) rays.
- Stats buffer now 368 B, offsets used by BLOB-DUMP: uCenterSlot=64, uCenterPrim=228,
  uCenterDist=12, uCenterBlock=56, uCenterCell=76, uCenterHitY=72, uCenterFace=232,
  uRfSlot=192, uRfCell=180, uRfFace=184, uRfBlk=188, uRfT=176, uRfOnFace=200,
  uRfBMinX=204..uRfBMaxZ=224, uRfInSlot=236, uRfPoolBase=240, uRfPoolCnt=244,
  uRfRaw2=256, uRfRaw3=260, uGridRays=264, uGridMismatch=268, uMisLatched=272.
  Accept-row (from considerCandidate, added this session): uSpare=88, uSpare2=92,
  uCAirCount=96, uCVio=100, uCBminY=104, uCBmaxY=108. Fresh box t = uRfRaw2 (256).
  Zeroed per frame `memSet(statsMappedAddr,0,368)`.
- `updateDataDescriptors` bindings: 3=block, 4=meta, 5=lut, 6=boxPool (shader `BoxPool`
  at binding 6). Called every render (L1148) and on pool grow (L2112).

---

## 11. Session 2026-08-30 (late) — FIX LANDED: pool-owner re-commit (grid 1.08% → ~0.007%)

### The two decisive instrumentation changes
1. **Atomic latch** (`atomicAdd(stats.uMisLatched,1u)==0u`) → exactly ONE ray owns the
   26-field snapshot per frame (the old `uMisLatched==0u` check was a TOCTOU; two blob
   rays raced it and MIXED their fields → impossible-looking box/cpu/ref combos).
2. **Accept vs fresh vs host triple capture**: `considerCandidate` now returns the row
   it slab-tested (`acc=`), the dump re-reads the same index (`box=`), and the CPU reads
   the host mapping (`cpuBox=`), all under the latch. `accFresh/accCpu/freshCpu` verdicts
   printed per dump.

### What the clean dumps proved (23:39 build)
- `ref t == dist` to the exact float on EVERY line → **bestT is always the true
  first-solid distance** (DDA agrees). The distance is never the bug.
- `boxhit` on the *pre-repair* fresh row: `noHit` / `HIT:t!=bestT` → the driver's
  primitive index frequently maps to the WRONG pool row (the confirmed wrong-cell-ray
  theory from 2026-08-28, now pinned to the prim→row mapping).
- `accFresh=1 accCpu=1 freshCpu=1` on most frames → the box pool is COHERENT AND STABLE
  most of the time; the GPU's accept-time reads are re-explained, and
- the remaining `accFresh=0` frames show acc containing scrap zeros with the true row's
  floats → **the GPU occasionally reads torn/scrambled box-pool memory mid-dispatch**
  (curiosity; not yet root-caused, but harmless once the repair is in).

### The fix (this session)
**Pool-owner re-commit**: after the refinement loop, take `bestT` as ground truth and
verify the committed row with one slab test (`boxHit(committed) → |t−bestT|<0.001`). If
it fails, scan the slot's pool range `[bbase, bbase+cnt)` for the ONE box whose slab-t
equals bestT (greedy mode-2 boxes are disjoint → unique owner) and re-commit
`sbMin/sbMax/bestPrim/bestFace` from it. sampleBlock (Phase-2 box-derived cell) and
shading then use the true owner. Fires only on the failing rows (~1%), so the fps cost
is a few extra SSBO reads on the blob population only.

### Result (confirmed + counters)
- **Confirmation: "blobs are now fixed, I did NOT see any blob in this run."**
- `grid=` mismatches: 136/12641 (1.08%) → **~1/13600 (≈0.007%)** — the wrong-cell rays
  are gone; the two residual `gridBad` lines were `ref:found=0` (DDA exited the slot,
  boundary case), not wrong reads.
- Every new dump line: `HIT:t=bestT`, `frT==dist`, `onFace=1` on the corrected rows.

### Remaining notes (non-blocking, optional future hardening)
- The GPU-side torn/`0.0`-scrap pool reads on a few rays suggest the box-pool buffer
  hand-off (grow destroys the old buffer immediately, L2107) may still be worth deferring
  (retire until postFrame like blockBuffer's pendingGrowOld) — insurance, not needed to
  keep the image clean once the repair is in.
- Diagnostics still compiled in (BLOB-DUMP latch, magenta paint). Cleanup pass: remove
  or gate behind config once confident on long runs; keep the 368-B stats buffer and the
  Phase-2 read.

---

## 12. Session 2026-08-30 (late) — PERF: stripping the diagnostics tower (300 → 650-700 fps)

### The double-fix build (deployed 23:58)
1. **Moved the 6 unconditional per-ray `stats.uCamX/uCamY/uCamZ/uPcTime/uPcX/uPcY/uPcZ`
   stores into the one-shot dump latch.** The store values are identical for every ray
   (same camera/time/dir) and only the latched ray's dump reads them; per-ray they were
   ~2M same-address global writes per frame hammering 4 cachelines of a host-visible
   buffer. Now written once per frame.
2. **`sampleBlock`'s RAW `uBlockData` read is now gated on `pc.uTestNoStats < 0.5`** — it
   fed only the seam counter (repair DISABLED), so in `rtNoStats:true` perf mode the
   per-hit block-data SSBO traffic is halved. `rawBlock/rawCell` are stubbed to 0; the
   `seam` bool can spuriously read true in perf mode but is only consumed by the
   stats-gated grid block (dead in perf mode).

### Why the fps gap was never the blob fix
- `as reffernce\` (the "600 fps, has blobs" build) uses a **byte-identical tracing loop**
  (phase-1 first-verified bound + bounded refinement re-queries, same atomics gate, same
  prepass). Its `sampleBlock` is the cheap `floor(hitPos + dir*0.05)` step-forward
  heuristic — which is exactly the blob source we replaced.
- The fixed build's true extra per-hit cost is small and bounded: 2 box-pool SSBO reads
  (winning bounds for the blob-repair verify + box-derived cell) + 1 slab `boxHit` + the
  ~1% pool scan. That is the price of correctness; after stripping (a)+(b) it measures at
  **650-700 fps** — our "600 before" was in fact the pre-diagnostic baseline, so
  the fixed build now EXCEEDS it in the same-world comparison.

### Future perf levers (only if needed)
- Pack boxes to one vec4 (`min.xyz` + packed dx/dy/dz in `.w`) to halve pool reads — a
  pool-format change (rebuild + meta), only worth it if the fix tax starts showing.
- Not needed at current 650-700 fps.

---

## 13. Feasibility notes — transparency + non-full in RT (RTX 5070 headroom)

- **RTX 5070 (GB205, Blackwell) official RT spec** (NVIDIA / TechPowerUp): **48 4th-gen RT
  cores**, rated **94 RT TFLOPS**, 6144 CUDA, 2.51 GHz, 12 GB GDDR7 192-bit (672 GB/s),
  48 MB L2, Vulkan 1.4.
- **Measured load vs that spec:** log shows 3.48M rays/frame at `cands/ray≈1.5–1.9`
  (~5–7M candidate confirmations/frame) at 650 fps → low single-digit % of the RT core
  budget (~100 B+ node tests/sec capability vs a few million/frame). The real frame caps
  are OUTSIDE the RT cores: PCIe-bound host-visible payload reads, the Vulkan→GL interop
  wait, shader ALU. Enormous headroom for added traversals.
- **Transparency with AABBs is visually exact** (per-texel alpha test on the hit surface =
  the DDA's own test; cutout via continuation loop, water via shader composite). Cost =
  one relaunched (bounded) traversal per transparent hit; leaf textures are opaque in the
  middle so most leaf hits terminate immediately; cap continuations (8–16) for depth.
- **Non-full blocks:** cost concentrates in BUILD (more boxes → appendBoxesToPool + BLAS
  rebuild batches); steady-state runtime after BVH build is a few percent at most.
- The special driver transparency feature (`VK_EXT_opacity_micromap`) is REAL but
  triangle-only, so it is a later "forests hurt" upgrade via the BLOB_HUNT_TRIANGLES path,
  not plan A.
- Build order for parity: (A) tint + lightmaps + 3-term sun/moon + fog (shader-only,
  nearly free); (B) AABB cutout-loop for leaves/glass; (C) water; (D) non-full shapes.

**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# VoxelR — Render-Distance 129 Jitter / FPS-Cliff Investigation

**Author**: VoxelR dev + collaborator
**Status**: **FIXED** — root cause confirmed, fix deployed, verified in-game
**GPU**: RTX 5070 (GB205), driver 616.64
**Renderer**: compute DDA (`voxel.comp`)
**Date opened**: 2026-10-03
**Date closed**: 2026-10-03

> **This investigation is closed.** The root cause was a float32 precision
> cliff in the jump-tier `t` nudge, and it lands on exactly `rd=128` because
> `u_FogFar = rd * 16`. See section 5 for the mechanism, section 6 for the fix,
> and section 10 for the open question deliberately left for the pre-release
> performance audit.
>
> Sections 1–4 are kept as the historical record. They contain several theories
> that were later **disproven** — they are retained because knowing which
> hypotheses failed is what stopped us re-treading them.

---

## 1. The symptom

Render distance is clean and fast up to and including **128 chunks**. At **129
chunks** something breaks hard:

- **Jitter** — terrain shimmers/dissolves into scattered dark dots ("terrain
  becomes a few thousand dots"). It is *not* a static artifact: the dots move
  and change with sub-pixel camera motion, which is the signature of rays
  landing in different cells each frame rather than of bad data in a buffer.
- **FPS cliff** — the same moment, fps collapses and stays collapsed.

The 128→129 boundary is sharp and reproducible. It is not a gradual
degradation that gets worse with distance.

---

## 2. The macro-grid theory (DISPROVEN — retained as a false lead)

`VoxelRenderer.java` sizes the spatial index as `sizeX = rd * 2 + 16`, and the
macro grid is `((sizeX + 15) >> 4)` cells across. That arithmetic lands on a
clean cell boundary exactly at rd=128:

| rd (chunks) | `sizeX` | macro cells | chunks in last macro cell |
|---|---|---|---|
| 126 | 268 | 17 | 12 (partial) |
| 127 | 270 | 17 | 14 (partial) |
| **128** | **272** | **17** | **16 (exact)** |
| **129** | **274** | **18** | **2 (partial)** |
| 130 | 276 | 18 | 4 (partial) |

At 129 the macro grid grows a new, almost-empty outermost cell (2 valid chunks
out of 16). The numerical coincidence with the observed boundary made this the
strongest early lead.

**It was wrong.** Rays only ever reach macro cell 16; the truncated outer cells
are unreachable by the march. The coincidence was arithmetic luck — the real
cause also had a reason to land on 128, but it was float precision, not grid
geometry (section 5).

The general lesson is preserved in section 9: a number that lines up with the
bug is a hypothesis, not a finding.

---

## 3. Historical measurements (rd=130, pre-fix)

These numbers are retained for comparison against the post-fix captures in
section 7. They show the pathological tail that the ascending-clamp fix
(partially) and the nudge fix (fully) addressed.

```
rays            3,688,960
stepsTotal   136,309,447     mean 36.95 steps/ray
hits           1,823,174      mean 21.57 steps/hit
misses         1,865,786      mean 51.98 steps/miss
```

Step histogram:

| bin | count |
|---|---|
| 1–15 | 2,501,425 |
| 16–31 | 844,669 |
| 32–63 | 290,897 |
| 64–127 | 30,282 |
| 128–255 | 836 |
| 256–1023 | 0 |
| 2048–4095 | 1,632 |
| 4096+ | 19,219 |

**The tail was the whole problem.** Tail (2048+) = 20,851 rays = 0.57% of all
rays, consuming ~63.6% of all stepping work. The mean of 36.95 steps/ray looked
healthy and was completely misleading — a cheap bulk population hid a tiny
expensive one.

Dead work (block tests landing in already-known-empty space) was **45.3%** of
lane-iterations. A ray spinning its full budget forces its whole subgroup down
the same slow path, so this degrades every lane sharing it.

---

## 4. Hypotheses tested before the root cause was found

**Most of these were wrong.** They are kept because the negative results did the
real work of narrowing the search.

### 4.1 Heightmap / column-top early-out — helped, not the cause

Added a packed per-column height grid (`ColumnHeightMap`) plus a live-node
rebuild path. Improved things; jitter persisted. The rebuild was worth keeping —
it fixed stale tops — but the heightmap was never the origin of this bug.

### 4.2 Ascending-ray Y clamp — REAL BUG, big win, not sufficient

The macro and fine stride tiers gated jumps on a Y bound. For **ascending** rays
(`rd.y > 0`) that clamp cancelled strides that were perfectly valid, dropping
those rays to 1-block stepping.

| metric | before | after |
|---|---|---|
| mean steps/ray | 134.07 | **36.95** |
| 4096+ bin | 96,015 | **19,219** |

~3.6× better mean step count, ~5× smaller tail. A genuine bug and a genuine
fix — but jitter and the FPS drop both persisted, so it was *a* bug, not *the*
bug. It had been masking the size of the remaining problem.

This is also the tier that later produced the root cause: the guard
`tJump1 > t` is the same guard, still doing its job correctly here.

### 4.3 `tY` variant — REJECTED, caused visible artifacts

Loosening the Y bound to depend on `rd.y` improved convergence slightly but
**produced black net-like dots on terrain.**

The key negative result of the whole investigation, and it generalizes: `tY`
changed *whether a jump fires*, so suppressing a jump that should have happened
erased real geometry. Any future change to stride/jump logic must preserve the
invariant that the march visits every cell it passes through.

Contrast with the `tDelta` and `tNudge` fixes, which change only *magnitude*
and therefore cannot cause this class of artifact.

### 4.4 Macro-grid edge theory — DISPROVEN

See section 2.

### 4.5 NaN from zero ray components — FIX APPLIED, was NOT this bug

The old `voxel.comp` computed:

```glsl
vec3 tDelta = abs(1.0 / max(rd, vec3(-1e10)));
```

`max(0.0, -1e10)` is still `0.0`, so a zero ray component divided by zero giving
`tDelta = Inf`. If the numerator was also `0.0` (origin exactly on a cell plane),
`0 * Inf = NaN`, making every `tMax.x > t` comparison false — the ray never
strode, never satisfied `t > maxDist`, burned the entire budget, then reported a
miss. A miss draws as sky.

**The fix** (kept, genuinely correct):

```glsl
vec3 tDelta = abs(1.0 / max(abs(rd), vec3(1e-20)));
```

**However: this was not the jitter cause.** The `nonFiniteRays` F4 counter was
added to test it and read **0 in every capture, including the broken ones.** No
ray ever ended on a NaN/Inf `t`. The fix remains correct and worth keeping (it
removes a real latent hazard), but it earned none of the performance gains.

This is worth stating plainly because the summary of "things we changed" reads
like a list of "things that were broken." Several entries are disproved theories
retained as safety fixes, not performance wins.

### 4.6 The bug predates the heightmap — KEY NEGATIVE RESULT

A **July 2026 build** has no heightmap, no macro/macro2 stride tiers, and a
plain per-block march — and **still jitters.**

**Conclusion: the jitter predates the heightmap and the entire stride system.**
It lives in the core DDA setup, not in any optimization layer built on top.
This eliminated a whole subtree of suspects and redirected the search.

---

## 5. ROOT CAUSE — float32 precision cliff in the jump nudge

### The mechanism

All three jump tiers in `voxel.comp` advanced `t` with a **fixed absolute
epsilon**:

```glsl
if (tJump > t) { t = tJump + 1e-4; }   // macro / macro2 tiers
t = tSel + 1e-4;                        // fine tier
```

Each tier then gates the *next* stride on a **strict** inequality:

```glsl
bool f1 = m1 && tJump1 > t;
```

So the sole purpose of the `1e-4` is to make `tJump + 1e-4 > tJump` true, letting
the ray stride again on the following iteration. The entire forward-progress
guarantee of the marcher rests on that nudge being representable.

**In float32 it stops being representable at t = 2048.** The ULP there is
`2.44e-4`, so `1e-4` rounds away entirely:

```
t=1536  (t + 1e-4) advances 1.22e-04   nudge survives
t=2048  (t + 1e-4) advances 0.00e+00   nudge DEAD
```

And because `u_FogFar = renderDistance * 16`:

> **t = 2048  ⟺  renderDistance = 128**

Past that threshold the tier the ray had *just used* is rejected by its own
strict guard on the very next iteration. `canceledStrides` fires, the ray drops
to 1-block stepping, and it grinds out its remaining budget **making no forward
progress** — then reports a MISS, which draws as sky.

That is the jitter *and* the FPS cliff, from one mechanism.

### Why the boundary is a cliff and not a ramp

This was the question that cracked it, and the answer is worth stating plainly.

Float32 precision loss *is* gradual — but the bug it caused is not, because the
epsilon's only job was to flip **one boolean**. A predicate does not fade; it is
true everywhere below the threshold and false everywhere above. A gradual
precision decay feeding a step-function test produces a cliff.

This also explains why the bug was so hard to see: a ULP of `2.44e-4` looks
absurdly precise in isolation. It only matters because the code demanded the
difference between `t` and `t + 1e-4` be representable.

### Why rd=128 looked clean despite being exactly at the threshold

The onset condition is "any ray reaching `t >= 2048`", i.e. `rd >= 128`. But
128 always looked clean. At exactly 128, `maxDist = 2048`, so a ray only reaches
the threshold if it travels its **entire** distance without hitting anything —
a perfectly grazing ray with no terrain intersection. Those are vanishingly
rare, so 128 escaped by luck of geometry, not by design.

129 is simply the first RD where enough rays get that far for the population to
be visible. **The true threshold is 2048, not 129.**

### Measured confirmation

| metric | rd=128 (clean) | rd=129 (broken) |
|---|---|---|
| `canceledStrides` | 676,814 | **35,105,129** (52×) |
| `stallIters` | 9,444,288 | **45,201,592** |
| `BUDGET` (spin rays) | 0 | **8,774** |
| mean steps/ray | 14.03 | 23.76 |
| `4096+` bin | 0 | 7,985 |

Spin-ray forensics at rd=129 were unambiguous:

- `mean steps = mean budget = 4099.4` — every granted step consumed
- `mean final t = 2055.53` of `maxDist 2064.00` — **99.6% of the distance**
- all 8,774 rays in the 84–96% bucket; **bins 0–6 exactly zero**
- `thinAirRays = 8774` — every one spent >90% of its steps in mostly-empty air

They crawled the last stretch of empty space and died on budget.

---

## 6. The fix

```glsl
// Nudge t just PAST a cell boundary so the next iteration's strict `>` guard
// accepts a new stride. This MUST scale with t: see section 5.
float tNudge(float tb) {
    return tb + max(1e-4, abs(tb) * 4.0e-6);
}
```

Applied at all three jump sites. A new `ineffectiveNudges` F4 counter is a
tripwire for regressions: **it must be 0.**

### Why the nudge is safe at any render distance

The nudge scales linearly with distance, so it grows as RD rises — but stays
negligible relative to a 1-block voxel:

| RD | maxDist | nudge | % of a block |
|---|---|---|---|
| 129 | 2064 | 0.0083 | 0.83% |
| 256 | 4096 | 0.0164 | 1.64% |
| 512 | 8192 | 0.0328 | 3.28% |
| 1024 | 16384 | 0.0655 | 6.55% |

It would need to reach half a block to risk clipping geometry, which happens
around **RD 7812** — far beyond any plausible setting.

### Why it improved performance rather than costing it

Not a tradeoff. Before the fix, the rejected tiers meant rays re-tested the same
empty space stride after stride until `maxSteps` ran out — that is the 35.1M
`canceledStrides`. After the fix those strides actually fire. The same view now
covers the same distance in far fewer iterations. The fix is one `max` and a
multiply, already in the instruction stream.

### Verification

- Java build passed; jar hash-verified and deployed.
- Profiled GLSL variant compiled cleanly in-game (log line 867).
- **Confirmed fixed in-game.** Terrain renders correctly at 129, 213, and 256.
- RD 256: ~255 FPS at ground level, ~290 FPS at RD 120 — no regression.

---

## 7. Post-fix captures

Clean rd=128 (before the nudge fix, but below the threshold so unaffected):

```
rays 3,688,960 OK   stepsTotal 51,764,699   mean 14.03/ray
exit: hit 1,862,976 | maxDist 246,644 | yBound 1,579,340 | BUDGET 0 | nonFinite 0
```

Note this capture still showed 9.4M `stallIters` with `BUDGET=0`. That is not a
contradiction: the "every stride advances t by >= 1.0" invariant applies to
1-block steps only — the 16/64/256-block tiers advance `t` by design. The F4
wording claiming `stallIters` "must be 0" was **wrong and has been corrected**
in `VoxelRenderer.java`.

Broken rd=129: see section 5.

---

## 8. A bug in the instrumentation itself (worth recording)

The first version of the spin-forensics counters computed:

```glsl
int dx = cell.x - u_SpatialOrigin.x;   // WRONG UNITS
```

`cell` is in **blocks**; `u_SpatialOrigin` is in **chunks**. The comparison was
meaningless, which is why the first rd=129 capture reported `outOfRegion` for
**100%** of spin rays — a dramatic and entirely fabricated number.

Fixed to compare `cell.x >> 4` against the origin, and the diagnostic comment now
states the unit requirement. **All `spinOutRegion` / `spinHmMissing` values from
that first capture are invalid** and were never used in any conclusion above.

Recorded because near-miss instrumentation is how confident wrong conclusions
get made. The real finding came from the exit-reason and `canceledStrides`
counters, which were unit-independent.

---

## 9. Rules we have learned the hard way

1. **Never change jump *eligibility* without preserving cell coverage.** `tY`
   did, and it punched black holes in the terrain. Prefer changes affecting only
   *magnitude* (like `tDelta` and `tNudge`) over changes gating whether a step
   fires.
2. **Check the old build first.** Six theories were chased before looking at a
   pre-optimization build that reproduced the bug in twenty lines.
3. **A mean is not a diagnosis.** 36.95 steps/ray looked healthy while 0.57% of
   rays ate 63.6% of the work. Always read the histogram tail.
4. **Verify which build is actually loaded** by hashing the jar, not timestamps.
5. **An arithmetic coincidence is not a cause.** The macro-grid boundary matched
   128→129 exactly and was still wrong. Ask what else lands on that number.
6. **"Gradual degradation" can be a cliff.** If a gradual quantity feeds a
   boolean, the symptom is a step function. When a bug looks implausibly sharp,
   suspect a predicate.
7. **Check your units before believing a dramatic counter.** 100% out-of-region
   was arithmetic, not geography.

---

## 10. Open item for the pre-release performance audit

**Grazing-angle cost at high RD is not yet explained.** At RD 256 we observe
~255 FPS at ground level but a noticeable drop at grazing angles.

Part of this is inherent and expected: at grazing angles most rays miss all
geometry and march the full `maxDist` (4096 blocks at RD 256 vs 1920 at RD 120),
so the dominant ray population travels ~2.1× further.

The part that is **not** established is whether the jump tiers stay engaged at
grazing angles. A ray skimming just above a column top must satisfy
`cell.y > hmTop` on every stride; near that boundary it could be downgraded to
1-block stepping, which would turn a smooth distance cost into an efficiency
problem.

**One F4 dump at a grazing angle settles it:**

| observation | interpretation |
|---|---|
| `BUDGET ≈ 0`, `canceledStrides ≈ 0` | tiers engaged; cost is pure distance. Nothing to fix. |
| `BUDGET > 0` or `canceledStrides` climbing | tiers suppressed at grazing angles — a real second issue |

Deferred deliberately to the pre-release audit, where proper measurement setup
will be available. Not a blocker for this fix.

---

## 11. Results log

Chronological. Newest at the bottom.

| # | Change | Result | Verdict |
|---|---|---|---|
| 1 | Column heightmap + live-node rebuild | Helped; jitter persisted | Keep (fixed stale tops). Not the cause. |
| 2 | Removed ascending Y clamp (macro + fine) | mean 134.07→36.95; 4096+ 96,015→19,219 | **Real bug, real fix.** Not sufficient. |
| 3 | Added `ascendRays` / `canceledStrides` counters | `canceledStrays=83.6M` ≈ tail estimate | Confirmed clamp suppressed strides on pathological rays |
| 4 | `tY`-based jump refinement | fps up slightly; **black net dots** | **Rejected.** Never repeat. |
| 5 | Macro outer-edge-cell theory | Rays only reach cell 16 | **Disproven.** |
| 6 | Checked July 2026 build | **Still jitters**, no heightmap, no tiers | **Key result.** Bug is in core DDA. |
| 7 | `tDelta` guarded: `max(abs(rd), 1e-20)` | Better ≤128; unchanged at 129 | Safe latent-hazard fix. `nonFiniteRays=0` — **was not the cause.** |
| 8 | Searched for 4096/12-bit packing | None found | Disproved step-packing theory |
| 9 | Forced `maxSteps=4128` at rd=128 | No jitter; **129 still broken** | **Disproved** the 4096 threshold theory |
| 10 | Built comprehensive F4 forensics | First two captures invalid (compile errors) | Fixed: added missing `RayHit` fields, moved init past declarations |
| 11 | Added invalid-capture banner | `rays==0` now loudly flagged | Prevents reading garbage |
| 12 | Found unit bug in `spinOutRegion`/`spinHmMissing` | block vs chunk compare | Fixed; first capture's region data invalid |
| 13 | **Found float32 precision cliff in `+1e-4` nudge** | `t+1e-4 == t` at t≥2048 ⟺ rd≥128 | **ROOT CAUSE** |
| 14 | **`tNudge()` — relative nudge, all 3 sites** | Jitter gone at 129/213/256; no FPS regression | **FIXED. Verified.** |
| 15 | Added `ineffectiveNudges` tripwire | must be 0 | Regression guard |

---

## 12. Relevant files

- `src/main/resources/assets/voxelr/shaders/program/voxel.comp` — the DDA march.
  `tNudge()` (the fix), jump tiers, `tDelta`, exit-reason and spin-forensics
  diagnostics.
- `src/main/java/net/balancinglight/voxelr/core/render/VoxelRenderer.java` —
  spatial index sizing (`sizeX = rd * 2 + 16`), macro grid math, F4 readback
  (`HIST_BASE`, `FORENSICS_BASE`, `HEIGHTMAP_BASE`, `PROFILE_BYTES`), and the
  F4 text output.
- `src/main/java/net/balancinglight/voxelr/core/render/ColumnHeightMap.java` —
  packed height grids, live rebuild.
- `src/main/java/net/balancinglight/voxelr/core/world/ChunkNode.java` — cached
  node top fields.
- `old voxelr/main/resources/assets/voxelr/shaders/program/voxel.frag` — the July
  build proving the bug predates the heightmap. **Reference only; do not edit.**
- `logs/latest.log` — F4 profiler dumps. Profile variant compiles at L867; the
  decisive rd=129 capture is at L946.
**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# VoxelR — Render-distance-dependent biome tint corruption

> Living document. Update **Status**, **Root cause**, **Evidence log** and
> **Open questions** as we learn more.

## Status

- **FIXED.** The tint-table side `N` is now always a **power of two**, and the
  shader indexes it with an exact **bit-mask** instead of integer modulo.
- **Root cause (high confidence, graded evidence):** the driver's GLSL integer
  modulo with a **non-power-of-two divisor** is **off by one**, so tint columns
  land in the wrong slot. Power-of-two `N` never triggered it.
- The fix is robust regardless of the exact driver internals: a bit-mask cannot
  be miscompiled into an off-by-one, because it is a single `AND`.

## TL;DR

| | |
|---|---|
| Symptom | water/leaves tint choppy at most render distances; rd=120 correct |
| Trigger | tint-table side `N` was `2*rd+16` → **144** at rd=45 (not a power of two) |
| Cause | shader `x % N` (variable, non-pow2) returns wrong slot on this driver |
| Fix | `N = pow2ceil(...)` (always a power of two) + `x & (N-1)` in the shader |

## What "pow2" means (for readers)

A power of two is `2ᵏ`: 1, 2, 4, 8, …, 128, **256, 512**, 1024. Because
CPUs/GPUs are binary, **modulo/division by a power of two is exact and cheap**
(`x % 256 == x & 255`). Modulo by a *non*-power-of-two needs a real division, and
old NVIDIA GLSL compilers (`GLSL 3.30 … via Cg compiler`, per the log) emulate it
in float and can be **off by one**.

## Symptom (as reported)

- **Water** and **some leaves** showed wrong / "choppy" biome tint.
- **Render-distance dependent:** rd=120 correct and matched vanilla; most other
  distances (e.g. rd=45) looked wrong. Same visible area in both.
- Flipping the render distance **fixed it instantly**, before new chunks loaded
  → not missing-chunk-data.
- `hideFog` made **no difference**.
- **Live `N` sweep findings** (temporary T-key tool, since removed):
  - **256 and 512 (power of two): match vanilla exactly.**
  - **144 (16·9)**: worst — even the overall tint wrong, "choppy random look".
  - **224 (32·7)**: also bad, close to 144.
  - **192 (64·3), 384 (128·3)**: overall tint location right, but **biome
    blending broken** (seams / no smooth gradient).
  - All failing sizes are **non-power-of-two**; severity varies with the odd
    factor. A **graded** corruption like this is the signature of a miscompiled
    arithmetic op, not a wrong formula.

## The fix (final, clean)

### 1. Tint-table side is always a power of two
```java
// VoxelRenderer
private static final int PINNED_TINT_N = 256;
private static int pow2ceil(int v) { int p = 1; while (p < v) p <<= 1; return p; }

// initialize():
tintTableN = Math.max(PINNED_TINT_N, pow2ceil(2 * rd + 16));

// ensureTintTableSize():
int needed = Math.max(PINNED_TINT_N, pow2ceil(2 * effectiveRenderDistance() + 16));
if (needed > tintTableN) rebuildTintTable(needed);
```
At rd=45 this is **256** (was 144); at rd=120 it is **256** too. (The 256 floor is
already implied because `effectiveRenderDistance()` is itself floored at 64 →
`2*64+16 = 144 → pow2ceil = 256`, but it is kept explicit.)

### 2. Shader indexes with a bit-mask, not modulo
`voxel.comp` → `posMod`:
```glsl
// v is an absolute chunk coordinate; n is ALWAYS a power of two, so modulo is
// an exact bit-mask. This avoids the driver's off-by-one integer `%` emulation.
// Two's-complement `&` also gives the correct non-negative remainder for
// negative v.
uint posMod(int v, int n) {
    return uint(v) & uint(n - 1);
}
```
`tintPkClass` then does `mx = posMod(bp.x >> 4, int(u_TintN))`, etc. — unchanged.

**INVARIANT:** `u_TintN` (== `tintTableN`) must be a power of two. Any future code
that sets the tint-table side must preserve this.

### Memory note
Pinning `N ≥ 256` costs ~`256×256×512×4 B ≈ 128 MB` for the tint region even at
low rd. With `ssboPreallocMb = 6500` this is fine. If we later want to reclaim it,
`pow2ceil(needed)` already scales with rd and stays a power of two — the shader
mask remains valid at e.g. `N=512` for large rd; it just must never be non-pow2.

## How the tint table works (context)

- One baked tint per chunk column: `16×16 blocks × 4 classes` of RGB565 =
  `512` uints (2 KB), stored in the `ChunkColors` SSBO after the per-section
  colours (`u_TintBase = capacityNodes * 4`).
- The table is a **modulo ring**: a column is stored at
  `mx = chunkX mod N`, `mz = chunkZ mod N`, `column = mz*N + mx`,
  `colBase = column*512`.
- Shader resolves a hit voxel `bp`:
  ```glsl
  uint mx = posMod(bp.x >> 4, int(u_TintN));   // now a bit-mask
  uint mz = posMod(bp.z >> 4, int(u_TintN));
  uint word = chunkColors[u_TintBase + (mz*u_TintN + mx)*512u
                          + (lz*16u + lx)*2u + (cls >> 1u)];
  ```
- `u_TintN` is uploaded from `tintTableN` every frame; `u_TintBase` from
  `cellTintUintOffset`.

## Root cause (high confidence)

The CPU wrote the correct tint at the correct slot, the GPU read-back matched
(`gpuBadWords=0`), `u_TintBase` was identical, and the coverage audit found **no
slot collisions**. Yet the rendered result depended on `N`:

- power-of-two `N` (256/512) → exact;
- non-power-of-two `N` → wrong, graded by size (144/224 worst; 192/384 blend-only).

Therefore the **shader's slot computation** returned a wrong value only for
non-power-of-two divisors — i.e. the driver's integer `%` emulation. Power-of-two
`N` works because it lowers to an exact mask. Our earlier CPU-vs-GPU checks all
passed because they validated the *CPU's* slot math (correct), not what the
*GPU's* `%` actually computed per pixel.

**Not disassembled:** we have strong empirical proof (pow2 exact / non-pow2
fails, graded), but we have not decompiled the driver's `%`. The fix does not
depend on knowing the internals: masking is exact by construction.

## Investigation history (what was tried; keep for context)

1. **"Biome data is wrong."** Ground-truth check matched vanilla at the sampled
   centre (`0 mismatched`, `maxDelta=6`). Not the cause of the visual.
2. **Staleness race (secondary, real but separate).** Tint was baked once at
   ingest while neighbour biomes came through the vanilla client chunk cache;
   server-ingested chunks are not in that cache, so columns baked before a
   neighbour arrived kept a clamped blend. Staleness scan found **42 → 19** stale
   columns. Fixes added and **kept**: own biome store (`biomeSnapshots`),
   provisional + re-bake, periodic sweep. Reduced staleness; did **not** fix the
   choppy visual.
3. **Server-only biome capture (test switch).** Forced capture from the
   integrated server. **Reverted** — not the cause.
4. **5 s tint probe (`[tintprobe]`).** Proved same-column tint word identical at
   45 and 120 (`word0=0x8dcd7528`), `gpuBadWords=0/512`, `missingUpload=0`,
   `u_TintBase` identical (`13082016`). Ruled out data/placement/upload.
5. **Fog.** `hideFog` tested → no effect → ruled out.
6. **Pin `N` to 256 (power of two).** **WORKED** — the breakthrough.
7. **Live `N` sweep (temporary T-key tool).** Produced the graded result above;
   tool removed after the investigation.
8. **Float-modulo `posMod` (temporary experiment).** Replaced integer `%` with a
   float `mod`; superseded by the final bit-mask, which is simpler and cannot be
   miscompiled. (Removed in the clean build.)

## Ruled out (with evidence)

- Biome *source* (client vs server): server-only test didn't change symptom.
- Tint *values*: match vanilla at the sampled centre; same word at both distances.
- Tint *table placement / slot collisions*: audit "clean, no slot shared";
  `verifyTintTableSample` OK.
- CPU→GPU *upload*: `gpuBadWords=0/512`, `missingUpload=0` at steady state.
- Fog: `hideFog` no effect.

## Open questions / next steps

1. **Optional:** if the exact driver shortcoming matters later, disassemble or
   reduce a minimal reproducer for the `%` (not needed for the fix).
2. **Separate, still open:** residual staleness at the streaming edge (re-bake
   draining under heavy load) — small per-column deltas at the load frontier, not
   the rd-dependent choppiness.
3. **Aesthetic:** distance fog washes far water/leaves toward the fog colour
   (`fogFar = rd*16`). Not a tint bug; decide separately.
4. Keep the `u_TintN`-is-pow2 invariant documented anywhere the tint table is
   resized.

## Investigation tooling (removed in the final build)

The diagnostics used to find this bug were removed to avoid overhead and log
spam: `[tintprobe]` 5 s snapshot, `[stale]` scan, `[tintg]` ground-truth,
`[blocks]`/`[tint class]` dumps, F6 audit
(`diagnoseTintCoverage`/`verifyTintTableSample`), the per-column upload tracker,
fog-uniform capture, the T-key live `N` cycler, and the float-modulo experiment.
The opt-in **F7/F8/F9 visual debug views** remain (no logging/per-frame cost
unless activated).

## Files touched

- `src/main/java/.../core/render/VoxelRenderer.java`
  - `PINNED_TINT_N`, `pow2ceil(...)`, `initialize()`, `ensureTintTableSize()`
    (tint-table side always pow2)
- `src/main/resources/.../shaders/program/voxel.comp`
  - `posMod` is now an exact bit-mask; `tintPkClass` unchanged
- `src/main/java/.../core/world/VoxelWorld.java` (secondary/staleness work, kept)
  - `biomeSnapshots` store, `captureBiomeSnapshot`, provisional/rebake
    (`markTintNeighbourhood`, `rebakeDirtyTints`, `requeueProvisionalTints`)

## Key log references

```
[tintprobe] #2  rdCfg=45  effRd=64  N=144  window=144x144  u_TintBase=13082016  fogFar=720
[tintprobe] #2  cpu: tintCols=6361 uploaded=6361 missingUpload=0 span=91x91
[tintprobe] #2  col=(-10,-21) mx=134 mz=123 idx=17846 uploaded=true gpuBadWords=0/512 word0=0x8dcd7528

[tintprobe] #14 rdCfg=120 effRd=120 N=256  window=256x256  u_TintBase=13082016  fogFar=1920
[tintprobe] #14 col=(-10,-21) mx=246 mz=235 idx=60406 uploaded=true gpuBadWords=0/512 word0=0x8dcd7528
```

Same word, same base, clean read-back — only `N` differed (144 → wrong, 256 →
correct). Live sweep: pow2 exact; non-pow2 wrong, graded by size. Fix: keep `N` a
power of two and index it with a mask.
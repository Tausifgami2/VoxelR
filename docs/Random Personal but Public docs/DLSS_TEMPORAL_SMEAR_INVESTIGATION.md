**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# VoxelR — DLSS Temporal Smear / Blur Investigation

**Status:** **OPEN** — S1 + S2 fixed; jitter **amplitude**, jitter **sign** (best = default 1)
and the **mirror orientation** (m1 ≈ m3) are excluded by measurement; **alpha is excluded**
(`U`: no change); **`H` (reset every frame) is sharp** ⇒ the blur is **100% the temporal
history blend** and every input/format/present is fine. DLSS cost/frame measured
(~3.3–4.6 ms at ~240 fps); FPS-drop cause not established (deferred). §4.1 maps all
accumulation contributors. **Breakthrough (2026-11-11): the SDK *development* DLSS
DLL (310.9.16) — the only build carrying DLSS's own debug overlay + `CTRL+ALT+F6`
accumulation mode + `F9`/`F10` jitter hotkeys — is downloaded and staged (§2.2).**
Next: run the guide's overlay/accumulation protocol on a still scene.
**Opened:** 2026-11-11
**Updated:** 2026-11-11 (SDK development DLL acquired — DLSS's own debug tooling available, §2.2)
**GPU:** RTX 5070 (GB205), NVIDIA driver (Blackwell)
**Renderer:** GL compute DDA march (`voxel.comp`) → GL↔VK interop → NGX DLSS
**Feature flag:** `VoxelR.json` → `vkDlss` (off by default; being reworked)
**Live config at this update:** `dlssMode = quality`, `dlssSharpness = 0.6`,
`vkDlss = false` (got toggled off in-game by M, which persists)

> **Running record until the chapter is closed.** Every hypothesis, dead end and
> result goes in §7. Disproved entries stay — knowing which leads failed is what
> stops us re-treading them (see §9).

---

## 1. Symptom

With DLSS active the image is **blurry, smeared and jittery**, and it **wobbles
while moving**. Three properties of the smear (all reported in-game) matter a lot:

- it is present **when the camera is still**, not only while moving;
- it is **world-anchored and deterministic** — pinned to a spot in the world, and
  it returns in the same place after re-joining the world;
- it is **FOV-dependent** — changing the FOV makes specific smears clear up or
  get worse.

After the S1+S2 fixes (§5) the smear looks **gone or greatly reduced**, but the
world is still **shaky/jittery and overall blurry**, and **FPS dropped ~12% vs
native** (previously DLSS was neutral-to-slightly-better).

## 2. Decisive evidence (what we already know for sure)

Strongest first:

1. **`resetEveryFrame` (H) makes it clean.** With history discarded every frame
   the artifact disappears, so the fault is in the **temporal accumulation /
   history reprojection**, **not** the input colour, **not** the spatial upscaler.
2. **DLAA reproduces it.** DLAA runs at native resolution (no downscaling) and
   shows the *same* artifact → **independent of the scale factor**.
3. **Present when still** — not motion-only (§1).
4. **World-anchored, deterministic, regenerated after re-join** (§1).
5. **FOV-dependent** (§1).

### 2.1 The deduction that matters most

**Correction (2026-11-11):** an earlier version of this section claimed a still
camera with jitter 0 feeds DLSS a *constant* image, so a surviving artifact could
not be temporal. That argument was wrong because it ignored **jitter**: with
reconstruction live the jitter changes every frame, so the input is *not*
constant. The scale-0 experiment did not disprove jitter either — removing the
jitter also removes the sub-pixel samples DLSS needs, so the image got *worse*.
**A wrong jitter sign must be tested by flipping it, not by deleting it.**

The correct chain of reasoning, given our in-game observations
(DLSS reset every frame = clean; still = blurrier over time; moving = clearer;
DLAA = same; jitter amplitude 0 = worse):

1. With a static camera `MV == 0` (the shader reprojects with `prevVP == VP`).
2. Therefore the **only** input that differs frame-to-frame while still is the
   **jitter** we report to NGX (`voxel.comp:2567` applies it; `DlssSubsystem`
   `evaluate()` reports `rx, ry`).
3. If the reported jitter is not the same offset, in the same space/sign, as the
   one actually applied, DLSS is told the sample sits at a different sub-pixel
   position than it does. It then fetches history at a **systematically biased
   offset every frame** — history accumulates a shifted copy of itself, so the
   image **blurs progressively while still**.
4. Any camera motion raises the temporal rejection/blend weight, discarding that
   poisoned history → **the image clears while moving** and blurs again when you
   stop. Exactly the reported, inverted-from-normal behaviour.
5. `resetEveryFrame` throws the history away → **clean**.
6. DLAA has no downscaling but still reprojects with the same jitter → **same
   artifact**.

So the static component is the **jitter sign / orientation** (S4/S3), and it is
testable deterministically: **flip the sign** (not the amplitude) and measure.
`S6` (the amplitude experiment) was the wrong lever and is retired.

Consequence for the ranking: the **MV suspects (S1/S2) cannot explain a still
frame** — they only act along *measured* motion, which is zero when still. They
are confirmed *motion* fixes. The static blur must be **jitter + orientation**,
which is why S4/S3 are now the prime suspects and S6 is retired.

### 2.2 DLSS's *own* debug tooling — the breakthrough (2026-11-11)

Every decisive test the Programming Guide prescribes for our exact symptom
(static blur) needs the **SDK development library**, which the retail/production
`nvngx_dlss.dll` does **not** carry (guide §8.2/§8.3). We now have it:

| Build | Location | Version | Overlay + hotkeys? |
|---|---|---|---|
| production (was loaded) | `%TEMP%\voxelr-native\nvngx_dlss.dll` | 310.9.1 | no |
| **SDK development** | `…\local-dev\dlsssdk\dev\nvngx_dlss.dll` | **310.9.16** | **yes** (contains `JitterConfig`, `JitterOffset`, `Debug`) |
| SDK release | `…\local-dev\dlsssdk\nvngx_dlss_sdk.dll` | 310.9.16 | no |

Source: the `NVIDIA/DLSS` repo → `lib\Windows_x86_64\**dev**\nvngx_dlss.dll`
(the production file is the sibling `rel\`). The same repo's `utils\` supplies
`DLSS_Debug_Jitter_Configs.txt`, `ngx_driver_onscreenindicator.reg`, and the NGX
logging `.reg`s.

Scripts (ready to run):

- `…\local-dev\dlssdev\deploy_dlss.ps1 dev|prod310|restore|status` — swaps the
  cached feature DLL the shim loads (**close Minecraft first** — a loaded DLL is
  locked). `restore` puts the original 310.9.1 back.
- `…\local-dev\dlssdev\ngx_registry.ps1 indicator_on|log_verbose|show` — sets
  `HKLM\SOFTWARE\NVIDIA Corporation\Global\NGXCore` (self-elevates via UAC).

**Deployed 2026-11-11:** cached feature DLL = **dev 310.9.16** (sha `90F2F70D…`,
`JitterConfig` present), `ShowDlssIndicator = 1024`, `vkDlss = true`. `1024` is
used instead of `1` because the dev DLL self-reports `DVS PRODUCTION` and `1024`
is accepted by *both* dev and release runtimes. Verify on launch: the log must show
`preloaded DLSS feature: …\nvngx_dlss.dll` and `feature created … preset=0 flags=0x0`.

Why this matters: the shim (`voxelr_ngx.cpp`) loads the feature DLL from **its own
directory** (`moduleDir()\nvngx_dlss.dll`) if present, so replacing that one cached
file is what selects the build — the `dlssDll`/override dirs are only consulted
when the cache is missing.

**The protocol (guide §8.2–8.4), on a *still* scene, in order:**

1. `deploy_dlss.ps1 dev` → restart the game → `ngx_registry.ps1 indicator_on`.
   (Indicator may need `1024` if the runtime treats the dev build as release.)
2. `CTRL+ALT+F12` — debug overlay cycle: **input colour / motion vectors / depth /
   jitter XY scatter / exposure scale**. The jitter scatter is ground truth:
   green = current offset, white/red = old offsets inside/outside `±0.5`, and
   **yellow-inside = the recommended phase count is not yet met** (§3.7). Confirms
   coverage and that our phase count (18 @ Quality) is actually seen by DLSS.
3. `CTRL+ALT+F6` — **accumulation mode** (NVIDIA's version of our `H`). Guide §8.3:
   on a static scene it "should resolve perfectly with no aliasing, blurring or
   unclear areas" and "look identical to full-res". **Sharp ⇒ our jitter is correct
   and the normal-mode blur is a *blend-policy* issue (preset/model → key `L`).
   Still blurry ⇒ the input (jitter/depth/MV) is genuinely off.**
4. `CTRL+ALT+F9` cycles the 20 jitter configs from `DLSS_Debug_Jitter_Configs.txt`;
   config **1 = X,Y × 0.5** is the exact setting a dev-forum user reported "looks
   absolutely perfect". `CTRL+ALT+F10` swaps X/Y. Whichever config clears the
   still blur names the bug (scale / sign / axis).

**Key subtlety:** our key `F7` scales the *content* jitter **and** the *reported*
jitter together, so it can never expose a *mismatch* between them. DLSS's `F9`
scales only the reported jitter — so it is the genuinely new, untested lever.

## 3. How the DLSS path is wired (so we don't re-derive it each time)

- `VoxelRenderer` renders the march into GL images, **exports their memory to
  Vulkan**, runs NGX `evaluate` on a VK command buffer, then imports/blits the
  DLSS output back to the GL framebuffer. Sync is coarse: `glFinish()` → submit →
  `vkQueueWaitIdle`. **A hard pipeline flush every frame — a prime suspect for the
  FPS regression (see §6.5).**
- Files: `dlss/DlssSubsystem.java` (state, jitter, signs, isolators),
  `dlss/DlssInterop.java` (images + import/export + evaluate),
  `dlss/NgxDlssBackend.java` (NGX handshake + create flags),
  `dlss/NgxDlssNative.java` (JNI shim).
- The march writes `u_ColorOutput`, `u_DepthOutput`, `u_MotionOutput`
  (`voxel.comp` ~2585-2622). MVs are guarded by `u_WriteMotion`, stored only on
  the DLSS path.
- The march dispatches at **internal** resolution when DLSS is active
  (`VoxelRenderer.ensureComputeTextures` aliases the interop images).

**Debug keys — real bindings (`VoxelRClient`):**

| Key | Action |
|---|---|
| `M` | DLSS on/off (live; persists `vkDlss`) |
| `F4` | NGX jitter-sign combination (8 codes) |
| `B` | MV axis signs (0..3) |
| `F7` | jitter amplitude (cycle; **0 disables jitter**) |
| `Y` | present view: 0 DLSS · 1 raw input · 2 MV · 3 depth · 4 no-sharpen |
| `H` | reset history every frame |
| `J` | force MV = 0 |
| `K` | single-axis jitter (both / X / Y) |
| `N` | input-space Y-flip (jitter **and** MV together) |
| `G` | **MVLowRes create-flag A/B (recreates the NGX feature live)** — added this round |
| `O` | **objective jitter-sign sweep (focus autopilot)** — added this round; stand still, press once |
| `U` | **opaque-alpha isolator** — pins the core march alpha to 1 and disables the DLSS present blend (tests the α/accumulation hypothesis) — added this round |
| `L` | **live render-preset cycle** (engine default/E/F/J/K/L/M) — recreates the NGX feature; the untouched accumulator lever — added this round |

> Earlier drafts of this doc wrote "F5"/"F6" for jitter-scale/view — those were
> wrong; the actual keys are **F7** and **Y**. Key **O** is new: it walks the 8
> jitter codes automatically and picks the sharpest by a Laplacian-variance score
> (`VoxelRenderer.startDlssFocusSweep`), so the sign is measured, not eyeballed.

## 4. The input contract DLSS requires

| Input | Requirement | Our current state |
|---|---|---|
| Motion vectors | `prev − cur`, **render-resolution pixels**, jitter-free, correct axis signs, correct resolution flag | full render res; **mv == 0 when still**; flag now OFF (S1); sign default 0 (S2) |
| Jitter | applied to the render **and** reported to NGX, same sign, sub-pixel, in DLSS's orientation | applied `voxel.comp:2567`; reported via `jitterMode` (default 1) |
| Depth | 0=near .. 1=far (unless `DepthInverted`), matching the render | proper clip depth `clip.z/clip.w*0.5+0.5`, no inversion flag → correct |
| Flags | `MVLowRes` only if MVs are lower-res than colour; `IsHDR` only for HDR; `AutoExposure` only with `IsHDR` | `MVLowRes` **was** set with full-res MVs (S1, now off) |

### 4.1 The *complete* temporal-accumulation model (added 2026-11-11)

DLSS keeps a **history buffer** and every frame does three things: (1) **reproject**
old history to this frame (MVs + depth), (2) compute a **blend weight** for old vs
new, (3) **accumulate**. Anything that corrupts (1), (2) or the *content* being
accumulated produces the steady blur/smear. Grouped list, with our status:

**A. Reprojection geometry** — *where old history lands*
- Motion vectors: values, signs, scale, resolution flag, sky handling — `[DUG]` not it.
- **Depth**: DLSS uses depth for disocclusion + history clamping. Wrong/noisy depth ⇒
  history is *rejected* far too slowly at edges ⇒ edge bleed. We send R32F clip
  depth; **not yet visually verified at the blob (Y view 3)** — `[UNTOUCHED]`.
- **MV dilation / coverage on edges**: DLSS expects MVs to be *dilated* across thin
  and disoccluded edges. We emit per-pixel object-exact MVs with **no dilation**, so
  at a depth/MV discontinuity the history filter straddles a mismatch ⇒ soft border
  — `[UNTOUCHED]`.
- Jitter (sign/space) — `[EXCLUDED by focus sweep]`. Reset (H/resize) — not the blur.

**B. Temporal weighting** — *how much old history is kept*
- **`frameTimeMs`** — was hardcoded 16 ms @ 240 fps; now the measured delta
  (`voxelr_ngx.cpp:867`). `[FIXED — pending in-game verdict]`.
- **Preset** (`dlssPreset`, 0 = default/K): presets change the *entire* accumulator /
  denoiser logic (J "less ghosting + more flicker", K "more stable", L/M perf). We
  have **never swept it** — config-only, the feature recreates on change. `[UNTOUCHED]`.
- `perfQuality` / upscale factor (q=2, 1.5× from 1707→2560): reconstruction blur scales
  with the ratio. Diagnostic: DLAA (1×) to see if blur tracks the factor. `[UNTOUCHED]`.
- createFlags: `MVLowRes` (S1, off), `IsHDR`, `AutoExposure` — all correctly **off**
  for LDR; we send `Pre_Exposure = 1.0`, `Exposure_Scale = 1.0` constant. `[checked]`.

**C. Accumulated content** — *what is being blended together*
- Colour determinism while still: core has no time/noise uniforms and `sanitize()`
  kills NaN/Inf, so with a still camera the **only** frame-varying input is jitter.
  **But** a pack that seeds noise per frame (GI/volumetric) would inject variation →
  smear. `activePack` is currently empty, so not active today — `[WATCH]`.
- **Alpha channel**: the march writes **binary alpha**
  (`voxel.comp:2328` `(hit || water) ? 1 : 0`, stored `:2587`). The interop colour is
  `RGBA8`, so **DLSS temporally filters alpha too**, and `presentDlssOutput` then
  **alpha-blends** with `SRC_ALPHA/ONE_MINUS_SRC_ALPHA` (`VoxelRenderer:3735`). A
  lagging accumulator on a hard 0/1 α edge ⇒ a **soft, temporally-trailing
  transparent band** at silhouettes — the "transparent cut-ish border". `[UNTOUCHED]`.
- **Colour space / luminance**: we declare LDR, no HDR flag. If the march output is
  linear (or clamped >1) rather than display-referred, DLSS's luminance-based
  weighting is skewed. `[UNTOUCHED — cheap to check]`.

**D. Presentation (post-accumulation, can *look* like accumulation)**
- Our own unsharp (5-tap, `u_Sharpen 0.6`): can ring/overshoot but is not temporal.
  `[checked - test Y view 4]`; NGX sharpness itself is deprecated/inert.

**E. Inputs DLSS supports that we never send** (the real emitters at the blob)
- **Reactive mask** — marks pixels that must *not* accumulate (particles, volumetrics,
  fast-changing/alpha content). **We never set it** (`voxelr_ngx.cpp:852-867` sets only
  colour/output/depth/MV/jitter/reset/scale/exposure/frametime). Without it DLSS
  accumulates *everything* at full weight. `[MISSING]`.
- **Transparency mask / `MVLowRes`** — for alpha-thin & alpha-blended geometry. `[MISSING]`.
- Bias Current Colour mask, camera matrices / world position / projection — optional,
  unused. `[MISSING - lower priority]`.

**Net:** the two candidates that match a *"transparent cut / soft trailing border"* and
have **never been touched** are **(C) the binary alpha we hand DLSS and then
alpha-blend**, and **(E) the missing reactive/transparency mask** — i.e. we tell DLSS
that alpha-thin content is fully opaque geometry worth accumulating. Then **(B) the
preset** and **(A) depth/dilation**.

## 5. Suspects, ranked

**Ranked 2026-11-11** after the static / world-anchored / FOV evidence. The static
component points at **jitter sign + orientation (S4/S3)**; the MV suspects (S1/S2)
are *motion-only* and cannot explain a still frame.

### S1 — `MVLowRes` set while MVs are full render resolution  *[CONFIRMED in-game; SR: keep OFF. RR: REQUIRED ON — see §13]*
`NgxDlssBackend` created the feature with `createFlags = FLAG_MV_LOW_RES`, whose
comment read *"motion vectors are at the (low) render resolution."* But the MV
interop image is created at the **same internal size as colour**
(`DlssInterop.createImages`), i.e. full render res. `MVLowRes` means the MVs are
**lower res than the colour buffer**, so DLSS sampled our full-res MV field on a
half-res grid → ~2× misalignment → smear/ghost that shows while moving and
vanishes when history is reset. A certain flag bug.

> **Scope correction (2026-11-12, §13):** this is an **SR-only** conclusion.
> Ray Reconstruction *requires* `MVLowRes` together with `IsHDR`
> (`Error: Low resolution Motion Vectors required`), and our MV image is at
> render resolution, which satisfies it. So: `flags = 0x0` for SR, `flags = 0x3`
> for RR.

**But it is inert while still** (§2.1), so it cannot be the whole story. Now
toggled live with **G** to confirm both the attribution and the FPS impact.

### S2 — MV Y sign default  *[CONFIRMED in-game: keep `(1,1)`]*
`mvMode` was `1` → `(1,−1)` while the shader's own note derives both axes `+1` in
image row/column space. Changed to `0` (live `B`).

**Genuinely ambiguous on paper:** because the interop image DLSS receives is the
GL→VK-mirrored one (S3), the NDC→row mapping and DLSS's y-down row mapping differ
by a sign, so a careful derivation can land on either value. Only the `B`/`N`
in-game test settles it. Inert while still (mv == 0).

### S6 — Jitter *amplitude* experiment  *[RETIRED — tested the wrong lever 2026-11-11]*
The original S6 combined "jitter sign" with the amplitude test. Setting the
amplitude to `0.00` made the image *worse*, which proves only that **jitter
amplitude is not the lever** — it also deletes the sub-pixel samples the temporal
filter needs, so of course the resolved image degrades. It is **not** evidence
that the jitter *sign* is correct: a sign mismatch must be tested by **flipping**
the sign at full amplitude (`cycleJitterMode`, key O sweep), not by removing it.
So S6-as-amplitude is retired, and the sign half moves to **S4** (below), which is
now the prime suspect.

### S3 — Interop image is vertically mirrored vs DLSS's assumption  *[MEASURED: irrelevant — m1 ≈ m3]*
The compute writes the `screenPos.y = -1` row into memory **row 0** (GL bottom);
Vulkan/DLSS treat row 0 as the **top**. The focus sweep settles whether this
matters: **mode 1 (mirrored answer) = 5.17 vs mode 3 (un-mirrored answer) = 5.08**
— a 1.7% difference. Since color, depth, MV and jitter are all flipped
*consistently*, the flip cancels; DLSS simply processes the scene upside-down and
the present flips it back. **Not the cause of the blur.** Keeping the debug-sign
zoo is therefore a convenience, not a necessity.

### S4 — Jitter **sign** (`jitterMode`, default 1)  *[MEASURED: default 1 is already best — not the dominant cause]*
The static component (§2.1) is a persistent reprojection bias caused by the
reported jitter not matching the applied jitter in sign/space. Key **O** measured
all 8 codes (`m0=4.79 m1=5.17 m2=4.71 m3=5.08 m4=4.93 m5=4.96 m6=4.95 m7=5.05`):
**mode 1 wins, which is the current default**, and the spread is only ~10%. So the
sign was never badly wrong, and flipping it cannot explain the visible blur. Keep
`jitterMode 1`. (Caveat: run was with `G` = legacy / `MVLowRes` ON, but MVs are
zero when still, so it does not affect this comparison.)

### S5 — Depth convention  *[checked — NOT the bug]*
Depth is proper clip-space `clip.z/clip.w*0.5+0.5` in [0,1], 0=near / 1=far, no
inversion flag → matches DLSS's default. `Y` view 3 verifies visually.

### Ruled out
- **Spatial upscaler** — DLAA (no scaling) shows the same artifact (§2.2).
- **Input colour / resolution** — resolution-independent (DLAA); cleared by reset.
- **HDR / AutoExposure** — neither flag is set; correct for our LDR output.
- **Depth convention** — correct (S5).

## 6. Plan

### 6.0 Where we are
S1 and S2 are **attributed and confirmed** as real fixes (§6.1). The jitter **sign**
and the **mirror orientation** have since been *measured* and excluded (S4, S3), and
DLSS's per-frame cost has been *measured* (§6.5). What remains unexplained is the
residual partial blur; the next reads are the raw inputs (`Y`).

### 6.1 Attribution — DONE (2026-11-11, in-game)
- **S1 confirmed**: `G` ON = the *whole* blurry area smears; OFF = only *part* smears,
  with a soft boundary. Keep OFF.
- **S2 confirmed**: `(1,1)` is the only MV mode with no motion ghosting. Keep it.
- Reverting either alone does **not** restore the full original smear → the residual
  is a **second, independent cause**. Proceed to §6.2.

### 6.2 Residual blur — jitter sign MEASURED (key `O`), then read the inputs
**Done:** key `O` swept all 8 codes —
`m0=4.79 m1=5.17 m2=4.71 m3=5.08 m4=4.93 m5=4.96 m6=4.95 m7=5.05`, **best = mode 1**
(= the default), spread ~10%, **m1 ≈ m3**. Verdict: the jitter sign and the mirror are
**not** the cause; leave `jitterMode 1`.

**Next (no rebuild):** the blur must therefore be pre-DLSS or in the accumulation
kernel itself. Read the actual inputs with `Y`:
1. `Y` **1** (raw internal, nearest, no DLSS) at the blob — is the blur/smear
   **already there**? If yes → it is the march / internal res / atlas mip bias, not
   DLSS temporal at all.
2. `Y` **2** (motion) while still — must be **flat gray (0.5,0.5)**.
3. `Y` **3** (depth) — smooth, no spike/hole at the blob?
4. `Y` **4** (DLSS output, sharpen OFF) — does the soft boundary change? If yes, our
   unsharp pass is involved.

### 6.3 Blur (a separate axis from the smear)
Blur is partly expected at the `quality` preset. If it looks worse than that
warrants: check **Y view 1** is not already soft, adjust `dlssSharpness` (0.6), and
try another `dlssPreset`. Not the same bug as the smear.

### 6.4 The mirror fix (S3) — now OPTIONAL, not required
The focus sweep showed m1 ≈ m3, i.e. a *consistently* mirrored image is harmless,
so making the interop top-down is **no longer needed for correctness**. It is only a
convenience (it would let the sign zoo `F4/B/K/N` be deleted). Deferred.

### 6.5 The FPS regression — timing MEASURED, cause NOT yet established
From `latest.log` (steady state, 1707×961 internal → 2560×1441 native, ~240 fps /
~4.17 ms budget):

```
glFinish 2.0–3.6 ms | record 0.06–0.3 ms | submit+wait ~1.3–1.5 ms  → ~3.3–4.6 ms/frame
spikes: submit+wait 12–18 ms, evaluate total 17–24 ms
```

**Correction:** an earlier version of this section claimed the whole 3.3–4.6 ms is our
own synchronisation and that NGX costs nothing. That is wrong. `glFinish()` is the GL
flush, but `submit+wait` is the Vulkan submit **plus `vkQueueWaitIdle()`**, which
returns only after the submitted command buffer — *containing the NGX `evaluate`
dispatch* — has executed. So these numbers are a **mix of GL flush + DLSS compute +
submit/queue overhead**, not pure bubble. `evaluate total` is defined as
`glFinish+record+wait` (`DlssInterop.takeStats`), so it is a sum, not a separate NGX
figure either.

At 240 fps the budget is 4.17 ms, so 3.3–4.6 ms is clearly material, but the split
between "our sync", "DLSS compute" and "other changes" is **not** established.
Async interop (external semaphores / double buffering) is still the right direction,
but do **not** treat it as the proven cause. Deferred until the visual issues are
settled (our call).

### 6.6 Ultimate fallback
**Our own temporal upscaler/denoiser** — we own reprojection in `gi.comp`/`vol.comp`;
no interop, no NGX, no orientation puzzle.

## 7. Results log

| # | Change / experiment | Result | Verdict |
|---|---|---|---|
| 1 | `resetEveryFrame` (H) clears the artifact | clean with no history | **History/reprojection is the fault**, not the upscaler |
| 2 | DLAA (native res) shows the same artifact | resolution-independent | **Not a scale/upscale bug** |
| 3 | Artifact also present **when still** | not motion-only | **MV sign/flag cannot be the static cause** (mv==0) |
| 4 | **World-anchored**; same spot after re-join | deterministic | Fault is the per-frame reprojection, not stale state |
| 5 | **FOV-dependent** | tied to on-screen world detail | Consistent with jitter/history misalignment on high-freq geometry |
| 6 | **S1** `createFlags` 0 (drop `MVLowRes`) **+ S2** `mvMode` 1→0 | **smear gone / greatly reduced (in-game)**; **FPS −12% vs native**; **still shaky/jittery/blurry** | Big progress; **2 variables at once** → must attribute; FPS needs A/B |
| 7 | `G` live MVLowRes A/B | flag **ON** = the **whole** blurry area smears; flag **OFF** = only **part** of it smears, rest clear, with a soft/"transparent" boundary | **S1 CONFIRMED** — MVLowRes smeared the wide region. Keep OFF |
| 8 | `B` mvMode sweep (still + pan) | **`(1,1)`** = no motion ghosting; **all other signs (incl. legacy `(1,−1)`) ghost/tail while moving** | **S2 CONFIRMED** — `(1,1)` correct. Keep `mvMode 0` |
| 9 | Reverting **`G` or `B` alone** to re-create the old smear | the *big* smear does **not** fully return → residual is a **second, independent cause** | Residual = S4/S3 (jitter sign/orientation), not S1/S2 |
| 10 | Jitter amplitude → `0.00`, still | image got **worse**; artifact did not resolve | **Wrong lever** — removed the AA samples. Does *not* clear the jitter *sign* (see §2.1) |
| 11 | `Y` view 1/2/3/4 (raw input / MV / depth / no-sharpen) | *pending — DECISIVE* | read DLSS's inputs directly for ground truth |
| 12 | Key **`O`** focus autopilot (8 jitter codes), still, G=legacy | **`m0=4.79 m1=5.17 m2=4.71 m3=5.08 m4=4.93 m5=4.96 m6=4.95 m7=5.05`** → **BEST = mode 1** (= current default); spread only ~10%; **m1 ≈ m3** | Jitter **sign** is *not* the dominant cause; default already optimal; the **mirror (S3) is irrelevant** (m1≈m3) |
| 13 | `N` input-space flip | *pending* | settles orientation (S3) |
| 14 | `J` force MV zero | *pending* | expected inert while still |
| 15 | DLSS timing log (`glFinish/record/wait/eval`) | `glFinish 2.0–3.6 ms`, `record 0.06–0.3 ms`, `submit+wait ~1.3–1.5 ms` → **~3.3–4.6 ms/frame** at ~240 fps (4.17 ms budget) | Timing measured, but the split (GL flush vs DLSS compute vs other changes) is **not** established — cause deferred |
| 16 | Real `frameTimeMs` to NGX (was fixed 16.0) | *pending in-game* | at 120–160 fps, 16 ms made DLSS over-blend history — candidate for the "blurrier while still" |
| 17 | Key **`U`** opaque-alpha isolator (α pinned to 1 + present blend off) | **no change** — blur/smear identical either way | **Alpha path is innocent.** Binary α + alpha-blended present is NOT the cause; drop it |
| 18 | Key **`H`** reset history every frame (re-observed) | **image becomes sharp/clean** | **Ground truth: the blur is 100% the temporal history blend.** With H on, colour/depth/MV/α/format/present all still run and are sharp ⇒ none of them is the blur source. Only the accumulator is |
| 19 | Key **`L`** live render-preset cycle (default/E/F/J/K/L/M) | *pending in-game* | different presets change the accumulator's aggressiveness — split "mis-registered jitter" vs "over-blending kernel" |
| 20 | Found the SDK **development** `nvngx_dlss.dll` (310.9.16) in `NVIDIA/DLSS` → `lib\Windows_x86_64\**dev**\` | dev build contains `JitterConfig`/`JitterOffset`/`Debug` strings the production build lacks | **DLSS's own overlay + `CTRL+ALT+F6` accumulation mode + `F9`/`F10` jitter hotkeys are now available** (§2.2) |
| 21 | Guide §8.4.1 names our symptom: out-of-range/mismatched jitter → "**heavy blurriness**"; prescribed fix = exchange/negate/scale jitter | ours is within `±0.5`, and `O`/`F7` (sign/amplitude; content *and* reported together) were negative | the `F9`/`F10` hotkeys act on the **reported** jitter only — the untested lever |
| 22 | Guide §3.11 (in-eval `sharpness` **deprecated**) + §3.9 (exposure artifacts include "blurriness") | we still pass `dlssSharpness = 0.6` | low-cost candidate: verify the deprecated path isn't applying a softening pass |

**Build history**

| Build | Contents | SHA256 (deployed jar) |
|---|---|---|
| 1 | S1 (flags 0) + S2 (mvMode 0) | `6182C7CFDDEB57D9271E0CFE1298A06E2007AD481861897A5AA878251EF3FD3D` (bak `…182632`) |
| 2 | + live **G** MVLowRes A/B | `55F0C0A4BB31CC007994975F2E389D969C3C81647E8FD3A0EEBFC3226E699B95` (bak `…185127`) |
| 3 | + lang name for **G** | `C0F34274FD434DDE7B9135BAE2DDAD4062B7C630201EBA9B55D501B1F132A1A5` (bak `…191403`) |
| 4 | + **O** objective jitter-sign focus sweep | `908AC0298C7D4BBA29D970DEDA5F2CCD1B16DC236233BF6836D38B80BF45ADE2` (bak `…194008`) |
| 5 | + real `frameTimeMs` to NGX (was hardcoded 16.0) | `6F776460A85B5098387635597B25BFC0F5BAE7F85AD16C50799F7E4D131D00A2` (bak `…201354`) |
| 6 | + **U** opaque-alpha isolator (alpha=1 + present blend off) | `4817A46AD3FF897BC3FCFCAD397161C4CA46EA1AB34D0A62A90B0A980EEB67FD` (bak `...204920`) |
| 7 | + **L** live render-preset cycle | `DF179EF56B14FB286120F0A58E37402014372885317563CC2519B50F3C57A098` (bak `...210237`) |

Java changes → **restart required**. Pack changes apply live.

## 8. Relevant files

- `src/main/java/net/balancinglight/voxelr/dlss/NgxDlssBackend.java` — create flags (S1, now read from `DlssSubsystem.debugMvLowRes()`).
- `src/main/java/net/balancinglight/voxelr/dlss/DlssInterop.java` — images, import/export, `ensure`/`createFeature` (recreates on flag change), evaluate.
- `src/main/java/net/balancinglight/voxelr/dlss/DlssSubsystem.java` — jitter, MV signs (S2), isolators, `debugMvLowRes` (G).
- `src/main/resources/assets/voxelr/shaders/program/voxel.comp` — jitter (~2567), MV + depth store (~2585-2622).
- `src/main/java/net/balancinglight/voxelr/core/render/VoxelRenderer.java` — interop sizing (`ensureComputeTextures`), `evaluate` (~3655), present (~3681), timing (`recordDlssTiming`), **focus autopilot** (`startDlssFocusSweep` / `measureFocus` / `finishDlssFocusSweep`).
- `src/main/java/net/balancinglight/voxelr/VoxelRClient.java` — debug key bindings.
- `native/voxelr_ngx.cpp` — DLL discovery: `candidateFeatureDirs` (shim dir first,
  then exe dir, then `dlssDll` override, then driver store) and `preloadFeatureDll`
  (loads `moduleDir()\nvngx_dlss.dll` when present). **This is what makes the cached
  file the loaded build** (§2.2).
- `%TEMP%\local-dev\dlsssdk\dev\nvngx_dlss.dll` — **SDK development 310.9.16** (overlay + hotkeys).
- `%TEMP%\local-dev\dlsssdk\nvngx_dlss_sdk.dll` — SDK release 310.9.16 (version-bump A/B).
- `%TEMP%\local-dev\dlsssdk\backup\nvngx_dlss.original-310.9.1.0.dll` — pristine original (sha `3975567B…`).
- `%TEMP%\local-dev\dlssdev\deploy_dlss.ps1` / `ngx_registry.ps1` — deploy + registry helpers.
- `%TEMP%\local-dev\dlssdocs\guide.txt` — extracted DLSS Programming Guide (31 Mar 2026).

## 9. Rules we keep relearning

1. **"Correct on paper" is where a convention is wrong.** MV/jitter/depth signs and
   resolution flags are the usual culprits.
2. **Isolate with history ON/OFF first.** It splits "data/upscale" from
   "reprojection" in one keystroke (§2).
3. **Test at DLAA too.** If it reproduces without scaling, stop blaming the upscaler.
4. **A still frame is a different test from a moving one.** mv == 0 when still, so
   if the artifact survives a static camera it is jitter/orientation, **not** the MV
   contract (§2.1).
5. **One variable per test.** S1+S2 landing together cost us the attribution; the
   `G`/`B` live toggles exist so we never have to do that again.
6. **A mirrored interop image poisons every sign.** Fix the orientation at the
   source rather than guessing signs forever (S3).
7. **Test a sign by flipping it, not by deleting it.** The amplitude=0 experiment
   removed the signal and told us nothing about the sign (§2.1, S6).
8. **Measure, don't eyeball.** A Laplacian-variance focus score over a still frame
   ranks the jitter codes objectively (key **O**), which is the answer to "is ground
   truth that hard?" — with a metric, no.

## 10. Reference: Radiance / MCVR — a working Vulkan DLSS integration

The Java side of **Radiance** is `Minecraft-Radiance/Radiance`; its native backend is
**`Minecraft-Radiance/MCVR`** (C++/Vulkan). MCVR is a *known-good* NGX-DLSS integration
(in production), so its exact contract is our ground truth. Sources pulled to temp:
`...\local-dev\radiance-src\Radiance-main` (Java) and `...\local-dev\MCVR` (clone).

### 10.1 MCVR's DLSS contract (from the source, not inference)

| # | MCVR does | Where | VoxelR does | Verdict |
|---|---|---|---|---|
| 1 | Reports jitter **negated, both axes**: `InJitterOffsetX = -jitter.x`, `Y = -jitter.y` | `dlss_wrapper.cpp:538-539, 660-661` | `jitterMode 1` = `(-jitterX, +jitterY)`; because `beginFrame()` already negates Y, mode 1's *numeric* report equals MCVR's pattern | **effectively matches** — consistent with the flat `O` sweep |
| 2 | Applies jitter to the pixel centre: `pixelCenter = flatPixel + 0.5 + cameraJitter` (`camera.glsl:13`) — **identical** to our `(pixel + 0.5 + u_Jitter)` | `camera.glsl:13`, `voxel.comp:2575` | same formula | **matches** |
| 3 | Halton = `halton(idx, bases 3,5) - 0.5` (per-frame `++sequenceIndex`) | `buffers.cpp:434-475` | `halton(i,2)-0.5`, `halton(i,3)-0.5`, Y negated | **matches** (base order immaterial) |
| 4 | **MV folds the current jitter into the current term**: `motion = previousPixel - currentPixelCentre` where `currentPixelCentre = flatPixel + 0.5 + jitter` | `camera.glsl:37` | MV uses the **unjittered** centre (`voxel.comp:2611`) | *both legal* (§3.7.3 pt 3; MVJittered would be required only for #4). **Inert on a still frame** (MV==0) |
| 5 | `featureCreateFlags = IsHDR \| MVLowRes` (= 3) | `dlss_wrapper.cpp:462` | `0` | MCVR sets **MVLowRes on**; we cleared it (S1). Their MV is a full-res image too — worth re-reading, but *inert on a still frame* |
| 6 | **Never sets `Sharpness`** | `dlss_wrapper.cpp:650-666` | `dlssSharpness = 0.6` | our extra/custom path; guide §3.11 deprecates it → **drop it** |
| 7 | Depth prep: `linear -> device`, **near→0 / far→1, not inverted**, R32_SFLOAT | `linear_to_device_depth.comp:38` | `clip.z/clip.w*0.5+0.5` = near→0 / far→1, R32F | **matches** — depth is not the bug |
| 8 | Sets preset hints for **all** quality modes (incl. DLAA, UltraPerf, UltraQual) to one preset | `dlss_wrapper.cpp:574-579` | only 4 modes, and only when `presetHint != 0` | minor; DLAA hint missing |
| 9 | Real `InFrameTimeDeltaInMsec` | `dlss_wrapper.cpp:664` | now real `frameTimeMs` (§7 #5) | **matches** |
| 10 | **Primary heard path is DLSS-RR** (`Presets.RT_DLSSRR` is their default); `dlss_sr_module` is "less exercised" | `Presets.java`, `dlss_rr_module.cpp` | we drive DLSS **SR** on raw RT output | **structural difference** — SR is not a denoiser; RR is |
| 11 | Resets history on teleport or **>30° camera turn** | MCVR renderer | resets only on debug toggles/resize | candidate for turn artifacts (not the static blur) |

### 10.2 What this changes about the diagnosis

The single most important result: **every contract item that can act on a *still*
frame either matches already or is inert at MV==0** (#1-3 match; #4, #5 inert while
still; #7 matches). Combined with the **flat `O` sweep** (all 8 jitter codes within
~10%, best == current default), the static blur is **not** a sign/orientation bug.
That **revises §2.1**: its static-cause claim (jitter sign) is now *measured false*.

Per MCVR the residual static difference that actually remains is **the input content
and the feature choice**:
- We hand **DLSS-SR a raw, noisy, 1-spp path-traced buffer**. MCVR's *default* is
  **DLSS-RR** (a denoiser+upscaler) and their SR path is the secondary one. DLSS-SR
  has no denoising prior, so its temporal accumulation of a stochastically noisy
  buffer **looks soft/blurry** while still and clears (but turns noisy) on reset —
  which is exactly the reported behaviour (H clean, still blurry, moving clearer).
- We pass the **deprecated `Sharpness`** (#6) — MCVR never does.

So the next attribution step is §6.2's **read the inputs (`Y`)**, with a decisive new
one: **`Y` view 1 (raw internal, no DLSS)** tells us whether the blur is *already* in
the buffer we feed DLSS (then it is the march / internal res / denoiser absence), or is
*created* by the accumulator (then it is a reprojection contract detail we have not
found yet).

### 10.3 Presets & runtime DLL (asked 2026-11-11)

| Path | Source | Preset | Notes |
|---|---|---|---|
| **SR** (ours) | `dlss_sr_module.cpp:220-224` | **`DLSS_Hint_Render_Preset_Default` (0)** — no effective hint | same as VoxelR. They *do* set all 6 keys (incl. DLAA) but to `Default` |
| **RR** (their default) | `dlss_rr_module.cpp:221-225`, `dlss_wrapper.hpp:112` | **`RayReconstruction_Hint_Render_Preset_E`** | RR "E" is an RR preset letter, **not** the SR letter E |
| Radiance default pipeline | `Presets.java` | `RT_DLSSRR` | the shipped/working path = **RR + E** |

- **SR flags = `IsHDR | MVLowRes`** (they explicitly *override* the struct's
  `IsHDR|MVLowRes|AutoExposure` default to **drop AutoExposure**, even though HDR).
- Runtime DLLs pinned to **DLSS `v310.5.3`** (`NVIDIA/DLSS`, `lib/Windows_x86_64/rel`):
  `nvngx_dlss.dll` (SR) and **`nvngx_dlssd.dll`** (RR/DLSS-D — required by their default path).
- VoxelR loads only `nvngx_dlss.dll`; we deployed the **310.9.16 dev** build vs their **310.5.3**
  release. If we chase their look, try the **310.5.3 release** DLL — model defaults differ.

### 10.4 Results log (continued)

| # | Change / experiment | Result | Verdict |
|---|---|---|---|
| 23 | Pull + read **MCVR** (native) and **Radiance** (Java) DLSS sources | MCVR jitter = **negated both axes**; MV folds jitter into current centre; `flags = IsHDR\|MVLowRes`; **no `Sharpness`**; depth = linear→device near0/far1; **default = DLSS-RR** | Our #1-3/#7 already match; static-relevant items (#4/#5) inert while still → **static blur is not a sign bug** (revises §2.1). Remaining static deltas: **SR-on-noise vs RR** and **deprecated Sharpness** |

---

## 11. Ray Reconstruction (DLSS-D) path — implemented, awaiting in-game verdict

**Rationale.** The residue after S1/S2/H/F7/preset sweeps is a *temporal low-pass on
display-referred LDR colour* with no stochastic input (no pack active ⇒ deterministic
march). MCVR/Radiance ship **RR as their default** and it looks right, so the hypothesis
is that RR's transformer denoiser+upscaler handles our content better than the SR
accumulator. Rather than keep tweaking SR, we port the full RR path and A/B it.

**Scope of this first cut (one variable: SR → RR):**
- Same LDR/RGBA8 colour + present path. No HDR FP16 / `IsHDR` yet (follow-up only if RR
  itself misbehaves). RR create flags = **0** (we do **not** copy MCVR's `IsHDR|MVLowRes`).
- Same jitter plumbing as SR (`jitterMode`, `mvMode=0`) so the only delta is the feature.

> **Superseded by §13 (2026-11-12):** the two "we do not copy MCVR" choices above were both
> wrong for RR. `IsHDR|MVLowRes` is a **hard create requirement**, not a preference, and RR
> now runs with it. The LDR colour path is still in place and is now the leading suspect for
> the residual jitter (§14.1.1). Keep this block as history, not as current design.

**What RR needs that SR does not (all added):**
- **G-buffer** (internal res): diffuse albedo (RGBA8), specular albedo (RGBA8),
  world-normal.xyz + **roughness in .w** (RGBA16F, roughness = 1, matte), and a
  **linear view-space depth** (R32F, positive world units) — RR uses `UseHWDepth=Linear`,
  so it must be view-space depth, **not** the device depth SR consumes.
- Create params: `DLSS_Denoise_Mode = DLUnified`, `DLSS_Roughness_Mode = Packed`,
  `Use_HW_Depth = Linear`; RR render-preset hint **E (5)** (the Radiance default).
- Eval params: the two matrices `DLSS_WORLD_TO_VIEW_MATRIX` / `DLSS_VIEW_TO_CLIP_MATRIX`
  (16 floats, column-major), stored via the header's `SetVoidPointer` path (shim slot 7).
- G-buffer is emitted by **re-tracing the primary ray** in `voxel.comp` main() when
  `u_WriteGBuffer != 0` (the core `voxelr_main` keeps its `RayHit` internal). The re-trace
  uses the **same reach (`u_FogFar`)** as `voxelr_main`, so depth/normal match the colour.
  Core march is flat-shaded (colour = albedo·light), so the unlit `hit.baseColor` is the
  correct demodulation albedo; sky albedo = `hit.color`, sky normal = (0,1,0), sky depth = far.

**Wiring:**
- Shim `native/voxelr_ngx.cpp`: `voxelr_ngx_rr_available` / `_is_rr` / `_set_rr_preset` /
  `_create_rr` / `_evaluate_rr`; preloads **both** `nvngx_dlss.dll` (SR) and
  `nvngx_dlssd.dll` (RR) from beside the shim; `releaseDlssFeature` clears `rrFeature`.
- Java: `NgxDlssNative` (RR surface), `DlssInterop` (slots 5-8 + RR create/eval + matrices),
  `DlssBackend`/`NgxDlssBackend` (RR accessors + matrix evaluate), `DlssSubsystem`
  (`rrEnabled`/`rrPreset`/`toggleRr`), `VoxelRConfig` (`dlssRr`, `dlssRrPreset`),
  `VoxelRenderer` (G-buffer binds 5-8, `u_ViewMatrix`/`u_WriteGBuffer`, matrix capture in
  `extractViewProjection`), `VoxelRClient` (key **P**).
- Image bindings 3-6 are safe: the core declares 0-2 only. Pack-pass programs declare
  2-4 but never reference the G-buffer images (the core `main()` is spliced out), so
  those declarations dead-strip — the same reason binding 2 is already reused today.
  **NVIDIA reports `GL_MAX_IMAGE_UNITS = 8`, so image bindings MUST be 0-7** (an earlier
  revision used binding 8 and the Cg compiler rejected it: `C3012: invalid value '8'`).

**Deployed:** jar `0D2D1E8F…`; `%TEMP%\voxelr-native\` holds `nvngx_dlss.dll` (SR, dev
310.9.16) **and** `nvngx_dlssd.dll` (RR, **310.5.3**). Live config has `dlssRr` absent ⇒
defaults to **false** (SR). Press **P** in-game to toggle SR↔RR (feature is recreated).

**Test protocol (one variable):**
1. Confirm the shim log line shows `rayReconstructionAvail=1` and `preloaded DLSS-D (RR)`.
2. In-game, hold still, compare: SR preset E vs **RR (P)**. Watch for RR create/eval failure
   logs, black/garbled output (would indicate LDR-vs-HDR resource rejection), and whether the
   static blur clears.
3. If RR is rejected or garbled, next levers: matrix transpose, resource-vs-voidptr for the
   matrices, then HDR FP16 + `IsHDR` (the deferred follow-up).

## 12. RR create failed `0xBAD00005` — RR optimal size + non-fatal fallback

> **RESOLVED in §13 (2026-11-12).** The optimal-size theory below was **wrong** (RR and SR
> sizes are identical). The real cause is a create-flag gate: RR requires
> `MVLowRes | IsHDR` (`0x3`). The non-fatal fallback described here is still in place and is
> worth keeping. Read this section for the diagnostics, not for the conclusion.

**Symptom (second run).** Compute path + SR are healthy, but pressing **P** logged
`create RR failed: 0xbad00005 (CreateFeature1 RR failed: 0xBAD00005 (dlssdAvail=1))`
and then `interop bring-up failed; DLSS disabled for this session` — one failed RR
bring-up was killing **all** DLSS. `0xBAD00005` = `NVSDK_NGX_Result_FAIL_InvalidParameter`.

**Root cause (leading suspect).** VoxelR derived the RR input size from the **SR**
optimal-settings callback (`NGX_DLSS_GET_OPTIMAL_SETTINGS`). Both working references
use the **RR-specific** callback for RR create:
- MCVR: `querySupportedDlssRRInputSizes` → `NGX_DLSSD_GET_OPTIMAL_SETTINGS` (dlss_wrapper.cpp:401).
- Remix: `NGX_DLSSD_GET_OPTIMAL_SETTINGS` (rtx_ngx_wrapper.cpp:819).

The two callbacks can return different render sizes for the same output+quality, and a
create size outside the RR-supported range is a documented `InvalidParameter`
(the D3D helper comment warns the callback must be the DLSSD one). Everything else in
our create param set matched the references (`q=2` MaxQuality, flags `None=0`, valid
RR preset macro strings, `GetCapabilityParameters`).

**Fix (this build):**
1. Shim `native/voxelr_ngx.cpp`: new export `voxelr_ngx_rr_optimal_size` that drives the
   `NVSDK_NGX_Parameter_DLSSDOptimalSettingsCallback` handshake inline (the D3D helper
   `NGX_DLSSD_GET_OPTIMAL_SETTINGS` cannot be included — it needs the D3D resource types).
2. `NgxDlssNative.rrOptimalSize` → `DlssBackend`/`NgxDlssBackend.rrOptimalRenderSize`.
3. `DlssSubsystem.recomputeInternal()` uses the RR optimal size when RR is requested
   (falls back to SR optimal if the RR query is unavailable) and logs both sizes.
   `toggleRr()`/`onRrBringUpFailed()` force `internalWidth = 0` so the size recomputes.
4. **Non-fatal RR failure:** `NgxDlssBackend.ensureTargets` no longer disables DLSS when
   RR bring-up fails — it drops the interop, calls `DlssSubsystem.onRrBringUpFailed()`
   (clears `rrEnabled`, forces a recompute) and reverts to SR on the next frame. An SR
   failure is still fatal for the session.

**Test protocol (one variable):**
1. Press **P**; expect either the RR create to succeed, or `RR bring-up failed, reverting
   to SR` **without** `DLSS disabled for this session` (DLSS should keep running in SR).
2. Check the new `optimal size (…) RR=…x… SR=…x…` log to see whether the two sizes differ.
3. If RR still rejects, next levers: enable NGX verbose logging
   (`VOXELR_NGX_VERBOSE=1` + `%TEMP%\local-dev\dlsssdk\utils\ngx_log_verbose.reg`) to capture
   the exact rejected parameter; then matrix transpose / resource-vs-voidptr; then HDR FP16.

## 13. RR create `0xBAD00005` — SOLVED: it is a **create-flag gate** (2026-11-12)

**Status: RR now creates and evaluates in-game.** Pressing `P` produces
`RR create [mvlowres+hdr] -> 0x00000001` and `reconstruction live`; the temporal smear that
SR showed is gone. The remaining problems are visual stability (residual jitter/shake) and a
~52% frame-rate drop — tracked in section 14.

### 13.1 What was ruled out, in order (all measured, none was the cause)

| Lever | Result |
| --- | --- |
| RR runtime DLL version | swapped `%TEMP%\voxelr-native\nvngx_dlssd.dll` 310.5.3 -> **310.9.1** (matched pair from the RTX Remix runtime). Still `0xBAD00005`. **Not the cause.** |
| RR optimal-size callback | `optimal size (2560x1441 q=2): RR=1707x961 SR=1707x961` — identical, so the section-12 hypothesis (SR size vs RR size) was **rejected**. |
| Create param map | Added a readback right before `CreateFeature1 RR`; every key lands: `W=1707 H=961 OutW=2560 OutH=1441 pq=2 denoise=1 rough=1 hwDepth=0`. Also read RR product health: `needsDriver=0 minDriver=537.2 featureInitResult=0x00000001` (= Success). The param map and the RR module were therefore healthy the whole time. |
| Every create-time *value* combination | Added an 8-variant sweep inside `voxelr_ngx_create_rr` (base / MVLowRes / HW depth / un-packed roughness / Remix combo / denoise-off / output subrects). **All 8 returned `0xBAD00005`** — proving the rejection was not a value the sweep covered. |

Because all 8 failed, the next step was to read the RR runtime's own validator strings out of
`nvngx_dlssd.dll` instead of guessing. That found:
```
Error: Low resolution Motion Vectors required
Error: HDR Color required
```
Both are **create-flag checks** (messages carry no format arguments — they fire before any
resource exists).

### 13.2 Root cause

DLSS Ray Reconstruction requires `DLSS.Feature.Create.Flags` to contain **both**
`NVSDK_NGX_DLSS_Feature_Flags_MVLowRes` (0x2) **and**
`NVSDK_NGX_DLSS_Feature_Flags_IsHDR` (0x1) => flags **`0x3`**.

We created with `0x0`. Super Resolution happily accepts `0x0` (and the in-game S1/S2 results
were measured on SR), which is why the same value looked "legal" for months. It is not legal
for RR.

**Correction to sections 5/S1 and 5/S2:** those conclusions (`MVLowRes` off, `(1,1)` MV sign)
are **SR-path conclusions only**. RR *requires* `MVLowRes`, so with RR on, MVs must be
render-resolution and unfiltered — which they already are (`motion` is a 1707x961 R16G16F).

### 13.3 Fix (this build)

`native/voxelr_ngx.cpp`, `voxelr_ngx_create_rr`: the create-flag is now OR'ed per variant, and
the winning combination is latched in `g.rrVariant` so later creates use it without re-sweeping.

```c
static const RrVariant kVariants[] = {
    {"mvlowres+hdr",     3, 1, 0, 1, 0},   // <-- RR-required: MVLowRes | IsHDR
    {"hdr",              1, 1, 0, 1, 0},
    {"mvlowres+hdr+hw",  3, 1, 1, 1, 0},
    {"base",             0, 1, 0, 1, 0},   // SR-legal, RR-illegal
    ...
};
```
Effective flags, roughness mode, depth type, denoise mode and output-subrects are logged per
attempt to **`%TEMP%\voxelr-native\ngx.log`** (one line per variant), so this kind of gate can
be found in one relaunch from now on.

### 13.4 Observability notes learned here (keep)

- The NGX dispatcher's own log callback **never fires** in our build: we init through the
  7-argument `NVSDK_NGX_VULKAN_Init_Ext`, which does not take an `NVSDK_NGX_FeatureCommonInfo`
  (so no `PathListInfo`, no `LoggingInfo`). MCVR and Remix both use the full
  `NVSDK_NGX_VULKAN_Init` with a `FeatureCommonInfo`. Not a blocker now (RR works), but if we
  ever need dispatcher-side diagnostics we must switch init paths.
- Our own `ngxAppendLogFile()` (`%TEMP%\voxelr-native\ngx.log`, opened `w` at first write) is
  the reliable channel. It carries the RR capability line, the param readback, one line per
  create variant, and the winner.
- The Java log line `RR feature created ... flags=0x0` is **misleading**: Java logs the flags
  it *requested*; the shim OR'ed them to `0x3`. Fix: return the effective flags from create.
- `denoise-off` is not an RR fallback: the runtime warns
  `Warning: DenoiseModeOff is incompatible with SuperSamplingDenoising features.`

### 13.5 Timeline of the RR stats (measured)

| | SR | RR |
| --- | --- | --- |
| Create | `0x1` | `0x1` (flags `0x3`) |
| Size | 1707x961 -> 2560x1441 | same |
| Cost/frame (evaluate total) | 2.5 – 3.5 ms | 6.6 – 11.9 ms |
| Visual smear | present | gone |

## 14. Open issues after RR works (2026-11-12)

### 14.1 Residual jitter / "shaky" image  [OPEN]

RR removes the smear but the image still has visible per-pixel temporal instability.

**Key in-game observation (2026-11-12) — the shake is present in BOTH modes:**
- **SR:** shake **and** smear. But the shake is *not uniform*: most of the frame is crisp,
  sharp and stable, and only **localised "dirty / degenerate" patches** jitter + blur.
- **RR:** the smear is gone, but the shake is spread over the **whole** frame as a
  **low-amplitude** wobble/softness. It looks like RR "takes the dirty patches and stretches
  them across the clean areas" — lower peak, larger area, so it *reads* as a net quality loss
  even though the worst spots got better. "It hides it, doesn't fix it."

This is consistent with the model in §14.1a below, and it **re-points the investigation at the
spatial structure of the defect**, not at the reconstructor.

#### 14.1a Why "RR hides it by redistributing" makes sense

The defect is a property of the **input pixels**, and both features consume the same input.
What differs is the *spatial kernel* each applies:

- **SR is per-pixel.** Its temporal history is warped and blended pixel-by-pixel. A corrupt
  pixel only corrupts its own history path, so the artifact stays **localised** (islands of
  dirt). But SR's whole-frame sharpness is a direct function of the reprojection offset, so a
  bookkeeping error blankets the frame in **smear** on top.
- **RR is a spatial denoiser first.** Its receptive field is wide (the transformer kernel
  borrows from many neighbours across scales). A strongly-corrupt pixel is therefore used as a
  "neighbour sample" for *its* neighbours and vice versa: the artifact's energy is
  approximately **conserved but spread** — a delta becomes a low, wide smudge. That is exactly
  "weaker but everywhere".

So the two symptoms are the same input fault viewed through two kernels:

| | kernel | how the localised defect appears |
| --- | --- | --- |
| SR | per-pixel temporal blend | stays **localised**, high amplitude (dirty islands) |
| RR | wide spatial+temporal denoise | **redistributed**, low amplitude (global wobble) |

Perceptually, vision is more sensitive to a **global** low-amplitude flicker/softness than to a
small localised defect, and RR's redistribution also costs the previously-crisp areas their
crispness — hence "net loss". This is not RR misbehaving; it is RR being *good at its job* on a
bad input.

**Consequence for the fix.** If the defect were uniform across the frame, RR's output would
just be uniformly lower, not spatially redistributed. The redistribution proves the source is
**spatially localised**. So the thing to find and fix is: *which pixels produce a
frame-to-frame-varying wrong value, and why.* Prime existing candidate: the march's degenerate
rays. The shader itself documents them at `voxel.comp` ~1200-1208 — parallel rays whose
`0 * Inf = NaN` spinner reports a miss (sky), and **"which pixels go NaN shifts with sub-pixel
camera motion"** — i.e. a spatially-sparse, per-frame-varying set of pixels. That is a textbook
generator for the "dirty islands" SR shows and the "spread smudge" RR shows.

Two families to separate during the next measurement:
1. **March degeneracy / fireflies / NaN** (sparse, moves with jitter) — clamp/reject before
   reconstruction, and make hit classification deterministic per sub-sample.
2. **Reprojection/jitter bookkeeping** (dense, uniform bias) — the sign/y-down/mirror stack.

The `<H>` reset test already showed category 2 alone cannot explain the static blur, and the
observation above shows category 1 must exist (it is the only thing that is *spatially*
structured). Likely both are present and additive.

**Measurement that would settle it:** a *spatially resolved* stability map — hold the view
still, capture N consecutive presented frames, and record per-block mean |Δ| between frames.
Overlay/log the map per `jitterMode` and per mode (SR/RR). Category 1 shows as hot spots that
move frame to frame; category 2 shows as a flat floor. Correlate the hot spots with depth,
normal, albedo and the sky/hit mask to identify the generator.

#### 14.1b Measured: RR *equalises* spatial quality (2026-11-12, crops of one still)

Two screenshots of the same still view, ~3 s apart, `P` toggled:
`2026-11-12_16.40.53.png` (SR, RR off, 192 fps) and `2026-11-12_16.40.56.png` (RR on, 86 fps).
Both 2560x1441, same camera.

Gradient energy (mean `|dLuma/dx| + |dLuma/dy|` over 600x320 crops; higher = more HF detail):

| region | SR | RR | RR/SR |
| --- | --- | --- | --- |
| lower-left grass | 3.04 | **7.65** | **2.51** |
| cliff (mid-left) | 10.70 | 6.08 | 0.57 |
| tree line | 6.59 | 7.49 | 1.14 |
| cliff (top-right) | 15.56 | 8.04 | 0.52 |
| whole frame | 13.02 | 8.58 | 0.66 |

RR moves quality in **both** directions at once: it more than **doubles** detail where SR had
smeared to mush (grass), and **halves** it where SR stayed crisp (cliffs). Whole-frame HF
content drops to ~0.66x. That is the visual "it spread the degenerate quality everywhere" — a
*convergence to one mid level*, not an added blur layer. (Our read confirmed.)

Caveat: SR does not denoise, so part of its gradient is input noise; RR's lower cliff numbers
are partly legitimate denoise. The grass **doubling** cannot be noise (RR *added* structure),
so the equalisation is real.

**Bandwise + per-block map.** The redistribution is **large-scale and regionally structured**,
not fine-grained:

| y band | SR | RR | RR/SR |
| --- | --- | --- | --- |
| 0-25% (cliffs) | 24.84 | 11.69 | 0.47 |
| 25-50% | 14.14 | 7.35 | 0.52 |
| 50-75% | 10.96 | 7.79 | 0.71 |
| 75-100% (grass) | 9.22 | 8.59 | 0.93 |

SR spans 2.7x top->bottom; RR spans only 1.4x — RR flattens the scene's detail profile.

**Mechanism this implies (two independent levers, two symptoms):**
- **RR's fidelity is capped by the G-buffer guide**, and our guide is a stub: specular albedo
  hard `0`, roughness hard `1`, normal/albedo from a *second* march (`voxel.comp` ~2656). Where
  the guide is thin RR falls back to heavy temporal smoothing — a roughly uniform quality floor
  that sits *above* SR's smeared grass and *below* SR's crisp cliffs. => equalisation.
- **SR uses no guide**, so its quality tracks **reprojection correctness**: crisp where history
  aligns, smeared where it does not.

| symptom | governed by | fix |
| --- | --- | --- |
| regional SR smear | reprojection / jitter-MV correctness | MV/jitter contract work |
| RR uniform softening ("spread") | G-buffer fidelity | real specular/roughness/normal from the *same* trace |

The "shake" is not observable in a still; it needs the temporal map (previous paragraph).

**Ranked suspects, all cheap to test one at a time:**

1. **We lie about HDR.** `IsHDR` is required by RR, but the color we bind is still
   `VK_FORMAT_R8G8B8A8_UNORM` (`DlssInterop` line ~198) and the output too. RR is told the
   signal is FP16 linear radiance. The denoiser's temporal model then accumulates a
   crushed/quantised signal, and the output goes through an 8-bit path. This is very likely a
   large part of the instability (and of the cost, since NGX converts).
   -> **Next real change: FP16.** `VK_FORMAT_R16G16B16A16_SFLOAT` for RR color in + output,
   shader writes linear radiance, tone-map/LDR-encode after RR (pack or core present pass).
2. **G-buffer retrace uses the *jittered* ray while MVs use the *unjittered* pixel.**
   `voxel.comp` ~2648-2670 re-traces with `rayDir` (jittered via `u_Jitter`) and reuses the
   jittered `clipDepth`, but `curNdc` for the MV is `(pixel + 0.5)` with no jitter
   (~2627). Mixing a jittered depth with an unjittered position puts the reconstructed point
   slightly off the surface; the error is sub-pixel but changes every frame with the jitter
   phase — exactly the frequency that shows up as shimmer. Either reconstruct with the same
   jitter everywhere, or take depth/normal/albedo from the *same* trace as the color.
3. **MV units / scale.** `MV_Scale_X/Y` currently falls back to `1.0` when Java passes 0, and
   MVs are emitted in render pixels, y-down, `MV = prev - cur`. Verify against the RR guide
   with a static scene and a deliberate slow pan; if MVs were wrong we would expect ghosting,
   not just shimmer, so this is the least likely of the three.
4. **Clear the history when it matters.** `Reset` is currently driven by the existing logic;
   verify it fires on RR bring-up (the first RR frame after `P`), otherwise RR inherits SR's
   history buffer state.

#### 14.1c In-game: the MV debug views localise the defect  [STRONGEST SPATIAL CLUE YET]

We, **standing still**, opened the DLSS SDK debug overlay (`ShowDlssIndicator` registry key,
dev DLL) and cycled the `Ctrl+Alt+F12` views. Two independent visuals agree:

- **Motion-vector overlay** (`DebugOverlay: <...>MotionVector`; our 310.9 dev DLL names the mode
  `ParamMotionVector`): the regions that are **blurred/smeared in the final image show non-zero
  (heat-map coloured) motion vectors**, while the **crisp regions are ~black (MV ~= 0)** — with
  the camera still and the terrain static.
- A **newer "grid of white dots" overlay**: the dot lattice is **clean over the crisp terrain**
  and **smeared/distorted over exactly the blurred terrain**, and the dot pattern's dirty/clean
  boundary **matches the terrain's dirty/clean boundary**.

**Interpretation.** A static camera over static geometry must yield **MV ~= 0** everywhere
(modulo the sub-pixel jitter we deliberately exclude from MV). Region-localised non-zero MV
that *co-moves with the artifact* is a real defect signature — the first **spatial** measurement
that independently agrees with §14.1b's regional structure. It favours defect **family 2**
(reprojection / MV bookkeeping), but "colour here, black there" alone does **not** prove the MV
*values* are wrong. Three mechanisms produce that picture:

| # | mechanism | fingerprint | fits? |
| - | --- | --- | --- |
| a | MV includes the sub-pixel **jitter** | colours the **whole** frame uniformly, not regionally | **no** (crisp regions are black) |
| b | **depth-reprojection MV** is over-sensitive to **near / high-gradient** geometry | colours **near/edge** regions, black on flat far surfaces | **yes** — matches grass-bad / cliffs-fine |
| c | the region genuinely **moves** (animation) | only if the terrain animates; does not falsify MV correctness | open |

Mechanism (b) is already a ranked suspect: §14.1 suspect 2 and `voxel.comp` ~2614-2646 derive
MV by reprojecting a point reconstructed from **the jittered ray's `clipDepth`** placed at the
**unjittered** pixel-center NDC. That jittered-depth / unjittered-position mismatch has a
screen-error that grows with the pixel's depth gradient (large near the camera, ~0 on flat far
surfaces) and changes every frame with the jitter phase — i.e. the **shimmer** frequency, not a
static bias. It is the best code-level match for the observed regional pattern.

**Objective test — ALREADY BUILT, no rebuild.** Stand still and toggle the **"force motion
vectors to zero"** key (default **J** = `KEY_DLSS_MVZERO` -> `forceMvZero` -> `u_MvSign=(0,0)`,
so the shader writes MV = 0 for every pixel):

- Smear **disappears** -> reprojection *via MV* is the mechanism (family 2). With the regional
  MV colours, it means those pixels' MVs are wrong/non-zero when static.
- Smear **stays** -> the history is being corrupted by something *else* DLSS reads
  (depth/disocclusion, NaN) -> family 1, and the MV colours are a symptom, not the cause.

Control: **`H`** (reset history every frame) already sharpened SR, so `H` separates "history
blend" from "spatial/inputs". The corroborating read we got ("black = DLSS trusts last
frame at the same spot -> crisp; colour = fetch history elsewhere -> wrong/noisy fetch -> smear")
is correct and is exactly why the **J** test is decisive for the *mechanism* — though it cannot
say *which* MV is wrong.

**Overlay transcription (ours; "non production" dev line), with strings verified in our 310.9 dev
DLL:**
- `DebugOverlay: <mode> (Ctrl+Alt+Shift+F12, Ctrl+Alt+F12)  DebugSize: Window (Ctrl+Alt+F11)`
- `JitterConfig: 0 (Ctrl+Alt+F9)  SwapJitter: OFF (Ctrl+Alt+F10)`  (we read "SmartJitter";
  the DLL string is `... JitterConfig: %d (%s)  SwapJitter: %s (%s)`)
- `Render Preset: K`, `... Quality (0.6667)  (1707,961 -> 2560,1441)`, `# Jitter Offsets: %d / %d`
- Overlay-mode list from the DLL: `None, ParamColor, ParamMotionVector, ParamDepth,
  ParamJitterOffset, ParamTrans, ParamExposure, ParamExposureTest, ParamBiasCurrent, ParamAlpha`.

#### 14.1d RESULT of the `J` MV-zero probe  [CONFIRMED: MV feed is the dominant mechanism]

In-game, standing still, toggling **"force motion vectors to zero"** (default `J` ->
`forceMvZero` -> `u_MvSign = (0,0)`):

- the **blur/smear disappeared**,
- the **per-pixel shake/jitter disappeared**,
- and the SDK **motion-vector overlay went fully black**.

The MV overlay without `J` showed **non-zero (heat-map coloured) MV in exactly the smeared
regions and ~black in the crisp regions**; the newer dot-grid overlay smeared over the *same*
region, and its dirty/clean boundary matched the terrain's. So:

1. **The re-projection feed (motion vectors) is the dominant cause** of the static smear *and*
   the visible shake — this is defect **family 2** (§14.1c), not depth/disocclusion/NaN.
2. **`J` is a diagnostic, not the fix.** Forcing MV = 0 also produces the expected
   **ghosting/trails while moving** and **breaks re-focus on zoom/turn**, because it disables
   reprojection entirely. The real deliverable is *correct* MVs, not zero MVs.
3. The shake being killed by `J` also means the **sub-pixel jitter itself is not the bug** —
   the shake is the reconstructor mis-warping history because it is handed wrong MVs. Correct
   jitter is already being generated (phase count = `8*(target/render)^2` = 18 at Quality, the
   NVIDIA minimum; offsets are inside `[-0.5,0.5]`). The red-dot scatter we saw is a
   *debug-key* artifact: `JITTER_SCALES` contains a `2.0` entry that pushes offsets to `[-1,1]`
   (outside NVIDIA's `[-0.5,0.5]` bound => red pixels, guide §8.4.1). Remove the debug keys and
   pin the scale to 1.0 and that class of corruption cannot happen.

**Why MVs are non-zero while static — the exact algebra.** The shader emits
`mv = (prevVP . InvVP . ndc - ndc)` scaled to pixels (`voxel.comp` ~2622-2645). If the camera
is static then `prevVP == VP`, so `prevVP . InvVP == I` and **MV is exactly 0 for every depth**,
independent of the jitter/depth value. Therefore any observed non-zero MV while static implies
`prevFrameVp != vp`, i.e. **the view-projection matrix is changing between frames** (camera
translation and/or rotation and/or projection), not a per-pixel depth bug. The depth-dependent
pattern (near grass coloured, far cliffs black) points at **translation** (a translation's screen
displacement scales as `1/depth`; a rotation would colour all depths evenly). The next step is
therefore to log, per frame while still, `camState.pos` and `max|vp - prevFrameVp|` and see what
moves — see §14.4 step 1.

#### 14.1e MEASURED: `prevFrameVp == vp` while static  [§14.1d's premise is FALSIFIED]

The `[VoxelR][MV_DIAG]` matrix probe ran in-game (2026-11-12). Standing still ~10 s, every sample
(27 in a row, up to `f=5460`) printed:

```
dRotProj=0.000e+00  dTrans=0.000e+00  dProjRow=0.000e+00
camPos=(-163.721648, 113.934268, -305.443913)   [identical every line]
```

So while genuinely still, **the view-projection is bit-identical frame to frame**. By the algebra
in §14.1d this forces **MV ≡ 0 on static pixels**. The earlier reading that "the MV overlay showed
non-zero MV in the smeared regions while static" therefore cannot hold for a *perfectly* still
frame; either those overlay captures were made during/just after motion (stale history), or the MV
overlay view is not what we think it is.

**Important — the `J` key cannot explain the zeros:** `forceMvZero` only sets `u_MvSign = (0,0)`,
which scales the *emitted* MV. The MV_DIAG probe reads `vp` vs `prevFrameVp` (camera matrices), so
toggling `J` cannot affect it. The zeros are a real property of the camera, not of `J`.

Consequences a clean direct measurement must resolve:
- If the actual MV texture is **~0 while still**, then `J` changing a *still* image means the
  compared frames were not actually still — the smear is a **motion-time** wrong-MV / stale-history
  effect, and §14.1d's "MV-zero fixes the *static* blur" must be reinterpreted (it suppresses
  history, partly by disabling reprojection).
- If the actual MV texture is **non-zero while still**, then the matrix probe misses something
  (e.g. the MV path does not use the same `vp/invVp` we logged) and §14.1d stands.

**New probe (build SHA `6705…B0FB`):** the MV_DIAG block now also does a direct GPU readback of the
*actual* interop MV texture (`computeMvTex`, the same image DLSS consumes) every 30 frames and logs
`max|mvx| max|mvy| mean|mv| movingPx(>0.02px) mvSign forceMvZero`. Measurement, not algebra, and it
prints the `J` state so the two can never be confused again.

#### 14.1f ROOT CAUSE FOUND: float32 world-space round-trip in the MV shader  [FIXED]

**Measured** (build `6705…`, static camera, `forceMvZero=off`, `mvSign=(1,1)`):
`max|mvx|≈0.76 px`, `max|mvy|≈0.39 px`, `mean|mv|≈0.070 px`, and **61 % of pixels** had
`|mv|>0.02 px`. The values were *periodic with the jitter phase* (sampling every 30 frames advances
the 18-tap Halton index by 12 ⇒ period 3, exactly what the log showed), i.e. the MV depended on the
jitter — a violation of `jitteredMV = false`.

**Why, despite `prevVP == VP`:** the old shader computed
`mv = prevVP · unproject(InvVP, ndc) − ndc`, i.e. unproject to **world space** (`~300` units) and
reproject. In float32 the large translation terms catastrophically cancel. A float32 simulation of
that exact path gives `mean|mv| = 0.080 px, max = 0.17 px` — matching the measured `0.070 px`
almost exactly. Because `clipDepth` comes from the **jittered** ray, the residual's per-pixel value
varies with the jitter ⇒ the MV field is jitter-correlated; DLSS then reprojects history by a
wrong sub-pixel offset every frame ⇒ static smear + shimmer/shake. `J` (MV=0) removed it because it
removed the noisy reprojection; it was never a "wrong sign".

**Fix (reference formulation).** Compute a single `clipToPrevClip = prevVP · inverse(VP)` **once per
frame on the CPU in double precision**, pass it as `u_ClipToPrevClip`, and apply it to the clip
position in the shader (same formulation as dxvk-remix/MCVR). Double is essential — a float32
product is *still* off identity by ~1e-4 (≈0.06 px); double is off by ~1e-13:

| formulation | mean \|mv\| static | max \|mv\| static |
|---|---|---|
| old two-step (world round-trip, float32) | 0.080 px | 0.17 px |
| single `clipToPrev` matrix, float32 product | 0.059 px | 0.06 px |
| single `clipToPrev` matrix, **double** product | **0.00001 px** | **0.0000 px** |

Changes: `voxel.comp` MV block now uses `u_ClipToPrevClip`; `VoxelRenderer.setCommonUniforms` builds
`cachedClipToPrevVp = (float)(prevVP_d · inv(VP_d))` via `org.joml.Matrix4d` (build `69A7…D833`).
The `MV_DIAG` probe is retained to confirm `mean|mv| → ~0` on the next static test.

#### 14.1g Residual static "vibration": the reported jitter sign  [FIX applied]

**MV fix confirmed end-to-end.** With the `69A7…D833` build the `actualMV` probe now reads, on a
static camera:

```
actualMV 1707x961 max|mvx|=0.0000 max|mvy|=0.0000 mean|mv|=0.0000 movingPx=0/1640427 (0.00%)
         mvSign=(1,1) forceMvZero=off
```

`movingPx = 0` — the MV feed is now exactly correct, so the remaining static shake is *not* MV.

**What DLSS actually wants.** Guide §3.7.3: `InJitterOffset` is "the jitter applied to the
**projection matrix** for viewport jitter", expressed in render-resolution pixels, y-down
(§3.7.1.1 sets the Quality phase count to 18 — our `jitterSequenceLength` is already 18). That is the
**image/content displacement**, which is the *negative* of the sample-position offset. Our raygen
casts invocation `n` at `pixel + 0.5 + u_Jitter`, shifting content by `−u_Jitter`, so the correct
report is `−u_Jitter`.

**Reference confirmation.** dxvk-remix `RtCamera::applyAndGetJitter` (`src/dxvk/rtx_render/
rtx_camera.cpp`) does:

```cpp
ratioX = Sign(proj[2][3]);  ratioY = -ratioX;
clipJitter.x = pixelJitter.x / renderW * ratioX * 2;
clipJitter.y = pixelJitter.y / renderH * ratioY * 2;
proj[2][0] += clipJitter.x;   proj[2][1] += clipJitter.y;
outPixelJitter = pixelJitter;          // reported to NGX unchanged
```

A fixed world point then moves `+pixelJitter.x` (right) and `+pixelJitter.y` (**down**, y-down); the
caller comments "The DLSS y coordinate is pointing down" (`rtx_dlss.cpp:229`). So the reported value
is the content shift, and our equivalent is `−u_Jitter = (−jitterX, −jitterY)`.

**Old value was wrong on Y.** `JITTER_MODE=1` reported `(−hx, −hy)`: X correct, Y inverted. That
doubles the vertical phase error and reads as vertical shake/jaggies while static. The never-tested
mode 3 is `(−hx, +hy) = −u_Jitter`. The old offline-oracle ranking over its *three* modes is
consistent with this: mode1 (flip X) 0.90 > mode2 (flip Y) 0.79 > mode0 (none) 0.73 — each single
flip helped, so flipping both should win.

**Change:** `JITTER_MODE` 1 → 3 (build `677F…1FE1`). `u_Jitter` itself is unchanged (`(hx,−hy)`), so
the *applied* ray jitter is identical; only the value reported to NGX changed. The `actualMV` diag
line now also prints `jitter=[mode= applied= reported=]` so the log proves what NGX receives.

If this is still not perfectly stable, the remaining axis question is settled objectively with the
SDK dev DLL's `CTRL+ALT+F9` jitter-config hotkey (§3.18.1.1) on a static scene — the config that
stabilises tells us the exact net sign/scale — rather than by eye.

#### 14.1h Shader packs stopped applying: ">8 image uniforms" (a side effect of the RR G-buffer)  [FIXED]

**Symptom.** No shader pack could be applied (`Pack '...' FAILED to compile`). The full link log
(the line *after* the truncated error message) was:

```
[VoxelR] Compute program link error in 'voxel_pack_rt lighting test_pass_gi':
Compute info
------------
(0) : error C7624: OpenGL does not allow greater than 8 image uniforms
```

**Root cause.** The core declares **7** `image2D` uniforms (bindings 0-6): the two display images
plus the DLSS motion image and the 4-image Ray-Reconstruction G-buffer. A multipass program is built
from that same core prelude *and* injects its own 3 output images (`u_PassColor/Hit/Depth`, bindings
2-4), i.e. **10** declared image uniforms vs. `GL_MAX_IMAGE_UNITS = 8`. This regressed for *every*
pack with `passes` (`rt lighting test` 3, `aetheria` 3, `volumetric test` 2) the moment the RR
G-buffer added bindings 3-6; before that the core had only 3 images (0-2) and passes reached 6.

**Fix (generic, no pack edits).** The core's DLSS/RR output images are written only by the host
`main()`, which is *after* the `PACK_PASS_SPLICE` marker and therefore never part of a pass. So
`voxel.comp` now wraps bindings 2-6 in `#ifndef VOXELR_PASS_PROGRAM`, and `ShaderPack.assemblePass`
emits `#define VOXELR_PASS_PROGRAM 1` at the header splice. Pass programs keep only
`u_ColorOutput`/`u_DepthOutput` (0-1, so pack hooks such as `voxelr_main` that call
`imageSize(u_ColorOutput)` still compile) + their own 3 = **5** images. The main march is unaffected
(7 images). Verified by preprocessing the real source with `gcc -E`: pass = 2 + 3 = 5, main = 7.

Build `06614C00...E112`. Docs: [`SHADER_API_DOC.md`](../SHADER_API_DOC.md) §Multi-pass.

#### 14.1i Post-pass effects vanished under DLSS (volumetrics / haze)  [FIXED]

**Symptom.** With `rt lighting test` active, turning DLSS on dropped all the **post-pass**
effects: full volumetric lighting, the haze, in-air block glow, indirect in-scatter. The
low-frequency GI (a **pre** pass) still showed, so it looked like a partial pack incompatibility.

**Cause (host wiring, not the pack).** `drawCompute` had two mutually exclusive frame paths:

```java
dispatchPasses(cam, vp, false);   // PRE passes — always run
dispatchCompute(cam, vp);         // main march -> interop color image
if (dlssPath) {
    ... dlss.evaluate() ...       // POST passes were NEVER run here
} else {
    if (hasPostPass()) { copyMainBody(); dispatchPasses(cam, vp, true); }
    blitComputeToMain(...);
}
```

A pack's **pre** pass (`gi`) writes a GL texture the march samples (`u_PassColor_gi`), so it
survives. Its **post** passes (`vol`, `vmcomp`) write GL-only textures, and the DLSS color input
is the *interop* image (Vulkan/NGX-shared memory) — so the composite never reached NGX. The old
comment said as much: *"Compute post passes are skipped on this path (their output is GL-only,
not VK-shared)."*

**Fix (generic, benefits any pack, zero cost when unused).** On the DLSS path, if a post pass
exists, run the post passes and fold the **final display image** — the last post pass, i.e.
exactly what `blitComputeToMain` would have presented — into the interop inputs *before*
`dlss.evaluate()`:

- `copyMainBody()` snapshots the march into `mainBody*` (unchanged), then `dispatchPasses(post)`.
- **New `feedDisplayToInterop()`**: blits `lastPostPass().colorTex` (RGBA16F) into
  `computeColorTex` (RGBA8 interop) via `blitShader` + a lazily-created `interopBlitFbo`
  (`glCopyImageSubData` cannot convert formats), then restores the present-time viewport/blend/depth
  state. Depth is deliberately **left as the march depth**: post passes write into their *own*
  depth images and a composite is not required to re-emit depth, so copying the pass output could
  clobber the interop depth with undefined data. The march depth matches the geometry the composite
  is built over, so DLSS reprojects/occludes correctly.
- Gated on `hasPostPass()`, so the single-pass path, the pack-less core, and every non-DLSS path are
  byte-for-byte unchanged.

Supporting correctness fix: `ensurePassTextures` now sizes pass textures to the **render**
resolution (`computeTexWidth/Height`, i.e. the DLSS internal res when live), not the window, and
`ensureMainBodyTextures` re-allocates on a size change — so a live resize or SR↔RR toggle can no
longer leave pass/main-body textures at a stale size. `ensureComputeTextures()` is now also called
once up front in `drawCompute` (idempotent) so targets are resolved before the pre passes allocate.

Build `9405FF06...B690EC`.

### 14.2 ~52% frame-rate drop with RR  [OPEN, deferred until 14.1 is settled]

Measured: `submit+wait` 1.2 ms -> 4.1 ms and `glFinish` 1.2 ms -> 6.6 ms, i.e. DLSS evaluate
alone grew by ~4-8 ms. If the pre-RR frame is ~8-10 ms, that is the whole regression.

Contributors, in likely order:
1. **The primary ray is traced twice.** `u_WriteGBuffer` re-traces every primary ray
   (`voxelr_trace(...)` at `voxel.comp` ~2656) purely to recover `baseColor / normal / pos`.
   In a voxel marcher the primary march is the dominant per-frame cost, so this roughly
   doubles the expensive part. Correct fix: have the core expose the hit payload the pack's
   `voxelr_main` already computed (or let the pack write the G-buffer from the same trace),
   instead of marching again.
2. RR itself is heavier than SR (transformer denoiser, 4 extra inputs + matrices).
3. Extra interop images/barriers + `glFinish` handshake around every evaluate.
4. LDR-vs-HDR mismatch forces NGX-side conversion work (fixed by 14.1.1).

Do not chase this until the stability question is answered.

### 14.3 "Do we *need* RR to fix the smear?"  [NO]

No. The smear was never inherent to SR. Evidence already in this document:
- The `H` test (reset history every frame) made the image **sharp** => the blur is the temporal
  history blend, not the spatial upscale.
- Therefore the smear is caused by the history being warped/trusted incorrectly, i.e. by the
  MV/jitter feed, not by SR's algorithm.

So a correct MV/jitter/depth contract should give a smear-free **SR** too, at ~1/3 of RR's
cost. RR is a quality upgrade (better denoise of the RT signal) and a convenience (it tolerates
imperfect inputs), not the fix for smear.

Practical plan: treat 14.1 as an **SR** investigation as well — fix the jitter/MV/depth contract
and re-test SR with `P` toggled off. If SR is then smear-free, RR becomes an optional quality
mode instead of a requirement; if SR is still smeared but RR is clean, the remaining difference
is the history/denoiser model and RR is the answer.

### 14.4 Next actions (ordered)

**Step P — packs apply again, then DLSS-value test on the RT path (2026-11-12).** §14.1h restored
shader-pack compiling; §14.1i restored post-pass effects (volumetrics/haze) under DLSS. Immediate
goal: verify in-game that `rt lighting test` shows its volumetric/haze under DLSS, then measure DLSS
**on the ray-traced pack**, which drops fps to ~30 where the ~1.2 ms fixed quality overhead is worth
it — unlike the 220+ fps base march, where DLSS only holds fps back. Compare RT-path fps with DLSS
off vs SR on, one variable at a time, before touching RR. Confirm no GL errors in `latest.log` and
that the non-DLSS path is visually unchanged.

**Step 0 — `J` MV-zero probe — DONE (2026-11-12).** Result: it fixed the blur *and* the shake,
and the MV overlay went black. MV/reprojection is the dominant mechanism (§14.1d). MV-zero is
**not** the fix (ghosts/trails when moving, broken refocus). Proceed to step 1 to find why the
view-projection changes while still.

1. **Find why `prevFrameVp != vp` while static (§14.1d).** *[INSTRUMENTED 2026-11-12: a
   TEMPORARY `[VoxelR][MV_DIAG]` log in `VoxelRenderer.dispatchCompute` prints, every 30
   frames while DLSS is active, the per-frame VP delta split into `dRotProj` (3x3 =
   rotation*projection), `dTrans` (translation column 12-14) and `dProjRow` (3,7,11,15), plus
   the camera position. Read it while standing still: translation changing => camera pos moves;
   3x3 changing but translation flat => rotation/projection; all ~0 => VP is stable and the MV
   bug is elsewhere. Remove the block once identified.]*
2. **Remove the jitter debug controls and lock the correct jitter.** *[DONE 2026-11-12: jitter
   keybinds F4/F7/K/N/O and the whole focus-sweep + `jitterMode`/`jitterAxis`/`JITTER_SCALES`
   machinery deleted; `JITTER_MODE = 1`, `JITTER_SCALE = 1.0`, both axes. Jitter math unchanged
   and already correct. Builds clean, jar deployed.]*
3. **Spatial stability map (§14.1a).** Hold still, capture N frames, log per-block
   frame-to-frame |Δ| for SR and RR. Confirms the MV fix removed the regional defect and catches
   any residual march degeneracy.
4. Fix whichever residual family remains: degenerate march rays / hit classification
   (category 1), if the map still shows anything after the MV fix.
5. FP16 HDR RR color + output + post-tonemap (14.1.1) — removes the "we lie about HDR"
   quantisation shimmer and NGX's conversion cost.
6. G-buffer from the main trace instead of a second march (14.2.1) — also makes 14.1.2 moot.
7. Re-test: SR vs RR on the same static view, then a slow pan, and `H` reset for reference.
8. Only then profile the FPS delta honestly (per-pass GPU timing, not wall clock).

### 14.5 Live DLSS mode switching from the settings screen (2026-11-13)

The VoxelR config screen now has a **DLSS Mode** selector (`VoxelRSelector`, cycles
`Off → DLAA → Quality → Balanced → Performance → Ultra Performance`). It sets
`cfg.dlssMode` *and* `cfg.vkDlss` (any non-`Off` value enables the upscaler) and persists,
then applies **live** with no restart.

This needed almost no new engine work — the pipeline was already mode-change safe:
- `DlssSubsystem.configure()` re-reads `cfg.dlssMode` every frame and, on a change, sets
  `internalWidth = 0`, `reconstructionReady = false` (history invalid) and `backend.requestReset()`.
- `DlssInterop.ensure()` already destroys + recreates the interop images and the NGX feature
  whenever the size / `perfQuality` / preset changes — the same path the `L` preset key uses.

Two additions:
- `VoxelRSelector` widget (label left, value right, click/key to cycle), styled like `VoxelRToggle`.
- `DlssSubsystem.ensureBackend()` — lazily (re)creates the backend from the live `VulkanCore.get()`
  so enabling DLSS from the screen works even if it was off at launch; if the device isn't up yet it
  returns false and `vkDlss` persists (comes up next launch). This also closes the old gap where
  `configure()` alone could never bring the backend back after a shutdown.

DLAA = `renderScale 1.0` (internal == native, full-cost rays, temporal AA). Expect a one-frame
reset/hiccup on any mode change while NGX re-creates the feature — not a glitch.

Build `B38CBC72...9740`.

### 14.6 Known limitation: sub-resolution passes compound with the DLSS render scale  [DOCUMENTED]

`res` is a fraction of the **render** resolution, and DLSS reduces the render resolution, so
the two reduce **multiplicatively**. At 2K a `res: 0.5` pass is `1280×720` with DLSS off but
`426×240` under Ultra Performance. Relative quality is unchanged (still the same fraction of
the march), but absolute detail drops with the mode, and DLSS cannot reconstruct sharp
reflection detail from a ~240p buffer. `res: 1.0` compositing passes must stay render-relative
(1:1 with the march/interop), so the fix is not to make `res` native-relative globally.

Possible future fix (not implemented; documented in [`SHADER_API_DOC.md`](../SHADER_API_DOC.md) §"Pass resolution and
DLSS"): an optional per-pass `resNative` (fraction of native) and/or a `minHeight` floor so a
pack can pin a buffer's absolute resolution. Decision 2026-11-13: document only for now.

### 14.7 `rt lighting test` fixes: RR vs sky, vanishing volumetric glow, stained-glass tint (2026-11-13)

Three reports against the RT pack, diagnosed and fixed. Two are pack-side, one is core data.

**1. RR alters the sky (and "light stuff" over it).** The DLSS-RR G-buffer is written by the core
`voxel.comp` `main()` under `u_WriteGBuffer`. For a miss (sky) it wrote `albedo = gh.color` (the
sky/fog colour), normal `(0,1,0)`, linear depth `u_FogFar`. RR **demodulates** the colour by the
diffuse albedo and re-modulates, so feeding the sky colour as albedo makes RR treat the background
as a re-lightable surface. Worse with this pack: the `vmcomp` post pass composites volumetric
scatter *over* the sky (`S + sky·Ta`) while the G-buffer albedo is still the bare fog colour, so
`demod = colour / sky = Ta + S/sky` — near the sun (bright `S`, dark-ish sky) that ratio is huge,
and RR amplifies it. **Fix:** write a **white** albedo for no-geometry pixels
(`albedo = gh.hit ? gh.baseColor : vec3(1.0)`). RR's demodulation then becomes a no-op and it
denoises/passes through exactly what the pack rendered for that sky pixel, scatter included.
Opaque hits are unchanged (still the unlit base albedo). Generic to every pack; costs nothing when
RR is off. (This replaces the §11 "sky albedo = hit.color" convention.)

**2. Volumetric light glow vanished when walking a short distance away.** The `vol` pass integrates
the traced emitter list through `vm_glowOccluded(x, VM_VOL_GLOW_MAX)`, and `VM_VOL_GLOW_MAX` was
**2** while the *surface* lighting samples `VM_LIGHT_MAX` **6**. The core uploads the emitter list
**camera-sorted, nearest-first** (`VoxelRenderer.updateLightSources` → `LightSourceStore.nearest`,
64 within 64 blocks). So the volumetric glow only ever saw the two emitters nearest *the camera*:
as the player moved, a lantern that was still lighting surfaces (rank ≤ 6) could fall to rank 3+
and its glow + haze snapped off, then snapped back on when approached. **Fix (pack):** raise
`VM_VOL_GLOW_MAX` to **6** so the volume sees the same emitter set as surfaces. The per-light
radius gate keeps it cheap — the costly `vm_transmit` shadow ray only runs for emitters actually
inside their (scaled) falloff radius at the sample point, so the four extra slots are near-free
(distance checks + a few traces in a dense room).

**3. Light through coloured glass got no colour/tint.** Two causes:

- **Stained glass was not transmissive at all.** `BlockMaterialTable` matches by exact registry
  path (`equals("glass")`, `equals("glass_pane")`, `equals("tinted_glass")`), so
  `red_stained_glass` / `*_stained_glass_pane` fell through to the opaque default
  (`transparency 0`). A pack's transmissive walk hits `if (m.transparency <= 0.0) return vec3(0.0)`
  → the shadow/GI/volume ray is treated as **fully blocked** behind stained glass: no light passes
  and therefore no tint. **Fix (core data):** `addStainedGlassFamily` adds every
  `*stained_glass*` block with the same `transparency 0.85` as plain glass (the stain colour is
  the block's own texture/albedo, which the pack already reads). Benefits any pack.
- **Even for plain glass the tint was weak.** `vm_transmit` used
  `mix(vec3(1), sh.baseColor, 1 - m.transparency)` → for `transparency 0.85` that is only a **15 %**
  mix toward the colour, so a pane barely tinted. **Fix (pack):** tint by the pane's own **hue**
  at a dedicated strength `VM_TRANSMIT_TINT = 0.85`: `mix(vec3(1), hue, VM_TRANSMIT_TINT)`, with
  `hue = baseColor / max(baseColor)` so a bright face cannot boost transmitted energy. Clear glass
  (near-white albedo) stays clear; stained glass tints strongly; `vm_bounceRay` uses the same rule
  so GI through a stained pane is coloured too.

**Confirmed intended (not a bug):** the faint green cast where sunlight lands on/around a green
block is **GI colour bleed** (`vm_leaf` accumulates `baseColor` of reachable surfaces), the
multi-bounce term. Left as-is.

Build `D55568DB...AC534`. Pack knobs changed: `VM_VOL_GLOW_MAX` 2→6, new `VM_TRANSMIT_TINT 0.85`;
`light.comp` `vm_transmit` / `vm_bounceRay`; core `voxel.comp` sky albedo + `BlockMaterialTable`
stained-glass family. Needs in-game verification.

### 14.8 Glass transmitted-light fix (cutout hook) + FPS regression revert (2026-11-13)

In-game feedback on `D55568DB...AC534`: (a) frame time rose after §14.7, (b) the volumetric glow still
pops away when stepping back, (c) sunlight through glass still casts a *tinted outline shadow* while
the light itself gets no tint, (d) the RR sky fix did not take.

**Glass — real root cause (corrects/supersedes §14.7's "transparency was 0 / tint weak" view).**
The core march's cutout alpha test `if (texColor.a >= 0.5)` (two sites: full-voxel `marchRay` and the
AABB path) drops **any** hit whose sampled texel alpha < 0.5. That is correct for alpha-mapped
plants/leaves, but wrong for TRANSLUCENT blocks. Measured straight from the 26.1.2 client jar
(`assets/minecraft/textures/block`):

| texture | texels alpha<128 | texels alpha>=128 |
|---|---|---|
| `glass.png` | **191/256 (alpha 0)** | 65 (alpha 255) |
| `red_stained_glass.png` | **191/256 (alpha 102)** | 65 (alpha 155–163) |
| `tinted_glass.png` | 196/256 (alpha 110) | 60 (alpha 200) |

(Transparent glass texels carry RGB (128,128,128) → hue white → no tint; stained glass is (153,51,51)
across the whole face.) So a shadow/GI ray registers **only the opaque border texels**: the light
passes through the transparent middle **untinted and unoccluded**, while the border casts a
stain-coloured **outline** shadow — exactly what we saw. (Material transparency was already
0.85 for glass/stained glass, so `vm_transmit` *would* have tinted; it simply never received a hit.)

**Fix (core API + pack).**
- Core `voxel.comp`: new core global `bool voxelr_penetrating = false;`, new hook prototype
  `bool voxelr_cutout(uint blockId, float alpha);`, guarded default `return alpha >= 0.5;`, and both
  cutout sites now call `voxelr_cutout(bi, texColor.a)`. Default behaviour is byte-for-byte the same,
  so every non-pack render and every opaque block is unchanged.
- Pack `rt lighting test`: `manifest.json` adds the override `voxelr_cutout`; `light.comp` adds the
  override (`if (alpha >= 0.5) return true; return voxelr_penetrating && voxelr_material(blockId).transparency > 0.0;`)
  and a helper `vm_traceThru()` that sets `voxelr_penetrating` around a single `voxelr_trace`.
  `vm_transmit` and `vm_bounceRay` now trace via `vm_traceThru`, so sun-shadow, traced-block-light,
  GI and volumetric rays all register transmissive panes at any texel and tint/attenuate them
  uniformly (no more outline). The **primary** ray in `main.comp` still uses `voxelr_trace` with the
  flag clear, so glass keeps its see-through look.

**FPS regression — reverted.** §14.7 raised `VM_VOL_GLOW_MAX` 2→6 in the `vol` pass. In a
multi-light room every in-range emitter fires a `vm_transmit` shadow ray at **every** march step, so
this is a real per-step cost; it measured as a multi-% frame-time drop and did **not** fix the glow.
Reverted to 2.

**Still open (needs more specifics):**
- Volumetric glow still pops away when moving a few blocks — the "camera-sorted cap" theory is
  disproven (cap 6 did not help), so the cause is something else.
- RR still alters the sky with the white-albedo G-buffer fix in place.

Build `8774B7A0...8752`. Pack: `voxelr_cutout` override + `vm_traceThru`, `VM_VOL_GLOW_MAX` back to 2;
core: `voxelr_cutout` hook + `voxelr_penetrating`. Needs in-game verification.

### 14.9 Root cause of the vanishing volumetric haze: light-info default was blanket sky=0 (2026-11-13)

In-game: "the volumetric lighting disappears even when RR is off" — so it is **not** an RR/denoiser
artifact. That, plus the §14.7 cap experiment (raising `VM_VOL_GLOW_MAX` to 6 did not help), pointed
away from the emitter list and at the **sky field** the whole medium is built on.

**Evidence from the live log (`latest.log`).**
- `light: sections=220 slots=104` was **constant for the whole 30-minute session** while
  `pendingCols` churned (181–900) and 1614 `server light capture found nothing after 10 tries`.
  So ~94 % of the visible region had **no light section at all**.
- `dumpLightDebug` on one column showed the captured set was only `y = -1..2`; the section
  *above* the terrain (`(-1,3,0)`) and the deep ones (`(-1,-2/-3,0)`) read `word=0x00000000`.
  Section `(-1,2,0)` — which *was* captured — showed `skyU=15 hasSky=false`.

**Root cause.** `captureColumn()` (server) keeps a section only when the light engine has a
`DataLayer` for it (`if (sky == null && block == null) continue`). Vanilla stores **no sky layer for
a uniformly full-sky section** (and no block layer for a uniformly-dark one), so those sections are
skipped and never enter the store. The GPU light-info buffer was then prefilled with
`MemoryUtil.memSet(lbuf, 0)` — a blanket **sky=0, block=0** word. Net effect: every uncaptured
**open-air** section reported sky exposure **0**. Packs read that as "sealed", so
`vm_skyOnlyLight` (ambient/haze), the GI sky gate, the indirect sky term and the `VM_CAVE_DARK`
mask all went dark for most of the render distance — the haze only existed in the small captured
patch and "vanished a few blocks away".

This also contradicted the code's own contract: `LightDataStore.buildLightInfo`'s javadoc said the
caller pre-fills "**sky=15**, block=0", and `LightSectionData`'s own default uniform sky is 15
(which is why the captured section above showed `skyU=15`). The blanket-zero prefill was the odd
one out.

**Fix (core, general).** In `VoxelRenderer.buildSpatialIndex`, prefill the light-info buffer
per **section** from the column heightmap (`ColumnHeightMap.columnTop`, already rebuilt immediately
above from the live node set): a section whose lowest Y is strictly above its column's terrain top
defaults to **sky=15** (it is open sky); every other section defaults to **0** (sealed — no leak).
Captured data overwrites this exactly as before. So uncaptured open air now reads correct sky
everywhere, while caves/deep sections stay dark (no sky leak). Cost is one O(sizeX·sizeZ·sizeY)
fill per spatial-index rebuild (only when the player crosses a chunk boundary), not per frame.
No pack changes; benefits every pack that reads sky exposure.

**Also updated:** the `buildLightInfo` javadoc to describe the per-section default.

**Not yet done (follow-ups):**
- `VkRTScene.rebuildLightInfo` still uses the blanket `memSet(tmp, 0)` default; the same
  heightmap-aware default should be mirrored there (Vulkan `rtApi` path — not the one in use).
- The far-column capture spam (`captureColumn` permanently gives up after `CAPTURE_RETRY_LIMIT`
  and those columns are re-requested every frame) is still a CPU/GC wart worth fixing.

Build `398EB92C...E399`. Core only (`VoxelRenderer` + `LightDataStore` javadoc). Needs in-game
verification: haze/ambient should now be present across the whole render distance, not just
a patch, and no cave glow should appear.

### 14.10 The 14.9 fix was too coarse: fold the host heightmap into the pack's sky test (2026-11-13)

In-game: still turning off. Correct — §14.9 only defaulted sections **entirely above** their column's
terrain top to sky=15. But the air the player actually looks through lives in the **surface
section** (the one that contains the terrain), and a surface section is a *mixed* section, so the
core default deliberately left it 0 (it could contain a cave). And when the server capture missed
that column, the section is uncaptured → word 0 → sky 0 → `clamp(sky*3,0,1)` gate 0 → the whole
sky/indirect/haze term snaps off. So §14.9 lit only the high air, not the air at eye level.

**Fix (pack, `rt lighting test/light.comp`).** Added `vm_hmapSky(bp)`, which reads the core's fine
column heightmap straight out of the binding-16 buffer tail (same layout/index the core march uses
for its sky jump: `heightmap[dx*sizeZ + dz]`, value = `maxY + 64`, `0xFFFFFFFF` = unmeasured), and
returns true when `bp.y > top`. `vm_skyLevel()` now returns `max(field, hmap)` — i.e. it only ever
**raises** a cell that is genuinely above its column's terrain, and never reports sealed for a cell
under open sky.

This is leak-safe by construction: a cave/roofed cell is always **at or below** its own column top
(the top is the max over the whole 16x16 column, so if any block is overhead the cell is below it),
so it can never be raised. It is independent of the patchy baked field, so the gate no longer
depends on whether the server capture covered a section.

Why this is the right layer: sky exposure feeds `skyGate` (GI), `caveMask` (ambient) and the volume
haze, all via `clamp(sky*3,0,1)` — effectively binary — so a single missing section made the whole
lit look snap off. The core owns the heightmap; the pack owns how it uses sky. No core rebuild
needed for this one (pack reload), but the §14.9 core default stays as a complement (it also fixes
the DDA path and any pack that reads the raw word).

**Follow-up (cleaner API):** expose a guarded core hook `bool voxelr_seesSky(vec3 p)` (default from
the same heightmap) so packs query this instead of reaching into the core's `heightmap[]` internals.

Needs in-game verification: haze/ambient and surface indirect light should now be stable
across the render distance and no longer snap off when stepping back; sealed caves must stay dark.

### 14.11 Selective revert of risky core changes (2026-11-21)

After the DLSS work, issues 2 (volumetric haze at distance/angle) and 4 (RR brightens the sky) were
still unresolved and the last few fixes missed. Rather than keep iterating blind, the risky changes
were **selectively reverted**: only those that alter core march behavior or Java logic that runs with
**no shader pack active**. Bug fixes and the new light-data feature were kept.

Reverted (restores the pre-DLSS behavior byte-for-byte on the native / no-pack path):
- **§14.9 core light-info default** (`VoxelRenderer.buildSpatialIndex`): restored the blanket
  `MemoryUtil.memSet(lbuf, 0)` prefill and the old comment; removed the per-section heightmap loop.
  The `buildLightInfo` javadoc was restored too. This was the #1 risk: it changed the light data the
  core's own `readLight`/ambient reads, with no pack present.
- **Temporary `MV_DIAG` probes**: removed both blocks (the per-frame matrix-delta log and the
  `glGetTexImage` MV readback) plus the `mvDiagBuf` field. These were debug-only and cost a real
  per-frame GPU stall/log spam.
- **Half-pixel shift when DLSS is off** (`voxel.comp main()`): `screenPos` now branches on
  `u_WriteMotion` — the jittered pixel-center base `(vec2(pixel) + 0.5 + u_Jitter)` only on the DLSS
  path, and the original pixel-corner base `vec2(pixel)` otherwise, so the no-DLSS image is unchanged.
- **Duplicate `P` keybind**: `KEY_DLSS_RR` moved from `P` (which `KEY_PACK_MENU` owns) to `R`.

**Kept (not reverted), because they are bug fixes or the light-data feature:**
- Light-data extractor / 64-block emitter list (`LightSourceStore`, `cpuEmission`, `voxelr_lightSource`,
  buffer texture unit 19) — data only, the core never shades with it.
- Material table transparency + stained-glass family (`BlockMaterialTable`, `voxelr_material`) — data
  only, read solely by packs.
- `voxelr_cutout` hook (default `alpha >= 0.5`, identical to the old inline test).
- `dist = t` / `t + bestT` (ray-parameter, public `RayHit` contract fix); `hit.face`/`hit.normal`
  `lastFace ^ 1u` flip (feeds only the RR G-buffer and the pack contract — the core march color does
  not read them, confirmed).
- `u_AtlasLodBias` atlas-LOD scaling: `DlssSubsystem.atlasLodBias()` returns `0f` when DLSS is
  inactive, so `lodScale = exp2(0) = 1` — the native path is unchanged.
- `VOXELR_PASS_PROGRAM` pass-assembly guard, `blit.frag` sharpen/debug (gated on `u_Sharpen > 0`,
  `u_DebugMode`), render-res pass sizing, DLSS config defaults (`renderPath = compute`, `vkDlss =
  false`, `vkDebugTest = false`).

**Note:** issue 2's pack-side fix from §14.10 (`vm_hmapSky` reading the core `heightmap[]` tail)
**stays in the pack**, so the `rt lighting test` haze behavior is unaffected even though the §14.9
core default is gone — the core returns to blanket `sky=0` for uncaptured sections, and the pack
still raises genuine open-sky cells from the heightmap itself.

Issues 2 and 4 remain **open but documented, not chased further** for now (see §14.7–14.10).




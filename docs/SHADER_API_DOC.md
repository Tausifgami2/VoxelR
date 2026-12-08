# VoxelR Shader API & Packs

Shader packs are GLSL modules composed **on top** of the core `voxel.comp`
march (compose-on-top model; see **API reference** and **Contract & versioning** below).
A pack replaces individual hooks (`voxelr_sky`, `voxelr_trace`, …) — it never
needs a full march unless it asks for one.

## Quick start

1. Install the mod, join a world, set `renderPath=compute` (config `VoxelR.json`
   in the config dir, or `auto`).
2. **P** opens the **Shader Pack Menu** — a vanilla-styled list of
   `(default)` plus every discovered pack, with a details panel and an
   **Apply Selected** button. Selecting `(default)` returns to the core march.

## Installing a pack

Drop a folder with a `manifest.json` into `config/voxelr/packs/<name>/`, then
open the menu with **P**, select it, Apply. No game restart needed.

```
config/voxelr/packs/my-pack/
  manifest.json
  anything.comp
```

> The JAR ships no demo packs (BUNDLED_PACKS is empty); packs load from the
> config directory. A future build may bundle examples again under the same
> external-overrides-bundled rule.

## manifest.json

```json
{
  "name": "my-pack",
  "description": "Optional one-liner.",
  "api": 1,
  "overrides": ["voxelr_sky"],
  "features": ["VOXELR_ONE_BOUNCE"],
  "files": [
    { "path": "header.comp", "target": "header" },
    { "path": "sky.comp",    "target": "hooks" }
  ],
  "passes": [
    { "id": "waterRefl", "file": "waterRefl.comp", "stage": "pre", "res": 0.25 },
    { "id": "bloom",     "file": "bloom.comp",     "stage": "post", "res": 0.5 }
  ]
}
```

| Field | Meaning |
|---|---|
| `name` | Pack id. Must match the folder name for external packs. |
| `api` | API version this pack is written against (1 = this release). |
| `overrides` | Hook names this pack re-implements. Each emits `#define VOXELR_PROVIDES_<hook>`, which makes the core default for that hook compile out (`#ifndef` guard). Valid: `voxelr_main`, `voxelr_trace`, `voxelr_sky`, `voxelr_light`, `voxelr_material`, `voxelr_cutout`, `voxelr_bounce_hit`, `voxelr_fresnel`, `voxelr_volume`, `voxelr_player`, and `main` (full control — the pack then owns the output-image writes). See **API reference** below for every signature. |
| `features` | Tier feature switches baked as `#define VOXELR_<name>`. None are on by default. Available: `VOXELR_ONE_BOUNCE`, `VOXELR_VOLUMETRIC`, `VOXELR_SELFSHADE`, `VOXELR_WATER_SSR`, `VOXELR_PBR`. These are **reserved names for packs to feature-test**; the core implements no effects. The material API itself is always on (see **PBR** below). |
| `files` | Module list. Each is spliced into the core assembly: `target: "header"` goes at the **PACK_HEADER_SPLICE** marker (before the core's guarded defaults — declare your uniforms/structs/defines here), `target: "hooks"` goes at the **PACK_HOOK_SPLICE** marker (after the defaults — define your hook overrides here). Modules are concatenated in manifest order. |
| `passes` | Optional own-resolution compute passes (see **Multi-pass** below). Omit the field entirely (or leave it empty / all `enabled:false`) and the core renders exactly as before — no extra buffers, no extra dispatches, no extra cost. |

## API reference

The exact v1 surface as it exists in `voxel.comp`. A hook override must match its
signature byte-for-byte; the helpers are plain calls. We split the surface into
hooks (replaceable), callable helpers, structs, and the data a pack can read.

### Override hooks

Set `#define VOXELR_PROVIDES_<hook>` and write a body with the exact signature.

| Hook | Signature | Default | What it does |
|---|---|---|---|
| `voxelr_trace` | `void voxelr_trace(vec3 ro, vec3 rd, float maxDist, out RayHit hit)` | DDA march (`marchRay`) | The ray tracer: fills one `RayHit` for a ray. |
| `voxelr_sky` | `vec3 voxelr_sky(vec3 rd, RayHit hit)` | `u_FogColor.rgb` | Color for rays that hit nothing. |
| `voxelr_light` | `vec3 voxelr_light(uint blockId, uint face, vec3 pos)` | `readFaceLight` / `readFaceLightSmooth` | Light color at a surface hit. |
| `voxelr_material` | `SurfaceParams voxelr_material(uint blockId)` | reads `buf_Materials` (unit 6) | Per-block PBR data. |
| `voxelr_cutout` | `bool voxelr_cutout(uint blockId, float alpha)` | `alpha >= 0.5` | Alpha/cutout test for a hit texel. |
| `voxelr_bounce_hit` | `bool voxelr_bounce_hit(vec3 pos, vec3 outNormal, vec3 reflDir, float bias, float maxDist, out RayHit hit)` | lifts the origin, then `voxelr_trace` | One reflection bounce. |
| `voxelr_fresnel` | `float voxelr_fresnel(float cosTheta, float f0)` | Schlick Fresnel | Reflection energy falloff. |
| `voxelr_volume` | `vec3 voxelr_volume(vec3 ro, vec3 rd, float maxDist, RayHit hit)` | `vec3(0.0)` | Volumetric term. |
| `voxelr_player` | `bool voxelr_player(vec3 ro, vec3 rd, inout RayHit hit)` | `false` | Optional hook to merge a player hit into a ray. |
| `voxelr_main` | `vec4 voxelr_main(vec3 ro, vec3 rd, out float outClipDepth, out float outMaskHit, out float outMaskSurf)` | trace → shade → sky/fog | Whole pixel; returns `(color, alpha)`. |
| `main` | `void main()` | host image writes | Full control. Only with `VOXELR_PROVIDES_main`; the pack then owns the output writes. |

`outMaskHit`/`outMaskSurf` are water bookkeeping kept for signature stability;
the host `main()` does not consume them today. The live output contract is color
+ depth (see **Data surfaces**).

### Globals a pack can set

| Global | What it does |
|---|---|
| `bool voxelr_penetrating` | Set `true` around a **secondary** (shadow/GI/refraction) trace so a `voxelr_cutout` override accepts sub-threshold texels in translucent blocks (glass/ice) and lets the walk pass through and tint them. Leave `false` for the primary ray. |

It pairs with `voxelr_cutout`: the default cutout (`alpha >= 0.5`) ignores it, so
non-transmissive renders are unchanged. A pack that walks through glass sets it
around those traces and overrides `voxelr_cutout` to accept the texel when set.
The core never reads it on its own.

### Callable helpers

**Tracing and shading**

| Function | What it does |
|---|---|
| `MarchResult marchRay(vec3 ro, vec3 rd, float maxDist, inout float hitWater, inout float surfY, inout vec4 waterCol, inout float waterDepth)` | Raw voxel DDA; the default `voxelr_trace` wraps it. `MarchResult` carries `color, clipDepth, hitSomething, hitDist, normal, blockId, face, light, baseColor, kind`. |
| `vec3 shadeSurface(vec3 vanillaLight, vec3 albedo)` | `albedo * light` (no diurnal term). |
| `vec3 coreFogColor(float ambientLight)` | Vanilla-style sky/fog color from ambient light. |
| `vec3 applyVanillaFog(vec3 col, vec3 worldPos)` | Applies the vanilla spherical + cylindrical fog model. |
| `float fogLinear(float d, float start, float end)` | 0→1 fog ramp between `start` and `end`. |
| `float lightCurve(float v)` | Light response curve. |

**World data**

| Function | What it does |
|---|---|
| `uint readBlockId(uint slot, uint i)` | Block id from a chunk slot (palette-aware). |
| `void lookupChunk(ivec3 chunkId, out uint slot, out uint maskLo, out uint maskHi, out bool isWater)` | Chunk → slot, occupancy masks, water flag. |
| `vec3 readLight(ivec3 blockPos)` | Combined vanilla light color at a block. |
| `vec3 readFaceLight(ivec3 cell, uint face)` | Flat per-face light. |
| `vec3 readFaceLightSmooth(ivec3 cell, uint face, vec3 hitPos)` | Interpolated light (only within 24 blocks of the camera). |
| `vec3 faceNormalVec(uint face)` | Normal for face index 0–5. |
| `bool hitTriangle(vec3 ro, vec3 rd, vec3 v0, vec3 v1, vec3 v2, out float t, out vec2 uv)` | Triangle intersect (cross/shape blocks). |
| `bool voxelr_lightSource(int i, out vec3 pos, out vec3 color, out float radius, out float intensity)` | Entry `i` of the host's nearest-emitter list (unit 19). Callable, not overridable. |

**Math and safety**

| Function | What it does |
|---|---|
| `sanitize(...)` | NaN/Inf/negative guard; overloads for `float`, `vec2`, `vec3`, `vec4`. |
| `vec2 voxelr_octEncode(vec3 n)` | Octahedral normal encode. |
| `vec3 voxelr_octDecode(vec2 f)` | Octahedral normal decode. |
| `vec4 voxelr_packHit(RayHit h)` | Pack a hit into a pass payload (`x=t`, `yz`=oct normal, `w`=kind). |
| `void voxelr_unpackHit(vec4 p, inout RayHit h)` | Unpack a pass payload back into a `RayHit`. |

**Player model** (callable; nothing runs automatically)

| Function | What it does |
|---|---|
| `bool playerTrace(vec3 ro, vec3 rd, float maxDist, out PlayerHit ph)` | Ray vs the local player model (figure + held items + cape). |
| `PlayerHit playerProbe(vec3 ro, vec3 rd, float maxDist)` | Convenience wrapper returning the struct. |
| `vec3 playerSkinSample(PlayerHit ph)` | Real skin texel, or the fallback color. |
| `vec3 playerCapeSample(PlayerHit ph)` | Real cape texel, or the fallback color. |

Held items have no dedicated texture: sample `u_Atlas` with `ph.uv` when
`ph.flags & PFLAG_ITEM`. Skin and cape live in `buf_PlayerSkin` (unit 8) and
`buf_PlayerCape` (unit 11).

### Structs

```glsl
struct RayHit {
    bool  hit;          // an opaque hit was found
    float t;            // distance to the hit (world units)
    vec3  pos;          // world-space hit position
    vec3  normal;       // surface normal
    uint  blockId;      // runtime block id (0 = none)
    uint  face;         // 0..5 face convention
    vec3  light;        // vanilla light color at the hit
    vec3  baseColor;    // unlit albedo (atlas * face shade * tint)
    uint  kind;         // 0 voxel, 1 AABB, 2 triangle/cross, 3 water
    float waterSurfY;   // highest water surface crossed (-1e6 = none)
    vec3  rayDir;       // ray that produced the hit
    vec3  rayOrigin;    // origin of that ray
    vec3  color;        // display color after water/sky
    float clipDepth;    // clip depth to write (1.0 = sky)
    float waterAlpha;   // water blend weight (<0 = no water)
    vec3  waterColor;   // tinted water color
    float maskHit;      // legacy water bookkeeping
    float maskSurf;     // legacy water bookkeeping
};

struct MarchResult {
    vec3  color;        // shaded display color
    float clipDepth;    // clip depth to write
    bool  hitSomething; // an opaque/water hit was found
    float hitDist;      // distance to the hit
    vec3  normal;       // surface normal
    uint  blockId;      // block id (0 = none)
    uint  face;         // 0..5 face convention
    vec3  light;        // vanilla light color at the hit
    vec3  baseColor;    // unlit albedo
    uint  kind;         // 0 voxel, 1 AABB, 2 triangle/cross, 3 water
};

struct SurfaceParams {
    float refl;          // 0..1 reflectivity
    float gloss;         // 0..1 specular sharpness
    float metal;         // 0..1 metallic
    vec3  tint;          // material tint
    float transparency;  // 0 opaque .. 1 clear (data only)
};

struct PlayerHit {
    bool  hit;
    float t;
    vec3  pos;
    vec3  normal;
    vec3  lp;     // cube-local hit (0..1 per axis)
    vec2  uv;     // hit mapped into the cube's UV rect
    uint  part;   // 0 head, 1 body, 2/3 arms, 4/5 legs, 12/13 items, 14 cape
    uint  flags;  // PFLAG_OUTER / PFLAG_ITEM / PFLAG_CAPE
    uint  cube;   // cube index
    uint  face;   // 0..5 skin-atlas face
    vec2  fuv;    // face-local uv (0..1)
};
```

Under `VOXELR_PROFILE` a `RayHit` also carries per-ray march counters (steps,
block tests, water steps, exit reason, …); those are diagnostic only.

Constants: `PLAYER_MAX_CUBES = 64`, `PFLAG_OUTER = 1`, `PFLAG_ITEM = 2`,
`PFLAG_CAPE = 4`.

Other helpers exist but are not part of the stable contract: `cornerLight`,
`readVoxelWord`, `unpack565`, `posMod`, `tintPk`, `synthWaterSurface`, `tNudge`,
`faceDP`, `sampleAtlasGrad`/`sampleAtlasIso`, and the player `skinTexel`/
`skinRegionRect`/`skinOverlayRect`. Atlas mip selection uses the per-invocation
globals `g_AtlasDdx`/`g_AtlasDdy`.

### Data surfaces

**Image outputs** (written by the host `main()`; a pass gets its own outputs injected):

| Binding | Image | Format | When |
|---|---|---|---|
| 0 | `u_ColorOutput` | rgba8 | always |
| 1 | `u_DepthOutput` | r32f | always |
| 2 | `u_MotionOutput` | rg16f | DLSS only |
| 3 | `u_DiffuseOutput` | rgba8 | Ray Reconstruction only |
| 4 | `u_SpecularOutput` | rgba8 | Ray Reconstruction only |
| 5 | `u_NormalRoughOutput` | rgba16f | Ray Reconstruction only |
| 6 | `u_LinearDepthOutput` | r32f | Ray Reconstruction only |

**Storage buffers (16 blocks):** `vd0..vd7` (block ids; bindings 0, 2, 10–15),
`spatialIdx` (3), `atlasUVs` (4), `tintType` (5), `chunkColors` (6),
`shapeOffsets` (7), `shapeData` (8), `occupancyMasks` (9), `ProfCounters` (16 —
the heightmap lives in this block).

That is **16 declared blocks** across non-contiguous binding indices; index 1 is
the host's `nodeMeta` buffer, which is bound in Java but not declared in
`voxel.comp`, so it is not a shader storage block.

**Buffer textures:** `buf_skyLight`, `buf_blockLight`, `buf_lightInfo`,
`buf_Materials` (unit 6), `buf_LightSources` (unit 19), `playerProxy` (unit 12).

**2D textures:** `u_Atlas` (unit 0), `buf_PlayerSkin` (unit 8),
`buf_PlayerCape` (unit 11).

**Key uniforms:** `u_CameraPos`, `u_ViewProjection`, `u_InverseViewProjection`,
`u_InverseDirProjection`, `u_Jitter`, `u_FogFar`/`u_FogNear`/`u_FogColor`,
`u_AmbientLight`, `u_SkyFactor`, `u_BlockFactor`, `u_BrightnessFactor`,
`u_SkyLightColor`, `u_AmbientColor`, `u_SpatialOrigin`/`u_SpatialSize`,
`u_SmoothLighting`, `u_LightCount`.

### Tier defines

`features` bake `#define VOXELR_<name>`. The reserved names are
`VOXELR_ONE_BOUNCE`, `VOXELR_RECURSIVE`, `VOXELR_VOLUMETRIC`,
`VOXELR_SELFSHADE`, `VOXELR_WATER_SSR`, and `VOXELR_PBR`. They are pack-side
switch names: the core implements no effect, and the material API is always
compiled in.

## PBR (per-block materials)

VoxelR PBR is **per-block material properties**, not a resource-pack texture
feature (that is the separate LabPBR-style path, not shipped yet). Every block id
has a row in a table the host builds from the vanilla registry —
`(refl, gloss, metal, tint, transparency)` — uploaded as the buffer texture
`buf_Materials` on **unit 6**, laid out as two RGBA32F texels per id:

```
texel [id*2]   = (id, refl, gloss, metal)
texel [id*2+1] = (tint.r, tint.g, tint.b, transparency)
```

**The core ships the data API only — no material effect.** `voxelr_material()`
is always compiled in and reads the table; the default march never calls it, so
it costs nothing. A pack decides what to do with the values. Two policy-free
utilities help you build reflections without re-deriving the details:

```glsl
// one reflection ray, origin lifted off the surface so it cannot self-hit
bool  voxelr_bounce_hit(vec3 pos, vec3 outNormal, vec3 reflDir,
                        float bias, float maxDist, out RayHit hit);
// Schlick Fresnel (dielectrics f0≈0.04, metals f0≈tint luminance)
float voxelr_fresnel(float cosTheta, float f0);
```

Single bounce:

```glsl
SurfaceParams m = voxelr_material(hit.blockId);   // <- the data
if (m.refl > 0.01) {
    vec3 n = normalize(hit.normal);
    RayHit h2;
    voxelr_bounce_hit(hit.pos, n, reflect(normalize(hit.rayDir), n), 0.05, u_FogFar, h2);
    vec3 env = h2.hit ? h2.color : voxelr_sky(reflect(normalize(hit.rayDir), n), h2);
    col = mix(col, env * mix(vec3(1.0), m.tint, m.metal), m.refl * m.gloss);
}
```

### Recursive (multi-bounce) reflections — fully author-controlled

There is **no core bounce count, distance or falloff**. Recursion is a loop
*around* `voxelr_trace` that the pack writes, so every parameter is the author's:
cost scales with what they choose, and a pack aimed at high-end GPUs can set
more bounces than one aimed at integrated graphics. Energy must fall with depth
or it diverges — multiply the running path weight by the surface reflectivity
(and Fresnel) each bounce, and stop early when it drops below an epsilon:

```glsl
#define MAX_BOUNCES     2        // 0 = none, 1 = single, N = recursive
#define BOUNCE_BIAS     0.05
#define BOUNCE_MAX_DIST 0.0      // 0 = u_FogFar, else a fixed reach in world units
#define BOUNCE_EPS      0.01

float maxDist = BOUNCE_MAX_DIST > 0.0 ? BOUNCE_MAX_DIST : u_FogFar;
vec3 p = hit.pos, n = normalize(hit.normal), d = normalize(hit.rayDir);
vec3 path = vec3(1.0);
for (int b = 0; b < MAX_BOUNCES; b++) {
    SurfaceParams m = voxelr_material(hit.blockId);
    float f0 = m.metal > 0.5 ? dot(m.tint, vec3(0.2126,0.7152,0.0722)) : 0.04;
    float k  = clamp(m.refl * voxelr_fresnel(clamp(dot(-d, n), 0.0, 1.0), f0), 0.0, 1.0);
    if (k < BOUNCE_EPS) break;
    path *= k;
    vec3 tint = m.metal > 0.5 ? m.tint : vec3(1.0);
    vec3 dir  = reflect(d, n);
    RayHit h2;
    voxelr_bounce_hit(p, n, dir, BOUNCE_BIAS, maxDist, h2);
    if (!h2.hit) { col += path * tint * voxelr_sky(dir, h2); break; }
    col += path * tint * h2.color;
    p = h2.pos; n = normalize(h2.normal); d = dir;   // next surface
}
```

### Transparency (data only)

`SurfaceParams.transparency` (0 = opaque, 1 = clear) is the fraction of light
that passes through, for glass/ice-style surfaces. It is **data**; the core
march stops at the first opaque hit, so a pack cannot cheaply see *through* a
solid cube — compositing what is behind (and any refraction) is pack work, and
true see-through needs core march-through support. Exposed now so packs can
start using it; not consumed by the core.

A ready-made example lives in the profile as the external pack **`material test`**
(`config/voxelr/packs/material test/`): it overrides `voxelr_main`, reads
`voxelr_material()`, and runs the recursive loop above with `MAX_BOUNCES`,
`BOUNCE_BIAS`, `BOUNCE_MAX_DIST`, `BOUNCE_EPS` and `BOUNCE_FRESNEL` all as
editable defines. Set `MAT_DEBUG 1` at the top of its `main.comp` to paint the
raw table instead (`red = refl`, `green = gloss`, `blue = metal`) — a quick way
to confirm the data is reaching GLSL.

### Ray-traced lighting + GI — `rt lighting test`

The external pack **`rt lighting test`** (`config/voxelr/packs/rt lighting test/`)
is the "whole thing" reference: it overrides `voxelr_main` and, for a solid
opaque voxel surface, replaces the core's flat `albedo * vanillaLight` shade
with real traced lighting:

```
col = albedo * (vm_skyOnlyLight(faceCell) * VM_AMBIENT // sky+ambient (block term removed)
              + vm_tracedBlockLight(p, n) * VM_BLOCK_LIGHT // real traced lights + shadows
              + vm_emissionColor(hit.blockId) * VM_BLOCK_EMISSION // an emitter's own glow
              + vm_sunTint() * ndl * shadow * VM_SUN       // real sun + shadow
              + giSample * VM_GI) * VM_EXPOSURE            // accumulated GI
```

* **Shadows** — by default **one deterministic** cutout-aware ray toward
  `u_SunDir`, so there is *zero* per-pixel randomness: crisp hard shadows.
  `VM_SHADOW_RAYS > 1` adds a jittered cone for a soft penumbra (at the cost of
  spatial noise).
* **Block light (replaces vanilla)** — with `VM_REPLACE_BLOCKLIGHT 1` the vanilla
  block-light term is *removed* and replaced by `vm_tracedBlockLight()`: it walks
  the host's per-frame nearest-emitter list (`voxelr_lightSource`, unit 19), does
  distance + `ndl` falloff inside each emitter's radius, and fires one
  cutout-aware `voxelr_trace` shadow ray per light (`VM_LIGHT_SHADOW`), so a
  lantern really lights and shadows the world instead of filling a spread field.
  `VM_LIGHT_MAX` caps how many nearest lights are traced per surface (the cost
  lever). A source block's *own* face glow comes from `vm_emissionColor()` via
  the pack-declared `buf_BlockEmission` table (unit 9). Set
  `VM_REPLACE_BLOCKLIGHT 0` to keep the vanilla term and add traced light on top.
* **GI** — computed in the reduced-res **`gi` pre pass** (stage `"pre"`,
  `selfFeedback`), which traces `VM_GI_RAYS` cosine-hemisphere rays and
  **temporally accumulates** them (reprojected by the hit point, rejected when
  the hit depth jumps by `VM_GI_REJECT`). The main march just samples
  `u_PassColor_gi` — it shoots no random rays, which is what removes the old
  salt-and-pepper noise. `VM_GI_BLEND` trades noise (high) vs ghosting (low).
  The bounce's outgoing light uses the same model (sky/ambient + traced lights +
  emission), so a lantern's light actually bounces. `VM_GI_BOUNCES 2` adds a
  **second real bounce** (unrolled — GLSL has no recursion), so light travels
  sun → floor → wall → surface and fills a room from one shaft; it roughly doubles
  the GI ray cost (`VM_GI_RAYS2` / `VM_GI_BOUNCE_GAIN` tune it).
* **Volumetric medium** — the reduced-res `selfFeedback` post pass. Sun/moon
  shafts are single-scattered with a forward HG lobe, plus an isotropic lobe and a
  **multiple-scattering** term that grows with optical depth (`VM_VOL_MULTI`), so
  the air *around* a shaft lights up and a shaft fills the room instead of being a
  hard spotlight. The accumulated `gi`/block buffer is also in-scattered
  (`VM_VOL_GI`), which is what makes a room brighten from one sun shaft — for both
  bounced **sun** and bounced **block** light. Per-step `vm_glowOccluded()`
  integrates the emitter list so a sea lantern glows in the dust (no leak through
  a sealed hole). The sky haze is occlusion-aware. `VM_VOL_DEBUG` isolates sun vs
  block light (0 both, 1 sun, 2 block); `VM_DEBUG_VOL` views the buffer.
* **Sealed interiors** — a fully enclosed space is genuinely dark and
  time-of-day stable: the bounce ambient (`VM_GI_SKY_MODE`), the escaped-ray sky
  (`VM_GI_ESCAPE_SKY`, which only adds sky when the escape point really sees sky)
  and the volume haze (`VM_VOL_AMBIENT_FIELD`) all use the occlusion-aware sky
  field, `VM_GI_SKY_GATE` denies an enclosed pixel any indirect sky at all, and
  `VM_CAVE_DARK` masks the vanilla ambient floor away where sky exposure is 0.
  Missing light data (`VM_UNKNOWN_SKY 0`) is treated as dark, never as sky.
  Outdoors is unaffected (sky exposure is 15 day *and* night).

Ordering matters: `light.comp` is listed **before** `main.comp` because the
`header` splice runs before the core's symbols exist and GLSL needs a
declaration before use — so anything touching `buf_lightInfo` / `voxelr_trace` /
`buf_LightSources` (`vm_blockLight`, `vm_skyOnlyLight`, `vm_tracedBlockLight`,
`vm_tracedGlow`, `vm_sunVisibility`, `vm_gi`) lives in `light.comp`. The
per-block emission table is **not** core-declared, so this pack declares
`layout(binding = 9) uniform usamplerBuffer buf_BlockEmission;` itself (the host
still binds it on unit 9). Debug the surface terms with `VM_DEBUG` (1 albedo,
2 ambient, 3 direct sun, 4 GI, 5 shadow visibility, 6 traced block light,
7 self emission).

## Multi-pass

Packs can run extra compute passes at their **own resolution**, either before
the main march (`"stage": "pre"`) or after it (`"stage": "post"`). The usual
win: a ¼-resolution reflection/AO pass traces ~1/16 of the rays the full march
spends on the same work. The feature is fully opt-in — a pack that declares no
passes is byte-for-byte equivalent to the old single-pass core (no buffers
allocated, no barriers, no dispatches).

```json
"passes": [
  { "id": "waterRefl", "file": "water_refl.comp", "stage": "pre",  "res": 0.25 },
  { "id": "bloom",     "file": "bloom.comp",      "stage": "post", "res": 0.5, "enabled": true }
]
```

| Field | Meaning |
|---|---|
| `id` | Unique pass id: `[A-Za-z0-9_]+`. Becomes the define `VOXELR_PASS_<id>` and the sampler names below. |
| `file` | Pack module containing at least a `voxelr_pass` function (same path rules as `files`). |
| `stage` | `"pre"` (default, before the march) or `"post"` (after it). |
| `res` | Fraction of the **render** resolution, clamped `0.01..1`. Textures are `round(renderRes * res)`. The render resolution is the internal, DLSS-fed resolution when the upscaler is live, and the window otherwise (identical when DLSS is off). A "full sized buffer at ¼ cost" is just a *memory* choice — traces still run at whatever resolution you pick. |
| `enabled` | Default `true`. Hot-switchable: flip to `false` and re-apply to disable without deleting the entry. |

#### Pass resolution and DLSS (read this before picking `res`)

Pass resolution is a fraction of the **render** resolution, and the render
resolution is itself reduced by DLSS. So the two reductions **multiply**: a
sub-resolution pass shrinks by both its own `res` *and* the DLSS render scale.
At 2K (`2560×1440`) a `res: 0.5` pass becomes:

| DLSS mode | render res | 0.5 pass buffer |
|---|---|---|
| Off | 2560×1440 | 1280×720 |
| Quality (2/3) | 1707×960 | 853×480 |
| Performance (0.5) | 1280×720 | 640×360 |
| Ultra (1/3) | 853×480 | **426×240** |

Consequences for pack authors:

- **Relative** quality is preserved — the pass is still the same fraction of the
  march as without DLSS, so the pack's internal balance doesn't change.
- **Absolute** detail drops with the mode. At Ultra Performance a half-res
  reflection buffer is ~240p; DLSS reconstructs the *final composited image*, and
  it cannot invent sharp reflection detail the pass never sampled, nor clean
  stochastic reflection noise at that sample count. Expect soft/mushy or
  shimmering crisp reflections in that regime — pick `res` for the *worst* mode
  you intend to support.
- A pass declared at `res: 1.0` **must** stay at render resolution so it
  composites 1:1 with the march/interop; that is why `res` is render-relative
  rather than native-relative. Only sub-resolution buffers could sensibly be
  decoupled from the DLSS scale, and there is currently **no per-pass option to
  do so** — this is a known limitation, not a bug. If a fixed absolute
  reflection resolution is ever needed, the intended extension is an optional
  per-pass `resNative` (fraction of native) and/or a `minHeight` floor.

Execution order is **all pre passes, then all post passes**, each keeping its
manifest-relative order. Pass *i* can read every earlier pass's output; the main
march can read the pre passes; the *last* post pass is what gets blitted to the
screen. A pack can declare at most **3** enabled passes (the host has 8 free
sampler units; each pass consume `color, hit` units, plus the post-main copy
takes 2 more). Pass programs must also fit the **8 image-uniform** limit
(`GL_MAX_IMAGE_UNITS`): the core's DLSS/RR output images (bindings 2-6) are
compiled out of pass programs via `VOXELR_PASS_PROGRAM`, so a pass declares only
the two display images (`u_ColorOutput`/`u_DepthOutput`, bindings 0-1) plus its
own three outputs (bindings 2-4) = 5 total. (Without that guard a pass would
declare 7 host + 3 pass = 10 image uniforms and fail to link with
`error C7624: OpenGL does not allow greater than 8 image uniforms`.)

Pass programs get the exact same core as the main march: same prelude (`#version`,
SSBO bindings, the octahedral-hit + `voxelr_packHit`/`unpackHit` helpers), the
pack's header/hook modules, and the host's per-frame uniforms —
`voxelr_trace`, `VOXELR_*` features, everything. The pack's file must define a
function with this signature:

```glsl
vec4 voxelr_pass(ivec2 pixel, vec3 rayDir, inout RayHit hit);
// returns the color to store in u_PassColor[pixel]; hit is packed into u_PassHit
```

The host calls it, seeds `hit` already with `hit=false, t=-1, kind=0,
normal=(0,1,0), clipDepth=1`, stores the returned color in `u_PassColor`
(RGBA16F), the packed hit in `u_PassHit` (RGBA32F: `x=t` negative=miss,
`yz`=octahedral normal, `w`=kind) and `hit.clipDepth` in `u_PassDepth` (R32F).
A **post** pass also sees the fully-resolved main image as:

```glsl
uniform sampler2D u_MainColor; // full-res march color (unit 13)
uniform sampler2D u_MainDepth; // full-res march clip depth (unit 14)
```

Under DLSS the host runs the post passes too and hands the **last post pass** (the same
display source that would be blitted) to the upscaler, so post-pass effects (volumetrics,
haze, bloom, …) are reconstructed rather than dropped. The upscaler's depth is the main
march depth — a composite is not required to re-emit depth — so effects that move geometry
perceptually (parallax, refraction) are not reflected in DLSS's depth. Nothing changes when
the upscaler is off.

### Depth and display post passes

The final image is the last enabled post pass, and the non-DLSS present path uses
that pass's **own** depth image. A pure 2D composite that leaves `hit.clipDepth`
at its seeded `1.0` therefore presents a depth buffer of all-1.0, and entities
render through solid terrain. A pass that can become the display source must
re-emit the march depth:

```glsl
uniform sampler2D u_MainDepth;                 // main march clip depth (unit 14)
...
hit.clipDepth = texture(u_MainDepth, uv).r;    // keep entity occlusion intact
```

`rt lighting test`'s `comp.comp` and `aetheria`'s `dropletrefract` both do this.
A display pass that omits it presents all-1.0 depth, and entities show through
solid terrain.

### Reading pass outputs

Every pass and the main march can sample earlier passes by declaring (in a
header module):

```glsl
uniform sampler2D u_PassColor_<id>; // color of pass <id>
uniform sampler2D u_PassHit_<id>;   // packed hit of pass <id>
```

Uniforms are bound to fixed texture slots, and **declared-but-missing uniforms
are a no-op** — so a pack that guards with `#if defined(VOXELR_PASS_waterRefl)`
compiles cleanly against a core/pack combo where that pass does not exist. The
define is emitted for the pass's own file too, so the pass knows its own id is
active.

### Zero-cost guarantee

No `passes` key, an empty list, or all-disabled entries ⇒ the host creates no
pass programs, no pass textures and issues no extra dispatches/barriers; the
frame order is exactly the original march → blit.

## What a hook sees

Everything the core march sees: the 16 SSBO blocks (binding indices `0`, `2`, `3–9`, `10–15`, `16`), the block atlas
(`u_Atlas`, unit 0), the light buffer textures (`buf_skyLight`/`buf_blockLight`/
`buf_lightInfo`), the two base output images (`u_ColorOutput` binding 0,
`u_DepthOutput` binding 1), the DLSS motion image (`u_MotionOutput`, binding 2)
and the Ray Reconstruction G-buffer (bindings 3–6) when those paths are active,
plus the host's per-frame uniforms (`u_CameraPos`, `u_FogFar`/`u_FogNear`,
`u_AmbientLight`, `u_SmoothLighting`, `u_ViewProjection`,
`u_InverseDirProjection`, …).

Uniforms the host sets but the core does **not** declare — and that packs may
opt into by declaring them in a **header** module — include:

```glsl
uniform vec3 u_SunDir;    // normalized celestial sun direction
uniform vec3 u_MoonDir;
uniform float u_Time;     // world time in seconds
uniform float u_BrightnessFactor; // gamma option
layout(binding = 9) uniform usamplerBuffer buf_BlockEmission; // per-block-state emission (unit 9)
```

These are set every frame by `VoxelRenderer.setCommonUniforms` on the active
program; a pack just re-declares the ones it reads in a header module.

Note the counterpart: the **emissive light-source list is core-declared** —
`uniform samplerBuffer buf_LightSources;` (unit 19) and `uniform int u_LightCount;`
exist already, read through `voxelr_lightSource(i, ...)`. Do **not** redeclare
those; just call the helper (see `voxelr_lightSource` in the API reference).

## Contract & versioning

These are the guarantees a pack may rely on.

- `api` is **1** for this release. A pack declares the version it targets; the
  loader ignores packs above the built-in major.
- The surface is **append-only** within v1: structs may gain fields at the end,
  but existing fields are never reordered or removed, and hook signatures stay
  fixed. A pack that compiles against v1 keeps compiling.
- Major-version bumps are reserved for non-backward-compatible surface changes.

### Non-goals

- No Java runtime scripting inside packs.
- No per-pixel CPU access from GLSL.

## Pack rules

- If a pack overrides `voxelr_main`, `voxelr_trace` or `main`, it owns the
  output contract: write `u_ColorOutput` and `u_DepthOutput` on every path, and
  keep sky pixels at α<0.5 so the vanilla sky shows through. (`maskHit`/
  `maskSurf` are still returned by `voxelr_main`, but the host `main()` does not
  consume them today.)
- The default `voxelr_trace`/`voxelr_main` are the reference implementation —
  copy them into your pack to fork the march safely.
- No `#version`, no `#extension` in module files — the core unit owns those.
- New per-block or per-frame data goes in a **buffer texture**, not a new SSBO:
  the core already declares all 16 shader-storage blocks (the per-stage limit).
- Core texture units are reserved — `0–3`, `8`, `10–15`, and `19` (units 8/11
  are the player skin/cape; 19 is the light-source list). `buf_Materials`
  (unit 6) is a buffer texture and can share its unit with a 2D texture. Bind
  pack samplers on the free units.
- Respect the hard limits under **Limitations** below (3 passes, 8 image units,
  16 SSBO blocks).

## Known bugs

Real defects in the current build, documented so pack authors do not rely on
them.

- **Player outer skin layer renders incorrectly.** The base skin samples work,
  but the hat/jacket/sleeve/pants overlay (the `PFLAG_OUTER` cubes sampled
  through the overlay atlas path in `playerSkinSample`) does not composite
  correctly, so the outer layer is wrong or missing. Filter with
  `flags & PFLAG_OUTER` if a clean figure matters.
- **Cape clips inside the player model.** Cape cubes are placed with an offset
  that puts them inside/through the body instead of hanging behind it, so a cape
  reflection appears in the wrong place. Filter with `flags & PFLAG_CAPE` when a
  pack needs a cape-free figure.

- **`playerSkinSample` is not an item or cape sampler.** For `PFLAG_ITEM` hits,
  `ph.uv` is a rect in the block atlas, but `playerSkinSample` samples
  `buf_PlayerSkin` for `part >= 12`. Sample `u_Atlas` with `ph.uv` for items and
  use `playerCapeSample` for capes. `playerTrace` itself is correct.

## Limitations

Known limits of the current v1 API. Most are platform or cost constraints, not
features we can drop in at will.

- **At most 3 enabled passes.** OpenGL's texture-unit budget is the ceiling:
  each pass consumes a `color` and a `hit` sampler, and the post-main copy takes
  two more. This is not a VoxelR policy; a Vulkan backend would lift it.
- **8 image uniforms (`GL_MAX_IMAGE_UNITS = 8` on NVIDIA).** That is why the
  core's DLSS/RR images (bindings 2–6) are compiled out of pass programs via
  `VOXELR_PASS_PROGRAM`. A pass sees only `u_ColorOutput`/`u_DepthOutput` plus
  its own three outputs, and cannot read the RR G-buffer.
- **16 shader-storage blocks per stage, all used.** The core declares 16 SSBO
  blocks across non-contiguous binding indices — `0`, `2`, `3–9`, `10–15`, `16`
  — so the block count is 16, not 17. (Index `1` is the host's `nodeMeta`
  buffer: bound in Java, not declared in `voxel.comp`, so it is not a block.)
  The limit that matters is the per-stage block count (16 on the target drivers,
  `GL_MAX_COMPUTE_SHADER_STORAGE_BLOCKS`), not the index span, so a pack adding a
  17th **declared block** fails with `error C5058` ("no buffers available") even
  though the index space has gaps. This is why new data is exposed as **buffer
  textures** instead (`buf_BlockEmission` unit 9, `buf_LightSources` unit 19,
  `buf_Materials` unit 6).
- **Low-res passes + DLSS Extreme/Ultra look blobby.** Pass `res` is a fraction
  of the *render* resolution, which DLSS already reduces, so the two multiply.
  At Ultra a `res: 0.5` pass is ~240p at 2K; DLSS reconstructs the final image
  and cannot invent detail or clean noise the pass never sampled. Pick `res` for
  the worst DLSS mode a pack intends to support.
- **No per-pass native-resolution option.** `res` is render-relative, so a
  `res: 1.0` pass must track the render resolution (including the DLSS scale).
  There is no `resNative` / `minHeight` escape hatch in v1.
- **Only the local player is traceable geometry.** The march covers voxels,
  AABB/triangle shapes, water, and the local player proxy — not mobs, other
  players, dropped items, or block entities. Reflections/GI will not include
  them.
- **The player proxy is the local player only, capped at 64 cubes**
  (`PLAYER_MAX_CUBES`). There is no access to other entity models.
- **The light-source list is capped at 64 emitters within 64 blocks** of the
  camera, nearest-first (`buf_LightSources`, unit 19). Beyond that cap a pack
  must fall back to vanilla light or accept missing emitters.
- **No see-through solids.** The core march stops at the first opaque hit.
  `SurfaceParams.transparency` is data only; true refraction/see-through needs
  march-through support in the core, which is not in v1.
- **Per-block PBR only, no texture maps.** `buf_Materials` is one row per block
  id from the vanilla registry. LabPBR-style `_n`/`_s` normal/roughness maps are
  not shipped.
- **Software DDA cost.** Every `voxelr_trace` is a full march. Multi-bounce and
  many-tap effects multiply that cost; the compute path has no BVH or hardware
  RT (the Vulkan RT path is separate and experimental).
- **No denoiser/temporal helper for custom buffers.** Stochastic GI/reflections
  must be accumulated and denoised by the pack (as the `rt lighting test` pack
  does with a `selfFeedback` pass). DLSS only helps the final image.
- **Output is color + depth only.** There is no water-mask image in the current
  build; `maskHit`/`maskSurf` are legacy and unused.
- **Effects that move geometry are not in DLSS depth.** Post passes that do
  parallax or refraction change the composited color, but DLSS reconstructs
  using the main march depth.
- **No per-pack options UI.** Tuning is done with defines in the pack files and
  re-applying; there are no in-game sliders per pack.
- **Re-applying compiles synchronously on the render thread**, so a large pack
  can hitch while it links.
- **The API is the compute march.** The GL fragment fallback does not expose
  these hooks.

## Debugging a pack

**Apply Selected** compiles synchronously on the render thread. On failure the
previous program stays active and the screen's status box shows
`§cFailed — <GL info log>`; the full log is also under `[VoxelR]` in
`logs/latest.log`. Iterate by editing the pack folder and re-applying —
no game restart needed.
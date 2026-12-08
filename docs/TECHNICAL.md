# VoxelR — Technical Documentation

How VoxelR renders a Minecraft world: the data model on the CPU, the layout on
the GPU, the compute march, compositing, entities, multi-pass, and the optional
upscaling path.

> **Verified against the current source** (`BuildInfo.VERSION = 0.3.0-alpha`,
> MC 26.1.2). The code is the source of truth — class and method names are given
> so every claim can be checked. This doc describes **behaviour and
> architecture**; the shader-pack contract lives in [`SHADER_API_DOC.md`](SHADER_API_DOC.md).

---

## Contents

- **Part I — Overview**: what VoxelR is, design goals, the pipeline at a glance.
- **Part II — Architecture**: CPU world model → GPU memory → the march →
  compositing → entities → multi-pass → upscaling → packs → render paths →
  config/HUD/API.
- **Part III — Design notes & case studies**: short summaries of the
  investigation journals.
- **Part IV — Performance, limits, roadmap**.

---

# Part I — Overview

## What VoxelR is

VoxelR replaces Minecraft's chunk-mesh terrain rendering with a **single-ray
voxel march on the GPU**. There is no meshing, no CPU-side light baking shipped
to the GPU per vertex, and no level-of-detail system. The world is kept as a
sparse voxel grid and rendered by tracing rays through it in a compute shader.

The rendering pipeline is the point — ray tracing is a capability that falls out
of it, not the headline. Because the renderer has a real world to query on the
GPU, effects that a screen-space pipeline can only approximate (off-screen
reflections, true occlusion, transmission, real multi-bounce light) become
direct.

## Design goals / non-goals

**Goals**
- One draw call for terrain; no per-chunk mesh building.
- No LOD, ever — full detail out to the configured render distance.
- The GPU march is the reference implementation; shader packs extend it on top.
- The GL compute path is the default; Vulkan/RT is experimental.

**Non-goals (v1)**
- No LOD.
- No redundancy with vanilla: VoxelR reads vanilla chunks and feeds a voxel
  grid; it does not replace world generation.
- No CPU per-pixel work; no scripting inside shader packs.

## The pipeline at a glance

```
 vanilla LevelChunk
        │  (background threads)
        ▼
 CPU ingest: block-state -> 16-bit id, palette/variant, tint, occupancy, light
        │
        ▼  (render thread, budgeted uploads)
 GPU storage: voxel SSBO pairs + node meta + spatial index + occupancy + tints
             + light buffer textures + heightmap
        │
        ▼  (AFTER_OPAQUE_TERRAIN hook)
 compute march (voxel.comp): DDA through the grid, skip tiers, water, shapes,
             shading, sky/fog  ->  color + depth (+ motion + RR G-buffer)
        │
        ▼
 optional pre/post passes (≤3), last post = display source
        │
        ▼  blit -> main target FBO (aliases main color+depth; writes gl_FragDepth)
        │
        ▼  vanilla entities / translucent geometry depth-test against that depth
        │
        ▼  optional DLSS upscale (off by default)
        on-screen
```

---

# Part II — Architecture

## 1. The world on the CPU

### 1.1 The grid

`SparseVoxelGrid` (`core/world/SparseVoxelGrid.java`) holds the voxel data as a
`ConcurrentHashMap<Long, ChunkNode>` keyed by a packed `(cx, cy, cz)` section
coordinate. The class is *described* as two-level (chunk column → section nodes),
but the concrete implementation is a flat map of 16³ sections; a "column" is
implicit (found by scanning Y). Absent sections are null; uniform sections are
stored as a compacted `ChunkNode`.

- Section size: `16³ = 4096` blocks (`ChunkNode.BLOCKS_PER_NODE`).
- World → chunk: `cx = worldX >> 4` (and likewise y/z); local `lx = worldX & 15`.
- Local block index inside a node: `(ly << 8) | (lz << 4) | lx`.
- Y range comes from the dimension's `minY`/`height`.
- Node key packs `cx` (22 bits), `cy` (20 bits), `cz` (22 bits).

### 1.2 Chunk ingestion

Ingestion runs on **background daemon threads** (`VoxelWorld.chunkLoadExecutor`;
`ChunkRequestManager`'s own loader pool). The vanilla `LevelChunk` is the source.

Per section (`VoxelWorld.ingestChunk`):
1. Capture a biome snapshot from the chunk.
2. Bake one column tint (`short[1024]`, see §1.4).
3. For each section Y: skip null/`hasOnlyAir()` sections; otherwise create a
   `ChunkNode` and fill 4096 ids by reading `section.getBlockState(...)`.
4. Collect emissive blocks into the light-source store; record water.
5. `compactUniform()`, set per-section biome colours, mark dirty.

GPU upload is deferred: dirty nodes are drained and uploaded on the **render
thread** (`VoxelRenderer.uploadDirtyNodes`), and block edits are flushed through
`VoxelWorld.flushPendingDiffs` under a per-frame budget
(`maxDiffWritesPerFrame`, default 65536).

### 1.3 Block ids

`BlockStateToId.toId` maps a `BlockState` to a **16-bit** id: `0` for
air/unmapped, otherwise the vanilla registry id `Block.getId(state)` if it fits
in 16 bits. The id space is therefore vanilla's block-state registry; variants
are just distinct states. Ids are treated as unsigned (`& 0xFFFF`) for table
lookups.

### 1.4 Palette compression

Each node is compressed to a small palette so the block buffer is ~4× smaller
than raw 16-bit ids.

- **Packed node** = `2084` bytes (`PALETTE_SLOT_BYTES`), `521` uints:
  - bytes `0..3`: palette count `1..16` (`0` means *raw-spill node*);
  - bytes `4..35`: 16 × `u16` palette entries;
  - bytes `36..2083`: 4096 × 4-bit indices (low/high nibble = even/odd cell).
- A node with **more than 16 distinct states** cannot be 4-bit indexed and is
  stored **raw**: header `0`, then 4096 × 16-bit ids, `8192` bytes
  (`ChunkNode.BYTES_PER_NODE`) = **4 consecutive slots** (`RAW_SPILL_SLOTS`).
- On the GPU a packed node occupies **1 slot**, a raw node **4 contiguous
  slots** that never cross a buffer boundary (the allocator bumps to the next
  buffer if fewer than 4 slots remain). If an edit crosses the 16-distinct
  threshold, the node is freed and re-seated so its span matches.
- `NodePalettizer.encode` returns `0` when `distinctStates > MAX_PALETTE (16)`.

The palette is **compute-path only**: `blockPalette` defaults on, but is forced
off on the fragment fallback because those legacy shaders hardcode the 8192-byte
stride.

### 1.5 Tint table

Biome tint is baked per chunk column: `16×16 blocks × 4 classes × RGB565` =
**1024 shorts (2 KB)** per column. The four classes are `foliage`, `grass`,
`water`, `dry foliage`. `computeColumnTint` uses vanilla `BiomeManager` fuzzy
zoom plus the configured `biomeBlendRadius`, averaging samples per block and
packing RGB565. The tint is shared by every Y section of the column.

On the GPU the tint region is stored in the chunk-colour SSBO, indexed by a
power-of-two table (`u_TintN`, at least `PINNED_TINT_N = 256`) and located at
`u_TintBase` (`TINT_UINTS_PER_COLUMN = 512` per column). A zero tint entry falls
back to the per-section colour.

### 1.6 Occupancy masks

Each node carries a **64-bit mask**, one bit per `4×4×4` sub-block
(`bit = (ly/4)*16 + (lz/4)*4 + (lx/4)`), set if any non-air block is present.
The march uses it to skip empty 4³ regions. On the GPU this is a separate SSBO,
2 uints per node slot.

### 1.7 Column heightmap

`core/render/ColumnHeightMap.java` stores, per 16×16 column, the world Y of the
topmost non-air block (water included) and the topmost non-water block. The
shader uses it to skip sky rays across empty columns and to jump the water
column down to the opaque floor.

- Sentinels: `UNMEASURED = Integer.MIN_VALUE`, "all air" = `-1`; GPU `EMPTY =
  0xFFFFFFFF`.
- GPU layout is tiered: a fine per-column grid, a 16×16-chunk macro grid, a
  fine opaque-floor grid, and a 4×4-chunk "macro2" tier.
- The heightmap lives in the tail of the buffer bound at **binding 16** (the
  same block as the profiling counters — historical naming).
- It is rebuilt incrementally; per-column edits use `recomputeColumn` for exact
  lowering, and stale-high entries are cleared by periodic rebuild.

### 1.8 Light data

`LightSectionData` stores per 16³ section **4 bits/voxel** each for sky and block
light (`2048` bytes per layer). When a light layer is uniform, the buffer is
`null` and a `skyUniform`/`blockUniform` value stands in. GPU-side
`LightDataStore` keeps sky/block slots of `2048` bytes each plus a packed info
word (`[31] hasSky, [30] hasBlock, [23..8] slot, [7..4] blockUniform, [3..0]
skyUniform`) indexed like the spatial index. The store grows on demand up to the
`ssboPreallocMb` budget. Light extraction is render-thread
(`world.flushLightComputation`), reading vanilla client `LightEngine` layers;
missing layers fall back to a safe value. Smoothness is a **shader-side**
interpolation over the stored nibbles, toggled by `u_SmoothLighting`.

### 1.9 Chunk streaming

`ChunkRequestManager` loads chunks **beyond vanilla's view distance**. Key
behaviour (`core/world/ChunkRequestManager.java`):
- Background loader pool: `max(2, cores-2)` daemon threads.
- Queue rebuilt every `REBUILD_INTERVAL_TICKS = 20`, `REQUESTS_PER_TICK = 128`,
  radial rings out to the effective render distance.
- Each request holds a `ChunkStatus.FULL` load, captures light while the ticket
  is held, then releases the ticket; unload releases the ticket too.
- **Heap pressure**: when heap use exceeds `memoryShrinkThreshold` (default
  `0.88`) it shrinks the effective render distance to
  `max(int(baseRd * memoryShrinkFactor), 16)` (factor default `0.70`) with a
  `MEMORY_SHRINK_COOLDOWN = 300`-tick cooldown, and restores once heap falls
  below `memoryRestoreThreshold` (default `0.60`).
- `freezeChunkLoading` stops vanilla-hook load/unload and the request tick.

> Note: implementation detail worth knowing — `freezeChunkLoading` gates the
> vanilla-hook path and the request tick, but `ChunkRequestManager.submitRequest`
> calls `ingestChunk` directly, so a freeze is not a hard global stop.

---

## 2. The world on the GPU

### 2.1 Storage buffers

The compute prelude declares **16 shader-storage blocks** across non-contiguous
binding indices (the per-stage block limit is 16 on the target drivers, so a
17th declared block fails with `C5058`). Index `1` is the host's `nodeMeta`
buffer — bound by the renderer but not declared as an SSBO in `voxel.comp`, so it
is not one of the 16 blocks.

| Binding | Buffer | Contents |
|---|---|---|
| `0`, `2`, `10–15` | `vd0..vd7` | block ids (palette/raw node payloads) |
| `3` | `spatialIdx` | chunk → node slot |
| `4` | `atlasUVs` | per-block/facing UV rects |
| `5` | `tintType` | per-block tint class |
| `6` | `chunkColors` | per-section colours + baked column tint region |
| `7` | `shapeOffsets` | shape lookup (−1 voxel, ≥0 AABB, <−1 tri) |
| `8` | `shapeData` | AABB/triangle payloads |
| `9` | `occupancyMasks` | 2 uints per node (4³ sub-block bits) |
| `16` | `ProfCounters` | profiling counters **+ heightmap tail** |

Block ids are split across up to `MAX_SSBO_PAIRS = 4` pairs to stay within the
driver's per-buffer size; pair 0 uses bindings `0/2`, pair *p* uses
`10 + (p-1)*2` and `+1` (so pair 1 = 10/11, pair 2 = 12/13, pair 3 = 14/15).
Node meta is a 4-int (16-byte) record `(cx, cy, cz, flags)` where
`flags = 1 | (solidBlockCount << 16)`.

### 2.2 Capacity and growth

`SSBOManager` derives capacity from the driver and config:
- `driverLimit = GL_MAX_SHADER_STORAGE_BLOCK_SIZE`.
- `configBytes = ssboPreallocMb * 1 MiB` (default `ssboPreallocMb = 4096`).
- `numPairs` from `GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS`, capped at 4.
- `perBufBytes = min(driverLimit, configBytes / (numPairs*2))`;
  `slotsPerBuffer = perBufBytes / slotBytes`; **`capacityNodes = numPairs *
  slotsPerBuffer * 2`**.
- `slotBytes = 2084` with palette, else `8192`.

It grows by adding another pair (up to 4) when allocation runs out, within the
config budget. Raw-spill nodes take 4 contiguous slots from a bump pointer;
single-slot nodes recycle a free list. When capacity is exceeded and growth is
not possible, allocation logs a throttled warning and returns `-1`.

### 2.3 Spatial index, atlas, and other data

- **Spatial index** (`spatialIdx`, binding 3): maps a chunk `(cx,cy,cz)` to its
  node slot. Region size is `sizeX/Z = max(64, rd*2+16)`, `sizeY = 24`, centred
  on the camera chunk. Bit 31 of a slot word is a reserved water flag.
- **Atlas** (`u_Atlas`, texture unit 0): the block atlas.
- **Light buffer textures**: `buf_skyLight`, `buf_blockLight`, `buf_lightInfo`
  (texture units 1/2/3).
- **Materials** (`buf_Materials`, **unit 6**): per-block PBR data, two RGBA32F
  texels per id — `(id, refl, gloss, metal)` and `(tint.rgb, transparency)`.
- **Emissive light sources** (`buf_LightSources`, **unit 19**): the nearest
  emitters around the camera, two texels per source, with `u_LightCount`.
- **Player proxy** (`playerProxy`, **unit 12**): the baked local-player model as
  cube/UV data (a buffer texture, so it costs no SSBO binding).

---

## 3. The march

The core march is the single compute program `voxel.comp`. It is dispatched with
`local_size_x = local_size_y = 8` and a grid of `ceil(w/8) × ceil(h/8)`.

### 3.1 Render resolution

`computeTexWidth/Height` default to the window size, but when DLSS is active and
its interop targets are ready they become the **DLSS internal resolution**. The
march always shades at whatever resolution it is dispatched at.

### 3.2 DDA and skip tiers

For each pixel the shader builds a world-space ray from `u_InverseDirProjection`,
then walks the grid with a DDA. Several tiers let it stride over empty space
instead of stepping block by block:
- macro strides over large empty spans (256- and 64-block tiers),
- a 16-block fine tier, plus a dedicated water stride,
- empty-chunk and water-column skips,
- the 4³ occupancy sub-mask.

The column heightmap gates sky rays and the water column jump. A profile build
(`VOXELR_PROFILE`) counts per-tier attempts/fires/savings.

### 3.3 Water, shapes, cutout

- **Water**: water is tracked separately from the opaque hit; the march records
  the highest surface crossed and blends a water-surface/underwater composite.
- **Shapes**: besides voxels, the march tests AABB shapes (rails/slabs/etc.) and
  triangle/cross shapes from `shapeOffsets`/`shapeData`; each hit carries a
  `kind` (0 voxel, 1 AABB, 2 tri/cross, 3 water).
- **Cutout**: a per-texel alpha test drops hits below `0.5` so alpha-mapped
  plants/leaves punch through. Packs can override the cutout policy for
  translucent secondary rays.

### 3.4 Shading and normals

A surface hit gets vanilla light from the light buffer textures (optionally
smooth-interpolated), a face normal from the face index, and an unlit albedo
(atlas × face shade × tint). The block atlas has no rasterizer derivatives in a
compute shader, so mip selection is done from the per-pixel ray-direction
differentials computed in `main()`; an optional negative LOD bias is applied
while DLSS is active.

### 3.5 Output images

| Binding | Image | Format | Written when |
|---|---|---|---|
| 0 | `u_ColorOutput` | rgba8 | always |
| 1 | `u_DepthOutput` | r32f (clip depth) | always |
| 2 | `u_MotionOutput` | rg16f | DLSS (`u_WriteMotion`) |
| 3 | `u_DiffuseOutput` | rgba8 | Ray Reconstruction (`u_WriteGBuffer`) |
| 4 | `u_SpecularOutput` | rgba8 | RR |
| 5 | `u_NormalRoughOutput` | rgba16f | RR |
| 6 | `u_LinearDepthOutput` | r32f | RR |

Bindings 2–6 are compiled out of pass programs (see §6) to stay within the
8-image-unit limit. `main()` writes colour and depth on every path; it writes
motion vectors only on the DLSS path and the RR G-buffer only on the RR path.

---

## 4. Compositing

The default `voxelr_trace` fills a `RayHit` (position, normal, block id, face,
light, albedo, kind, water data), and the default `voxelr_main` shades it:
trace → surface shade → sky/fog. Sky pixels are written with **alpha < 0.5**, so
the blit's `SRC_ALPHA` blend lets the vanilla sky (already drawn) show through;
solid pixels are alpha 1. The default `voxelr_main` also returns the legacy
`maskHit`/`maskSurf` water values, but the host present path does not consume
them — the live output contract is **colour + depth**.

The core implements **no effects** beyond the base march: reflections,
volumetrics, GI, PBR shading, etc. are all built by shader packs on top of the
exposed data and hooks.

---

## 5. Entities and synthetic depth

VoxelR runs the march and blit **inside the `AFTER_OPAQUE_TERRAIN` hook**. The
blit draws into a wrapper FBO (`getMainTargetFbo`) that **aliases the main render
target's own colour and depth textures**, and the blit shader writes
`gl_FragDepth` from the march depth. So the march's depth is written into the
depth buffer that subsequent vanilla geometry (entities, translucent terrain)
depth-tests against — entities behind solid terrain are occluded.

Because a display multi-pass (`§6`) can become the presented image, the depth
used for entity occlusion is the **display pass's** depth image on the non-DLSS
path. A pure 2D composite must therefore re-emit the march depth
(`hit.clipDepth = texture(u_MainDepth, uv).r`), or entities will show through
terrain. [`SHADER_API_DOC.md`](SHADER_API_DOC.md) documents this rule.

The DLSS path instead keeps the main march depth as the interop depth, so this
does not apply there.

---

## 6. Multi-pass

Packs may declare up to **3** enabled compute passes (`ShaderPack.MAX_PASSES`),
each at its own resolution (`res` = fraction of the render resolution, clamped
`0.01..1.0`). Each pass is its own compute program assembled from the same core
prelude plus the pack's header/hook modules.

- **Stages**: `pre` runs before the main march; `post` runs after it. Execution
  is all pre passes, then the main march, then all post passes; the **last
  enabled post pass is the display source**.
- **Pass outputs** (injected): `u_PassColor` (rgba16f, binding 2), `u_PassHit`
  (rgba32f, binding 3), `u_PassDepth` (r32f, binding 4). Pass colour/hit pairs
  are sampled via `u_PassColor_<id>` / `u_PassHit_<id>`; post passes also sample
  `u_MainColor`/`u_MainDepth` (units 13/14).
- **selfFeedback**: a pass may sample its own previous-frame output
  (`u_PassSelf`, unit 15) for cross-frame state (accumulators, GI, fields).
- **Zero-cost**: no passes ⇒ no extra buffers, barriers, or dispatches.

The pass API (the `voxelr_pass` signature and sampler names) is in
[`SHADER_API_DOC.md`](SHADER_API_DOC.md).

---

## 7. Upscaling (DLSS) — overview

DLSS is **optional, off by default, and experimental**. It is disabled unless
`vkDlss` is set at startup; enabling it **requires a restart**, because the DLSS
and Ray Reconstruction shader blocks are compiled in conditionally.

- **Modes** (`DlssMode`): `off`, `dlaa` (native + temporal AA), `quality`
  (~0.667 internal scale), `balanced` (~0.58), `performance` (0.5), `ultra`
  (~0.333). The march is dispatched at native × scale; DLSS reconstructs native.
- **Bridge**: Java talks to a small native shim through **JNA** (no JNI). The
  shim loads NVIDIA's NGX runtime (`nvngx.dll`) and drives the NGX API; VoxelR
  does **not** bundle or redistribute any NVIDIA code. Users supply the runtime
  DLLs themselves (see below) and accept NVIDIA's licence.
- **Bring-your-own DLLs** (`DllFolders`): on first launch VoxelR creates
  `<gameDir>/voxelr/dlss_dll/` (for `nvngx.dll`, `nvngx_dlss.dll`, optional
  `nvngx_dlssd.dll`) and `<gameDir>/voxelr/nvperf_dll/` (for
  `nvperf_grfx_host.dll`). Empty folders simply mean the features stay disabled.
- **Super Resolution vs Ray Reconstruction**: SR consumes colour, depth, and
  motion vectors; RR additionally consumes a G-buffer (diffuse/specular albedo,
  world-normal+roughness, linear view depth) and view/clip matrices. RR is used
  only when enabled and the driver reports it available, and falls back to SR on
  failure.
- **Temporal inputs**: motion vectors reproject the shaded point to the previous
  frame in render-resolution pixels (previous − current, y-down), and a Halton
  jitter offsets the ray sample per frame. Both are supplied separately to NGX.
- **Interop**: images are created on a minimal **Vulkan sub-device** with
  exportable memory and imported into GL as textures; the GL march writes them,
  then NGX evaluates and the result is presented.

The Vulkan sub-device is separate from the GL context and does **not** require an
RT scene or BVH — DLSS uses only device + interop. Hardware RT (acceleration
structures, ray-query/pipeline tracing) lives on that same sub-device but is
**experimental and non-default** (`rtApi = "gl"`).

> NVIDIA/DLSS note: DLSS is optional and off by default; VoxelR bundles no NVIDIA
> code, headers, or binaries. NVIDIA, GeForce, RTX, and DLSS are trademarks of
> NVIDIA Corporation; VoxelR is not affiliated with, sponsored by, or endorsed
> by NVIDIA.

---

## 8. Shader packs

Packs are GLSL modules composed **on top** of the core march: they replace
individual hooks and may add their own header modules, uniforms, and multi-pass
programs. The core march is the reference implementation. The full contract —
hooks, callable helpers, structs, data surfaces, multi-pass, limits — is in
**[`SHADER_API_DOC.md`](SHADER_API_DOC.md)**; this document does not duplicate it.

---

## 9. Render paths

- **Compute (default)**: the GL compute march described above. `renderPath` is
  `"compute"`; `"auto"` falls back to fragment if compute is unavailable.
- **Fragment fallback**: full-screen-quad fragment raymarchers
  (`voxel.frag`, `voxel_nowater.frag`, and a buffer-texture `voxel_fallback`)
  exist for compatibility. They share the same world data but hardcode the raw
  8192-byte node stride, so palette compression is disabled on this path. If the
  compute program fails to compile/link, VoxelR falls back and clears the
  palette.
- **Vulkan/RT (experimental)**: hardware ray tracing on the Vulkan sub-device.
  Non-default; not required for DLSS.

---

## 10. Configuration, HUD, and public API

### Config (`VoxelR.json`)

Grouped fields (defaults): renderer (`enabled=true`, `renderPath="compute"`,
`renderDistance=32`, `simulationDistance=12`, `gpuFrustumCulling=true`,
`sparseGrid=true`, `smoothLighting=true`); debug (`showDebugOverlay=false`,
`showGpuTiming=false`, `devtools=false`, `hideVanillaTerrain=true`); memory /
chunks (`memoryShrinkEnabled=true`, thresholds `0.88`/`0.60`, factor `0.70`,
`chunkUnloadEnabled=true`, `freezeChunkLoading=false`, `hideFog=false`);
performance (`maxDiffWritesPerFrame=65536`, `ssboPreallocMb=4096`,
`diffWorkerThreads=0`, `blockPalette=true`); Vulkan (`rtApi="gl"`, `rtMaxDist`,
`rtTextures`, `rtTrace="query"`); DLSS (`vkDlss=false`, `dlssMode="quality"`,
`dlssPreset`, `dlssSharpness=0.5`, `dlssMipBias=true`, `dlssRr=false`,
`dlssDll=""`).

### Debug HUD (`VoxelRHud`)

A stats panel (FPS, GPU%, node counts, pending queue, render distance, VRAM
breakdown) plus a terrain-loading bar with an ETA and stall detection. GPU% is
read through **NVML** (JNA) on a daemon thread, or `n/a` on non-NVIDIA systems.

### Keybinds

`V` VoxelR settings · `F6` toggle renderer · `F8` debug overlay · `F9` freeze
chunk loading · `F10` fog · `F12` (devtools) profile capture · `P` shader packs.
While DLSS is active: `M` request DLSS (restart), and `B/Y/H/J/G/U/L/R` for DLSS
debug/verification toggles.

### Public API

`VoxelRAPI.get()` exposes `render()` (`RenderAPI`), `events()` (`VoxelREvents`),
and `blocks()` (`BlockRegistry`) so other mods can register custom passes,
per-block shader overrides, render profiles, and subscribe to renderer events.

---

# Part III — Design notes & case studies

Short summaries of the investigation journals; each is the detailed record.

- **DLSS temporal smear** ([`DLSS_TEMPORAL_SMEAR_INVESTIGATION.md`](Random%20Personal%20but%20Public%20docs/DLSS_TEMPORAL_SMEAR_INVESTIGATION.md)) — the hunt for
  a trailing smear under DLSS, isolating reprojection/history and motion-vector
  causes with per-feature debug toggles.
- **The Blob** ([`BLOB-RESEARCH.md`](Random%20Personal%20but%20Public%20docs/BLOB-RESEARCH.md)) — a stretched-texture artifact in the Vulkan
  RT path, traced to a geometry-index / prim-box mapping issue.
- **Render-distance 129 jitter / FPS cliff** ([`JITTER_129_INVESTIGATION.md`](Random%20Personal%20but%20Public%20docs/JITTER_129_INVESTIGATION.md)) —
  the performance cliff whose onset is tied to rays reaching `t ≥ 2048`
  (`rd ≥ 128`), and the stride/nudge fix.
- **NVPerf GB205 capture** ([`NVPERF_GB205_CAPTURE.md`](Random%20Personal%20but%20Public%20docs/NVPERF_GB205_CAPTURE.md)) — register/occupancy and
  dispatch-geometry analysis of the DDA march on an RTX 5070.
- **Device lost** ([`DRIVER_DEVICE_LOST_RESEARCH.md`](Random%20Personal%20but%20Public%20docs/DRIVER_DEVICE_LOST_RESEARCH.md)) — an investigation into an
  intermittent `VK_ERROR_DEVICE_LOST`.
- **RT-core bottleneck** ([`RT_CORE_BOTTLENECK.md`](Random%20Personal%20but%20Public%20docs/RT_CORE_BOTTLENECK.md)) — bottleneck analysis and a
  test plan for the experimental RT path.

---

# Part IV — Performance, limits, roadmap

## Cost model

The march is a **software DDA**, so cost scales with how many rays are traced and
how far they travel. Each additional `voxelr_trace` (reflections, GI, shadows) is
another full march; multi-bounce and stochastic effects multiply it. The skip
tiers and column heightmap exist to keep average ray cost down. Profiling on
target hardware shows the ray path is largely **memory-latency-bound**.

## Known limits (v1)

- **No LOD** — full detail to the render distance, by design.
- **Software DDA** on the compute path: no BVH/hardware RT (the Vulkan RT path is
  experimental).
- **Terrain only**: the march covers voxels, AABB/tri shapes, water, and the
  local player proxy — not arbitrary entities.
- **≤3 passes / 8 image units / 16 SSBO blocks** on the GL path.
- **Per-block PBR** from the registry; no per-texel normal/roughness maps yet.
- **Low-res passes × DLSS Ultra** multiply, so reflections/lighting can look
  soft in that regime.
- **Smooth lighting is distance-clamped**: it is interpolated per hit and gated
  to ~24 blocks for cost; beyond that, flat per-face light is used. Baking it is
  planned.
- **Biome-tint table is a power-of-two ring**: `N` must stay a power of two (the
  shader-index workaround), so at extreme render distance the per-column tint
  region costs hundreds of MB to ~2 GB from rounding. A paged / exact-size table
  is planned.

The pack-facing version of these limits is in [`SHADER_API_DOC.md`](SHADER_API_DOC.md).

## Roadmap

- **Vulkan backend**: a full Vulkan renderer lifts the binding/pass ceilings and
  removes the GL image-unit juggling; descriptor sets/bindless, explicit
  barriers, and (optionally) hardware RT become practical. The Vulkan sub-device
  already exists for DLSS interop.
- **Hardware RT**: the RT core path on that sub-device is a separate,
  experimental direction, not a replacement for the compute march.
- **Baked smooth lighting**: replace the per-hit interpolation + 24-block clamp
  with a baked/filtered light representation (filtered 3D light texture or corner
  lattice), so smooth light works at every distance. Best paired with the SVDAG
  work that frees block-buffer memory.
- **Paged / exact-size tint table**: cut tint VRAM at high render distance
  without breaking the power-of-two index invariant, and count it in the VRAM
  readout.
- **Shader-pack tooling**: more passes, a per-pack options UI, and broader
  entity access.

---

*End of document. For the shader-pack contract, see [`SHADER_API_DOC.md`](SHADER_API_DOC.md).*

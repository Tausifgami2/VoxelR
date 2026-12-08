# VoxelR

GPU ray-marched voxel terrain renderer for Minecraft (Fabric). Replaces the
vanilla chunk-mesh pipeline with a per-pixel compute-shader march through a
sparse voxel grid — no mesh building, no LOD, one draw call for terrain.

> **Early experimental alpha** — expect bugs. Not compatible with Sodium or
> Nvidium.

For the feature pitch, screenshots, FAQ, and the running list of known issues,
see the **[Modrinth page](https://modrinth.com/mod/voxelr)**. This README is
about building and working on the repository.

## Requirements

- Minecraft **26.1.2** (Java), Fabric Loader + Fabric API
- **JDK 25** (the project's toolchain target)
- **OpenGL 4.3+** for the compute path; **OpenGL 3.1+** for the buffer-texture
  fragment fallback
- Not compatible with Sodium or Nvidium
- Optional DLSS: an RTX GPU plus NVIDIA's runtime DLLs, supplied by you
  (VoxelR bundles none)

## Build

```sh
gradle build -x test
```

The jar is written to `build/libs/voxelr-<version>.jar`.

For a development client, use `gradle runClient`.

## Repository layout

- `src/main/java/net/balancinglight/voxelr/core/`
  - `world/` — `SparseVoxelGrid`, chunk nodes, chunk streaming, light store,
    palette compression, column heightmap.
  - `render/` — `VoxelRenderer` (per-frame march), `SSBOManager` (GPU buffers),
    shader programs, pass/pack assembly.
- `src/main/resources/assets/voxelr/shaders/program/` — the GLSL: the core
  `voxel.comp` compute march, the fragment fallbacks, and the present blit.
- `native/` — the DLSS/NGX C shim (built separately; ships as `voxelr_ngx.dll`).
- `docs/` — the shader API and technical docs, plus the research journals under
  `docs/Random Personal but Public docs/`.
- `src/main/java/net/balancinglight/voxelr/dlss/` and `vk/` — the optional
  DLSS/NGX and Vulkan paths.
- `src/main/java/net/balancinglight/voxelr/gui/` — settings screen, HUD, shader
  pack picker.
- `src/main/java/net/balancinglight/voxelr/mixin/` — Fabric mixins.

## Docs

- [`docs/SHADER_API_DOC.md`](docs/SHADER_API_DOC.md) — the shader-pack API: hooks,
  helpers, structs, multi-pass, limits, and known bugs.
- [`docs/TECHNICAL.md`](docs/TECHNICAL.md) — how the renderer works: CPU world
  model, GPU layout, the march, compositing, entities, DLSS.
- Design/research journals live in
  [`docs/Random Personal but Public docs/`](docs/Random%20Personal%20but%20Public%20docs/)
  (DLSS smear, the Blob, RD-129 jitter, NVPerf capture, device-lost, RT-core
  bottleneck, and more).

## Shader packs

Packs are GLSL modules composed on top of the core march. Drop a folder with a
`manifest.json` into `config/voxelr/packs/`, then open the in-game menu with
**P** and apply. The full contract is in [`docs/SHADER_API_DOC.md`](docs/SHADER_API_DOC.md).

## DLSS

Optional and **off by default**. VoxelR ships no NVIDIA code or DLLs — put
`nvngx_dlss.dll` (and optionally `nvngx_dlssd.dll`) into `voxelr/dlss_dll/`
(see the README in that folder). Without a runtime DLL the DLSS option is
disabled and shows **Off**.

## Bugs and contributions

Bug reports and feature requests: <https://github.com/Tausifgami2/VoxelR/issues>

## License & credits

VoxelR is free software licensed under the **GNU General Public License v3.0 or
later (GPL-3.0-or-later)**. You may use, study, modify, and redistribute it,
provided any derivative work is also released under the GPL and the copyright
notices are kept. See [`LICENSE`](LICENSE).

**Credits:** Created by **BalancingLight**. If you reuse VoxelR code, please
credit the author and the VoxelR project.

**Not affiliated with Mojang, Microsoft, or NVIDIA.** VoxelR is an independent
project. Minecraft is a trademark of Mojang/Microsoft; NVIDIA, GeForce, RTX and
DLSS are trademarks of NVIDIA Corporation. DLSS is optional and off by default;
the runtime DLLs are not bundled and must be supplied by the user.
# Changelog

## 0.3.0-alpha — 2026-12-06

Big update — the renderer is largely rewritten since 0.2.0-alpha.

**Rendering**
- Switched the terrain march to a compute shader (the fragment path is kept as a fallback).
- Added heightmap sky/water skipping — big FPS gains, especially at long render distances.
- Added block palette compression (GPU + CPU) — much less VRAM and RAM.
- Reworked lighting: server-accurate, on-demand light store.

**New (experimental)**
- Shader pack API engine — load custom shader packs in-game.
- DLSS upscaling (Super Resolution / Ray Reconstruction) — off by default, no NVIDIA binaries bundled.
- Vulkan + hardware ray tracing path.

**UI / settings**
- New vanilla-style VoxelR settings screen (open with **V** or from Video Settings).
- Changes apply on **Done**; **Cancel**/Esc discards. Added a multiplayer warning and a world-backup prompt.
- First launch now hides vanilla terrain automatically, so VoxelR and vanilla no longer draw over each other.
- DLSS is greyed out / Off when no runtime DLL is installed, with an in-game setup hint.

**Fixed**
- Fixed a lot of bugs — rendering glitches, tint, lighting, memory, crashes, and more.

**Changed**
- Much larger renderer core and an expanded config.

> Early experimental alpha. No LOD, ever. Not compatible with Sodium or Nvidium.

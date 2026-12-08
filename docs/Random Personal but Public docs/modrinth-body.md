> **⚠️ EARLY EXPERIMENTAL ALPHA** — expect bugs, missing features, and breaking changes.

# VoxelR

VoxelR draws Minecraft's terrain by ray-marching the real voxels on the GPU instead of building chunk meshes. Its whole reason to exist is **render distance** — no LOD, no fake distance haze, it marches the actual world all the way to the horizon. Crank the distance up, climb a hill, and actually see the horizon.

## Why this exists
Honestly? I just wanted to stand somewhere and see the horizon at a stupidly high render distance without it turning into LOD soup. So I started building a renderer that could do it, and it kind of snowballed from there.

## What it does
- Full GPU ray march — every pixel traces a ray through compact 16×16×16 voxel chunks stored on the GPU.
- Full blocks, slabs, stairs, cross-quads (plants/flowers), biome tint, water.
- Heightmap skipping so empty sky and water cost you almost nothing.
- Block palette compression to keep VRAM and RAM down at big distances.
- Server-accurate lighting.
- Shader pack support (see below).
- Experimental: DLSS upscaling, Vulkan + hardware ray tracing.

## Requirements
- Fabric Loader + Fabric API
- Minecraft **26.1.2** (Java)
- OpenGL 4.3+ (SSBO) or 3.1+ (buffer-texture fallback)
- **Not compatible with Sodium or Nvidium.**

## Recommended mods
These aren't required, but they make high render distance much nicer:
- **C2ME** (Concurrent Chunk Management Engine) — generates/loads chunks much faster, so big worlds come up quicker.
- **Zoomify** — zoom in to actually make out the far terrain.

## Optional: DLSS (off by default)
VoxelR bundles no NVIDIA runtime. To use DLSS, grab the runtime DLLs from NVIDIA's DLSS repo (`lib/Windows_x86_64/rel`) and drop them into `voxelr/dlss_dll/`. Needs an RTX GPU. If no runtime DLL is found, the option shows **Off** and is disabled. Experimental.

## FAQ

**Is this a LOD mod?**
No, and it never will be. The renderer marches the real voxels at every distance. That's the entire point.

**How far can it actually render?**
I've personally tested **256 chunks** and it loaded fine at reasonably good FPS. How far *you* get depends on your resolution and GPU — lower res and a beefier card go further. Heads up: at those distances the light buffer saturates, so some far sections lose their lighting.

**Why does its scaling hold up so well at long distance?**
Because it isn't a mesh renderer. The cost is per-pixel ray steps, not per-chunk geometry, and the heightmap skipping makes empty sky and water nearly free. Sodium is the opposite: great, and usually faster, at short distances, but its scaling is flatter. Push the distance and it tends to fall over first — in my testing it would usually crash or run out of memory before reaching 100 chunks. On the rare run it did load 100, at ground level the two were roughly even (Sodium was even lower in some scenes), but terrain further out was severely glitching, and looking down from up high VoxelR pulled ahead.

**Is this its own renderer, or a tweak on top of vanilla?**
Its own renderer. VoxelR bypasses the vanilla terrain pipeline entirely and draws the world itself — which is exactly why it can do things vanilla rendering can't.

**Can I run shaders? Can I run Iris packs?**
Shaders — yes. VoxelR has its own shader API (GLSL packs written for VoxelR), and it's real ray tracing: the API hands packs the actual world trace, so a reflection is a second ray through actual geometry, not a screen-space guess. Iris/OptiFine packs — no: VoxelR is its own renderer with its own API, so Iris shaderpacks don't load. Docs: [shader API](https://github.com/Tausifgami2/VoxelR/blob/main/docs/SHADER_API_DOC.md).

**What's the end goal?**
To see the horizon at an absurd render distance with the real world, no LOD. Next up: fancier skipping (SVDAG / SSVDAG experiments) and actually putting the RT path to work.

**Does it work on servers / multiplayer?**
Not really, at least for now. On multiplayer it still asks the server for chunks, so it can only load as far as the server is willing to send — and the experience can get incredibly glitchy. Not recommended on multiplayer right now; stick to singleplayer.

**Does it work with Sodium / Nvidium?**
No. Disable them.

**What GPU do I need?**
Nothing fancy to run it — it's been tested on a **GTX 1650 at 80 chunks, 60+ FPS at 1080p**. That said, performance varies a lot with your GPU, resolution, settings, and the scene, so treat that as a rough reference, not a guarantee. It needs OpenGL 4.3+ (or the 3.1+ buffer-texture fallback); only the optional DLSS needs an RTX card.

## Shader API (experimental)
VoxelR has a shader API: packs are small GLSL modules composed **on top of** the core march. The core is data/API-only — it hands you the real ray trace (`voxelr_trace`), the per-block material table (`voxelr_material`), the light-source list, the player model, water-surface data, and the world helpers, and it implements almost no effects itself. A pack overrides hooks by defining `VOXELR_PROVIDES_<hook>` (e.g. `voxelr_sky`, `voxelr_trace`, `voxelr_light`, `voxelr_main`, `voxelr_volume`) and builds the effects the core doesn't: reflections, GI, volumetrics, custom sky, water. Multi-pass packs are supported (pre/post passes with resolution scaling and temporal self-feedback).

Install: drop a folder with a `manifest.json` into `config/voxelr/packs/`, open the menu with **P**, and apply. `minApi = 1`.

Full API reference: [SHADER_API_DOC.md](https://github.com/Tausifgami2/VoxelR/blob/main/docs/SHADER_API_DOC.md). How the renderer works under it: [TECHNICAL.md](https://github.com/Tausifgami2/VoxelR/blob/main/docs/TECHNICAL.md).

**Example packs to study the API** (these are here to *learn from*, not to run as finished packs):
- **aetheria** — overrides sky/light/main with multi-pass water + droplet passes; the broadest look at the surface.
- **material test** — tiny PBR smoke test; reads the material table and does its own reflection with `voxelr_trace`.
- **rt lighting test** — full ray-traced lighting / GI / volumetrics; shows what multi-pass + RT can do.

⚠️ These are study material. You *can* use them, but expect glitches and missing features.

## Known bugs (yes, I know)
VoxelR still has a lot of bugs and I'm aware of them:
- **Race conditions** — chunk/light state can go inconsistent under fast movement or heavy loading.
- **Block model / texture glitches** — wrong shapes, wrong textures, missing faces.
- **Crashes** in some situations.
- And a pile of other visual glitches.

They'll get fixed, but I'm a solo developer with other projects too, so it takes time. Bug reports help a lot — thanks for the patience.

## Known limitations (not bugs — trade-offs)
- **Smooth lighting fades to flat per-face light beyond ~24 blocks.** It's interpolated per hit for cost; baking it so it works at every distance is planned.
- **The biome-tint table gets memory-hungry at extreme render distance** (hundreds of MB, up to ~2 GB at 250+ chunks) because it uses a power-of-two ring for correctness. A paged / exact-size table is planned.

## Roadmap (rough)
1. **Fix the bugs** — glitches, crashes, race conditions.
2. **Better skipping** — experiment with SVDAG / SSVDAG and other hierarchical empty-space skippers to push render distance further.
3. **Baked lighting** — bake/filter smooth light so it works at every distance instead of ~24 blocks, once the memory is there.
4. **Tint memory** — a paged / exact-size tint table to cut VRAM at big render distances.
5. **Put the RT path to real use** — plus more experiments around it.

Not promises, just the direction.

## Docs
Some docs on how VoxelR works and its development story (all in the repository):
- [**SHADER_API_DOC.md**](https://github.com/Tausifgami2/VoxelR/blob/main/docs/SHADER_API_DOC.md) — the shader-pack API reference.
- [**TECHNICAL.md**](https://github.com/Tausifgami2/VoxelR/blob/main/docs/TECHNICAL.md) — how the renderer works.
- [**Research journals**](https://github.com/Tausifgami2/VoxelR/tree/main/docs/Random%20Personal%20but%20Public%20docs) — dev/design notes (DLSS smear, the Blob, RD-129 jitter, NVPerf, device-lost, RT-core, and more).
- more to come…

⚠️ Some of these are stale or incomplete — they're working notes, not polished guides. I'll keep adding to them.

## Links
- Source / issues: https://github.com/Tausifgami2/VoxelR

## License & credits
VoxelR is free software licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)**. You may use, study, modify, and redistribute it, provided any derivative work is also released under the GPL and the copyright notices are kept. See [`LICENSE`](https://github.com/Tausifgami2/VoxelR/blob/main/LICENSE).

**Credits:** Created by **BalancingLight**. If you reuse VoxelR code, please credit the author and the VoxelR project.

**Not affiliated with Mojang, Microsoft, or NVIDIA.** VoxelR is an independent project. Minecraft is a trademark of Mojang/Microsoft; NVIDIA, GeForce, RTX and DLSS are trademarks of NVIDIA Corporation. DLSS is optional and off by default; the runtime DLLs are not bundled and must be supplied by the user.

---

**Consider donating** — [Patreon](https://www.patreon.com/c/balancinglight/membership)

---

**NVIDIA / DLSS notice.** The optional DLSS upscaling is experimental and **off by default**. VoxelR does **not** bundle, redistribute, or host any NVIDIA code, headers, or DLLs — users supply NVIDIA's runtime DLLs themselves (from NVIDIA's public DLSS repository) and accept NVIDIA's own license. NVIDIA, GeForce, RTX, and DLSS are trademarks of NVIDIA Corporation; VoxelR is not affiliated with, sponsored by, or endorsed by NVIDIA. If NVIDIA has any concern about this integration, please open an issue on the GitHub repository or contact me via the project page and I will **remove the DLSS integration promptly**.

---

**AI notice:** This mod was developed with assistance from AI language models. If that bothers you or you consider it slop, feel free to skip it. We believe in transparency.

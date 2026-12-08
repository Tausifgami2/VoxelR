**Note:** This doc was written as a personal development note. It may be overly personalized, stale, incomplete, or outright incorrect - treat it as a historical record, not a polished guide.

# CPU-side block data: memory plan

## Context / problem

VoxelR keeps a **system-RAM (off-heap native) copy** of voxel data in
`ChunkNode.blockData`, on top of the GPU SSBOs. It starts at **8192 B per
non-uniform 16³ section** (1024 raw `short` ids). At rd 160 (~132k columns,
~1M non-uniform sections) that is several GB of native RAM, which is the main
reason large render distances crash on 16 GB machines even though VRAM has
room.

The GPU copy is **derived and palette-packed** (2084 B/section); the CPU copy is
the raw source.

## Why the CPU copy exists (not gameplay)

It is VoxelR's own working copy, used to:

1. **Upload/palettize** the node to the GPU (source of truth for the transfer).
2. **Apply edits** (`onBlockUpdate` → `grid.setBlock` → `node.setBlock`), i.e.
   read-modify-write for block place/break, explosions, pistons, fluids.
3. **Compute the occupancy mask** at upload (feeds the 4³ skip tier).
4. **Compute cached heightmap tops** at upload (`cachedTopY`/`cachedOpaqueTopY`);
   rebuilds reuse the cached values, so this is upload-time only.
5. **RT scene** upload (`VkRTScene`) when the RT path is active.
6. **Diagnostics** (`SvoBenefitEstimator`).

None of it is consulted by Minecraft gameplay. Vanilla's `LevelChunk` is the
gameplay authority; VoxelR is a renderer.

## Step 1 — palette-compress the CPU copy (IMPLEMENTED)

Store the CPU payload in the **same layout as the GPU**:

```
[4B header: palette count 1..16, or 0 = raw spill]
[32B palette table: 16 × uint16]
[2048B indices: 4096 × 4-bit, even cell = low nibble, odd = high]
= 2084 B
```

Sections with >16 distinct block types keep the **raw spill** layout (8192 B),
mirroring the GPU `RAW_SPILL_SLOTS`.

Result: ~**3.9×** less CPU block RAM for typical terrain (8 KB → ~2 KB).
Accessors (`getBlock`/`setBlock`) decode/encode; bulk consumers
(`ColumnHeightMap`, `NodePalettizer`, `SSBOManager`, `VkRTScene`) read a
materialized raw view on demand (upload/rebuild time, not per frame).

## Step 2 — drop the CPU payload for far chunks (PLANNED, not implemented)

Beyond a small radius around the player, VoxelR can **free the block payload**
and keep only the tiny per-node data (occupancy mask, cached tops, colours,
column tint). New chunks are ingested → uploaded → then offloaded if far.

### Keep radius

- **Simulation distance** = where a change can *originate* (redstone/pistons tick).
- **Client render distance** = where a change is *delivered* (the server only
  sends block-update packets for chunks the client tracks).
- VoxelR can only apply updates that are delivered → bounded by
  **client render distance**.
- Therefore: `keep = max(clientEffectiveRenderDistance, simulationDistance) + 2
  chunks` (XZ). The `+2` covers chunk-unload delay and cross-chunk piston pushes.
- If `sim > client render`, changes in the gap are never delivered, so VoxelR is
  stale there *regardless of CPU data* — a pre-existing limitation, not caused by
  offloading.

### Safety net: re-hydrate on demand

Whenever an edit targets a node whose payload was dropped (or a node enters the
keep radius), re-read the section from the client `LevelChunk` (the update implies
the client has it), rebuild the node, recompute occupancy/tops, and re-upload.
This makes the keep radius a **performance** choice, not a correctness one.

### Must retain for dropped nodes

- uniform flag + `uniformBlockId`, `solidBlockCount`
- **occupancy mask (8 B)** — store it (today it is recomputed from blocks)
- **cached tops (8 B)**
- biome colours + `columnTint` (2 KB/column)

A dropped node keeps tens of bytes.

### Risks / open items

- RT scene and `SvoBenefitEstimator` read the payload; re-hydrate or skip.
- Re-upload paths must never run on a dropped node without re-hydration.
- Native alloc churn/fragmentation when offloading many sections at once — batch.
- Threshold must follow the live client render distance.

## Performance expectations

- **Steady state: no per-frame cost.** Heightmap uses cached tops, occupancy is
  uploaded once, tint is separate.
- **Transitions only:** offload = `memFree` (batch); re-hydration = an
  ingest-like cost when chunks enter the bubble or are edited. Bursty on
  teleport, otherwise amortized with normal streaming.
- Palette (step 1): no per-frame cost; decode at upload/rebuild.

## Order

1. Palette CPU storage (safe, ~4× on all chunks). ✅ implemented
2. Far-chunk payload drop (bigger win; needs re-hydration + stored occupancy).

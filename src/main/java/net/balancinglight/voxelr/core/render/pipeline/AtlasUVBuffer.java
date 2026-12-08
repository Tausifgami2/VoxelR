package net.balancinglight.voxelr.core.render.pipeline;

import com.mojang.blaze3d.opengl.GlTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.color.block.BlockTintSources;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.core.registries.BuiltInRegistries;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.core.world.BlockStateToId;
import net.balancinglight.voxelr.util.GlUtil;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.opengl.GL45.glGetTextureLevelParameteri;
import static org.lwjgl.opengl.GL45.glGetTextureSubImage;

public final class AtlasUVBuffer {

    public static final int BINDING = 4;

    private static final int MAX_BLOCK_IDS    = 65536;
    private static final int FACES            = 6;
    private static final int BYTES_PER_ENTRY  = 4 * Float.BYTES;
    private static final long TOTAL_BYTES     = (long) MAX_BLOCK_IDS * FACES * BYTES_PER_ENTRY;

    private static final Direction[] FACE_DIRS = {
        Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH
    };

    private static final RandomSource RNG = RandomSource.create(42L);

    private int     ssboId = -1;
    private int     tintSsboId = -1;
    private int     bufTexId = 0;      // buffer texture wrapping ssboId (unit 10, RGBA32F)
    private int     bufTexTintId = 0;  // buffer texture wrapping tintSsboId (unit 11, R32UI)
    private boolean built  = false;

    // Per-block-state RGBA8 color LUT (65536 x 4 B), built from the atlas
    // sprite pixels; consumed by the Vulkan RT trace for block shading.
    private ByteBuffer colorLut = null;

    // Per-block-state, per-face sprite UV rect (u0,u1,v0,v1) + a full copy of
    // the block atlas pixels, both forwarded to the Vulkan RT tracer.
    private ByteBuffer uvData = null;
    private ByteBuffer tintData = null;
    private ByteBuffer atlasPixels = null;
    private int atlasW, atlasH;

    // Block-state id of the still-water block (default state). The compute
    // march uses it to reproduce the real water sprite/tint when it
    // synthesizes a missing surface over a waterlogged plant (kelp/seagrass).
    private int waterBlockId = 0;

    // UV rect (u0,u1,v0,v1) of the tinted second model layer used on grass
    // block sides (grass_block_side_overlay). Null when the resource pack has
    // no such layer. The shader alpha-composites this sprite over the untinted
    // dirt side and multiplies it by the biome grass tint, which is exactly how
    // vanilla draws the two layers.
    private float[] sideOverlayUv = null;

    // Per-block-state transparency kind (1 byte both v): 0 opaque, 1 cutout/
    // cross (sprite has alpha holes), 2 water. Built from the atlas pixels by
    // buildTransparencyTable(); consumed ONLY by the host histogram/budget
    // logging today — the RT geometry and shaders stay fully opaque until the
    // triangle-based transparency work lands.
    private byte[] transparencyData = null;

    // GL name of the block atlas texture. MC allocates a NEW GlTexture (and
    // deletes the old one) every time the atlas is rebuilt — e.g. when the
    // "Mipmap Levels" video setting changes, a resource pack is applied, or F3+T
    // reloads resources. This must therefore be re-resolved, not cached forever:
    // a stale id makes the compute stage sample a deleted texture and the whole
    // world turns into random broken pixels.
    private static int atlasGlId = -1;

    // GL name the cached atlasPixels copy was downloaded from, so a rebuilt
    // atlas invalidates the host pixel copy too (RT texture resources).
    private int atlasPixelsGlId = -1;

    // GL sampler object bound to unit 0 for the atlas, matching vanilla's
    // LevelRenderer.chunkLayerSampler (Sampler0 for all terrain): CLAMP_TO_EDGE
    // both axes, trilinear min (GL_LINEAR_MIPMAP_LINEAR), NEAREST mag, no
    // MAX_LOD cap so the full atlas mip chain is reachable. Modern MC keeps
    // sampler state in sampler objects, not on the texture, so without binding
    // our own the compute stage inherits whatever unit-0 sampler the previous
    // pass left behind (usually a non-mip GUI/NEAREST sampler) and every fetch
    // resolves to mip 0 -> distant/grazing faces alias into speckle.
    private int atlasSamplerId = 0;
    private int savedSampler0  = 0;
    private boolean loggedAtlasSampler = false;

    public void build() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getModelManager() == null) {
            VoxelRMod.LOGGER.warn("[VoxelR] AtlasUVBuffer.build() too early — skipping.");
            return;
        }

        VoxelRMod.LOGGER.info("[VoxelR] Building AtlasUVBuffer ({} KB)...", TOTAL_BYTES / 1024);

        // A rebuild happens after an atlas change (mipmap-level change / resource
        // reload). Release the previous host-side copies so we don't leak native
        // memory on every rebuild; they are re-created below.
        if (uvData != null)   { MemoryUtil.memFree(uvData);   uvData = null; }
        if (colorLut != null) { MemoryUtil.memFree(colorLut); colorLut = null; }
        if (tintData != null) { MemoryUtil.memFree(tintData); tintData = null; }

        ByteBuffer buf = MemoryUtil.memAlloc((int) TOTAL_BYTES);
        MemoryUtil.memSet(buf, 0);

        ByteBuffer lut = MemoryUtil.memAlloc(MAX_BLOCK_IDS * 4);
        MemoryUtil.memSet(lut, 0);

        int mapped = 0, skipped = 0, lutMapped = 0;

        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();

        for (Block block : BuiltInRegistries.BLOCK) {
            String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                short id = BlockStateToId.toId(state);
                if (id <= 0) { skipped++; continue; }

                BlockStateModel model;
                try {
                    model = modelSet.get(state);
                } catch (Exception e) { skipped++; continue; }

                if (model == null) { skipped++; continue; }

                boolean any = false;
                for (int fi = 0; fi < FACES; fi++) {
                    TextureAtlasSprite sprite = getSpriteForFace(model, FACE_DIRS[fi]);
                    if (sprite == null) continue;
                    int off = ((id & 0xFFFF) * FACES + fi) * BYTES_PER_ENTRY;
                    buf.putFloat(off,      sprite.getU0());
                    buf.putFloat(off +  4, sprite.getU1());
                    buf.putFloat(off +  8, sprite.getV0());
                    buf.putFloat(off + 12, sprite.getV1());
                    any = true;
                }
                if (any) mapped++; else skipped++;

                // Block color for the RT trace: derived from the block path
                // (deterministic; the atlas pixels are not exposed on this MC).
                int rgb = pathColor(path);
                lutMapped++;
                int off = (id & 0xFFFF) * 4;
                lut.put(off,     (byte) ((rgb >> 16) & 0xFF));
                lut.put(off + 1, (byte) ((rgb >> 8) & 0xFF));
                lut.put(off + 2, (byte) (rgb & 0xFF));
                lut.put(off + 3, (byte) 0xFF);
            }
        }

        if (ssboId == -1) ssboId = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, ssboId);
        glBufferData(GL_COPY_WRITE_BUFFER, buf, GL_STATIC_DRAW);
        if (GlUtil.SSBO_ENABLED) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING, ssboId);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        // Keep the host copy: the Vulkan RT tracer needs the same face UVs.
        uvData = buf;

        lut.limit(MAX_BLOCK_IDS * 4);
        lut.position(0);
        colorLut = lut;
        built = true;
        VoxelRMod.LOGGER.info("[VoxelR] AtlasUVBuffer: {} mapped, {} skipped (color LUT: {} entries).",
            mapped, skipped, lutMapped);

        downloadAtlasPixels();
        buildTintSsbo();
        buildTransparencyTable();
    }

    /** Block-state id -> RGBA8 average color (256 KB), for the RT trace. */
    public ByteBuffer getColorLut() { return colorLut; }

    /** Per-block-state x 6-face UV rects (u0,u1,v0,v1), 6.3 MB. */
    public ByteBuffer getUvData() { return uvData; }

    /** Per-block-state tint word, one uint per 16-bit block state id (256 KB):
     *  low byte = class (0 none, 1 grass, 2 foliage, 3 water, 4 dry foliage);
     *  bit 8 ({@code 0x100}) = carries a WATER fluid but is not the water
     *  block (kelp, seagrass, waterlogged blocks); bit 9 ({@code 0x200}) =
     *  fixed tint, with RGB565 in bits 16..31. All consumers must mask
     *  {@code & 0xFF} for the class and check bit 9 before using biome
     *  chunk colours. */
    public ByteBuffer getTintData() { return tintData; }

    /** Raw tint-table word for a 16-bit block state id (0 if unknown). */
    public int tintWord(int stateId16) {
        if (tintData == null || stateId16 < 0 || stateId16 >= MAX_BLOCK_IDS) return 0;
        return tintData.getInt(stateId16 * 4);
    }

    /** RGB565 -> 0xRRGGBB, matching the shader's unpack565(). */
    public static int rgb565ToRgb(int pk) {
        int r = (pk >> 11) & 0x1F, g = (pk >> 5) & 0x3F, b = pk & 0x1F;
        return ((r * 255 / 31) << 16) | ((g * 255 / 63) << 8) | (b * 255 / 31);
    }

    /** Block-state id of the still-water block's default state, used by the
     *  compute march to synthesize water over a surface kelp/seagrass cell. */
    public int getWaterBlockId() { return waterBlockId; }

    /** UV rect (u0,u1,v0,v1) of the tinted second model layer drawn on grass
     *  block sides, or null if the current resource pack has none. */
    public float[] getSideOverlayUv() { return sideOverlayUv; }

    /** Per-block-state transparency kind (0 opaque, 1 cutout/cross, 2 water),
     *  65536 bytes. Host-side only; kept separate from any transparency
     *  geometry so future triangle builds can size their budget from it. */
    public byte[] getTransparencyData() { return transparencyData; }

    public ByteBuffer getAtlasPixels() { return atlasPixels; }
    public int getAtlasWidth() { return atlasW; }
    public int getAtlasHeight() { return atlasH; }

    /** Download the block atlas texture pixels so the Vulkan RT tracer can
     *  sample real textures. Runs on the GL thread; the atlas UV rects built
     *  above use the same normalized space, so a direct pixel copy maps 1:1.
     *  The download is verified against GL errors: any failure leaves
     *  atlasPixels null, and the RT tracer then stays on flat colors. */
    public void downloadAtlasPixels() {
        int currentId = findAtlasGlId();
        if (currentId < 0) return;
        // Fresh already for this exact GL texture?
        if (atlasPixels != null && currentId == atlasPixelsGlId) return;
        // Atlas rebuilt: drop the old copy so we re-download the new one.
        if (atlasPixels != null) {
            MemoryUtil.memFree(atlasPixels);
            atlasPixels = null;
        }
        int id = -1;
        int w = -1, h = -1;
        ByteBuffer px = null;
        try {
            id = currentId;
            w = glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH);
            h = glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0 || (long) w * h * 4 > (1L << 30)) {
                VoxelRMod.LOGGER.warn("[VoxelR] atlas size {}x{} invalid/too large, RT textures skipped", w, h);
                return;
            }
            px = MemoryUtil.memAlloc(w * h * 4);
            MemoryUtil.memSet(MemoryUtil.memAddress(px), 0, (long) w * h * 4); // never upload uninitialized memory
            // Force pack state: MC or other mods may leave GL_PACK_ROW_LENGTH
            // set, which offsets every downloaded row and turns the atlas into
            // a skewed mosaic on the Vulkan side.
            glPixelStorei(GL_PACK_ALIGNMENT, 1);
            glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0);
            glPixelStorei(GL_PACK_IMAGE_HEIGHT, 0);
            glGetTextureSubImage(id, 0, 0, 0, 0, w, h, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
            int err = glGetError();
            if (err != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR] glGetTextureSubImage err 0x{:X}, retrying classic glGetTexImage", err);
                err = glGetError(); // consume any repeated error
                glBindTexture(GL_TEXTURE_2D, id);
                glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
                err = glGetError();
                glBindTexture(GL_TEXTURE_2D, 0);
                if (err != GL_NO_ERROR) {
                    VoxelRMod.LOGGER.warn("[VoxelR] glGetTexImage retry failed too (0x{:X}); RT textures off", err);
                    MemoryUtil.memFree(px);
                    return;
                }
            }
            long sum = 0;
            for (int i = 0; i < Math.min(px.remaining(), 1 << 16); i += 17) sum += px.get(i) & 0xFF;
            VoxelRMod.LOGGER.info("[VoxelR] Atlas pixels downloaded: {}x{} ({} MB), glId={}, sample-sum={}",
                w, h, (long) w * h * 4 / (1024 * 1024), id, sum);
            px.rewind();
            atlasPixels = px;
            atlasPixelsGlId = id;
            atlasW = w;
            atlasH = h;
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR] Atlas pixel download failed (RT stays flat): {}", t.toString());
            if (px != null) MemoryUtil.memFree(px);
        }
    }

    private static int pathColor(String path) {
        if (path.contains("grass")) return 0x5FA84C;
        if (path.contains("leaves")) return 0x2F7F2F;
        if (path.contains("water")) return 0x3F76E4;
        if (path.contains("sand")) return 0xD8C794;
        if (path.contains("dirt") || path.contains("mud") || path.contains("podzol") || path.contains("mycelium")) return 0x79553A;
        if (path.contains("log") || path.contains("planks") || path.contains("wood") || path.contains("bark")) return 0x8A6A3C;
        if (path.contains("stone") || path.contains("cobble") || path.contains("deepslate") || path.contains("tuff")
            || path.contains("granite") || path.contains("andesite") || path.contains("diorite") || path.contains("basalt")
            || path.contains("brick")) return 0x7F7F7F;
        if (path.contains("coal")) return 0x333333;
        if (path.contains("iron")) return 0xD8D8D8;
        if (path.contains("gold")) return 0xF7C34C;
        if (path.contains("diamond")) return 0x4AEDD9;
        if (path.contains("snow") || path.contains("ice") || path.contains("powder")) return 0xE8F4F8;
        if (path.contains("glass")) return 0xD5E8F0;
        if (path.contains("bedrock")) return 0x3A3A3A;
        if (path.contains("gravel")) return 0x8A8478;
        if (path.contains("clay")) return 0xA7A7B5;
        return 0x8F8F8F;
    }

    private void buildTintSsbo() {
        Minecraft mc = Minecraft.getInstance();
        sideOverlayUv = null;
        ByteBuffer tintBuf = MemoryUtil.memAlloc(MAX_BLOCK_IDS * 4);
        MemoryUtil.memSet(tintBuf, 0);

        // Classify from the vanilla tint sources instead of block-name
        // substring matching. Word layout per 16-bit block state id:
        //   bits 0..7  tint class: 0 none, 1 grass, 2 foliage, 3 water,
        //              4 dry foliage
        //   bit  8     waterlogged: non-water state carrying a WATER fluid
        //   bit  9     fixed RGB override (bits 16..31 hold RGB565)
        //   bits 16..31 fixed tint colour, used when bit 9 is set
        //
        // Vanilla tints leaves in three different ways and all three must be
        // reproduced or some leaf species turn grey:
        //   grass/foliage/dryFoliage -> biome colour (classes 1/2/4)
        //   constant(int[,int])      -> fixed colour (birch & spruce leaves,
        //                               lily pad, attached stems)
        //   not registered at all    -> the texture is already coloured
        //                               (cherry, azalea, pale oak, moss,
        //                               seagrass, cave vines, ...)
        //
        // Water is intentionally NOT taken from the tint source: vanilla
        // assigns water() to water_cauldron and waterParticles() to
        // bubble_column. Only the real water block gets class 3 below.
        Map<Class<?>, Integer> tintClass = new HashMap<>();
        tintClass.put(BlockTintSources.grass().getClass(), 1);
        tintClass.put(BlockTintSources.grassBlock().getClass(), 1);
        tintClass.put(BlockTintSources.doubleTallGrass().getClass(), 1);
        tintClass.put(BlockTintSources.sugarCane().getClass(), 1);
        tintClass.put(BlockTintSources.stem().getClass(), 1);
        tintClass.put(BlockTintSources.foliage().getClass(), 2);
        tintClass.put(BlockTintSources.dryFoliage().getClass(), 4);

        // constant(int) is an invokedynamic lambda, constant(int,int) is
        // BlockTintSources$1, and BLANK_LAYER was built with constant(-1).
        // All are "fixed colour" sources; a white result means blank layer.
        Class<?> fixedSingle = BlockTintSources.constant(0).getClass();
        Class<?> fixedPair = BlockTintSources.constant(0, 0).getClass();

        BlockColors blockColors = mc.getBlockColors();
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        int mapped = 0, waterlogged = 0, fixed = 0, overlaid = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
            boolean isWaterBlock = path.equals("water") || path.equals("flowing_water");
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                short id = BlockStateToId.toId(state);
                if (id <= 0) continue;

                int cls = 0, rgb565 = -1;
                if (isWaterBlock) {
                    cls = 3; // water is always tinted by biome water color
                } else if (blockColors != null) {
                    try {
                        // Layer 0 only. VoxelR applies one tint to the whole
                        // block, and multi-layer blocks (pink_petals,
                        // wildflowers) have a coloured texture on layer 0 and
                        // a grass tint only on the flowers' stem layer; using
                        // the grass colour would turn the pink petals green.
                        BlockTintSource source = blockColors.getTintSource(state, 0);
                        if (source != null) {
                            Class<?> sc = source.getClass();
                            Integer c = tintClass.get(sc);
                            if (c != null) {
                                cls = c;
                            } else if (sc == fixedSingle || sc == fixedPair) {
                                int argb = source.color(state);
                                int r = (argb >> 16) & 0xFF;
                                int g = (argb >> 8) & 0xFF;
                                int b = argb & 0xFF;
                                int packed = ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
                                // White is vanilla's blank layer -> no tint.
                                if (packed != 0xFFFF) {
                                    // Keep foliage semantics so leaves still
                                    // get the pack's foliage shading; the
                                    // fixed colour overrides the biome colour.
                                    cls = 2;
                                    rgb565 = packed;
                                    fixed++;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                        // No tint source for this state -> class 0.
                    }
                }

                // A tint source alone does not mean vanilla tints this state: the
                // source only applies where the baked model actually has a
                // tinted quad. Snowy grass has a grass tint source but its
                // model (grass_block_snow) has no tintindex, so it must stay
                // untinted - the old code turned snowy grass tops green.
                if (cls != 0 && cls != 3 && !modelHasTintedQuad(modelSet, state)) {
                    cls = 0;
                    rgb565 = -1;
                }

                // Bit 8: the state carries a WATER fluid but is not the water
                // block (kelp, seagrass, waterlogged blocks). Such a cell
                // replaces the water block in the voxel data, so the march has
                // no water surface to record for that column; the flag lets it
                // synthesize one at the cell top.
                int flags = 0;

                // Bit 10: the state's side faces are a vanilla two-layer model
                // (untinted base + tinted overlay), i.e. the grass block. Store
                // the overlay sprite UV rect once; the shader composites it
                // over the base with the biome tint instead of the old
                // smoothstep gradient.
                if (cls == 1) {
                    float[] ov = findSideOverlayUv(modelSet, state);
                    if (ov != null) {
                        flags |= 0x400;
                        overlaid++;
                        if (sideOverlayUv == null) sideOverlayUv = ov;
                    }
                }
                if (!isWaterBlock) {
                    try {
                        FluidState fs = state.getFluidState();
                        if (fs != null && !fs.isEmpty()) {
                            Fluid type = fs.getType();
                            if (type == Fluids.WATER || type == Fluids.FLOWING_WATER) {
                                flags |= 0x100;
                                waterlogged++;
                            }
                        }
                    } catch (Exception ignored) {
                        // Unreadable fluid state -> no flag.
                    }
                }

                int word = (cls & 0xFF) | flags;
                if (rgb565 >= 0) word |= 0x200 | (rgb565 << 16);
                tintBuf.putInt((id & 0xFFFF) * 4, word);
                mapped++;
            }
        }

        waterBlockId = BlockStateToId.toId(Blocks.WATER.defaultBlockState()) & 0xFFFF;

        if (tintSsboId == -1) tintSsboId = glGenBuffers();
        glBindBuffer(GL_COPY_WRITE_BUFFER, tintSsboId);
        glBufferData(GL_COPY_WRITE_BUFFER, tintBuf, GL_STATIC_DRAW);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        // Keep the host copy: ColumnHeightMap and the Vulkan RT tracer need the
        // same table (low byte = 0 none / 1 grass / 2 foliage / 3 water /
        // 4 dry foliage; bit 8 = water-carrying non-water block).
        tintData = tintBuf;
        VoxelRMod.LOGGER.info("[VoxelR] Tint SSBO built: {} state mappings ({} water-bearing, {} fixed-tint, {} side-overlay), waterBlockId={}.",
            mapped, waterlogged, fixed, overlaid, waterBlockId);
    }

    /** Classify every mapped block state as opaque / cutout-cross / water from
     *  the baked atlas pixels, purely for the host-side transparent-block
     *  census (VRAM budget of a future triangle-based transparency build).
     *
     *  Water is flagged by path (same list as the tint table). Everything else
     *  is cutout iff ANY sprite face's UV rect contains a texel with alpha <
     *  0.5. The rect is sampled on a coarse 8x8 grid inset from the borders to
     *  stay away from mip/padding bleed so opaque sprites do not get flagged
     *  by their neighbors. No GL state is touched; reads only the downloaded
     *  pixels (null -> everything stays opaque). */
    private void buildTransparencyTable() {
        if (atlasPixels == null) {
            VoxelRMod.LOGGER.info("[VoxelR] Transparency table skipped (no atlas pixels), all blocks opaque.");
            return;
        }
        byte[] table = new byte[MAX_BLOCK_IDS];
        int cutout = 0, water = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
            boolean isWater = path.equals("water") || path.equals("flowing_water");
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                short id = BlockStateToId.toId(state);
                if (id <= 0) continue;
                byte kind = 0;
                if (isWater) {
                    kind = 2;
                } else if (spriteHasHoles(id)) {
                    kind = 1;
                }
                table[id & 0xFFFF] = kind;
                if (kind == 2) water++;
                else if (kind == 1) cutout++;
            }
        }
        transparencyData = table;
        VoxelRMod.LOGGER.info("[VoxelR] Transparency detector: {} cutout/cross, {} water, {} opaque block states.",
            cutout, water, MAX_BLOCK_IDS - cutout - water);
    }

    /** True if ANY face of the state's sprite rect contains a texel with
     *  alpha < 0.5 (sampled on an 8x8 grid, one sprite-texel inset). */
    private boolean spriteHasHoles(short id) {
        for (int fi = 0; fi < FACES; fi++) {
            int off = ((id & 0xFFFF) * FACES + fi) * BYTES_PER_ENTRY;
            float u0 = uvData.getFloat(off);
            float u1 = uvData.getFloat(off + 4);
            float v0 = uvData.getFloat(off + 8);
            float v1 = uvData.getFloat(off + 12);
            if (u0 == 0f && u1 == 0f && v0 == 0f && v1 == 0f) continue; // unmapped face
            float insetU = (u1 - u0) / 16f, insetV = (v1 - v0) / 16f;
            for (int gy = 0; gy < 8; gy++) {
                for (int gx = 0; gx < 8; gx++) {
                    float u = u0 + insetU + (u1 - u0 - 2f * insetU) * (gx + 0.5f) / 8f;
                    float v = v0 + insetV + (v1 - v0 - 2f * insetV) * (gy + 0.5f) / 8f;
                    int px = Math.min(atlasW - 1, Math.max(0, (int) (u * atlasW)));
                    int py = Math.min(atlasH - 1, Math.max(0, (int) (v * atlasH)));
                    long idx = ((long) py * atlasW + px) * 4L;
                    if ((atlasPixels.get((int) idx + 3) & 0xFF) < 128) return true;
                }
            }
        }
        return false;
    }

    public void bind() {
        if (GlUtil.SSBO_ENABLED && ssboId >= 0) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BINDING, ssboId);
        }
    }

    public void bindTintSsbo() {
        if (GlUtil.SSBO_ENABLED && tintSsboId >= 0) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, tintSsboId);
        }
    }

    public void bindAtlasTexture() {
        glActiveTexture(GL_TEXTURE0);
        // Re-resolve the atlas GL id every call. It is a cheap texture-manager
        // lookup, and it is REQUIRED for correctness: MC rebuilds the atlas
        // texture (new GL name, old one deleted) whenever "Mipmap Levels" is
        // changed or resources reload. The previous code resolved it only once
        // (while < 0), so after a rebuild VoxelR sampled a deleted texture and
        // rendered random broken pixels.
        int resolved = findAtlasGlId();
        if (resolved >= 0 && resolved != atlasGlId) {
            if (atlasGlId >= 0) {
                VoxelRMod.LOGGER.info("[VoxelR] Atlas GL texture changed ({} -> {}); refreshing sampled texture",
                    atlasGlId, resolved);
                loggedAtlasSampler = false; // re-log the new texture's sampling state once
                // The atlas was rebuilt (mipmap-level change / resource reload):
                // sprite UV rects and the host pixel copy may have changed too.
                // Force a full rebuild on the next frame.
                built = false;
            }
            atlasGlId = resolved;
        }
        if (atlasGlId >= 0) {
            glBindTexture(GL_TEXTURE_2D, atlasGlId);
        } else {
            VoxelRMod.LOGGER.warn("[VoxelR] bindAtlasTexture: no GL id, texture NOT bound");
            return;
        }
        // Bind the vanilla-equivalent mipmapping sampler over the atlas. Save
        // the sampler that was already on unit 0 so unbindAtlasTexture() can
        // put the external (MC) state back exactly as it was.
        savedSampler0 = glGetInteger(GL_SAMPLER_BINDING);
        glBindSampler(0, ensureAtlasSampler());
        if (!loggedAtlasSampler) {
            loggedAtlasSampler = true;
            int minF = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER);
            int magF = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER);
            int maxL = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL);
            VoxelRMod.LOGGER.info(
                "[VoxelR] Atlas sampling: prevSampler={}, texMin=0x{}, texMag=0x{}, texMaxLevel={}; bound mipmapped sampler {}",
                savedSampler0, Integer.toHexString(minF), Integer.toHexString(magF), maxL, atlasSamplerId);
        }
    }

    /** Restore the sampler object that was bound to unit 0 before bindAtlasTexture().
     *  Must be called after the last atlas-sampling dispatch/draw of the frame so
     *  vanilla (and other mods) see their own GL state again. */
    public void unbindAtlasTexture() {
        glBindSampler(0, savedSampler0);
    }

    private int ensureAtlasSampler() {
        if (atlasSamplerId == 0) {
            atlasSamplerId = glGenSamplers();
            glSamplerParameteri(atlasSamplerId, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
            // NEAREST magnification: keep texels crisp when a face is magnified
            // (close up). GL_LINEAR made close-up textures visibly soft everywhere.
            glSamplerParameteri(atlasSamplerId, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glSamplerParameteri(atlasSamplerId, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(atlasSamplerId, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            // Deliberately no GL_TEXTURE_MAX_LOD override: allow the whole chain,
            // exactly like vanilla's chunkLayerSampler (OptionalDouble.empty()).
        }
        return atlasSamplerId;
    }

    public boolean isBuilt() { return built; }

    private static int findAtlasGlId() {
        try {
            var mc = Minecraft.getInstance();
            var loc = Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png");
            var atlas = (AbstractTexture) mc.getTextureManager().getTexture(loc);
            if (atlas == null) return -1;
            var gpuTex = atlas.getTexture();
            if (gpuTex instanceof GlTexture glTex) {
                int id = glTex.id;
                return id;
            }
            VoxelRMod.LOGGER.warn("[VoxelR] findAtlasGlId: gpuTex not GlTexture: {}", gpuTex.getClass().getName());
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] findAtlasGlId failed: {}", e.getMessage());
        }
        return -1;
    }

    public void createBufferTextures() {
        if (ssboId >= 0 && bufTexId == 0) {
            bufTexId = glGenTextures();
            glActiveTexture(GL_TEXTURE10);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexId);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32F, ssboId);
        }
        if (tintSsboId >= 0 && bufTexTintId == 0) {
            bufTexTintId = glGenTextures();
            glActiveTexture(GL_TEXTURE11);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexTintId);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_R32UI, tintSsboId);
        }
        glActiveTexture(GL_TEXTURE0);
    }

    public void bindBufferTextures() {
        if (bufTexId > 0) {
            glActiveTexture(GL_TEXTURE10);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexId);
        }
        if (bufTexTintId > 0) {
            glActiveTexture(GL_TEXTURE11);
            glBindTexture(GL_TEXTURE_BUFFER, bufTexTintId);
        }
    }

    public void destroy() {
        if (bufTexId > 0) { glDeleteTextures(bufTexId); bufTexId = 0; }
        if (bufTexTintId > 0) { glDeleteTextures(bufTexTintId); bufTexTintId = 0; }
        if (atlasSamplerId > 0) { glDeleteSamplers(atlasSamplerId); atlasSamplerId = 0; }
        if (ssboId >= 0) { glDeleteBuffers(ssboId); ssboId = -1; }
        built = false;
    }

    /** True when the baked model has at least one quad with a tint index - i.e.
     *  when vanilla would actually apply a block/biome tint to this state. */
    private static boolean modelHasTintedQuad(BlockStateModelSet modelSet, BlockState state) {
        if (modelSet == null) return true; // no model info: keep the tint source's verdict
        try {
            BlockStateModel model = modelSet.get(state);
            if (model == null) return true;
            List<BlockStateModelPart> parts = new ArrayList<>();
            model.collectParts(RNG, parts);
            for (BlockStateModelPart part : parts) {
                if (hasTintedQuad(part, null)) return true;
                for (Direction d : Direction.values()) {
                    if (hasTintedQuad(part, d)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean hasTintedQuad(BlockStateModelPart part, Direction dir) {
        for (BakedQuad q : part.getQuads(dir)) {
            if (q.materialInfo().isTinted()) return true;
        }
        return false;
    }

    /** Detects a vanilla two-layer side (an untinted base quad plus a tinted
     *  overlay quad on the same side face, as used by the grass block) and
     *  returns the overlay sprite's UV rect, else null. */
    private static float[] findSideOverlayUv(BlockStateModelSet modelSet, BlockState state) {
        if (modelSet == null) return null;
        try {
            BlockStateModel model = modelSet.get(state);
            if (model == null) return null;
            List<BlockStateModelPart> parts = new ArrayList<>();
            model.collectParts(RNG, parts);
            Direction[] sides = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};
            for (Direction d : sides) {
                BakedQuad untinted = null, tinted = null;
                for (BlockStateModelPart part : parts) {
                    for (BakedQuad q : part.getQuads(d)) {
                        if (q.materialInfo().isTinted()) {
                            if (tinted == null) tinted = q;
                        } else if (untinted == null) {
                            untinted = q;
                        }
                    }
                }
                if (untinted != null && tinted != null) {
                    TextureAtlasSprite s = tinted.materialInfo().sprite();
                    return new float[]{s.getU0(), s.getU1(), s.getV0(), s.getV1()};
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static TextureAtlasSprite getSpriteForFace(BlockStateModel model, Direction dir) {
        try {
            List<BlockStateModelPart> parts = new ArrayList<>();
            model.collectParts(RNG, parts);

            for (BlockStateModelPart part : parts) {
                List<BakedQuad> quads = part.getQuads(dir);
                if (!quads.isEmpty()) {
                    return quads.get(0).materialInfo().sprite();
                }
            }
            for (BlockStateModelPart part : parts) {
                List<BakedQuad> quads = part.getQuads(null);
                if (!quads.isEmpty()) {
                    return quads.get(0).materialInfo().sprite();
                }
            }
            if (!parts.isEmpty()) {
                return parts.get(0).particleMaterial().sprite();
            }
        } catch (Exception e) { /* fall through */ }
        return null;
    }
}

package net.balancinglight.voxelr.core.render.pipeline;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.core.world.BlockStateToId;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.opengl.GL15.GL_STATIC_DRAW;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL15.glBufferData;
import static org.lwjgl.opengl.GL15.glGenBuffers;
import static org.lwjgl.opengl.GL31.GL_TEXTURE_BUFFER;
import static org.lwjgl.opengl.GL31.glTexBuffer;
import static org.lwjgl.opengl.GL30.GL_RGBA32F;
import static org.lwjgl.opengl.GL30.GL_R32F;
import static org.lwjgl.opengl.GL11.glBindTexture;
import static org.lwjgl.opengl.GL11.glGenTextures;
import static org.lwjgl.opengl.GL11.glTexParameteri;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_2D;
import static org.lwjgl.opengl.GL11.GL_RGBA;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL11.GL_LINEAR;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MIN_FILTER;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MAG_FILTER;
import static org.lwjgl.opengl.GL11.GL_NEAREST;
import static org.lwjgl.opengl.GL11.glTexImage2D;
import static org.lwjgl.opengl.GL30.GL_RGBA8;

/**
 * Registry-driven block-material table for the voxel march.
 *
 * Blocks are matched by registry path (no hardcoded {@code Blocks} constants,
 * safe across MC versions) and uploaded to a buffer texture on texture unit 6
 * so the compute shader does not need another storage-buffer binding (drivers
 * with a 16-binding limit fail the whole compute program otherwise).
 *
 * Buffer layout (RGBA32F, two texels per material):
 *   texel 2i     = (id, refl, gloss, metal)
 *   texel 2i+1   = (tint.r, tint.g, tint.b, transparency)
 * The shader matches {@code voxelr_material} in voxel.comp (reads texels via
 * {@code buf_Materials}).
 */
public final class BlockMaterialTable {

    /** Texture unit the material buffer texture is bound to. */
    public static final int TEXTURE_UNIT = 6;
    /** Texture unit the water-id buffer texture is bound to. */
    public static final int WATER_TEXTURE_UNIT = 7;
    public static final int MAX_WATER_IDS = 64;
    public static final int MAX_ENTRIES = 64;
    private static final int TEXELS_PER_ENTRY = 2;
    private static final int FLOATS_PER_TEXEL = 4;

    private BlockMaterialTable() {}

    private record Def(int id, float refl, float gloss, float metal,
                       float tx, float ty, float tz, float alpha) {}

    /** Opaque default: no transparency. */
    private static void addByPath(List<Def> out, String path, float refl, float gloss, float metal,
                                  float tx, float ty, float tz) {
        addByPath(out, path, refl, gloss, metal, tx, ty, tz, 0.0f);
    }

    private static void addByPath(List<Def> out, String path, float refl, float gloss, float metal,
                                  float tx, float ty, float tz, float alpha) {
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
            if (blockId != null && blockId.getPath().equals(path)) {
                short id = BlockStateToId.toId(block.defaultBlockState());
                if (id > 0) {
                    out.add(new Def(id & 0xFFFF, refl, gloss, metal, tx, ty, tz, alpha));
                }
                return;
            }
        }
    }

    private static void addCopperFamily(List<Def> out) {
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
            if (blockId == null) continue;
            String p = blockId.getPath();
            if (p.contains("copper") && p.contains("block") && !p.contains("ore")) {
                float refl, gloss, metal;
                float[] tint;
                if (p.contains("oxidized")) { refl = 0.18f; gloss = 0.48f; metal = 0.40f; tint = new float[]{0.33f, 0.75f, 0.46f}; }
                else if (p.contains("weathered")) { refl = 0.22f; gloss = 0.52f; metal = 0.55f; tint = new float[]{0.55f, 0.65f, 0.55f}; }
                else if (p.contains("exposed")) { refl = 0.26f; gloss = 0.58f; metal = 0.75f; tint = new float[]{0.73f, 0.45f, 0.31f}; }
                else { refl = 0.32f; gloss = 0.65f; metal = 0.85f; tint = new float[]{0.95f, 0.68f, 0.48f}; }
                short sid = BlockStateToId.toId(block.defaultBlockState());
                if (sid > 0) {
                    out.add(new Def(sid & 0xFFFF, refl, gloss, metal, tint[0], tint[1], tint[2], 0.0f));
                }
            }
        }
    }

    /** Stained glass and its panes are NOT matched by the exact "glass" path, so
     *  without this they fall through to the opaque default (transparency 0) and a
     *  pack's transmissive shadow/GI walk treats them as solid: no light passes
     *  and no tint is applied. Same transparency as plain glass; the STAIN colour
     *  lives in the block's own texture/albedo, which the pack uses to tint the
     *  path (see rt-lighting-test's vm_transmit). */
    private static void addStainedGlassFamily(List<Def> out) {
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
            if (blockId == null) continue;
            if (blockId.getPath().contains("stained_glass")) {
                short sid = BlockStateToId.toId(block.defaultBlockState());
                if (sid > 0) {
                    out.add(new Def(sid & 0xFFFF, 0.28f, 0.92f, 0.0f, 0.96f, 0.98f, 1.00f, 0.85f));
                }
            }
        }
    }

    private static List<Def> build() {
        List<Def> out = new ArrayList<>();

        // Metals — full shine.
        addByPath(out, "iron_block", 0.35f, 0.75f, 0.70f, 0.93f, 0.93f, 0.96f);
        addByPath(out, "iron_bars", 0.32f, 0.70f, 0.65f, 0.93f, 0.93f, 0.96f);
        addByPath(out, "chain", 0.32f, 0.70f, 0.65f, 0.93f, 0.93f, 0.96f);
        addByPath(out, "cauldron", 0.35f, 0.75f, 0.70f, 0.93f, 0.93f, 0.96f);
        addByPath(out, "anvil", 0.34f, 0.72f, 0.68f, 0.90f, 0.90f, 0.94f);
        // TEMP (face-mirror testing): gold cranked to a near-total mirror with a
        // bright warm tint so the player reflection is clearly visible; revert
        // to (0.55f, 0.85f, tint 1.0/0.85/0.42) after visual tuning.
        addByPath(out, "gold_block", 1.00f, 1.00f, 1.00f, 1.00f, 0.95f, 0.85f);
        addByPath(out, "diamond_block", 0.50f, 0.88f, 0.90f, 0.72f, 1.00f, 0.95f);
        addByPath(out, "netherite_block", 0.40f, 0.80f, 1.00f, 0.45f, 0.42f, 0.44f);
        addByPath(out, "emerald_block", 0.45f, 0.86f, 0.80f, 0.42f, 1.00f, 0.62f);
        addByPath(out, "lapis_block", 0.22f, 0.55f, 0.30f, 0.30f, 0.55f, 0.95f);
        addByPath(out, "redstone_block", 0.22f, 0.55f, 0.30f, 0.85f, 0.25f, 0.15f);
        addCopperFamily(out);

        // Transparents / polished. Last arg = transparency (fraction that passes
        // through, pure data a pack may composite). Tinted glass stays mostly
        // opaque; ice/packed ice transmit a little; plain glass the most.
        addByPath(out, "glass", 0.28f, 0.92f, 0.0f, 0.96f, 0.98f, 1.00f, 0.85f);
        addByPath(out, "tinted_glass", 0.30f, 0.90f, 0.0f, 0.92f, 0.97f, 1.00f, 0.18f);
        addByPath(out, "glass_pane", 0.24f, 0.90f, 0.0f, 0.96f, 0.98f, 1.00f, 0.85f);
        addStainedGlassFamily(out);
        addByPath(out, "ice", 0.30f, 0.82f, 0.0f, 0.88f, 0.95f, 1.02f, 0.30f);
        addByPath(out, "packed_ice", 0.25f, 0.78f, 0.0f, 0.95f, 0.97f, 1.00f, 0.12f);
        addByPath(out, "blue_ice", 0.32f, 0.86f, 0.0f, 0.60f, 0.80f, 1.00f, 0.14f);
        addByPath(out, "obsidian", 0.20f, 0.70f, 0.20f, 0.62f, 0.60f, 0.74f);
        addByPath(out, "crying_obsidian", 0.20f, 0.72f, 0.25f, 0.58f, 0.58f, 0.78f);
        addByPath(out, "polished_granite", 0.14f, 0.50f, 0.0f, 0.95f, 0.80f, 0.72f);
        addByPath(out, "polished_diorite", 0.14f, 0.50f, 0.0f, 0.98f, 0.98f, 0.97f);
        addByPath(out, "polished_andesite", 0.14f, 0.50f, 0.0f, 0.92f, 0.90f, 0.90f);
        addByPath(out, "polished_deepslate", 0.14f, 0.50f, 0.0f, 0.86f, 0.86f, 0.89f);

        return out;
    }

    /** Creates a texture-buffer holding the packed material table. Returns
     *  {@code int[]{textureId, bufferId}} or {@code null} on failure. */
    public static int[] createBufferTexture() {
        try {
            List<Def> defs = build();
            // Direct 16-bit-id indexed table: texel pair [id*2] = (id, refl,
            // gloss, metal), [id*2+1] = (tint.rgb, transparency). One texelFetch
            // per lookup — no scan, so the march cost is ~zero for non-material
            // blocks. Empty ids hold (0,0,0,0) → shader's `id == 0u` guard.
            int ids = 1 << 16;
            ByteBuffer buf = MemoryUtil.memAlloc(ids * 2 * FLOATS_PER_TEXEL * Float.BYTES);
            for (int i = 0; i < ids; i++) {
                buf.putFloat(0.0f); buf.putFloat(0.0f); buf.putFloat(0.0f); buf.putFloat(0.0f);
                buf.putFloat(0.0f); buf.putFloat(0.0f); buf.putFloat(0.0f); buf.putFloat(0.0f);
            }
            for (Def d : defs) {
                int base = d.id() * 2 * FLOATS_PER_TEXEL * Float.BYTES;
                buf.putFloat(base,          d.id());
                buf.putFloat(base + 4,      d.refl());
                buf.putFloat(base + 8,      d.gloss());
                buf.putFloat(base + 12,     d.metal());
                buf.putFloat(base + 16,     d.tx());
                buf.putFloat(base + 20,     d.ty());
                buf.putFloat(base + 24,     d.tz());
                buf.putFloat(base + 28,     d.alpha());
            }
            buf.flip();

            int bufferId = glGenBuffers();
            glBindBuffer(GL_TEXTURE_BUFFER, bufferId);
            glBufferData(GL_TEXTURE_BUFFER, buf, GL_STATIC_DRAW);
            glBindBuffer(GL_TEXTURE_BUFFER, 0);
            MemoryUtil.memFree(buf);

            int texId = glGenTextures();
            glBindTexture(GL_TEXTURE_BUFFER, texId);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32F, bufferId);
            glBindTexture(GL_TEXTURE_BUFFER, 0);

            StringBuilder idsDbg = new StringBuilder();
            for (int i = 0; i < Math.min(defs.size(), 8); i++) {
                Def d = defs.get(i);
                if (idsDbg.length() > 0) idsDbg.append(", ");
                idsDbg.append(d.id());
            }
            VoxelRMod.LOGGER.info("[VoxelR] Material table: {} entries, direct-id lookup, tex={}, buf={} (ids: {})",
                defs.size(), texId, bufferId, idsDbg);

            return new int[]{texId, bufferId};
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Material table failed to build: {}", e.getMessage());
            return null;
        }
    }

    /** Builds the list of block ids the march must treat as water (fluid
     *  blocks so the post water pass can reflect it). Returns
     *  {@code int[]{textureId, bufferId}} or {@code null} on failure. */
    public static int[] createWaterIdBufferTexture() {
        try {
            List<Integer> waterIds = new ArrayList<>();
            for (Block block : BuiltInRegistries.BLOCK) {
                Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
                if (blockId == null) continue;
                String p = blockId.getPath();
                if (p.equals("water") || p.equals("flowing_water") || p.equals("bubble_column")) {
                    short id = BlockStateToId.toId(block.defaultBlockState());
                    if (id > 0) {
                        waterIds.add(id & 0xFFFF);
                    }
                }
            }

            // Direct 16-bit-id indexed flag: texel [id] = 1.0 (water) or 0.0.
            // One texelFetch per lookup — replaces the 64-texel scan that ran
            // on every solid hit.
            int ids = 1 << 16;
            ByteBuffer buf = MemoryUtil.memAlloc(ids * Float.BYTES);
            for (int id : waterIds) {
                buf.putFloat(id * Float.BYTES, 1.0f);
            }
            buf.flip();

            int bufferId = glGenBuffers();
            glBindBuffer(GL_TEXTURE_BUFFER, bufferId);
            glBufferData(GL_TEXTURE_BUFFER, buf, GL_STATIC_DRAW);
            glBindBuffer(GL_TEXTURE_BUFFER, 0);
            MemoryUtil.memFree(buf);

            int texId = glGenTextures();
            glBindTexture(GL_TEXTURE_BUFFER, texId);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_R32F, bufferId);
            glBindTexture(GL_TEXTURE_BUFFER, 0);

            VoxelRMod.LOGGER.info("[VoxelR] Water ids: {} (tex={})", waterIds, texId);

            return new int[]{texId, bufferId};
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Water ids failed to build: {}", e.getMessage());
            return null;
        }
    }
}
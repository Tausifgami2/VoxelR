package net.balancinglight.voxelr.core.world;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Data-only CPU store of light-emitting blocks.
 *
 * <p>The core does not light anything with this — it is an API data source. A
 * chunk column's emitters are collected while the column is ingested, kept in
 * sync with block edits, and dropped when the column unloads. Every frame the
 * renderer asks for the nearest {@code N} sources around the camera and uploads
 * them to the compute shader (SSBO binding 19, plus {@code u_LightCount}), where
 * a pack can trace real light/shadow from them.
 *
 * <p>Each source is a point at the block centre with a falloff radius of
 * {@code level + 1} blocks (matching vanilla's 1-level-per-block reach),
 * the emission palette colour, and a normalised {@code level/15} intensity.
 */
public final class LightSourceStore {

    /** One emissive block: world-space centre + falloff radius + palette colour. */
    public static final class Source {
        public final float x, y, z;
        public final float radius;
        public final float r, g, b;
        public final float intensity;

        Source(float x, float y, float z, float radius,
               float r, float g, float b, float intensity) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.r = r;
            this.g = g;
            this.b = b;
            this.intensity = intensity;
        }
    }

    private record Candidate(Source source, float distSq) {}

    private final Map<Long, List<Source>> columns = new ConcurrentHashMap<>();

    /** Replace (or clear) one chunk column's emitters after a fresh ingest. */
    public void putColumn(ChunkPos pos, List<Source> sources) {
        long key = ChunkPos.pack(pos.x(), pos.z());
        if (sources == null || sources.isEmpty()) {
            columns.remove(key);
        } else {
            columns.put(key, List.copyOf(sources));
        }
    }

    public void removeColumn(ChunkPos pos) {
        columns.remove(ChunkPos.pack(pos.x(), pos.z()));
    }

    public void clear() {
        columns.clear();
    }

    /** Add the emitter now at this world position, or remove whatever was there. */
    public void updateBlock(int x, int y, int z, BlockState state) {
        int level = 0;
        if (state != null && !state.isAir()) {
            try {
                level = state.getLightEmission();
            } catch (Exception ignored) {
                level = 0;
            }
        }
        Source src = level > 0 ? make(state, level, x, y, z) : null;
        long key = ChunkPos.pack(x >> 4, z >> 4);
        columns.compute(key, (k, list) -> {
            List<Source> next = new ArrayList<>(list == null ? 4 : list.size() + 1);
            if (list != null) {
                for (Source s : list) {
                    if ((int) Math.floor(s.x) == x
                            && (int) Math.floor(s.y) == y
                            && (int) Math.floor(s.z) == z) {
                        continue; // replace the old state at this exact block
                    }
                    next.add(s);
                }
            }
            if (src != null) next.add(src);
            return next.isEmpty() ? null : List.copyOf(next);
        });
    }

    /**
     * Nearest sources to the camera, within {@code maxDist} blocks, capped at
     * {@code maxCount}. Sorted nearest-first so a pack can trace only the first
     * few without another sort in GLSL.
     */
    public List<Source> nearest(float cx, float cy, float cz, float maxDist, int maxCount) {
        if (maxCount <= 0) return List.of();
        float maxSq = maxDist * maxDist;
        int ccx = (int) Math.floor(cx) >> 4;
        int ccz = (int) Math.floor(cz) >> 4;
        int chunkRadius = (int) Math.ceil(maxDist / 16.0f) + 1;
        List<Candidate> candidates = new ArrayList<>();
        for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
            for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                List<Source> list = columns.get(ChunkPos.pack(ccx + dx, ccz + dz));
                if (list == null) continue;
                for (Source s : list) {
                    float ddx = s.x - cx;
                    float ddy = s.y - cy;
                    float ddz = s.z - cz;
                    float d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                    if (d2 > maxSq) continue;
                    candidates.add(new Candidate(s, d2));
                }
            }
        }
        if (candidates.isEmpty()) return List.of();
        candidates.sort(Comparator.comparingDouble(Candidate::distSq));
        int n = Math.min(maxCount, candidates.size());
        List<Source> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(candidates.get(i).source);
        return out;
    }

    /** Build a source at a block position; the caller already knows it emits. */
    public static Source make(BlockState state, int level, int x, int y, int z) {
        float[] c = paletteColor(paletteOf(state));
        float intensity = Math.min(level, 15) / 15.0f;
        return new Source(
            x + 0.5f, y + 0.5f, z + 0.5f,
            level + 1.0f,
            c[0], c[1], c[2], intensity);
    }

    /** Emission palette id, matching BlockShapeData's packed byte 1. */
    public static int paletteOf(BlockState st) {
        if (st == null || st.isAir()) return 0;
        String path;
        try {
            path = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
        } catch (Exception ex) {
            return 0;
        }
        if (path.contains("soul")) return 2;
        if (path.contains("sea_lantern") || path.contains("glowstone") || path.contains("shroomlight")) return 1;
        if (path.contains("glow_lichen") || path.contains("glow_berry") || path.contains("froglight")) return 3;
        return 0;
    }

    /** Palette id -> linear-ish RGB. Mirrors the batched colour in the shader. */
    public static float[] paletteColor(int palette) {
        return switch (palette) {
            case 1 -> new float[] { 1.00f, 0.94f, 0.82f }; // white
            case 2 -> new float[] { 0.22f, 0.62f, 1.00f }; // soul cyan
            case 3 -> new float[] { 0.55f, 1.00f, 0.50f }; // verdant
            default -> new float[] { 1.00f, 0.55f, 0.22f }; // warm
        };
    }
}
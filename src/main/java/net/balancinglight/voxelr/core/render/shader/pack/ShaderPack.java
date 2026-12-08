package net.balancinglight.voxelr.core.render.shader.pack;

import com.google.gson.Gson;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A VoxelR shader pack (see SHADER_API_DOC.md).
 *
 * A pack is a directory with a manifest.json:
 * <pre>
 * {
 *   "name": "my-pack",
 *   "description": "…",
 *   "api": 1,
 *   "overrides": ["voxelr_sky"],        // hook names the pack re-implements
 *   "features": [],                     // VOXELR_&lt;TIER&gt; feature switches (baked defines)
 *   "files": [
 *     { "path": "header.comp", "target": "header" },
 *     { "path": "sky.comp",    "target": "hooks" }
 *   ]
 * }
 * </pre>
 *
 * A pack lives either bundled in the JAR (classpath under
 * {@code assets/voxelr/packs/<name>/}) or in the external packs directory
 * ({@code config/voxelr/packs/<name>/}, see {@link ShaderPackManager}). An
 * external pack with the same name as a bundled one replaces it.
 *
 * <p>Assembly: the core {@code voxel.comp} source is taken as-is; for every
 * override/feature a {@code #define} line is emitted at the PACK_HEADER_SPLICE
 * marker (so the core's {@code #ifndef VOXELR_PROVIDES_*...} guards discard the
 * overridden hook), then the pack's header-target modules are spliced at that
 * marker, and its hooks-target modules at the PACK_HOOK_SPLICE marker.
 */
public final class ShaderPack {

    public static final String MANIFEST       = "manifest.json";
    public static final String HEADER_SPLICE      = "vvv PACK_HEADER_SPLICE vvv";
    public static final String HOOK_SPLICE        = "vvv PACK_HOOK_SPLICE vvv";
    public static final String PASS_SPLICE        = "vvv PACK_PASS_SPLICE vvv";
    public static final String TARGET_HEADER = "header";
    public static final String TARGET_HOOKS  = "hooks";
    public static final String STAGE_PRE  = "pre";
    public static final String STAGE_POST = "post";
    /** Hard cap on simultaneously active passes. The host reserves one sampler
     *  texture-unit pair per active pass for reading its outputs; going beyond
     *  that would collide with the skin/cape/player-proxy units. */
    public static final int MAX_PASSES = 3;
    private static final String BUNDLED_PREFIX = "/assets/voxelr/packs/";

    private static final Gson GSON = new Gson();

    private final String name;
    private final String description;
    private final int api;
    private final List<String> overrides;
    private final List<String> features;
    private final List<ModuleRef> modules;
    private final List<PassEntry> passes;
    /** null = bundled (classpath); set = external filesystem directory. */
    private final Path externalDir;
    /** Non-null when the pack was loaded from a .zip (externalDir stays null then). */
    private final Path zipPath;
    /** Directory prefix inside the zip that holds manifest.json ("" when at the root). */
    private final String zipPrefix;

    private ShaderPack(String name, String description, int api,
                       List<String> overrides, List<String> features,
                       List<ModuleRef> modules, List<PassEntry> passes,
                       Path externalDir, Path zipPath, String zipPrefix) {
        this.name = name;
        this.description = description;
        this.api = api;
        this.overrides = overrides;
        this.features = features;
        this.modules = modules;
        this.passes = passes;
        this.externalDir = externalDir;
        this.zipPath = zipPath;
        this.zipPrefix = zipPrefix == null ? "" : zipPrefix;
    }

    public String name() { return name; }
    public String description() { return description; }
    public int api() { return api; }
    public List<String> overrides() { return overrides; }
    public List<String> features() { return features; }
    /** The pack's multi-pass declarations (manifest "passes"). Empty = no passes. */
    public List<PassEntry> passes() { return passes; }
    public boolean hasEnabledPasses() {
        for (PassEntry p : passes) if (p.enabled) return true;
        return false;
    }

    /** Load a pack from a JSON manifest string already read from an external directory. */
    public static ShaderPack fromJson(String json, Path externalDir) {
        return fromJson(json, externalDir, null, null);
    }

    /** Load a pack from a JSON manifest string read out of a .zip. */
    public static ShaderPack fromJson(String json, Path externalDir, Path zipPath, String zipPrefix) {
        Manifest m;
        try {
            m = GSON.fromJson(json, Manifest.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Manifest is not valid JSON: " + e.getMessage(), e);
        }
        if (m == null || m.name == null || m.name.isBlank()) {
            throw new IllegalArgumentException("Manifest missing required field 'name'");
        }
        if (m.files == null) m.files = List.of();
        List<ModuleRef> refs = new ArrayList<>();
        for (FileEntry f : m.files) {
            if (f.path == null || f.path.isBlank()) continue;
            String target = f.target == null ? TARGET_HOOKS : f.target;
            if (!target.equals(TARGET_HEADER) && !target.equals(TARGET_HOOKS)) {
                throw new IllegalArgumentException("File entry target must be 'header' or 'hooks', got '" + target + "'");
            }
            if (f.path.contains("..") || f.path.startsWith("/") || f.path.startsWith("\\")) {
                throw new IllegalArgumentException("Unsafe module path in manifest: '" + f.path + "'");
            }
            refs.add(new ModuleRef(f.path, target));
        }
        List<String> overrides = m.overrides == null ? List.of() : m.overrides;
        List<String> features  = m.features  == null ? List.of() : m.features;
        for (String h : overrides) {
            if (!h.matches("[A-Za-z0-9_]+")) {
                throw new IllegalArgumentException("Invalid override name: '" + h + "'");
            }
        }
        List<PassEntry> passList = new ArrayList<>();
        if (m.passes != null) {
            for (PassEntry pe : m.passes) {
                if (pe.id == null || !pe.id.matches("[A-Za-z0-9_]+")) {
                    throw new IllegalArgumentException("Pass entry missing/invalid 'id' (must match [A-Za-z0-9_]+): '" + pe.id + "'");
                }
                if (pe.file == null || pe.file.isBlank()) {
                    throw new IllegalArgumentException("Pass '" + pe.id + "' missing 'file'");
                }
                if (pe.file.contains("..") || pe.file.startsWith("/") || pe.file.startsWith("\\")) {
                    throw new IllegalArgumentException("Unsafe pass file path in manifest: '" + pe.file + "'");
                }
                if (pe.stage == null || pe.stage.isBlank()) pe.stage = STAGE_PRE;
                if (!pe.stage.equals(STAGE_PRE) && !pe.stage.equals(STAGE_POST)) {
                    throw new IllegalArgumentException("Pass '" + pe.id + "' stage must be 'pre' or 'post', got '" + pe.stage + "'");
                }
                if (pe.res <= 0.0f) pe.res = 1.0f;
                pe.res = Math.max(0.01f, Math.min(1.0f, pe.res));
                passList.add(pe);
            }
        }
        return new ShaderPack(m.name, m.description == null ? "" : m.description,
            m.api <= 0 ? 1 : m.api, List.copyOf(overrides), List.copyOf(features),
            List.copyOf(refs), List.copyOf(passList), externalDir, zipPath, zipPrefix);
    }

    /** Read a zip entry by its normalized (forward-slash) name.
     *  Ordinary zips store forward slashes, but .NET's Compress-Archive stores
     *  backslashes, and ZipFile.getEntry(forwardSlash) then misses them — so
     *  match by iterating entries instead of exact lookup. */
    public static String readZipText(java.util.zip.ZipFile zf, String normalizedName) throws IOException {
        var entries = zf.entries();
        while (entries.hasMoreElements()) {
            java.util.zip.ZipEntry e = entries.nextElement();
            if (e.isDirectory()) continue;
            if (e.getName().replace('\\', '/').equals(normalizedName)) {
                try (InputStream is = zf.getInputStream(e)) {
                    return new String(is.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new IOException("Entry not found in zip: " + normalizedName);
    }

    /** Read a module file for this pack: classpath for bundled, filesystem for external, zip for archive packs. */
    public String loadModule(ModuleRef ref) {
        return readModule(ref.path);
    }

    /** Read a pack file by path (module targets and pass files share the same source folders). */
    public String readModule(String path) {
        if (zipPath != null) {
            String entryName = zipPrefix + path;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipPath.toFile())) {
                return readZipText(zf, entryName);
            } catch (Exception e) {
                throw new IllegalArgumentException("Cannot read pack module '" + path + "' from '" + zipPath + "': " + e.getMessage(), e);
            }
        }
        if (externalDir != null) {
            Path file = externalDir.resolve(path);
            try {
                return Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot read pack module '" + path + "': " + e.getMessage(), e);
            }
        }
        String res = BUNDLED_PREFIX + name + "/" + path;
        try (InputStream is = ShaderPack.class.getResourceAsStream(res)) {
            if (is == null) throw new IOException("Resource not found: " + res);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read bundled pack module '" + res + "': " + e.getMessage(), e);
        }
    }

    /** Override/feature + pass presence defines emitted at the header splice for
     *  BOTH the main program and every pass program, so pack GLSL can feature-test
     *  with {@code #if defined(VOXELR_PASS_<id>)} / {@code #if VOXELR_HAS_PASSES}. */
    private String headerDefines() {
        StringBuilder header = new StringBuilder();
        for (String ov : overrides) {
            header.append("#define VOXELR_PROVIDES_").append(ov).append('\n');
        }
        for (String ft : features) {
            header.append("#define VOXELR_").append(ft).append('\n');
        }
        int enabled = 0;
        for (PassEntry pe : passes) {
            if (!pe.enabled) continue;
            enabled++;
            header.append("#define VOXELR_PASS_").append(pe.id).append(" 1\n");
        }
        if (enabled > 0) {
            header.append("#define VOXELR_HAS_PASSES ").append(enabled).append('\n');
        }
        return header.toString();
    }

    private String headerModules() {
        StringBuilder header = new StringBuilder();
        for (ModuleRef ref : modules) {
            if (ref.target.equals(TARGET_HEADER)) header.append(loadModule(ref));
        }
        return header.toString();
    }

    private String hookModules() {
        StringBuilder hooks = new StringBuilder();
        for (ModuleRef ref : modules) {
            if (ref.target.equals(TARGET_HOOKS)) hooks.append(loadModule(ref));
        }
        return hooks.toString();
    }

    /**
     * Assemble the final compute-source for this pack on top of the core.
     * Order: header splice (defines + header modules, before the guarded
     * defaults) → hooks splice (hook overrides, after the guarded defaults,
     * before/around main()).
     */
    public String assemble(String coreSource) {
        String src = spliceLine(coreSource, HEADER_SPLICE,
            headerDefines() + headerModules());
        return spliceLine(src, HOOK_SPLICE, hookModules());
    }

    /**
     * Assemble the source for ONE multipass program. The core prelude (everything
     * up to PACK_PASS_SPLICE: guarded defaults, hooks overrides, the shared
     * hit-payload helpers) is reused verbatim, then the pass body and an injected
     * pass main() are appended. The injected main maps the pass's dispatch pixel
     * to a camera ray (same u_InverseDirProjection math as the core main), calls
     * the pack-supplied {@code voxelr_pass(ivec2 px, vec3 rayDir, inout RayHit hit)}
     * and stores its return value plus the hit payload into the pass images.
     */
    public String assemblePass(String coreSource, PassEntry pass) {
        // VOXELR_PASS_PROGRAM makes the core hide the DLSS/RR output images
        // (bindings 2-6), which only the host main() writes and a pass never
        // needs; without it the pass would declare 7 host + 3 pass = 10 image
        // uniforms and fail with "OpenGL does not allow greater than 8 image
        // uniforms" (GL_MAX_IMAGE_UNITS = 8). The pass's own outputs are
        // injected below at bindings 2-4, which the guard frees up.
        String src = spliceLine(coreSource, HEADER_SPLICE,
            headerDefines() + "#define VOXELR_PASS_PROGRAM 1\n" + headerModules());
        src = spliceLine(src, HOOK_SPLICE, hookModules());
        int cut = src.indexOf(PASS_SPLICE);
        if (cut < 0) throw new IllegalArgumentException("Splice marker '" + PASS_SPLICE + "' missing in core source");
        String prelude = src.substring(0, cut);
        StringBuilder passCode = new StringBuilder(prelude.length() + 1024);
        passCode.append("\n// -------------------------------------------------------------------------\n");
        passCode.append("// Pack pass '").append(pass.id).append("' — injected entry by the loader.\n");
        passCode.append("// Pass programs write their own output images (bindings below); the main\n");
        passCode.append("// march output is untouched by pre passes and reachable by post passes via\n");
        passCode.append("// u_MainColor / u_MainDepth samplers (bound by the host on demand).\n");
        passCode.append("// -------------------------------------------------------------------------\n");
        passCode.append("layout(rgba16f, binding = 2) uniform writeonly image2D u_PassColor;\n");
        passCode.append("layout(rgba32f, binding = 3) uniform writeonly image2D u_PassHit;\n");
        passCode.append("layout(r32f,   binding = 4) uniform writeonly image2D u_PassDepth;\n");
        if (pass.selfFeedback) {
            passCode.append("// selfFeedback: this pass's own output as it stood at the start of THIS\n");
            passCode.append("// frame (= what it wrote last frame) — real cross-frame state, not a fake.\n");
            passCode.append("uniform sampler2D u_PassSelf;\n");
        }
        passCode.append('\n');
        passCode.append(readModule(pass.file));
        passCode.append("\n\nvoid main() {\n");
        passCode.append("    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);\n");
        passCode.append("    ivec2 psz = imageSize(u_PassColor);\n");
        passCode.append("    if (pixel.x >= psz.x || pixel.y >= psz.y) return;\n");
        passCode.append("    vec2 screenPos = vec2(pixel) / vec2(psz) * 2.0 - 1.0;\n");
        passCode.append("    vec4 clipNear = u_InverseDirProjection * vec4(screenPos, -1.0, 1.0);\n");
        passCode.append("    vec3 worldNear = clipNear.xyz / max(clipNear.w, 1e-6);\n");
        passCode.append("    vec3 rayDir = normalize(worldNear);\n");
        passCode.append("    RayHit hit;\n");
        passCode.append("    hit.hit = false; hit.t = -1.0; hit.kind = 0u; hit.normal = vec3(0.0, 1.0, 0.0); hit.clipDepth = 1.0;\n");
        passCode.append("    vec4 color = voxelr_pass(pixel, rayDir, hit);\n");
        passCode.append("    imageStore(u_PassColor, pixel, color);\n");
        passCode.append("    imageStore(u_PassHit, pixel, voxelr_packHit(hit));\n");
        passCode.append("    imageStore(u_PassDepth, pixel, vec4(hit.clipDepth, 0.0, 0.0, 0.0));\n");
        passCode.append("}\n");
        return prelude + passCode;
    }

    /** Replace the whole marker comment line with the injected content. */
    private static String spliceLine(String src, String marker, String content) {
        int idx = src.indexOf(marker);
        if (idx < 0) throw new IllegalArgumentException("Splice marker '" + marker + "' missing in core source");
        int lineStart = src.lastIndexOf('\n', Math.max(idx - 1, 0)) + 1;
        int lineEnd = src.indexOf('\n', idx);
        if (lineEnd < 0) lineEnd = src.length();
        return src.substring(0, lineStart) + content + src.substring(lineEnd);
    }

    @Override
    public String toString() {
        return "ShaderPack[" + name + (externalDir != null ? " (external)" : " (bundled)") + "]";
    }

    /** A module file reference with a splice target. */
    public static final class ModuleRef {
        public final String path;
        public final String target;

        ModuleRef(String path, String target) {
            this.path = path;
            this.target = target;
        }
    }

    private static final class Manifest {
        public String name;
        public String description;
        public int api;
        public List<String> overrides;
        public List<String> features;
        public List<FileEntry> files;
        public List<PassEntry> passes;
    }

    private static final class FileEntry {
        public String path;
        public String target;
    }

    /**
     * A multi-pass declaration. Each pass is its own compute program assembled
     * from the same core prelude as the main march (so {@code voxelr_trace},
     * light, chunk and hook helpers are all available), dispatched at its own
     * resolution into its own color/hit/depth images.
     *
     * <pre>
     * { "id": "waterRefl", "file": "passes/refl.comp", "stage": "pre",
     *   "res": 0.25, "enabled": true }
     * </pre>
     *
     * <p>Stages: "pre" runs before the main march (the main program and later
     * passes may sample its buffers); "post" runs after the main march (it may
     * also sample the main output via {@code u_MainColor}/u_MainDepth). The last
     * enabled post pass, if any, becomes the frame's display source.
     */
    public static final class PassEntry {
        public String id;
        public String file;
        public String stage;
        /** Fraction of the window resolution (0.01..1.0); 1.0 = full res. */
        public float res;
        /** Hooks the pass into the pipeline when true (default true). */
        public boolean enabled = true;
        /** When true, the host binds this pass's OWN persistent output texture
         *  (as it stood at the START of this frame, i.e. last frame's written
         *  content — the object is only reallocated on window resize, never
         *  per-frame) as a read-only sampler the pass's GLSL can sample via
         *  {@code u_PassSelf}. This is the one thing plain pre/post pass
         *  compositing doesn't give a pack on its own: genuine frame-to-frame
         *  state (accumulators, decaying fields, anything that needs to
         *  remember what it was last frame). The existing post-dispatch
         *  glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT |
         *  GL_TEXTURE_FETCH_BARRIER_BIT) already makes last frame's imageStore
         *  writes visible to this frame's texture() reads — this flag only
         *  adds the sampler binding on top of already-correct synchronization. */
        public boolean selfFeedback = false;

        public boolean post() { return STAGE_POST.equals(stage); }
    }
}
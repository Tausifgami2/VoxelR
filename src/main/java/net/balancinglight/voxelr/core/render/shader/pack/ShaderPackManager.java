package net.balancinglight.voxelr.core.render.shader.pack;

import net.balancinglight.voxelr.VoxelRMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Locates and loads {@link ShaderPack}s.
 *
 * <p>Sources, in precedence order (same-name external replaces bundled):
 * <ul>
 *   <li><b>Bundled</b> — packs shipped inside the JAR under
 *       {@code assets/voxelr/packs/<name>/} (see {@link #BUNDLED_PACKS}).</li>
 *   <li><b>External</b> — directories under
 *       {@code config/voxelr/packs/<name>/} (see {@link #externalRoot()}).</li>
 * </ul>
 */
public final class ShaderPackManager {

    /** Bundled pack folder names (classpath enumeration is not practical).
     *  Empty — the core ships the API, not demo effects; packs load from
     *  config/voxelr/packs. */
    public static final List<String> BUNDLED_PACKS = List.of();

    public static final String PACKS_SUBDIR = "voxelr/packs";

    private ShaderPackManager() {}

    /** config/voxelr/packs — drop a folder (or a .zip) with manifest.json here. */
    public static Path externalRoot() {
        return FabricLoader.getInstance().getConfigDir().resolve(PACKS_SUBDIR);
    }

    /** All discoverable packs (bundled first, then external overrides), sorted by name. */
    public static List<ShaderPack> scan() {
        Map<String, ShaderPack> byName = new LinkedHashMap<>();
        for (String bundled : BUNDLED_PACKS) {
            ShaderPack p = tryLoadBundled(bundled);
            if (p != null) byName.put(bundled, p);
        }
        Path root = externalRoot();
        if (Files.isDirectory(root)) {
            List<Path> candidates;
            try (Stream<Path> ds = Files.list(root)) {
                candidates = ds.filter(p -> Files.isDirectory(p) || isZip(p)).toList();
            } catch (IOException e) {
                VoxelRMod.LOGGER.warn("[VoxelR] Pack scan failed in {}: {}", root, e.getMessage());
                candidates = List.of();
            }
            for (Path candidate : candidates) {
                ShaderPack p = Files.isDirectory(candidate)
                    ? tryLoadExternal(candidate)
                    : tryLoadExternalZip(candidate);
                if (p != null) byName.put(p.name(), p);
            }
        }
        List<ShaderPack> packs = new ArrayList<>(byName.values());
        packs.sort((a, b) -> a.name().compareTo(b.name()));
        return packs;
    }

    private static boolean isZip(Path p) {
        String n = p.getFileName().toString();
        return n.regionMatches(true, n.length() - 4, ".zip", 0, 4);
    }

    /** Load a single pack by name, or null if it does not exist / is invalid. */
    public static ShaderPack load(String name) {
        if (name == null || name.isBlank()) return null;
        Path ext = externalRoot().resolve(name).resolve(ShaderPack.MANIFEST);
        if (Files.isRegularFile(ext)) {
            return tryLoadExternal(ext.getParent());
        }
        Path zip = externalRoot().resolve(name + ".zip");
        if (Files.isRegularFile(zip)) {
            return tryLoadExternalZip(zip);
        }
        if (BUNDLED_PACKS.contains(name)) {
            return tryLoadBundled(name);
        }
        return null;
    }

    private static ShaderPack tryLoadBundled(String name) {
        String res = "/assets/voxelr/packs/" + name + "/" + ShaderPack.MANIFEST;
        try (InputStream is = ShaderPackManager.class.getResourceAsStream(res)) {
            if (is == null) {
                VoxelRMod.LOGGER.warn("[VoxelR] Bundled pack '{}' manifest missing: {}", name, res);
                return null;
            }
            String json = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return ShaderPack.fromJson(json, null);
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Bundled pack '{}' invalid: {}", name, e.getMessage());
            return null;
        }
    }

    private static ShaderPack tryLoadExternal(Path dir) {
        Path manifest = dir.resolve(ShaderPack.MANIFEST);
        if (!Files.isRegularFile(manifest)) return null;
        try {
            String json = Files.readString(manifest);
            return ShaderPack.fromJson(json, dir);
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Pack in '{}' invalid: {}", dir, e.getMessage());
            return null;
        }
    }

    /** Load a pack from a .zip: manifest at the zip root or in a single top folder. */
    private static ShaderPack tryLoadExternalZip(Path zip) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zip.toFile())) {
            String manifestEntry = null;
            String prefix = "";
            var entries = zf.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName().replace('\\', '/');
                if (!n.endsWith("/" + ShaderPack.MANIFEST) && !n.equals(ShaderPack.MANIFEST)) continue;
                String p = n.substring(0, n.length() - ShaderPack.MANIFEST.length());
                if (p.isEmpty()) { manifestEntry = n; prefix = ""; break; }
                if (manifestEntry == null || p.length() < prefix.length()) { manifestEntry = n; prefix = p; }
            }
            if (manifestEntry == null) {
                VoxelRMod.LOGGER.warn("[VoxelR] Pack zip '{}' has no manifest.json", zip);
                return null;
            }
            String json = ShaderPack.readZipText(zf, manifestEntry);
            return ShaderPack.fromJson(json, null, zip, prefix);
        } catch (Exception e) {
            VoxelRMod.LOGGER.warn("[VoxelR] Pack zip '{}' invalid: {}", zip, e.getMessage());
            return null;
        }
    }
}
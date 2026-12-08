package net.balancinglight.voxelr.core.render.shader;

import net.balancinglight.voxelr.VoxelRMod;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL32.*;
import static org.lwjgl.opengl.GL43.*;

/**
 * Thin wrapper around an OpenGL shader program. Handles loading GLSL sources
 * from the mod's resource pack, compilation, linking, and uniform caching.
 */
public final class ShaderProgram {

    private int programId = -1;
    private final String name;
    private final Map<String, Integer> uniformCache = new HashMap<>();

    public ShaderProgram(String name) {
        this.name = name;
    }

    public void link(String vertPath, String fragPath) {
        int vert = compileShader(GL_VERTEX_SHADER,   loadSource(vertPath), vertPath);
        int frag = compileShader(GL_FRAGMENT_SHADER, loadSource(fragPath), fragPath);
        programId = linkProgram(vert, frag);
        glDeleteShader(vert);
        glDeleteShader(frag);
        VoxelRMod.LOGGER.debug("[VoxelR] ShaderProgram '{}' linked (id={})", name, programId);
    }

    /** Link a standalone compute shader program.
     *  @param defines optional "NAME value" pairs injected as #define lines
     *         right after the #version directive, so code paths baked out of
     *         a variant never reach the compiler (dead-code elimination at
     *         parse time instead of runtime uniform branches).
     */
    public void linkCompute(String compPath, String... defines) {
        String source = readResource(compPath);
        if (defines != null && defines.length > 0) {
            source = injectDefines(source, defines);
        }
        linkComputeSource(source);
    }

    /** Link a compute program from an explicit source string (shader-pack
     *  assemblies built at runtime). Uniform binding is the caller's job. */
    public void linkComputeSource(String source) {
        int comp = compileShader(GL_COMPUTE_SHADER, source, name);
        programId = glCreateProgram();
        glAttachShader(programId, comp);
        glLinkProgram(programId);
        if (glGetProgrami(programId, GL_LINK_STATUS) == GL_FALSE) {
            String log = glGetProgramInfoLog(programId);
            glDeleteProgram(programId);
            glDeleteShader(comp);
            throw new RuntimeException("[VoxelR] Compute program link error in '" + name + "':\n" + log);
        }
        glDeleteShader(comp);
        VoxelRMod.LOGGER.debug("[VoxelR] Compute ShaderProgram '{}' linked (id={})", name, programId);
    }

    public static String injectDefines(String source, String... defines) {
        int versionIdx = source.indexOf("#version");
        if (versionIdx < 0) {
            throw new RuntimeException("[VoxelR] Cannot inject defines: no #version directive in source");
        }
        int eol = source.indexOf('\n', versionIdx);
        int insertAt = eol < 0 ? source.length() : eol + 1;
        StringBuilder sb = new StringBuilder(source.length() + 64 * defines.length);
        sb.append(source, 0, insertAt);
        for (String d : defines) {
            sb.append("#define ").append(d).append('\n');
        }
        sb.append(source, insertAt, source.length());
        return sb.toString();
    }

    public void use() {
        glUseProgram(programId);
    }

    public void stop() {
        glUseProgram(0);
    }

    public void setUniform1i(String name, int value) {
        glUniform1i(getUniformLocation(name), value);
    }

    public void setUniform1f(String name, float value) {
        glUniform1f(getUniformLocation(name), value);
    }

    public void setUniform1ui(String name, int value) {
        glUniform1ui(getUniformLocation(name), value);
    }

    public void setUniform2f(String name, float x, float y) {
        glUniform2f(getUniformLocation(name), x, y);
    }

    public void setUniform3f(String name, float x, float y, float z) {
        glUniform3f(getUniformLocation(name), x, y, z);
    }

    public void setUniform4f(String name, float x, float y, float z, float w) {
        glUniform4f(getUniformLocation(name), x, y, z, w);
    }

    public void setUniform3i(String name, int x, int y, int z) {
        glUniform3i(getUniformLocation(name), x, y, z);
    }

    public void setUniform2i(String name, int x, int y) {
        glUniform2i(getUniformLocation(name), x, y);
    }

    public void setUniformMatrix4fv(String name, boolean transpose, float[] matrix) {
        glUniformMatrix4fv(getUniformLocation(name), transpose, matrix);
    }

    public int getUniformLocation(String uName) {
        return uniformCache.computeIfAbsent(uName, k -> glGetUniformLocation(programId, k));
    }

    public void destroy() {
        if (programId >= 0) {
            glDeleteProgram(programId);
            programId = -1;
        }
    }

    private int compileShader(int type, String source, String path) {
        int id = glCreateShader(type);
        glShaderSource(id, source);
        glCompileShader(id);
        if (glGetShaderi(id, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(id);
            glDeleteShader(id);
            throw new RuntimeException("[VoxelR] Shader compile error in '" + path + "':\n" + log);
        }
        return id;
    }

    private int linkProgram(int vert, int frag) {
        int id = glCreateProgram();
        glAttachShader(id, vert);
        glAttachShader(id, frag);
        glLinkProgram(id);
        if (glGetProgrami(id, GL_LINK_STATUS) == GL_FALSE) {
            String log = glGetProgramInfoLog(id);
            glDeleteProgram(id);
            throw new RuntimeException("[VoxelR] Program link error in '" + name + "':\n" + log);
        }
        return id;
    }

    private String loadSource(String resourcePath) {
        return readResource(resourcePath);
    }

    /** Read a UTF-8 text resource ("voxelr:shaders/program/voxel.comp" → classpath). */
    public static String readResource(String resourcePath) {
        String[] parts = resourcePath.split(":");
        String ns = parts[0];
        String path = parts[1];
        String fullPath = "/assets/" + ns + "/" + path;
        try (InputStream is = ShaderProgram.class.getResourceAsStream(fullPath)) {
            if (is == null) throw new IOException("Resource not found: " + fullPath);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("[VoxelR] Failed to load shader source: " + fullPath, e);
        }
    }
}

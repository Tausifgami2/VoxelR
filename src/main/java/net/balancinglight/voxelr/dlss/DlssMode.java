package net.balancinglight.voxelr.dlss;

import java.util.Locale;

/**
 * DLSS quality mode — the Unreal-style {@code EDLSSMode} analogue.
 *
 * <p>Each mode carries two pieces of data:
 * <ul>
 *   <li>{@link #renderScale} — the per-axis internal-resolution scale. The DDA
 *       march is dispatched at {@code native * renderScale}; DLSS reconstructs
 *       native resolution. Pixel cost scales with the square.</li>
 *   <li>{@link #perfQuality} — the raw {@code NVSDK_NGX_PerfQuality_Value}
 *       passed into the NGX feature at creation time.</li>
 * </ul>
 *
 * <p>The integer values mirror {@code nvsdk_ngx_defs.h}:
 * {@code MaxPerf=0, Balanced=1, MaxQuality=2, UltraPerformance=3, DLAA=5}.
 */
public enum DlssMode {
    /** Feature disabled. */
    OFF        ("off",         1.0f,          -1),
    /** Native resolution + temporal AA (no upscale). */
    DLAA       ("dlaa",        1.0f,           5),
    QUALITY    ("quality",     2.0f / 3.0f,    2),
    BALANCED   ("balanced",    0.58f,          1),
    PERFORMANCE("performance", 0.5f,           0),
    ULTRA      ("ultra",       1.0f / 3.0f,    3);

    /** Stable config key (what {@code VoxelRConfig.dlssMode} holds). */
    public final String key;
    /** Internal resolution scale per axis, in (0, 1]. */
    public final float  renderScale;
    /** {@code NVSDK_NGX_PerfQuality_Value}; -1 when the mode is {@link #OFF}. */
    public final int    perfQuality;

    DlssMode(String key, float renderScale, int perfQuality) {
        this.key = key;
        this.renderScale = renderScale;
        this.perfQuality = perfQuality;
    }

    /** True when the mode asks for actual work (anything but {@link #OFF}). */
    public boolean isActive() { return this != OFF; }

    /** Parse a config string; unknown / null falls back to {@link #QUALITY}. */
    public static DlssMode fromKey(String s) {
        if (s == null) return QUALITY;
        String k = s.trim().toLowerCase(Locale.ROOT);
        for (DlssMode m : values()) {
            if (m.key.equals(k)) return m;
        }
        return QUALITY;
    }

    /** Round-trip config string. */
    public String key() { return key; }
}

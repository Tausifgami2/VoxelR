#version 460 core
in vec2 v_ScreenPos;
layout(location = 0) out vec4 fragColor;
uniform sampler2D u_ColorTex;
uniform sampler2D u_DepthTex;
// Output-texel size (1/width, 1/height). Only used when u_Sharpen > 0.
uniform vec2 u_TexelSize;
// Sharpening strength applied to the presented image. 0 disables the extra
// taps entirely (the plain 1:1 blit is used on every non-DLSS path). DLSS's
// own NGX sharpness parameter is deprecated and ignored by modern runtimes, so
// this is what actually crispens the reconstructed image.
uniform float u_Sharpen;
// Debug present mode (see VoxelRenderer.presentComputeDebug):
//   0 = normal color, 2 = motion vectors, 3 = depth. Values 1/4 reuse the
//   normal path (raw color / sharpen-off) and need no special branch here.
uniform int u_DebugMode;

void main() {
    vec2 uv = v_ScreenPos * 0.5 + 0.5;
    vec4 base = textureLod(u_ColorTex, uv, 0.0);
    float depth = textureLod(u_DepthTex, uv, 0.0).r;

    if (u_DebugMode == 2) {
        // Motion vectors, signed: R = +x, G = +y; 0.5 gray means zero motion.
        // A fully static scene must therefore be flat gray (0.5,0.5,0.0).
        vec2 mv = base.xy;
        fragColor = vec4(clamp(mv * 0.02 + 0.5, 0.0, 1.0), 0.0, 1.0);
        gl_FragDepth = 1.0;
        return;
    }
    if (u_DebugMode == 3) {
        fragColor = vec4(vec3(depth), 1.0);
        gl_FragDepth = depth;
        return;
    }

    if (u_Sharpen > 0.0) {
        // 5-tap unsharp mask (4-neighbour low-pass). The NGX sharpness param is
        // deprecated/inert, so this is what crispens the reconstructed image.
        // `strength = u_Sharpen * 2` gives a normalised kernel (centre 1+K,
        // neighbours -K/4) that actually steepens soft edges instead of the
        // near-no-op a plain detail*0.5 mask would be on a soft DLSS output.
        vec3 n = textureLod(u_ColorTex, uv + vec2(0.0, -u_TexelSize.y), 0.0).rgb;
        vec3 s = textureLod(u_ColorTex, uv + vec2(0.0,  u_TexelSize.y), 0.0).rgb;
        vec3 w = textureLod(u_ColorTex, uv + vec2(-u_TexelSize.x, 0.0), 0.0).rgb;
        vec3 e = textureLod(u_ColorTex, uv + vec2( u_TexelSize.x, 0.0), 0.0).rgb;

        float strength = u_Sharpen * 2.0;
        vec3 lowpass = (n + s + w + e) * 0.25;
        vec3 sharp = base.rgb + (base.rgb - lowpass) * strength;

        // Clamp to the local neighbourhood range (plus a small slack) so hard
        // edges sharpen without overshoot/ringing halos.
        vec3 mn = min(min(n, s), min(w, e));
        vec3 mx = max(max(n, s), max(w, e));
        vec3 slack = max((mx - mn) * 0.15, vec3(0.0));
        sharp = clamp(sharp, mn - slack, mx + slack);
        base.rgb = clamp(sharp, vec3(0.0), vec3(1.0));
    }

    fragColor = base;
    gl_FragDepth = depth;
}

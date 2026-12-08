#version 410

in vec2 v_ScreenPos;

layout(location = 0) out vec4 fragColor;

uniform mat4 u_ViewProjection;
uniform mat4 u_InverseViewProjection;
uniform mat4 u_InverseDirProjection;
uniform vec3 u_CameraPos;
uniform int   u_Pass;
uniform sampler2D u_Atlas;
uniform uint u_MaxSlots;
uniform uint u_NumPairs;
uniform usamplerBuffer buf_vd0;
uniform usamplerBuffer buf_vd1;
uniform usamplerBuffer buf_vd2;
uniform usamplerBuffer buf_vd3;
uniform usamplerBuffer buf_vd4;
uniform usamplerBuffer buf_vd5;
uniform usamplerBuffer buf_vd6;
uniform usamplerBuffer buf_vd7;
uniform usamplerBuffer buf_spatialIdx;
uniform samplerBuffer   buf_atlasUVs;
uniform usamplerBuffer  buf_tintType;
uniform usamplerBuffer  buf_chunkColors;
uniform isamplerBuffer   buf_shapeOffsets;
uniform samplerBuffer   buf_shapeData;
uniform usamplerBuffer  buf_occupancyMasks;
uniform usamplerBuffer  buf_skyLight;
uniform usamplerBuffer  buf_blockLight;
uniform usamplerBuffer  buf_lightInfo;

uniform ivec3 u_SpatialOrigin;
uniform ivec3 u_SpatialSize;
const uint EMPTY_KEY   = 0xFFFFFFFFu;

// Vanilla CardinalLighting.DEFAULT in VoxelR face order (WEST,EAST,DOWN,UP,NORTH,SOUTH).
const float FACE_SHADE[6] = float[6](0.6, 0.6, 1.0, 0.5, 0.8, 0.8);

uniform float u_FogFar;
uniform float u_FogNear;
uniform uint  u_HideFog;
uniform uint  u_SmoothLighting;
uniform float u_AmbientLight;
uniform float u_DimAmbient;
uniform float u_SkyFactor;
uniform float u_BlockFactor;
uniform float u_BrightnessFactor;
uniform vec3 u_SkyLightColor;
uniform vec3 u_AmbientColor;
uniform int u_DebugLight;

uint getSlot(ivec3 cell) {
    int cx = cell.x >> 4;
    int cy = cell.y >> 4;
    int cz = cell.z >> 4;
    uint cyBits = uint(cy) & 0x3Fu;
    if (cyBits >= 20u && cyBits <= 59u) return EMPTY_KEY;
    int dx = cx - u_SpatialOrigin.x;
    int dz = cz - u_SpatialOrigin.y;
    int dy = cy - u_SpatialOrigin.z;
    if (dx < 0 || dx >= u_SpatialSize.x || dz < 0 || dz >= u_SpatialSize.y || dy < 0 || dy >= u_SpatialSize.z)
        return EMPTY_KEY;
    uint idx = uint((dx * u_SpatialSize.y + dz) * u_SpatialSize.z + dy);
    uint slot = texelFetch(buf_spatialIdx, int(idx)).x & 0x7FFFFFFFu;
    return slot == 0xFFFFFFFFu ? EMPTY_KEY : slot;
}

uint readBlockId(uint slot, uint i) {
    uint pairIdx  = slot / u_MaxSlots;
    uint slotInPair = slot % u_MaxSlots;
    uint base = slotInPair * 2048u + (i >> 1u);
    uint word;
    if (pairIdx == 0u)      word = texelFetch(buf_vd0, int(base)).x;
    else if (pairIdx == 1u) word = texelFetch(buf_vd1, int(base)).x;
    else if (pairIdx == 2u) word = texelFetch(buf_vd2, int(base)).x;
    else if (pairIdx == 3u) word = texelFetch(buf_vd3, int(base)).x;
    else if (pairIdx == 4u) word = texelFetch(buf_vd4, int(base)).x;
    else if (pairIdx == 5u) word = texelFetch(buf_vd5, int(base)).x;
    else if (pairIdx == 6u) word = texelFetch(buf_vd6, int(base)).x;
    else if (pairIdx == 7u) word = texelFetch(buf_vd7, int(base)).x;
    else return 0u;
    return (i & 1u) == 0u ? (word & 0xFFFFu) : (word >> 16u);
}



bool hitTriangle(vec3 ro, vec3 rd, vec3 v0, vec3 v1, vec3 v2, out float t, out vec2 uv) {
    vec3 e1 = v1 - v0;
    vec3 e2 = v2 - v0;
    vec3 p = cross(rd, e2);
    float det = dot(e1, p);
    if (abs(det) < 1e-10) return false;
    float invDet = 1.0 / det;
    vec3 s = ro - v0;
    float u = dot(s, p) * invDet;
    if (u < 0.0 || u > 1.0) return false;
    vec3 q = cross(s, e1);
    float v = dot(rd, q) * invDet;
    if (v < 0.0 || u + v > 1.0) return false;
    t = dot(e2, q) * invDet;
    uv = vec2(u, v);
    return t > 0.0;
}

// Per-voxel light: reads the vanilla light engine values (sky + block) for
// a block position. Sections without stored data fall back to the section's
// uniform values from the LightInfo word (default: 0 → dark, matching the
// vanilla light engine's semantics for missing data).
float lightCurve(float v) {
    return v / (4.0 - 3.0 * v);
}

vec3 getLightFactor(uint slot, ivec3 cell) {
    if (slot == EMPTY_KEY) return vec3(1.0);
    ivec3 chunkId = cell >> 4;
    int dx = chunkId.x - u_SpatialOrigin.x;
    int dz = chunkId.y - u_SpatialOrigin.y;
    int dy = chunkId.z - u_SpatialOrigin.z;
    if (dx < 0 || dx >= u_SpatialSize.x || dz < 0 || dz >= u_SpatialSize.y || dy < 0 || dy >= u_SpatialSize.z)
        return 1.0;
    uint idx = uint((dx * u_SpatialSize.y + dz) * u_SpatialSize.z + dy);
    uint word = texelFetch(buf_lightInfo, int(idx)).x;

    uint vIdx = uint(((cell.y & 15) << 8) | ((cell.z & 15) << 4) | (cell.x & 15));

    // Debug light zones (F7): color by actual uploaded light values.
    if (u_DebugLight == 1) {
        uint hasSlot = (word >> 8u) & 0xFFFFFFu;
        uint skyU    = word & 0xFu;
        uint blockU  = (word >> 4u) & 0xFu;
        if (((word & 0xC0000000u) != 0u) && hasSlot != 0xFFFFFFu) {
            int base = int(hasSlot * 512u + (vIdx >> 3u));
            int s = 0; int b = 0;
            if ((word & 0x80000000u) != 0u) {
                uint sw = texelFetch(buf_skyLight, base).x;
                s = int((sw >> ((vIdx & 7u) * 4u)) & 0xFu);
            }
            if ((word & 0x40000000u) != 0u) {
                uint bw = texelFetch(buf_blockLight, base).x;
                b = int((bw >> ((vIdx & 7u) * 4u)) & 0xFu);
            }
            if (s != 0 || b != 0) return vec3(0.0, 1.0, 0.0);    // green: real light
            return vec3(0.6, 0.0, 1.0);                          // purple: slot but all zeros
        }
        if (skyU != 0u || blockU != 0u) return vec3(1.0, 0.6, 0.0); // orange: uniform only
        return vec3(1.0, 0.0, 0.0);                                 // red: nothing uploaded
    }
    uint lslot = ((word >> 24u) & 0x3Fu) << 16u | ((word >> 8u) & 0xFFFFu);
    int sky = int(word & 0xFu);
    int block = int((word >> 4u) & 0xFu);
    if (lslot != 0xFFFFFFu) {
        int base = int(lslot * 512u + (vIdx >> 3u));
        if ((word & 0x80000000u) != 0u) {
            uint sw = texelFetch(buf_skyLight, base).x;
            sky = int((sw >> ((vIdx & 7u) * 4u)) & 0xFu);
        }
        if ((word & 0x40000000u) != 0u) {
            uint bw = texelFetch(buf_blockLight, base).x;
            block = int((bw >> ((vIdx & 7u) * 4u)) & 0xFu);
        }
    }
    // Vanilla lightmap replica (LightTexture / lightmap.fsh): warm block-light
    // tint, additive colored sky light, ambient mix, gamma response and the
    // two 4% grey lifts, exactly like vanilla.
    float blockB = lightCurve(float(block) / 15.0) * u_BlockFactor;
    float skyB = lightCurve(float(sky) / 15.0) * u_SkyFactor;
    vec3 col = vec3(blockB,
                    blockB * ((blockB * 0.6 + 0.4) * 0.6 + 0.4),
                    blockB * (blockB * blockB * 0.6 + 0.4));
    col = mix(col, u_AmbientColor, u_DimAmbient);
    col += u_SkyLightColor * skyB;
    col = mix(col, vec3(0.75), 0.04);
    col = clamp(col, 0.0, 1.0);
    float maxComp = max(max(col.r, col.g), col.b);
    if (maxComp > 0.0) {
        float notG = (1.0 - pow(1.0 - maxComp, 4.0)) / maxComp;
        col = mix(col, col * notG, u_BrightnessFactor);
    }
    col = mix(col, vec3(0.75), 0.04);
    return col;
}

// Light for a face: sample the voxel adjacent to the hit face (toward the
// camera). Opaque voxels store 0 light in the engine; vanilla lights each
// face from the visible neighbor voxel instead.
vec3 getFaceLight(uint slot, ivec3 cell, uint face) {
    if (face == 0u) return getLightFactor(slot, cell + ivec3(-1, 0, 0));
    if (face == 1u) return getLightFactor(slot, cell + ivec3( 1, 0, 0));
    if (face == 2u) return getLightFactor(slot, cell + ivec3( 0,-1, 0));
    if (face == 3u) return getLightFactor(slot, cell + ivec3( 0, 1, 0));
    if (face == 4u) return getLightFactor(slot, cell + ivec3( 0, 0,-1));
    return getLightFactor(slot, cell + ivec3( 0, 0, 1));
}

// Vanilla smooth lighting: each face corner takes the max light of the cells
// around that corner (opaque cells store 0, so they contribute nothing, same
// as vanilla's solidity check), then bilinear-blend across the face. Falls
// back to flat light beyond 24 blocks where the gradient is imperceptible.
vec3 cornerLight(uint slot, ivec3 cell, ivec3 n, ivec3 t1, ivec3 t2, int s1, int s2, vec3 flatLight) {
    ivec3 c1 = cell + n + t1 * s1;
    ivec3 c2 = cell + n + t2 * s2;
    return max(max(flatLight, getLightFactor(slot, c1)), max(getLightFactor(slot, c2), getLightFactor(slot, c1 + t2 * s2)));
}

vec3 getFaceLightSmooth(uint slot, ivec3 cell, uint face, vec3 hitPos) {
    if (length(hitPos - u_CameraPos) > 24.0) return getFaceLight(slot, cell, face);
    ivec3 n, t1, t2;
    if (face == 0u)      { n = ivec3(-1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 1u) { n = ivec3( 1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 2u) { n = ivec3(0, -1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 3u) { n = ivec3(0,  1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 4u) { n = ivec3(0, 0, -1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }
    else                 { n = ivec3(0, 0,  1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }
    vec3 flatLight = getFaceLight(slot, cell, face);
    vec3 fp = fract(hitPos);
    vec2 uv = vec2(dot(fp, vec3(t1)), dot(fp, vec3(t2)));
    vec3 l00 = cornerLight(slot, cell, n, t1, t2, -1, -1, flatLight);
    vec3 l10 = cornerLight(slot, cell, n, t1, t2,  1, -1, flatLight);
    vec3 l01 = cornerLight(slot, cell, n, t1, t2, -1,  1, flatLight);
    vec3 l11 = cornerLight(slot, cell, n, t1, t2,  1,  1, flatLight);
    return mix(mix(l00, l10, uv.x), mix(l01, l11, uv.x), uv.y);
}

void main() {
    vec4 clipNear = u_InverseDirProjection * vec4(v_ScreenPos, -1.0, 1.0);
    vec3 worldNear = clipNear.xyz / clipNear.w;
    vec3 rayDir = normalize(worldNear);
    vec3 pos = u_CameraPos;

    ivec3 cell = ivec3(floor(pos));

    ivec3 step = ivec3(sign(rayDir));
    vec3 tDelta = abs(1.0 / rayDir);
    vec3 tMax;
    tMax.x = (step.x > 0 ? (float(cell.x) + 1.0 - pos.x) : (pos.x - float(cell.x))) * tDelta.x;
    tMax.y = (step.y > 0 ? (float(cell.y) + 1.0 - pos.y) : (pos.y - float(cell.y))) * tDelta.y;
    tMax.z = (step.z > 0 ? (float(cell.z) + 1.0 - pos.z) : (pos.z - float(cell.z))) * tDelta.z;

    float t = 0.0;
    uint lastFace = 0u;



    float maxDist = u_FogFar;
    uint maxSteps = uint(max(maxDist * 2.0, 64.0));
    if (rayDir.y > 0.0) {
        float yDist = max(320.0, u_CameraPos.y + 64.0) - u_CameraPos.y;
        if (yDist > 0.0) {
            uint ySteps = uint(yDist * 1.732 / max(rayDir.y, 0.0001) + 16.0);
            if (ySteps < maxSteps) maxSteps = ySteps;
        }
    } else if (rayDir.y < 0.0) {
        float yDist = u_CameraPos.y + 64.0;
        if (yDist > 0.0) {
            uint ySteps = uint(yDist * 1.732 / max(-rayDir.y, 0.0001) + 16.0);
            if (ySteps < maxSteps) maxSteps = ySteps;
        }
    }
    ivec3 curChunk = ivec3(-999);
    uint curSlot = EMPTY_KEY;
    uint curMaskLo = 0u, curMaskHi = 0u;

    bool hitWater = false;
    vec3 waterCol = vec3(0.0);
    float waterAlpha = 0.0;
    float waterDepth = 0.0;


    for (uint i = 0u; i < maxSteps; i++) {
        if (t > maxDist) break;
        if (cell.y > max(320, int(u_CameraPos.y) + 64) || cell.y < -64) break;
        ivec3 chunkId = cell >> 4;
        if (any(notEqual(chunkId, curChunk))) {
            curChunk = chunkId;
            curSlot = getSlot(cell);
            if (curSlot != EMPTY_KEY) {
                curMaskLo = texelFetch(buf_occupancyMasks, int(curSlot * 2u)).x;
                curMaskHi = texelFetch(buf_occupancyMasks, int(curSlot * 2u + 1u)).x;
            }
        }

        if (curSlot == EMPTY_KEY) {
            ivec3 co = cell & ~15;
            ivec3 ce = co + 16;

            float dx = step.x > 0 ? float(ce.x - cell.x - 1) : float(cell.x - co.x);
            float dy = step.y > 0 ? float(ce.y - cell.y - 1) : float(cell.y - co.y);
            float dz = step.z > 0 ? float(ce.z - cell.z - 1) : float(cell.z - co.z);

            float tExitX = tMax.x + tDelta.x * dx;
            float tExitY = tMax.y + tDelta.y * dy;
            float tExitZ = tMax.z + tDelta.z * dz;

            float tExit = min(min(tExitX, tExitY), tExitZ);
            t = tExit + 1e-4;
            vec3 newPos = pos + rayDir * t;
            cell = ivec3(floor(newPos));

            tMax.x = (step.x > 0 ? (float(cell.x) + 1.0 - newPos.x) : (newPos.x - float(cell.x))) * tDelta.x + t;
            tMax.y = (step.y > 0 ? (float(cell.y) + 1.0 - newPos.y) : (newPos.y - float(cell.y))) * tDelta.y + t;
            tMax.z = (step.z > 0 ? (float(cell.z) + 1.0 - newPos.z) : (newPos.z - float(cell.z))) * tDelta.z + t;

            if (tExitX <= tExitY && tExitX <= tExitZ) lastFace = step.x > 0 ? 1u : 0u;
            else if (tExitY <= tExitZ)                lastFace = step.y > 0 ? 3u : 2u;
            else                                       lastFace = step.z > 0 ? 5u : 4u;

            curChunk = ivec3(-999);
            continue;
        }

        // 4^3 empty skip
        {
            int sx = (cell.x & 15) / 4;
            int sy = (cell.y & 15) / 4;
            int sz = (cell.z & 15) / 4;
            uint subIdx = uint(sy * 16 + sz * 4 + sx);
            uint word = subIdx < 32u ? curMaskLo : curMaskHi;
            uint bit = word >> (subIdx & 31u);
            if ((bit & 1u) == 0u) {
                ivec3 subStart = cell & ~3;
                ivec3 subEnd = subStart + 4;

                float dx = step.x > 0 ? float(subEnd.x - cell.x - 1) : float(cell.x - subStart.x);
                float dy = step.y > 0 ? float(subEnd.y - cell.y - 1) : float(cell.y - subStart.y);
                float dz = step.z > 0 ? float(subEnd.z - cell.z - 1) : float(cell.z - subStart.z);

                float tExitX = tMax.x + tDelta.x * dx;
                float tExitY = tMax.y + tDelta.y * dy;
                float tExitZ = tMax.z + tDelta.z * dz;

                float tExit = min(min(tExitX, tExitY), tExitZ);
                t = tExit + 1e-4;
                vec3 newPos = pos + rayDir * t;
                cell = ivec3(floor(newPos));

                tMax.x = (step.x > 0 ? (float(cell.x) + 1.0 - newPos.x) : (newPos.x - float(cell.x))) * tDelta.x + t;
                tMax.y = (step.y > 0 ? (float(cell.y) + 1.0 - newPos.y) : (newPos.y - float(cell.y))) * tDelta.y + t;
                tMax.z = (step.z > 0 ? (float(cell.z) + 1.0 - newPos.z) : (newPos.z - float(cell.z))) * tDelta.z + t;

                if (tExitX <= tExitY && tExitX <= tExitZ) lastFace = step.x > 0 ? 1u : 0u;
                else if (tExitY <= tExitZ)                lastFace = step.y > 0 ? 3u : 2u;
                else                                       lastFace = step.z > 0 ? 5u : 4u;

                curChunk = ivec3(-999);
                continue;
            }
        }

        uint bi = 0u;
        {
            int lx = cell.x & 15;
            int ly = cell.y & 15;
            int lz = cell.z & 15;
            uint idx = uint((ly << 8) | (lz << 4) | lx);
            bi = readBlockId(curSlot, idx);
        }

        if (bi != 0u && texelFetch(buf_shapeOffsets, int(bi)).x == -1) {
            uint tt = texelFetch(buf_tintType, int(bi)).x & 0xFFu;
            
            if (tt == 3u) {
                if (!hitWater) {
                    uint atlasFace = lastFace ^ 1u;
                    vec4 uvRect = texelFetch(buf_atlasUVs, int(bi * 6u + atlasFace));
                    vec3 hitPos = pos + rayDir * t;
                    vec3 fp = fract(hitPos);
                    vec2 uv;
                    if (lastFace == 0u || lastFace == 1u) {
                        uv = vec2(fp.z, fp.y);
                    } else if (lastFace == 2u || lastFace == 3u) {
                        uv = vec2(fp.x, fp.z);
                    } else {
                        uv = vec2(fp.x, fp.y);
                    }
                    vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, uv.x),
                        (lastFace == 0u || lastFace == 1u || lastFace == 4u || lastFace == 5u)
                        ? mix(uvRect.w, uvRect.z, uv.y)
                        : mix(uvRect.z, uvRect.w, uv.y));
                    vec4 texColor = texture(u_Atlas, atlasUv);

                    vec3 depthPos = pos + rayDir * t;
                    vec4 clipPos = u_ViewProjection * vec4(depthPos, 1.0);

                    float shade = FACE_SHADE[lastFace];
                    vec3 col = texColor.rgb * shade;

                    uint base = curSlot * 4u;
                    uint pk = texelFetch(buf_chunkColors, int(base + 2u)).x;
                    vec3 tintColor = vec3(
                        float((pk >> 11) & 0x1Fu) / 31.0,
                        float((pk >> 5)  & 0x3Fu) / 63.0,
                        float( pk        & 0x1Fu) / 31.0
                    );
                    col *= tintColor;

                    float dist = length(hitPos - u_CameraPos);
                    if (u_HideFog == 0u) {
                        float fog = clamp((dist - u_FogNear) / max(u_FogFar - u_FogNear, 1.0), 0.0, 1.0);
                        vec3 fogColor = mix(vec3(0.05, 0.05, 0.15), vec3(0.63, 0.73, 0.92), u_AmbientLight);
                        col = mix(col, fogColor, fog * fog);
                    }

                    col *= getLightFactor(curSlot, cell);
                    waterCol = col;
                    waterAlpha = max(texColor.a, 0.3);
                    waterDepth = clipPos.z / clipPos.w * 0.5 + 0.5;
                    hitWater = true;
                }
            } else {
                uint atlasFace = lastFace ^ 1u;
                vec4 uvRect = texelFetch(buf_atlasUVs, int(bi * 6u + atlasFace));
                vec3 hitPos = pos + rayDir * t;
                vec3 fp = fract(hitPos);
                vec2 uv;
                if (lastFace == 0u || lastFace == 1u) {
                    uv = vec2(fp.z, fp.y);
                } else if (lastFace == 2u || lastFace == 3u) {
                    uv = vec2(fp.x, fp.z);
                } else {
                    uv = vec2(fp.x, fp.y);
                }
                vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, uv.x),
                    (lastFace == 0u || lastFace == 1u || lastFace == 4u || lastFace == 5u)
                    ? mix(uvRect.w, uvRect.z, uv.y)
                    : mix(uvRect.z, uvRect.w, uv.y));
                vec4 texColor = texture(u_Atlas, atlasUv);

                if (u_Pass == 0 && texColor.a >= 0.5) {
                    vec3 depthPos = pos + rayDir * t;
                    vec4 clipPos = u_ViewProjection * vec4(depthPos, 1.0);
                    gl_FragDepth = clipPos.z / clipPos.w * 0.5 + 0.5;

                    float shade = FACE_SHADE[lastFace];
                    vec3 col = texColor.rgb * shade;

                    uint tt = texelFetch(buf_tintType, int(bi)).x & 0xFFu;
                    if (tt != 0u) {
                        uint base = curSlot * 4u;
                        uint pk;
                        if ((texelFetch(buf_tintType, int(bi)).x & 0x200u) != 0u) pk = (texelFetch(buf_tintType, int(bi)).x >> 16u) & 0xFFFFu; else if (tt == 1u)      pk = texelFetch(buf_chunkColors, int(base + 1u)).x;
                        else if (tt == 2u) pk = texelFetch(buf_chunkColors, int(base)).x;
                        else if (tt == 3u) pk = texelFetch(buf_chunkColors, int(base + 2u)).x;
                        else               pk = texelFetch(buf_chunkColors, int(base + 3u)).x;
                        vec3 tintColor = vec3(
                            float((pk >> 11) & 0x1Fu) / 31.0,
                            float((pk >> 5)  & 0x3Fu) / 63.0,
                            float( pk        & 0x1Fu) / 31.0
                        );
                        if (tt == 1u && (lastFace == 0u || lastFace == 1u || lastFace == 4u || lastFace == 5u)) {
                            float t = smoothstep(0.7, 0.95, uv.y);
                            col *= mix(vec3(1.0), tintColor, t);
                        } else {
                            col *= tintColor;
                        }
                    }

                    float dist = length(hitPos - u_CameraPos);
                    if (u_HideFog == 0u) {
                        float fog = clamp((dist - u_FogNear) / max(u_FogFar - u_FogNear, 1.0), 0.0, 1.0);
                        vec3 fogColor = mix(vec3(0.05, 0.05, 0.15), vec3(0.63, 0.73, 0.92), u_AmbientLight);
                        col = mix(col, fogColor, fog * fog);
                    }

                    col *= u_SmoothLighting == 1u
                        ? getFaceLightSmooth(curSlot, cell, lastFace ^ 1u, hitPos)
                        : getFaceLight(curSlot, cell, lastFace ^ 1u);
                    if (u_DebugLight == 1) col = getFaceLight(curSlot, cell, lastFace ^ 1u);
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, 1.0);
                    return;
                }
                if (u_Pass == 1 && texColor.a < 0.5) {
                    float shade = FACE_SHADE[lastFace];
                    vec3 col = texColor.rgb * shade;
                    vec3 depthPos2 = pos + rayDir * t;
                    vec4 clipPos2 = u_ViewProjection * vec4(depthPos2, 1.0);
                    gl_FragDepth = clipPos2.z / clipPos2.w * 0.5 + 0.5;
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, texColor.a);
                    return;
                }
            }
        }
        else if (texelFetch(buf_shapeOffsets, int(bi)).x >= 0) { // Slabs, stairs
            if (u_Pass == 1) {
            } else {
            int shapeOff = texelFetch(buf_shapeOffsets, int(bi)).x;
            float numAABBs_f = texelFetch(buf_shapeData, shapeOff).x;
            int numAABBs = int(numAABBs_f + 0.5);
            int dataOff = shapeOff + 1;

            float tExit = min(min(tMax.x, tMax.y), tMax.z);
            vec3 ro = pos + rayDir * t;
            vec3 rd = rayDir;
            vec3 voxOrigin = vec3(float(cell.x), float(cell.y), float(cell.z));
            vec3 invDir = 1.0 / max(abs(rd), 1e-10) * vec3(
                rd.x >= 0.0 ? 1.0 : -1.0,
                rd.y >= 0.0 ? 1.0 : -1.0,
                rd.z >= 0.0 ? 1.0 : -1.0
            );

            float bestT = 1e10;
            int bestFace = -1;
            vec2 bestUV = vec2(0.0);
            vec3 bestHitWorld = vec3(0.0);

            for (int ai = 0; ai < numAABBs; ai++) {
                vec3 boxMin = vec3(texelFetch(buf_shapeData, dataOff).x,
                                   texelFetch(buf_shapeData, dataOff+1).x,
                                   texelFetch(buf_shapeData, dataOff+2).x);
                vec3 boxMax = vec3(texelFetch(buf_shapeData, dataOff+3).x,
                                   texelFetch(buf_shapeData, dataOff+4).x,
                                   texelFetch(buf_shapeData, dataOff+5).x);
                int faceMask = int(texelFetch(buf_shapeData, dataOff+6).x + 0.5);
                dataOff += 7;

                vec3 aMin = voxOrigin + boxMin;
                vec3 aMax = voxOrigin + boxMax;

                vec3 t1 = (aMin - ro) * invDir;
                vec3 t2 = (aMax - ro) * invDir;
                vec3 tminV = min(t1, t2);
                vec3 tmaxV = max(t1, t2);
                float tNear = max(max(tminV.x, tminV.y), tminV.z);
                float tFar = min(min(tmaxV.x, tmaxV.y), tmaxV.z);

                if (tNear < tFar && tFar > 0.0 && tNear < tExit && tNear < bestT) {
                    float tHit = max(tNear, 0.0);

                    int axis = 0;
                    float bestDist = abs(tNear - tminV.x);
                    if (abs(tNear - tminV.y) < bestDist) { axis = 1; bestDist = abs(tNear - tminV.y); }
                    if (abs(tNear - tminV.z) < bestDist) { axis = 2; }

                    int face = rd[axis] > 0.0 ? (axis * 2) : (axis * 2 + 1);

                    if ((faceMask & (1 << face)) == 0) continue;

                    vec3 hitWorld = ro + rd * tHit;
                    vec3 hitLocal = hitWorld - voxOrigin;

                    vec2 uv;
                    if (face == 0 || face == 1) {
                        uv = vec2(hitLocal.z, hitLocal.y);
                    } else if (face == 2 || face == 3) {
                        uv = vec2(hitLocal.x, hitLocal.z);
                    } else {
                        uv = vec2(hitLocal.x, hitLocal.y);
                    }

                    bestT = tHit;
                    bestFace = face;
                    bestUV = uv;
                    bestHitWorld = hitWorld;
                }
            }

            if (bestFace >= 0) {
                uint atlasFace = uint(bestFace);
                vec4 uvRect = texelFetch(buf_atlasUVs, int(bi * 6u + atlasFace));
                vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, bestUV.x),
                                    (bestFace == 0 || bestFace == 1 || bestFace == 4 || bestFace == 5)
                                    ? mix(uvRect.w, uvRect.z, bestUV.y)
                                    : mix(uvRect.z, uvRect.w, bestUV.y));
                vec4 texColor = texture(u_Atlas, atlasUv);

                if (u_Pass == 0 && texColor.a >= 0.5) {
                    vec4 clipPos = u_ViewProjection * vec4(bestHitWorld, 1.0);
                    gl_FragDepth = clipPos.z / clipPos.w * 0.5 + 0.5;

                    float shade = FACE_SHADE[bestFace ^ 1];
                    vec3 col = texColor.rgb * shade;

                    uint tt = texelFetch(buf_tintType, int(bi)).x & 0xFFu;
                    if (tt != 0u) {
                        uint base = curSlot * 4u;
                        uint pk;
                        if ((texelFetch(buf_tintType, int(bi)).x & 0x200u) != 0u) pk = (texelFetch(buf_tintType, int(bi)).x >> 16u) & 0xFFFFu; else if (tt == 1u)      pk = texelFetch(buf_chunkColors, int(base + 1u)).x;
                        else if (tt == 2u) pk = texelFetch(buf_chunkColors, int(base)).x;
                        else if (tt == 3u) pk = texelFetch(buf_chunkColors, int(base + 2u)).x;
                        else               pk = texelFetch(buf_chunkColors, int(base + 3u)).x;
                        vec3 tintColor = vec3(
                            float((pk >> 11) & 0x1Fu) / 31.0,
                            float((pk >> 5)  & 0x3Fu) / 63.0,
                            float( pk        & 0x1Fu) / 31.0
                        );
                        col *= tintColor;
                    }

                    float dist = length(bestHitWorld - u_CameraPos);
                    if (u_HideFog == 0u) {
                        float fog = clamp((dist - u_FogNear) / max(u_FogFar - u_FogNear, 1.0), 0.0, 1.0);
                        vec3 fogColor = mix(vec3(0.05, 0.05, 0.15), vec3(0.63, 0.73, 0.92), u_AmbientLight);
                        col = mix(col, fogColor, fog * fog);
                    }

                    col *= u_SmoothLighting == 1u
                        ? getFaceLightSmooth(curSlot, cell, uint(bestFace), bestHitWorld)
                        : getFaceLight(curSlot, cell, uint(bestFace));
                    if (u_DebugLight == 1) col = getFaceLight(curSlot, cell, uint(bestFace));
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, 1.0);
                    return;
                }
                if (u_Pass == 1 && texColor.a < 0.5) {
                    float shade = FACE_SHADE[bestFace ^ 1];
                    vec3 col = texColor.rgb * shade;
                    vec4 clipPos2 = u_ViewProjection * vec4(bestHitWorld, 1.0);
                    gl_FragDepth = clipPos2.z / clipPos2.w * 0.5 + 0.5;
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, texColor.a);
                    return;
                }
            }
            }
        }
        else if (texelFetch(buf_shapeOffsets, int(bi)).x < -1) { // Mesh blocks (plants)
            int triOff = (-texelFetch(buf_shapeOffsets, int(bi)).x) - 2;
            float numTris_f = texelFetch(buf_shapeData, triOff).x;
            int numTris = int(-numTris_f + 0.5);
            int dataOff = triOff + 1;

            float tExit = min(min(tMax.x, tMax.y), tMax.z);
            vec3 ro = pos + rayDir * t;
            vec3 rd = rayDir;
            vec3 voxOrigin = vec3(float(cell.x), float(cell.y), float(cell.z));

            uint seed = uint(cell.x) * 374761393u + uint(cell.y) * 668265263u + uint(cell.z) * 1274126177u;
            seed = (seed ^ (seed >> 13u)) * 1274126177u;
            vec2 off = vec2(float(seed & 0xFFu), float((seed >> 8u) & 0xFFu)) / 255.0 * 0.24 - 0.12;
            voxOrigin += vec3(off.x, 0.0, off.y);

            vec3 localRo = ro - voxOrigin;

            float bestT = 1e10;
            vec2 bestUV = vec2(0.0);
            vec3 bestHitWorld = vec3(0.0);
            bool gotHit = false;

            for (int ti = 0; ti < numTris; ti++) {
                vec3 v0 = vec3(texelFetch(buf_shapeData, dataOff).x,
                               texelFetch(buf_shapeData, dataOff+1).x,
                               texelFetch(buf_shapeData, dataOff+2).x);
                vec2 uv0 = vec2(texelFetch(buf_shapeData, dataOff+3).x,
                                texelFetch(buf_shapeData, dataOff+4).x);
                vec3 v1 = vec3(texelFetch(buf_shapeData, dataOff+5).x,
                               texelFetch(buf_shapeData, dataOff+6).x,
                               texelFetch(buf_shapeData, dataOff+7).x);
                vec2 uv1 = vec2(texelFetch(buf_shapeData, dataOff+8).x,
                                texelFetch(buf_shapeData, dataOff+9).x);
                vec3 v2 = vec3(texelFetch(buf_shapeData, dataOff+10).x,
                               texelFetch(buf_shapeData, dataOff+11).x,
                               texelFetch(buf_shapeData, dataOff+12).x);
                vec2 uv2 = vec2(texelFetch(buf_shapeData, dataOff+13).x,
                                texelFetch(buf_shapeData, dataOff+14).x);
                dataOff += 15;

                float tTri;
                vec2 bary;
                if (hitTriangle(localRo, rd, v0, v1, v2, tTri, bary) && tTri < tExit && tTri < bestT) {
                    vec2 baryUv = uv0 + (uv1 - uv0) * bary.x + (uv2 - uv0) * bary.y;
                    vec4 uvRect = texelFetch(buf_atlasUVs, int(bi * 6u));
                    vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, baryUv.x),
                                        mix(uvRect.w, uvRect.z, baryUv.y));
                    vec4 texel = texture(u_Atlas, atlasUv);
                    if (u_Pass == 0) {
                        if (texel.a >= 0.5) {
                            bestT = tTri;
                            bestUV = baryUv;
                            bestHitWorld = ro + rd * tTri;
                            texColor = texel;
                            gotHit = true;
                        }
                    } else {
                        bestT = tTri;
                        bestUV = baryUv;
                        bestHitWorld = ro + rd * tTri;
                        texColor = texel;
                        gotHit = true;
                    }
                }
            }

            if (gotHit) {
                vec4 clipPos = u_ViewProjection * vec4(bestHitWorld, 1.0);
                gl_FragDepth = clipPos.z / clipPos.w * 0.5 + 0.5;

                if (u_Pass == 0) {
                    float shade = 0.8;
                    vec3 col = texColor.rgb * shade;

                    uint tt = texelFetch(buf_tintType, int(bi)).x & 0xFFu;
                    if (tt != 0u) {
                        uint base = curSlot * 4u;
                        uint pk;
                        if ((texelFetch(buf_tintType, int(bi)).x & 0x200u) != 0u) pk = (texelFetch(buf_tintType, int(bi)).x >> 16u) & 0xFFFFu; else if (tt == 1u)      pk = texelFetch(buf_chunkColors, int(base + 1u)).x;
                        else if (tt == 2u) pk = texelFetch(buf_chunkColors, int(base)).x;
                        else if (tt == 3u) pk = texelFetch(buf_chunkColors, int(base + 2u)).x;
                        else               pk = texelFetch(buf_chunkColors, int(base + 3u)).x;
                        vec3 tintColor = vec3(
                            float((pk >> 11) & 0x1Fu) / 31.0,
                            float((pk >> 5)  & 0x3Fu) / 63.0,
                            float( pk        & 0x1Fu) / 31.0
                        );
                        col *= tintColor;
                    }

                    float dist = length(bestHitWorld - u_CameraPos);
                    if (u_HideFog == 0u) {
                        float fog = clamp((dist - u_FogNear) / max(u_FogFar - u_FogNear, 1.0), 0.0, 1.0);
                        vec3 fogColor = mix(vec3(0.05, 0.05, 0.15), vec3(0.63, 0.73, 0.92), u_AmbientLight);
                        col = mix(col, fogColor, fog * fog);
                    }

                    col *= getLightFactor(curSlot, cell);
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, 1.0);
                    return;
                } else if (u_Pass == 1 && texColor.a < 0.5) {
                    float shade = 0.8;
                    vec3 col = texColor.rgb * shade;
                    if (hitWater) { col = mix(col, waterCol, waterAlpha); }
                    fragColor = vec4(col, texColor.a);
                    return;
                }
            }
        }

        if (tMax.x < tMax.y) {
            if (tMax.x < tMax.z) {
                t = tMax.x;
                cell.x += step.x;
                tMax.x += tDelta.x;
                lastFace = step.x > 0 ? 1u : 0u;
            } else {
                t = tMax.z;
                cell.z += step.z;
                tMax.z += tDelta.z;
                lastFace = step.z > 0 ? 5u : 4u;
            }
        } else {
            if (tMax.y < tMax.z) {
                t = tMax.y;
                cell.y += step.y;
                tMax.y += tDelta.y;
                lastFace = step.y > 0 ? 3u : 2u;
            } else {
                t = tMax.z;
                cell.z += step.z;
                tMax.z += tDelta.z;
                lastFace = step.z > 0 ? 5u : 4u;
            }
        }
    }

    if (u_Pass == 1) {
        discard;
    }

    if (hitWater) {
        gl_FragDepth = waterDepth;
        vec3 fogColor = mix(vec3(0.02, 0.02, 0.08), vec3(0.63, 0.73, 0.92), clamp(u_AmbientLight * 1.5, 0.0, 1.0));
        fragColor = vec4(mix(fogColor, waterCol, waterAlpha), 1.0);
    } else {
        gl_FragDepth = 1.0;
        vec3 fogColor = mix(vec3(0.02, 0.02, 0.08), vec3(0.63, 0.73, 0.92), clamp(u_AmbientLight * 1.5, 0.0, 1.0));
        fragColor = vec4(fogColor, 0.0);
    }
}

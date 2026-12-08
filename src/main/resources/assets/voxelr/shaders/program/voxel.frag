#version 460 core

in vec2 v_ScreenPos;

layout(location = 0) out vec4 fragColor;

uniform mat4 u_ViewProjection;
uniform mat4 u_InverseViewProjection;
uniform mat4 u_InverseDirProjection;
uniform vec3 u_CameraPos;
uniform sampler2D u_Atlas;
uniform uint u_MaxSlots;
uniform uint u_TintBase;   // first uint of the baked biome-tint region
uniform uint u_TintN;      // side of the chunk-column tint table
uniform uint u_WaterBlockId;

layout(std430, binding = 0) readonly buffer VoxelData0 { uint vd0[]; };
layout(std430, binding = 2) readonly buffer VoxelData1 { uint vd1[]; };
layout(std430, binding = 10) readonly buffer VoxelData2  { uint vd2[]; };
layout(std430, binding = 11) readonly buffer VoxelData3  { uint vd3[]; };
layout(std430, binding = 12) readonly buffer VoxelData4  { uint vd4[]; };
layout(std430, binding = 13) readonly buffer VoxelData5  { uint vd5[]; };
layout(std430, binding = 14) readonly buffer VoxelData6  { uint vd6[]; };
layout(std430, binding = 15) readonly buffer VoxelData7  { uint vd7[]; };
layout(std430, binding = 3) readonly buffer SpatialIndex {
    uint spatialIdx[];
};
layout(std430, binding = 4) readonly buffer AtlasUV {
    vec4 atlasUVs[];
};
layout(std430, binding = 5) readonly buffer TintType {
    uint tintType[];
};
layout(std430, binding = 6) readonly buffer ChunkColors {
    uint chunkColors[];
};
layout(std430, binding = 7) readonly buffer ShapeOffsets {
    int shapeOffsets[];
};
layout(std430, binding = 8) readonly buffer ShapeData {
    float shapeData[];
};
layout(std430, binding = 9) readonly buffer OccupancyMasks {
    uint occupancyMasks[];
};
// Light data via buffer textures: fragment stage uses texture units 16-18,
// compute stage uses 1-3 (both stages are limited to 16 bindable SSBOs on
// NVIDIA, so no SSBOs are used for light data anywhere).
uniform usamplerBuffer buf_skyLight;
uniform usamplerBuffer buf_blockLight;
uniform usamplerBuffer buf_lightInfo;

uniform ivec3 u_SpatialOrigin;
uniform ivec3 u_SpatialSize;
const uint EMPTY_KEY   = 0xFFFFFFFFu;

// Vanilla CardinalLighting.DEFAULT in VoxelR face order (WEST,EAST,DOWN,UP,NORTH,SOUTH).
const float FACE_SHADE[6] = float[6](0.6, 0.6, 1.0, 0.5, 0.8, 0.8);

// Baked biome tint helpers (mirror of voxel.comp). Class order:
// 0 foliage, 1 grass, 2 water, 3 dry foliage.
vec3 unpack565(uint pk) {
    return vec3(
        float((pk >> 11) & 0x1Fu) / 31.0,
        float((pk >> 5)  & 0x3Fu) / 63.0,
        float( pk        & 0x1Fu) / 31.0
    );
}

uint posMod(int v, int n) {
    int r = v % n;
    return uint(r < 0 ? r + n : r);
}

// Per-block tint, stored once per chunk column in a modulo-indexed table.
uint tintPkClass(uint slot, ivec3 bp, uint cls) {
    int n = int(u_TintN);
    uint mx = posMod(bp.x >> 4, n);
    uint mz = posMod(bp.z >> 4, n);
    uint lx = uint(bp.x & 15);
    uint lz = uint(bp.z & 15);
    uint colBase = (mz * u_TintN + mx) * 512u;
    uint word = chunkColors[u_TintBase + colBase + (lz * 16u + lx) * 2u + (cls >> 1u)];
    uint pk = (word >> ((cls & 1u) * 16u)) & 0xFFFFu;
    if (pk == 0u) {
        // Not uploaded yet: fall back to the per-section colour. The per-section
        // layout is [0]=foliage, [1]=grass, [2]=water, [3]=dry, identical to the
        // tint class indices, so it is a straight base + cls.
        uint base = slot * 4u;
        pk = chunkColors[base + cls];
    }
    return pk;
}

uint tintPk(uint slot, ivec3 bp, uint tt, uint bi) {
    if ((tintType[bi] & 0x200u) != 0u) return (tintType[bi] >> 16u) & 0xFFFFu;
    uint cls = (tt == 1u) ? 1u : (tt == 2u) ? 0u : (tt == 3u) ? 2u : 3u;
    return tintPkClass(slot, bp, cls);
}

uniform float u_FogFar;
uniform float u_FogNear;
uniform uint  u_HideFog;
// Vanilla fog parity (see voxel.comp).
uniform vec4  u_FogColor;
uniform float u_FogEnvStart;
uniform float u_FogEnvEnd;
uniform float u_FogRenderStart;
uniform float u_FogRenderEnd;
uniform vec4  u_GrassOverlay;
uniform uint  u_SmoothLighting;
uniform float u_AmbientLight;
uniform float u_DimAmbient;
uniform float u_SkyFactor;
uniform float u_BlockFactor;
uniform float u_BrightnessFactor;
uniform vec3 u_SkyLightColor;
uniform vec3 u_AmbientColor;
uniform int u_DebugLight;

// Vanilla fog (fog.glsl): max of a spherical environmental term and a
// cylindrical render-distance term, mixed with FogColor premultiplied by alpha.
float fogLinear(float d, float start, float end) {
    if (d <= start) return 0.0;
    if (d >= end) return 1.0;
    return (d - start) / max(end - start, 1e-6);
}

vec3 applyVanillaFog(vec3 col, vec3 worldPos) {
    vec3 delta = worldPos - u_CameraPos;
    float spherical = length(delta);
    float cylindrical = max(length(delta.xz), abs(delta.y));
    float env = fogLinear(spherical, u_FogEnvStart, u_FogEnvEnd);
    // No cap; the host stretches the range to VoxelR's view distance (see
    // voxel.comp) so the haze ramps smoothly instead of flattening.
    float fogValue = max(env, fogLinear(cylindrical, u_FogRenderStart, u_FogRenderEnd));
    return mix(col, u_FogColor.rgb, clamp(fogValue, 0.0, 1.0) * u_FogColor.a);
}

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
    uint slot = spatialIdx[idx] & 0x7FFFFFFFu;
    return slot == 0xFFFFFFFFu ? EMPTY_KEY : slot;
}

// SSBO read
uint readBlockId(uint slot, uint i) {
    uint pairIdx  = slot / u_MaxSlots;
    uint slotInPair = slot % u_MaxSlots;
    uint base = slotInPair * 2048u + (i >> 1u);
    uint word;
    if (pairIdx == 0u)      word = vd0[base];
    else if (pairIdx == 1u) word = vd1[base];
    else if (pairIdx == 2u) word = vd2[base];
    else if (pairIdx == 3u) word = vd3[base];
    else if (pairIdx == 4u) word = vd4[base];
    else if (pairIdx == 5u) word = vd5[base];
    else if (pairIdx == 6u) word = vd6[base];
    else if (pairIdx == 7u) word = vd7[base];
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

// ---------------------------------------------------------------------------
// Per-voxel light: reads the vanilla light engine values (sky + block) for
// a block position. Sections without stored data fall back to the section's
// uniform values from the LightInfo word (default: 0 → dark, matching the
// vanilla light engine's semantics for missing data).
// ---------------------------------------------------------------------------
float lightCurve(float v) {
    return v / (4.0 - 3.0 * v);
}

vec3 readLight(ivec3 bp) {
    ivec3 chunkId = bp >> 4;
    int cx = chunkId.x; int cy = chunkId.y; int cz = chunkId.z;
    int dx = cx - u_SpatialOrigin.x;
    int dz = cz - u_SpatialOrigin.y;
    int dy = cy - u_SpatialOrigin.z;
    if (dx < 0 || dx >= u_SpatialSize.x || dz < 0 || dz >= u_SpatialSize.y || dy < 0 || dy >= u_SpatialSize.z)
        return vec3(1.0);

    uint idx = uint((dx * u_SpatialSize.y + dz) * u_SpatialSize.z + dy);
    uint word = texelFetch(buf_lightInfo, int(idx)).x;

    uint vIdx = uint(((bp.y & 15) << 8) | ((bp.z & 15) << 4) | (bp.x & 15));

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

    uint slot = ((word >> 24u) & 0x3Fu) << 16u | ((word >> 8u) & 0xFFFFu);
    int sky = int(word & 0xFu);
    int block = int((word >> 4u) & 0xFu);
    if (slot != 0xFFFFFFu) {
        int base = int(slot * 512u + (vIdx >> 3u));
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
vec3 readFaceLight(ivec3 cell, uint face) {
    if (face == 0u) return readLight(cell + ivec3(-1, 0, 0));
    if (face == 1u) return readLight(cell + ivec3( 1, 0, 0));
    if (face == 2u) return readLight(cell + ivec3( 0,-1, 0));
    if (face == 3u) return readLight(cell + ivec3( 0, 1, 0));
    if (face == 4u) return readLight(cell + ivec3( 0, 0,-1));
    return readLight(cell + ivec3( 0, 0, 1));
}

// Vanilla smooth lighting: each face corner takes the max light of the cells
// around that corner (opaque cells store 0, so they contribute nothing, same
// as vanilla's solidity check), then bilinear-blend across the face. Falls
// back to flat light beyond 24 blocks where the gradient is imperceptible.
vec3 cornerLight(ivec3 cell, ivec3 n, ivec3 t1, ivec3 t2, int s1, int s2, vec3 flatLight) {
    ivec3 c1 = cell + n + t1 * s1;
    ivec3 c2 = cell + n + t2 * s2;
    return max(max(flatLight, readLight(c1)), max(readLight(c2), readLight(c1 + t2 * s2)));
}

vec3 readFaceLightSmooth(ivec3 cell, uint face, vec3 hitPos) {
    if (length(hitPos - u_CameraPos) > 24.0) return readFaceLight(cell, face);
    ivec3 n, t1, t2;
    if (face == 0u)      { n = ivec3(-1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 1u) { n = ivec3( 1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 2u) { n = ivec3(0, -1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 3u) { n = ivec3(0,  1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }
    else if (face == 4u) { n = ivec3(0, 0, -1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }
    else                 { n = ivec3(0, 0,  1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }
    vec3 flatLight = readFaceLight(cell, face);
    vec3 fp = fract(hitPos);
    vec2 uv = vec2(dot(fp, vec3(t1)), dot(fp, vec3(t2)));
    vec3 l00 = cornerLight(cell, n, t1, t2, -1, -1, flatLight);
    vec3 l10 = cornerLight(cell, n, t1, t2,  1, -1, flatLight);
    vec3 l01 = cornerLight(cell, n, t1, t2, -1,  1, flatLight);
    vec3 l11 = cornerLight(cell, n, t1, t2,  1,  1, flatLight);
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
    // Cap steps for rays hitting y-bound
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

    // Water surface tracking (w < 0 = no hit yet)
    vec4 waterCol = vec4(0.0, 0.0, 0.0, -1.0);
    float waterDepth = 0.0;

    for (uint i = 0u; i < maxSteps; i++) {
        if (t > maxDist) break;
        if (cell.y > max(320, int(u_CameraPos.y) + 64) || cell.y < -64) break;

        ivec3 chunkId = cell >> 4;
        if (any(notEqual(chunkId, curChunk))) {
            curChunk = chunkId;
            curSlot = getSlot(cell);
            if (curSlot != EMPTY_KEY) {
                curMaskLo = occupancyMasks[curSlot * 2u];
                curMaskHi = occupancyMasks[curSlot * 2u + 1u];
            }
        }

        // Empty chunk: skip 16^3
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

        if (bi != 0u && shapeOffsets[bi] == -1) {
            uint tt = tintType[bi] & 0xFFu;
            
            if (tt == 3u) {
                // Water surface — store and continue
                if (waterCol.w < 0.0) {
                    uint atlasFace = lastFace ^ 1u;
                    vec4 uvRect = atlasUVs[bi * 6u + atlasFace];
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
                    vec3 col = texColor.rgb * shade * readLight(cell);

                    uint pk = tintPkClass(curSlot, cell, 2u);
                        vec3 tintColor = unpack565(pk);
                        col *= tintColor;

                        float dist = length(hitPos - u_CameraPos);
                        if (u_HideFog == 0u) {
                            col = applyVanillaFog(col, hitPos);
                        }

                        waterCol = vec4(col, max(texColor.a, 0.3));
                        waterDepth = clipPos.z / clipPos.w * 0.5 + 0.5;
                    }
            } else {
                // Solid block
                uint atlasFace = lastFace ^ 1u;
                vec4 uvRect = atlasUVs[bi * 6u + atlasFace];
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

                if (texColor.a >= 0.5) {
                    vec3 depthPos = pos + rayDir * t;
                    vec4 clipPos = u_ViewProjection * vec4(depthPos, 1.0);
                    gl_FragDepth = clipPos.z / clipPos.w * 0.5 + 0.5;

                    float shade = FACE_SHADE[lastFace];
                    vec3 vlight = (u_SmoothLighting == 1u
                        ? readFaceLightSmooth(cell, lastFace ^ 1u, hitPos)
                        : readFaceLight(cell, lastFace ^ 1u));
                    vec3 col = texColor.rgb * shade * vlight;
                    if (u_DebugLight == 1) col = readFaceLight(cell, lastFace ^ 1u);

                    if (tt != 0u) {
                        uint pk = tintPk(curSlot, cell, tt, bi);
                        vec3 tintColor = unpack565(pk);
                        bool sideFace = lastFace == 0u || lastFace == 1u
                            || lastFace == 4u || lastFace == 5u;
                        if (tt == 1u && sideFace && (tintType[bi] & 0x400u) != 0u
                                && u_GrassOverlay.y > u_GrassOverlay.x) {
                            vec2 ovUv = vec2(
                                mix(u_GrassOverlay.x, u_GrassOverlay.y, uv.x),
                                mix(u_GrassOverlay.w, u_GrassOverlay.z, uv.y));
                            vec4 ov = texture(u_Atlas, ovUv);
                            col = mix(col, ov.rgb * tintColor * shade * vlight, ov.a);
                        } else if (tt == 1u && sideFace) {
                            float tf = smoothstep(0.7, 0.95, uv.y);
                            col *= mix(vec3(1.0), tintColor, tf);
                        } else if (tt == 1u && (tintType[bi] & 0x400u) != 0u) {
                            // Grass block: visible UP == lastFace 2; bottom dirt.
                            if (lastFace == 2u) col *= tintColor;
                        } else {
                            col *= tintColor;
                        }
                    }

                    float dist = length(hitPos - u_CameraPos);
                    if (u_HideFog == 0u) {
                        col = applyVanillaFog(col, hitPos);
                    }


                    if (waterCol.w >= 0.0) { col = mix(col, waterCol.xyz, waterCol.w); }
                    fragColor = vec4(col, 1.0);
                    return;
                }
            }
        }
        else if (shapeOffsets[bi] >= 0) { // Slabs, stairs
            int shapeOff = shapeOffsets[bi];
            float numAABBs_f = shapeData[shapeOff];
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
                vec3 boxMin = vec3(shapeData[dataOff], shapeData[dataOff+1], shapeData[dataOff+2]);
                vec3 boxMax = vec3(shapeData[dataOff+3], shapeData[dataOff+4], shapeData[dataOff+5]);
                int faceMask = int(shapeData[dataOff+6] + 0.5);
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
                vec4 uvRect = atlasUVs[bi * 6u + atlasFace];
                vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, bestUV.x),
                                    (bestFace == 0 || bestFace == 1 || bestFace == 4 || bestFace == 5)
                                    ? mix(uvRect.w, uvRect.z, bestUV.y)
                                    : mix(uvRect.z, uvRect.w, bestUV.y));
                vec4 texColor = texture(u_Atlas, atlasUv);

                if (texColor.a >= 0.5) {
                    vec4 clipPos = u_ViewProjection * vec4(bestHitWorld, 1.0);
                    gl_FragDepth = clipPos.z / clipPos.w * 0.5 + 0.5;

                    float shade = FACE_SHADE[bestFace ^ 1];
                    vec3 col = texColor.rgb * shade * (u_SmoothLighting == 1u
                        ? readFaceLightSmooth(cell, uint(bestFace), bestHitWorld)
                        : readFaceLight(cell, uint(bestFace)));
                    if (u_DebugLight == 1) col = readFaceLight(cell, uint(bestFace));

                    uint tt = tintType[bi] & 0xFFu;
                    if (tt != 0u) {
                        uint pk = tintPk(curSlot, cell, tt, bi);
                        vec3 tintColor = unpack565(pk);
                        col *= tintColor;
                    }

                    float dist = length(bestHitWorld - u_CameraPos);
                    if (u_HideFog == 0u) {
                        col = applyVanillaFog(col, bestHitWorld);
                    }


                    if (waterCol.w >= 0.0) { col = mix(col, waterCol.xyz, waterCol.w); }
                    fragColor = vec4(col, 1.0);
                    return;
                }
            }
        }
        else if (shapeOffsets[bi] < -1) { // Mesh blocks (plants)
            // Surface kelp/seagrass replaced the water block in this cell; add
            // the missing water surface before testing the cross triangles.
            uint meshTint = tintType[bi];
            if (waterCol.w < 0.0 && (meshTint & 0x100u) != 0u) {
                uint wFace = lastFace ^ 1u;
                vec4 uvRectW = atlasUVs[u_WaterBlockId * 6u + wFace];
                vec3 hitPosW = pos + rayDir * t;
                vec3 fpW = fract(hitPosW);
                vec2 uvW;
                if (lastFace == 0u || lastFace == 1u) uvW = vec2(fpW.z, fpW.y);
                else if (lastFace == 2u || lastFace == 3u) uvW = vec2(fpW.x, fpW.z);
                else uvW = vec2(fpW.x, fpW.y);
                vec2 atlasUvW = vec2(mix(uvRectW.x, uvRectW.y, uvW.x),
                    (lastFace == 0u || lastFace == 1u || lastFace == 4u || lastFace == 5u)
                    ? mix(uvRectW.w, uvRectW.z, uvW.y)
                    : mix(uvRectW.z, uvRectW.w, uvW.y));
                vec4 texColorW = texture(u_Atlas, atlasUvW);
                vec3 colW = texColorW.rgb * FACE_SHADE[lastFace] * readLight(cell);
                uint pkW = tintPkClass(curSlot, cell, 2u);
                vec3 tintW = unpack565(pkW);
                colW *= tintW;
                vec4 clipW = u_ViewProjection * vec4(hitPosW, 1.0);
                waterCol = vec4(colW, max(texColorW.a, 0.3));
                waterDepth = clipW.z / clipW.w * 0.5 + 0.5;
            }
            int triOff = (-shapeOffsets[bi]) - 2;
            float numTris_f = shapeData[triOff];
            int numTris = int(-numTris_f + 0.5);
            float flags = shapeData[triOff + 1];
            bool useOffset = flags >= 0.5;
            int dataOff = triOff + 2;

            float tExit = min(min(tMax.x, tMax.y), tMax.z);
            vec3 ro = pos + rayDir * t;
            vec3 rd = rayDir;
            vec3 voxOrigin = vec3(float(cell.x), float(cell.y), float(cell.z));

            // Random offset for plants
            if (useOffset) {
                uint seed = uint(cell.x) * 374761393u + uint(cell.y) * 668265263u + uint(cell.z) * 1274126177u;
                seed = (seed ^ (seed >> 13u)) * 1274126177u;
                vec2 off = vec2(float(seed & 0xFFu), float((seed >> 8u) & 0xFFu)) / 255.0 * 0.24 - 0.12;
                voxOrigin += vec3(off.x, 0.0, off.y);
            }

            vec3 localRo = ro - voxOrigin;

            float bestT = 1e10;
            vec2 bestUV = vec2(0.0);
            vec3 bestHitWorld = vec3(0.0);
            vec4 texColor = vec4(0.0);
            bool gotHit = false;

            for (int ti = 0; ti < numTris; ti++) {
                vec3 v0 = vec3(shapeData[dataOff], shapeData[dataOff+1], shapeData[dataOff+2]);
                vec2 uv0 = vec2(shapeData[dataOff+3], shapeData[dataOff+4]);
                vec3 v1 = vec3(shapeData[dataOff+5], shapeData[dataOff+6], shapeData[dataOff+7]);
                vec2 uv1 = vec2(shapeData[dataOff+8], shapeData[dataOff+9]);
                vec3 v2 = vec3(shapeData[dataOff+10], shapeData[dataOff+11], shapeData[dataOff+12]);
                vec2 uv2 = vec2(shapeData[dataOff+13], shapeData[dataOff+14]);
                dataOff += 15;

                float tTri;
                vec2 bary;
                if (hitTriangle(localRo, rd, v0, v1, v2, tTri, bary) && tTri < tExit && tTri < bestT) {
                    vec2 baryUv = uv0 + (uv1 - uv0) * bary.x + (uv2 - uv0) * bary.y;
                    vec4 texel;
                    if (useOffset) {
                        vec4 uvRect = atlasUVs[bi * 6u];
                        vec2 atlasUv = vec2(mix(uvRect.x, uvRect.y, baryUv.x),
                                            mix(uvRect.w, uvRect.z, baryUv.y));
                        texel = texture(u_Atlas, atlasUv);
                    } else {
                        texel = texture(u_Atlas, baryUv);
                    }
                    if (texel.a >= 0.5) {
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

                float shade = 0.8;
                vec3 col = texColor.rgb * shade * readLight(cell);

                uint tt = meshTint & 0xFFu;
                if (tt != 0u) {
                    uint pk = tintPk(curSlot, cell, tt, bi);
                    vec3 tintColor = unpack565(pk);
                    col *= tintColor;
                }

                float dist = length(bestHitWorld - u_CameraPos);
                if (u_HideFog == 0u) {
                    col = applyVanillaFog(col, bestHitWorld);
                }


                if (waterCol.w >= 0.0) { col = mix(col, waterCol.xyz, waterCol.w); }
                fragColor = vec4(col, 1.0);
                return;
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

    if (waterCol.w >= 0.0) {
        // Water surface against sky
        gl_FragDepth = waterDepth;
        vec3 fogColor = u_FogColor.rgb;
        fragColor = vec4(mix(fogColor, waterCol.xyz, waterCol.w), 1.0);
    } else {
        gl_FragDepth = 1.0;
        vec3 fogColor = u_FogColor.rgb;
        fragColor = vec4(fogColor, 0.0);
    }
}

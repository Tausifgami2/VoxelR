package net.balancinglight.voxelr.core.world;

import net.balancinglight.voxelr.core.render.ColumnHeightMap;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Java-side, data-node occupancy estimator: <em>"would an implicit 3D occupancy
 * hierarchy (a shallow SVO) pay off, and by how much?"</em>
 *
 * <p>It does <b>not</b> build an SVO. It casts a bundle of real view rays through
 * the live {@link SparseVoxelGrid} with two CPU DDA marchers that are identical
 * except for the skip strategy:
 *
 * <ul>
 *   <li>{@code CURRENT} — mirrors the tiers the compute shader has today: the
 *       256/64-block heightmap sky strides, the 16-block fine heightmap stride,
 *       the water-floor stride, the empty-16³-node stride and the empty-4³
 *       sub-block stride. (The uniform-water-chunk tier and texture alpha are
 *       not modelled; see the caveats in the report.)</li>
 *   <li>{@code HIER} — CURRENT plus a 3D occupancy pyramid that can jump the
 *       largest aligned empty power-of-two box containing the current cell
 *       (4/8/16/32/64/128/256 blocks), including boxes that span several nodes.
 *       This is the incremental thing an implicit flat-array pyramid would add;
 *       it is not a pointer-chasing SVDAG.</li>
 * </ul>
 *
 * <p>Heightmap tiers are present in <b>both</b> marchers, so the delta isolates
 * the 3D hierarchy rather than re-crediting the existing 2D skips.
 *
 * <p>The win condition is fewer DDA iterations for the same scene. The report
 * prints mean/median/p90 steps per ray for both, the ratio, and the
 * break-even per-step instruction multiplier: the hierarchy wins iff its
 * average step costs less than that multiplier times a flat step.
 *
 * <p>Run one-shot (F4). It walks the live node grid and is intentionally
 * single-threaded; a capture takes a fraction of a second.
 */
public final class SvoBenefitEstimator {

    /** Ray sample grid. 96x54 = 5184 rays is enough for stable percentiles. */
    private static final int GRID_X = 96;
    private static final int GRID_Y = 54;
    /** Aligned empty-box sizes the HIER marcher may jump, largest first. */
    private static final int[] LEVELS = {256, 128, 64, 32, 16, 8, 4};

    private final SparseVoxelGrid grid;
    private final ColumnHeightMap heightmap;
    private final int originCx, originCz, sizeX, sizeZ;
    private final ByteBuffer tintData;

    private int[] macro;       // world top per 16x16-chunk cell, -65 = no data
    private int macroSizeX, macroSizeZ;
    private int[] macro2;      // world top per 4x4-chunk cell, -65 = no data
    private int macro2SizeX, macro2SizeZ;

    private final Map<Long, Long> nodeMaskCache = new HashMap<>();
    private final Map<Long, Boolean> boxEmptyCache = new HashMap<>();
    private final long[] levelHits = new long[LEVELS.length];

    private SvoBenefitEstimator(SparseVoxelGrid grid, ColumnHeightMap heightmap,
                                int originCx, int originCz, int sizeX, int sizeZ,
                                ByteBuffer tintData) {
        this.grid = grid;
        this.heightmap = heightmap;
        this.originCx = originCx;
        this.originCz = originCz;
        this.sizeX = sizeX;
        this.sizeZ = sizeZ;
        this.tintData = tintData;
    }

    /**
     * Runs the estimator and returns a multi-line report (no trailing newline).
     *
     * @param invDirVp the same {@code u_InverseDirProjection} matrix the shader
     *                 uses (column-major float[16]); rays are generated exactly
     *                 like the dispatch entry point.
     */
    public static String analyze(SparseVoxelGrid grid, ColumnHeightMap heightmap,
                                 int originCx, int originCz, int sizeX, int sizeZ,
                                 double camX, double camY, double camZ,
                                 float[] invDirVp, double maxDist, ByteBuffer tintData) {
        if (grid == null || invDirVp == null || invDirVp.length < 16) {
            return "[VoxelR] SVO estimator: no live grid / camera matrix - skipped.";
        }
        SvoBenefitEstimator e = new SvoBenefitEstimator(
                grid, heightmap, originCx, originCz, sizeX, sizeZ, tintData);
        return e.run(camX, camY, camZ, invDirVp, maxDist);
    }

    // -------------------------------------------------------------------------
    // Report
    // -------------------------------------------------------------------------

    private String run(double camX, double camY, double camZ,
                       float[] invDirVp, double maxDist) {
        buildMacro();

        long[] baseSteps = new long[GRID_X * GRID_Y];
        long[] hierSteps = new long[GRID_X * GRID_Y];
        long totalBase = 0, totalHier = 0;
        int hitsBase = 0, hitsHier = 0;
        int improved = 0, worsened = 0, equal = 0;

        for (int iy = 0; iy < GRID_Y; iy++) {
            double ny = ((iy + 0.5) / GRID_Y) * 2.0 - 1.0;
            for (int ix = 0; ix < GRID_X; ix++) {
                double nx = ((ix + 0.5) / GRID_X) * 2.0 - 1.0;
                double[] d = rayDir(invDirVp, nx, ny);
                int idx = iy * GRID_X + ix;

                long rb = march(camX, camY, camZ, d[0], d[1], d[2], maxDist, false);
                long rh = march(camX, camY, camZ, d[0], d[1], d[2], maxDist, true);
                long sb = rb >>> 1;
                long sh = rh >>> 1;
                baseSteps[idx] = sb;
                hierSteps[idx] = sh;
                totalBase += sb;
                totalHier += sh;
                if ((rb & 1L) != 0) hitsBase++;
                if ((rh & 1L) != 0) hitsHier++;
                if (sh < sb) improved++;
                else if (sh > sb) worsened++;
                else equal++;
            }
        }

        int n = baseSteps.length;
        long[] sortedBase = baseSteps.clone();
        long[] sortedHier = hierSteps.clone();
        Arrays.sort(sortedBase);
        Arrays.sort(sortedHier);

        double meanBase = (double) totalBase / n;
        double meanHier = (double) totalHier / n;
        long p50Base = sortedBase[n / 2], p90Base = sortedBase[(int) (n * 0.90)];
        long p50Hier = sortedHier[n / 2], p90Hier = sortedHier[(int) (n * 0.90)];
        double ratio = totalHier == 0 ? 0.0 : (double) totalBase / totalHier;
        double savedPct = totalBase == 0 ? 0.0 : 100.0 * (totalBase - totalHier) / totalBase;

        String verdict;
        if (ratio >= 1.25) verdict = "PROMISING - large enough step cut to absorb hierarchy overhead";
        else if (ratio >= 1.10) verdict = "MARGINAL - only wins if the hierarchical step is cheap";
        else verdict = "NOT WORTH IT - the 3D hierarchy barely reduces steps";

        StringBuilder sb = new StringBuilder();
        sb.append("\n[VoxelR] ===== SVO / 3D-HIERARCHY BENEFIT ESTIMATOR (Java, F4) =====");
        sb.append("\n  rays = ").append(n).append(" (").append(GRID_X).append('x').append(GRID_Y)
          .append(")  region = ").append(sizeX).append('x').append(sizeZ).append(" chunks")
          .append("  maxDist = ").append(String.format("%.0f", maxDist))
          .append("  liveNodes = ").append(grid.getNodeCount());
        sb.append("\n  CURRENT  mean ").append(String.format("%7.2f", meanBase))
          .append("  p50 ").append(p50Base).append("  p90 ").append(p90Base)
          .append("  total ").append(totalBase)
          .append("  hits ").append(hitsBase);
        sb.append("\n  HIER     mean ").append(String.format("%7.2f", meanHier))
          .append("  p50 ").append(p50Hier).append("  p90 ").append(p90Hier)
          .append("  total ").append(totalHier)
          .append("  hits ").append(hitsHier);
        sb.append("\n  step reduction = ").append(String.format("%.1f%%", savedPct))
          .append("   (CURRENT/HIER = ").append(String.format("%.2fx", ratio)).append(')');
        sb.append("\n  rays: improved=").append(improved)
          .append("  worse=").append(worsened)
          .append("  unchanged=").append(equal);
        sb.append("\n  break-even per-step multiplier = ").append(String.format("%.2fx", ratio));
        sb.append("\n    => the HIER marcher wins on total instructions iff one hierarchical");
        sb.append("\n       step costs < ").append(String.format("%.2fx", ratio))
          .append(" one flat step.");
        sb.append("\n  verdict: ").append(verdict);

        sb.append("\n  hierarchy jump levels used (fires):");
        for (int i = 0; i < LEVELS.length; i++) {
            sb.append("\n    ").append(String.format("%3d", LEVELS[i])).append("-block: ")
              .append(levelHits[i]);
        }

        sb.append("\n  CAVEATS: baseline does not model the uniform-water-chunk tier or");
        sb.append("\n    per-texel alpha (cross/cutout blocks count as hits), and rays are a");
        sb.append("\n    96x54 view sample. Compare the ratio, not the absolute step counts,");
        sb.append("\n    with the GPU PER-SKIP-TIER table above.");
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // DDA march (hierarchy=false -> current tiers; true -> current + 3D pyramid)
    // -------------------------------------------------------------------------

    /**
     * @return {@code (steps << 1) | hit}, so one long carries both numbers.
     */
    private long march(double ox, double oy, double oz,
                       double dx, double dy, double dz,
                       double maxDist, boolean hierarchy) {
        int cx = (int) Math.floor(ox);
        int cy = (int) Math.floor(oy);
        int cz = (int) Math.floor(oz);
        int sx = dx > 0 ? 1 : -1;
        int sy = dy > 0 ? 1 : -1;
        int sz = dz > 0 ? 1 : -1;

        double tdx = 1.0 / Math.max(Math.abs(dx), 1e-20);
        double tdy = 1.0 / Math.max(Math.abs(dy), 1e-20);
        double tdz = 1.0 / Math.max(Math.abs(dz), 1e-20);
        double tmx = (sx > 0 ? (cx + 1.0 - ox) : (ox - cx)) * tdx;
        double tmy = (sy > 0 ? (cy + 1.0 - oy) : (oy - cy)) * tdy;
        double tmz = (sz > 0 ? (cz + 1.0 - oz) : (oz - cz)) * tdz;
        double t = 0.0;

        int maxSteps = (int) Math.max(maxDist * 2.0, 64.0);
        if (dy > 0.0) {
            double yDist = Math.max(320.0, oy + 64.0) - oy;
            if (yDist > 0.0) {
                maxSteps = Math.min(maxSteps, (int) (yDist * 1.732 / Math.max(dy, 1e-4) + 16.0));
            }
        } else if (dy < 0.0) {
            double yDist = oy + 64.0;
            if (yDist > 0.0) {
                maxSteps = Math.min(maxSteps, (int) (yDist * 1.732 / Math.max(-dy, 1e-4) + 16.0));
            }
        }

        int camYTop = (int) Math.max(320, (int) oy + 64);
        boolean descend = sy < 0;
        boolean seenWater = false; // shader's waterCol.w >= 0
        long steps = 0;

        int ccx = Integer.MIN_VALUE, ccy = Integer.MIN_VALUE, ccz = Integer.MIN_VALUE;
        ChunkNode cnode = null;
        long cmask = 0L;

        for (int i = 0; i < maxSteps; i++) {
            steps++;
            if (t > maxDist) return steps << 1;
            if (cy > camYTop || cy < -64) return steps << 1;

            int ncx = cx >> 4, ncy = cy >> 4, ncz = cz >> 4;
            if (ncx != ccx || ncy != ccy || ncz != ccz) {
                ccx = ncx; ccy = ncy; ccz = ncz;
                cnode = grid.getNode(ncx, ncy, ncz);
                cmask = cnode == null ? 0L : nodeMask(ncx, ncy, ncz);
            }

            double jump = Double.NaN;

            // --- shared 2D heightmap tiers (present in both marchers) ----------
            int mTop = macroTopAt(cx, cz);
            if (cy > mTop) {
                double j = skyJump(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, mTop, 256);
                if (j > t) jump = j;
            }
            if (Double.isNaN(jump)) {
                int m2Top = macro2TopAt(cx, cz);
                if (cy > m2Top) {
                    double j = skyJump(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, m2Top, 64);
                    if (j > t) jump = j;
                }
            }
            if (Double.isNaN(jump)) {
                int fineTop = fineTopAt(cx, cz);
                if (cy > fineTop) {
                    double j = skyJump(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, fineTop, 16);
                    if (j > t) jump = j;
                }
            }
            if (Double.isNaN(jump) && descend && seenWater) {
                int floorTop = floorAt(cx, cz);
                if (cy > floorTop && floorTop >= -64) {
                    double j = skyJump(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, floorTop, 16);
                    if (j > t) jump = j;
                }
            }

            // --- 3D part: current per-cell tiers vs the pyramid ----------------
            if (Double.isNaN(jump)) {
                if (hierarchy) {
                    double j = boxJump(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, cmask);
                    if (j > t) jump = j;
                } else {
                    if (cmask == 0L) {
                        double j = allAxisExit(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, 16);
                        if (j > t) jump = j;
                    } else if (empty4(cx, cy, cz, cmask)) {
                        double j = allAxisExit(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, 4);
                        if (j > t) jump = j;
                    }
                }
            }

            if (!Double.isNaN(jump)) {
                t = jump + Math.max(1e-4, Math.abs(jump) * 4.0e-6);
                double px = ox + dx * t;
                double py = oy + dy * t;
                double pz = oz + dz * t;
                cx = (int) Math.floor(px);
                cy = (int) Math.floor(py);
                cz = (int) Math.floor(pz);
                tmx = (sx > 0 ? (cx + 1.0 - px) : (px - cx)) * tdx + t;
                tmy = (sy > 0 ? (cy + 1.0 - py) : (py - cy)) * tdy + t;
                tmz = (sz > 0 ? (cz + 1.0 - pz) : (pz - cz)) * tdz + t;
                continue;
            }

            // --- block test ---------------------------------------------------
            short b = cnode == null ? 0 : cnode.getBlock(cx & 15, cy & 15, cz & 15);
            if (b != 0) {
                if (isWater(b)) {
                    seenWater = true; // shader records the surface and keeps marching
                } else {
                    return (steps << 1) | 1L;
                }
            }

            // --- normal one-cell DDA step (matches voxel.comp) ----------------
            if (tmx < tmy) {
                if (tmx < tmz) {
                    t = tmx; tmx += tdx; cx += sx;
                } else {
                    t = tmz; tmz += tdz; cz += sz;
                }
            } else {
                if (tmy < tmz) {
                    t = tmy; tmy += tdy; cy += sy;
                } else {
                    t = tmz; tmz += tdz; cz += sz;
                }
            }
        }
        return steps << 1; // budget exhausted = miss
    }

    // -------------------------------------------------------------------------
    // Jump geometry
    // -------------------------------------------------------------------------

    /** Time at which the ray leaves the aligned L-box on one axis. */
    private static double axisExit(int cell, int step, double tmax, double tdelta, int L) {
        int a = cell & ~(L - 1);
        int cells = step > 0 ? (a + L - 1 - cell) : (cell - a);
        return tmax + tdelta * cells;
    }

    /** min(x,y,z) box exit. */
    private static double allAxisExit(int cx, int cy, int cz,
                                      int sx, int sy, int sz,
                                      double tmx, double tmy, double tmz,
                                      double tdx, double tdy, double tdz, int L) {
        double ex = axisExit(cx, sx, tmx, tdx, L);
        double ey = axisExit(cy, sy, tmy, tdy, L);
        double ez = axisExit(cz, sz, tmz, tdz, L);
        return Math.min(ex, Math.min(ey, ez));
    }

    /** Sky stride: x/z L-box exit, capped by the descending plane through {@code top}. */
    private static double skyJump(int cx, int cy, int cz,
                                  int sx, int sy, int sz,
                                  double tmx, double tmy, double tmz,
                                  double tdx, double tdy, double tdz,
                                  int top, int L) {
        double ex = axisExit(cx, sx, tmx, tdx, L);
        double ez = axisExit(cz, sz, tmz, tdz, L);
        double tj = Math.min(ex, ez);
        if (sy < 0) {
            double ty = tmy + tdy * (cy - top - 1);
            if (ty > 0.0) tj = Math.min(tj, ty);
        }
        return tj;
    }

    /** Largest empty aligned box containing the cell -> its exit, or NaN. */
    private double boxJump(int cx, int cy, int cz,
                           int sx, int sy, int sz,
                           double tmx, double tmy, double tmz,
                           double tdx, double tdy, double tdz, long cmask) {
        int bx = cx, by = cy, bz = cz;
        for (int li = 0; li < LEVELS.length; li++) {
            int L = LEVELS[li];
            if (emptyBox(bx, by, bz, L, cmask)) {
                levelHits[li]++;
                return allAxisExit(cx, cy, cz, sx, sy, sz, tmx, tmy, tmz, tdx, tdy, tdz, L);
            }
        }
        return Double.NaN;
    }

    // -------------------------------------------------------------------------
    // Occupancy queries
    // -------------------------------------------------------------------------

    /** True when every 4³ sub-block in the aligned L-box containing the cell is empty. */
    private boolean emptyBox(int cx, int cy, int cz, int L, long cmask) {
        if (L <= 16) {
            if (cmask == 0L) return true;
            if (L == 16) return false;
            int bx = cx & ~(L - 1);
            int by = cy & ~(L - 1);
            int bz = cz & ~(L - 1);
            int lx0 = bx & 15, ly0 = by & 15, lz0 = bz & 15;
            if (L == 4) {
                return !bit4(cmask, lx0, ly0, lz0);
            }
            // L == 8: 2x2x2 of 4³ sub-cells.
            for (int a = 0; a < 2; a++) {
                for (int b = 0; b < 2; b++) {
                    for (int c = 0; c < 2; c++) {
                        if (bit4(cmask, lx0 + a * 4, ly0 + b * 4, lz0 + c * 4)) return false;
                    }
                }
            }
            return true;
        }

        int bx = cx & ~(L - 1);
        int by = cy & ~(L - 1);
        int bz = cz & ~(L - 1);
        long key = boxKey(bx, by, bz, L);
        Boolean cached = boxEmptyCache.get(key);
        if (cached != null) return cached;

        int n = L >> 4; // nodes per axis (>= 2 here)
        int nx0 = bx >> 4, ny0 = by >> 4, nz0 = bz >> 4;
        boolean empty = true;
        outer:
        for (int a = 0; a < n; a++) {
            for (int b = 0; b < n; b++) {
                for (int c = 0; c < n; c++) {
                    if (nodeMask(nx0 + a, ny0 + b, nz0 + c) != 0L) {
                        empty = false;
                        break outer;
                    }
                }
            }
        }
        boxEmptyCache.put(key, empty);
        return empty;
    }

    /** True when the 4³ sub-block containing the cell is empty. */
    private static boolean empty4(int cx, int cy, int cz, long cmask) {
        int lx = (cx & 15) & ~3;
        int ly = (cy & 15) & ~3;
        int lz = (cz & 15) & ~3;
        return !bit4(cmask, lx, ly, lz);
    }

    /** 4³ occupancy bit for a local (node-relative) coordinate. */
    private static boolean bit4(long mask, int lx, int ly, int lz) {
        int si = ((ly >> 2) * 16) + ((lz >> 2) * 4) + (lx >> 2);
        return ((mask >>> si) & 1L) != 0L;
    }

    private long nodeMask(int cx, int cy, int cz) {
        long key = pack(cx, cy, cz);
        Long v = nodeMaskCache.get(key);
        if (v != null) return v;
        ChunkNode n = grid.getNode(cx, cy, cz);
        long m = n == null ? 0L : n.computeOccupancyMask();
        nodeMaskCache.put(key, m);
        return m;
    }

    private static long pack(int cx, int cy, int cz) {
        return ((long) (cx & 0x3FFFFF) << 42)
             | ((long) (cy & 0xFFFFF) << 22)
             |  (long) (cz & 0x3FFFFF);
    }

    private static long boxKey(int bx, int by, int bz, int L) {
        int li = Integer.numberOfTrailingZeros(L) & 0x7;
        return ((long) (bx + 8192) & 0x3FFF)
             | (((long) (by + 128) & 0x3FF) << 14)
             | (((long) (bz + 8192) & 0x3FFF) << 24)
             | ((long) li << 38);
    }

    // -------------------------------------------------------------------------
    // Heightmap reproductions
    // -------------------------------------------------------------------------

    private void buildMacro() {
        macroSizeX = (sizeX + 15) >> 4;
        macroSizeZ = (sizeZ + 15) >> 4;
        macro = new int[Math.max(1, macroSizeX * macroSizeZ)];
        Arrays.fill(macro, -65);
        macro2SizeX = (sizeX + 3) >> 2;
        macro2SizeZ = (sizeZ + 3) >> 2;
        macro2 = new int[Math.max(1, macro2SizeX * macro2SizeZ)];
        Arrays.fill(macro2, -65);
        if (heightmap == null || macroSizeX <= 0 || macroSizeZ <= 0) return;

        for (int dx = 0; dx < sizeX; dx++) {
            for (int dz = 0; dz < sizeZ; dz++) {
                int top = heightmap.columnTop(originCx + dx, originCz + dz);
                if (top < 0) continue;
                int mi = (dx >> 4) * macroSizeZ + (dz >> 4);
                if (mi >= 0 && mi < macro.length && top > macro[mi]) macro[mi] = top;
                int m2i = (dx >> 2) * macro2SizeZ + (dz >> 2);
                if (m2i >= 0 && m2i < macro2.length && top > macro2[m2i]) macro2[m2i] = top;
            }
        }
    }

    private int macroTopAt(int cx, int cz) {
        int dx = (cx >> 4) - originCx;
        int dz = (cz >> 4) - originCz;
        if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) return -65;
        return macro[(dx >> 4) * macroSizeZ + (dz >> 4)];
    }

    private int macro2TopAt(int cx, int cz) {
        int dx = (cx >> 4) - originCx;
        int dz = (cz >> 4) - originCz;
        if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ) return -65;
        return macro2[(dx >> 2) * macro2SizeZ + (dz >> 2)];
    }

    private int fineTopAt(int cx, int cz) {
        if (heightmap == null) return -65;
        // columnTop() is keyed by CHUNK coords; cx/cz here are world block coords.
        int v = heightmap.columnTop(cx >> 4, cz >> 4);
        return v < 0 ? -65 : v;
    }

    private int floorAt(int cx, int cz) {
        if (heightmap == null) return -65;
        int v = heightmap.columnOpaqueFloor(cx >> 4, cz >> 4);
        return v < 0 ? -65 : v;
    }

    // -------------------------------------------------------------------------
    // Misc
    // -------------------------------------------------------------------------

    private boolean isWater(short b) {
        if (tintData == null) return false;
        return (tintData.getInt((b & 0xFFFF) * 4) & 0xFF) == 3;
    }

    /** Unprojects (nx, ny, -1) through the inverse direction projection and normalizes. */
    private static double[] rayDir(float[] m, double nx, double ny) {
        double x = m[0] * nx + m[4] * ny + m[8] * (-1.0) + m[12];
        double y = m[1] * nx + m[5] * ny + m[9] * (-1.0) + m[13];
        double z = m[2] * nx + m[6] * ny + m[10] * (-1.0) + m[14];
        double w = m[3] * nx + m[7] * ny + m[11] * (-1.0) + m[15];
        double iw = 1.0 / Math.max(w, 1e-6);
        x *= iw; y *= iw; z *= iw;
        double len = Math.sqrt(x * x + y * y + z * z);
        if (len < 1e-9) return new double[]{0.0, 0.0, -1.0};
        return new double[]{x / len, y / len, z / len};
    }
}
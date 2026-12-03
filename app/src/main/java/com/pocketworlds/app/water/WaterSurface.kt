package com.pocketworlds.app.water

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The liquid surface: particles are splatted into a density grid that follows the water body (sized to it,
 * snapped to 2 cm steps like the source), then a naive surface-nets pass builds the mesh into fixed-capacity
 * buffers. The source used three.js MarchingCubes; surface nets keeps the same iso-surface semantics with a
 * smaller vertex count and no lookup tables. Unused index slots are written as degenerate triangles, so the
 * dynamic RawMesh keeps a fixed topology capacity.
 */
/** [count]: mesh only the first particles (the egg's yolk); they start in the middle, see [WaterSim.reset]. */
class WaterSurface(private val sim: WaterSim, private val count: Int = sim.n) {
    private val g = GRID
    private val field = FloatArray(g * g * g)
    private val cellVert = IntArray((g - 1) * (g - 1) * (g - 1))

    val positions = FloatArray(MAX_VERTS * 3)
    val normals = FloatArray(MAX_VERTS * 3)
    val indices = IntArray(MAX_INDICES)
    var vertCount = 0; private set
    var indexCount = 0; private set

    private val kernel = 0.036f
    private val ctr = FloatArray(3)
    private val ext = floatArrayOf(0.2f, 0.2f, 0.2f)
    /**
     * The surface threshold. Lower at the coarse levels: a puddle about two particles thick, sampled in 1.8-2.7 cm
     * cells, fell under 1.0 in places and showed holes; the finer levels (a ball) keep the full threshold.
     */
    private var iso = 1.0f
    private var level = 0
    // A copy of the particles taken between steps, so meshing can run while the next step simulates.
    private val snapP = FloatArray(sim.n * 3)
    private val snapNc = IntArray(sim.n)
    private val snapC = FloatArray(3)
    private var snapFloor = 0f

    /** Copies the simulation state for the next [update]; call only while neither thread runs. */
    fun capture() {
        System.arraycopy(sim.p, 0, snapP, 0, snapP.size)
        System.arraycopy(sim.nc, 0, snapNc, 0, snapNc.size)
        System.arraycopy(sim.centroid, 0, snapC, 0, 3)
        snapFloor = sim.floorY
    }
    // occupied grid range from the last splat, so meshing skips empty space
    // Per grid row (z, y): the x range the splat touched. Clearing and meshing walk only those spans, so a
    // splash spread over a big, mostly empty box costs about what the water itself covers.
    private val rowLo = IntArray(g * g) { g }
    private val rowHi = IntArray(g * g) { -1 }
    private var bx0 = 0; private var by0 = 0; private var bz0 = 0; private var bx1 = 0; private var by1 = 0; private var bz1 = 0

    // second thread for the splat, the costliest part at the finest level (each particle touches 11^3 cells)
    private val helper = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "water-splat") }

    fun close() = helper.shutdownNow()
    private var prof = 0

    fun update() {
        vertCount = 0; indexCount = 0
        val p = snapP; val nc = snapNc; val c = snapC
        var x0 = 1e9f; var y0 = 1e9f; var z0 = 1e9f; var x1 = -1e9f; var y1 = -1e9f; var z1 = -1e9f
        for (i in 0 until count) {
            if (nc[i] < 1) continue
            val b = i * 3
            val x = p[b]; val y = p[b + 1]; val z = p[b + 2]
            if (!(x.isFinite() && y.isFinite() && z.isFinite())) continue
            // past this a particle is a stray, not part of the water (it would blow up the grid); 0.7 m dropped
            // the end of water pulled out far
            if (abs(x - c[0]) > MESH_REACH || abs(y - c[1]) > MESH_REACH || abs(z - c[2]) > MESH_REACH) continue
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y); z0 = min(z0, z); z1 = max(z1, z)
        }
        if (x0 > x1) return
        // World-locked lattice: the voxel size comes from three fixed levels (with hysteresis) and the origin
        // snaps to whole voxels, so a still body samples the same points every frame. Re-fitting the grid to the
        // bounding box each frame resampled the surface slightly differently every time and made it shimmer.
        val span = max(x1 - x0, max(y1 - y0, z1 - z0)) + 2 * (kernel + 0.04f)
        val cap = (g - 1).toFloat()
        while (level < VOX.size - 1 && VOX[level] * cap < span) level++
        while (level > 0 && VOX[level - 1] * cap > span * 1.25f) level--
        val vox = VOX[level]
        iso = ISO_AT[level]
        for (a in 0 until 3) {
            val mid = when (a) { 0 -> (x0 + x1) / 2; 1 -> (y0 + y1) / 2; else -> (z0 + z1) / 2 }
            val o = floor(mid / vox - cap / 2) * vox
            ext[a] = cap * vox / 2; ctr[a] = o + ext[a]
        }
        val t0 = System.nanoTime()
        clearTouched()
        val t1 = System.nanoTime()
        bx0 = g; by0 = g; bz0 = g; bx1 = -1; by1 = -1; bz1 = -1
        val vx = vox; val vy = vox; val vz = vox
        val r = max(kernel, 1.6f * max(vx, max(vy, vz))); val r2 = r * r
        val wgt = (kernel / r).pow(3)
        val rx = ceil(r / vx).toInt(); val ry = ceil(r / vy).toInt(); val rz = ceil(r / vz).toInt()
        val floor = snapFloor
        val mirror = 0.5f * r
        // occupied range first (cheap), then the splat itself in two z-slabs on two threads: each slab writes
        // only its own rows of the field and of the row spans, so the halves never touch the same memory
        for (i in 0 until count) {
            if (nc[i] < 1) continue
            val b = i * 3
            if (!(p[b].isFinite() && p[b + 1].isFinite() && p[b + 2].isFinite())) continue
            bound(p[b], p[b + 1], p[b + 2], vx, rx, ry, rz)
            if (p[b + 1] - floor < mirror) bound(p[b], 2 * floor - p[b + 1], p[b + 2], vx, rx, ry, rz)
        }
        if (bz1 >= bz0) {
            val mid = (bz0 + bz1) / 2
            val job = helper.submit { splatAll(mid + 1, g - 2, vx, rx, ry, rz, r2, wgt, floor, mirror) }
            splatAll(1, mid, vx, rx, ry, rz, r2, wgt, floor, mirror)
            job.get()
        }
        val t2 = System.nanoTime()
        polygonize(vx, vy, vz)
        val t3 = System.nanoTime()
        // flatten anything below the floor onto it
        for (v in 0 until vertCount) {
            if (positions[v * 3 + 1] < floor) {
                positions[v * 3 + 1] = floor
                normals[v * 3] = 0f; normals[v * 3 + 1] = 1f; normals[v * 3 + 2] = 0f
            }
        }
    }

    private fun bound(x: Float, y: Float, z: Float, v: Float, rx: Int, ry: Int, rz: Int) {
        val ix = ((x - ctr[0] + ext[0]) / v).roundToInt(); val iy = ((y - ctr[1] + ext[1]) / v).roundToInt()
        val iz = ((z - ctr[2] + ext[2]) / v).roundToInt()
        bx0 = min(bx0, max(ix - rx, 1)); bx1 = max(bx1, min(ix + rx, g - 2))
        by0 = min(by0, max(iy - ry, 1)); by1 = max(by1, min(iy + ry, g - 2))
        bz0 = min(bz0, max(iz - rz, 1)); bz1 = max(bz1, min(iz + rz, g - 2))
    }

    /** Splats every particle (and its floor mirror) into the field rows with z in [kLo, kHi]. */
    private fun splatAll(kLo: Int, kHi: Int, v: Float, rx: Int, ry: Int, rz: Int, r2: Float, wgt: Float, floor: Float, mirror: Float) {
        val p = snapP; val nc = snapNc
        for (i in 0 until count) {
            if (nc[i] < 1) continue
            val b = i * 3
            if (!(p[b].isFinite() && p[b + 1].isFinite() && p[b + 2].isFinite())) continue
            val w = if (nc[i] < WaterSim.LONE) 0.55f else 1f
            splat(p[b], p[b + 1], p[b + 2], w, v, v, v, rx, ry, rz, r2, wgt, kLo, kHi)
            if (p[b + 1] - floor < mirror) splat(p[b], 2 * floor - p[b + 1], p[b + 2], w, v, v, v, rx, ry, rz, r2, wgt, kLo, kHi)
        }
    }

    private fun splat(x: Float, y: Float, z: Float, w: Float, vx: Float, vy: Float, vz: Float,
                      rx: Int, ry: Int, rz: Int, r2: Float, wgt: Float, kLo: Int, kHi: Int) {
        val gx = (x - ctr[0] + ext[0]) / vx; val gy = (y - ctr[1] + ext[1]) / vy; val gz = (z - ctr[2] + ext[2]) / vz
        val ix = gx.roundToInt(); val iy = gy.roundToInt(); val iz = gz.roundToInt()
        val ka = max(iz - rz, kLo); val kb = min(iz + rz, kHi)
        if (ka > kb) return
        val xl = max(ix - rx, 1); val xh = min(ix + rx, g - 2)
        // a drop beside the grid: nothing to write, and recording its empty span broke the row bookkeeping
        if (xl > xh) return
        for (k in ka..kb) {
            val dz = (k - gz) * vz; val dz2 = dz * dz
            if (dz2 >= r2) continue
            val zo = k * g * g
            for (j in max(iy - ry, 1)..min(iy + ry, g - 2)) {
                val dy = (j - gy) * vy; val dyz = dy * dy + dz2
                if (dyz >= r2) continue
                val row = k * g + j
                if (xl < rowLo[row]) rowLo[row] = xl
                if (xh > rowHi[row]) rowHi[row] = xh
                val yo = zo + j * g
                for (i in max(ix - rx, 1)..min(ix + rx, g - 2)) {
                    val dx = (i - gx) * vx; val d2 = dx * dx + dyz
                    if (d2 >= r2) continue
                    val t = 1 - d2 / r2
                    field[yo + i] += t * t * t * wgt * w
                }
            }
        }
    }

    /** Zeroes only the spans the last splat wrote, and forgets them. */
    private fun clearTouched() {
        for (r in 0 until g * g) {
            val hi = rowHi[r]
            if (hi < 0) continue
            val lo = rowLo[r]
            if (lo <= hi) java.util.Arrays.fill(field, r * g + lo, r * g + hi + 1, 0f)
            rowLo[r] = g; rowHi[r] = -1
        }
    }

    private fun f(x: Int, y: Int, z: Int) = field[(z * g + y) * g + x]

    private fun polygonize(vx: Float, vy: Float, vz: Float) {
        val c = g - 1
        val q0 = System.nanoTime()
        cellVert.fill(-1)
        val q1 = System.nanoTime()
        val ox = ctr[0] - ext[0]; val oy = ctr[1] - ext[1]; val oz = ctr[2] - ext[2]
        val cv = FloatArray(8)
        // one vertex per surface-crossing cell, at the mean of its edge crossings
        if (bx1 < bx0) return
        val zl = max(bz0 - 1, 0); val zh = min(bz1 + 1, c); val yl = max(by0 - 1, 0); val yh = min(by1 + 1, c)
        val xl = max(bx0 - 1, 0); val xh = min(bx1 + 1, c)
        for (z in zl until zh) for (y in yl until yh) {
            var lo = g; var hi = -1
            for (dz in 0..1) for (dy in 0..1) { val r = (z + dz) * g + y + dy; if (rowLo[r] < lo) lo = rowLo[r]; if (rowHi[r] > hi) hi = rowHi[r] }
            if (hi < lo) continue
          // sliding window along x: the +x face of one cell is the -x face of the next, so each cell loads
          // only its four new corners (the 8-load version cost ~80 ns a cell on the headset)
          val xs = max(lo - 1, 0); val xe = min(hi + 1, c)
          val b0 = (z * g + y) * g; val b2 = b0 + g; val b4 = b0 + g * g; val b6 = b4 + g
          var c0 = field[b0 + xs]; var c2 = field[b2 + xs]; var c4 = field[b4 + xs]; var c6 = field[b6 + xs]
          for (x in xs until xe) {
            val c1 = field[b0 + x + 1]; val c3 = field[b2 + x + 1]; val c5 = field[b4 + x + 1]; val c7 = field[b6 + x + 1]
            var mask = 0
            if (c0 > iso) mask = 1
            if (c1 > iso) mask = mask or 2
            if (c2 > iso) mask = mask or 4
            if (c3 > iso) mask = mask or 8
            if (c4 > iso) mask = mask or 16
            if (c5 > iso) mask = mask or 32
            if (c6 > iso) mask = mask or 64
            if (c7 > iso) mask = mask or 128
            if (mask == 0 || mask == 255) { c0 = c1; c2 = c3; c4 = c5; c6 = c7; continue }
            cv[0] = c0; cv[1] = c1; cv[2] = c2; cv[3] = c3; cv[4] = c4; cv[5] = c5; cv[6] = c6; cv[7] = c7
            c0 = c1; c2 = c3; c4 = c5; c6 = c7
            if (vertCount >= MAX_VERTS) continue
            var sx = 0f; var sy = 0f; var sz = 0f; var cnt = 0
            for (e in EDGES) {
                val a = e[0]; val bb = e[1]
                val ina = (mask shr a) and 1; val inb = (mask shr bb) and 1
                if (ina == inb) continue
                val t = (iso - cv[a]) / (cv[bb] - cv[a])
                sx += (a and 1) + t * ((bb and 1) - (a and 1))
                sy += ((a shr 1) and 1) + t * (((bb shr 1) and 1) - ((a shr 1) and 1))
                sz += ((a shr 2) and 1) + t * (((bb shr 2) and 1) - ((a shr 2) and 1))
                cnt++
            }
            val vi = vertCount++
            positions[vi * 3] = ox + (x + sx / cnt) * vx
            positions[vi * 3 + 1] = oy + (y + sy / cnt) * vy
            positions[vi * 3 + 2] = oz + (z + sz / cnt) * vz
            // smooth normal: central-difference gradients at the 8 corners, trilinearly blended at the vertex
            gradAt(x, y, z, sx / cnt, sy / cnt, sz / cnt, vx, vy, vz, vi)
            cellVert[(z * c + y) * c + x] = vi
          }
        }
        val q2 = System.nanoTime()
        // one quad per grid edge that crosses the surface, joining the four cells around it
        fun quad(a: Int, b: Int, cc: Int, d: Int, flip: Boolean) {
            if (a < 0 || b < 0 || cc < 0 || d < 0 || indexCount + 6 > MAX_INDICES) return
            if (flip) { put(a, cc, b); put(a, d, cc) } else { put(a, b, cc); put(a, cc, d) }
        }
        for (z in max(zl, 1) until zh) for (y in max(yl, 1) until yh) {
            var lo = g; var hi = -1
            val r0 = z * g + y; val r1 = r0 + 1; val r2 = r0 + g
            lo = min(rowLo[r0], min(rowLo[r1], rowLo[r2])); hi = max(rowHi[r0], max(rowHi[r1], rowHi[r2]))
            if (hi < lo) continue
          val fb = (z * g + y) * g
          val cb = (z * c + y) * c; val cy = cb - c; val cz = cb - c * c; val cyz = cz - c
          for (x in max(lo - 1, 1) until min(hi + 1, c)) {
            val v0 = field[fb + x] > iso
            if ((field[fb + x + 1] > iso) != v0) quad(cellVert[cyz + x], cellVert[cz + x], cellVert[cb + x], cellVert[cy + x], v0)
            if (y < c && (field[fb + g + x] > iso) != v0) quad(cellVert[cz + x - 1], cellVert[cb + x - 1], cellVert[cb + x], cellVert[cz + x], v0)
            if (z < c && (field[fb + g * g + x] > iso) != v0) quad(cellVert[cy + x - 1], cellVert[cy + x], cellVert[cb + x], cellVert[cb + x - 1], v0)
          }
        }
        val q3 = System.nanoTime()
        relax()
        if (prof % 120 == 119) android.util.Log.i("PocketWorlds", "poly prof: fill=${(q1 - q0) / 1000} cells=${(q2 - q1) / 1000} quads=${(q3 - q2) / 1000} relax=${(System.nanoTime() - q3) / 1000}us")
    }

    private val acc = FloatArray(MAX_VERTS * 3)
    private val deg = IntArray(MAX_VERTS)

    /** Two Laplacian passes over the mesh edges: surface nets on a coarse grid looks crumpled without it. */
    private fun relax() {
        repeat(2) {
            java.util.Arrays.fill(acc, 0, vertCount * 3, 0f); java.util.Arrays.fill(deg, 0, vertCount, 0)
            var t = 0
            while (t < indexCount) {
                for (e in 0 until 3) {
                    val a = indices[t + e]; val b = indices[t + (e + 1) % 3]
                    acc[a * 3] += positions[b * 3]; acc[a * 3 + 1] += positions[b * 3 + 1]; acc[a * 3 + 2] += positions[b * 3 + 2]; deg[a]++
                    acc[b * 3] += positions[a * 3]; acc[b * 3 + 1] += positions[a * 3 + 1]; acc[b * 3 + 2] += positions[a * 3 + 2]; deg[b]++
                }
                t += 3
            }
            for (v in 0 until vertCount) {
                val d = deg[v]; if (d == 0) continue
                val o = v * 3
                positions[o] = 0.5f * positions[o] + 0.5f * acc[o] / d
                positions[o + 1] = 0.5f * positions[o + 1] + 0.5f * acc[o + 1] / d
                positions[o + 2] = 0.5f * positions[o + 2] + 0.5f * acc[o + 2] / d
            }
        }
    }

    private fun gx(x: Int, y: Int, z: Int) = f(min(x + 1, g - 1), y, z) - f(max(x - 1, 0), y, z)
    private fun gy(x: Int, y: Int, z: Int) = f(x, min(y + 1, g - 1), z) - f(x, max(y - 1, 0), z)
    private fun gz(x: Int, y: Int, z: Int) = f(x, y, min(z + 1, g - 1)) - f(x, y, max(z - 1, 0))

    private fun gradAt(x: Int, y: Int, z: Int, fx: Float, fy: Float, fz: Float, vx: Float, vy: Float, vz: Float, vi: Int) {
        var nx = 0f; var ny = 0f; var nz = 0f
        for (k in 0 until 8) {
            val ox = k and 1; val oy = (k shr 1) and 1; val oz = (k shr 2) and 1
            val w = (if (ox == 1) fx else 1 - fx) * (if (oy == 1) fy else 1 - fy) * (if (oz == 1) fz else 1 - fz)
            nx += w * gx(x + ox, y + oy, z + oz); ny += w * gy(x + ox, y + oy, z + oz); nz += w * gz(x + ox, y + oy, z + oz)
        }
        nx /= vx; ny /= vy; nz /= vz
        val len = sqrt(nx * nx + ny * ny + nz * nz).takeIf { it > 1e-6f } ?: 1f
        normals[vi * 3] = -nx / len; normals[vi * 3 + 1] = -ny / len; normals[vi * 3 + 2] = -nz / len
    }

    /** Emits one triangle, wound so that its face normal agrees with the density-gradient normal. */
    private fun put(a: Int, b: Int, c: Int) {
        val ax = positions[a * 3]; val ay = positions[a * 3 + 1]; val az = positions[a * 3 + 2]
        val ux = positions[b * 3] - ax; val uy = positions[b * 3 + 1] - ay; val uz = positions[b * 3 + 2] - az
        val wx = positions[c * 3] - ax; val wy = positions[c * 3 + 1] - ay; val wz = positions[c * 3 + 2] - az
        val nx = uy * wz - uz * wy; val ny = uz * wx - ux * wz; val nz = ux * wy - uy * wx
        val mx = normals[a * 3] + normals[b * 3] + normals[c * 3]
        val my = normals[a * 3 + 1] + normals[b * 3 + 1] + normals[c * 3 + 1]
        val mz = normals[a * 3 + 2] + normals[b * 3 + 2] + normals[c * 3 + 2]
        indices[indexCount++] = a
        if (nx * mx + ny * my + nz * mz >= 0) { indices[indexCount++] = b; indices[indexCount++] = c }
        else { indices[indexCount++] = c; indices[indexCount++] = b }
    }

    // Triangle soup: every triangle owns its three vertices and the index buffer is the fixed identity
    // 0..MAX_SOUP-1, written once. Each frame only the vertex buffer changes, so the renderer can never pair
    // this frame's indices with another frame's vertices (that pairing drew long shards across the ball).
    private val soup = FloatArray(MAX_SOUP * 6)
    private var highWater = 0
    private var uploads = 0

    /** Interleaved POSITION(FLOAT3) + NORMAL(FLOAT3) per triangle corner; slots used last frame but not now collapse. */
    /** Subtracted from every position when writing: the mesh's entity sits there (Full Space follows the water). */
    val origin = FloatArray(3)

    fun writeVertices(buf: ByteBuffer): Boolean {
        val n = indexCount
        val ox = origin[0]; val oy = origin[1]; val oz = origin[2]
        for (i in 0 until n) {
            val o = i * 6; val s = indices[i] * 3
            soup[o] = positions[s] - ox; soup[o + 1] = positions[s + 1] - oy; soup[o + 2] = positions[s + 2] - oz
            soup[o + 3] = normals[s]; soup[o + 4] = normals[s + 1]; soup[o + 5] = normals[s + 2]
        }
        // The SDK may rotate several vertex buffers, so "clear what the previous frame used" left stale
        // triangles in a buffer written frames ago. Clear up to the most slots ever used instead, and fill
        // every slot for the first uploads so each buffer in the rotation starts clean.
        highWater = max(highWater, n)
        val upto = if (uploads < 8) MAX_SOUP else highWater
        uploads++
        java.util.Arrays.fill(soup, n * 6, upto * 6, 0f)          // zero-area triangles at the origin
        buf.asFloatBuffer().put(soup, 0, upto * 6)
        return true
    }

    /** The fixed identity index buffer (written once at creation). */
    fun writeIdentityIndices(buf: ByteBuffer): Boolean {
        val sb = buf.asShortBuffer()
        for (i in 0 until MAX_SOUP) sb.put(i, i.toShort())
        return true
    }

    companion object {
        const val GRID = 72
        /** Voxel sizes (m): 71 cells span 0.57, 0.85, 1.28, 1.92 and 2.84 m (the last for water pulled far out). */
        private val VOX = floatArrayOf(0.008f, 0.012f, 0.018f, 0.027f, 0.04f)
        private val ISO_AT = floatArrayOf(1.0f, 1.0f, 0.8f, 0.65f, 0.5f)
        /** How far (m) from the water's middle a particle is still meshed. */
        private const val MESH_REACH = 1.3f
        const val MAX_VERTS = 12000
        const val MAX_INDICES = 60000
        /** Soup vertex capacity = index capacity; below 65536 so 16-bit indices still address it. */
        const val MAX_SOUP = MAX_INDICES
        const val STRIDE = 24
        private val EDGES = arrayOf(
            intArrayOf(0, 1), intArrayOf(2, 3), intArrayOf(4, 5), intArrayOf(6, 7),
            intArrayOf(0, 2), intArrayOf(1, 3), intArrayOf(4, 6), intArrayOf(5, 7),
            intArrayOf(0, 4), intArrayOf(1, 5), intArrayOf(2, 6), intArrayOf(3, 7),
        )
    }
}

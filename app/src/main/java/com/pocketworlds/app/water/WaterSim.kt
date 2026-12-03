package com.pocketworlds.app.water

import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Position-based SPH with double density relaxation (Clavet et al. 2005), ported from the
 * author's own vibeXR "Water Ball" world (WaterSim class). All lengths are meters, in the
 * volume's local space; the floor is the plane y = floorY.
 *
 * Same constants and algorithm as the source, including its hand colliders (spheres that push particles out).
 */
/** A set of room planes in [WaterSim]'s layout, built off the worker and swapped in whole between steps. */
class RoomPlanes(val n: Int, val planes: FloatArray, val tris: FloatArray, val triCount: IntArray)

/**
 * The scanned room mesh for the water: triangles (9 floats each) with unit normals, the piece each belongs to,
 * and a uniform grid over them so a particle only tests the few triangles near it. [hits] counts water contacts
 * per piece since last read, for lighting the piece up.
 */
class RoomMeshData(val tri: FloatArray, val piece: IntArray, val pieces: Int) {
    val count = tri.size / 9
    val nrm = FloatArray(count * 3)
    val hits = FloatArray(pieces)
    val cs = 0.08f
    val ox: Float; val oy: Float; val oz: Float
    val gx: Int; val gy: Int; val gz: Int
    val cellStart: IntArray
    val cellTris: IntArray

    init {
        var lx = Float.MAX_VALUE; var ly = Float.MAX_VALUE; var lz = Float.MAX_VALUE
        var hx = -Float.MAX_VALUE; var hy = -Float.MAX_VALUE; var hz = -Float.MAX_VALUE
        for (i in 0 until count * 3) {
            val x = tri[i * 3]; val y = tri[i * 3 + 1]; val z = tri[i * 3 + 2]
            if (x < lx) lx = x; if (y < ly) ly = y; if (z < lz) lz = z
            if (x > hx) hx = x; if (y > hy) hy = y; if (z > hz) hz = z
        }
        if (count == 0) { lx = 0f; ly = 0f; lz = 0f; hx = 0f; hy = 0f; hz = 0f }
        val m = 0.05f
        ox = lx - m; oy = ly - m; oz = lz - m
        gx = ((hx - lx + 2 * m) / cs).toInt().coerceIn(1, 160); gy = ((hy - ly + 2 * m) / cs).toInt().coerceIn(1, 80); gz = ((hz - lz + 2 * m) / cs).toInt().coerceIn(1, 160)
        for (t in 0 until count) {
            val k = t * 9
            val ux = tri[k + 3] - tri[k]; val uy = tri[k + 4] - tri[k + 1]; val uz = tri[k + 5] - tri[k + 2]
            val vx = tri[k + 6] - tri[k]; val vy = tri[k + 7] - tri[k + 1]; val vz = tri[k + 8] - tri[k + 2]
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-12f); nx /= l; ny /= l; nz /= l
            nrm[t * 3] = nx; nrm[t * 3 + 1] = ny; nrm[t * 3 + 2] = nz
        }
        // each triangle goes into every cell its box (grown by a particle's reach) touches
        val counts = IntArray(gx * gy * gz + 1)
        val r = 0.02f
        fun forCells(t: Int, f: (Int) -> Unit) {
            val k = t * 9
            val ax = minOf(tri[k], tri[k + 3], tri[k + 6]) - r; val bx = maxOf(tri[k], tri[k + 3], tri[k + 6]) + r
            val ay = minOf(tri[k + 1], tri[k + 4], tri[k + 7]) - r; val by = maxOf(tri[k + 1], tri[k + 4], tri[k + 7]) + r
            val az = minOf(tri[k + 2], tri[k + 5], tri[k + 8]) - r; val bz = maxOf(tri[k + 2], tri[k + 5], tri[k + 8]) + r
            val i0 = ((ax - ox) / cs).toInt().coerceIn(0, gx - 1); val i1 = ((bx - ox) / cs).toInt().coerceIn(0, gx - 1)
            val j0 = ((ay - oy) / cs).toInt().coerceIn(0, gy - 1); val j1 = ((by - oy) / cs).toInt().coerceIn(0, gy - 1)
            val l0 = ((az - oz) / cs).toInt().coerceIn(0, gz - 1); val l1 = ((bz - oz) / cs).toInt().coerceIn(0, gz - 1)
            for (i in i0..i1) for (j in j0..j1) for (l in l0..l1) f((i * gy + j) * gz + l)
        }
        for (t in 0 until count) forCells(t) { counts[it + 1]++ }
        for (c in 0 until gx * gy * gz) counts[c + 1] += counts[c]
        cellStart = counts.copyOf()
        val fill = counts.copyOf()
        cellTris = IntArray(counts[gx * gy * gz])
        for (t in 0 until count) forCells(t) { cellTris[fill[it]++] = t }
    }

    /** The grid cell holding a point, or -1 outside the mesh's box. */
    fun cell(x: Float, y: Float, z: Float): Int {
        val i = ((x - ox) / cs).toInt(); val j = ((y - oy) / cs).toInt(); val l = ((z - oz) / cs).toInt()
        if (x < ox || y < oy || z < oz || i >= gx || j >= gy || l >= gz) return -1
        return (i * gy + j) * gz + l
    }
}

class WaterSim(val n: Int) {
    val h = 0.04f
    val radius = 0.0105f
    var k = 34f
    var kNear = 120f
    var tension = 0.94f
    var visc = 0.05f
    var pull = 26f
    var pullMax = 6f
    var damping = 0.5f
    /** Set while water is held: the anchor pulls it after the hand even with gravity on. */
    @Volatile var followHeld = false
    var gravity = false
    var floorY = -0.3f
    /**
     * Room surfaces (tables, walls, sofas...) as thin two-sided rectangles, [PLANE_STRIDE] floats each:
     * centre, normal, first in-plane axis, second in-plane axis, half extents along those two axes.
     */
    val planes = FloatArray(MAX_PLANES * PLANE_STRIDE)
    var nPlanes = 0
    /** Added to every room plane centre: the tracking-to-content offset (Full Space). */
    val planeShift = FloatArray(3)
    /**
     * Each plane's real outline as triangles in its own (u, v) axes about its centre, [MAX_TRIS] per plane:
     * the rectangle alone stuck out past a table's edge, so water rested on air there. 0 triangles = rectangle.
     */
    val planeTris = FloatArray(MAX_PLANES * MAX_TRIS * 6)
    val planeTriCount = IntArray(MAX_PLANES)
    /** Water touching each plane since last read (particle contacts): lights the plane up where it is. */
    val planeHits = FloatArray(MAX_PLANES)
    /** The scanned room mesh the water collides with (Full Space); null = planes only. Set between steps. */
    var room: RoomMeshData? = null
    private val q3 = FloatArray(3)
    private val cp = FloatArray(3)
    /** Per particle: the surface normal it bounced off this substep, scaled by how fast it came in (0 = none). */
    private val bounce = FloatArray(n * 3)

    /** Half size of a box around the origin that holds the water (window and volume); 0 = no walls (Full Space). */
    var wall = 0f
    /** With walls: where the back wall is (z), when it is nearer than -wall (the 2D window's panel). */
    var backZ = -1e9f
    /** With walls: where the front wall is (z), when the box is not centred on the origin (NaN = +wall). */
    var frontZ = Float.NaN
    /** Where Reset puts the water in a window or volume (Full Space uses its own home). */
    val resetAt = floatArrayOf(0f, 0f, 0f)
    /** Egg: the first [yolkN] particles are yolk and hold together around their own centre (0 = plain water). */
    var yolkN = 0
    private val yc = FloatArray(3)

    private val rho0 = latticeDensity(h, 0.5f * h)

    val p = FloatArray(n * 3)
    private val o = FloatArray(n * 3)
    internal val v = FloatArray(n * 3)
    private val dv = FloatArray(n * 3)
    val nc = IntArray(n)

    private val cellOf = IntArray(n)
    private val cellStart = IntArray(CELLS + 1)
    private val cellFill = IntArray(CELLS)
    private val sorted = IntArray(n)
    private val nb = IntArray(n * MAXN)
    private val nq = FloatArray(n * MAXN)

    val anchor = floatArrayOf(0f, 0f, 0f)

    /** Hand-joint spheres (x, y, z, r) that push the water out; set once per step. */
    val cols = FloatArray(MAX_COLLIDERS * 4)
    var nCols = 0
    /** For the sound: how far colliders pushed into the water, and how hard it hit the floor, since last read. */
    var pokes = 0f
    var floorHits = 0f
    val floorAt = FloatArray(3)
    val centroid = floatArrayOf(0f, 0f, 0f)

    /** [fromC]: from the grab point to the water's middle when it took hold (the whole ball follows by it). */
    private class Grab(val idx: IntArray, val off: FloatArray, val target: FloatArray, val fromC: FloatArray = FloatArray(3))
    private val grabs = HashMap<Int, Grab>()

    fun reset(cx: Float, cy: Float, cz: Float) {
        val s = 0.5f * h
        val r = cbrt(n * s * s * s * 3f / (4f * Math.PI.toFloat())) + s
        val pts = ArrayList<FloatArray>()
        var x = -r
        while (x <= r) {
            var y = -r
            while (y <= r) {
                var z = -r
                while (z <= r) {
                    val d = sqrt(x * x + y * y + z * z)
                    if (d <= r) pts.add(floatArrayOf(d, x, y, z))
                    z += s
                }
                y += s
            }
            x += s
        }
        pts.sortBy { it[0] }
        for (i in 0 until n) {
            val q = pts[i % pts.size]
            val b = i * 3
            p[b] = cx + q[1] + jitter(); p[b + 1] = cy + q[2] + jitter(); p[b + 2] = cz + q[3] + jitter()
            o[b] = p[b]; o[b + 1] = p[b + 1]; o[b + 2] = p[b + 2]
            v[b] = 0f; v[b + 1] = 0f; v[b + 2] = 0f
        }
        anchor[0] = cx; anchor[1] = cy; anchor[2] = cz
        centroid[0] = cx; centroid[1] = cy; centroid[2] = cz
        grabs.clear()
    }

    private fun jitter() = ((Math.random() - 0.5) * 1e-3).toFloat()

    /** Grab the water around a point: the nearest particles follow the grabber, bunched together. */
    fun grab(key: Int, px: Float, py: Float, pz: Float): Boolean {
        val near = ArrayList<Pair<Float, Int>>()
        // a particle already held by the other hand stays with it: shared particles were yanked back and forth
        // between two targets and flew off as fragments
        val held = HashSet<Int>()
        for ((k, g) in grabs) if (k != key) for (i in g.idx) held.add(i)
        // the egg: a grab near the yolk takes all of it, as it is (the yolk moves with the hand as one lump);
        // unless the other hand already holds it
        val ny = yolkN.coerceAtMost(n)
        if (ny > 0 && (0 until ny).none { it in held }) {
            var sx = 0f; var sy = 0f; var sz = 0f
            for (i in 0 until ny) { sx += p[i * 3]; sy += p[i * 3 + 1]; sz += p[i * 3 + 2] }
            sx /= ny; sy /= ny; sz /= ny
            val dx = sx - px; val dy = sy - py; val dz = sz - pz
            if (dx * dx + dy * dy + dz * dz < YOLK_GRAB_REACH * YOLK_GRAB_REACH) {
                val idx = IntArray(ny) { it }
                val off = FloatArray(ny * 3)
                for (i in 0 until ny) { val b = i * 3; off[b] = p[b] - px; off[b + 1] = p[b + 1] - py; off[b + 2] = p[b + 2] - pz }
                grabs[key] = Grab(idx, off, floatArrayOf(px, py, pz), floatArrayOf(centroid[0] - px, centroid[1] - py, centroid[2] - pz))
                return true
            }
        }
        var r = 0.07f
        while (r <= 0.2f && near.size < 12) {
            near.clear()
            for (i in 0 until n) {
                if (i in held) continue
                val b = i * 3
                val dx = p[b] - px; val dy = p[b + 1] - py; val dz = p[b + 2] - pz
                val d = sqrt(dx * dx + dy * dy + dz * dz)
                if (d < r) near.add(d to i)
            }
            r += 0.045f
        }
        if (near.isEmpty()) return false
        near.sortBy { it.first }
        val m = minOf(near.size, 140)
        val idx = IntArray(m)
        val off = FloatArray(m * 3)
        for (k in 0 until m) {
            val i = near[k].second
            val b = i * 3
            idx[k] = i
            // as the web version: drawn together to 55% around the grab point, so a pinch tugs a little of the
            // water out toward the fingers (held as they were, a pinch changed nothing)
            off[k * 3] = (p[b] - px) * 0.55f
            off[k * 3 + 1] = (p[b + 1] - py) * 0.55f
            off[k * 3 + 2] = (p[b + 2] - pz) * 0.55f
        }
        grabs[key] = Grab(idx, off, floatArrayOf(px, py, pz), floatArrayOf(centroid[0] - px, centroid[1] - py, centroid[2] - pz))
        return true
    }

    /** Where the held water's middle should be: the grab points (averaged over hands) plus their offsets to it. */
    fun heldAnchor(out: FloatArray): Boolean {
        if (grabs.isEmpty()) return false
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        for (g in grabs.values) for (k in 0..2) out[k] += g.target[k] + g.fromC[k]
        for (k in 0..2) out[k] /= grabs.size
        return true
    }

    /** How far (m) a grab point may move per frame, and how much of the way held particles go to it per substep. */
    var maxGrabStep = MAX_GRAB_STEP
    var grabPull = 0.3f

    fun moveGrab(key: Int, px: Float, py: Float, pz: Float) {
        // at most 5 cm a step: a one-frame jump in hand tracking became a burst of velocity, then flying fragments
        grabs[key]?.target?.let {
            val dx = px - it[0]; val dy = py - it[1]; val dz = pz - it[2]
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            val k = if (d > maxGrabStep) maxGrabStep / d else 1f
            it[0] += dx * k; it[1] += dy * k; it[2] += dz * k
        }
    }

    /**
     * Lets go. The water keeps its motion, like letting go of it in the volume (stopping it dead at release made
     * the stretched part snap back: a rebound). With [capSpeed] (Full Space), no particle keeps more than that
     * speed, so a flick of the hand does not throw the water across the room.
     */
    fun release(key: Int, capSpeed: Float = 0f) {
        grabs.remove(key) ?: return
        if (capSpeed <= 0f) return
        for (i in 0 until n) {
            val b = i * 3
            val s2 = v[b] * v[b] + v[b + 1] * v[b + 1] + v[b + 2] * v[b + 2]
            if (s2 > capSpeed * capSpeed) { val k = capSpeed / sqrt(s2); v[b] *= k; v[b + 1] *= k; v[b + 2] *= k }
        }
    }

    /**
     * Puts any particle whose position or velocity stopped being a number back at the centroid, at rest.
     * One NaN made the mesher throw every frame, and the ball froze in place. Returns how many it fixed.
     */
    fun sanitize(): Int {
        var bad = 0
        val cx = if (centroid[0].isFinite()) centroid[0] else anchor[0]
        val cy = if (centroid[1].isFinite()) centroid[1] else anchor[1]
        val cz = if (centroid[2].isFinite()) centroid[2] else anchor[2]
        for (i in 0 until n) {
            val b = i * 3
            if (p[b].isFinite() && p[b + 1].isFinite() && p[b + 2].isFinite() &&
                v[b].isFinite() && v[b + 1].isFinite() && v[b + 2].isFinite()) continue
            bad++
            p[b] = cx + (i % 7 - 3) * 0.004f; p[b + 1] = cy + (i % 5 - 2) * 0.004f; p[b + 2] = cz + (i % 3 - 1) * 0.004f
            o[b] = p[b]; o[b + 1] = p[b + 1]; o[b + 2] = p[b + 2]
            v[b] = 0f; v[b + 1] = 0f; v[b + 2] = 0f
        }
        return bad
    }

    fun splash(px: Float, py: Float, pz: Float, strength: Float = 1.4f, radius: Float = 0.12f) {
        for (i in 0 until n) {
            val b = i * 3
            val dx = p[b] - px; val dy = p[b + 1] - py; val dz = p[b + 2] - pz
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            if (d > radius || d < 1e-5f) continue
            val f = strength * (1 - d / radius) / d
            v[b] += dx * f; v[b + 1] += dy * f + 0.3f * strength * (1 - d / radius); v[b + 2] += dz * f
        }
    }

    fun updateCentroid() {
        var x = 0f; var y = 0f; var z = 0f
        for (i in 0 until n) { val b = i * 3; x += p[b]; y += p[b + 1]; z += p[b + 2] }
        var cx = x / n; var cy = y / n; var cz = z / n
        var m = 0; x = 0f; y = 0f; z = 0f
        for (i in 0 until n) {
            val b = i * 3
            val dx = p[b] - cx; val dy = p[b + 1] - cy; val dz = p[b + 2] - cz
            if (dx * dx + dy * dy + dz * dz > 0.09f) continue
            x += p[b]; y += p[b + 1]; z += p[b + 2]; m++
        }
        if (m > n * 0.2f) { cx = x / m; cy = y / m; cz = z / m }
        centroid[0] = cx; centroid[1] = cy; centroid[2] = cz
    }

    fun step(dtIn: Float) {
        val dt = minOf(dtIn, 1f / 30f)
        if (dt <= 1e-4f) return
        val s = if (dt > 1f / 55f) 3 else 2
        val sdt = dt / s
        repeat(s) { substep(sdt) }
        updateCentroid()
    }

    private fun substep(dt: Float) {
        val ax = anchor[0]; val ay = anchor[1]; val az = anchor[2]
        val ny = yolkN.coerceAtMost(n)
        if (ny > 0) {
            var sx = 0f; var sy = 0f; var sz = 0f
            for (i in 0 until ny) { sx += p[i * 3]; sy += p[i * 3 + 1]; sz += p[i * 3 + 2] }
            yc[0] = sx / ny; yc[1] = sy / ny; yc[2] = sz / ny
            // very strong surface tension: the yolk wobbles as one lump instead of flowing like the white
            var mx = 0f; var my = 0f; var mz = 0f
            for (i in 0 until ny) { mx += v[i * 3]; my += v[i * 3 + 1]; mz += v[i * 3 + 2] }
            mx /= ny; my /= ny; mz /= ny
            for (i in 0 until ny) {
                val b = i * 3
                v[b] += (mx - v[b]) * YOLK_STIFF; v[b + 1] += (my - v[b + 1]) * YOLK_STIFF; v[b + 2] += (mz - v[b + 2]) * YOLK_STIFF
            }
        }
        // held with gravity on, the water still follows the hand (the anchor's pull on top of gravity)
        val follow = !gravity || followHeld
        val damp = if (follow) exp(-damping * dt) else 1f
        val g = if (gravity) -9.81f * dt else 0f
        for (i in 0 until n) {
            val b = i * 3
            if (gravity) v[b + 1] += g
            if (follow) {
                val lone = nc[i] < LONE
                val kk = if (lone) pull * 4 else pull
                val am = if (lone) pullMax * 2.5f else pullMax
                var fx = (ax - p[b]) * kk; var fy = (ay - p[b + 1]) * kk; var fz = (az - p[b + 2]) * kk
                val f = sqrt(fx * fx + fy * fy + fz * fz)
                if (f > am) { val sc = am / f; fx *= sc; fy *= sc; fz *= sc }
                v[b] = (v[b] + fx * dt) * damp; v[b + 1] = (v[b + 1] + fy * dt) * damp; v[b + 2] = (v[b + 2] + fz * dt) * damp
            }
            if (i < ny) {
                // the yolk's own skin: a stiff pull toward the yolk's centre keeps it one round lump inside the white
                var fx = (yc[0] - p[b]) * YOLK_PULL; var fy = (yc[1] - p[b + 1]) * YOLK_PULL; var fz = (yc[2] - p[b + 2]) * YOLK_PULL
                val f = sqrt(fx * fx + fy * fy + fz * fz)
                if (f > YOLK_MAX) { val sc = YOLK_MAX / f; fx *= sc; fy *= sc; fz *= sc }
                v[b] += fx * dt; v[b + 1] += fy * dt; v[b + 2] += fz * dt
            }
            o[b] = p[b]; o[b + 1] = p[b + 1]; o[b + 2] = p[b + 2]
            p[b] += v[b] * dt; p[b + 1] += v[b + 1] * dt; p[b + 2] += v[b + 2] * dt
        }
        for (gr in grabs.values) {
            val t = gr.target
            for (k in gr.idx.indices) {
                val b = gr.idx[k] * 3
                p[b] += (t[0] + gr.off[k * 3] - p[b]) * grabPull
                p[b + 1] += (t[1] + gr.off[k * 3 + 1] - p[b + 1]) * grabPull
                p[b + 2] += (t[2] + gr.off[k * 3 + 2] - p[b + 2]) * grabPull
            }
        }
        neighbours()
        relax(dt)
        if (gravity) puddle()
        collide()
        val idt = 1f / dt
        for (i in 0 until n) {
            val b = i * 3
            var vx = (p[b] - o[b]) * idt; var vy = (p[b + 1] - o[b + 1]) * idt; var vz = (p[b + 2] - o[b + 2]) * idt
            // a hard push (a joint sphere landing inside the water, a snapped grab) moves particles in one step;
            // uncapped, that displacement came out as a velocity that sent droplets across the room
            val sp2 = vx * vx + vy * vy + vz * vz
            if (sp2 > MAX_SPEED * MAX_SPEED) { val k = MAX_SPEED / sqrt(sp2); vx *= k; vy *= k; vz *= k }
            if (bounce[b] != 0f || bounce[b + 1] != 0f || bounce[b + 2] != 0f) {
                vx += bounce[b] * idt; vy += bounce[b + 1] * idt; vz += bounce[b + 2] * idt
                bounce[b] = 0f; bounce[b + 1] = 0f; bounce[b + 2] = 0f
            }
            // landing from high up: the squeezed column threw particles sideways across the floor and the water
            // shattered; resting water under gravity spreads no faster than PUDDLE_MAX_SPREAD
            if (gravity && grounded[i] > 0) {
                val h2 = vx * vx + vz * vz
                if (h2 > PUDDLE_MAX_SPREAD * PUDDLE_MAX_SPREAD) { val k = PUDDLE_MAX_SPREAD / sqrt(h2); vx *= k; vz *= k }
                if (vy > 0f) vy *= 0.3f
            }
            v[b] = vx; v[b + 1] = vy; v[b + 2] = vz
        }
        viscosity()
    }

    private fun neighbours() {
        val ih = 1f / h; val h2 = h * h
        cellStart.fill(0)
        for (i in 0 until n) {
            val b = i * 3
            val c = hash(floor(p[b] * ih).toInt(), floor(p[b + 1] * ih).toInt(), floor(p[b + 2] * ih).toInt())
            cellOf[i] = c; cellStart[c + 1]++
        }
        for (c in 0 until CELLS) cellStart[c + 1] += cellStart[c]
        System.arraycopy(cellStart, 0, cellFill, 0, CELLS)
        for (i in 0 until n) sorted[cellFill[cellOf[i]]++] = i
        val seen = IntArray(27)
        for (i in 0 until n) {
            val b = i * 3
            val x = p[b]; val y = p[b + 1]; val z = p[b + 2]
            val cx = floor(x * ih).toInt(); val cy = floor(y * ih).toInt(); val cz = floor(z * ih).toInt()
            val base = i * MAXN
            var cnt = 0; var ns = 0
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                val c = hash(cx + dx, cy + dy, cz + dz)
                var dup = false
                for (s in 0 until ns) if (seen[s] == c) { dup = true; break }
                if (dup) continue
                seen[ns++] = c
                var k = cellStart[c]
                val e = cellStart[c + 1]
                while (k < e && cnt < MAXN) {
                    val j = sorted[k++]
                    if (j == i) continue
                    val jb = j * 3
                    val ex = p[jb] - x; val ey = p[jb + 1] - y; val ez = p[jb + 2] - z
                    if (ex * ex + ey * ey + ez * ez < h2) nb[base + cnt++] = j
                }
            }
            nc[i] = cnt
        }
    }

    /**
     * With gravity, water resting on a surface keeps together as one puddle instead of spreading into droplets:
     * a resting particle near the edge (few neighbours) is drawn toward its neighbours, and one cut off (a
     * droplet) slides back toward the puddle it fell from, along the surface. Like surface tension on a table.
     */
    private fun puddle() {
        // the puddle's middle: where the resting water is
        var gx = 0f; var gy = 0f; var gz = 0f; var gn = 0
        for (i in 0 until n) {
            if (grounded[i] <= 0) continue
            val b = i * 3
            gx += p[b]; gy += p[b + 1]; gz += p[b + 2]; gn++
        }
        if (gn > 0) { gx /= gn; gy /= gn; gz /= gn }
        val ny = yolkN.coerceAtMost(n)
        for (i in 0 until n) {
            if (grounded[i] <= 0) continue
            grounded[i]--
            val b = i * 3; val base = i * MAXN; val m = nc[i]
            if (i < ny) {
                // the yolk stays one lump on the white: a yolk particle drifted away slides back to the yolk's
                // middle (the white's pulls tore it in two)
                val dx = yc[0] - p[b]; val dz = yc[2] - p[b + 2]
                val d = sqrt(dx * dx + dz * dz)
                if (d > YOLK_SPREAD) { val st = minOf(YOLK_GATHER, d - YOLK_SPREAD) / d; p[b] += dx * st; p[b + 2] += dz * st }
                continue
            }
            if (m < PUDDLE_EDGE) {
                // an edge particle: toward its neighbours' middle, across the surface only
                var sx = 0f; var sz = 0f; var sw = 0f
                for (k in 0 until m) {
                    val q = nq[base + k]
                    if (q <= 0f) continue
                    val jb = nb[base + k] * 3
                    sx += q * p[jb]; sz += q * p[jb + 2]; sw += q
                }
                if (sw > 0f) { p[b] += (sx / sw - p[b]) * PUDDLE_COHESION; p[b + 2] += (sz / sw - p[b + 2]) * PUDDLE_COHESION }
            }
            if (m < PUDDLE_STRAY && gn > n / 5) {
                // a droplet cut off: back toward the puddle, if it lies on the same surface (within 15 cm of
                // height) and not across the room
                val dx = gx - p[b]; val dz = gz - p[b + 2]
                val d = sqrt(dx * dx + dz * dz)
                if (d > 0.02f && d < 1.2f && kotlin.math.abs(gy - p[b + 1]) < 0.15f) {
                    val st = minOf(PUDDLE_GATHER, d * 0.5f) / d
                    p[b] += dx * st; p[b + 2] += dz * st
                }
            }
        }
    }

    private fun relax(dt: Float) {
        val ih = 1f / h; val h2 = h * h; val dt2 = dt * dt; val maxD = 0.1f * h
        for (i in 0 until n) {
            val b = i * 3; val base = i * MAXN; val m = nc[i]
            val x = p[b]; val y = p[b + 1]; val z = p[b + 2]
            var rho = 0f; var rhoN = 0f
            for (k in 0 until m) {
                val jb = nb[base + k] * 3
                val ex = p[jb] - x; val ey = p[jb + 1] - y; val ez = p[jb + 2] - z
                val d2 = ex * ex + ey * ey + ez * ez
                if (d2 >= h2) { nq[base + k] = 0f; continue }
                val q = 1 - sqrt(d2) * ih
                nq[base + k] = q; rho += q * q; rhoN += q * q * q
            }
            var pr = k * (rho - rho0)
            if (pr < 0) pr *= tension
            val prN = kNear * rhoN
            var ax = 0f; var ay = 0f; var az = 0f
            for (kk in 0 until m) {
                val q = nq[base + kk]
                if (q <= 0f) continue
                val jb = nb[base + kk] * 3
                val ex = p[jb] - x; val ey = p[jb + 1] - y; val ez = p[jb + 2] - z
                val r = sqrt(ex * ex + ey * ey + ez * ez)
                if (r < 1e-6f) continue
                var d = dt2 * (pr * q + prN * q * q)
                if (d > maxD) d = maxD else if (d < -maxD) d = -maxD
                val s = 0.5f * d / r
                val ux = ex * s; val uy = ey * s; val uz = ez * s
                p[jb] += ux; p[jb + 1] += uy; p[jb + 2] += uz
                ax -= ux; ay -= uy; az -= uz
            }
            p[b] += ax; p[b + 1] += ay; p[b + 2] += az
        }
    }

    /** Per particle: substeps left before touching a surface counts as a new impact again (0 = free). */
    private val touching = ByteArray(n)
    /** Per particle: substeps left in which it counts as resting on an upward surface (floor, table, seat). */
    private val grounded = ByteArray(n)
    /** Set while handling one particle: it touched a surface this substep. */
    private var touchedNow = false

    private fun collide() {
        val fy = floorY + radius
        val nc = nCols
        for (i in 0 until n) {
            val b = i * 3
            var x = p[b]; var y = p[b + 1]; var z = p[b + 2]
            touchedNow = false
            val fresh = touching[i].toInt() == 0
            for (c in 0 until nc) {
                val cb = c * 4
                val rr = cols[cb + 3] + radius
                val dx = x - cols[cb]; val dy = y - cols[cb + 1]; val dz = z - cols[cb + 2]
                val d2 = dx * dx + dy * dy + dz * dz
                if (d2 < rr * rr) {
                    val d = sqrt(d2).coerceAtLeast(1e-6f); val s = rr / d
                    x = cols[cb] + dx * s; y = cols[cb + 1] + dy * s; z = cols[cb + 2] + dz * s
                    pokes += rr - d
                }
            }
            if (y < fy) {
                val fall = o[b + 1] - y                      // how far it dropped this substep: impact strength
                touchedNow = true
                if (fall > 4e-3f && fresh) { floorHits += fall; floorAt[0] = x; floorAt[1] = floorY; floorAt[2] = z }
                y = fy
                grounded[i] = GROUND_HOLD
                x = o[b] + (x - o[b]) * 0.75f                 // the floor, with friction
                z = o[b + 2] + (z - o[b + 2]) * 0.75f
            }
            // with a scanned mesh the planes stand aside: they sat a few cm off the real surfaces
            // planes as well as the mesh: the scan leaves blank, plain walls out, and plane detection finds them
            val np = nPlanes
            for (q in 0 until np) {
                val pb = q * PLANE_STRIDE
                val ox = planes[pb] + planeShift[0]; val oy = planes[pb + 1] + planeShift[1]; val oz = planes[pb + 2] + planeShift[2]
                val rx = x - ox; val ry = y - oy; val rz = z - oz
                val nx = planes[pb + 3]; val ny = planes[pb + 4]; val nz = planes[pb + 5]
                val d = rx * nx + ry * ny + rz * nz
                // which side it came from decides which face it lands on (water rests on a table and runs off
                // a wall from either side)
                val orx = o[b] - ox; val ory = o[b + 1] - oy; val orz = o[b + 2] - oz
                val od = orx * nx + ory * ny + orz * nz
                // crossed the plane this substep: caught even when it ends up well past it (only touching
                // within a radius let fast drops slip through)
                val crossed = (od > 0f) != (d > 0f)
                if (!crossed && (d > radius || d < -radius)) continue
                // is it over the plane's outline: where it crossed, or where it is
                var ex = rx; var ey = ry; var ez = rz
                if (crossed) { val f = od / (od - d); ex = orx + (rx - orx) * f; ey = ory + (ry - ory) * f; ez = orz + (rz - orz) * f }
                val a = ex * planes[pb + 6] + ey * planes[pb + 7] + ez * planes[pb + 8]
                if (a > planes[pb + 12] || a < -planes[pb + 12]) continue
                val c = ex * planes[pb + 9] + ey * planes[pb + 10] + ez * planes[pb + 11]
                if (c > planes[pb + 13] || c < -planes[pb + 13]) continue
                if (planeTriCount[q] > 0 && !insideOutline(q, a, c)) continue
                val side = if (od >= 0f) 1f else -1f
                val push = side * radius - d
                val fall = kotlin.math.abs(od - d)
                touchedNow = true
                if (fall > 4e-3f && fresh) { floorHits += fall; floorAt[0] = x; floorAt[1] = y; floorAt[2] = z }
                planeHits[q] += 1f
                x += nx * push; y += ny * push; z += nz * push
                // friction along the surface: a table holds the water a little, a wall hardly at all (with the
                // floor's friction on every surface the water clung to walls and hung there)
                val up = ny * side > 0.7f
                if (up) grounded[i] = GROUND_HOLD
                val keep = if (up && gravity) PLANE_KEEP_PUDDLE else if (ny > 0.7f || ny < -0.7f) PLANE_KEEP_FLAT else PLANE_KEEP_WALL
                val tx = x - o[b]; val ty = y - o[b + 1]; val tz = z - o[b + 2]
                val tn = tx * nx + ty * ny + tz * nz
                x = o[b] + (tx - nx * tn) * keep + nx * tn
                y = o[b + 1] + (ty - ny * tn) * keep + ny * tn
                z = o[b + 2] + (tz - nz * tn) * keep + nz * tn
                // came in fast: bounce back off it
                val inward = (od - d) * side
                if (inward > 0f) { val e = restitution(up); bounce[b] = nx * side * inward * e; bounce[b + 1] = ny * side * inward * e; bounce[b + 2] = nz * side * inward * e }
            }
            val rm = room
            if (rm != null && rm.count > 0) {
                q3[0] = x; q3[1] = y; q3[2] = z
                collideMesh(rm, b)
                x = q3[0]; y = q3[1]; z = q3[2]
            }
            if (wall > 0f) {
                val w = wall - radius
                if (x < -w) x = -w else if (x > w) x = w
                if (y > w) y = w
                val zb = maxOf(-w, backZ + radius)
                val zf = if (frontZ.isNaN()) w else frontZ - radius
                if (z < zb) z = zb else if (z > zf) z = zf
            }
            p[b] = x; p[b + 1] = y; p[b + 2] = z
            // a drop resting on or sliding along a surface is not a new splash: it sounds again only after it
            // has been off every surface for a while
            touching[i] = if (touchedNow) TOUCH_HOLD else if (touching[i] > 0) (touching[i] - 1).toByte() else 0
        }
    }

    /** Replaces the room planes (call between steps, on the thread that steps). */
    fun applyRoom(r: RoomPlanes) {
        nPlanes = 0
        System.arraycopy(r.planes, 0, planes, 0, r.n * PLANE_STRIDE)
        System.arraycopy(r.tris, 0, planeTris, 0, r.n * MAX_TRIS * 6)
        System.arraycopy(r.triCount, 0, planeTriCount, 0, r.n)
        planeHits.fill(0f)
        nPlanes = r.n
    }

    /**
     * Keeps particle [b] (at q3, from o) on the side of the room mesh it came from, [radius] off the surface:
     * the triangles near it, either touched or crossed this substep (so a fast drop does not slip through).
     */
    private fun collideMesh(rm: RoomMeshData, b: Int) {
        // the mesh is in tracking space: work there (planeShift is tracking -> content) and shift back after
        val s0 = planeShift[0]; val s1 = planeShift[1]; val s2 = planeShift[2]
        q3[0] -= s0; q3[1] -= s1; q3[2] -= s2
        val ob0 = o[b] - s0; val ob1 = o[b + 1] - s1; val ob2 = o[b + 2] - s2
        collideMeshLocal(rm, b, ob0, ob1, ob2)
        q3[0] += s0; q3[1] += s1; q3[2] += s2
    }

    private fun collideMeshLocal(rm: RoomMeshData, b: Int, ob0: Float, ob1: Float, ob2: Float) {
        // the triangles filed where it ends up and where it came from: one crossed in the neighbouring cell
        // let it slip through
        val c = rm.cell(q3[0], q3[1], q3[2])
        val co = rm.cell(ob0, ob1, ob2)
        if (c >= 0) collideMeshCell(rm, b, ob0, ob1, ob2, c)
        if (co >= 0 && co != c) collideMeshCell(rm, b, ob0, ob1, ob2, co)
    }

    private fun collideMeshCell(rm: RoomMeshData, b: Int, ob0: Float, ob1: Float, ob2: Float, c: Int) {
        val tri = rm.tri
        for (s in rm.cellStart[c] until rm.cellStart[c + 1]) {
            val t = rm.cellTris[s]
            val k = t * 9
            val nx = rm.nrm[t * 3]; val ny = rm.nrm[t * 3 + 1]; val nz = rm.nrm[t * 3 + 2]
            val x = q3[0]; val y = q3[1]; val z = q3[2]
            val sp = (x - tri[k]) * nx + (y - tri[k + 1]) * ny + (z - tri[k + 2]) * nz
            val so = (ob0 - tri[k]) * nx + (ob1 - tri[k + 1]) * ny + (ob2 - tri[k + 2]) * nz
            val crossed = so * sp < 0f
            if (!crossed && (sp > radius || sp < -radius)) continue
            // where it meets the triangle's plane (crossing) or the point itself (touching), then the nearest
            // point of the triangle to that
            var px = x; var py = y; var pz = z
            if (crossed) { val f = so / (so - sp); px = ob0 + (x - ob0) * f; py = ob1 + (y - ob1) * f; pz = ob2 + (z - ob2) * f }
            closestOnTri(px, py, pz, tri, k)
            val dx = px - cp[0]; val dy = py - cp[1]; val dz = pz - cp[2]
            val d2 = dx * dx + dy * dy + dz * dz
            if (d2 > radius * radius) continue
            val side = if (so > 1e-6f || (so > -1e-6f && sp >= 0f)) 1f else -1f
            // onto the side it came from, a radius off the surface
            val push = side * radius - sp
            var x2 = x + nx * push; var y2 = y + ny * push; var z2 = z + nz * push
            val up = ny * side > 0.7f
            if (up) grounded[b / 3] = GROUND_HOLD
            val keep = if (up && gravity) PLANE_KEEP_PUDDLE else if (ny > 0.7f || ny < -0.7f) PLANE_KEEP_FLAT else PLANE_KEEP_WALL
            val tx = x2 - ob0; val ty = y2 - ob1; val tz = z2 - ob2
            val tn = tx * nx + ty * ny + tz * nz
            x2 = ob0 + (tx - nx * tn) * keep + nx * tn
            y2 = ob1 + (ty - ny * tn) * keep + ny * tn
            z2 = ob2 + (tz - nz * tn) * keep + nz * tn
            q3[0] = x2; q3[1] = y2; q3[2] = z2
            val inward = (so - sp) * side
            touchedNow = true
            if (inward > 4e-3f && touching[b / 3].toInt() == 0) { floorHits += inward; floorAt[0] = x2; floorAt[1] = y2; floorAt[2] = z2 }
            if (inward > 0f) { val e = restitution(up); bounce[b] = nx * side * inward * e; bounce[b + 1] = ny * side * inward * e; bounce[b + 2] = nz * side * inward * e }
            rm.hits[rm.piece[t]] += 1f
        }
    }

    /** The point of triangle tri[k..k+8] nearest to p, into cp (Ericson, Real-Time Collision Detection 5.1.5). */
    private fun closestOnTri(px: Float, py: Float, pz: Float, tri: FloatArray, k: Int) {
        val ax = tri[k]; val ay = tri[k + 1]; val az = tri[k + 2]
        val abx = tri[k + 3] - ax; val aby = tri[k + 4] - ay; val abz = tri[k + 5] - az
        val acx = tri[k + 6] - ax; val acy = tri[k + 7] - ay; val acz = tri[k + 8] - az
        val apx = px - ax; val apy = py - ay; val apz = pz - az
        val d1 = abx * apx + aby * apy + abz * apz; val d2 = acx * apx + acy * apy + acz * apz
        if (d1 <= 0f && d2 <= 0f) { cp[0] = ax; cp[1] = ay; cp[2] = az; return }
        val bpx = px - tri[k + 3]; val bpy = py - tri[k + 4]; val bpz = pz - tri[k + 5]
        val d3 = abx * bpx + aby * bpy + abz * bpz; val d4 = acx * bpx + acy * bpy + acz * bpz
        if (d3 >= 0f && d4 <= d3) { cp[0] = tri[k + 3]; cp[1] = tri[k + 4]; cp[2] = tri[k + 5]; return }
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) { val v = d1 / (d1 - d3); cp[0] = ax + abx * v; cp[1] = ay + aby * v; cp[2] = az + abz * v; return }
        val cpx = px - tri[k + 6]; val cpy = py - tri[k + 7]; val cpz = pz - tri[k + 8]
        val d5 = abx * cpx + aby * cpy + abz * cpz; val d6 = acx * cpx + acy * cpy + acz * cpz
        if (d6 >= 0f && d5 <= d6) { cp[0] = tri[k + 6]; cp[1] = tri[k + 7]; cp[2] = tri[k + 8]; return }
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) { val w = d2 / (d2 - d6); cp[0] = ax + acx * w; cp[1] = ay + acy * w; cp[2] = az + acz * w; return }
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) {
            val w = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            cp[0] = tri[k + 3] + (tri[k + 6] - tri[k + 3]) * w; cp[1] = tri[k + 4] + (tri[k + 7] - tri[k + 4]) * w; cp[2] = tri[k + 5] + (tri[k + 8] - tri[k + 5]) * w; return
        }
        val den = 1f / (va + vb + vc); val v = vb * den; val w = vc * den
        cp[0] = ax + abx * v + acx * w; cp[1] = ay + aby * v + acy * w; cp[2] = az + abz * v + acz * w
    }

    /**
     * How much of the speed into a surface comes back out: floating, the water bounces off everything; with
     * gravity a floor or tabletop keeps it (a puddle forms) while a wall or an underside sends it back.
     */
    private fun restitution(up: Boolean) = if (!gravity) BOUNCE_FLOAT else if (up) BOUNCE_GRAVITY else BOUNCE_WALL

    private fun insideOutline(q: Int, a: Float, c: Float): Boolean {
        val base = q * MAX_TRIS * 6
        for (t in 0 until planeTriCount[q]) {
            val k = base + t * 6
            val ax = planeTris[k]; val ay = planeTris[k + 1]; val bx = planeTris[k + 2]; val by = planeTris[k + 3]
            val cx = planeTris[k + 4]; val cy = planeTris[k + 5]
            val d1 = (a - bx) * (ay - by) - (ax - bx) * (c - by)
            val d2 = (a - cx) * (by - cy) - (bx - cx) * (c - cy)
            val d3 = (a - ax) * (cy - ay) - (cx - ax) * (c - ay)
            val neg = d1 < 0f || d2 < 0f || d3 < 0f
            val pos = d1 > 0f || d2 > 0f || d3 > 0f
            if (!(neg && pos)) return true
        }
        return false
    }

    private fun viscosity() {
        for (i in 0 until n) {
            val b = i * 3; val base = i * MAXN; val m = nc[i]
            var sx = 0f; var sy = 0f; var sz = 0f; var sw = 0f
            for (k in 0 until m) {
                val q = nq[base + k]
                if (q <= 0f) continue
                val jb = nb[base + k] * 3
                sx += q * (v[jb] - v[b]); sy += q * (v[jb + 1] - v[b + 1]); sz += q * (v[jb + 2] - v[b + 2]); sw += q
            }
            // a little thicker with gravity: it flows out as one sheet rather than tearing into streams
            if (sw > 0) { val f = (if (gravity) maxOf(visc, 0.12f) else visc) / sw; dv[b] = sx * f; dv[b + 1] = sy * f; dv[b + 2] = sz * f }
            else { dv[b] = 0f; dv[b + 1] = 0f; dv[b + 2] = 0f }
        }
        for (i in 0 until n) {
            val b = i * 3
            var vx = v[b] + dv[b]; var vy = v[b + 1] + dv[b + 1]; var vz = v[b + 2] + dv[b + 2]
            val s = sqrt(vx * vx + vy * vy + vz * vz)
            if (s > 5f) { val f = 5f / s; vx *= f; vy *= f; vz *= f }
            v[b] = vx; v[b + 1] = vy; v[b + 2] = vz
        }
    }

    companion object {
        const val YOLK_PULL = 220f
        const val YOLK_MAX = 40f
        /** Per substep, how much each yolk particle's velocity is pulled to the yolk's mean: a skin that moves as one. */
        const val YOLK_STIFF = 0.25f
        /** Share of the particles that are yolk in the egg look. */
        const val YOLK_SHARE = 0.22f
        // a good throw is 3–4 m/s; faster than this is a glitch, not a hand
        const val MAX_SPEED = 4.5f
        const val MAX_PLANES = 48
        const val PLANE_STRIDE = 14
        /** Outline triangles kept per plane. */
        const val MAX_TRIS = 96
        /** Substeps a drop must spend off every surface before its next touch sounds (~0.25 s). */
        const val TOUCH_HOLD: Byte = 40
        /** Share of the along-surface motion kept per substep on a table or ceiling, and on a wall. */
        const val PLANE_KEEP_FLAT = 0.85f
        /** With gravity, of the motion along a surface the water rests on, how much it keeps per substep. */
        const val PLANE_KEEP_PUDDLE = 0.7f
        /** Substeps a particle counts as resting after its last touch of an upward surface. */
        const val GROUND_HOLD: Byte = 6
        /** A resting particle with fewer neighbours than this is at the puddle's edge and is drawn inward. */
        const val PUDDLE_EDGE = 9
        /** How far (of the way) an edge particle moves toward its neighbours per substep. */
        const val PUDDLE_COHESION = 0.06f
        /** How far (m) a cut-off droplet slides back toward the puddle per substep, at most. */
        const val PUDDLE_GATHER = 0.003f
        /** With gravity, the fastest (m/s) resting water may spread across a surface: a fall no longer splashes it apart. */
        const val PUDDLE_MAX_SPREAD = 0.35f
        /** A resting particle with fewer neighbours than this is a stray bit (a droplet or a small splinter) and slides back. */
        const val PUDDLE_STRAY = 7
        /** On a surface, how far (m) from the yolk's middle its particles may lie before they are gathered back. */
        const val YOLK_SPREAD = 0.035f
        /** How far (m) a yolk particle slides back toward the yolk's middle per substep, at most. */
        const val YOLK_GATHER = 0.003f
        /** How near (m) the yolk's middle a grab must land to take hold of the whole yolk. */
        const val YOLK_GRAB_REACH = 0.12f
        const val PLANE_KEEP_WALL = 0.98f
        /** How much of the speed into a surface comes back out, floating and with gravity. */
        const val BOUNCE_FLOAT = 0.35f
        const val BOUNCE_GRAVITY = 0.03f
        /** With gravity, off a wall or the underside of something. */
        const val BOUNCE_WALL = 0.3f
        const val MAX_GRAB_STEP = 0.05f
        /** Full Space: the most speed (m/s) water keeps when let go. */
        const val RELEASE_CAP = 1.2f
        const val MAXN = 48
        const val CELLS = 1 shl 14
        const val LONE = 4
        const val MAX_COLLIDERS = 72

        private fun hash(x: Int, y: Int, z: Int) = ((x * 73856093) xor (y * 19349663) xor (z * 83492791)) and (CELLS - 1)

        private fun latticeDensity(h: Float, s: Float): Float {
            var rho = 0f
            val r = ceil(h / s).toInt()
            for (i in -r..r) for (j in -r..r) for (k in -r..r) {
                if (i == 0 && j == 0 && k == 0) continue
                val q = 1 - sqrt((i * i + j * j + k * k).toFloat()) * s / h
                if (q > 0) rho += q * q
            }
            return rho
        }
    }
}

package com.pocketworlds.app.water

import android.util.Log
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.SortAsUIElementComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.mesh.MeshAnchor
import com.pico.spatial.sense.mesh.MeshTrackingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.nio.ByteBuffer
import kotlin.math.sqrt

private const val TAG = "PocketWorlds"
/**
 * Triangles per drawn piece: its wireframe has twelve vertices per triangle (six per face), so 5000 stays under
 * the 16-bit index limit (at 10000 the indices wrapped and the most-scanned pieces, right in front, drew nothing).
 */
private const val TRIS_PER_PIECE = 5000
/** A piece's drawing is redone only when its triangle count moved this much, or it is this old (ms). */
private const val REDRAW_CHANGE = 0.5f
private const val REDRAW_AGE = 30000L
/** Pieces redrawn per scan at most (new pieces do not count): spreads the cost over several scans. */
private const val MAX_REDRAW = 1
/** Width of a wireframe line, and how far it floats off the surface (so the fill does not hide it). */
private const val WIRE_W = 0.004f
private const val WIRE_LIFT = 0.002f

/** The scanned room as the water collides with it, and its pieces to draw (each lights up where water touches it). */
internal class RoomScan(val tags: List<RoomTag>, 
    val data: RoomMeshData,
    /** The pieces, in [data]'s piece order; some carried over from the last scan. */
    val boards: List<PlaneBoard>,
    /** Boards just made, to add to the scene; and last scan's boards no longer used, to destroy. */
    val added: List<PlaneBoard>,
    val stale: List<PlaneBoard>,
    /** Piece key -> its drawing, to pass to the next scan. */
    val cache: Map<String, DrawnPiece>,
    val key: Long,
)

/** A drawn piece: its board, how many triangles it was drawn with and when. */
internal class DrawnPiece(val board: PlaneBoard, val tris: Int, val at: Long)

/** One piece's geometry, built off the main thread: the triangles, and their wireframe as vertices + indices. */
private class PieceGeo(val key: String, val tri: FloatArray, val fill: FloatArray, val wire: FloatArray, val wireIdx: ShortArray, val wireCol: FloatArray?)

/** A label in the room: what it is, where its triangles are centred (tracking space) and how many there are. */
internal class RoomTag(val label: com.pico.spatial.sense.base.SemanticLabelType, val x: Float, val y: Float, val z: Float, val tris: Int, val area: Float = 0f)

/** The colour each label is drawn in (lines and tags). */
internal fun labelColor(l: com.pico.spatial.sense.base.SemanticLabelType): FloatArray = when (l.name) {
    "FLOOR" -> floatArrayOf(0.35f, 0.9f, 0.45f)
    "CEILING" -> floatArrayOf(0.75f, 0.75f, 0.8f)
    "WALL", "VIRTUAL_WALL" -> floatArrayOf(0.4f, 0.75f, 1f)
    "DOOR", "OPENING" -> floatArrayOf(0.85f, 0.55f, 0.3f)
    "WINDOW", "CURTAIN" -> floatArrayOf(0.55f, 0.95f, 0.95f)
    "TABLE" -> floatArrayOf(1f, 0.8f, 0.25f)
    "SOFA", "CHAIR", "BED" -> floatArrayOf(1f, 0.45f, 0.55f)
    "CABINET", "REFRIGERATOR", "WASHING_MACHINE" -> floatArrayOf(0.75f, 0.5f, 1f)
    "SCREEN", "LAMP", "AIR_CONDITIONER", "WALL_ART" -> floatArrayOf(1f, 1f, 0.55f)
    "PLANT" -> floatArrayOf(0.5f, 1f, 0.3f)
    "BEAM", "COLUMN", "STAIRWAY" -> floatArrayOf(0.9f, 0.7f, 0.6f)
    else -> floatArrayOf(0.6f, 0.65f, 0.7f)   // UNKNOWN
}

/** The label's name in Chinese and English, for the tags. */
internal fun labelName(l: com.pico.spatial.sense.base.SemanticLabelType): String = when (l.name) {
    "FLOOR" -> "地面 Floor"; "CEILING" -> "天花板 Ceiling"; "WALL" -> "墙 Wall"; "VIRTUAL_WALL" -> "虚拟墙 Virtual wall"
    "DOOR" -> "门 Door"; "WINDOW" -> "窗 Window"; "OPENING" -> "开口 Opening"; "TABLE" -> "桌子 Table"
    "SOFA" -> "沙发 Sofa"; "CHAIR" -> "椅子 Chair"; "HUMAN" -> "人 Person"; "BEAM" -> "梁 Beam"; "COLUMN" -> "柱子 Column"
    "CURTAIN" -> "窗帘 Curtain"; "CABINET" -> "柜子 Cabinet"; "BED" -> "床 Bed"; "PLANT" -> "植物 Plant"
    "SCREEN" -> "屏幕 Screen"; "REFRIGERATOR" -> "冰箱 Fridge"; "WASHING_MACHINE" -> "洗衣机 Washer"
    "AIR_CONDITIONER" -> "空调 Air conditioner"; "LAMP" -> "灯 Lamp"; "WALL_ART" -> "挂画 Wall art"; "STAIRWAY" -> "楼梯 Stairs"
    else -> l.name
}

/**
 * The scanned room mesh (scene mesh), as the headset sees it now: drawn as a faint fill with every triangle's
 * edges as lines. Null when tracking gave nothing back; an empty scan (no triangles yet) is still returned so
 * callers can tell "nothing scanned" from "failed". Mesh tracking must already be started; call on the main thread.
 */
internal suspend fun scanRoomMesh(cache: Map<String, DrawnPiece>, log: Boolean = true): RoomScan? {
    val anchors = try {
        withTimeoutOrNull(3000) { withContext(Dispatchers.IO) { MeshTrackingManager.loadAllAnchors() } }
    } catch (e: Exception) {
        Log.w(TAG, "room mesh: tracking failed", e); null
    } ?: return null
    if (log) Log.i(TAG, "room mesh: anchors=${anchors.size} state=${MeshTrackingManager.state}")
    val t0 = System.nanoTime()
    val (pieces, key, tags) = withContext(Dispatchers.Default) { buildPieces(anchors) }
    val t1 = System.nanoTime()
    val boards = ArrayList<PlaneBoard>()
    val added = ArrayList<PlaneBoard>()
    val next = HashMap<String, DrawnPiece>()
    val soup = ArrayList<FloatArray>()
    val now = System.currentTimeMillis()
    var redrawn = 0
    for (g in pieces) {
        // The headset refines what you look at all the time; redrawing each small change cost ~20 ms of meshes on
        // the main thread per piece and made the water stutter. A piece keeps its drawing until it changed a lot
        // or the drawing is old; the water itself always collides with the latest triangles.
        val nt = g.tri.size / 9
        val old = cache[g.key]
        val keep = old != null && old.board.entity.valid && (
            nt == old.tris ||                                                   // unchanged: keep for good
            (kotlin.math.abs(nt - old.tris) <= old.tris * REDRAW_CHANGE && now - old.at < REDRAW_AGE) ||
            redrawn >= MAX_REDRAW)                                              // the rest wait for a later scan
        if (keep) {
            boards.add(old.board); next[g.key] = old; soup.add(g.tri); continue
        }
        try {
            val fillMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(0.45f, 0.75f, 1f, 1f)); setOpacity(0.08f); setDepthWrite(false)
            }
            // plain solid colour: the transparent, UI-sorted wire was only drawn on part of the view
            val wireMat = UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(1f, 1f, 1f, 1f)) }   // the label colours are in the vertices
            val n = g.tri.size / 9
            // lines only: no fill mesh to build (it cost main-thread time and was not shown)
            val wire = rawMesh(g.wire, g.wire.size / 6, g.wireIdx, "room_wire", colors = g.wireCol) ?: continue
            // sorted with the windows by distance like the water (the component does not pass to children,
            // so both get it): otherwise a window was always drawn over the room in front of it
            val e = com.pico.spatial.core.ecs.Entity().also { it.enabled = false }   // lines only, no fill
            val we = ModelEntity(wire, wireMat)
            e.addChild(we)
            val pb = PlaneBoard(e, fillMat, 0.08f, wireMat).also { it.wireEntity = we }
            // the same triangles drawn with the occlusion material: invisible, but real surfaces hide the water
            // (and anything virtual) behind them. Kept apart from the board, which is hidden with Show room off.
            // apart, so an occluder failure never costs the piece itself
            try {
                roomOccluder()?.let { om ->
                    val occ = rawMesh(g.fill, g.fill.size / 6, ShortArray(g.fill.size / 6) { it.toShort() }, "room_occ", normals = true)
                    if (occ != null) pb.occluder = ModelEntity(occ, om)
                }
            } catch (e: Exception) { Log.w(TAG, "room mesh: occluder failed: ${e.message}") }
            pb.centre = FloatArray(4).also { c -> for (q in 0 until g.tri.size / 3) { c[0] += g.tri[q * 3]; c[1] += g.tri[q * 3 + 1]; c[2] += g.tri[q * 3 + 2] }; val m = (g.tri.size / 3).coerceAtLeast(1); c[0] /= m; c[1] /= m; c[2] /= m; c[3] = n.toFloat() }
            boards.add(pb); added.add(pb); next[g.key] = DrawnPiece(pb, nt, now)
            if (old != null) redrawn++
            soup.add(g.tri)
        } catch (e: Exception) { Log.w(TAG, "room mesh: piece failed", e) }
        yield()   // let a frame through between new pieces instead of one long stall
    }
    val stale = cache.filter { (k, v) -> next[k] !== v }.values.map { it.board }
    val all = FloatArray(soup.sumOf { it.size })
    val pieceOf = IntArray(all.size / 9)
    var o = 0
    soup.forEachIndexed { p, t -> System.arraycopy(t, 0, all, o, t.size); for (q in 0 until t.size / 9) pieceOf[o / 9 + q] = p; o += t.size }
    val data = withContext(Dispatchers.Default) { RoomMeshData(all, pieceOf, boards.size) }
    Log.i(TAG, "room mesh: pieces=${boards.size} new=${added.size} gone=${stale.size} triangles=${data.count} build=${(t1 - t0) / 1000000}ms draw=${(System.nanoTime() - t1) / 1000000}ms")
    return RoomScan(tags, data, boards, added, stale, next, key)
}

/** The anchors' triangles in world space (people left out), cut into pieces, with fill and wireframe geometry. */
private var lastDiag = 0L

private fun buildPieces(anchors: Array<MeshAnchor>): Triple<List<PieceGeo>, Long, List<RoomTag>> {
    val tags = ArrayList<RoomTag>()
    var key = anchors.size.toLong()
    val out = ArrayList<PieceGeo>()
    // diagnosis: which labels the triangles carry, how many are left out as people, and where the anchors are
    if (System.currentTimeMillis() - lastDiag > 15000) {
        lastDiag = System.currentTimeMillis()
        val hist = HashMap<String, Int>()
        for (a in anchors) {
            val perTri = a.semantics.size == a.indices.size / 3
            if (!perTri) hist["(per-anchor ${a.semantics.size} for ${a.indices.size / 3} tris)"] = (hist["(per-anchor ${a.semantics.size} for ${a.indices.size / 3} tris)"] ?: 0) + 1
            else for (l in a.semantics) hist[l.name] = (hist[l.name] ?: 0) + 1
        }
        Log.i(TAG, "room mesh diag: labels=$hist")
        for (a in anchors) {
            val vd = StringBuilder()
            val w = worldVertices(a, vd)
            var cx = 0f; var cy = 0f; var cz = 0f
            for (v in w) { cx += v.x; cy += v.y; cz += v.z }
            val n = w.size.coerceAtLeast(1)
            val human = if (a.semantics.size == a.indices.size / 3) a.semantics.count { it == com.pico.spatial.sense.base.SemanticLabelType.HUMAN } else -1
            Log.i(TAG, "room mesh diag: anchor at=${a.transform.position} centre=(${cx / n}, ${cy / n}, ${cz / n}) tris=${a.indices.size / 3} human=$human bbox=${a.boundingBoxSize}$vd")
        }
    }
    for (a in anchors) {
        val w = worldVertices(a)
        val all = a.indices
        if (w.size < 3 || all.size < 3) continue
        val sem = a.semantics
        // labels come per vertex (the docs; some anchors happen to have one per triangle): a triangle takes the
        // label most of its corners carry
        val perVertex = sem.size == w.size
        val perTri = !perVertex && sem.size == all.size / 3
        val tri = ArrayList<Float>(all.size * 3)
        val labs = ArrayList<com.pico.spatial.sense.base.SemanticLabelType>(all.size / 3)
        val sums = HashMap<com.pico.spatial.sense.base.SemanticLabelType, FloatArray>()
        for (t in 0 until all.size / 3) {
            val i0 = all[t * 3]; val i1 = all[t * 3 + 1]; val i2 = all[t * 3 + 2]
            if (i0 !in w.indices || i1 !in w.indices || i2 !in w.indices) continue
            val lab = when {
                perVertex -> { val a0 = sem[i0]; val a1 = sem[i1]; val a2 = sem[i2]; if (a1 == a2) a1 else a0 }
                perTri -> sem[t]
                else -> com.pico.spatial.sense.base.SemanticLabelType.UNKNOWN
            }
            if (lab == com.pico.spatial.sense.base.SemanticLabelType.HUMAN) continue   // people are not the room
            labs.add(lab)
            val acc = sums.getOrPut(lab) { FloatArray(4) }
            for (i in intArrayOf(i0, i1, i2)) { val v = w[i]; tri.add(v.x); tri.add(v.y); tri.add(v.z); acc[0] += v.x; acc[1] += v.y; acc[2] += v.z }
            acc[3] += 1f
        }
        for ((lab, acc) in sums) if (lab != com.pico.spatial.sense.base.SemanticLabelType.UNKNOWN && acc[3] >= 4f)
            tags.add(RoomTag(lab, acc[0] / (acc[3] * 3), acc[1] / (acc[3] * 3), acc[2] / (acc[3] * 3), acc[3].toInt()))
        key = key * 31 + tri.size
        if (w.isNotEmpty()) key = key * 31 + Math.round(w[0].x * 100f) * 7 + Math.round(w[0].z * 100f)
        val arr = tri.toFloatArray()
        // a piece is the same piece across scans when it is the same part of the same anchor
        var k = 0
        while (k < arr.size) {
            val end = minOf(arr.size, k + TRIS_PER_PIECE * 9)
            out.add(pieceGeo("${a.anchorUUID}:$k", arr.copyOfRange(k, end), labs.subList(k / 9, end / 9)))
            k = end
        }
    }
    return Triple(out, key, mergeTags(tags))
}

/** Same-label tags closer than 1 m become one, weighted by their triangles, so a wall reads once. */
private fun mergeTags(tags: List<RoomTag>): List<RoomTag> {
    val out = ArrayList<RoomTag>()
    for (t in tags.sortedByDescending { it.tris }) {
        val i = out.indexOfFirst { it.label == t.label && (it.x - t.x) * (it.x - t.x) + (it.y - t.y) * (it.y - t.y) + (it.z - t.z) * (it.z - t.z) < 1f }
        if (i < 0) { out.add(t); continue }
        val o = out[i]; val n = o.tris + t.tris
        out[i] = RoomTag(o.label, (o.x * o.tris + t.x * t.tris) / n, (o.y * o.tris + t.y * t.tris) / n, (o.z * o.tris + t.z * t.tris) / n, n)
    }
    return out.take(40)
}

/**
 * Fill: three unshared vertices per triangle (position + normal). Wireframe: each triangle's three edges as
 * bands [WIRE_W] wide lying in the triangle (its corners and the same corners pulled toward the incentre, so the
 * band is even), lifted [WIRE_LIFT] off it on both faces.
 */
private fun pieceGeo(key: String, tri: FloatArray, labels: List<com.pico.spatial.sense.base.SemanticLabelType>? = null): PieceGeo {
    val n = tri.size / 9
    val col = labels?.let { FloatArray(n * 12 * 3) }
    val fill = FloatArray(n * 18)
    val wire = FloatArray(n * 12 * 6)
    val idx = ShortArray(n * 36)
    for (t in 0 until n) {
        val k = t * 9
        val ax = tri[k]; val ay = tri[k + 1]; val az = tri[k + 2]
        val bx = tri[k + 3]; val by = tri[k + 4]; val bz = tri[k + 5]
        val cx = tri[k + 6]; val cy = tri[k + 7]; val cz = tri[k + 8]
        val ux = bx - ax; val uy = by - ay; val uz = bz - az
        val vx = cx - ax; val vy = cy - ay; val vz = cz - az
        var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
        val area2 = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-12f)
        nx /= area2; ny /= area2; nz /= area2
        for (q in 0 until 3) {
            val f = t * 18 + q * 6
            fill[f] = tri[k + q * 3]; fill[f + 1] = tri[k + q * 3 + 1]; fill[f + 2] = tri[k + q * 3 + 2]
            fill[f + 3] = nx; fill[f + 4] = ny; fill[f + 5] = nz
        }
        // incentre and inradius: scaling the corners about the incentre by (1 - w/r) moves every edge in by w
        val la = sqrt((cx - bx) * (cx - bx) + (cy - by) * (cy - by) + (cz - bz) * (cz - bz))
        val lb = sqrt(vx * vx + vy * vy + vz * vz)
        val lc = sqrt(ux * ux + uy * uy + uz * uz)
        val per = (la + lb + lc).coerceAtLeast(1e-9f)
        val ix = (ax * la + bx * lb + cx * lc) / per; val iy = (ay * la + by * lb + cy * lc) / per; val iz = (az * la + bz * lb + cz * lc) / per
        val r = area2 / per
        val s = (1f - WIRE_W / r).coerceAtLeast(0f)
        // two faces: lifted toward the normal, then away from it
        for (side in 0 until 2) {
            val sg = if (side == 0) 1f else -1f
            val lx = nx * WIRE_LIFT * sg; val ly = ny * WIRE_LIFT * sg; val lz = nz * WIRE_LIFT * sg
            val base = (t * 2 + side) * 6
            for (q in 0 until 3) {
                val px = tri[k + q * 3]; val py = tri[k + q * 3 + 1]; val pz = tri[k + q * 3 + 2]
                val o = (base + q) * 6
                wire[o] = px + lx; wire[o + 1] = py + ly; wire[o + 2] = pz + lz
                wire[o + 3] = nx * sg; wire[o + 4] = ny * sg; wire[o + 5] = nz * sg
                val o2 = (base + 3 + q) * 6
                wire[o2] = ix + (px - ix) * s + lx; wire[o2 + 1] = iy + (py - iy) * s + ly; wire[o2 + 2] = iz + (pz - iz) * s + lz
                wire[o2 + 3] = nx * sg; wire[o2 + 4] = ny * sg; wire[o2 + 5] = nz * sg
            }
            // band along edge q -> q+1: outer q, outer q+1, inner q+1, inner q (wound to face the side's normal)
            for (q in 0 until 3) {
                val q1 = (q + 1) % 3
                val o0 = base + q; val o1 = base + q1; val i1 = base + 3 + q1; val i0 = base + 3 + q
                val w = (t * 2 + side) * 18 + q * 6
                if (side == 0) {
                    idx[w] = o0.toShort(); idx[w + 1] = o1.toShort(); idx[w + 2] = i1.toShort()
                    idx[w + 3] = o0.toShort(); idx[w + 4] = i1.toShort(); idx[w + 5] = i0.toShort()
                } else {
                    idx[w] = o0.toShort(); idx[w + 1] = i1.toShort(); idx[w + 2] = o1.toShort()
                    idx[w + 3] = o0.toShort(); idx[w + 4] = i0.toShort(); idx[w + 5] = i1.toShort()
                }
            }
        }
    }
    if (col != null && labels != null) for (t in 0 until n) {
        val c = labelColor(labels[t])
        for (v in 0 until 12) { col[(t * 12 + v) * 3] = c[0]; col[(t * 12 + v) * 3 + 1] = c[1]; col[(t * 12 + v) * 3 + 2] = c[2] }
    }
    return PieceGeo(key, tri, fill, wire, idx, col)
}

/** Vertices (position + normal, 6 floats each) and 16-bit indices as a static mesh. */
private fun rawMesh(verts: FloatArray, vertexCount: Int, indices: ShortArray, name: String, normals: Boolean = false, colors: FloatArray? = null): MeshResource? {
    if (vertexCount < 3 || indices.size < 3) return null
    var lx = Float.MAX_VALUE; var ly = Float.MAX_VALUE; var lz = Float.MAX_VALUE
    var hx = -Float.MAX_VALUE; var hy = -Float.MAX_VALUE; var hz = -Float.MAX_VALUE
    for (i in 0 until vertexCount) {
        val x = verts[i * 6]; val y = verts[i * 6 + 1]; val z = verts[i * 6 + 2]
        if (x < lx) lx = x; if (y < ly) ly = y; if (z < lz) lz = z
        if (x > hx) hx = x; if (y > hy) hy = y; if (z > hz) hz = z
    }
    return try {
        val d = RawMeshDescriptorBuilder().use { bld ->
            // the unlit material took whatever came after the position as the vertex colour (the normal, so lines
            // facing away along -x/-y/-z came out black and, blended, invisible: only half the room seemed drawn)
            // without normals: an explicit white vertex colour, so the material's own colour is what shows
            bld.streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = if (normals) 24 else 28))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3))
                .apply {
                    if (normals) streamAttribute(RawMeshStreamAttribute(attribute = MeshVertexAttribute.NORMAL, valueType = MeshVertexAttributeType.FLOAT3, recordByteOffset = 12))
                    else streamAttribute(RawMeshStreamAttribute(attribute = MeshVertexAttribute.COLOR, valueType = MeshVertexAttributeType.FLOAT4, recordByteOffset = 12))
                }
                .vertexCount(vertexCount)
                .indexCount(indices.size)
                .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                .isDynamic(false)
                .boundingBox(BoundingBox(Vector3((lx + hx) / 2, (ly + hy) / 2, (lz + hz) / 2), Vector3((hx - lx) / 2 + 0.01f, (hy - ly) / 2 + 0.01f, (hz - lz) / 2 + 0.01f)))
                .addSubMesh(0, indices.size, 0, name)
                .build()
        }
        d.use {
            RawMesh.create(it).use { raw ->
                val packed = if (normals) verts else FloatArray(vertexCount * 7) { val v = it / 7; val k = it % 7; if (k < 3) verts[v * 6 + k] else if (k < 6 && colors != null) colors[v * 3 + k - 3] else 1f }
                check(raw.populateVertexBuffer(0) { buf: ByteBuffer -> buf.asFloatBuffer().put(packed, 0, packed.size); true })
                check(raw.populateIndicesBuffer { buf: ByteBuffer -> buf.asShortBuffer().put(indices); true })
                MeshResource.createWithRawMesh(raw, name)
            }
        }
    } catch (e: Exception) { Log.w(TAG, "room mesh: $name failed", e); null }
}

/**
 * Whether anchors give their vertices in their own space (true) or already in world space: one convention for all
 * of them, voted by the anchors where the two readings clearly differ. Guessing per anchor went wrong for anchors
 * near the start point (in front of the user), where both readings land near the anchor, and those pieces were
 * drawn somewhere else entirely.
 */
@Volatile private var verticesLocal: Boolean? = null
private var votesLocal = 0
private var votesRaw = 0

/** The anchor's vertices in world space, by the convention the anchors voted for. */
private fun worldVertices(a: MeshAnchor, diag: StringBuilder? = null): List<Vector3> {
    val t = a.transform; val pos = t.position
    val raw = a.vertices
    if (raw.isEmpty()) return raw
    val local = raw.map { val r = t.quaternion.rotateVector(it); Vector3(pos.x + r.x, pos.y + r.y, pos.z + r.z) }
    fun off(w: List<Vector3>): Float {
        var x = 0f; var y = 0f; var z = 0f
        for (v in w) { x += v.x; y += v.y; z += v.z }
        x = x / w.size - pos.x; y = y / w.size - pos.y; z = z / w.size - pos.z
        return x * x + y * y + z * z
    }
    val ol = off(local); val or = off(raw)
    if (verticesLocal == null) {
        if (ol * 9f < or) votesLocal++ else if (or * 9f < ol) votesRaw++
        if (votesLocal + votesRaw >= 5) verticesLocal = votesLocal >= votesRaw
    }
    val useLocal = verticesLocal ?: (ol <= or)
    diag?.append(" offLocal=${"%.2f".format(sqrt(ol))} offRaw=${"%.2f".format(sqrt(or))} use=${if (useLocal) "local" else "raw"} votes=$votesLocal/$votesRaw")
    return if (useLocal) local else raw
}

/** Triangles [from] until [to] of [idx] over [w] as a flat-shaded mesh (null if empty or the build failed). */
internal fun meshPiece(w: List<Vector3>, idx: List<Int>, from: Int, to: Int): MeshResource? {
    val n = to - from
    if (n < 3) return null
    var lx = Float.MAX_VALUE; var ly = Float.MAX_VALUE; var lz = Float.MAX_VALUE
    var hx = -Float.MAX_VALUE; var hy = -Float.MAX_VALUE; var hz = -Float.MAX_VALUE
    val soup = FloatArray(n * 6)
    var t = from
    while (t + 2 < to) {
        val a = w.getOrNull(idx[t]) ?: return null; val b = w.getOrNull(idx[t + 1]) ?: return null; val c = w.getOrNull(idx[t + 2]) ?: return null
        val ux = b.x - a.x; val uy = b.y - a.y; val uz = b.z - a.z
        val vx = c.x - a.x; val vy = c.y - a.y; val vz = c.z - a.z
        var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
        val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-9f); nx /= l; ny /= l; nz /= l
        for ((q, p) in listOf(a, b, c).withIndex()) {
            val o = (t - from + q) * 6
            soup[o] = p.x; soup[o + 1] = p.y; soup[o + 2] = p.z; soup[o + 3] = nx; soup[o + 4] = ny; soup[o + 5] = nz
            if (p.x < lx) lx = p.x; if (p.y < ly) ly = p.y; if (p.z < lz) lz = p.z
            if (p.x > hx) hx = p.x; if (p.y > hy) hy = p.y; if (p.z > hz) hz = p.z
        }
        t += 3
    }
    return try {
        val d = RawMeshDescriptorBuilder().use { bld ->
            bld.streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = 24))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3))
                .streamAttribute(RawMeshStreamAttribute(attribute = MeshVertexAttribute.NORMAL, valueType = MeshVertexAttributeType.FLOAT3, recordByteOffset = 12))
                .vertexCount(n)
                .indexCount(n)
                .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                .isDynamic(false)
                .boundingBox(BoundingBox(Vector3((lx + hx) / 2, (ly + hy) / 2, (lz + hz) / 2), Vector3((hx - lx) / 2 + 0.01f, (hy - ly) / 2 + 0.01f, (hz - lz) / 2 + 0.01f)))
                .addSubMesh(0, n, 0, "room")
                .build()
        }
        d.use {
            RawMesh.create(it).use { raw ->
                check(raw.populateVertexBuffer(0) { buf: ByteBuffer -> buf.asFloatBuffer().put(soup); true })
                check(raw.populateIndicesBuffer { buf: ByteBuffer -> val sb = buf.asShortBuffer(); for (i in 0 until n) sb.put(i, i.toShort()); true })
                MeshResource.createWithRawMesh(raw, "room_mesh")
            }
        }
    } catch (e: Exception) { Log.w(TAG, "room mesh: piece failed", e); null }
}

/** A small outline (under the 16-bit limit) as one mesh. */
internal fun outlineMesh(w: List<Vector3>, idx: List<Int>): MeshResource? = meshPiece(w, idx, 0, idx.size - idx.size % 3)

/**
 * A detected plane drawn like the scanned mesh: faint fill and every triangle's edges as lines, its large
 * triangles split until no edge is longer than [maxEdge], so a plain wall the scan left blank reads as mesh.
 * [world] and [idx] are the plane's outline triangles in world space.
 */
internal fun planeGeometry(world: List<Vector3>, idx: List<Int>, maxEdge: Float = 0.6f): Any? {
    val out = ArrayList<Float>()
    fun split(a: FloatArray, b: FloatArray, c: FloatArray, depth: Int) {
        fun d2(p: FloatArray, q: FloatArray) = (p[0] - q[0]) * (p[0] - q[0]) + (p[1] - q[1]) * (p[1] - q[1]) + (p[2] - q[2]) * (p[2] - q[2])
        val long = maxOf(d2(a, b), d2(b, c), d2(c, a)) > maxEdge * maxEdge
        if (!long || depth >= 6 || out.size / 9 >= TRIS_PER_PIECE - 4) {
            for (p in arrayOf(a, b, c)) { out.add(p[0]); out.add(p[1]); out.add(p[2]) }
            return
        }
        fun mid(p: FloatArray, q: FloatArray) = floatArrayOf((p[0] + q[0]) / 2, (p[1] + q[1]) / 2, (p[2] + q[2]) / 2)
        val ab = mid(a, b); val bc = mid(b, c); val ca = mid(c, a)
        split(a, ab, ca, depth + 1); split(ab, b, bc, depth + 1); split(ca, bc, c, depth + 1); split(ab, bc, ca, depth + 1)
    }
    for (t in 0 until idx.size / 3) {
        val p = IntArray(3) { idx[t * 3 + it] }
        if (p.any { it !in world.indices }) continue
        val v = p.map { floatArrayOf(world[it].x, world[it].y, world[it].z) }
        split(v[0], v[1], v[2], 0)
    }
    if (out.size < 9) return null
    return pieceGeo("plane", out.toFloatArray())
}

/** The board for [planeGeometry]'s result: meshes and entities, so on the main thread. */
internal fun planeBoardOf(geo: Any, tint: FloatArray): PlaneBoard? {
    val g = geo as PieceGeo
    val n = g.tri.size / 9
    val fillMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
        setBaseColor(Color4(tint[0], tint[1], tint[2], 1f)); setOpacity(0.08f); setDepthWrite(false)
    }
    val wireMat = UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(tint[0], tint[1], tint[2], 1f)) }
    val wire = rawMesh(g.wire, g.wire.size / 6, g.wireIdx, "plane_wire") ?: return null
    // planes: a faint surface in the label colour under the lines, so they read apart from the scanned mesh
    val fillMesh = rawMesh(g.fill, n * 3, ShortArray(n * 3 * 2) { (it % (n * 3)).toShort() }.also { both ->
        for (t in 0 until n) { both[n * 3 + t * 3] = (t * 3).toShort(); both[n * 3 + t * 3 + 1] = (t * 3 + 2).toShort(); both[n * 3 + t * 3 + 2] = (t * 3 + 1).toShort() }
    }, "plane_surface") ?: return null
    val e = ModelEntity(fillMesh, fillMat).also { it.enabled = false }
    // the water is sorted as UI; the transparent fill, left out of that, was drawn over it (the egg on the sofa
    // came out washed in the plane colour). Sorted with it, but pushed back so it always goes before the water
    e.components.set(SortAsUIElementComponent(PLANE_FILL_BIAS))
    val we = ModelEntity(wire, wireMat)
    e.addChild(we)
    return PlaneBoard(e, fillMat, 0.16f, wireMat).also { it.wireEntity = we }
}

/** Sort distance added to a plane's fill (metres, negative = further): drawn before the water standing on it. */
private const val PLANE_FILL_BIAS = -2f

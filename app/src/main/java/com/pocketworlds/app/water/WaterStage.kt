package com.pocketworlds.app.water

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.SortAsUIElementComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.data.InteractionKind
import com.pico.spatial.ui.foundation.gesture.detectSpatialPointerEvent
import androidx.compose.ui.input.pointer.PointerId
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.ObjectAudioComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.audio.AudioChannelLayout
import com.pico.spatial.core.ecs.audio.AudioChannelLayoutType
import com.pico.spatial.core.ecs.audio.AudioFormat
import com.pico.spatial.core.ecs.audio.AudioStreamConfig
import com.pico.spatial.core.ecs.audio.AudioStreamPlayerController
import com.pico.spatial.core.ecs.audio.AmbisonicsType
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.ecs.AnchorEntity
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.sense.plane.PlaneOrientation
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.base.SemanticLabelType
import com.pico.spatial.sense.mesh.MeshTrackingManager
import com.pico.spatial.sense.plane.PlaneTrackingManager
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.registerSystem
import com.pico.spatial.ui.foundation.dsl.unregisterSystem
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.atan2
import kotlin.math.sqrt

private const val TAG = "PocketWorlds"
private const val STAGE_PARTICLES = 900
private const val CONTROLS = "controls"

/**
 * The water ball in Full Space: real-world scale, in front of you, falling to your real floor; your hand joints
 * push it and a pinch grabs it right where your fingers are. Its controls float just below it.
 */
@Composable
fun StageScope.WaterStage() {
    val sim = remember { WaterSim(STAGE_PARTICLES) }
    val surface = remember { WaterSurface(sim) }
    val worker = remember { WaterWorker(sim, surface, stage = true) }
    val sound = remember { WaterSound() }
    val hand = remember { HandTrackingProvider() }
    val hmd = remember { HMDTrackingProvider() }
    val bundle = remember { arrayOfNulls<AssetBundle>(1) }
    val owned = remember { ArrayList<Entity>() }
    val stream = remember { arrayOfNulls<AudioStreamPlayerController>(1) }
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    var gravityOn by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val proxy = remember { arrayOfNulls<Entity>(1) }
    val contentRef = remember { arrayOfNulls<com.pico.spatial.core.container.SpatialViewContent>(1) }
    val boardsRef = remember { arrayOfNulls<Entity>(1) }
    val meshData = remember { arrayOfNulls<RoomMeshData>(1) }
    // the labels shown with Show room: one small tag per labelled surface, as SpatialView attachments
    val tagUi = remember { androidx.compose.runtime.mutableStateListOf<TagUi>() }
    // A touch the system reports (poke, direct pinch) is the fingertip in content space; hand tracking gives the
    // same fingertip in tracking space. Their difference is the offset between the two, which the Stage has.
    val calSamples = remember { ArrayList<FloatArray>() }
    val calLocked = remember { booleanArrayOf(false) }
    // the offset worked out from the SpatialView's own box (no touch needed); [3] = 1 once known
    val boxOff = remember { FloatArray(4) }
    fun calibrate(kind: InteractionKind, px: Vector3) {
        if (!POKE_CALIBRATE) return
        val content = contentRef[0] ?: return
        val at = try { content.convertPosition(px, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace) } catch (e: Exception) { return }
        val d = hand.latestData
        val c = WaterControls
        var best = Float.MAX_VALUE; var tip: Vector3? = null
        listOfNotNull(d.left, d.right).forEach { pose ->
            val a = pose[HandJoint.Index.THUMB_TIP].position; val b = pose[HandJoint.Index.INDEX_TIP].position
            val p = if (kind == InteractionKind.DirectPinch) Vector3((a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2) else b
            if (p.x == 0f && p.y == 0f && p.z == 0f) return@forEach
            val ex = at.x - p.x - c.trackOff[0]; val ey = at.y - p.y - c.trackOff[1]; val ez = at.z - p.z - c.trackOff[2]
            val e = ex * ex + ey * ey + ez * ez
            if (e < best) { best = e; tip = p }
        }
        val t = tip ?: return
        val ox = at.x - t.x; val oy = at.y - t.y; val oz = at.z - t.z
        val toWater = sqrt((at.x - c.cx) * (at.x - c.cx) + (at.y - c.cy) * (at.y - c.cy) + (at.z - c.cz) * (at.z - c.cz))
        if (ox * ox + oy * oy + oz * oz > 0.5f * 0.5f) return          // not the same finger
        // once per session: the first touch's samples are gathered (its first one applied at once, so things line
        // up straight away) and their median becomes the offset, locked for the rest of the session. Re-measuring
        // on every touch moved the room and the hands a little each time.
        if (calLocked[0]) return
        calSamples.add(floatArrayOf(ox, oy, oz))
        if (boxOff[3] == 1f) {
            // the box already gave the offset: a touch only checks it (fingertip tracking is a few cm off itself)
            if (calSamples.size < CAL_SAMPLES) return
            calLocked[0] = true
            val m = FloatArray(3) { k -> calSamples.map { it[k] }.sorted()[calSamples.size / 2] }
            Log.i(TAG, "calibrate: touch measured (${m.joinToString()}), box gives (${boxOff[0]}, ${boxOff[1]}, ${boxOff[2]}); keeping the box")
            return
        }
        synchronized(c.hands) {
            if (calSamples.size == 1) { c.trackOff[0] = ox; c.trackOff[1] = oy; c.trackOff[2] = oz }
            if (calSamples.size >= CAL_SAMPLES) {
                for (k in 0 until 3) c.trackOff[k] = calSamples.map { it[k] }.sorted()[calSamples.size / 2]
                calLocked[0] = true
            }
            c.trackOffSet = true
        }
        if (!calLocked[0]) return
        Log.i(TAG, "calibrate: locked offset (${c.trackOff.joinToString()}) from ${calSamples.size} samples")
        // remembered for the next time, so hands and room line up before the first touch
        context.getSharedPreferences("water", 0).edit()
            .putFloat("trackOffX", c.trackOff[0]).putFloat("trackOffY", c.trackOff[1]).putFloat("trackOffZ", c.trackOff[2]).apply()
    }
    // which hand holds each remote pointer's grab
    val pointerHand = remember { HashMap<PointerId, Int>() }
    val pinchNow = remember { FloatArray(4) }

    DisposableEffect(Unit) {
        // the tracking-to-content offset from the last session: a touch refines it (the first one replaces it)
        context.getSharedPreferences("water", 0).let { p ->
            synchronized(WaterControls.hands) { WaterControls.trackOff.fill(0f); WaterControls.trackOffSet = false }
            if (POKE_CALIBRATE && p.contains("trackOffX")) synchronized(WaterControls.hands) {
                WaterControls.trackOff[0] = p.getFloat("trackOffX", 0f); WaterControls.trackOff[1] = p.getFloat("trackOffY", 0f); WaterControls.trackOff[2] = p.getFloat("trackOffZ", 0f)
                WaterControls.trackOffSet = false
                Log.i(TAG, "stage: remembered offset (${WaterControls.trackOff.joinToString()})")
            }
        }
        WaterControls.stage = true
        WaterControls.sound = sound
        WaterSystemRef.acquire()
        Log.i(TAG, "stage: hand ${hand.start()}, hmd ${hmd.start()}")
        PlaneTrackingManager.start()
        try { MeshTrackingManager.start() } catch (e: Exception) { Log.w(TAG, "stage: mesh tracking failed", e) }
        onDispose {
            com.pocketworlds.app.water.MainWindow.restore()
            WaterControls.frameHook = null
            WaterSystemRef.release()
            if (WaterLook.mode == WaterMode.STAGE) WaterLook.mode = WaterMode.WINDOW
            stream[0]?.takeIf { it.valid }?.stop()
            owned.forEach { if (it.valid) it.destroy() }
            worker.shutdown()
            bundle[0]?.close()
            hand.stop(); hmd.stop(); PlaneTrackingManager.stop()
            try { MeshTrackingManager.stop() } catch (e: Exception) { Log.w(TAG, "stage: mesh tracking stop failed", e) }
            if (WaterControls.sound === sound) WaterControls.sound = null
            WaterControls.stage = false
            WaterControls.gravity = false
            synchronized(WaterControls.hands) { WaterControls.handColCount = 0; WaterControls.pinching.fill(false); WaterControls.farHeld.fill(false) }
        }
    }

    SpatialView(
        // look at the water and pinch, with either hand or both: every remote pointer (look-and-pinch, ray) gets
        // its own grab, like the web version's multi interactable. Each grab is handed to the hand that is
        // pinching and then follows that hand's fingers 1:1 in metres (the system drag units did not match
        // Full Space). Poke and DirectPinch are already the joint colliders and the fingertip pinch.
        modifier = Modifier.pointerInput(Unit) {
            detectSpatialPointerEvent(context, proxy[0]?.let { TargetEntity.hit(it) }) { infos ->
                for (info in infos) {
                    val id = info.pointerId
                    val held = pointerHand[id]
                    if (!info.pressed) {
                        if (held != null) {
                            pointerHand.remove(id)
                            synchronized(WaterControls.hands) { WaterControls.farHeld[held] = false; WaterControls.farEvt[held] = false; WaterControls.pinching[held] = false }
                            Log.i(TAG, "far release: hand=$held")
                        }
                        continue
                    }
                    if (held != null) {
                        // a far grab follows the system pointer, as in the volume: the system smooths it and ends
                        // it cleanly on release (the raw hand, times up to 3, jittered as the hand let go)
                        val c = WaterControls
                        if (c.farEvt[held]) {
                            val content = contentRef[0]
                            val ev = try { content?.convertPosition(Vector3(info.position3D.x, info.position3D.y, info.position3D.z), ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace) } catch (e: Exception) { null }
                            if (ev != null) synchronized(c.hands) {
                                c.pinchAt[held * 3] = ev.x + c.evtOff[held * 3]
                                c.pinchAt[held * 3 + 1] = ev.y + c.evtOff[held * 3 + 1]
                                c.pinchAt[held * 3 + 2] = ev.z + c.evtOff[held * 3 + 2]
                                c.pinching[held] = true
                            }
                        }
                        continue
                    }
                    if (info.kind == InteractionKind.Poke || info.kind == InteractionKind.DirectPinch) {
                        calibrate(info.kind, info.position3D.let { Vector3(it.x, it.y, it.z) })
                        if (info.kind == InteractionKind.Poke) continue      // a poke pushes (the hand's joints)
                    }
                    // every grab, near (a pinch at the water) or far (look-and-pinch, ray), comes from the system's
                    // pointer event and follows its position, as in the window and the volume
                    val grabKind = info.kind == InteractionKind.DirectPinch || info.kind == InteractionKind.GazePinch ||
                        info.kind == InteractionKind.RayBasedPinch || info.kind == InteractionKind.Pointer
                    if (!grabKind) continue
                    val h = freePinchingHand(hand, pinchNow)
                        ?: (0..1).firstOrNull { it !in pointerHand.values } ?: continue
                    // take hold where the event landed (on the grab sphere), drawn in to the water's surface
                    val c = WaterControls
                    // (the event comes in view pixels: into metres first)
                    val content = contentRef[0]
                    val ev = try { content?.convertPosition(Vector3(info.position3D.x, info.position3D.y, info.position3D.z), ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace) } catch (e: Exception) { null }
                    val at = if (ev != null) floatArrayOf(ev.x, ev.y, ev.z) else floatArrayOf(c.cx, c.cy, c.cz)
                    reachIn(at, 0, c.cx, c.cy, c.cz)
                    val gx = at[0]; val gy = at[1]; val gz = at[2]
                    synchronized(c.hands) {
                        c.farOff[h * 3] = gx - pinchNow[0]; c.farOff[h * 3 + 1] = gy - pinchNow[1]; c.farOff[h * 3 + 2] = gz - pinchNow[2]
                        // a far grab moves the water as far again as it is further than the hand (from the head):
                        // 1:1 in metres, a ball a metre away barely moved with the hand
                        val hd = hmd.latestData.hmdPose.position
                        val o = c.trackOff
                        val toWater = sqrt(sq(gx - o[0] - hd.x) + sq(gy - o[1] - hd.y) + sq(gz - o[2] - hd.z))
                        val toHand = sqrt(sq(pinchNow[0] - hd.x) + sq(pinchNow[1] - hd.y) + sq(pinchNow[2] - hd.z)).coerceAtLeast(0.15f)
                        c.farGain[h] = (toWater / toHand).coerceIn(1f, FAR_GAIN_MAX)
                        for (k in 0..2) c.farStart[h * 3 + k] = pinchNow[k]
                        c.farFresh[h] = true
                        if (ev != null) {
                            c.evtOff[h * 3] = gx - ev.x; c.evtOff[h * 3 + 1] = gy - ev.y; c.evtOff[h * 3 + 2] = gz - ev.z
                            c.pinchAt[h * 3] = gx; c.pinchAt[h * 3 + 1] = gy; c.pinchAt[h * 3 + 2] = gz
                            c.pinching[h] = true
                        }
                        c.farEvt[h] = ev != null
                        c.farHeld[h] = true
                    }
                    pointerHand[id] = h
                    Log.i(TAG, "grab: kind=${info.kind} hand=$h gain=${c.farGain[h]} event=$ev at=($gx, $gy, $gz) water=(${c.cx}, ${c.cy}, ${c.cz})")
                }
                true
            }
        },
        attachments = {
            for (t in tagUi) AttachmentPanel(t.id) { LabelTag(t) }
        },
        initial = { content, attachments ->
            // head pose: wait briefly for the first tracked frame
            val head = withTimeoutOrNull(2000) {
                while (true) {
                    val p = hmd.latestData.hmdPose
                    if (p.position.x != 0f || p.position.y != 0f || p.position.z != 0f) return@withTimeoutOrNull p
                    delay(50)
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            val hp = head?.position ?: Vector3(0f, 1.2f, 0f)
            val fwd = head?.rotation?.rotateVector(Vector3(0f, 0f, -1f)) ?: Vector3(0f, 0f, -1f)
            val fl = sqrt(fwd.x * fwd.x + fwd.z * fwd.z).takeIf { it > 1e-3f } ?: 1f
            val fx = fwd.x / fl; val fz = fwd.z / fl
            // 80 cm ahead and a little below the eyes: at 50 cm it felt right in your face
            // beside the main window rather than in front of it: you face the window when you tap Full Space,
            // just left of the main window as you see it: its edge is ~16 degrees left of centre (0.37 m half width
            // at ~1.3 m), plus the ball's own ~8 degrees, so ~24 degrees out at 0.95 m = 0.42 m to the side
            val home = Vector3(hp.x + fx * 0.95f + fz * 0.46f, hp.y - 0.12f, hp.z + fz * 0.95f - fx * 0.46f)   // 0.36 overlapped the window, 0.52 was too far
            val semantics = ArrayList<SemanticLabelType>()
            val slabs = ArrayList<Slab>()
            val floor = loadRoom(hp, sim, semantics, slabs)
            Log.i(TAG, "stage: head=$hp fwd=($fx, $fz) home=$home floor=$floor")

            WaterControls.home[0] = home.x; WaterControls.home[1] = home.y; WaterControls.home[2] = home.z
            WaterControls.spawn[0] = home.x; WaterControls.spawn[1] = home.y; WaterControls.spawn[2] = home.z
            sim.floorY = floor
            sim.reset(home.x, home.y, home.z)
            surface.capture()
            surface.update()
            val mesh = createWaterMesh(surface, 3f)   // around the entity, which follows the water (see WaterComponent.follow)
            val mat = loadWaterMaterial(bundle).also { applyWaterLook(it) }
            val model = ModelEntity(mesh, mat)
            content.addEntity(model); owned.add(model)
            contentRef[0] = content
            // the room as the water sees it, and the hand joints it collides with: shown with 显示环境 Show room
            val room = Entity()
            val boards = Entity().also { room.addChild(it); boardsRef[0] = it }
            // the detected planes in their real outline, drawn faint with 平面 Planes (drawn only: the water collides
            // with the mesh); without it, not drawn at all
            // Plane detection and the scanned mesh come in tracking space, like the hands; this content is drawn
            // a little off it (the offset measured on each touch, see calibrate). Everything of the room hangs
            // under one entity moved by that offset, so the mesh lines up with the real room as the hands do.
            val roomRoot = Entity().also { content.addEntity(it); owned.add(it) }
            // The offset is the SpatialView's box: tracking space is the Stage's own, but this content's origin
            // is the centre of the view's box, whose back face is on the Stage origin. Touch-measured offsets on
            // different days agreed on z = -0.25 (half the box's depth) with only finger noise in x and y, so it
            // is taken from the box itself: (0, 0, back face z). No touch needed.
            try {
                val corner = content.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace)
                Log.i(TAG, "stage: view box top-left-back corner=$corner")
                if (corner.z < -0.05f && corner.z > -1.5f) synchronized(WaterControls.hands) {
                    boxOff[0] = 0f; boxOff[1] = 0f; boxOff[2] = corner.z; boxOff[3] = 1f
                    WaterControls.trackOff[0] = 0f; WaterControls.trackOff[1] = 0f; WaterControls.trackOff[2] = corner.z
                    WaterControls.trackOffSet = true
                    Log.i(TAG, "stage: offset from the view box (0, 0, ${corner.z})")
                }
            } catch (e: Exception) { Log.w(TAG, "stage: view box offset failed", e) }
            val shown = FloatArray(3).also { System.arraycopy(WaterControls.trackOff, 0, it, 0, 3) }
            System.arraycopy(shown, 0, sim.planeShift, 0, 3)
            roomRoot.components[TransformComponent::class.java]?.setPosition(Vector3(shown[0], shown[1], shown[2]))
            // plane boards by what each plane is and where (to 5 cm): only planes that really changed are rebuilt,
            // their geometry made off the main thread (rebuilding them all stalled the water for ~1 s)
            val planeCache = HashMap<String, PlaneBoard>()
            suspend fun planeBoardsFor(list: List<Slab>, labels: List<SemanticLabelType>): List<PlaneBoard?> {
                val keys = list.mapIndexed { i, sl -> slabKey(sl, labels.getOrElse(i) { SemanticLabelType.UNKNOWN }) }
                val out = ArrayList<PlaneBoard?>()
                for ((i, sl) in list.withIndex()) {
                    val k = keys[i]
                    var pb = planeCache[k]?.takeIf { it.entity.valid }
                    if (pb == null) {
                        val geo = withContext(Dispatchers.Default) { planeGeometry(sl.world, sl.idx.subList(0, sl.idx.size / 3 * 3)) }
                        pb = geo?.let { g -> try { planeBoardOf(g, labelColor(labels.getOrElse(i) { SemanticLabelType.UNKNOWN })) } catch (e: Exception) { Log.w(TAG, "stage: plane board failed", e); null } }
                        if (pb != null) { planeCache[k] = pb; roomRoot.addChild(pb.entity); owned.add(pb.entity) }
                        kotlinx.coroutines.yield()
                    }
                    out.add(pb)
                }
                val keep = keys.toHashSet()
                planeCache.keys.filter { it !in keep }.forEach { k -> planeCache.remove(k)?.entity?.let { owned.remove(it); if (it.valid) it.destroy() } }
                return out
            }
            var planeBoards: List<PlaneBoard?> = planeBoardsFor(slabs, semantics)
            // keep up with plane detection as it learns the room while Planes is on: a changed set replaces the boards
            var key = roomKey(slabs)
            // the scanned mesh, when there is one, is what the water collides with and what Show room draws
            var meshBoards = emptyList<PlaneBoard>()
            var meshTags = emptyList<RoomTag>()
            var planeTags = slabTags(slabs, semantics)
            val tagAt = HashMap<Int, Vector3>()      // tag id -> where it hangs (tracking space)
            val tagPlaced = HashMap<Int, Entity>()
            var nextTagId = 1
            fun refreshTags() {
                // a tag keeps its id (and so its panel, which is costly to make) while a tag of the same kind and
                // label stays within 70 cm: only its position follows. New panels only for really new surfaces.
                val all = (planeTags.map { it to true } + meshTags.map { it to false })
                val old = tagUi.toList()
                val used = HashSet<Int>()
                val next = ArrayList<TagUi>()
                for ((t, plane) in all) {
                    val match = old.firstOrNull { o -> o.id !in used && o.plane == plane && o.label == t.label &&
                        (tagAt[o.id]?.let { p -> (p.x - t.x) * (p.x - t.x) + (p.z - t.z) * (p.z - t.z) + (p.y - t.y) * (p.y - t.y) < 0.49f } ?: false) }
                    val id = match?.id ?: nextTagId++
                    used.add(id)
                    val c = labelColor(t.label)
                    // the label, and beneath it where it comes from: a detected plane (with its area) or the
                    // scanned mesh (with how many triangles carry it)
                    val from = if (plane) "平面 Plane · ${"%.1f".format(t.area)} m²" else "网格 Mesh · ${t.tris} △"
                    next.add(match?.takeIf { it.from == from } ?: TagUi(id, t.label, labelName(t.label), from, plane, android.graphics.Color.rgb((c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt())))
                    tagAt[id] = Vector3(t.x, t.y + if (plane) 0.06f else 0.12f, t.z)
                }
                tagPlaced.keys.filter { it !in used }.forEach { id -> tagPlaced.remove(id)?.let { e -> roomRoot.removeChild(e) }; tagAt.remove(id) }
                if (old.size != next.size || old.indices.any { old[it] !== next[it] }) { tagUi.clear(); tagUi.addAll(next) }
            }
            var meshCache: Map<String, DrawnPiece> = emptyMap()
            var occShown = WaterLook.occlude
            var meshKey = 0L
            suspend fun rescanMesh(log: Boolean) {
                val scan = scanRoomMesh(meshCache, log) ?: return
                meshCache = scan.cache
                scan.stale.forEach { b ->
                    owned.remove(b.entity); if (b.entity.valid) b.entity.destroy()
                    b.occluder?.let { o -> owned.remove(o); if (o.valid) o.destroy() }
                }
                scan.added.forEach { b ->
                    roomRoot.addChild(b.entity); owned.add(b.entity)
                    b.occluder?.let { o -> o.enabled = WaterLook.occlude; roomRoot.addChild(o); owned.add(o) }
                }
                meshBoards = scan.boards
                meshTags = scan.tags
                if (scan.key == meshKey && scan.added.isEmpty()) return
                meshKey = scan.key
                WaterControls.pendingMesh = scan.data
                meshData[0] = scan.data.takeIf { it.count > 0 }
                if (!log) Log.i(TAG, "stage: room mesh updated, pieces=${scan.boards.size} triangles=${scan.data.count}")
            }
            rescanMesh(true)
            refreshTags()
            scope.launch {
                var waited = 0L
                // the mesh is usually not there yet on entering (anchors=0): ask every second until it comes, so
                // the room collides and hides the water from the start instead of ~20 s later
                var tries = 0
                while (meshKey == 0L && tries < 30) { delay(1000); tries++; rescanMesh(false); refreshTags() }
                if (meshKey != 0L) Log.i(TAG, "stage: room mesh arrived after ${tries} s")
                while (true) {
                    // each changed piece costs ~10-50 ms of meshes on this thread: every 10 s while the mesh is
                    // shown, every 20 s otherwise (the water collides with what it has meanwhile)
                    delay(10000); waited += 10000
                    if (!WaterLook.showMesh && waited < 20000) continue
                    waited = 0
                    rescanMesh(false)
                    refreshTags()
                }
            }
            scope.launch {
                var waited = 0L
                while (true) {
                    // planes: every 5 s, read and sorted off the main thread
                    delay(5000); waited += 5000
                    // planes are only drawn now (the water collides with the mesh): read them only while shown
                    if (!WaterLook.showPlanes) continue
                    waited = 0
                    val hpNow = hmd.latestData.hmdPose.position
                    val (_, chosen) = withContext(Dispatchers.Default) { readRoom(hpNow, log = false) }
                    if (chosen.isEmpty()) continue
                    val next = chosen.map { it.second }
                    val k = roomKey(next)
                    if (k == key) continue
                    key = k
                    // boards are built a frame apart (building them cost main-thread time and made the water stutter)
                    val t0 = System.nanoTime()
                    planeBoards = planeBoardsFor(next, chosen.map { it.first })
                    Log.i(TAG, "stage: plane boards ${(System.nanoTime() - t0) / 1000000} ms (cached ${planeCache.size})")
                    planeTags = slabTags(next, chosen.map { it.first })
                    refreshTags()
                    Log.i(TAG, "stage: room updated, planes=${next.size}")
                }
            }
            val jointMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(1f, 0.5f, 0.85f, 1f)); setOpacity(0.6f); setDepthWrite(false)
            }
            val joints = Array(WaterSim.MAX_COLLIDERS) {
                ModelEntity(MeshResource.createSphere(1f), jointMat).also { e -> e.enabled = false; e.components.set(SortAsUIElementComponent(0f)); room.addChild(e) }
            }
            room.enabled = WaterLook.showRoom
            content.addEntity(room); owned.add(room)
            // what the system's look-and-pinch targets: an invisible sphere that follows the water
            val target = Entity().apply {
                components.set(InteractableComponent())
                components.set(CollisionComponent(listOf(ShapeResource.createSphere(0.14f)), PhysicsMaterialResource()))
            }
            content.addEntity(target); owned.add(target); proxy[0] = target
            model.components.set(WaterComponent(worker, mesh, target, null, mat).also { it.follow = true })
            // sorted as UI so it orders by real distance against the room overlays and other Full Space content.
            // It does not reach the main window: that is a separate system layer drawn over Full Space content,
            // whatever the bias (+100 m was tried on device and the panel still cut the ball off)
            model.components.set(SortAsUIElementComponent(0f))
            model.components[WaterComponent::class.java]?.let { wc ->
                val addFx: (Entity) -> Unit = { e -> e.components.set(SortAsUIElementComponent(0f)); content.addEntity(e); owned.add(e) }
                addYolk(wc, worker, sim, 3f, Vector3.ZERO, addFx)
                wc.glow = WaterGlow(sim, mesh, 0.0019f, 1.12f, addFx)
            }

            // sound: a mono bubble stream from an object that follows the water
            val emitter = Entity().apply { components.set(ObjectAudioComponent(volume = 1f, reverbVolume = 0.4f)) }
            content.addEntity(emitter); owned.add(emitter)
            try {
                val cfg = AudioStreamConfig(
                    AudioChannelLayoutType.STANDARD, "", AudioChannelLayout.OUTPUT_LAYOUT_MONO, AmbisonicsType.NONE,
                    AudioFormat(AudioFormat.AudioChannelDataType.INT16, 48000),
                )
                // playAudioStream starts the stream itself; a second play() failed with -38
                stream[0] = emitter.playAudioStream(cfg, sound).also { Log.i(TAG, "stage: audio valid=${it.valid} playing=${it.isPlaying()}") }
            } catch (e: Exception) {
                Log.w(TAG, "stage: audio stream failed", e)
            }

            // diagnosis: is tracking space (head, hands, planes) the same as this content's space?
            // the camera as this content sees it, against the head pose from tracking
            val ref = Entity().also { content.addEntity(it); owned.add(it) }
            val cam = AnchorEntity(AnchorTarget.createCameraTarget()).also { content.addEntity(it); owned.add(it) }
            fun probe(tag: String) = try {
                val cp = cam.convertPositionTo(Vector3.ZERO, ref)
                val cf = cam.convertPositionTo(Vector3(0f, 0f, -1f), ref)
                val hp2 = hmd.latestData.hmdPose
                val hf = hp2.rotation.rotateVector(Vector3(0f, 0f, -1f))
                Log.i(TAG, "space $tag: cam=$cp camFwd=(${cf.x - cp.x}, ${cf.y - cp.y}, ${cf.z - cp.z}) hmd=${hp2.position} hmdFwd=$hf diff=(${cp.x - hp2.position.x}, ${cp.y - hp2.position.y}, ${cp.z - hp2.position.z})")
            } catch (e: Exception) { Log.w(TAG, "space probe failed", e) }
            probe("open")
            var frames = 0
            var moving = false
            WaterControls.frameHook = {
                hmd.latestData.hmdPose.let { pose ->
                    val it = pose.position
                    val o = WaterControls.trackOff; WaterControls.headX = it.x + o[0]; WaterControls.headY = it.y + o[1]; WaterControls.headZ = it.z + o[2]
                    // where the user faces, flat on the floor: Reform gathers the water in front of them
                    val f = pose.rotation.rotateVector(Vector3(0f, 0f, -1f))
                    val fl = sqrt(f.x * f.x + f.z * f.z)
                    if (fl > 1e-3f) { WaterControls.headFx = f.x / fl; WaterControls.headFz = f.z / fl }
                }
                frames++
                pollHands(hand)
                // the room follows the measured offset, gently, and only for real changes (each touch's reading
                // differs by a centimetre or so; following every one made the room swim)
                run {
                    val t = WaterControls.trackOff
                    val dx = t[0] - shown[0]; val dy = t[1] - shown[1]; val dz = t[2] - shown[2]
                    if (dx * dx + dy * dy + dz * dz > ROOM_DEADBAND * ROOM_DEADBAND || moving) {
                        moving = dx * dx + dy * dy + dz * dz > 0.002f * 0.002f
                        shown[0] += dx * 0.08f; shown[1] += dy * 0.08f; shown[2] += dz * 0.08f
                        System.arraycopy(shown, 0, sim.planeShift, 0, 3)
                        roomRoot.components[TransformComponent::class.java]?.setPosition(Vector3(shown[0], shown[1], shown[2]))
                    }
                }
                val show = WaterLook.showRoom
                if (room.enabled != show) room.enabled = show
                // the 遮挡 Occlusion switch: the occluders of every mesh piece on or off together
                if (WaterLook.occlude != occShown) {
                    occShown = WaterLook.occlude
                    meshBoards.forEach { b -> b.occluder?.let { if (it.valid) it.enabled = occShown } }
                }
                if (frames % 20 == 0) {
                    val c = WaterControls
                    for (t in tagUi) {
                        val at = tagAt[t.id] ?: continue
                        val e = tagPlaced[t.id] ?: (try { attachments.entity(t.id) } catch (ex: Exception) { null })?.also { roomRoot.addChild(it); tagPlaced[t.id] = it } ?: continue
                        val on = WaterLook.showLabels && if (t.plane) WaterLook.showPlanes else WaterLook.showMesh
                        if (e.enabled != on) e.enabled = on
                        if (!on) continue
                        // turned to face you (about the vertical), in the room's own (tracking) space
                        val dx = c.headX - shown[0] - at.x; val dz = c.headZ - shown[2] - at.z
                        e.components[TransformComponent::class.java]?.apply {
                            setPosition(at)
                            setEulerAngles(com.pico.spatial.core.math.EulerAngles(yaw = Math.toDegrees(atan2(dx.toDouble(), dz.toDouble())).toFloat()))
                        }
                    }
                }
                val md = meshData[0]
                if (md != null) {
                    // the mesh stands in for the planes: light its pieces, keep the planes dark
                    for ((q, pb) in meshBoards.withIndex()) {
                        val hits = if (q < md.hits.size) md.hits[q].also { md.hits[q] = 0f } else 0f
                        pb.update(hits, WaterLook.showMesh, 1f / 72f)
                    }
                }
                // the planes too: they cover the plain walls the scan leaves blank
                for ((q, pb) in planeBoards.withIndex()) {
                    if (pb == null) continue
                    val hits = if (q < sim.planeHits.size) sim.planeHits[q].also { sim.planeHits[q] = 0f } else 0f
                    pb.update(hits, WaterLook.showPlanes, 1f / 72f)
                }
                if (show) synchronized(WaterControls.hands) {
                    val c = WaterControls
                    for (q in joints.indices) {
                        val on = q < c.handColCount
                        if (joints[q].enabled != on) joints[q].enabled = on
                        if (on) joints[q].components[TransformComponent::class.java]?.apply {
                            val r = c.handCols[q * 4 + 3]
                            setPosition(Vector3(c.handCols[q * 4], c.handCols[q * 4 + 1], c.handCols[q * 4 + 2]))
                            setScaleVector(Vector3(r, r, r))
                        }
                    }
                }
                emitter.components[TransformComponent::class.java]
                    ?.setPosition(Vector3(WaterControls.cx, WaterControls.cy, WaterControls.cz))
            }
        },
    )
}

/**
 * Reads the room from plane detection: returns the lowest FLOOR (without one, assume the tracking origin is on
 * the floor, or 1.2 m below the eyes) and gives every other detected surface to the simulation as a thin slab
 * the water lands on and runs off: tables, sofas, beds, cabinets, walls, doors, the ceiling. People are left out.
 */
private suspend fun loadRoom(head: Vector3, sim: WaterSim, semantics: MutableList<SemanticLabelType>, used: MutableList<Slab>): Float {
    val (floor, chosen) = readRoom(head)
    for ((sem, slab) in chosen) { semantics.add(sem); used.add(slab) }
    // the water collides with the scanned mesh only (what hides it is what stops it); planes are only drawn
    // and labelled. The FLOOR plane still sets the endless floor under everything, which holds the water
    // before the mesh arrives and wherever the scan has holes
    return floor ?: if (head.y > 0.9f) 0f else head.y - 1.2f
}

/**
 * The room as plane detection sees it now: the lowest FLOOR (null without one) and every other surface the water
 * lands on and runs off: tables, sofas, beds, cabinets, walls, doors, the ceiling. People are left out.
 */
private suspend fun readRoom(head: Vector3, log: Boolean = true): Pair<Float?, List<Pair<SemanticLabelType, Slab>>> {
    val planes = try {
        withTimeoutOrNull(1500) { PlaneTrackingManager.loadAllAnchors() }
    } catch (e: Exception) {
        Log.w(TAG, "stage: plane tracking failed", e); null
    }
    if (log) Log.i(TAG, "stage: planes=${planes?.size} state=${PlaneTrackingManager.state}")
    // tilted (ARBITRARY) planes are snapped flat or upright in planeSlab
    val chosen = planes.orEmpty()
        .filter { it.semantics != SemanticLabelType.FLOOR && it.semantics != SemanticLabelType.HUMAN }
        .mapNotNull { pl -> planeSlab(pl, head, log)?.let { pl.semantics to it } }
        .let { dropDuplicateWalls(it, head, log) }
        .take(WaterSim.MAX_PLANES)
    if (log) for ((sem, slab) in chosen) {
        val f = slab.f
        Log.i(TAG, "stage: surface $sem at=(${f[0]}, ${f[1]}, ${f[2]}) n=(${f[3]}, ${f[4]}, ${f[5]}) half=(${f[12]}, ${f[13]}) tris=${slab.tris.size / 6}")
    }
    val floor = planes?.filter { it.semantics == SemanticLabelType.FLOOR }?.map { it.transform.position.y }?.minOrNull()
    return floor to chosen
}

/** Slabs packed the way the simulation holds them (a plane with too many outline triangles keeps its rectangle). */
private fun roomPlanes(slabs: List<Slab>): RoomPlanes {
    val n = slabs.size
    val pl = FloatArray(n * WaterSim.PLANE_STRIDE); val tr = FloatArray(n * WaterSim.MAX_TRIS * 6); val tc = IntArray(n)
    slabs.forEachIndexed { i, s ->
        System.arraycopy(s.f, 0, pl, i * WaterSim.PLANE_STRIDE, WaterSim.PLANE_STRIDE)
        val nt = s.tris.size / 6
        if (nt <= WaterSim.MAX_TRIS) { System.arraycopy(s.tris, 0, tr, i * WaterSim.MAX_TRIS * 6, nt * 6); tc[i] = nt }
    }
    return RoomPlanes(n, pl, tr, tc)
}

/** A rough fingerprint of a set of planes, to tell whether detection changed anything (1 cm steps). */
private fun roomKey(slabs: List<Slab>): Long = slabs.fold(slabs.size.toLong()) { k, s ->
    var h = k
    for (q in intArrayOf(0, 1, 2, 12, 13)) h = h * 31 + Math.round(s.f[q] * 100f)
    h * 31 + s.tris.size
}

/** A room surface for the water: [f] as [WaterSim.planes] holds it, [tris] its outline in (u, v) about the centre. */
private class Slab(val f: FloatArray, val tris: FloatArray, val world: List<Vector3>, val idx: List<Int>)

/**
 * Plane detection often finds the same wall twice or three times, 10-20 cm apart (a shelf, a screen, the wall);
 * the water stopped at the nearest copy, short of the real wall. Of overlapping parallel walls the farthest stays.
 */
private fun dropDuplicateWalls(all: List<Pair<SemanticLabelType, Slab>>, head: Vector3, log: Boolean = true): List<Pair<SemanticLabelType, Slab>> {
    fun dist(s: Slab) = (head.x - s.f[0]) * s.f[3] + (head.y - s.f[1]) * s.f[4] + (head.z - s.f[2]) * s.f[5]
    val walls = all.filter { it.first == SemanticLabelType.WALL }
    return all.filter { (sem, s) ->
        if (sem != SemanticLabelType.WALL) return@filter true
        val f = s.f
        walls.none { (_, o) ->
            if (o === s) return@none false
            val g = o.f
            val dot = f[3] * g[3] + f[4] * g[4] + f[5] * g[5]
            if (kotlin.math.abs(dot) < 0.97f) return@none false
            // how far apart along the normal, and whether this one's centre lies within the other's extent
            val dx = f[0] - g[0]; val dy = f[1] - g[1]; val dz = f[2] - g[2]
            val gap = kotlin.math.abs(dx * g[3] + dy * g[4] + dz * g[5])
            val au = kotlin.math.abs(dx * g[6] + dy * g[7] + dz * g[8]); val av = kotlin.math.abs(dx * g[9] + dy * g[10] + dz * g[11])
            gap < 0.3f && au < g[12] && av < g[13] && kotlin.math.abs(dist(o)) > kotlin.math.abs(dist(s))
        }.also { if (!it && log) Log.i(TAG, "stage: drop duplicate wall at=(${f[0]}, ${f[1]}, ${f[2]})") }
    }
}

private fun planeSlab(pl: com.pico.spatial.sense.plane.PlaneAnchor, head: Vector3, log: Boolean = true): Slab? {
    val t = pl.transform
    val pos = t.position
    val verts = pl.vertices
    if (verts.size < 3) return null
    val asWorld = verts.map { Vector3(it.x, it.y, it.z) }
    val asLocal = verts.map { val r = t.quaternion.rotateVector(it); Vector3(pos.x + r.x, pos.y + r.y, pos.z + r.z) }
    fun offCentre(w: List<Vector3>): Float {
        var x = 0f; var y = 0f; var z = 0f
        for (v in w) { x += v.x; y += v.y; z += v.z }
        x = x / w.size - pos.x; y = y / w.size - pos.y; z = z / w.size - pos.z
        return x * x + y * y + z * z
    }
    val local = offCentre(asLocal) < offCentre(asWorld)
    val w = if (local) asLocal else asWorld
    // area-weighted normal of the outline's triangles (a fan when there are no indices)
    val idx = pl.indices.takeIf { it.size >= 3 && it.all { k -> k in w.indices } } ?: (1 until w.size - 1).flatMap { listOf(0, it, it + 1) }
    var nx = 0f; var ny = 0f; var nz = 0f
    var k = 0
    while (k + 2 < idx.size) {
        val a = w[idx[k]]; val b = w[idx[k + 1]]; val c = w[idx[k + 2]]
        val ux = b.x - a.x; val uy = b.y - a.y; val uz = b.z - a.z
        val vx = c.x - a.x; val vy = c.y - a.y; val vz = c.z - a.z
        nx += uy * vz - uz * vy; ny += uz * vx - ux * vz; nz += ux * vy - uy * vx
        k += 3
    }
    var nl = sqrt(nx * nx + ny * ny + nz * nz)
    if (nl < 1e-6f) return null
    nx /= nl; ny /= nl; nz /= nl
    // Tilted planes: stool seats came in tipped 30-40 degrees (dropping them lost the stools, keeping them made
    // ramps). Snap them level, or upright when near a wall; leave out the ones that really are steep slopes.
    if (pl.planeOrientation == PlaneOrientation.ARBITRARY) {
        if (log) Log.i(TAG, "stage: tilted ${pl.semantics} at=$pos n=($nx, $ny, $nz)")
        when {
            ny > 0.7f -> { nx = 0f; ny = 1f; nz = 0f }
            ny < -0.7f -> { nx = 0f; ny = -1f; nz = 0f }
            kotlin.math.abs(ny) < 0.35f -> { ny = 0f; val l = sqrt(nx * nx + nz * nz); nx /= l; nz /= l }
            else -> return null
        }
    }
    // face up for upward surfaces, down for ceilings, toward you for the rest (the slab is two-sided anyway)
    val flip = when (pl.planeOrientation) {
        PlaneOrientation.HORIZONTAL_UPWARD -> ny < 0f
        PlaneOrientation.HORIZONTAL_DOWNWARD -> ny > 0f
        // a tilted plane snapped level faces up (sitting, a stool seat can be level with your eyes)
        PlaneOrientation.ARBITRARY -> if (ny * ny > 0.99f) ny < 0f && pos.y < head.y + 0.3f else (head.x - pos.x) * nx + (head.y - pos.y) * ny + (head.z - pos.z) * nz < 0f
        else -> (head.x - pos.x) * nx + (head.y - pos.y) * ny + (head.z - pos.z) * nz < 0f
    }
    if (flip) { nx = -nx; ny = -ny; nz = -nz }
    // in-plane axes: horizontal along a wall, world x projected onto a table
    var ux: Float; var uy: Float; var uz: Float
    if (kotlin.math.abs(ny) < 0.7f) { ux = nz; uy = 0f; uz = -nx } else { ux = 1f - nx * nx; uy = -nx * ny; uz = -nx * nz }
    nl = sqrt(ux * ux + uy * uy + uz * uz); ux /= nl; uy /= nl; uz /= nl
    val vx = ny * uz - nz * uy; val vy = nz * ux - nx * uz; val vz = nx * uy - ny * ux
    var lu = Float.MAX_VALUE; var hu = -Float.MAX_VALUE; var lv = Float.MAX_VALUE; var hv = -Float.MAX_VALUE
    var dn = 0f
    for (p in w) {
        val dx = p.x - pos.x; val dy = p.y - pos.y; val dz = p.z - pos.z
        val a = dx * ux + dy * uy + dz * uz; val b = dx * vx + dy * vy + dz * vz
        dn += dx * nx + dy * ny + dz * nz
        if (a < lu) lu = a; if (a > hu) hu = a; if (b < lv) lv = b; if (b > hv) hv = b
    }
    dn /= w.size
    val eu = (hu - lu) / 2; val ev = (hv - lv) / 2
    if (eu < 0.08f || ev < 0.08f) return null                       // slivers
    val mu = (hu + lu) / 2; val mv = (hv + lv) / 2
    // the outline triangles in (u, v) about the centre
    val tris = FloatArray(idx.size / 3 * 6)
    for (q in 0 until idx.size / 3 * 3) {
        val p = w[idx[q]]
        val dx = p.x - pos.x; val dy = p.y - pos.y; val dz = p.z - pos.z
        tris[q * 2] = dx * ux + dy * uy + dz * uz - mu; tris[q * 2 + 1] = dx * vx + dy * vy + dz * vz - mv
    }
    // the outline flat on the plane, for drawing it
    val flat = w.map { val e = (it.x - pos.x) * nx + (it.y - pos.y) * ny + (it.z - pos.z) * nz - dn; Vector3(it.x - nx * e, it.y - ny * e, it.z - nz * e) }
    val f = floatArrayOf(
        pos.x + ux * mu + vx * mv + nx * dn, pos.y + uy * mu + vy * mv + ny * dn, pos.z + uz * mu + vz * mv + nz * dn,
        nx, ny, nz, ux, uy, uz, vx, vy, vz, eu, ev,
    )
    if (log) Log.i(TAG, "stage: plane ${pl.semantics} ${pl.planeOrientation} outline=${if (local) "local" else "world"} verts=${w.size}")
    return Slab(f, tris, flat, idx)
}

/** A rotation whose x, y, z axes are the given (orthonormal) world directions. */
private fun basisQuat(ux: Float, uy: Float, uz: Float, vx: Float, vy: Float, vz: Float, nx: Float, ny: Float, nz: Float): Quat {
    // columns: u, v, n
    val m00 = ux; val m01 = vx; val m02 = nx
    val m10 = uy; val m11 = vy; val m12 = ny
    val m20 = uz; val m21 = vz; val m22 = nz
    val tr = m00 + m11 + m22
    val x: Float; val y: Float; val z: Float; val qw: Float
    if (tr > 0f) {
        val s = sqrt(tr + 1f) * 2f; qw = 0.25f * s; x = (m21 - m12) / s; y = (m02 - m20) / s; z = (m10 - m01) / s
    } else if (m00 > m11 && m00 > m22) {
        val s = sqrt(1f + m00 - m11 - m22) * 2f; qw = (m21 - m12) / s; x = 0.25f * s; y = (m01 + m10) / s; z = (m02 + m20) / s
    } else if (m11 > m22) {
        val s = sqrt(1f + m11 - m00 - m22) * 2f; qw = (m02 - m20) / s; x = (m01 + m10) / s; y = 0.25f * s; z = (m12 + m21) / s
    } else {
        val s = sqrt(1f + m22 - m00 - m11) * 2f; qw = (m10 - m01) / s; x = (m02 + m20) / s; y = (m12 + m21) / s; z = 0.25f * s
    }
    // the constructor's argument order is not documented: keep the one that really maps x onto u
    val a = Quat(x, y, z, qw)
    val r = a.rotateVector(Vector3(1f, 0f, 0f))
    return if (r.x * ux + r.y * uy + r.z * uz > 0.99f) a else Quat(qw, x, y, z)
}

/** Offset changes under this (m) leave the drawn room where it is. */
private const val ROOM_DEADBAND = 0.015f

/**
 * Whether the first poke or direct pinch of a session measures the offset between hand tracking and content space
 * (it differs per session, 19-28 cm so far).
 */
/** Samples of the first touch that make the session's offset (a touch gives a few dozen in well under a second). */
private const val CAL_SAMPLES = 15

private const val POKE_CALIBRATE = true

private val SEMANTIC_TINT = mapOf(
    SemanticLabelType.TABLE to Triple(1f, 0.75f, 0.25f),
    SemanticLabelType.WALL to Triple(0.45f, 0.7f, 1f),
    SemanticLabelType.CEILING to Triple(0.7f, 0.7f, 0.7f),
)

/** One room plane as the water sees it: faint while Show room is on, glowing where the water touches it. */
internal class PlaneBoard(
    val entity: Entity,
    private val mat: UnlitMaterial,
    private val base: Float = 0.22f,
    /** The scanned mesh's wireframe: clear with Show room on, and bright where the water touches it. */
    private val wire: UnlitMaterial? = null,
) {
    /** Diagnosis: the centre of the triangles this board draws (world), when known. */
    var centre: FloatArray? = null
    /** The wireframe child, for the mesh boards. */
    var wireEntity: Entity? = null
    /** The mesh boards' occluder: the same triangles, invisible, hiding what is behind them; always shown. */
    var occluder: Entity? = null
    private var glow = 0f
    private var shown = -1f
    private var shownWire = -1f
    fun update(hits: Float, show: Boolean, dt: Float) {
        // a few dozen drops touching lights it fully; it fades over about a second once the water leaves
        // Show room off means nothing of the room is drawn: water resting on a surface kept its glow on for good
        val to = if (show) minOf(1f, hits / 40f) else 0f
        if (!show) glow = 0f
        glow = if (to > glow) glow + (to - glow) * 0.5f else glow * (1f - minOf(1f, dt * 2.5f))
        val a = (if (show) base else 0f) + (if (wire != null) 0.2f else 0.5f) * glow
        val wa = if (wire != null) minOf(1f, (if (show) 0.55f else 0f) + 0.6f * glow) else 0f
        val on = a > 0.01f || wa > 0.01f
        if (entity.enabled != on) entity.enabled = on
        if (!on) return
        if (kotlin.math.abs(a - shown) > 0.01f) { shown = a; mat.setOpacity(a) }
        if (wire != null && kotlin.math.abs(wa - shownWire) > 0.01f) { shownWire = wa; wire.setOpacity(wa) }
    }
}

/** What a plane is and where, to 5 cm: the same key means the same board can stay. */
private fun slabKey(sl: Slab, label: SemanticLabelType): String {
    var x = 0f; var y = 0f; var z = 0f
    for (v in sl.world) { x += v.x; y += v.y; z += v.z }
    val n = sl.world.size.coerceAtLeast(1)
    return "${label.ordinal}:${Math.round(x / n / 0.05f)}:${Math.round(y / n / 0.05f)}:${Math.round(z / n / 0.05f)}:${sl.world.size}"
}

/**
 * The pinch point of the most tightly pinched hand that holds nothing yet (under 3.5 cm), into out[0..2];
 * its index (0 left, 1 right), or null.
 */
private fun freePinchingHand(provider: HandTrackingProvider, out: FloatArray): Int? {
    val data = provider.latestData
    val c = WaterControls
    var best = 0.035f * 0.035f; var which: Int? = null
    listOf(data.left, data.right).forEachIndexed { h, pose ->
        if (pose == null || c.farHeld[h] || c.pinching[h]) return@forEachIndexed
        val a = pose[HandJoint.Index.THUMB_TIP].position; val b = pose[HandJoint.Index.INDEX_TIP].position
        if (a.x == 0f && a.y == 0f && a.z == 0f) return@forEachIndexed
        val d = (a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z)
        if (d < best) {
            best = d; which = h
            out[0] = (a.x + b.x) / 2; out[1] = (a.y + b.y) / 2; out[2] = (a.z + b.z) / 2
        }
    }
    return which
}

private val wasHolding = BooleanArray(2)
private val releasedAt = LongArray(2)
/** Seconds for a released hand's joints to grow back to full size. */
private const val RELEASE_FADE = 0.6f
/** The most a far grab multiplies the hand's motion (a ball across the room). */
private const val FAR_GAIN_MAX = 3f
private fun sq(x: Float) = x * x

/** Joint spheres and pinch state for both hands, handed to the simulation thread. */
private fun pollHands(provider: HandTrackingProvider) {
    val data = provider.latestData
    val c = WaterControls
    val now = java.lang.System.nanoTime()
    synchronized(c.hands) {
        var n = 0
        listOf(data.left, data.right).forEachIndexed { h, pose ->
            // a hand that just let go is inside the water: its joints come back gradually, or they shoved the
            // water away on release (a tap pushed the ball)
            if (pose == null) { if (!c.farEvt[h]) c.pinching[h] = false; return@forEachIndexed }   // a pointer grab holds on
            val thumb = pose[HandJoint.Index.THUMB_TIP].position
            val index = pose[HandJoint.Index.INDEX_TIP].position
            val dx = thumb.x - index.x; val dy = thumb.y - index.y; val dz = thumb.z - index.z
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            val valid = !(thumb.x == 0f && thumb.y == 0f && thumb.z == 0f)
            val o = c.trackOff
            if (c.farHeld[h] && valid && d > 0.07f) { c.farHeld[h] = false; c.farEvt[h] = false; c.pinching[h] = false }    // fingers wide open: a lost pointer-up
            if (c.farHeld[h] && c.farEvt[h]) {
                // a far grab on the system pointer: it moves the grab itself (see the pointer handler)
                wasHolding[h] = true
                return@forEachIndexed
            }
            if (c.farHeld[h]) {
                // a far grab: held until the system pointer lifts, the water at the pinch plus the grab offset
                c.pinching[h] = valid
                val palm = pose[HandJoint.Index.PALM].position
                val palmOk = !(palm.x == 0f && palm.y == 0f && palm.z == 0f)
                if (valid && palmOk) {
                    if (c.farFresh[h]) { c.palmStart[h * 3] = palm.x; c.palmStart[h * 3 + 1] = palm.y; c.palmStart[h * 3 + 2] = palm.z; c.farFresh[h] = false }
                    // the grab point plus the palm's motion since it took hold, scaled up for a far ball. The point
                    // between the fingertips moved as the fingers opened to let go, and the water was flicked away
                    val g = c.farGain[h]
                    val pm = floatArrayOf(palm.x, palm.y, palm.z)
                    for (k in 0..2) {
                        c.pinchAt[h * 3 + k] = c.farStart[h * 3 + k] + c.farOff[h * 3 + k] + (pm[k] - c.palmStart[h * 3 + k]) * g
                    }
                }
                // a hand holding water does not also push it: its joints shoved the water away while the grab
                // pulled it back, and the ball bounced back and forth
                wasHolding[h] = true
                return@forEachIndexed
            }
            // pinches come from the system's pointer events only (see the pointer handler); here the hand only pushes
            c.pinching[h] = false
            // let go just now (this very update): the joints start from nothing. Noting the release one update
            // late put every joint back at full size inside the water for that update, and it shoved the water
            // away: the push after a release in Full Space
            if (wasHolding[h]) { releasedAt[h] = now; wasHolding[h] = false }
            val n0 = n
            n = addJoints(pose, c.handCols, n)
            val fade = ((now - releasedAt[h]) / 1e9f / RELEASE_FADE).coerceIn(0f, 1f)
            for (q in n0 until n) {
                c.handCols[q * 4] += o[0]; c.handCols[q * 4 + 1] += o[1]; c.handCols[q * 4 + 2] += o[2]
                c.handCols[q * 4 + 3] *= fade * fade
            }
        }
        c.handColCount = n
    }
}

private fun addJoints(pose: HandPose, out: FloatArray, start: Int): Int {
    var n = start
    for (j in pose.handJoints) {
        if (n >= WaterSim.MAX_COLLIDERS) break
        val p = j.position
        if (p.x == 0f && p.y == 0f && p.z == 0f) continue
        val r = if (j.index == HandJoint.Index.PALM) 0.03f else 0.012f     // the web version: joint radius x1.5, palm 3 cm
        out[n * 4] = p.x; out[n * 4 + 1] = p.y; out[n * 4 + 2] = p.z; out[n * 4 + 3] = r
        n++
    }
    return n
}


/** One label tag: its id (its attachment), the text and the colour of its label. */
internal class TagUi(val id: Int, val label: SemanticLabelType, val text: String, val from: String, val plane: Boolean, val color: Int)

/**
 * A label tag: the label in both languages and, smaller beneath, where it comes from. A plane's tag is filled in
 * its label colour (planes are drawn as a filled surface); the mesh's is dark, edged in the colour (the mesh is
 * lines only).
 */
@Composable
private fun LabelTag(t: TagUi) {
    val col = androidx.compose.ui.graphics.Color(t.color)
    val ink = if (t.plane) androidx.compose.ui.graphics.Color(0xFF101418) else col
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(if (t.plane) 14.dp else 50.dp)
    androidx.compose.foundation.layout.Column(
        Modifier
            .clip(shape)
            .background(if (t.plane) col.copy(alpha = 0.92f) else androidx.compose.ui.graphics.Color(0xCC101418))
            .then(if (t.plane) Modifier else Modifier.border(3.dp, col, shape))
            .padding(horizontal = 22.dp, vertical = 10.dp),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
    ) {
        com.pico.spatial.ui.design.Text(text = t.text, color = ink, fontSize = 30.sp, fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        com.pico.spatial.ui.design.Text(text = t.from, color = ink.copy(alpha = 0.75f), fontSize = 18.sp)
    }
}

/** Tags for the planes: each plane's label at the centre of its outline. */
private fun slabTags(slabs: List<Slab>, semantics: List<SemanticLabelType>): List<RoomTag> = slabs.mapIndexedNotNull { i, s ->
    val l = semantics.getOrNull(i)?.takeIf { it != SemanticLabelType.UNKNOWN } ?: return@mapIndexedNotNull null
    if (s.world.isEmpty()) return@mapIndexedNotNull null
    var x = 0f; var y = 0f; var z = 0f
    for (v in s.world) { x += v.x; y += v.y; z += v.z }
    val n = s.world.size
    var area = 0f
    for (t in 0 until s.idx.size / 3) {
        val a = s.world.getOrNull(s.idx[t * 3]) ?: continue; val b = s.world.getOrNull(s.idx[t * 3 + 1]) ?: continue; val c = s.world.getOrNull(s.idx[t * 3 + 2]) ?: continue
        val ux = b.x - a.x; val uy = b.y - a.y; val uz = b.z - a.z; val vx = c.x - a.x; val vy = c.y - a.y; val vz = c.z - a.z
        val cx = uy * vz - uz * vy; val cy = uz * vx - ux * vz; val cz = ux * vy - uy * vx
        area += sqrt(cx * cx + cy * cy + cz * cz) / 2f
    }
    RoomTag(l, x / n, y / n, z / n, n, area)
}

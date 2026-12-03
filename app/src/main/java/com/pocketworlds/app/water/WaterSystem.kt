package com.pocketworlds.app.water

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Component
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.EntityQueryCondition
import com.pico.spatial.core.ecs.SceneUpdateContext
import com.pico.spatial.core.ecs.System
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.math.Vector3

/** Commands from either window (the launcher panel or the volume itself) to the running water. */
object WaterControls {
    @Volatile var reform = false
    @Volatile var gravity = false
    @Volatile var splash = false
    @Volatile var reset = false
    @Volatile var tension = 0.94f
    @Volatile var follow = FOLLOW_LOOSE
    // grab: the volume's drag gesture writes these; the simulation thread reads them
    @Volatile var grabActive = false
    @Volatile var grabX = 0f
    @Volatile var grabY = 0f
    @Volatile var grabZ = 0f
    // the body's centre, published by the simulation thread for the gesture and the grab target
    @Volatile var cx = 0f
    @Volatile var cy = 0f
    @Volatile var cz = 0f
    /** Smoothed timings for the spike report (milliseconds). */
    @Volatile var stepMs = 0f
    @Volatile var simMs = 0f
    @Volatile var meshMs = 0f
    @Volatile var uploadMs = 0f
    @Volatile var vertCount = 0
    /** Worst sim / mesh time in the last ~second (ms): spikes the averages hide. */
    @Volatile var peakMs = 0f

    // ---- Full Space (Stage) ----
    @Volatile var stage = false
    @Volatile var headX = 0f
    @Volatile var headY = 0f
    @Volatile var headZ = 0f
    /** The direction the user faces, flattened to the floor (unit x, z). */
    /** Full Space: where the water first appeared, beside the main window; Reset goes back here. */
    val spawn = FloatArray(3)
    @Volatile var headFx = 0f
    @Volatile var headFz = -1f
    /** Total collider push over the last log interval (diagnostics). */
    @Volatile var pokeLog = 0f
    /** How stirred the water is (the sound and the glow follow it). */
    @Volatile var agitation = 0f
    /** Where Reform calls the water back to (Stage coordinates, metres). */
    val home = FloatArray(3)
    /** Hand input from the main thread: joint spheres (x, y, z, r) and per-hand pinch state, guarded by [hands]. */
    val hands = Any()
    val handCols = FloatArray(WaterSim.MAX_COLLIDERS * 4)
    var handColCount = 0
    val pinching = BooleanArray(2)
    val pinchAt = FloatArray(6)
    /** A far (look-and-pinch / ray) grab held by each hand: the water follows that hand's pinch plus this offset. */
    val farHeld = BooleanArray(2)
    val farOff = FloatArray(6)
    /** Per hand: where the fingers were when a far grab took hold, and how much further than the hand the water moves. */
    val farStart = FloatArray(6)
    val farGain = FloatArray(2) { 1f }
    /** Per hand: where the palm was when the grab took hold (the water follows the palm, which stays put while
     *  the fingers open to let go), and whether a far grab still has to note it. */
    val palmStart = FloatArray(6)
    val farFresh = BooleanArray(2)
    /** Per hand: a far grab driven by the system pointer's own position (as in the volume), and the offset from
     *  that position to the grab point. */
    val farEvt = BooleanArray(2)
    val evtOff = FloatArray(6)
    /**
     * Full Space: what to add to a hand-tracking (or head, or plane) position to get the content position. The
     * Stage's content is drawn ~14 cm off the tracking origin; measured on each touch (see WaterStage).
     */
    val trackOff = FloatArray(3)
    @Volatile var trackOffSet = false
    /** Runs on the main thread each frame before the next step is handed out (hand polling, audio emitter). */
    @Volatile var frameHook: (() -> Unit)? = null
    /** Full Space: newly detected room planes, taken up by the simulation before its next step. */
    @Volatile var pendingRoom: RoomPlanes? = null
    /** Full Space: a newly scanned room mesh (an empty one = none), taken up before the next step. */
    @Volatile var pendingMesh: RoomMeshData? = null
    @Volatile var sound: WaterSound? = null
    @Volatile var soundOn = true
}

/** Full Space has no walls: past this horizontal distance from your head (m) the water is drawn back. */

/**
 * [registerSystem] is app-wide, not per window: the window, volume and Full Space each hold the water system
 * while their ball is shown, and it is unregistered only when the last one lets go (an early unregister froze
 * the other ball).
 */
object WaterSystemRef {
    private var count = 0
    fun acquire() { if (count++ == 0) com.pico.spatial.ui.foundation.dsl.registerSystem<WaterSystem>() }
    fun release() { if (count > 0 && --count == 0) com.pico.spatial.ui.foundation.dsl.unregisterSystem<WaterSystem>() }
}

private const val GRAB_KEY = 1

/**
 * Owns the simulation thread. Each frame the ECS system uploads the last finished surface (main thread,
 * well under a millisecond) and hands the next step to the workers, so physics and meshing overlap rendering
 * instead of running inside the frame. The surface arrays are only read by the upload while no step runs.
 */
/** Stands in when sound is off, so the water is still measured for the glow. */
private val NO_SOUND = WaterSound().also { it.on = false }

class WaterWorker(val sim: WaterSim, val surface: WaterSurface, private val stage: Boolean = false) {
    // Two threads in a pipeline: while one steps the simulation, the other meshes the previous step's
    // snapshot. A frame then costs the slower of the two instead of their sum.
    private val simExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "water-sim") }
    private val meshExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "water-mesh") }
    private var simJob: java.util.concurrent.Future<*>? = null
    private var meshJob: java.util.concurrent.Future<*>? = null
    private var grabbing = false
    private val heldAt = FloatArray(3)
    private val restAnchor = FloatArray(3)
    private var heldBefore = false
    /** The damping while held, eased back down to the free water's after a release (dropping it at once let
     *  the ball bounce on letting go). */
    private var heldDamp = 0f

    /** Not held: how much faster than at the default Follow the water pulls itself together again. */
    private fun freeScale() = followK(WaterControls.follow) / followK(FOLLOW_LOOSE)
    private fun freePull() = PULL * freeScale()

    /** The free water's damping, or what is left of the held damping just after a release. */
    private fun freeDamp(dt: Float): Float {
        heldDamp *= kotlin.math.exp(-dt / 0.3f)
        return maxOf(0.5f, heldDamp)
    }

    /**
     * While water is held, the whole ball is always pulled after the hand (keeping its distance to the grab point)
     * by a spring: the further it trails, the harder the pull, so it always catches up, however far the hand goes.
     * The Follow slider sets how fast: the spring's stiffness. Returns whether water is held.
     */
    private fun follows(): Boolean {
        sim.followHeld = false
        if (!sim.heldAnchor(heldAt)) return false
        sim.followHeld = true
        if (!stage && !heldBefore) { restAnchor[0] = sim.anchor[0]; restAnchor[1] = sim.anchor[1]; restAnchor[2] = sim.anchor[2] }
        heldBefore = true
        sim.anchor[0] = heldAt[0]; sim.anchor[1] = heldAt[1]; sim.anchor[2] = heldAt[2]
        val k = followK(WaterControls.follow)
        sim.pull = k; sim.pullMax = 1e4f            // no cap: far behind, pulled harder
        sim.damping = 1.2f * kotlin.math.sqrt(k)    // a little under critical: one soft wobble, no ringing
        heldDamp = sim.damping
        return true
    }
    @Volatile private var fresh = true

    fun busy() = simJob?.isDone == false || meshJob?.isDone == false

    /** Called on the main thread when no job runs: returns true when a new surface is ready to upload. */
    fun takeFresh(): Boolean { val f = fresh; fresh = false; return f }

    /** The egg's yolk, meshed next to the water while the egg look is on. */
    var yolk: WaterSurface? = null
    @Volatile var yolkFresh = false

    fun submit(dt: Float) {
        surface.capture()
        val y = yolk?.takeIf { WaterLook.egg }
        y?.capture()
        sim.yolkN = if (WaterLook.egg) (sim.n * WaterSim.YOLK_SHARE).toInt() else 0
        meshJob = meshExec.submit {
            val t1 = java.lang.System.nanoTime()
            try { surface.update(); y?.update() } catch (e: Throwable) { logFail("mesh", e); return@submit }
            if (y != null) yolkFresh = true
            WaterControls.meshMs = ema(WaterControls.meshMs, java.lang.System.nanoTime() - t1)
            WaterControls.vertCount = surface.vertCount
            fresh = true
        }
        simJob = simExec.submit {
            val t0 = java.lang.System.nanoTime()
            try {
                applyControls(dt)
                sim.step(dt)
                val bad = sim.sanitize()
                if (bad > 0) android.util.Log.w("PocketWorlds", "sim: $bad particles were not finite, put back")
            } catch (e: Throwable) { logFail("sim", e); return@submit }
            val snd = WaterControls.sound
            if (snd != null && WaterControls.soundOn) audio(snd, dt) else audio(null, dt)
            WaterControls.cx = sim.centroid[0]; WaterControls.cy = sim.centroid[1]; WaterControls.cz = sim.centroid[2]
            WaterControls.simMs = ema(WaterControls.simMs, java.lang.System.nanoTime() - t0)
        }
    }

    private var reformT = 0f
    private val handGrab = BooleanArray(2)
    private var agitation = 0f
    private var lone = 0
    private val prevC = FloatArray(3)

    private fun applyControls(dt: Float) {
        val c = WaterControls
        c.pendingRoom?.let { c.pendingRoom = null; sim.applyRoom(it) }
        c.pendingMesh?.let { c.pendingMesh = null; sim.room = it.takeIf { m -> m.count > 0 } }
        val snd = c.sound?.takeIf { c.soundOn }
        if (c.reset) {
            c.reset = false; c.gravity = false
            if (stage) {
                // beside the main window as it is now: you look at the window to tap Reset, so it lies where you
                // face; same spot as on entering Full Space (0.95 m ahead, 0.46 m to the left, a little low).
                // The window may have been moved since, so the first spawn point is only the fallback.
                val fx = c.headFx; val fz = c.headFz
                if (fx * fx + fz * fz > 0.5f && (c.headX != 0f || c.headY != 0f || c.headZ != 0f)) {
                    c.spawn[0] = c.headX + fx * 0.95f + fz * 0.46f
                    c.spawn[1] = c.headY - 0.12f
                    c.spawn[2] = c.headZ + fz * 0.95f - fx * 0.46f
                }
                c.home[0] = c.spawn[0]; c.home[1] = c.spawn[1]; c.home[2] = c.spawn[2]
                sim.reset(c.home[0], c.home[1], c.home[2])
            } else sim.reset(sim.resetAt[0], sim.resetAt[1], sim.resetAt[2])
        }
        if (c.reform) {
            c.reform = false; c.gravity = false
            if (stage) {
                // gather where it is, rising into the air if it lies low (spread on the floor or a table)
                c.home[0] = sim.centroid[0]; c.home[2] = sim.centroid[2]
                c.home[1] = maxOf(sim.centroid[1], c.headY - 0.35f)
                val dx = sim.centroid[0] - c.home[0]; val dy = sim.centroid[1] - c.home[1]; val dz = sim.centroid[2] - c.home[2]
                if (reformT <= 0f && (sim.gravity || dx * dx + dy * dy + dz * dz > 0.04f)) snd?.rise()
                reformT = 2.2f
            } else if (sim.gravity || sim.centroid[1] < -0.05f) snd?.rise()
        }
        if (stage) {
            // The web version's anchor: the water holds itself together wherever you leave it; while reforming it
            // is pulled home, near-critically damped so the drops fly back and settle instead of overshooting.
            // No leash: pushed away, it stays where it ends up (Reform brings it back in front of you).
            if (reformT > 0f) {
                reformT -= dt
                sim.anchor[0] = c.home[0]; sim.anchor[1] = c.home[1]; sim.anchor[2] = c.home[2]
                sim.pull = freePull(); sim.pullMax = 14f * freeScale(); sim.damping = 6f
            } else if (!follows()) {
                sim.anchor[0] = sim.centroid[0]; sim.anchor[1] = sim.centroid[1]; sim.anchor[2] = sim.centroid[2]
                sim.pull = freePull(); sim.pullMax = 6f * freeScale(); sim.damping = freeDamp(dt)
            }
        } else if (!follows()) {
            if (heldBefore) {
                // the window and the volume: let go, the water's own place again
                heldBefore = false
                sim.anchor[0] = restAnchor[0]; sim.anchor[1] = restAnchor[1]; sim.anchor[2] = restAnchor[2]
            }
            // the water's own pull together (and stray drops finding their way back) goes with the Follow speed
            sim.pull = freePull(); sim.pullMax = 6f * freeScale()
            if (heldDamp > 0.5f) sim.damping = freeDamp(dt)
        }
        // the Follow slider: how much of the way held particles go to the hand per substep, in every mode
        sim.grabPull = 0.15f + 0.6f * c.follow            // 0.45 at the default, as before the slider
        sim.maxGrabStep = 0.1f
        synchronized(c.hands) {
            if (stage) {
                java.lang.System.arraycopy(c.handCols, 0, sim.cols, 0, c.handColCount * 4)
                sim.nCols = c.handColCount
            }
            // one grab per hand (Full Space: hand tracking; window and volume: each system pointer)
            for (h in 0..1) {
                val key = 10 + h
                if (c.pinching[h]) {
                    val x = c.pinchAt[h * 3]; val y = c.pinchAt[h * 3 + 1]; val z = c.pinchAt[h * 3 + 2]
                    if (!handGrab[h]) { handGrab[h] = sim.grab(key, x, y, z); if (handGrab[h]) snd?.bloop() }
                    else sim.moveGrab(key, x, y, z)
                } else if (handGrab[h]) {
                    sim.release(key, if (stage) WaterSim.RELEASE_CAP else 0f); handGrab[h] = false; snd?.plop()   // Full Space: a gentle throw at most
                }
            }
        }
        sim.gravity = c.gravity
        sim.tension = c.tension
        if (c.splash) {
            c.splash = false
            sim.splash(sim.centroid[0], sim.centroid[1] + 0.05f, sim.centroid[2] + 0.08f, 2.2f, 0.2f)
            snd?.splash()
        }
        if (c.grabActive) {
            if (!grabbing) { grabbing = sim.grab(GRAB_KEY, c.grabX, c.grabY, c.grabZ); if (grabbing) snd?.bloop() }
            else sim.moveGrab(GRAB_KEY, c.grabX, c.grabY, c.grabZ)
        } else if (grabbing) {
            sim.release(GRAB_KEY, if (stage) WaterSim.RELEASE_CAP else 0f); grabbing = false; snd?.plop()
        }
    }

    /** Turns what the water did this step into bubbles (the web version's _audio). */
    private fun audio(snd0: WaterSound?, dt: Float) {
        if (dt <= 0f) return
        val snd = snd0 ?: NO_SOUND
        snd.budget = minOf(snd.budget + dt * 18f, 12f)
        val c = sim.centroid
        // agitation: how fast the water moves relative to its own centre (a ball drifting calmly is silent)
        val vcx = (c[0] - prevC[0]) / dt; val vcy = (c[1] - prevC[1]) / dt; val vcz = (c[2] - prevC[2]) / dt
        prevC[0] = c[0]; prevC[1] = c[1]; prevC[2] = c[2]
        val v = sim.v
        var a = 0f; var lonely = 0
        for (i in 0 until sim.n) {
            val b = i * 3
            a += kotlin.math.abs(v[b] - vcx) + kotlin.math.abs(v[b + 1] - vcy) + kotlin.math.abs(v[b + 2] - vcz)
            if (sim.nc[i] < 3) lonely++
        }
        a /= sim.n
        agitation += (a - agitation) * minOf(1f, dt * 6f)
        WaterControls.agitation = agitation
        // as the web version (_audio), one to one: the budget alone keeps it a trickle
        val rate = maxOf(0f, agitation - 0.12f) * 22f                       // calm water is quiet
        if (Math.random() < rate * dt) snd.drip(minOf(1f, 0.35f + agitation))
        // droplets rejoining the ball: drips
        if (lonely < lone - 2) snd.burst(minOf(2, lone - lonely - 1), 0.8f, 0.08f)
        // tearing a piece off: a few low stretchy bubbles
        if (lonely > lone + 6) snd.bubble(300f + (Math.random() * 100).toFloat(), 1.7f, 0.1f, 0.16f)
        lone = lonely
        WaterControls.pokeLog = WaterControls.pokeLog * 0.98f + sim.pokes
        // fingers pushing into it
        if (sim.pokes > 0.03f && Math.random() < minOf(0.6f, sim.pokes * 1.2f)) snd.drip(minOf(1.2f, 0.4f + sim.pokes * 4f))
        sim.pokes = 0f
        // hitting the floor: a drip cluster sized to the impact
        if (sim.floorHits > 0.02f) snd.burst(minOf(6, 1 + (sim.floorHits * 12).toInt()), minOf(1.4f, 0.5f + sim.floorHits * 2f), 0.06f)
        sim.floorHits = 0f
    }

    private var fails = 0
    /** A step that throws used to vanish inside the executor and leave the ball frozen; now it is logged. */
    private fun logFail(what: String, e: Throwable) {
        if (fails++ % 90 == 0) android.util.Log.e("PocketWorlds", "$what step failed ($fails)", e)
    }

    fun shutdown() { simExec.shutdownNow(); meshExec.shutdownNow(); surface.close() }
}

internal fun ema(old: Float, ns: Long): Float {
    val ms = ns / 1e6f
    WaterControls.peakMs = maxOf(WaterControls.peakMs * 0.985f, ms)
    return old * 0.95f + ms * 0.05f
}

class WaterComponent(
    val worker: WaterWorker,
    val mesh: MeshResource,
    val grabProxy: Entity?,
    /** The sound source, kept on the water like the grab target (null where something else moves it). */
    val emitter: Entity? = null,
    val material: Material? = null,
) : Component() {
    var lookVer = -1
    /** The glow shell and motes, updated every frame. */
    var glow: WaterGlow? = null
    /** The egg look's yolk: its own surface inside the white. */
    var yolkMesh: MeshResource? = null
    var yolkEntity: Entity? = null
    /**
     * Full Space: the entity moves to the water's centre on each upload and the vertices are written relative to
     * it. Windows and 3D content are ordered by one reference point per entity; with the entity left at the room
     * origin the water was always sorted behind the main window, even in front of it.
     */
    var follow = false
    override fun clone(): WaterComponent = WaterComponent(worker, mesh, grabProxy, emitter, material)
}

class WaterSystem : System() {
    private var pendingDt = 0f

    override fun update(context: SceneUpdateContext) {
        val entities = context.scene.queryEntity(EntityQueryCondition.hasComponent(WaterComponent::class.java))
        entities.forEach { entity ->
            val w = entity.components[WaterComponent::class.java] ?: return@forEach
            val worker = w.worker
            WaterControls.frameHook?.invoke()
            if (w.lookVer != WaterLook.version) { w.lookVer = WaterLook.version; w.material?.let { applyWaterLook(it) } }
            w.glow?.update(context.deltaTime)
            pendingDt += context.deltaTime
            if (worker.busy()) {                        // the last step is still running: keep showing the last surface
                if (pendingDt > 1f && (pendingDt * 10).toInt() % 10 == 0) android.util.Log.w("PocketWorlds", "water step stuck for ${pendingDt}s")
                return@forEach
            }
            val t0 = java.lang.System.nanoTime()
            if (worker.takeFresh()) {
                val org = worker.surface.origin
                if (w.follow) { org[0] = WaterControls.cx; org[1] = WaterControls.cy; org[2] = WaterControls.cz }
                w.mesh.updateRawMeshVertexBuffer(0) { buf -> worker.surface.writeVertices(buf) }
                if (w.follow) entity.components[TransformComponent::class.java]?.setPosition(Vector3(org[0], org[1], org[2]))
            }
            w.yolkEntity?.enabled = WaterLook.egg
            val y = worker.yolk
            if (y != null && worker.yolkFresh) {
                worker.yolkFresh = false
                // the yolk keeps its own origin, moved only together with its own vertices
                val org = y.origin
                if (w.follow) { org[0] = WaterControls.cx; org[1] = WaterControls.cy; org[2] = WaterControls.cz }
                w.yolkMesh?.updateRawMeshVertexBuffer(0) { buf -> y.writeVertices(buf) }
                if (w.follow) w.yolkEntity?.components?.get(TransformComponent::class.java)?.setPosition(Vector3(org[0], org[1], org[2]))
            }
            val t1 = java.lang.System.nanoTime()
            WaterControls.uploadMs = ema(WaterControls.uploadMs, t1 - t0)
            WaterControls.stepMs = maxOf(WaterControls.simMs, WaterControls.meshMs)
            // the invisible grab target follows the body of water
            val at = Vector3(WaterControls.cx, WaterControls.cy, WaterControls.cz)
            w.grabProxy?.components?.get(TransformComponent::class.java)?.setPosition(at)
            w.emitter?.components?.get(TransformComponent::class.java)?.setPosition(at)
            // advance by all the time since the last step, so a frame the worker missed is not lost
            worker.submit(pendingDt)
            pendingDt = 0f
        }
    }
}

fun createWaterMesh(surface: WaterSurface, halfExtent: Float, center: Vector3 = Vector3.ZERO): MeshResource {
    val descriptor = RawMeshDescriptorBuilder().use { b ->
        b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = WaterSurface.STRIDE))
            .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3))
            .streamAttribute(
                RawMeshStreamAttribute(
                    attribute = MeshVertexAttribute.NORMAL,
                    valueType = MeshVertexAttributeType.FLOAT3,
                    recordByteOffset = 12,
                )
            )
            .vertexCount(WaterSurface.MAX_SOUP)
            .indexCount(WaterSurface.MAX_INDICES)
            .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
            .isDynamic(true)                     // only the vertex buffer is ever updated
            .boundingBox(BoundingBox(center, Vector3(halfExtent, halfExtent, halfExtent)))
            .addSubMesh(0, WaterSurface.MAX_INDICES, 0, "water")
            .build()
    }
    return descriptor.use { d ->
        RawMesh.create(d).use { raw ->
            check(raw.populateVertexBuffer(0) { buf -> surface.writeVertices(buf) })
            check(raw.populateIndicesBuffer { buf -> surface.writeIdentityIndices(buf) })
            MeshResource.createWithRawMesh(raw, "water_surface")
        }
    }
}

/**
 * The Follow slider (0..1) as the held ball's spring stiffness, m/s² per metre it trails: 6 at 0, ~27 at the
 * default 0.5 (the speed before the slider, which the user wants as the default), 120 at 1.
 */
private fun followK(f: Float) = 6f * Math.pow(20.0, f.toDouble()).toFloat()

/** The water's own pull toward its anchor (WaterSim's default). */
private const val PULL = 26f

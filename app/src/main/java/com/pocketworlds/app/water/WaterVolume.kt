package com.pocketworlds.app.water

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.DrawOrderGroup
import com.pico.spatial.core.ecs.DrawOrderGroupComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelEntity
import android.util.Log
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.ecs.SortAsUIElementComponent
import com.pico.spatial.core.ecs.ObjectAudioComponent
import com.pico.spatial.core.ecs.audio.AudioChannelLayout
import com.pico.spatial.core.ecs.audio.AudioChannelLayoutType
import com.pico.spatial.core.ecs.audio.AudioFormat
import com.pico.spatial.core.ecs.audio.AudioStreamConfig
import com.pico.spatial.core.ecs.audio.AudioStreamPlayerController
import com.pico.spatial.core.ecs.audio.AmbisonicsType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.registerSystem
import com.pico.spatial.ui.foundation.dsl.unregisterSystem
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialPointerEvent
import androidx.compose.ui.input.pointer.PointerId
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.ui.foundation.content.SpatialViewAttachments
import com.pico.spatial.ui.foundation.content.AttachmentPanelBuilder
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.WindowContainerScope

/** The source runs 1300 particles on desktop and 900 on mobile headsets; the window and volume use the mobile count. */
private const val PARTICLES = 900

/** The water ball in its volumetric window; its controls stay on the 2D window. */
@Composable
fun WindowContainerScope.WaterVolume(volumeSize: Dp, modifier: Modifier = Modifier) {
    val converter = LocalPhysicalLengthConverter.current
    val half = remember { converter.dpToLength(volumeSize, LengthUnit.Meters) / 2f }
    // Dynamic world scale: the window grows with distance and the converter follows it; the contents are
    // scaled by the same factor so the box, its corner lines and the water stay with the frame
    val halfNow = converter.dpToLength(volumeSize, LengthUnit.Meters) / 2f
    // closed by the system (its close button): the ball goes back to the 2D window
    DisposableEffect(Unit) { onDispose { if (WaterLook.mode == WaterMode.VOLUME) WaterLook.mode = WaterMode.WINDOW } }
    WaterBall(
        half = half, floorFrac = 0.78f, brackets = true, modifier = modifier, liveScale = halfNow / half,
    )
}

/**
 * The one water ball inside a window or volume: a box of [half] metres around the origin holds it, the floor
 * sits [floorFrac] of the way down. Every system pointer (each hand's look-and-pinch, ray or direct pinch) holds
 * its own grab, so both hands can pull the water apart, like the web version and Full Space.
 */
@Composable
fun WaterBall(
    half: Float,
    floorFrac: Float,
    brackets: Boolean,
    modifier: Modifier = Modifier,
    zOffset: Float = 0f,
    particles: Int = PARTICLES,
    /** false on the 2D window: the system does not hit-test 3D content that stands out of a planar window, so
     *  any pinch on the ball's area grabs it instead of only one on the ball itself. */
    targetBall: Boolean = true,
    /** Shown size relative to the volume's ball (the simulation itself is unchanged). */
    scale: Float = 1f,
    /** The 2D window: the ball clings to the panel, which is its back wall. */
    onPanel: Boolean = false,
    /** Extra scale for the whole ball and box, following the window's dynamic world scale. */
    liveScale: Float = 1f,
    attachments: (AttachmentPanelBuilder.() -> Unit)? = null,
    place: (SpatialViewContent, SpatialViewAttachments) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val converter = LocalPhysicalLengthConverter.current
    val sim = remember { WaterSim(particles) }
    val surface = remember { WaterSurface(sim) }
    val worker = remember { WaterWorker(sim, surface) }
    val proxy = remember { arrayOfNulls<Entity>(1) }
    val bundle = remember { arrayOfNulls<AssetBundle>(1) }
    val sound = remember { WaterSound() }
    val stream = remember { arrayOfNulls<AudioStreamPlayerController>(1) }
    val owned = remember { ArrayList<Entity>() }
    // per pointer: which hand slot it holds, where the pointer started (px) and where the grab started (m)
    val slotOf = remember { HashMap<PointerId, Int>() }
    val startPx = remember { FloatArray(6) }
    val startAt = remember { FloatArray(6) }
    val lastX = remember { FloatArray(2) }

    DisposableEffect(Unit) {
        WaterControls.sound = sound
        WaterSystemRef.acquire()
        onDispose {
            WaterSystemRef.release()
            stream[0]?.takeIf { it.valid }?.stop()
            if (WaterControls.sound === sound) WaterControls.sound = null
            owned.forEach { if (it.valid) it.destroy() }
            worker.shutdown()
            bundle[0]?.close()
            synchronized(WaterControls.hands) { WaterControls.pinching.fill(false) }
        }
    }

    val density = LocalDensity.current
    val rootRef = remember { arrayOfNulls<Entity>(1) }
    val contentRef = remember { arrayOfNulls<SpatialViewContent>(1) }
    val liveRef = remember { floatArrayOf(1f) }
    // the whole ball follows liveScale; grab movement is divided by it so the water stays under the hand
    SideEffect {
        if (liveRef[0] != liveScale) {
            Log.i(TAG, "ball: window scale ${liveRef[0]} -> $liveScale")
            liveRef[0] = liveScale
            val k = scale * liveScale
            rootRef[0]?.components?.get(TransformComponent::class.java)?.setScaleVector(Vector3(k, k, k))
        }
    }
    // Dynamic world scale: the volume grows and shrinks with distance, which shows in where its corner is in
    // metres (the converter value read at composition never changed). Follow it a few times a second.
    if (!onPanel) LaunchedEffect(Unit) {
        var base = 0f
        while (true) {
            kotlinx.coroutines.delay(250)
            val content = contentRef[0] ?: continue
            val cx = try { kotlin.math.abs(content.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace).x) } catch (e: Exception) { continue }
            if (cx <= 0f) continue
            if (base == 0f) { base = cx / liveRef[0]; continue }
            val live = cx / base
            if (kotlin.math.abs(live - liveRef[0]) > 0.005f) {
                Log.i(TAG, "ball: window scale ${liveRef[0]} -> $live (corner ${cx} m)")
                liveRef[0] = live
                val k = scale * live
                rootRef[0]?.components?.get(TransformComponent::class.java)?.setScaleVector(Vector3(k, k, k))
            }
        }
    }
    // On the 2D window the panel's depth is measured when the view is first built. Coming back from the volume the
    // view can be built before it has a size, which measures the panel at the view's centre (0, 0, 0): the ball
    // then sat out in front of the panel with its front wall behind its back wall and stuck there. Measure again
    // once the view has its size and put the ball back on the panel.
    if (onPanel) LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(100)
            val content = contentRef[0] ?: continue
            val root = rootRef[0] ?: continue
            if (!sim.frontZ.isNaN() && sim.frontZ > 0f) break
            val back = try { content.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace) } catch (e: Exception) { continue }
            if (back.z > -0.01f) continue
            val k = scale * liveRef[0]
            sim.frontZ = minOf(2 * sim.wall, -2 * back.z / k - WALL_INSET)
            root.components[TransformComponent::class.java]?.setPosition(Vector3(0f, 0f, back.z + zOffset))
            WaterControls.reset = true   // settle again on the panel, on the simulation's own thread
            Log.i(TAG, "ball: panel measured late, back=$back front=${sim.frontZ}")
            break
        }
    }
    // the ball's own units: the window shows the same water smaller by scaling its root, so it behaves the same
    val sh = half / scale
    val toSim = { px: Float -> converter.dpToLength(with(density) { px.toDp() }, LengthUnit.Meters) / (scale * liveRef[0]) }
    // the panel box's size in pixels (the ball sits at its centre), and the last panel pointer's type (for the log)
    val boxPx = remember { FloatArray(2) }
    var lastType = ""
    // one pointer (a hand) pressed or moved at (px, py, pz) in view pixels
    val onPointer = { id: PointerId, pressed: Boolean, px: Float, py: Float, pz: Float, kind: String ->
        val slot = slotOf[id]
        if (!pressed) {
            if (slot != null) {
                slotOf.remove(id)
                synchronized(WaterControls.hands) { WaterControls.pinching[slot] = false }
            }
        } else {
            var h = slot
            if (h == null) {
                h = if (0 !in slotOf.values) 0 else if (1 !in slotOf.values) 1 else -1
                if (h >= 0) {
                    val other = 1 - h
                    val c = WaterControls
                    // alone: the face toward you; the second hand: the side it is on
                    val side = if (other in slotOf.values) (if (px > lastX[other]) 0.07f else -0.07f) else 0f
                    startPx[h * 3] = px; startPx[h * 3 + 1] = py; startPx[h * 3 + 2] = pz
                    startAt[h * 3] = c.cx + side; startAt[h * 3 + 1] = c.cy; startAt[h * 3 + 2] = c.cz + 0.08f
                    // a touch with the hand itself (poke, direct pinch): hold the water where the finger is, not at
                    // its centre; a look-and-pinch from afar still takes the side facing you
                    val content = contentRef[0]
                    val root = rootRef[0]?.components?.get(TransformComponent::class.java)
                    if (kind == "panel" && boxPx[0] > 0f) {
                        // the 2D window: a finger on the panel or a look-and-pinch lands on the panel at the spot
                        // in front of the water you touched or looked at; take hold of the water there (its xy),
                        // on its front, instead of always at its centre (touching the edge dragged the whole ball)
                        val lim = sh - WALL_INSET
                        startAt[h * 3] = toSim(px - boxPx[0] / 2).coerceIn(-lim, lim)
                        startAt[h * 3 + 1] = (-toSim(py - boxPx[1] / 2)).coerceIn(-lim, lim)
                        startAt[h * 3 + 2] = c.cz + 0.06f
                        Log.i(TAG, "ball touch: panel at=(${startAt[h * 3]}, ${startAt[h * 3 + 1]}) water=(${c.cx}, ${c.cy}, ${c.cz}) type=$lastType")
                    } else if (content != null && root != null) {
                        // every pointer (poke, direct pinch, look-and-pinch, ray): take hold where the event landed.
                        // It lands on the grab sphere, a little outside the water, so it is drawn in to the water's
                        // surface along the line to its middle
                        try {
                            val w = content.convertPosition(Vector3(px, py, pz), ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace)
                            val k = scale * liveRef[0]; val rp = root.position
                            startAt[h * 3] = (w.x - rp.x) / k; startAt[h * 3 + 1] = (w.y - rp.y) / k; startAt[h * 3 + 2] = (w.z - rp.z) / k
                            reachIn(startAt, h * 3, c.cx, c.cy, c.cz)
                            Log.i(TAG, "ball touch: kind=$kind at=(${startAt[h * 3]}, ${startAt[h * 3 + 1]}, ${startAt[h * 3 + 2]}) water=(${c.cx}, ${c.cy}, ${c.cz})")
                        } catch (e: Exception) { Log.w(TAG, "ball touch: convert failed", e) }
                    }
                    slotOf[id] = h
                    Log.i(TAG, "ball grab: kind=$kind slot=$h pos=($px, $py, $pz)")
                }
            }
            if (h != null && h >= 0) {
                lastX[h] = px
                val lim = sh - WALL_INSET
                val zLo = if (onPanel) 0.04f else -lim
                val x = (startAt[h * 3] + toSim(px - startPx[h * 3])).coerceIn(-lim, lim)
                val y = (startAt[h * 3 + 1] - toSim(py - startPx[h * 3 + 1])).coerceIn(-lim, lim)
                // the front wall can sit behind zLo in the flat 2D window: an empty range crashed the app
                val zHi = maxOf(zLo, if (onPanel && !sim.frontZ.isNaN()) sim.frontZ else lim)
                val z = (startAt[h * 3 + 2] + toSim(pz - startPx[h * 3 + 2])).coerceIn(zLo, zHi)
                synchronized(WaterControls.hands) {
                    WaterControls.pinchAt[h * 3] = x; WaterControls.pinchAt[h * 3 + 1] = y; WaterControls.pinchAt[h * 3 + 2] = z
                    WaterControls.pinching[h] = true
                }
            }
        }
    }

    // On the 2D window a look-and-pinch arrives as an ordinary pointer on the panel (the system does not hit
    // 3D content that stands out of a planar window), so read those; elsewhere the spatial pointers.
    val boxInput = if (targetBall) Modifier else Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                boxPx[0] = size.width.toFloat(); boxPx[1] = size.height.toFloat()
                for (ch in ev.changes) { lastType = ch.type.toString(); onPointer(ch.id, ch.pressed, ch.position.x, ch.position.y, 0f, "panel") }
            }
        }
    }
    Box(modifier = modifier.then(boxInput)) {
        SpatialView(
            modifier = Modifier.pointerInput(Unit) {
                detectSpatialPointerEvent(context, proxy[0]?.let { TargetEntity.hit(it) }) { infos ->
                    for (info in infos) {
                        val p3 = info.position3D
                        onPointer(info.pointerId, info.pressed, p3.x, p3.y, p3.z, info.kind.toString())
                    }
                    true
                }
            },
            attachments = attachments ?: {},
            initial = { content, atts ->
                sim.floorY = -sh * floorFrac
                // walls well inside the box, so the surface (which reaches a few cm past the particles) is never clipped
                sim.wall = sh - WALL_INSET
                if (onPanel) {
                    // a drop on a pane of glass: the panel is the back wall, the water is held a little closer
                    // than its own radius so it flattens against the panel instead of floating out in front
                    sim.backZ = 0f
                    sim.anchor[2] = 0.05f
                    sim.resetAt[2] = 0.12f                    // starts just off the glass and settles onto it
                }
                sim.reset(sim.resetAt[0], sim.resetAt[1], sim.resetAt[2])
                surface.capture()
                surface.update()
                val mesh = if (onPanel) createWaterMesh(surface, sh, Vector3(0f, 0f, sh)) else createWaterMesh(surface, sh)
                val mat = loadWaterMaterial(bundle)
                applyWaterLook(mat)
                // everything sits under one root, so the window version can float the ball in front of its panel
                val root = Entity().apply {
                    components[TransformComponent::class.java]?.apply {
                        val k = scale * liveRef[0]
                        // a SpatialView's origin is the centre of its box, which has depth: on the 2D window the
                        // panel is the box's back face, so measure where that is and put the ball on it
                        val z = if (onPanel) {
                            val back = content.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace)
                            Log.i(TAG, "ball: view back corner=$back, panel z=${back.z}")
                            // a cube standing on the panel, as deep as it is wide and tall, but never past the
                            // window's own front face (the view's box is 2|back.z| deep)
                            sim.frontZ = minOf(2 * sim.wall, -2 * back.z / k - WALL_INSET)
                            Log.i(TAG, "ball: cube wall=${sim.wall} front=${sim.frontZ}")
                            back.z + zOffset
                        } else zOffset
                        setPosition(Vector3(0f, 0f, z)); setScaleVector(Vector3(k, k, k))
                    }
                }
                rootRef[0] = root
                contentRef[0] = content
                content.addEntity(root); owned.add(root)
                val grabTarget = Entity().apply {
                    components.set(InteractableComponent())
                    components.set(CollisionComponent(listOf(ShapeResource.createSphere(0.16f)), PhysicsMaterialResource()))
                }
                val emitter = Entity().apply { components.set(ObjectAudioComponent(volume = 1f, reverbVolume = 0.3f)) }
                root.addChild(emitter)
                try {
                    val cfg = AudioStreamConfig(
                        AudioChannelLayoutType.STANDARD, "", AudioChannelLayout.OUTPUT_LAYOUT_MONO, AmbisonicsType.NONE,
                        AudioFormat(AudioFormat.AudioChannelDataType.INT16, 48000),
                    )
                    stream[0] = emitter.playAudioStream(cfg, sound).also { Log.i(TAG, "ball: audio valid=${it.valid} playing=${it.isPlaying()}") }
                } catch (e: Exception) {
                    Log.w(TAG, "ball: audio stream failed", e)
                }
                // the corner lines mark where the water really stops: its walls and its floor, not the window's box
                if (brackets) addCornerBrackets(sim.wall, sim.floorY) { root.addChild(it) }
                val model = ModelEntity(mesh, mat).apply {
                    components.set(WaterComponent(worker, mesh, grabTarget, emitter, mat))
                    // on the 2D window the ball touches the panel; sorted as a separate transparent object it lost
                    // to the panel from some angles and vanished, so sort it with the window's UI instead
                    if (onPanel) components.set(SortAsUIElementComponent(sortBias()).also { Log.i(TAG, "ball: sort as UI, bias=${it.distanceBias}") })
                }
                proxy[0] = grabTarget
                root.addChild(model)
                // glow shell and motes next to the water, and the egg's yolk inside it; sorted with it on the 2D window
                val wc = model.components[WaterComponent::class.java]
                // in the volume nothing ordered the white, the glow and the yolk, which share a centre, so the
                // yolk flickered in and out of the white: one draw order group, water first, glow, yolk last
                val group = if (onPanel) null else DrawOrderGroup.create().also { model.components.set(DrawOrderGroupComponent(it, 0)) }
                val addFx: (Entity) -> Unit = { e ->
                    if (onPanel) e.components.set(SortAsUIElementComponent(sortBias()))
                    if (group != null) e.components.set(DrawOrderGroupComponent(group, 1))
                    root.addChild(e)
                }
                if (wc != null) {
                    addYolk(wc, worker, sim, sh, if (onPanel) Vector3(0f, 0f, sh) else Vector3.ZERO, addFx)
                    wc.glow = WaterGlow(sim, mesh, 0.0016f, add = addFx)
                }
                root.addChild(grabTarget)
                place(content, atts)
            },
        )
    }
}

/**
 * Shows where the volume clips the water: a short bracket of three thin lines at each of the box's eight corners,
 * faint and unlit so it reads as a frame, not an object.
 */
private fun addCornerBrackets(half: Float, floorY: Float, add: (Entity) -> Unit) {
    try {
        val len = half * 0.22f
        val t = 0.0025f
        val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
            setBaseColor(Color4(0.85f, 0.95f, 1f, 1f))
            setOpacity(0.45f)
            setDepthWrite(false)
        }
        val bars = listOf(
            MeshResource.createBox(Vector3(len, t, t), 0f),
            MeshResource.createBox(Vector3(t, len, t), 0f),
            MeshResource.createBox(Vector3(t, t, len), 0f),
        )
        val e = half - t / 2
        for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) for (sz in intArrayOf(-1, 1)) {
            val cx = sx * e; val cy = if (sy < 0) floorY + t / 2 else e; val cz = sz * e
            val at = listOf(
                Vector3(cx - sx * len / 2, cy, cz),
                Vector3(cx, cy - sy * len / 2, cz),
                Vector3(cx, cy, cz - sz * len / 2),
            )
            for (k in 0..2) add(ModelEntity(bars[k], mat).apply {
                components[TransformComponent::class.java]?.setPosition(at[k])
            })
        }
    } catch (e: Exception) {
        Log.w(TAG, "corner brackets failed", e)
    }
}

private const val VOLUME_CONTROLS = "volume_controls"
/** How far inside the visible box the walls stand: the surface reaches about this far past the particles. */
private const val WALL_INSET = 0.06f
private const val TAG = "PocketWorlds"
private const val MATERIAL_BUNDLE = "PocketWorldsMaterials.bundle"
private const val WATER_MATERIAL = "Scenes/Hi/Root/water_ball/DefaultMaterial"

/**
 * The Spatial Editor ShaderGraph water (fresnel opacity + rim glow) when the bundle loads,
 * otherwise the plain PBR approximation.
 */
internal fun loadWaterMaterial(holder: Array<AssetBundle?>): Material {
    try {
        val b = AssetBundle.load(MATERIAL_BUNDLE)
        holder[0] = b
        // Paths in the bundle index are "Scenes/<scene>/<prim path>".
        val sg = ShaderGraphMaterial.loadFromAssetBundle(b, WATER_MATERIAL)
        // Draw only the outside: with both sides on, the transparent ball showed its back and inner folds
        // ("crumpled plastic bag"). The mesh winding is made outward-facing in WaterSurface.put().
        sg.setCullingMode(cullFromProp())
        Log.i(TAG, "water material: ShaderGraph, params=${sg.getParameterNames().joinToString()}")
        return sg
    } catch (e: Exception) {
        Log.w(TAG, "water material: ShaderGraph load failed, using PBR", e)
    }
    return PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
        setBaseColor(Color4(0.66f, 0.88f, 1.0f, 1f))
        setRoughness(0.04f)
        setMetallic(0f)
        setOpacity(0.3f)
        setDepthWrite(false)
        setCullingMode(MaterialCullingMode.BACK)
    }
}


/**
 * The Spatial Editor ShaderGraph made of one Occlusion Surface node: draws nothing, but writes depth, so real
 * surfaces carrying it hide virtual things behind them. Loaded once; null if the bundle does not have it.
 */
internal fun roomOccluder(): Material? {
    // a material loaded while one Stage was open was released when it closed: the next Full Space got a dead
    // material and every mesh piece failed (no mesh, no occlusion). Global, and reloaded if it ever goes invalid.
    occluderMat?.let { if (it.valid) return it; Log.w(TAG, "occluder material: released, reloading"); occluderMat = null; occluderTried = false }
    if (occluderTried) return null
    occluderTried = true
    try {
        val b = AssetBundle.load(MATERIAL_BUNDLE)
        for (path in OCCLUDER_PATHS) {
            try {
                occluderMat = ShaderGraphMaterial.loadFromAssetBundle(b, path).also { it.toGlobal() }
                Log.i(TAG, "occluder material: $path")
                break
            } catch (e: Exception) { Log.w(TAG, "occluder material: not at $path") }
        }
    } catch (e: Exception) { Log.w(TAG, "occluder material: bundle failed", e) }
    return occluderMat
}
private var occluderTried = false
private var occluderMat: Material? = null
private val OCCLUDER_PATHS = listOf("Scenes/Hi/Root/RoomOccluder", "Scenes/Hi/Root/sticky_blob/RoomOccluder")

/** How much nearer the water on the window sorts than its distance (none). */
private fun sortBias(): Float = 0f

/** The water's faces drawn: the front ones. */
private fun cullFromProp(): MaterialCullingMode = MaterialCullingMode.BACK

/** How far (m, water units) from the water's middle a grab may take hold. */
internal const val GRAB_REACH = 0.09f   // the web version's smallest grab sphere: about the water's surface

/** Draws the point at [at]+[i] in to at most [GRAB_REACH] from (cx, cy, cz), along the line to it. */
internal fun reachIn(at: FloatArray, i: Int, cx: Float, cy: Float, cz: Float) {
    val dx = at[i] - cx; val dy = at[i + 1] - cy; val dz = at[i + 2] - cz
    val d = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    if (d <= GRAB_REACH) return
    val k = GRAB_REACH / d
    at[i] = cx + dx * k; at[i + 1] = cy + dy * k; at[i + 2] = cz + dz * k
}

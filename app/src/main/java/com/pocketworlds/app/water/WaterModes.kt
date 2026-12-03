package com.pocketworlds.app.water

import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Color3
import com.pico.spatial.core.math.Color4
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.OpenStageResult
import com.pico.spatial.ui.platform.containers.StageStyle
import com.pocketworlds.app.WATER_STAGE_ID
import com.pocketworlds.app.WATER_WINDOW_ID
import kotlinx.coroutines.launch

/** Where the one water ball is: on the 2D window, in its volume, or in Full Space. There is never more than one. */
enum class WaterMode { WINDOW, VOLUME, STAGE }

/**
 * The panel's settings, shared by every place the ball can be (Compose state, so each window's buttons agree).
 * Setters write through to [WaterControls], which the simulation thread reads.
 */
object WaterLook {
    var mode by mutableStateOf(WaterMode.WINDOW)
    var gravity by mutableStateOf(false)
        private set
    var sound by mutableStateOf(true)
        private set
    /** The sparkles in the water (the switch says 粒子 Particles). On by default. */
    var glow by mutableStateOf(true)
    /**
     * Full Space, what of the room to draw: the scanned mesh (网格, lines coloured by label), the detected planes
     * (平面, a filled surface and lines) and the label tags (标签) of whichever of the two is shown. The hand joints
     * the water collides with show with either.
     */
    var showMesh by mutableStateOf(false)
        private set
    var showPlanes by mutableStateOf(false)
        private set
    var showLabels by mutableStateOf(true)
        private set
    /** Full Space: real surfaces (the scanned mesh) hide the water behind them. On by default. */
    var occlude by mutableStateOf(true)
        private set
    /** Any of the room drawn (the room's refreshes speed up and the hand joints show). */
    val showRoom get() = showMesh || showPlanes
    /** The web version's sliders, 0..1. */
    var tension by mutableStateOf(1f)   // fixed at the strongest: no slider
        private set
    var clear by mutableStateOf(0.5f)
        private set
    /** How fast held water follows the hand, 0..1 (the default [FOLLOW_LOOSE]); it always follows and catches up. */
    var follow by mutableStateOf(FOLLOW_LOOSE)
        private set
    var color by mutableStateOf(0)
        private set
    /** Bumped on every look change; the water system re-applies the material when it differs. */
    @Volatile var version = 0
    /** The egg look: a yolk inside the water. */
    val egg get() = color == EGG

    fun useGravity(on: Boolean) { gravity = on; WaterControls.gravity = on }
    fun useSound(on: Boolean) { sound = on; WaterControls.soundOn = on }
    fun useGlow(on: Boolean) { glow = on; version++ }
    fun useShowMesh(on: Boolean) { showMesh = on }
    fun useShowPlanes(on: Boolean) { showPlanes = on }
    fun useShowLabels(on: Boolean) { showLabels = on }
    fun useOcclude(on: Boolean) { occlude = on }
    fun changeTension(v: Float) { tension = v; WaterControls.tension = 0.15f + 0.8f * v }   // the web mapping
    fun changeClear(v: Float) { clear = v; version++ }
    fun changeFollow(v: Float) { follow = v; WaterControls.follow = v }
    fun pickColor(i: Int) { color = i; version++ }
    fun reform() { useGravity(false); WaterControls.reform = true }
    fun reset() { useGravity(false); WaterControls.reset = true }
    fun splash() { WaterControls.splash = true }

    init { changeTension(tension) }
}

/** Water tints from the web version: (swatch, rim glow). */
val WATER_COLORS = listOf(
    0xa8e2ff to 0x4d9ed9,
    0xb48cff to 0x7440d8,                        // purple (was the second blue)
    0x9dffc4 to 0x3fc77d,                        // the one green, the light one
    0xff3b3b to 0xc81414,                        // red (was rose pink)
    0xffc06b to 0xd98a1f,
    0x34373c to 0x9aa3ad,                        // dark grey, with a light rim so its shape still reads
    // the egg: a white that is clear when transparent and turns white as it gets opaque, a yolk inside
    0xfffaf0 to 0xffb732,
)
/** Index of the egg look in [WATER_COLORS]. */
const val EGG = 6

private fun rgb(c: Int) = floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)

/** The ShaderGraph's own defaults, read once, so the sliders scale them instead of guessing absolute values. */
private val base = HashMap<String, Float>()

internal fun applyWaterLook(mat: Material) {
    val (col, glowCol) = WATER_COLORS[WaterLook.color]
    val c = rgb(col)
    // transparency slider: 0 = solid, 0.5 = the ShaderGraph's own look, 1 = almost invisible
    val t = WaterLook.clear
    fun lerp3(at0: Float, mid: Float, at1: Float) = if (t < 0.5f) at0 + (mid - at0) * t * 2 else mid + (at1 - mid) * (t - 0.5f) * 2
    try {
        when (mat) {
            is ShaderGraphMaterial -> {
                for (k in listOf("centerOpacity", "edgeOpacity", "rimStrength")) if (k !in base) {
                    base[k] = try { mat.getParameter(k, java.lang.Float::class.java)?.toFloat() ?: 0.5f } catch (e: Exception) { 0.5f }
                }
                try { mat.setParameter("waterColor", Color3(c[0], c[1], c[2])) }
                catch (e: Exception) { mat.setParameter("waterColor", Color4(c[0], c[1], c[2], 1f)) }
                // the egg keeps a little see-through even fully opaque, so the yolk still shows as a warm shadow
                mat.setParameter("centerOpacity", lerp3(if (WaterLook.egg) 0.82f else 1f, base["centerOpacity"]!!, 0.02f))
                mat.setParameter("edgeOpacity", lerp3(1f, base["edgeOpacity"]!!, 0.3f))
                mat.setParameter("rimStrength", base["rimStrength"]!!)
            }
            is PhysicallyBasedMaterial -> {
                mat.setBaseColor(Color4(c[0], c[1], c[2], 1f))
                mat.setOpacity(lerp3(1f, 0.3f, 0.05f))
            }
        }
        Log.i("PocketWorlds", "look: color=${WaterLook.color} clear=${WaterLook.clear} glow=${WaterLook.glow} base=$base glowCol=$glowCol")
    } catch (e: Exception) {
        Log.w("PocketWorlds", "look: apply failed", e)
    }
}

/** Moves the one ball between the window, the volume and Full Space. */
class WaterNav(val toWindow: () -> Unit, val toVolume: () -> Unit, val toFullSpace: () -> Boolean)

private val FULL_SPACE_PERMISSIONS = listOf("com.picovr.permission.HAND_TRACKING", "com.picovr.permission.SPATIAL_DATA")

@Composable
fun rememberWaterNav(): WaterNav {
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(navigator, context) {
        val closeCurrent = {
            when (WaterLook.mode) {
                WaterMode.VOLUME -> navigator.closeWindowContainer(WATER_WINDOW_ID, WATER_WINDOW_ID)
                WaterMode.STAGE -> { MainWindow.restore(); scope.launch { navigator.closeStage() }; Unit }
                WaterMode.WINDOW -> Unit
            }
        }
        WaterNav(
            toWindow = { val was = WaterLook.mode; WaterLook.mode = WaterMode.WINDOW; if (was != WaterMode.WINDOW) {
                when (was) {
                    WaterMode.VOLUME -> navigator.closeWindowContainer(WATER_WINDOW_ID, WATER_WINDOW_ID)
                    WaterMode.STAGE -> { MainWindow.restore(); scope.launch { navigator.closeStage() } }
                    else -> Unit
                }
            } },
            toVolume = {
                if (WaterLook.mode != WaterMode.VOLUME) {
                    closeCurrent()
                    WaterLook.mode = WaterMode.VOLUME
                    navigator.openWindowContainer(WATER_WINDOW_ID, WATER_WINDOW_ID, null)
                }
            },
            toFullSpace = {
                val missing = FULL_SPACE_PERMISSIONS.filter {
                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isNotEmpty()) {
                    // hand tracking and plane detection are runtime permissions: ask, and the user taps again
                    context.findActivity()?.requestPermissions(missing.toTypedArray(), 7)
                    false
                } else {
                    if (WaterLook.mode == WaterMode.VOLUME) navigator.closeWindowContainer(WATER_WINDOW_ID, WATER_WINDOW_ID)
                    if (WaterLook.mode != WaterMode.STAGE) {
                        WaterLook.mode = WaterMode.STAGE
                        scope.launch {
                            val r = navigator.openStage(WATER_STAGE_ID, StageStyle.Mixed)
                            Log.i("PocketWorlds", "openStage: $r")
                            if (r !is OpenStageResult.Allowed) WaterLook.mode = WaterMode.WINDOW
                        }
                    }
                    true
                }
            },
        )
    }
}

/**
 * The main window's navigator, kept so Full Space can minimize it on entry and bring it back on the way out
 * (both only work while a Stage is open).
 */
object MainWindow {
    @Volatile var nav: com.pico.spatial.ui.platform.containers.SpatialNavigator? = null
    @Volatile var minimized = false
    fun minimize() {
        val ok = try { nav?.minimizeWindowContainer() } catch (e: Exception) { Log.w("PocketWorlds", "main: minimize failed", e); null }
        minimized = ok == true
        Log.i("PocketWorlds", "main: minimize $ok")
    }
    fun restore() {
        if (!minimized) return
        val ok = try { nav?.restoreWindowContainer() } catch (e: Exception) { Log.w("PocketWorlds", "main: restore failed", e); null }
        minimized = false
        Log.i("PocketWorlds", "main: restore $ok")
    }
}

/**
 * The main window is the app: closing it (its activity finishing) also closes the volume or leaves Full Space,
 * so nothing of the app is left behind. Call once from the main window's content.
 */
@Composable
fun CloseWithMainWindow() {
    val navigator = LocalSpatialNavigator.current
    val context = LocalContext.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        MainWindow.nav = navigator
        onDispose {
            if (MainWindow.nav === navigator) MainWindow.nav = null
            val act = context.findActivity()
            Log.i("PocketWorlds", "home: closed finishing=${act?.isFinishing} mode=${WaterLook.mode}")
            if (act?.isFinishing != true) return@onDispose
            when (WaterLook.mode) {
                WaterMode.VOLUME -> navigator.closeWindowContainer(WATER_WINDOW_ID, WATER_WINDOW_ID)
                // this window's own scope is already cancelled: leave Full Space from one that outlives it
                WaterMode.STAGE -> kotlinx.coroutines.MainScope().launch {
                    try { navigator.closeStage() } catch (e: Exception) { Log.w("PocketWorlds", "home: closeStage failed", e) }
                }
                WaterMode.WINDOW -> Unit
            }
            WaterLook.mode = WaterMode.WINDOW
        }
    }
}

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The Follow slider's default: the follow speed from before the slider. */
const val FOLLOW_LOOSE = 0.5f

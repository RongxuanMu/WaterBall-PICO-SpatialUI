package com.pocketworlds.app.content

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.pico.spatial.ui.design.PicoTheme.colorScheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import android.util.Log
import android.content.pm.PackageManager
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.pocketworlds.app.water.WaterControls
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pocketworlds.app.water.WATER_COLORS
import com.pocketworlds.app.water.EGG
import com.pocketworlds.app.water.WaterBall
import com.pocketworlds.app.water.WaterLook
import com.pocketworlds.app.water.WaterMode
import com.pocketworlds.app.water.rememberWaterNav

/**
 * The 2D window: the ball sits on it to begin with, and its panel is always here. The mode buttons move the one
 * ball into its volume or into Full Space; closing either brings it back.
 */
@Composable
fun HomePage(modifier: Modifier = Modifier, inStage: Boolean = false) {
    val nav = rememberWaterNav()
    // the Full Space copy of the controls is not the main window: closing it must not close the app
    if (!inStage) com.pocketworlds.app.water.CloseWithMainWindow()
    val converter = LocalPhysicalLengthConverter.current
    val ballHalf = remember { converter.dpToLength(BALL_BOX, LengthUnit.Meters) / 2f }
    var askedPermission by remember { mutableStateOf(false) }
    val z = remember { panelZ() }
    var stats by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            stats = "每帧 frame %.1f ms · 峰值 peak %.1f · 顶点 verts %d".format(
                WaterControls.stepMs, WaterControls.peakMs, WaterControls.vertCount)
            delay(500)
        }
    }
    val mode = WaterLook.mode
    Row(
        modifier = modifier.fillMaxSize().padding(horizontal = if (inStage) 29.dp else 35.dp, vertical = 29.dp),
        horizontalArrangement = Arrangement.spacedBy(29.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // left: a narrow column of controls; right: the ball, which gets most of the window
        Column(modifier = Modifier.width(LEFT).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(text = "水球", fontSize = 25.sp, fontWeight = FontWeight(700), color = colorScheme.labelPrimaryLight)
                Text(text = "Water Ball", fontSize = 14.sp, fontWeight = FontWeight(600), color = colorScheme.labelPrimaryLight.copy(alpha = 0.75f))
                Spacer(Modifier.height(3.dp))
                Bi("一团漂浮的水：抓、拉、扔、戳", "A floating blob of water: grab, pull, throw, poke", 11.sp, 0.6f)
            }
            Section("位置", "Where") {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    ModeButton("窗口", "Window", mode == WaterMode.WINDOW, Modifier.weight(1f)) { nav.toWindow() }
                    ModeButton("体积", "Volume", mode == WaterMode.VOLUME, Modifier.weight(1f)) { nav.toVolume() }
                    ModeButton("全空间", "Full Space", mode == WaterMode.STAGE, Modifier.weight(1f)) { askedPermission = !nav.toFullSpace() }
                }
                if (askedPermission) Bi("允许手部追踪和空间数据后，再点一次「全空间」", "Allow hand tracking and spatial data, then tap Full Space again", 10.sp, 0.9f)
            }
            Section("动作", "Actions") {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    BiButton("聚拢", "Reform", Modifier.weight(1f)) { WaterLook.reform() }
                    if (WaterLook.gravity) BiButton("失重", "Zero-g", Modifier.weight(1f)) { WaterLook.useGravity(false) }
                    else BiButton("重力", "Gravity", Modifier.weight(1f)) { WaterLook.useGravity(true) }
                    BiButton("溅起", "Splash", Modifier.weight(1f)) { WaterLook.splash() }
                    BiButton("重置", "Reset", Modifier.weight(1f)) { WaterLook.reset() }
                }
            }
            Section("外观", "Look") {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    WATER_COLORS.forEachIndexed { i, (c, _) ->
                        val picked = i == WaterLook.color
                        Box(
                            modifier = Modifier.size(29.dp).clip(CircleShape)
                                .then(if (picked) Modifier.border(2.dp, colorScheme.labelPrimaryLight, CircleShape) else Modifier)
                                .clickable { WaterLook.pickColor(i) }.padding(3.dp),
                        ) {
                            Box(Modifier.fillMaxSize().clip(CircleShape).background(Color(0xFF000000 or c.toLong())), contentAlignment = Alignment.Center) {
                                if (i == EGG) Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFFA814)))   // the yolk
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Toggle("粒子", "Particles", WaterLook.glow) { WaterLook.useGlow(it) }
                }
                SliderRow("透明度", "Transparency", WaterLook.clear) { WaterLook.changeClear(it) }
            }
            Section("水", "Water", trailing = { Toggle("声音", "Sound", WaterLook.sound) { WaterLook.useSound(it) } }) {
                // surface tension is fixed at its strongest (the user's choice): only Follow is adjustable
                SliderRow("跟随", "Follow", WaterLook.follow) { WaterLook.changeFollow(it) }
            }
            // Full Space: what of the room to see. The headset gives two kinds of room data, each with its own labels:
            // the scanned mesh (every surface, coarse) and the detected planes (flat surfaces, clean outlines)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Column(modifier = Modifier.width(44.dp)) {
                    Text(text = "环境", fontSize = 12.sp, fontWeight = FontWeight(600), color = colorScheme.labelPrimaryLight.copy(alpha = 0.6f))
                    Text(text = "Room", fontSize = 10.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.45f))
                }
                RoomButton("网格", "Mesh", WaterLook.showMesh, Modifier.weight(1f)) { WaterLook.useShowMesh(!WaterLook.showMesh) }
                RoomButton("平面", "Planes", WaterLook.showPlanes, Modifier.weight(1f)) { WaterLook.useShowPlanes(!WaterLook.showPlanes) }
                RoomButton("标签", "Labels", WaterLook.showLabels, Modifier.weight(1f)) { WaterLook.useShowLabels(!WaterLook.showLabels) }
                RoomButton("遮挡", "Occlude", WaterLook.occlude, Modifier.weight(1f)) { WaterLook.useOcclude(!WaterLook.occlude) }
            }
        }
        if (!inStage) Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Box(modifier = Modifier.size(BALL_BOX), contentAlignment = Alignment.Center) {
                when (mode) {
                    WaterMode.WINDOW -> WaterBall(half = ballHalf, floorFrac = 0.78f, brackets = false, modifier = Modifier.fillMaxSize(), zOffset = z, particles = 450, targetBall = false, scale = BALL_SCALE, onPanel = true)
                    WaterMode.VOLUME -> Bi("水球在体积窗口里\n点「窗口」或关掉体积窗口，它会回到这里", "The ball is in its volume.\nTap Window or close the volume to bring it back.", 13.sp, 0.6f, center = true)
                    WaterMode.STAGE -> Bi("水球在全空间里\n点「窗口」，它会回到这里", "The ball is in Full Space.\nTap Window to bring it back.", 13.sp, 0.6f, center = true)
                }
            }
            Bi("看着水球捏合拉动 · 松手时还在动就会甩出去", "Look at the ball and pinch to pull · let go while moving to throw", 10.sp, 0.55f, center = true)
            Text(text = stats, fontSize = 10.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.4f))
        }
    }
}

/** Chinese above, English beneath: every text on the panel reads in both. */
@Composable
private fun Bi(zh: String, en: String, size: androidx.compose.ui.unit.TextUnit, alpha: Float, center: Boolean = false) {
    val align = if (center) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start
    Column(horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = zh, fontSize = size, textAlign = align, color = colorScheme.labelPrimaryLight.copy(alpha = alpha))
        Text(text = en, fontSize = size * 0.85f, textAlign = align, color = colorScheme.labelPrimaryLight.copy(alpha = alpha * 0.8f))
    }
}

/** A titled group of controls, its title in both languages on one line. */
@Composable
private fun Section(zh: String, en: String, trailing: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text = zh, fontSize = 12.sp, fontWeight = FontWeight(600), color = colorScheme.labelPrimaryLight.copy(alpha = 0.6f))
            Spacer(Modifier.width(4.dp))
            Text(text = en, fontSize = 10.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.45f))
            if (trailing != null) { Spacer(Modifier.weight(1f)); trailing() }
        }
        content()
    }
}

/** The left column's width: the ball takes the rest of the window. */
private val LEFT = 340.dp
/** The controls alone, as a panel inside Full Space: the left column and its padding. */
val STAGE_PANEL_W = LEFT + 58.dp
val STAGE_PANEL_H = 564.dp
private val BALL_BOX = 462.dp
/** The water a little larger than in the volume (it is the window's centrepiece), its back resting on the panel. */
/** The ball shrinks with its box: 1.125 suited the 640 dp box it was tuned in. */
private val BALL_SCALE = 1.125f * BALL_BOX.value / 640f

/** Extra distance (m) between the panel surface and the ball's glass plane. */
private fun panelZ(): Float = 0.002f


@Composable
private fun ModeButton(zh: String, en: String, current: Boolean, modifier: Modifier, onClick: () -> Unit) =
    BiButton(if (current) "● $zh" else zh, en, modifier, selected = current, onClick = onClick)

/** The four Room switches share one narrow row: no "●" (the selected fill shows it) and tight padding, so neither
 *  label wraps. */
@Composable
private fun RoomButton(zh: String, en: String, current: Boolean, modifier: Modifier, onClick: () -> Unit) =
    BiButton(zh, en, modifier, selected = current, compact = true, onClick = onClick)

/**
 * A light button with its Chinese label above the English one: the SDK's secondary-button fill (Vibrant
 * Neutral) with darkest text; the current mode takes the selected-state fill.
 */
@Composable
private fun BiButton(zh: String, en: String, modifier: Modifier, selected: Boolean = false, compact: Boolean = false, onClick: () -> Unit) {
    val text = Color.Vibrant.withVibrant(Vibrant.Darkest)
    val colors = ButtonDefaults.buttonColors(
        containerColor = Color.Vibrant.withVibrant(if (selected) Vibrant.SemiLight else Vibrant.Neutral),
        contentColor = text,
    )
    val label: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = zh, fontSize = 12.sp, maxLines = 1, softWrap = false, color = text)
            Text(text = en, fontSize = if (compact) 9.sp else 10.sp, maxLines = 1, softWrap = false, color = text)
        }
    }
    if (compact) Button(modifier = modifier.height(46.dp), onClick = onClick, colors = colors, contentPadding = PaddingValues(horizontal = 2.dp)) { label() }
    else Button(modifier = modifier.height(46.dp), onClick = onClick, colors = colors) { label() }
}

@Composable
private fun Toggle(zh: String, en: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(horizontalAlignment = Alignment.End) {
            Text(text = zh, fontSize = 12.sp, color = colorScheme.labelPrimaryLight)
            Text(text = en, fontSize = 10.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.6f))
        }
        Switch(checked = on, onCheckedChange = onChange)
    }
}

/** Label (both languages) and value on one line, the slider full width beneath. */
@Composable
private fun SliderRow(zh: String, en: String, value: Float, onChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(text = zh, fontSize = 12.sp, color = colorScheme.labelPrimaryLight)
            Spacer(Modifier.width(4.dp))
            Text(text = en, fontSize = 10.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.6f))
            Spacer(Modifier.weight(1f))
            Text(text = "${(value * 100).toInt()}%", fontSize = 11.sp, color = colorScheme.labelPrimaryLight.copy(alpha = 0.6f))
        }
        Slider(value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth())
    }
}

package com.pocketworlds.app

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.WorldScale
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.platform.resize.ContainerResizeType
import com.pocketworlds.app.content.HomePage
import com.pocketworlds.app.content.STAGE_PANEL_W
import com.pocketworlds.app.water.WaterLook
import com.pocketworlds.app.water.WaterMode
import com.pocketworlds.app.water.WaterStage
import com.pocketworlds.app.water.WaterVolume
import com.pico.spatial.ui.foundation.dsl.Stage

const val WATER_WINDOW_ID = "water_ball"
const val WATER_STAGE_ID = "water_stage"
private val WATER_VOLUME = 900.dp
private val HOME_W = 925.dp   // = manifest defaultsize
private val HOME_H = 564.dp

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        // window 1: the planar launcher, which is also the water's control panel
        DefaultWindowContainer {
            PicoTheme {
                // fixed size: min = max with manifest resizetype ContentSize, so the window cannot be resized.
                // In Full Space the ball has left the window: it narrows to the controls column alone
                val inStage = WaterLook.mode == WaterMode.STAGE
                val w = if (inStage) STAGE_PANEL_W else HOME_W
                HomePage(Modifier.windowConstraints(minWidth = w, minHeight = HOME_H, maxWidth = w, maxHeight = HOME_H), inStage = inStage)
            }
        }
        // window 2: the water ball, in its own volume
        WindowContainer(
            id = WATER_WINDOW_ID,
            defaultSize = WindowContainerSize(width = WATER_VOLUME, height = WATER_VOLUME, depth = WATER_VOLUME),
            form = Form.Volumetric,
            resizeType = ContainerResizeType.ContentSize,   // min = max below: the volume cannot be resized
            worldScale = WorldScale.Dynamic,   // scales with distance like other windows
            // opens beside the main window, on its left
            placement = { containers.firstOrNull { it.id != WATER_WINDOW_ID }?.let { Placement.left(it) } ?: Placement.none() },
            enableMaterialBackground = false,
        ) {
            PicoTheme {
                WaterVolume(
                    volumeSize = WATER_VOLUME,
                    // fixed size: the water's box and corner brackets are built for this size and did not follow a resize
                    modifier = Modifier.windowConstraints(
                        minWidth = WATER_VOLUME, minHeight = WATER_VOLUME, minDepth = WATER_VOLUME,
                        maxWidth = WATER_VOLUME, maxHeight = WATER_VOLUME, maxDepth = WATER_VOLUME,
                    ),
                )
            }
        }
        // the same water in Full Space: real scale, real floor, real hands
        Stage(id = WATER_STAGE_ID) {
            PicoTheme {
                WaterStage()
            }
        }
    }

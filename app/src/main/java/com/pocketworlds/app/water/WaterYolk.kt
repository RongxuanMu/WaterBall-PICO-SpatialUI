package com.pocketworlds.app.water

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.math.Color3
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Vector3

/**
 * The egg look's yolk: a second surface meshed from the first [WaterSim.YOLK_SHARE] of the particles (the ones
 * the simulation keeps together), drawn as a glossy yellow lump inside the white. Hidden in the other looks.
 */
fun addYolk(comp: WaterComponent, worker: WaterWorker, sim: WaterSim, halfExtent: Float, center: Vector3, add: (Entity) -> Unit) {
    try {
        val ys = WaterSurface(sim, (sim.n * WaterSim.YOLK_SHARE).toInt())
        ys.capture(); ys.update()
        val mesh = createWaterMesh(ys, halfExtent, center)
        // the water's own ShaderGraph in yolk colours (a plain PBR material drew this mesh as coloured noise)
        val mat = loadWaterMaterial(arrayOfNulls(1))
        when (mat) {
            is ShaderGraphMaterial -> {
                try { mat.setParameter("waterColor", Color3(1f, 0.62f, 0.05f)) } catch (e: Exception) { mat.setParameter("waterColor", Color4(1f, 0.62f, 0.05f, 1f)) }
                mat.setParameter("centerOpacity", 0.97f)
                mat.setParameter("edgeOpacity", 1f)
                mat.setParameter("rimStrength", 0.25f)
            }
            is PhysicallyBasedMaterial -> { mat.setBaseColor(Color4(1f, 0.62f, 0.05f, 1f)); mat.setOpacity(0.97f) }
        }
        val e = ModelEntity(mesh, mat).also { it.enabled = WaterLook.egg }
        worker.yolk = ys
        comp.yolkMesh = mesh; comp.yolkEntity = e
        add(e)
        // the yolk and the white share a centre, so their order flipped from frame to frame and the yolk
        // flickered: where they are sorted as UI (Full Space, the window), the yolk always goes last, drawn over
        // the white so it always shows. A fresh component: changing the one read back did not stick
        e.components[com.pico.spatial.core.ecs.SortAsUIElementComponent::class.java]?.let {
            val b = it.distanceBias + YOLK_LAST
            e.components.set(com.pico.spatial.core.ecs.SortAsUIElementComponent(b))
            Log.i("PocketWorlds", "yolk: sort bias $b")
        }
        e.components[com.pico.spatial.core.ecs.DrawOrderGroupComponent::class.java]?.let {
            e.components.set(com.pico.spatial.core.ecs.DrawOrderGroupComponent(it.drawOrderGroup, it.order + 1))
            Log.i("PocketWorlds", "yolk: draw order ${it.order + 1}")
        }
        Log.i("PocketWorlds", "yolk: ${(sim.n * WaterSim.YOLK_SHARE).toInt()} of ${sim.n} particles")
    } catch (e: Exception) {
        Log.w("PocketWorlds", "yolk: failed", e)
    }
}

/** How much later (in metres of sort distance) the yolk is drawn than the white around it: on top of it. */
private const val YOLK_LAST = 0.05f

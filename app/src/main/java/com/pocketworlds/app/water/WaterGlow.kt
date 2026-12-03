package com.pocketworlds.app.water

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color3
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Vector3
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * The web version's Glow (wbGlowFx), rebuilt from entities:
 * - shell: the water's own mesh again, a little bigger around its centre, drawn additive in the rim colour, so a
 *   soft light follows every wobble and split of the water;
 * - motes: points of light that ride on real water particles and twinkle, so they swirl and fly with the flow.
 * Strength follows the Glow switch and how hard the water is stirred; motes hide while gravity spreads the water.
 * Everything is in the water's own coordinates: add it next to the water's model entity.
 */
class WaterGlow(
    private val sim: WaterSim,
    mesh: MeshResource,
    /** Radius of a mote in the water's coordinates (metres before any root scale). */
    moteR: Float,
    /** How far the shell reaches beyond the water, as a scale about its centre. */
    private val grow: Float = 1.15f,
    add: (Entity) -> Unit,
) {
    // the halo: the water's own fresnel material, clear in the middle and bright in the rim colour at the edge,
    // on a copy of the water a little bigger, so it reads as light around the water rather than a second skin
    private val shellMat = loadWaterMaterial(arrayOfNulls(1))
    // motes breathe in brightness, not size: a few groups, each on its own slow rhythm, one material per group
    private val moteMats = Array(GROUPS) { additive() }
    private val groupPh = FloatArray(GROUPS) { Random.nextFloat() * 6.283f }
    private val groupRate = FloatArray(GROUPS) { 0.45f + Random.nextFloat() * 0.5f }   // rad/s: one breath every 6-14 s
    private val sphere = MeshResource.createSphere(1f)   // per instance: a window's resources close with it
    private val shell = ModelEntity(mesh, shellMat)
    private val n = MOTES.coerceAtMost(sim.n)
    private val idx = IntArray(n) { minOf(sim.n - 1, ((it + Random.nextFloat()) * sim.n / n).toInt()) }
    private val ph = FloatArray(n * 2) { if (it % 2 == 0) Random.nextFloat() * 6.283f else 0.25f + Random.nextFloat() * 0.6f }
    private val motes = Array(n) { ModelEntity(sphere, moteMats[it % GROUPS]) }
    private val r = moteR
    private var k = 0f
    private var t = 0f

    init {
        // the halo shell was an extra ring around the water (user: take it off); only the motes are shown
        motes.forEach(add)
        Log.i("PocketWorlds", "glow: shell + $n motes r=$moteR grow=$grow")
    }

    private var haloCol = -1f
    private var haloK = -1f
    private fun setHalo(c: FloatArray, s: Float) {
        if (kotlin.math.abs(s - haloK) < 0.01f && c[0] + c[1] * 2 + c[2] * 4 == haloCol) return
        haloK = s; haloCol = c[0] + c[1] * 2 + c[2] * 4
        try {
            when (val m = shellMat) {
                is ShaderGraphMaterial -> {
                    try { m.setParameter("waterColor", Color3(c[0], c[1], c[2])) } catch (e: Exception) { m.setParameter("waterColor", Color4(c[0], c[1], c[2], 1f)) }
                    m.setParameter("centerOpacity", 0f)
                    m.setParameter("edgeOpacity", (0.75f * s).coerceIn(0f, 1f))
                    m.setParameter("rimStrength", 2.5f * s)
                }
                is PhysicallyBasedMaterial -> { m.setBaseColor(Color4(c[0], c[1], c[2], 1f)); m.setOpacity(0.25f * s) }
            }
        } catch (e: Exception) { Log.w("PocketWorlds", "glow: halo failed", e) }
    }

    fun update(dt: Float) {
        t += dt
        val to = if (WaterLook.glow) 0.6f + 0.9f * minOf(1f, WaterControls.agitation) else 0f
        k += (to - k) * minOf(1f, dt * 1.2f)   // fade in and out slowly
        val on = k > 1e-3f
        val spread = sim.gravity
        for (m in motes) m.enabled = on && !spread
        if (!on) return
        val c = rgb(WATER_COLORS[WaterLook.color].second)
        // the shell breathes slowly
        val pulse = 0.85f + 0.15f * sin(t * 0.7f)   // a slow breath
        setHalo(c, k * pulse)
        // motes: the rim colour mixed halfway to white, like the web version, each group fading in and out
        for (gi in 0 until GROUPS) {
            // a soft breath: never fully out, never a flash
            val a = 0.35f + 0.65f * (0.5f + 0.5f * sin(t * groupRate[gi] + groupPh[gi]))
            val m = k * a * 0.9f
            moteMats[gi].setBaseColor(Color4((c[0] + (1 - c[0]) * 0.55f) * m, (c[1] + (1 - c[1]) * 0.55f) * m, (c[2] + (1 - c[2]) * 0.55f) * m, 1f))
        }
        // the shell grows about the water's centre
        val cx = sim.centroid[0]; val cy = sim.centroid[1]; val cz = sim.centroid[2]
        shell.components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(cx * (1 - grow), cy * (1 - grow), cz * (1 - grow)))
            setScaleVector(Vector3(grow, grow, grow))
        }
        if (spread) return
        val p = sim.p
        for (i in 0 until n) {
            val b = idx[i] * 3
            val s = r
            motes[i].components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(p[b], p[b + 1], p[b + 2]))
                setScaleVector(Vector3(s, s, s))
            }
        }
    }

    companion object {
        const val MOTES = 56
        const val GROUPS = 8
        /** Shell brightness at full glow. */
        const val SHELL = 1.1f

        private fun additive(): UnlitMaterial = try {
            UnlitMaterial.create(BlendingMode.ADD).apply { setDepthWrite(false) }
        } catch (e: Exception) {
            Log.w("PocketWorlds", "glow: additive blending failed, using transparent", e)
            UnlitMaterial.create(BlendingMode.TRANSPARENT).apply { setOpacity(0.5f); setDepthWrite(false) }
        }

        private fun rgb(c: Int) = floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)
    }
}

package com.pocketworlds.app.water

import android.graphics.Bitmap
import android.util.Log
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Vector3
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * A Stage has no system environment of its own: the immersive part is whatever the app draws, and an
 * empty Stage is black. This is a calm sky dome: a large sphere seen from inside, with a vertical gradient
 * (deep blue overhead, a pale glowing horizon, a soft dark ground). It is unlit, so it costs one draw.
 */
fun createSkyDome(center: Vector3, radius: Float = 40f): ModelEntity? = try {
    val tex = TextureResource.create(skyGradient())
    val mat = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
        setBaseColorTexture(tex)
        setCullingMode(MaterialCullingMode.NONE)
        setApplyToneMapping(false)
    }
    ModelEntity(MeshResource.createSphere(1f), mat).apply {
        components[TransformComponent::class.java]?.apply {
            setPosition(center)
            setScaleVector(Vector3(radius, radius, radius))
        }
    }
} catch (e: Exception) {
    Log.w("PocketWorlds", "sky dome failed", e)
    null
}

/** v = 0 at the top of the texture (zenith), v = 1 at the bottom (nadir); the horizon sits at v = 0.5. */
private fun skyGradient(): Bitmap {
    val h = 512; val w = 8
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    val zenith = floatArrayOf(0.10f, 0.22f, 0.45f)
    val sky = floatArrayOf(0.42f, 0.62f, 0.85f)
    val glow = floatArrayOf(0.95f, 0.86f, 0.78f)
    val ground = floatArrayOf(0.16f, 0.20f, 0.24f)
    val deep = floatArrayOf(0.07f, 0.08f, 0.10f)
    for (y in 0 until h) {
        val v = y / (h - 1f)
        val c = FloatArray(3)
        if (v < 0.5f) {
            val t = (0.5f - v) / 0.5f // 0 at the horizon, 1 at the zenith
            val up = t.pow(0.6f)
            val g = exp(-t * 14f) // narrow warm band just above the horizon
            for (k in 0..2) c[k] = (sky[k] + (zenith[k] - sky[k]) * up) * (1 - g) + glow[k] * g
        } else {
            val t = (v - 0.5f) / 0.5f
            val g = exp(-t * 30f)
            val d = min(1f, t * 1.6f)
            for (k in 0..2) c[k] = (ground[k] + (deep[k] - ground[k]) * d) * (1 - g) + glow[k] * 0.7f * g
        }
        val r = (max(0f, min(1f, c[0])) * 255).toInt()
        val gg = (max(0f, min(1f, c[1])) * 255).toInt()
        val b = (max(0f, min(1f, c[2])) * 255).toInt()
        val argb = (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
        for (x in 0 until w) px[y * w + x] = argb
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    return bmp
}

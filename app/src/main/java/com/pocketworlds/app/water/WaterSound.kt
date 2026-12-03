package com.pocketworlds.app.water

import com.pico.spatial.core.ecs.audio.AudioStreamBufferData
import com.pico.spatial.core.ecs.audio.AudioStreamDataCallback
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * The web version's water sounds (WbSound), ported one to one: every sound is built from bubbles, a sine whose
 * pitch sweeps up exponentially by `rise` over its life, with a 3 ms exponential attack from silence and an
 * exponential ring-out back to silence (WebAudio's exponentialRampToValueAtTime, sample for sample). Same
 * parameters, same budget (bubbles allowed right now, refilled 18/s up to 12), same events.
 *
 * The mono stream plays from an entity with an ObjectAudioComponent that follows the water, so the engine places
 * it in the room and adds the room (the web version used an HRTF panner at the water and a short convolution
 * reverb for the same thing).
 *
 * Events come from the simulation thread ([bubble] and the helpers); [onMoreData] mixes on the audio thread.
 */
class WaterSound(private val rate: Int = 48000) : AudioStreamDataCallback {
    private class Voice(val f0: Float, val rise: Float, val dur: Float, val gain: Float, var wait: Int) {
        var t = 0
        var phase = 0.0
        val len = (dur * 48000).toInt().coerceAtLeast(64)
    }

    private val incoming = ConcurrentLinkedQueue<Voice>()
    private val voices = ArrayList<Voice>(64)
    @Volatile var on = true

    /** Bubbles allowed right now (refills over time): keeps it a trickle, not noise. Simulation thread only. */
    var budget = 0f

    /** Not used: the web version has no continuous sound (kept so callers need not change). */
    @Volatile var slosh = 0f

    /** One bubble: sine at f0 sweeping up by [rise] over [dur] s, fast attack, exponential ring-out. */
    fun bubble(f0: Float = 900f, rise: Float = 2f, dur: Float = 0.06f, gain: Float = 0.25f, delay: Float = 0f) {
        if (!on || budget <= 0f) return
        budget -= 1f
        incoming.add(Voice(f0, rise, dur, gain, ((0.005f + delay) * rate).toInt()))
    }

    /** A random small bubble: drips, trickles. */
    fun drip(level: Float = 1f, delay: Float = 0f) {
        val f0 = 600f + Random.nextFloat() * 1400f
        bubble(f0, 1.6f + Random.nextFloat() * 1.6f, 0.035f + 90f / f0 * 0.03f * (0.6f + Random.nextFloat()), 0.12f * level, delay)
    }

    /** A cluster of [n] drips spread over [spread] seconds. */
    fun burst(n: Int, level: Float = 1f, spread: Float = 0.12f) {
        repeat(n) { drip(level * (0.5f + Random.nextFloat() * 0.6f), Random.nextFloat() * spread) }
    }

    /** Grabbing: one big low bubble and a small one after it. */
    fun bloop() {
        budget = maxOf(budget, 3f)
        bubble(220f + Random.nextFloat() * 60f, 2.6f, 0.14f, 0.32f)
        bubble(700f, 1.8f, 0.05f, 0.12f, 0.07f)
    }

    /** Letting go. */
    fun plop() {
        budget = maxOf(budget, 3f)
        bubble(380f + Random.nextFloat() * 80f, 2.2f, 0.09f, 0.26f)
        drip(0.6f, 0.05f)
    }

    /** Reform: a chain of bubbles climbing in pitch. */
    fun rise() {
        budget = maxOf(budget, 16f)
        for (i in 0 until 14) {
            bubble(260f * 1.13f.pow(i) * (0.9f + Random.nextFloat() * 0.2f), 2f, 0.07f, 0.14f, i * 0.075f + Random.nextFloat() * 0.02f)
        }
    }

    /** The Splash button. */
    fun splash() {
        budget += 14f
        burst(12, 1.3f, 0.25f)
        bubble(180f, 2.4f, 0.18f, 0.3f)
    }

    override fun onMoreData(bufferData: AudioStreamBufferData) {
        while (true) voices.add(incoming.poll() ?: break)
        val buf = bufferData.buffer
        val start = buf.position()
        val out = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        out.position(start)
        val frames = bufferData.frameCount.toInt()
        val sr = rate.toDouble()
        for (f in 0 until frames) {
            var mix = 0f
            var k = 0
            while (k < voices.size) {
                val v = voices[k]
                if (v.wait > 0) { v.wait--; k++; continue }
                val ts = v.t / rate.toFloat()
                // gain: 1e-4 -> gain over 3 ms, then gain -> 1e-4 at dur, both exponential (as WebAudio ramps)
                val env = if (ts < ATTACK) SILENT * (v.gain / SILENT).pow(ts / ATTACK)
                          else v.gain * (SILENT / v.gain).pow(((ts - ATTACK) / (v.dur - ATTACK)).coerceIn(0f, 1f))
                // frequency: f0 -> f0 * rise over dur, exponential
                val freq = v.f0 * v.rise.pow((ts / v.dur).coerceAtMost(1f))
                v.phase += 2.0 * PI * freq / sr
                mix += sin(v.phase).toFloat() * env
                v.t++
                if (v.t >= v.len) { voices[k] = voices[voices.size - 1]; voices.removeAt(voices.size - 1) } else k++
            }
            val s = (mix * MASTER).coerceIn(-1f, 1f)
            out.putShort((s * 32767f).toInt().toShort())
        }
        buf.position(min(buf.limit(), start + frames * 2))
    }
}

private const val ATTACK = 0.003f
private const val SILENT = 1e-4f

/**
 * Output level. The web version's is 0.9 into a panner that is louder up close (inverse distance from 0.5 m);
 * the engine's object audio is quieter, so this is twice that (the user found 0.9 too quiet).
 */
private const val MASTER = 1.8f

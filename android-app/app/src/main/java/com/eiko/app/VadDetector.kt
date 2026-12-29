package com.eiko.app

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Eiko-Dive 1.1 — VAD محلي: Silero VAD عبر ONNX Runtime (النموذج 2.2MB في
 * assets، نافذة 512 عيّنة = 32ms عند 16kHz، والحالة [2,1,128] تُمرَّر بين
 * النوافذ)، مع احتياط كاشف طاقة تكيّفي عند غياب النموذج. لا يخرج أي صوت.
 */
interface VadDetector {
    val name: String
    fun reset()
    fun probability(pcm: ShortArray): Float

    companion object {
        const val WINDOW_SAMPLES = 512
        const val ASSET = "silero_vad.onnx"

        fun fromAssets(context: Context): VadDetector {
            try {
                val bytes = context.assets.open(ASSET).use { it.readBytes() }
                if (bytes.size > 100_000) return SileroVad(bytes)
            } catch (_: Exception) {}
            return EnergyVad()
        }
    }
}

class SileroVad(private val model: ByteArray) : VadDetector {
    override val name = "silero"
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private var state = FloatArray(2 * 128)

    init {
        val opts = OrtSession.SessionOptions()
        try { opts.setIntraOpNumThreads(1); opts.setInterOpNumThreads(1) } catch (_: Exception) {}
        session = env.createSession(model, opts)
    }

    override fun reset() { state.fill(0f) }

    override fun probability(pcm: ShortArray): Float {
        require(pcm.size == VadDetector.WINDOW_SAMPLES) { "Silero يحتاج 512 عيّنة" }
        val samples = FloatBuffer.allocate(VadDetector.WINDOW_SAMPLES)
        for (i in 0 until VadDetector.WINDOW_SAMPLES) samples.put(i, pcm[i] / 32768f)
        var input: OnnxTensor? = null
        var st: OnnxTensor? = null
        var sr: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            input = OnnxTensor.createTensor(env, samples, longArrayOf(1, VadDetector.WINDOW_SAMPLES.toLong()))
            st = OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128))
            sr = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16000L)))
            result = session.run(mapOf("input" to input, "state" to st, "sr" to sr))
            val out = result.get("output").orElse(null) ?: return 0f
            val prob = readFirst(out)
            result.get("stateN").orElse(null)?.let { readInto(it, state) }
            prob
        } catch (_: Exception) {
            0f
        } finally {
            try { result?.close() } catch (_: Exception) {}
            try { input?.close() } catch (_: Exception) {}
            try { st?.close() } catch (_: Exception) {}
            try { sr?.close() } catch (_: Exception) {}
        }
    }

    private fun readFirst(t: OnnxValue): Float = try {
        when (val v = t.value) {
            is Array<*> -> when (val f = v.firstOrNull()) {
                is FloatArray -> f.firstOrNull() ?: 0f
                is Float -> f
                else -> 0f
            }
            is FloatArray -> v.firstOrNull() ?: 0f
            else -> 0f
        }
    } catch (_: Exception) { 0f }

    private fun readInto(t: OnnxValue, target: FloatArray) {
        try {
            val flat = when (val v = t.value) {
                is Array<*> -> {
                    val sb = FloatArray(target.size); var i = 0
                    for (row in v) {
                        when (row) {
                            is FloatArray -> for (f in row) if (i < sb.size) sb[i++] = f
                            is Array<*> -> for (inner in row) if (inner is FloatArray)
                                for (f in inner) if (i < sb.size) sb[i++] = f
                        }
                    }
                    sb
                }
                is FloatArray -> v
                else -> return
            }
            System.arraycopy(flat, 0, target, 0, minOf(flat.size, target.size))
        } catch (_: Exception) {}
    }
}

class EnergyVad : VadDetector {
    override val name = "energy"
    private var noiseFloor = 250.0
    private var initialised = false

    override fun reset() { noiseFloor = 250.0; initialised = false }

    fun rms(pcm: ShortArray, from: Int = 0, count: Int = pcm.size): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in from until from + count) { val v = pcm[i].toDouble(); sum += v * v }
        return kotlin.math.sqrt(sum / count)
    }

    fun zeroCrossingRate(pcm: ShortArray, from: Int = 0, count: Int = pcm.size): Double {
        if (count <= 1) return 0.0
        var c = 0
        for (i in from + 1 until from + count) {
            if ((pcm[i - 1] < 0 && pcm[i] >= 0) || (pcm[i - 1] >= 0 && pcm[i] < 0)) c++
        }
        return c.toDouble() / (count - 1)
    }

    override fun probability(pcm: ShortArray): Float {
        val r = rms(pcm)
        if (r < noiseFloor * 1.8) {
            noiseFloor = if (!initialised) r else noiseFloor * 0.92 + r * 0.08
            initialised = true
        }
        val floor = maxOf(noiseFloor, 180.0)
        val energyScore = ((r / floor - 1.6) / 2.4).coerceIn(0.0, 1.0)
        val zcrScore = if (zeroCrossingRate(pcm) in 0.02..0.45) 1.0 else 0.5
        return (energyScore * zcrScore).toFloat().coerceIn(0f, 1f)
    }
}

class VadTracker(
    private val detector: VadDetector,
    private val enterThreshold: Float = 0.55f,
    private val exitThreshold: Float = 0.35f,
    private val enterWindows: Int = 2,
    private val exitWindows: Int = 8,
) {
    enum class Event { NONE, SPEECH_START, SPEECH_END }

    var speaking = false; private set
    var speechMs = 0L; private set
    var silenceMs = 0L; private set
    var lastProbability = 0f; private set
    val detectorName: String get() = detector.name

    private val window = ShortArray(VadDetector.WINDOW_SAMPLES)
    private var filled = 0
    private var speechRun = 0
    private var silenceRun = 0

    fun reset() {
        speaking = false; speechMs = 0; silenceMs = 0; filled = 0
        speechRun = 0; silenceRun = 0; lastProbability = 0f; detector.reset()
    }

    fun feed(chunk: ShortArray, offset: Int = 0, length: Int): Event {
        var event = Event.NONE
        var i = offset
        val end = minOf(offset + length, chunk.size)
        while (i < end) {
            val n = minOf(VadDetector.WINDOW_SAMPLES - filled, end - i)
            System.arraycopy(chunk, i, window, filled, n)
            filled += n; i += n
            if (filled == VadDetector.WINDOW_SAMPLES) {
                lastProbability = detector.probability(window)
                filled = 0
                val e = onWindow(lastProbability)
                if (e != Event.NONE && event == Event.NONE) event = e
            }
        }
        return event
    }

    private fun onWindow(p: Float): Event {
        val ms = 32L
        return if (!speaking) {
            if (p >= enterThreshold) {
                speechRun++; silenceRun = 0
                if (speechRun >= enterWindows) {
                    speaking = true; speechMs = 0; silenceMs = 0; speechRun = 0
                    return Event.SPEECH_START
                }
            } else speechRun = 0
            silenceMs += ms
            Event.NONE
        } else {
            speechMs += ms
            if (p < exitThreshold) {
                silenceRun++
                if (silenceRun >= exitWindows) {
                    speaking = false; silenceRun = 0; silenceMs = 0
                    return Event.SPEECH_END
                }
            } else silenceRun = 0
            Event.NONE
        }
    }
}

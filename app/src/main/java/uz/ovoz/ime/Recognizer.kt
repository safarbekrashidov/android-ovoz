package uz.ovoz.ime

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONArray
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Ovoz STT v1 220M (int8) — to'liq oflayn.
 *
 * features.onnx : audio [1, N] float32 -> features [1, 64, T], length [1] int64
 * ctc.int8.onnx : features + feature_lengths -> log_probs [1, S, 60], encoded_lengths [1] int32
 *
 * Bu — bin/ovoz2matn.py dagi mantiqning aynan ko'chirmasi: jimlik bo'yicha
 * 22 sekundlik bo'laklarga ajratish, greedy decode, BLANK_ID = 59.
 */
object Recognizer {

    private const val RATE = 16000
    private const val BLANK_ID = 59
    private const val CHUNK_SECONDS = 22.0
    private const val CHUNK_SEARCH_SECONDS = 8.0
    private const val WIN = 320

    @Volatile
    private var loaded = false

    private var env: OrtEnvironment? = null
    private var featSession: OrtSession? = null
    private var ctcSession: OrtSession? = null
    private var tokens: List<String> = emptyList()

    private class Features(val data: FloatArray, val dim: Int, val frames: Int, val length: Long)

    fun isLoaded(): Boolean = loaded

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return

        val e = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(max(1, Runtime.getRuntime().availableProcessors() - 1))

        val featBytes = ctx.assets.open("features.onnx").use { it.readBytes() }
        val feat = e.createSession(featBytes, opts)

        val model = ModelStore.modelFile(ctx)
        if (!model.isFile) throw IllegalStateException("model topilmadi")
        val ctc = e.createSession(model.absolutePath, opts)

        val tokText = ctx.assets.open("tokens.json").use { it.readBytes().toString(Charsets.UTF_8) }
        val arr = JSONArray(tokText)
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) list.add(arr.getString(i))

        env = e
        featSession = feat
        ctcSession = ctc
        tokens = list
        loaded = true
    }

    fun transcribe(audio: FloatArray): String {
        if (!loaded) throw IllegalStateException("model yuklanmagan")

        val texts = ArrayList<String>()
        for (piece in split(audio)) {
            if (piece.size < (0.2 * RATE).toInt()) continue
            val text = transcribePiece(piece).trim()
            if (text.isNotEmpty()) texts.add(text)
        }

        var out = texts.joinToString(" ")
        out = out.replace(Regex("[ \\t]+"), " ").trim()
        if (out.isNotEmpty() && out.last() !in ".!?") out += "."
        return out
    }

    private fun transcribePiece(audio: FloatArray): String {
        val e = env ?: throw IllegalStateException("model yuklanmagan")
        val frame = features(e, audio)
        return decode(e, frame)
    }

    private fun features(e: OrtEnvironment, audio: FloatArray): Features {
        val n = audio.size
        val tensor = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(audio), longArrayOf(1, n.toLong())
        )
        try {
            featSession!!.run(mapOf("audio" to tensor)).use { r ->
                val fTen = r.get(0) as OnnxTensor
                val shape = fTen.info.shape          // [1, 64, T]
                val dim = shape[1].toInt()
                val frames = shape[2].toInt()
                val data = FloatArray(dim * frames)
                fTen.getFloatBuffer().get(data)
                val len = (r.get(1) as OnnxTensor).getLongBuffer().get(0)
                return Features(data, dim, frames, len)
            }
        } finally {
            tensor.close()
        }
    }

    private fun decode(e: OrtEnvironment, f: Features): String {
        val featTensor = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(f.data), longArrayOf(1, f.dim.toLong(), f.frames.toLong())
        )
        val lenTensor = OnnxTensor.createTensor(
            e, LongBuffer.wrap(longArrayOf(f.length)), longArrayOf(1)
        )
        try {
            ctcSession!!.run(
                mapOf("features" to featTensor, "feature_lengths" to lenTensor)
            ).use { r ->
                val lpTen = r.get(0) as OnnxTensor
                val shape = lpTen.info.shape          // [1, S, 60]
                val total = shape[1].toInt()
                val classes = shape[2].toInt()
                val logprobs = FloatArray(total * classes)
                lpTen.getFloatBuffer().get(logprobs)

                val elen = (r.get(1) as OnnxTensor).getIntBuffer().get(0)
                val steps = if (elen in 1..total) elen else total

                val sb = StringBuilder()
                var prev = -1
                for (t in 0 until steps) {
                    val base = t * classes
                    var best = 0
                    var bestV = logprobs[base]
                    for (c in 1 until classes) {
                        val v = logprobs[base + c]
                        if (v > bestV) {
                            bestV = v
                            best = c
                        }
                    }
                    if (best != prev && best != BLANK_ID && best < tokens.size) {
                        sb.append(tokens[best])
                    }
                    prev = best
                }
                return sb.toString()
            }
        } finally {
            featTensor.close()
            lenTensor.close()
        }
    }

    // ---- jimlik bo'yicha bo'lish (numpy _split bilan bir xil) ----

    private fun split(audio: FloatArray): List<FloatArray> {
        val limit = (CHUNK_SECONDS * RATE).toInt()
        if (audio.size <= limit) return listOf(audio)

        val pieces = ArrayList<FloatArray>()
        var start = 0
        while (audio.size - start > limit) {
            val low = start + ((CHUNK_SECONDS - CHUNK_SEARCH_SECONDS) * RATE).toInt()
            val high = start + limit
            val count = (high - low) / WIN

            val cut: Int
            if (count < 2) {
                cut = high
            } else {
                val energy = FloatArray(count)
                for (b in 0 until count) {
                    var m = 0f
                    val base = low + b * WIN
                    for (k in 0 until WIN) {
                        val v = abs(audio[base + k])
                        if (v > m) m = v
                    }
                    energy[b] = m
                }
                val sorted = energy.copyOf()
                sorted.sort()
                val threshold = max(0.02f, percentile90(sorted) * 0.1f)

                var found = -1
                var i = count - 1
                while (i >= 0) {
                    if (energy[i] < threshold) {
                        var j = i
                        while (j >= 0 && energy[j] < threshold) j--
                        if (i - j >= 15) {
                            found = low + ((j + i) / 2) * WIN
                            break
                        }
                        i = j
                    }
                    i--
                }
                cut = if (found >= 0) found else low + argmin(energy) * WIN
            }

            pieces.add(audio.copyOfRange(start, cut))
            start = cut
        }
        pieces.add(audio.copyOfRange(start, audio.size))
        return pieces
    }

    private fun percentile90(sorted: FloatArray): Float {
        val n = sorted.size
        if (n <= 1) return if (n == 1) sorted[0] else 0f
        val pos = 0.9 * (n - 1)
        val lo = pos.toInt()
        val hi = min(lo + 1, n - 1)
        val frac = (pos - lo).toFloat()
        return sorted[lo] * (1f - frac) + sorted[hi] * frac
    }

    private fun argmin(a: FloatArray): Int {
        var idx = 0
        for (i in 1 until a.size) if (a[i] < a[idx]) idx = i
        return idx
    }
}

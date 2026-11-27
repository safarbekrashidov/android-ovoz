package uz.ovoz.ime

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder

/**
 * 3gp/AMR faylni 16 kHz mono float32 ga aylantiradi.
 *
 * Lua skript AMR_NB (8 kHz) yozadi, model esa 16 kHz kutadi — shuning uchun
 * dekodlashdan keyin namuna chastotasi ikki barobar oshiriladi.
 */
object AmrDecoder {

    private const val TIMEOUT_US = 10_000L
    private const val TARGET_RATE = 16000

    fun decode(file: File): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)

            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw IllegalStateException("audio trek topilmadi")
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 8000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val pcm = ArrayList<Short>(rate * 30)
            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var guard = 0

            while (!sawOutputEos && guard < 200_000) {
                guard++

                if (!sawInputEos) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)
                        val size = if (buf == null) -1 else extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = dec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                            rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (sawInputEos && info.size == 0) {
                            // Kutamiz; guard cheksiz aylanishdan saqlaydi.
                        }
                    }
                    else -> if (outIdx >= 0) {
                        val buf = dec.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val shorts = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            while (shorts.hasRemaining()) pcm.add(shorts.get())
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEos = true
                    }
                }
            }

            if (pcm.isEmpty()) throw IllegalStateException("audio bo'sh")
            if (channels < 1) channels = 1

            val frames = pcm.size / channels
            val mono = FloatArray(frames)
            if (channels == 1) {
                for (i in 0 until frames) mono[i] = pcm[i] / 32768f
            } else {
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) sum += pcm[i * channels + c]
                    mono[i] = sum / channels / 32768f
                }
            }

            if (rate <= 0) rate = 8000
            return resample(mono, rate, TARGET_RATE)
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    /** Chiziqli interpolatsiya bilan namuna chastotasini o'zgartirish. */
    private fun resample(src: FloatArray, from: Int, to: Int): FloatArray {
        if (src.isEmpty() || from == to) return src
        val n = (src.size.toLong() * to / from).toInt()
        if (n <= 0) return src
        val out = FloatArray(n)
        val step = from.toDouble() / to
        val last = src.size - 1
        for (i in 0 until n) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, last)
            val i1 = (i0 + 1).coerceAtMost(last)
            val frac = (pos - i0).toFloat()
            out[i] = src[i0] + (src[i1] - src[i0]) * frac
        }
        return out
    }
}

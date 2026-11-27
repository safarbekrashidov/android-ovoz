package uz.ovoz.ime

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Google uslubidagi qisqa signallar.
 *
 * Boshlashda: ikki nota yuqoriga (qisqa "din-din").
 * To'xtatishda: bitta pastroq nota.
 *
 * Ohanglar shu yerda sintez qilinadi — tayyor fayl yo'q, shuning uchun
 * ilova hajmi o'smaydi va begona audio ishlatilmaydi.
 */
object Sounds {

    private const val RATE = 44100
    private const val AMPLITUDE = 0.30
    private const val FADE_MS = 8
    private const val GAP_MS = 12

    @Volatile
    private var lastAt = 0L

    /** Yozuv boshlandi. */
    fun start() = play(doubleArrayOf(880.0, 1320.0), 85)

    /** Yozuv tugadi. */
    fun stop() = play(doubleArrayOf(660.0), 120)

    private fun play(freqs: DoubleArray, noteMs: Int) {
        val now = System.currentTimeMillis()
        if (now - lastAt < 150) return
        lastAt = now

        thread(name = "ovoz-signal", isDaemon = true) {
            var track: AudioTrack? = null
            try {
                val note = RATE * noteMs / 1000
                val gap = RATE * GAP_MS / 1000
                val total = freqs.size * note + (freqs.size - 1) * gap
                val pcm = ShortArray(total)

                var pos = 0
                for (f in freqs) {
                    for (i in 0 until note) {
                        val t = i.toDouble() / RATE
                        val edge = min(i, note - 1 - i).toDouble() / (RATE * FADE_MS / 1000.0)
                        val env = if (edge < 1.0) edge else 1.0
                        val s = sin(2.0 * PI * f * t) * env * AMPLITUDE
                        pcm[pos + i] = (s * Short.MAX_VALUE).toInt().toShort()
                    }
                    pos += note + gap
                }

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(total * 1000L / RATE + 120L)
            } catch (_: Throwable) {
                // signal — bezak: jaranglamasa ham yozuv davom etadi
            } finally {
                val t = track
                if (t != null) {
                    try { t.stop() } catch (_: Exception) {}
                    try { t.release() } catch (_: Exception) {}
                }
            }
        }
    }
}

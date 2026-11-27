package uz.ovoz.ime

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream

/** Mikrofon: 16 kHz, mono, PCM 16 bit — model aynan shu formatni kutadi. */
class Recorder {

    companion object {
        const val RATE = 16000
    }

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val buffer = ByteArrayOutputStream()

    @Volatile
    private var running = false

    val isRecording: Boolean
        get() = running

    /**
     * @param onChunk ixtiyoriy: har bir yangi bo'lak (PCM 16 bit) darhol shu
     * funksiyaga ham beriladi — nutq xizmati uni tizimga uzatadi.
     */
    @SuppressLint("MissingPermission")
    fun start(onChunk: ((ByteArray, Int) -> Unit)? = null) {
        if (running) return
        val minBuf = AudioRecord.getMinBufferSize(
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(RATE / 5)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("mikrofon ochilmadi")
        }

        synchronized(buffer) { buffer.reset() }
        running = true
        record = rec
        rec.startRecording()

        val chunk = ByteArray(minBuf)
        thread = Thread {
            while (running) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n > 0) {
                    synchronized(buffer) { buffer.write(chunk, 0, n) }
                    if (onChunk != null) {
                        try { onChunk(chunk.copyOf(n), n) } catch (_: Exception) {}
                    }
                }
            }
        }.also { it.start() }
    }

    /** Yozuvni to'xtatadi va mono float32 namunalarni qaytaradi (-1..1). */
    fun stop(): FloatArray {
        running = false
        try { thread?.join(2000) } catch (_: InterruptedException) {}
        thread = null
        record?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        record = null

        val bytes = synchronized(buffer) { buffer.toByteArray() }
        val out = FloatArray(bytes.size / 2)
        var i = 0
        while (i < out.size) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort()
            out[i] = s.toFloat() / 32768f
            i++
        }
        return out
    }

    fun cancel() {
        running = false
        try { thread?.join(1000) } catch (_: InterruptedException) {}
        thread = null
        record?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        record = null
        synchronized(buffer) { buffer.reset() }
    }
}

package uz.ovoz.ime

import android.Manifest
import android.annotation.TargetApi
import android.content.Intent
import android.content.pm.PackageManager
import android.os.AttributionSource
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tizimning nutq tanish xizmati — xuddi Google kabi.
 *
 * Tizim (yoki klaviatura, yoki boshqa ilova) mikrofonni shu xizmat orqali
 * so'raydi. Biz yozamiz, oflayn model bilan matnga aylantiramiz va natijani
 * tizimga qaytaramiz. Internet kerak emas.
 *
 * Endi gap tugagach jimlikni o'zimiz sezamiz va natijani yuboramiz.
 */
class OvozSpeechService : RecognitionService() {

    private companion object {
        /** Shuncha jimlikdan keyin yozuv tugaydi. */
        const val SILENCE_MS = 1200L

        /** Eng uzun bitta yozuv. */
        const val MAX_MS = 60_000L

        /** Bundan baland tovush — gapirilgan tovush. */
        const val VOICE_PEAK = 0.02f

        /** Boshlanish signali jaranglagan payt — uni ovoz deb hisoblamaymiz. */
        const val SIGNAL_GUARD_MS = 300L

        /** Signalning o'zi yozuvga tushib qolmasin: boshidagi shuncha qism kesiladi. */
        const val SIGNAL_SKIP_MS = 250
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()

    private var current: Callback? = null
    private var job: Job? = null

    @Volatile
    private var busy = false

    @Volatile
    private var finishing = false

    @Volatile
    private var heardSpeech = false

    @Volatile
    private var lastSoundAt = 0L

    @Volatile
    private var startedAt = 0L

    // ---------- tizim chaqiruvlari ----------

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) {
        if (busy) {
            safeError(listener, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            safeError(listener, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }

        busy = true
        finishing = false
        current = listener
        job?.cancel()

        job = scope.launch {
            if (!Recognizer.isLoaded()) {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        Recognizer.load(applicationContext)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!ok) {
                    fail(listener, SpeechRecognizer.ERROR_CLIENT)
                    return@launch
                }
            }
            if (current !== listener) return@launch
            startCapture(listener)
        }
    }

    override fun onStopListening(listener: Callback) {
        if (current !== listener) return
        if (recorder.isRecording) {
            finish(listener)
        } else if (!finishing) {
            fail(listener, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        }
    }

    override fun onCancel(listener: Callback) {
        abort()
    }

    override fun onDestroy() {
        abort()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Android 13 va undan yangi tizimlar xizmatdan modelni yuklab olishni
     * so'rashi mumkin. Bu javob berilmasa, tizim xizmatni «ishlamaydi» deb
     * belgilab qo'yadi. Model tayyor bo'lsa darhol tasdiqlaymiz, aks holda
     * yuklashni ilovaning o'zi bajarishini aytamiz.
     */
    @TargetApi(33)
    override fun onTriggerModelDownload(
        recognizerIntent: Intent,
        attributionSource: AttributionSource,
        listener: RecognitionService.ModelDownloadListener
    ) {
        if (ModelStore.isReady(applicationContext)) {
            listener.onSuccess()
        } else {
            listener.onScheduled()
        }
    }

    // ---------- yozish ----------

    private fun startCapture(listener: Callback) {
        startedAt = SystemClock.elapsedRealtime()
        lastSoundAt = startedAt
        heardSpeech = false

        Sounds.start()

        try {
            recorder.start { bytes, n -> onChunk(bytes, n) }
        } catch (_: Exception) {
            fail(listener, SpeechRecognizer.ERROR_AUDIO)
            return
        }

        safe { listener.readyForSpeech(Bundle()) }
        safe { listener.beginningOfSpeech() }

        job = scope.launch {
            while (current === listener && recorder.isRecording && !finishing) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                if (heardSpeech && now - lastSoundAt >= SILENCE_MS) {
                    finish(listener)
                    break
                }
                if (now - startedAt >= MAX_MS) {
                    finish(listener)
                    break
                }
            }
        }
    }

    /** Har bir bo'lakda eng baland tovushni o'lchaymiz — jimlikni shu bilan sezamiz. */
    private fun onChunk(bytes: ByteArray, n: Int) {
        if (SystemClock.elapsedRealtime() - startedAt < SIGNAL_GUARD_MS) return

        var peak = 0
        var i = 0
        while (i + 1 < n) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            val a = if (s == Short.MIN_VALUE.toInt()) 32767 else if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        if (peak / 32768f > VOICE_PEAK) {
            heardSpeech = true
            lastSoundAt = SystemClock.elapsedRealtime()
        }
    }

    private fun finish(listener: Callback) {
        if (finishing) return
        finishing = true

        val raw = recorder.stop()
        Sounds.stop()

        val skip = Recorder.RATE * SIGNAL_SKIP_MS / 1000
        val audio = if (raw.size > skip) raw.copyOfRange(skip, raw.size) else FloatArray(0)

        safe { listener.endOfSpeech() }

        job = scope.launch {
            val text: String? = withContext(Dispatchers.Default) {
                try {
                    if (audio.size >= Recorder.RATE / 5) Recognizer.transcribe(audio) else ""
                } catch (_: Exception) {
                    null
                }
            }

            settle()

            if (text == null) {
                safeError(listener, SpeechRecognizer.ERROR_CLIENT)
                return@launch
            }
            if (text.isBlank()) {
                safeError(
                    listener,
                    if (heardSpeech) SpeechRecognizer.ERROR_NO_MATCH
                    else SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                )
                return@launch
            }

            val b = Bundle()
            b.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
            b.putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(1f))
            safe { listener.results(b) }
        }
    }

    // ---------- holat ----------

    private fun fail(listener: Callback, code: Int) {
        recorder.cancel()
        settle()
        safeError(listener, code)
    }

    private fun abort() {
        recorder.cancel()
        job?.cancel()
        job = null
        current = null
        busy = false
        finishing = false
    }

    private fun settle() {
        current = null
        busy = false
        finishing = false
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private fun safeError(listener: Callback, code: Int) {
        safe { listener.error(code) }
    }
}

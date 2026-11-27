package uz.ovoz.ime

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Suzuvchi «Ovoz» tugmasidan ochiladigan yozish oynasi.
 *
 * Gapiriladi, matn taniydi va oyna yopilgach shu matn oldingi ilovaning
 * faol maydoniga yoziladi. Internet kerak emas.
 */
class DictationActivity : Activity() {

    private companion object {
        const val SILENCE_MS = 1200L
        const val MAX_MS = 60_000L
        const val VOICE_PEAK = 0.02f
        const val SIGNAL_GUARD_MS = 300L
        const val SIGNAL_SKIP_MS = 250
        const val REQ_MIC = 3001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()

    private lateinit var statusView: TextView
    private lateinit var talkButton: Button
    private lateinit var cancelButton: Button

    private var recording = false
    private var busy = false
    private var heardSpeech = false
    private var lastSoundAt = 0L
    private var startedAt = 0L

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "Ovoz bilan yozish"
            textSize = 24f
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, dp(8))
        }

        statusView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.rgb(30, 30, 30))
            setPadding(0, 0, 0, dp(12))
            isFocusable = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        talkButton = bigButton("To'xtatish") { if (recording) stopAndPlace() else startTalk() }
        cancelButton = bigButton("Bekor qilish") { cancelAndClose() }

        root.addView(title)
        root.addView(statusView)
        root.addView(talkButton)
        root.addView(cancelButton)

        setContentView(ScrollView(this).apply { addView(root) })

        when {
            OvozAccessibilityService.instance == null ->
                say("Maxsus imkoniyatlar xizmati o'chgan. Ovoz ilovasini ochib, uni yoqing.")

            !hasMic() -> {
                say("Mikrofonga ruxsat kerak. Ruxsat oynasini ochaman.")
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }

            !ModelStore.isReady(this) ->
                say("Model yuklanmagan. Ovoz ilovasini ochib, modelni yuklang.")

            else -> startTalk()
        }
    }

    override fun onDestroy() {
        recorder.cancel()
        scope.cancel()
        OvozAccessibilityService.instance?.onDictationClosed()
        super.onDestroy()
    }

    private fun bigButton(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            contentDescription = label
            isAllCaps = false
            textSize = 20f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(84)
            ).also { it.topMargin = dp(10) }
            setOnClickListener { action() }
        }
    }

    private fun hasMic(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun say(message: String) {
        statusView.text = message
        statusView.announceForAccessibility(message)
    }

    // ---------- tugatish ----------

    private fun cancelAndClose() {
        recording = false
        recorder.cancel()
        finish()
    }

    // ---------- yozish ----------

    private fun startTalk() {
        if (busy || recording) return
        if (!hasMic()) {
            say("Avval mikrofonga ruxsat bering.")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!ModelStore.isReady(this)) {
            say("Model hali yuklanmagan. Ovoz ilovasini ochib, modelni yuklang.")
            return
        }

        busy = true
        talkButton.isEnabled = false
        say(if (Recognizer.isLoaded()) "Gapiring." else "Model yuklanmoqda, bir oz kuting.")

        scope.launch {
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
                    busy = false
                    talkButton.isEnabled = true
                    say("Model yuklanmadi. Ovoz ilovasini ochib qayta urinib ko'ring.")
                    return@launch
                }
            }
            beginCapture()
        }
    }

    private fun beginCapture() {
        startedAt = SystemClock.elapsedRealtime()
        lastSoundAt = startedAt
        heardSpeech = false

        Sounds.start()

        try {
            recorder.start { bytes, n -> onChunk(bytes, n) }
        } catch (_: Exception) {
            busy = false
            talkButton.isEnabled = true
            say("Mikrofon ochilmadi. Qayta urinib ko'ring.")
            return
        }

        recording = true
        busy = false
        talkButton.isEnabled = true
        talkButton.text = "To'xtatish"
        talkButton.contentDescription = "To'xtatish"
        say("Gapiring. Jim tursangiz o'zi to'xtaydi.")

        scope.launch {
            while (recording) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                if (heardSpeech && now - lastSoundAt >= SILENCE_MS) {
                    stopAndPlace()
                    break
                }
                if (now - startedAt >= MAX_MS) {
                    stopAndPlace()
                    break
                }
            }
        }
    }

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

    private fun stopAndPlace() {
        if (!recording) return
        recording = false
        talkButton.text = "Yozishni boshlash"
        talkButton.contentDescription = "Yozishni boshlash"

        val raw = recorder.stop()
        Sounds.stop()

        val skip = Recorder.RATE * SIGNAL_SKIP_MS / 1000
        val audio = if (raw.size > skip) raw.copyOfRange(skip, raw.size) else FloatArray(0)

        if (audio.size < Recorder.RATE / 5) {
            say("Ovoz eshitilmadi. Yana urinib ko'ring.")
            return
        }

        busy = true
        say("Tanish bajarilmoqda.")

        scope.launch {
            val text = withContext(Dispatchers.Default) {
                try {
                    Recognizer.transcribe(audio)
                } catch (_: Exception) {
                    null
                }
            }
            busy = false

            when {
                text == null -> say("Xato yuz berdi. Qayta urinib ko'ring.")

                text.isBlank() -> say(
                    if (heardSpeech) "Gap tanilmadi. Aniqroq gapirib ko'ring."
                    else "Ovoz eshitilmadi. Yana urinib ko'ring."
                )

                else -> place(text)
            }
        }
    }

    /** Oynani yopamiz, matnni esa xizmat orqali oldingi ilovaga yozamiz. */
    private fun place(text: String) {
        val service = OvozAccessibilityService.instance
        if (service == null) {
            say("Xizmat o'chgan. Matn: $text")
            return
        }

        finish()
        service.insertText(text) { }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (ModelStore.isReady(this)) startTalk() else say("Ruxsat berildi. Endi modelni yuklang.")
            } else {
                say("Ruxsat berilmadi. Ovoz ilovasini ochib, mikrofonga ruxsat bering.")
            }
        }
    }
}

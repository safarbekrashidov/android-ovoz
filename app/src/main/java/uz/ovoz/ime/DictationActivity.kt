package uz.ovoz.ime

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
 * Qo'lda yozib berish: bitta katta tugma, gapirasiz, matn ekranda chiqadi
 * va o'zi buferga ko'chiriladi.
 *
 * Bu yo'l tizim sozlamalarini talab qilmaydi — shuning uchun Samsung kabi
 * nutq xizmatini tanlash sahifasini yashirgan telefonlarda ham ishlaydi.
 */
class DictationActivity : Activity() {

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

        const val REQ_MIC = 2001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()

    private lateinit var statusView: TextView
    private lateinit var resultView: TextView
    private lateinit var talkButton: Button
    private lateinit var copyButton: Button
    private lateinit var clearButton: Button

    private var recording = false
    private var busy = false
    private var heardSpeech = false
    private var lastSoundAt = 0L
    private var startedAt = 0L
    private var clipText = ""

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "Yozib berish"
            textSize = 26f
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

        resultView = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, dp(12))
            isFocusable = true
            setTextIsSelectable(true)
            minHeight = dp(120)
        }

        talkButton = bigButton("Yozishni boshlash") { toggleTalk() }
        copyButton = bigButton("Matnni nusxalash") { copyText() }
        clearButton = bigButton("Tozalash") { clearText() }

        root.addView(title)
        root.addView(statusView)
        root.addView(talkButton)
        root.addView(resultView)
        root.addView(copyButton)
        root.addView(clearButton)

        setContentView(ScrollView(this).apply { addView(root) })
        say("Tayyor. Yozishni boshlash tugmasini bosing va gapiring.")
    }

    override fun onDestroy() {
        recorder.cancel()
        scope.cancel()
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

    // ---------- yozish ----------

    private fun toggleTalk() {
        if (recording) stopAndTranscribe() else startTalk()
    }

    private fun startTalk() {
        if (busy) return
        if (!hasMic()) {
            say("Avval mikrofonga ruxsat bering.")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!ModelStore.isReady(this)) {
            say("Model hali yuklanmagan. Orqaga qaytib, ikkinchi qadamni bajaring.")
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
                    say("Model yuklanmadi. Orqaga qaytib, qayta urinib ko'ring.")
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
                    stopAndTranscribe()
                    break
                }
                if (now - startedAt >= MAX_MS) {
                    stopAndTranscribe()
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

    private fun stopAndTranscribe() {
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
                else -> {
                    clipText = if (clipText.isEmpty()) text else clipText + "\n" + text
                    resultView.text = clipText
                    copyToClipboard(clipText)
                    say("Tayyor. $text Matn buferga ko'chirildi.")
                }
            }
        }
    }

    // ---------- matn ----------

    private fun copyToClipboard(value: String) {
        if (value.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ovoz matni", value))
    }

    private fun copyText() {
        if (clipText.isEmpty()) {
            say("Hozircha matn yo'q. Avval gapirib yozing.")
            return
        }
        copyToClipboard(clipText)
        say("Nusxalandi. Kerakli ilovada matn maydonini bosib, Qo'yish ni tanlang.")
    }

    private fun clearText() {
        clipText = ""
        resultView.text = ""
        say("Tozalandi.")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                say("Ruxsat berildi. Yozishni boshlash tugmasini bosing.")
            } else {
                say("Ruxsat berilmadi. Sozlamalardan mikrofonga ruxsat bering.")
            }
        }
    }
}

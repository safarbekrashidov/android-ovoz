package uz.ovoz.ime

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ovozli klaviatura: istalgan matn maydonida chiqadi, bitta katta tugma
 * bilan gapirib yozadi va matnni to'g'ridan-to'g'ri maydonga qo'yadi.
 *
 * Tizim sozlamalarida Braille klaviaturalarining yonida turadi va yoqib
 * o'chiriladi — birinchi versiyada bo'lgani kabi.
 */
class OvozImeService : InputMethodService() {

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

    private var statusView: TextView? = null
    private var talkButton: Button? = null

    private var recording = false
    private var busy = false
    private var heardSpeech = false
    private var lastSoundAt = 0L
    private var startedAt = 0L

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- ko'rinish ----------

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.rgb(240, 240, 240))
        }

        statusView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(30, 30, 30))
            isFocusable = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = dp(6) }
        }

        talkButton = Button(this).apply {
            text = "Yozishni boshlash"
            contentDescription = "Yozishni boshlash"
            isAllCaps = false
            textSize = 20f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(84)
            ).also { it.bottomMargin = dp(6) }
            setOnClickListener { if (recording) stopAndTranscribe() else startTalk() }
        }

        val smallRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        smallRow.addView(smallButton("O'chirish") { sendKey(KeyEvent.KEYCODE_DEL) })
        smallRow.addView(smallButton("Bo'sh joy") { currentInputConnection?.commitText(" ", 1) })
        smallRow.addView(smallButton("Yuborish") { sendDefaultEditorAction(true) })

        val otherRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        otherRow.addView(smallButton("Boshqa klaviatura") { showPicker() })
        otherRow.addView(smallButton("Yashirish") { requestHideSelf(0) })

        root.addView(statusView)
        root.addView(talkButton)
        root.addView(smallRow)
        root.addView(otherRow)
        return root
    }

    private fun smallButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            contentDescription = label
            isAllCaps = false
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).also { it.marginEnd = dp(4) }
            setOnClickListener { action() }
        }

    private fun say(message: String) {
        statusView?.text = message
        statusView?.announceForAccessibility(message)
    }

    // ---------- hayot davri ----------

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        resetIdle()
        if (!ModelStore.isReady(this)) {
            say("Model yuklanmagan. Ilovaga kirib, ikkinchi qadamni bajaring.")
        } else if (!hasMic()) {
            say("Mikrofonga ruxsat yo'q. Ilovaga kirib, birinchi qadamni bajaring.")
        } else {
            say("Tayyor. Yozishni boshlash tugmasini bosing.")
        }
    }

    override fun onFinishInput() {
        cancelRecording()
        super.onFinishInput()
    }

    override fun onWindowHidden() {
        cancelRecording()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        scope.cancel()
        recorder.cancel()
        super.onDestroy()
    }

    private fun resetIdle() {
        recording = false
        busy = false
        heardSpeech = false
        talkButton?.text = "Yozishni boshlash"
        talkButton?.contentDescription = "Yozishni boshlash"
    }

    private fun cancelRecording() {
        if (recording) {
            recording = false
            recorder.cancel()
            Sounds.stop()
        }
        resetIdle()
    }

    // ---------- yozish ----------

    private fun hasMic(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openSetup() {
        try {
            startActivity(
                Intent(this, SetupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    private fun startTalk() {
        if (busy) return
        if (!hasMic()) {
            say("Mikrofonga ruxsat yo'q. Ilovaga kirib, birinchi qadamni bajaring.")
            openSetup()
            return
        }
        if (!ModelStore.isReady(this)) {
            say("Model yuklanmagan. Ilovaga kirib, ikkinchi qadamni bajaring.")
            openSetup()
            return
        }

        busy = true
        talkButton?.isEnabled = false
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
                    talkButton?.isEnabled = true
                    say("Model yuklanmadi. Qayta urinib ko'ring.")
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
            talkButton?.isEnabled = true
            say("Mikrofon ochilmadi. Qayta urinib ko'ring.")
            return
        }

        recording = true
        busy = false
        talkButton?.isEnabled = true
        talkButton?.text = "To'xtatish"
        talkButton?.contentDescription = "To'xtatish"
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
        talkButton?.text = "Yozishni boshlash"
        talkButton?.contentDescription = "Yozishni boshlash"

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
                    val ic = currentInputConnection
                    if (ic == null) {
                        say("Matn maydoni topilmadi.")
                    } else {
                        ic.commitText(text, 1)
                        say("Yozildi.")
                    }
                }
            }
        }
    }

    // ---------- kichik tugmalar ----------

    private fun sendKey(code: Int) {
        val ic = currentInputConnection ?: return
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun showPicker() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        } catch (_: Exception) {
        }
    }
}

package uz.ovoz.ime

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bitta katta «Yozish» tugmasi bo'lgan klaviatura. Ekran o'quvchi (TalkBack)
 * uchun qulay: hamma narsa ovoz bilan e'lon qilinadi.
 */
class OvozIme : InputMethodService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()

    private var rootView: View? = null
    private var statusView: TextView? = null
    private var actionButton: Button? = null

    @Volatile
    private var busy = false

    @Volatile
    private var modelReady = false

    private var warnedNoModel = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            if (ModelStore.isReady(this@OvozIme)) {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        Recognizer.load(applicationContext)
                        true
                    } catch (e: Exception) {
                        false
                    }
                }
                modelReady = ok
            }
        }
    }

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.rgb(242, 242, 242))
        }

        val status = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.rgb(20, 20, 20))
            setPadding(dp(4), dp(4), dp(4), dp(8))
            text = "Ovoz tayyor. Yozish tugmasini bosing."
        }

        val big = Button(this).apply {
            textSize = 27f
            isAllCaps = false
            text = "Yozish"
            contentDescription = "Yozish. Ovoz yozishni boshlaydi."
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(104)
            )
            setOnClickListener { onAction() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        row.addView(smallButton("Bo'sh joy") { pressSpace() })
        row.addView(smallButton("O'chirish") { pressDelete() })
        row.addView(smallButton("Qator") { pressEnter() })

        root.addView(status)
        root.addView(big)
        root.addView(row)

        rootView = root
        statusView = status
        actionButton = big

        if (!ModelStore.isReady(this)) {
            say("Model hali yuklanmagan. Ovoz ilovasini ochib modelni yuklang.")
        }

        return root
    }

    private fun smallButton(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            contentDescription = label
            isAllCaps = false
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, dp(62), 1f)
            setOnClickListener { action() }
        }
    }

    override fun onStartInputView(info: android.view.inputmethod.EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!ModelStore.isReady(this) && !warnedNoModel) {
            warnedNoModel = true
            say("Model yuklanmagan. Ovoz ilovasini ochib modelni yuklang.")
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (recorder.isRecording) recorder.cancel()
        resetIdle("Ovoz tayyor. Yozish tugmasini bosing.")
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        recorder.cancel()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- tugmalar ----------

    private fun onAction() {
        if (busy) {
            say("Kuting, matnga aylantirilmoqda.")
            return
        }
        if (recorder.isRecording) stopAndTranscribe() else startRecording()
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            say("Mikrofon ruxsati yo'q. Ovoz ilovasini ochib ruxsat bering.")
            return
        }
        Sounds.start()
        try {
            recorder.start()
        } catch (e: Exception) {
            say("Mikrofon ochilmadi. Qayta urinib ko'ring.")
            return
        }
        actionButton?.text = "To'xtatish"
        actionButton?.contentDescription = "To'xtatish. Yozuvni tugatadi."
        say("Yozilmoqda. Gapiring. Tayyor bo'lgach To'xtatish tugmasini bosing.")
    }

    private fun stopAndTranscribe() {
        val raw = recorder.stop()
        Sounds.stop()

        // Boshlanish signali yozuvga tushmasin.
        val skip = Recorder.RATE / 4
        val audio = if (raw.size > skip) raw.copyOfRange(skip, raw.size) else FloatArray(0)

        actionButton?.text = "Yozish"
        actionButton?.contentDescription = "Yozish. Ovoz yozishni boshlaydi."

        if (audio.size < Recorder.RATE / 5) {
            say("Ovoz juda qisqa. Qaytadan yozing.")
            return
        }

        busy = true
        actionButton?.isEnabled = false
        actionButton?.text = "Kuting…"
        say("Matnga aylantirilmoqda.")

        scope.launch {
            try {
                if (!modelReady) {
                    say("Model yuklanmoqda, bir necha soniya kuting.")
                    val ok = withContext(Dispatchers.IO) {
                        try {
                            Recognizer.load(applicationContext)
                            true
                        } catch (e: Exception) {
                            false
                        }
                    }
                    modelReady = ok
                    if (!ok) {
                        say("Model yuklanmadi. Ovoz ilovasini ochib modelni yuklang.")
                        return@launch
                    }
                }

                val text = withContext(Dispatchers.IO) { Recognizer.transcribe(audio) }
                if (text.isBlank()) {
                    say("Ovoz tushunilmadi. Qaytadan yozing.")
                } else {
                    val ic = currentInputConnection
                    if (ic == null) {
                        say("Matn maydoni topilmadi.")
                    } else {
                        ic.commitText(text, 1)
                        ic.commitText(" ", 1)
                        say("Yozildi. $text")
                    }
                }
            } catch (e: Exception) {
                say("Xato: ${e.message ?: "noma'lum"}. Qayta urinib ko'ring.")
            } finally {
                busy = false
                actionButton?.isEnabled = true
                actionButton?.text = "Yozish"
                actionButton?.contentDescription = "Yozish. Ovoz yozishni boshlaydi."
            }
        }
    }

    private fun pressSpace() {
        currentInputConnection?.commitText(" ", 1)
    }

    private fun pressDelete() {
        val ic: InputConnection = currentInputConnection ?: return
        ic.deleteSurroundingText(1, 0)
    }

    private fun pressEnter() {
        val ic: InputConnection = currentInputConnection ?: return
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    // ---------- yordamchi ----------

    private fun resetIdle(message: String) {
        actionButton?.isEnabled = true
        actionButton?.text = "Yozish"
        actionButton?.contentDescription = "Yozish. Ovoz yozishni boshlaydi."
        statusView?.text = message
    }

    private fun say(message: String) {
        statusView?.text = message
        val v = rootView ?: statusView
        if (v != null) {
            if (Build.VERSION.SDK_INT >= 16) {
                v.announceForAccessibility(message)
            }
        }
    }
}

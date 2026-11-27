package uz.ovoz.ime

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast

/**
 * «Maxsus imkoniyatlar» xizmati.
 *
 * Vazifasi ikkita: ekranga suzuvchi «Ovoz» tugmasini qo'yish va tanilgan
 * matnni faol matn maydoniga yozish. Xizmat yoqilganda telefon sozlamalarida
 * o'chirib-yoqiladigan qator paydo bo'ladi.
 */
class OvozAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: OvozAccessibilityService? = null
            private set

        /**
         * Matn shu qadar kechikish bilan yoziladi: yozish oynasi yopilib,
         * oldingi ilova qayta ko'rinishga ulgursin.
         */
        private const val INSERT_DELAY_MS = 800L
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var button: TextView? = null

    /** Tugma bosilganda faol bo'lgan matn maydoni. */
    private var target: AccessibilityNodeInfo? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- hayot davri ----------

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        // Telefon ichidagi STT serveri: http://127.0.0.1:8765
        LocalSttServer.start(this)

        if (Settings.canDrawOverlays(this)) {
            showButton()
            toast("Ovoz tayyor. Ekrandagi «Ovoz» tugmasini bosing.")
        } else {
            toast("Xizmat yoqildi, lekin «Ustiga chizish» ruxsati kerak. Ovoz ilovasini oching.")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Hodisalarni kuzatmaymiz — faqat so'rov bo'yicha ishlaymiz.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        releaseTarget()
        hideButton()
        LocalSttServer.stop()
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        releaseTarget()
        hideButton()
        LocalSttServer.stop()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- suzuvchi tugma ----------

    private fun showButton() {
        if (button != null || !Settings.canDrawOverlays(this)) return

        val b = TextView(this).apply {
            text = "Ovoz"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "Ovoz bilan yozish"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(20, 90, 200))
                setStroke(dp(2), Color.WHITE)
            }
            setOnClickListener { startDictation() }
        }

        val lp = WindowManager.LayoutParams(
            dp(88), dp(88),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(6)
        }

        try {
            val manager = getSystemService(WINDOW_SERVICE) as WindowManager
            manager.addView(b, lp)
            wm = manager
            button = b
        } catch (_: Exception) {
            button = null
            wm = null
        }
    }

    private fun hideButton() {
        val b = button ?: return
        button = null
        try {
            wm?.removeView(b)
        } catch (_: Exception) {
        }
        wm = null
    }

    fun setButtonVisible(visible: Boolean) {
        if (visible) showButton() else hideButton()
    }

    // ---------- yozish ----------

    private fun startDictation() {
        target = focusedEditable()
        hideButton()

        val intent = Intent(this, DictationActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        )
        try {
            startActivity(intent)
        } catch (_: Exception) {
            showButton()
            toast("Ovoz oynasini ochib bo'lmadi.")
        }
    }

    /** Yozish oynasi yopilganda tugmani qaytarish. */
    fun onDictationClosed() {
        setButtonVisible(true)
    }

    /**
     * Tanilgan matnni maydonga qo'yadi. `done` — natija: yozildimi.
     */
    fun insertText(text: String, done: (Boolean) -> Unit) {
        main.postDelayed({
            var ok = false

            val fresh = focusedEditable()
            if (fresh != null) ok = writeInto(fresh, text)

            if (!ok) ok = writeInto(target, text)

            if (!ok) copyToClipboard(text)

            releaseTarget()
            if (!ok) toast("Matn maydoni topilmadi. Matn nusxalandi.")
            done(ok)
        }, INSERT_DELAY_MS)
    }

    private fun writeInto(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        if (!node.isEditable || node.isPassword) return false
        if (!node.refresh()) return false

        val old = node.text?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        val base = if (old == hint) "" else old

        val merged = when {
            base.isEmpty() -> text
            base.last().isWhitespace() -> base + text
            else -> "$base $text"
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true

        // Zaxira yo'l: matnni vaqtincha xotiraga qo'yib, «qo'yish» buyrug'i bilan yozamiz.
        if (!copyToClipboard(text)) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true

        // Maydon matnni o'zi qabul qilmadi — foydalanuvchi qo'lda qo'yadi.
        return false
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        return try {
            val root = rootInActiveWindow ?: return null
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            if (focused.isEditable) focused else null
        } catch (_: Exception) {
            null
        }
    }

    private fun copyToClipboard(text: String): Boolean {
        return try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Ovoz", text))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun releaseTarget() {
        target = null
    }

    private fun toast(message: String) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }
}

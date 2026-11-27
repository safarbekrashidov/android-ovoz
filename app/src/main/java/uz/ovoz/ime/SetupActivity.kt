package uz.ovoz.ime

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Faqat ikkita ish: mikrofonga ruxsat va modelni yuklab olish.
 * Boshqa sozlash qadamlari yo'q — xizmat o'zi tizimga ro'yxatdan o'tgan.
 */
class SetupActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusView: TextView
    private lateinit var permButton: Button
    private lateinit var modelButton: Button

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "Ovoz"
            textSize = 26f
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, dp(12))
        }

        statusView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.rgb(30, 30, 30))
            setPadding(0, 0, 0, dp(16))
            isFocusable = true
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        permButton = bigButton("Mikrofonga ruxsat") { askPermission() }
        modelButton = bigButton("Modelni yuklash (233 MB)") { downloadModel() }

        root.addView(title)
        root.addView(statusView)
        root.addView(permButton)
        root.addView(modelButton)

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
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
            ).also { it.topMargin = dp(12) }
            setOnClickListener { action() }
        }
    }

    private fun hasMic(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val mic = if (hasMic()) "bor" else "yo'q"
        val model = if (ModelStore.isReady(this)) "tayyor" else "yuklanmagan"
        statusView.text = "Mikrofon ruxsati: $mic. Model: $model."
    }

    private fun announce(message: String) {
        statusView.text = message
        statusView.announceForAccessibility(message)
    }

    private fun askPermission() {
        if (hasMic()) {
            announce("Mikrofon ruxsati allaqachon bor.")
            return
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                announce("Mikrofon ruxsati berildi.")
            } else {
                announce("Mikrofon ruxsati berilmadi. Sozlamalardan ruxsat bering.")
            }
            refresh()
        }
    }

    private fun downloadModel() {
        if (ModelStore.isReady(this)) {
            announce("Model allaqachon yuklangan.")
            return
        }
        modelButton.isEnabled = false
        announce("Model yuklanmoqda. Internet uzilmasin.")

        scope.launch {
            var announced = -1
            try {
                withContext(Dispatchers.IO) {
                    ModelStore.download(applicationContext) { pct ->
                        runOnUiThread {
                            statusView.text = "Model yuklanmoqda: $pct foiz"
                            val step = pct / 10
                            if (step != announced) {
                                announced = step
                                statusView.announceForAccessibility("$pct foiz")
                            }
                        }
                    }
                }
                announce("Model yuklandi. Endi ilova nutq tanish uchun tayyor.")
            } catch (e: Exception) {
                announce("Model yuklanmadi: ${e.message ?: "noma'lum xato"}. Internetni tekshirib qayta urinib ko'ring.")
            }
            modelButton.isEnabled = true
            refresh()
        }
    }

    companion object {
        private const val REQ_MIC = 3001
    }
}

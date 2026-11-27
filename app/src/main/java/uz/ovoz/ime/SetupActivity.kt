package uz.ovoz.ime

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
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
 * Ilovaning ochilish sahifasi.
 *
 * To'rt qadam: mikrofonga ruxsat, modelni yuklab olish, «Maxsus imkoniyatlar»
 * xizmatini yoqish va «Ustiga chizish» ruxsati. Oxirgi ikkitasi suzuvchi
 * «Ovoz» tugmasi ishlashi uchun kerak.
 */
class SetupActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusView: TextView
    private lateinit var permButton: Button
    private lateinit var modelButton: Button
    private lateinit var serviceButton: Button
    private lateinit var overlayButton: Button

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
        serviceButton = bigButton("Maxsus imkoniyatlar xizmatini yoqish") { openServiceSettings() }
        overlayButton = bigButton("Ustiga chizish ruxsati") { openOverlaySettings() }

        root.addView(title)
        root.addView(statusView)
        root.addView(permButton)
        root.addView(modelButton)
        root.addView(serviceButton)
        root.addView(overlayButton)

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

    /** Xizmat telefon sozlamalarida yoqilganmi. */
    private fun isServiceEnabled(): Boolean {
        val expected = ComponentName(this, OvozAccessibilityService::class.java)
            .flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun canOverlay(): Boolean = Settings.canDrawOverlays(this)

    private fun refresh() {
        val mic = if (hasMic()) "bor" else "yo'q"
        val model = if (ModelStore.isReady(this)) "tayyor" else "yuklanmagan"
        val svc = if (isServiceEnabled()) "yoqilgan" else "o'chirilgan"
        val over = if (canOverlay()) "bor" else "yo'q"
        val srv = if (LocalSttServer.isRunning()) "yoqilgan" else "o'chirilgan"
        statusView.text =
            "Mikrofon: $mic. Model: $model. Xizmat: $svc. Ustiga chizish: $over. " +
                "Server 127.0.0.1:${LocalSttServer.PORT}: $srv."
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

    private fun openServiceSettings() {
        announce("Sozlamalardan «Ovoz» xizmatini topib yoqing.")
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            announce("Sozlamalar ochilmadi. Telefon sozlamalaridan «Maxsus imkoniyatlar» bo'limini toping.")
        }
    }

    private fun openOverlaySettings() {
        if (canOverlay()) {
            announce("Ustiga chizish ruxsati allaqachon bor.")
            return
        }
        announce("Sozlamalardan «Ustiga chizish» ruxsatini bering.")
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            announce("Sozlamalar ochilmadi. Telefon sozlamalaridan ruxsatni qo'lda bering.")
        }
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

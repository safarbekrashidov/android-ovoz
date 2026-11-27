package uz.ovoz.ime

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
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
 * Sozlash: mikrofonga ruxsat, modelni yuklash, nutq xizmatini tanlash va
 * ovozli klaviaturani yoqish. Ilovada ikkalasi bor: nutqni tanish xizmati ham,
 * klaviatura ham. Hamma qadam ekran o'quvchi bilan aytiladi.
 */
class SetupActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var statusView: TextView
    private lateinit var dictationButton: Button
    private lateinit var imeButton: Button
    private lateinit var permButton: Button
    private lateinit var modelButton: Button
    private lateinit var voiceButton: Button
    private lateinit var checkButton: Button
    private lateinit var copyButton: Button

    /** Oxirgi tekshiruv hisoboti — nusxalash tugmasi uchun. */
    private var lastReport: String = ""

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "Ovoz — nutq xizmati"
            textSize = 26f
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, dp(12))
        }

        statusView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.rgb(30, 30, 30))
            setPadding(0, 0, 0, dp(16))
            isFocusable = true
        }

        dictationButton = bigButton("Yozib berish — gapirib matn kiritish") { openDictation() }
        imeButton = bigButton("Ovoz klaviaturasini yoqish") { openKeyboardSetup() }
        permButton = bigButton("1. Mikrofonga ruxsat") { askPermission() }
        modelButton = bigButton("2. Modelni yuklash (233 MB)") { downloadModel() }
        voiceButton = bigButton("3. Nutq xizmatini tanlash") { openVoiceSettings() }
        checkButton = bigButton("4. Tekshirish") { runCheck() }
        copyButton = bigButton("5. Hisobotni nusxalash") { copyReport() }

        root.addView(title)
        root.addView(statusView)
        root.addView(dictationButton)
        root.addView(imeButton)
        root.addView(permButton)
        root.addView(modelButton)
        root.addView(voiceButton)
        root.addView(checkButton)
        root.addView(copyButton)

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
            ).also { it.topMargin = dp(10) }
            setOnClickListener { action() }
        }
    }

    private fun hasMic(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---- Ovozli klaviatura: yoqilganmi, tanlanganmi ----

    private fun imeId(): String = packageName + "/" + OvozImeService::class.java.name

    private fun imeEnabled(): Boolean = try {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.enabledInputMethodList.any { it.id == imeId() }
    } catch (_: Exception) {
        false
    }

    private fun currentIme(): String = try {
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun imeCurrent(): Boolean = currentIme() == imeId()

    /**
     * Birinchi bosishda klaviaturalar ro'yxatini ochamiz — u yerda Ovoz ni
     * yoqish mumkin. Yoqilgan bo'lsa, tanlash oynasini ochamiz.
     */
    private fun openKeyboardSetup() {
        if (imeEnabled()) {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
                announce("Klaviatura tanlash oynasi ochildi. Ro'yxatdan Ovoz ni tanlang.")
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            announce("Klaviaturalar ro'yxati ochildi. Ro'yxatdan Ovoz ni topib yoqing.")
            return
        } catch (_: Exception) {
        }
        try {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            announce(
                "Sozlamalar ochildi. Til va kiritish, Klaviatura ro'yxati — " +
                    "shu yerdan Ovoz ni yoqing."
            )
        } catch (_: Exception) {
            announce("Klaviatura sozlamalarini ochib bo'lmadi.")
        }
    }

    /** Tizimda hozir qaysi nutqni tanish xizmati tanlangan. */
    private fun currentService(): String =
        try {
            Settings.Secure.getString(contentResolver, "voice_recognition_service") ?: ""
        } catch (_: Exception) {
            ""
        }

    private fun refresh() {
        val mic = hasMic()
        val model = ModelStore.isReady(this)

        permButton.text = if (mic) "1. Mikrofon ruxsati berildi" else "1. Mikrofonga ruxsat"
        permButton.isEnabled = !mic

        modelButton.text = if (model) "2. Model yuklangan" else "2. Modelni yuklash (233 MB)"
        modelButton.isEnabled = !model

        val current = currentService()
        voiceButton.text = when {
            current.startsWith(packageName) -> "3. Tizimda Ovoz tanlangan"
            current.isNotEmpty() -> "3. Nutq xizmatini tanlash (hozir boshqa xizmat)"
            else -> "3. Nutq xizmatini tanlash"
        }

        val imeOn = imeEnabled()
        val imeCur = imeCurrent()
        imeButton.text = when {
            imeCur -> "Ovoz klaviaturasi yoqilgan va tanlangan"
            imeOn -> "Ovoz klaviaturasini tanlash"
            else -> "Ovoz klaviaturasini yoqish"
        }

        val step = when {
            !mic -> "Birinchi qadam: mikrofonga ruxsat bering."
            !model -> "Ikkinchi qadam: modelni yuklang. Bu 233 megabayt, bir marta."
            imeCur ->
                "Tayyor. Ovoz hozir klaviatura sifatida tanlangan. Har qanday matn maydonida ovozli klaviatura chiqadi."
            current.startsWith(packageName) ->
                "Tayyor. Tizimda Ovoz nutq xizmati sifatida tanlangan. Istalgan ilovadagi mikrofon tugmasi Ovoz orqali yozadi."
            else ->
                "Uchinchi qadam. Ovoz klaviaturasini yoqish tugmasi bilan ilovani " +
                    "klaviatura ro'yxatidan yoqing — u Braille klaviaturalarining yonida turadi. " +
                    "Endi ilova tizimning nutq so'roviga ham javob beradi. " +
                    "Boshqa yo'l: Yozib berish tugmasi."
        }
        statusView.text = step
    }

    private fun announce(message: String) {
        statusView.text = message
        statusView.announceForAccessibility(message)
    }

    private fun askPermission() {
        if (hasMic()) {
            announce("Mikrofon ruxsati allaqachon berilgan.")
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
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                announce("Ruxsat berildi. Endi modelni yuklang.")
            } else {
                announce("Ruxsat berilmadi. Sozlamalardan ruxsat bering.")
            }
            refresh()
        }
    }

    private fun downloadModel() {
        if (ModelStore.isReady(this)) {
            announce("Model allaqachon yuklangan.")
            refresh()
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
                announce("Model yuklandi. Endi nutq xizmatini tanlang.")
            } catch (e: Exception) {
                announce("Model yuklanmadi: ${e.message ?: "noma'lum xato"}. Internetni tekshirib qayta urinib ko'ring.")
            }
            refresh()
        }
    }

    private fun openDictation() {
        try {
            startActivity(Intent(this, DictationActivity::class.java))
        } catch (_: Exception) {
            announce("Yozib berish ekranini ochib bo'lmadi.")
        }
    }

    /**
     * Nutq xizmatini tanlash sahifasi ba'zi telefonlarda (Samsung) sozlash
     * ro'yxatidan olib tashlangan, lekin sahifaning o'zi tizimda qolgan
     * bo'lishi mumkin. Shuning uchun ma'lum manzillarni to'g'ridan-to'g'ri
     * urinib ko'ramiz.
     */
    private fun hiddenVoicePages(): List<ComponentName> = listOf(
        "com.android.settings/.Settings\$VoiceInputSettingsActivity",
        "com.android.settings/.Settings\$VoiceInputOutputSettingsActivity",
        "com.android.settings/.Settings\$SpeechInputSettingsActivity",
        "com.android.settings/.VoiceInputSettingsActivity",
        "com.samsung.android.settings/.Settings\$VoiceInputSettingsActivity"
    ).map { s ->
        val cut = s.indexOf('/')
        val pkg = s.substring(0, cut)
        ComponentName(pkg, pkg + s.substring(cut))
    }

    /** Mavjud yashirin sahifaning nomi; yo'q bo'lsa bo'sh satr. */
    private fun hiddenPageStatus(): String {
        for (comp in hiddenVoicePages()) {
            try {
                packageManager.getActivityInfo(comp, 0)
                return comp.className
            } catch (_: Exception) {
            }
        }
        return ""
    }

    private fun openHiddenVoicePage(): Boolean {
        for (comp in hiddenVoicePages()) {
            try {
                packageManager.getActivityInfo(comp, 0)
                startActivity(Intent().setComponent(comp))
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    /**
     * Tizim sozlamasini to'g'ridan-to'g'ri yozib ko'ramiz: ba'zi telefonlarda
     * ilovaga shu ruxsat berilgan bo'ladi. Yozilganini qayta o'qib
     * tekshiramiz — yolg'on «bo'ldi» demaslik uchun.
     */
    private fun trySetDefault(): Boolean = try {
        val id = packageName + "/" + OvozSpeechService::class.java.name
        Settings.Secure.putString(contentResolver, "voice_recognition_service", id)
        Settings.Secure.getString(contentResolver, "voice_recognition_service") == id
    } catch (_: Exception) {
        false
    }

    /** Ilova tizimning odatiy «nutqni tani» so'roviga javob beradimi. */
    private fun recognizeWindow(): Boolean = try {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).setPackage(packageName)
        packageManager.resolveActivity(intent, 0) != null
    } catch (_: Exception) {
        false
    }

    private fun openVoiceSettings() {
        if (trySetDefault()) {
            announce("Tayyor. Ovoz tizimda nutq xizmati sifatida tanlandi.")
            refresh()
            return
        }
        if (openHiddenVoicePage()) {
            announce("Nutq xizmati sahifasi ochildi. Ro'yxatdan Ovoz ni tanlang.")
            return
        }

        // Ba'zi telefonlarda "android.settings.VOICE_INPUT_SETTINGS" manzili
        // nutqni tanish ro'yxati o'rniga raqamli yordamchi (Assistant)
        // sahifasini ochadi. Shuning uchun avval manzil qayerga olib borishini
        // tekshiramiz, keyin ochamiz.
        val voiceIntent = Intent("android.settings.VOICE_INPUT_SETTINGS")
        if (!opensAssistant(voiceIntent)) {
            try {
                startActivity(voiceIntent)
                announce("Sozlamalar ochildi. Nutqni tanish xizmati ro'yxatidan Ovoz ni tanlang.")
                return
            } catch (_: Exception) {
            }
        }
        openMainSettings()
    }

    /** Manzil raqamli yordamchi sahifasiga olib boradimi? */
    private fun opensAssistant(intent: Intent): Boolean {
        return try {
            val info = packageManager.resolveActivity(intent, 0)?.activityInfo ?: return false
            val name = (info.packageName + " " + info.name).lowercase()
            name.contains("assistant") || name.contains("quicksearch") || name.contains("velvet")
        } catch (_: Exception) {
            false
        }
    }

    private fun openMainSettings() {
        try {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            announce(
                "Telefon sozlamalari ochildi. Tizim, Tillar va kiritish, Nutq kiritish, " +
                    "Nutqni tanish xizmati — shu tartibda kiring. Agar ro'yxatda Ovoz " +
                    "ko'rinmasa, bu telefon tanlash sahifasini yashirgan: unda Ovoz " +
                    "klaviaturasi yoki tizimning nutq so'rovi orqali ishlaydi."
            )
        } catch (_: Exception) {
            announce("Sozlamalarni ochib bo'lmadi. Telefon sozlamalarida Til va kiritish bo'limiga kiring.")
        }
    }


    // ---- Tekshiruv: tizim Ovoz ni nutq xizmati sifatida ko'ryaptimi ----

    private fun runCheck() {
        val full = StringBuilder()
        val spoken = StringBuilder()

        val pi = try {
            packageManager.getPackageInfo(packageName, 0)
        } catch (_: Exception) {
            null
        }
        val ver = pi?.versionName ?: "noma'lum"
        val code = when {
            pi == null -> 0L
            Build.VERSION.SDK_INT >= 28 -> pi.longVersionCode
            else -> pi.versionCode.toLong()
        }
        full.append("Versiya: ").append(ver).append(" (").append(code).append(")\n")
        spoken.append("Versiya ").append(ver).append(". ")

        val found = ArrayList<String>()
        try {
            val services = packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE),
                PackageManager.GET_META_DATA
            )
            for (ri in services) {
                val si = ri.serviceInfo ?: continue
                found.add(si.packageName + "/" + si.name)
            }
        } catch (_: Exception) {
        }

        val mine = found.any { it.startsWith(packageName + "/") }
        full.append("Tizimdagi nutq xizmatlari: ").append(found.size).append("\n")
        full.append("Ovoz ro'yxatda: ").append(if (mine) "bor" else "YO'Q").append("\n")
        for (c in found) full.append(" - ").append(c).append("\n")
        spoken.append("Tizimda ").append(found.size).append(" ta nutq xizmati. Ovoz ro'yxatda: ")
            .append(if (mine) "bor" else "yo'q").append(". ")

        try {
            val si = packageManager.getServiceInfo(
                ComponentName(packageName, OvozSpeechService::class.java.name), 0
            )
            full.append("Ovoz komponenti: ochiq=").append(si.exported)
                .append(", yoqilgan=").append(si.enabled)
                .append(", ruxsat=").append(si.permission ?: "yo'q").append("\n")
        } catch (e: Exception) {
            full.append("Ovoz komponenti topilmadi: ").append(e.message ?: "xato").append("\n")
            spoken.append("Ovoz komponenti topilmadi. ")
        }

        val canRecognize = try {
            SpeechRecognizer.isRecognitionAvailable(this)
        } catch (_: Exception) {
            false
        }
        full.append("Tizimda nutqni tanish mavjud: ")
            .append(if (canRecognize) "ha" else "yo'q").append("\n")

        val voiceWindow = recognizeWindow()
        full.append("Nutq so'rovi oynasi: ")
            .append(if (voiceWindow) "bor" else "yo'q").append("\n")
        spoken.append("Nutq so'rovi oynasi: ")
            .append(if (voiceWindow) "bor" else "yo'q").append(". ")

        val cur = currentService()
        full.append("Tanlangan xizmat: ").append(if (cur.isEmpty()) "bo'sh" else cur).append("\n")
        spoken.append("Tizimda tanlangan: ").append(if (cur.isEmpty()) "hech narsa" else cur).append(". ")

        val imeOn = imeEnabled()
        val curIme = currentIme()
        full.append("Klaviatura ro'yxatida Ovoz: ")
            .append(if (imeOn) "yoqilgan" else "o'chirilgan").append("\n")
        full.append("Tanlangan klaviatura: ")
            .append(if (curIme.isEmpty()) "bo'sh" else curIme)
            .append(if (imeCurrent()) " (Ovoz)" else "").append("\n")
        spoken.append("Klaviatura ro'yxatida Ovoz: ")
            .append(if (imeOn) "yoqilgan" else "o'chirilgan").append(". ")

        val hidden = hiddenPageStatus()
        full.append("Yashirin nutq sahifasi: ")
            .append(if (hidden.isEmpty()) "topilmadi" else hidden).append("\n")

        val phone = Build.MANUFACTURER + " " + Build.MODEL
        full.append("Telefon: ").append(phone).append(", Android ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")")
        spoken.append("Telefon: ").append(phone).append(", Android ").append(Build.VERSION.RELEASE).append(".")

        lastReport = full.toString()
        statusView.text = full.toString()
        statusView.announceForAccessibility(spoken.toString())
    }

    private fun copyReport() {
        if (lastReport.isEmpty()) runCheck()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ovoz hisoboti", lastReport))
        statusView.announceForAccessibility("Hisobot buferga ko'chirildi. Uni chatga qo'yishingiz mumkin.")
    }

    companion object {
        private const val REQ_MIC = 1001
    }
}

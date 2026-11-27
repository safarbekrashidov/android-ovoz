package uz.ovoz.ime

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * ctc.int8.onnx (233 MB) git ga sig'maydi — shuning uchun birinchi ishga
 * tushirishda yuklab olinadi va filesDir da saqlanadi.
 */
object ModelStore {

    const val MODEL_NAME = "ctc.int8.onnx"
    const val MODEL_SIZE = 234576594L
    private const val USER_AGENT = "Mozilla/5.0 (Android) OvozIME/0.1"

    private val URLS = listOf(
        "https://huggingface.co/ali10x/ovoz-stt-v1-220m/resolve/main/onnx/ctc.int8.onnx",
        "https://hf-mirror.com/ali10x/ovoz-stt-v1-220m/resolve/main/onnx/ctc.int8.onnx"
    )

    fun modelFile(ctx: Context): File = File(ctx.filesDir, MODEL_NAME)

    fun isReady(ctx: Context): Boolean {
        val f = modelFile(ctx)
        return f.isFile && f.length() > MODEL_SIZE / 2
    }

    /** Yuklaydi; [onProgress] 0..100 foizni beradi. Xato bo'lsa exception. */
    fun download(ctx: Context, onProgress: (Int) -> Unit) {
        val tmp = File(ctx.filesDir, "$MODEL_NAME.part")
        var lastError: Exception? = null

        for (url in URLS) {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 20000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.connect()
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("server javobi ${conn.responseCode}")
                }
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: MODEL_SIZE
                var done = 0L
                var lastPercent = -1
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) {
                                lastPercent = pct
                                onProgress(pct)
                            }
                        }
                        out.flush()
                        out.fd.sync()
                    }
                }
                conn.disconnect()

                if (tmp.length() < MODEL_SIZE / 2) {
                    throw IllegalStateException("fayl to'liq yuklanmadi")
                }
                val target = modelFile(ctx)
                if (target.exists() && !target.delete()) {
                    throw IllegalStateException("eski modelni o'chirib bo'lmadi")
                }
                if (!tmp.renameTo(target)) {
                    throw IllegalStateException("modelni saqlab bo'lmadi")
                }
                return
            } catch (e: Exception) {
                lastError = e
                tmp.delete()
            }
        }
        throw lastError ?: IllegalStateException("yuklab bo'lmadi")
    }
}

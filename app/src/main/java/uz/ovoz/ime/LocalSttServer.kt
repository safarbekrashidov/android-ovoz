package uz.ovoz.ime

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Telefon ichida ishlaydigan kichik STT serveri — `http://127.0.0.1:8765`.
 *
 * Lua skript Gemini'ga yuboradigan so'rovning aynan o'zini shu yerga yuboradi:
 * `POST /v1beta/models/<nom>:generateContent` tanasidagi `inline_data.data`
 * (base64 3gp/AMR) dekodlanadi, oflayn model matnga aylantiradi va javob
 * Gemini shaklida qaytadi — `candidates[0].content.parts[0].text`.
 *
 * Qo'shimcha: `POST /stt` — toza audio tanasi, `GET /health` — holat.
 */
object LocalSttServer {

    const val PORT = 8765

    private const val MAX_BODY = 40 * 1024 * 1024
    private const val MAX_HEADER = 16 * 1024

    @Volatile
    private var server: ServerSocket? = null

    private var pool: ExecutorService? = null
    private var appCtx: Context? = null
    private val running = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    @Synchronized
    fun start(ctx: Context) {
        if (running.get()) return
        val context = ctx.applicationContext
        appCtx = context

        val s = try {
            ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            appCtx = null
            return
        }
        server = s
        running.set(true)

        val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "ovoz-stt").also { it.isDaemon = true }
        }
        pool = executor

        Thread({
            while (running.get()) {
                val socket = try {
                    s.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    executor.execute { handle(socket) }
                } catch (_: Exception) {
                    try { socket.close() } catch (_: Exception) {}
                }
            }
        }, "ovoz-stt-accept").also { it.isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        server = null
        try { pool?.shutdownNow() } catch (_: Exception) {}
        pool = null
        appCtx = null
    }

    // ---------- so'rov ----------

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())

            val requestLine = readLine(input)
            if (requestLine.isEmpty()) return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty()

            var contentLength = 0
            var contentType = ""
            var headerBytes = requestLine.length
            while (true) {
                val line = readLine(input)
                headerBytes += line.length + 2
                if (line.isEmpty()) break
                if (headerBytes > MAX_HEADER) {
                    respond(socket, 431, error("sarlavha juda uzun"))
                    return
                }
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                when (name) {
                    "content-length" -> contentLength = value.toIntOrNull() ?: 0
                    "content-type" -> contentType = value.lowercase()
                }
            }

            if (method.equals("GET", true) && path.startsWith("/health")) {
                val json = JSONObject()
                    .put("ok", true)
                    .put("model", Recognizer.isLoaded())
                    .put("port", PORT)
                respond(socket, 200, json.toString())
                return
            }

            if (!method.equals("POST", true)) {
                respond(socket, 405, error("faqat POST"))
                return
            }

            if (contentLength <= 0 || contentLength > MAX_BODY) {
                respond(socket, 400, error("tana bo'sh yoki juda katta"))
                return
            }

            val body = ByteArray(contentLength)
            var off = 0
            while (off < contentLength) {
                val n = input.read(body, off, contentLength - off)
                if (n < 0) break
                off += n
            }
            if (off < contentLength) {
                respond(socket, 400, error("tana to'liq kelmadi"))
                return
            }

            val ctx = appCtx
            if (ctx == null) {
                respond(socket, 503, error("server to'xtagan"))
                return
            }

            val audio = extractAudio(body, contentType)
            if (audio == null || audio.isEmpty()) {
                respond(socket, 400, error("audio topilmadi"))
                return
            }

            val text = try {
                transcribe(ctx, audio)
            } catch (e: Exception) {
                respond(socket, 500, error("tanilmadi: " + (e.message ?: "xato")))
                return
            }

            respond(socket, 200, geminiJson(text))
        } catch (_: Exception) {
            try { respond(socket, 500, error("xato")) } catch (_: Exception) {}
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun transcribe(ctx: Context, audio: ByteArray): String {
        Recognizer.load(ctx)
        val tmp = File.createTempFile("stt", ".3gp", ctx.cacheDir)
        try {
            tmp.writeBytes(audio)
            val pcm = AmrDecoder.decode(tmp)
            return Recognizer.transcribe(pcm)
        } finally {
            tmp.delete()
        }
    }

    /** So'rov tanasidan audioni ajratadi: JSON bo'lsa inline_data, aks holda toza baytlar. */
    private fun extractAudio(body: ByteArray, contentType: String): ByteArray? {
        val looksJson = contentType.contains("json") ||
            (body.isNotEmpty() && body[0].toInt().toChar() == '{')
        if (!looksJson) return body

        val json = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            return null
        }

        val contents = json.optJSONArray("contents") ?: return null
        for (i in 0 until contents.length()) {
            val parts = contents.optJSONObject(i)?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val p = parts.optJSONObject(j) ?: continue
                val inline = p.optJSONObject("inline_data") ?: p.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isNotEmpty()) return Base64.decode(data, Base64.DEFAULT)
            }
        }
        return null
    }

    private fun geminiJson(text: String): String {
        val part = JSONObject().put("text", text)
        val content = JSONObject().put("parts", JSONArray().put(part))
        val candidate = JSONObject().put("content", content)
        return JSONObject()
            .put("candidates", JSONArray().put(candidate))
            .put("text", text)
            .toString()
    }

    private fun error(message: String): String =
        JSONObject().put("error", JSONObject().put("message", message)).toString()

    // ---------- HTTP ----------

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) break
            if (b == '\r'.code) continue
            if (sb.length < MAX_HEADER) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun respond(socket: Socket, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            405 -> "Method Not Allowed"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}

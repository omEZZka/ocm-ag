package app.opencodemob

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Antigravity bridge.
 *
 * ocm-ag does not talk to Google's private model API. It runs the official Antigravity CLI
 * (`agy acp`) inside the same proot environment as opencode and speaks the documented Agent
 * Client Protocol over stdin/stdout. The user signs in with their own Google account, and every
 * request is served by Antigravity itself, so it spends that account's Antigravity quota.
 *
 * Nothing is streamed to the UI: text chunks are accumulated and returned as one answer.
 */
object Antigravity {
    const val VERSION = "1.5.18"

    private const val MANIFEST_URL =
        "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json"
    private const val PREF_MODELS = "agModelsJson"
    private const val PREF_STATUS = "agStatus"
    private const val PREF_LOGIN_URL = "agLoginUrl"
    private const val PREF_LOGGED_IN = "agLoggedIn"

    data class AgModel(val id: String, val name: String)

    private val lock = Any()
    private val loginLock = Any()

    @Volatile private var session: AcpSession? = null
    @Volatile private var loginProc: Process? = null
    @Volatile private var loginIn: BufferedWriter? = null

    fun bin(c: Context): File = File(Runtime.rootfs(c), "usr/local/bin/agy")

    fun installed(c: Context): Boolean = try {
        bin(c).isFile && bin(c).length() > 1_000_000
    } catch (_: Exception) { false }

    fun status(c: Context): String = Prefs.get(c, PREF_STATUS)

    fun loggedIn(c: Context): Boolean = Prefs.flag(c, PREF_LOGGED_IN, false)

    private fun setStatus(c: Context, s: String) = Prefs.put(c, PREF_STATUS, s)

    // ---------- binary ----------

    private fun httpStream(url: String): InputStream {
        var current = URL(url)
        repeat(8) {
            val con = current.openConnection() as HttpURLConnection
            con.instanceFollowRedirects = true
            con.connectTimeout = 20_000
            con.readTimeout = 60_000
            con.setRequestProperty("User-Agent", "ocm-ag/${VERSION}")
            val code = con.responseCode
            if (code in 300..399) {
                val loc = con.getHeaderField("Location")
                if (loc.isNullOrEmpty()) return con.inputStream
                current = URL(current, loc)
                return@repeat
            }
            if (code >= 400) throw IOException("Antigravity: HTTP $code при загрузке")
            return con.inputStream
        }
        throw IOException("Antigravity: слишком много перенаправлений")
    }

    private fun readAll(url: String): ByteArray = httpStream(url).use { it.readBytes() }

    /** Downloads the official Linux arm64 `agy` into the rootfs on first use. */
    fun ensureBinary(c: Context, onProgress: ((Int) -> Unit)? = null): File {
        val dst = bin(c)
        if (dst.isFile && dst.length() > 1_000_000) return dst
        synchronized(lock) {
            if (dst.isFile && dst.length() > 1_000_000) return dst
            val rootfs = Runtime.rootfs(c)
            if (!rootfs.isDirectory) throw IOException("Antigravity: сначала установите Linux-окружение")
            val man = JSONObject(String(readAll(MANIFEST_URL), Charsets.UTF_8))
            val url = man.optString("url")
            val sha = man.optString("sha512")
            if (url.isEmpty() || sha.isEmpty()) throw IOException("Antigravity: пустой манифест обновления")
            setStatus(c, "Скачиваю Antigravity ${man.optString("version", VERSION)}…")
            val tmp = File(c.cacheDir, "agy.tar.gz")
            val md = MessageDigest.getInstance("SHA-512")
            httpStream(url).use { inp ->
                val total = inp.available().toLong()
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var read = 0L
                    var lastPct = -1
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = (read * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress?.invoke(pct) }
                        }
                    }
                }
            }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (!got.equals(sha, ignoreCase = true)) {
                tmp.delete()
                setStatus(c, "Antigravity: файл повреждён")
                throw IOException("Antigravity: контрольная сумма не совпала")
            }
            dst.parentFile?.mkdirs()
            val part = File(dst.parentFile, "agy.part")
            var found = false
            GzipCompressorInputStream(BufferedInputStream(tmp.inputStream(), 1 shl 16)).use { gz ->
                TarArchiveInputStream(gz).use { tar ->
                    var e = tar.nextEntry
                    while (e != null) {
                        val name = e.name.trimEnd('/')
                        if (!e.isDirectory && (name == "antigravity" || name.endsWith("/antigravity"))) {
                            FileOutputStream(part).use { o -> tar.copyTo(o, 1 shl 16) }
                            found = true
                            break
                        }
                        e = tar.nextEntry
                    }
                }
            }
            tmp.delete()
            if (!found) {
                part.delete()
                setStatus(c, "Antigravity: в архиве нет бинарника")
                throw IOException("Antigravity: не найден бинарник agy")
            }
            if (!part.renameTo(dst)) { part.copyTo(dst, overwrite = true); part.delete() }
            dst.setExecutable(true, false)
            setStatus(c, "Antigravity готов")
            onProgress?.invoke(100)
            return dst
        }
    }

    // ---------- login (Google) ----------

    /**
     * Starts `agy acp --login`, waits for the Google OAuth URL and returns it. The caller opens
     * it in a browser; when the user comes back with the code, [submitLoginCode] feeds it to agy.
     */
    fun startLogin(c: Context, uid: String): String {
        ensureBinary(c)
        synchronized(loginLock) {
            loginProc?.let { try { it.destroy() } catch (_: Exception) {} }
            val p = Runtime.prootCmdSplit(
                c, uid,
                listOf("/usr/local/bin/agy", "acp", "--login", "--disable-telemetry")
            )
            loginProc = p
            val w = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            loginIn = w
            val url = CompletableFuture<String>()
            thread(isDaemon = true) {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            val m = Regex("https://accounts\\.google\\.com/\\S+").find(line)
                            if (m != null && !url.isDone) url.complete(m.value)
                        }
                    }
                } catch (_: Exception) {}
                if (!url.isDone) url.complete("")
            }
            thread(isDaemon = true) {
                try {
                    p.errorStream.copyTo(FileOutputStream(File(c.filesDir, "agy-login.log"), false))
                } catch (_: Exception) {}
            }
            thread(isDaemon = true) {
                try { p.waitFor() } catch (_: Exception) {}
                if (p.exitValue() == 0) {
                    Prefs.putFlag(c, PREF_LOGGED_IN, true)
                    setStatus(c, "Вход выполнен")
                    resetSession()
                    try { refreshModels(c, uid) } catch (_: Exception) {}
                    try { Runtime.ensureAntigravity(c, uid) } catch (_: Exception) {}
                } else if (loginIn != null) {
                    setStatus(c, "Вход не завершён")
                }
                synchronized(loginLock) { if (loginProc === p) { loginProc = null; loginIn = null } }
            }
            val link = try { url.get(90, TimeUnit.SECONDS) } catch (_: Exception) { "" }
            if (link.isEmpty()) {
                setStatus(c, "Antigravity: не удалось начать вход")
                throw IOException("Antigravity: Google не вернул ссылку для входа")
            }
            Prefs.put(c, PREF_LOGIN_URL, link)
            setStatus(c, "Войдите в Google и вернитесь в приложение")
            return link
        }
    }

    fun loginPending(): Boolean = loginIn != null

    fun submitLoginCode(c: Context, text: String): Boolean {
        val w = loginIn ?: return false
        val v = text.trim()
        if (v.isEmpty() || v.length > 8000) return false
        return try {
            w.write(v)
            w.newLine()
            w.flush()
            setStatus(c, "Проверяю код…")
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Called from the activity when it comes back to the foreground after the browser. */
    fun onAppResume(c: Context, clipboard: String?): Boolean {
        if (!loginPending()) return false
        val v = clipboard?.trim().orEmpty()
        if (v.isEmpty()) return false
        val looksLikeCode = !v.contains(" ") && v.length in 10..4096
        val looksLikeUrl = v.startsWith("http") && v.contains("oauth")
        if (!looksLikeCode && !looksLikeUrl) return false
        return submitLoginCode(c, v)
    }

    // ---------- ACP ----------

    private class AcpSession(val proc: Process) {
        private val out = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
        private val ids = AtomicInteger(1)

        @Volatile var onUpdate: ((JSONObject) -> Unit)? = null
        @Volatile var alive = true
        @Volatile var sessionId = ""
        @Volatile var models: List<AgModel> = emptyList()
        @Volatile var currentModel = ""

        init {
            thread(isDaemon = true) { readLoop() }
        }

        private fun readLoop() {
            try {
                proc.inputStream.bufferedReader().use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = try { JSONObject(line) } catch (_: Exception) { continue }
                        val method = obj.optString("method")
                        val id = if (obj.has("id") && !obj.isNull("id")) obj.optInt("id", -1) else -1
                        if (method.isNotEmpty()) {
                            when (method) {
                                "session/update" -> {
                                    val u = obj.optJSONObject("params")?.optJSONObject("update")
                                    if (u != null) onUpdate?.invoke(u)
                                }
                                "session/request_permission" -> {
                                    val params = obj.optJSONObject("params") ?: JSONObject()
                                    val choice = pickAllow(params)
                                    val result = if (choice != null)
                                        JSONObject().put("outcome", JSONObject().put("outcome", "selected").put("optionId", choice))
                                    else
                                        JSONObject().put("outcome", JSONObject().put("outcome", "cancelled"))
                                    reply(id, result)
                                }
                                else -> if (id >= 0) replyError(id, -32601, "ocm-ag: unsupported $method")
                            }
                        } else if (id >= 0) {
                            pending.remove(id)?.complete(obj)
                        }
                    }
                }
            } catch (_: Exception) {}
            alive = false
            val err = IOException("Antigravity: агент закрыл соединение")
            for (f in pending.values) f.completeExceptionally(err)
            pending.clear()
        }

        private fun pickAllow(params: JSONObject): String? {
            val opts = params.optJSONArray("options") ?: return null
            var fallback: String? = null
            for (i in 0 until opts.length()) {
                val o = opts.optJSONObject(i) ?: continue
                val oid = o.optString("optionId").ifEmpty { o.optString("id") }
                if (oid.isEmpty()) continue
                val kind = o.optString("kind")
                if (kind == "allow_once" || kind == "allow_always") return oid
                if (kind.startsWith("allow") && fallback == null) fallback = oid
                if (fallback == null) fallback = oid
            }
            return fallback
        }

        private fun reply(id: Int, result: JSONObject) =
            write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result))

        private fun replyError(id: Int, code: Int, message: String) =
            write(JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("error", JSONObject().put("code", code).put("message", message)))

        private fun write(o: JSONObject) {
            synchronized(out) {
                out.write(o.toString())
                out.newLine()
                out.flush()
            }
        }

        fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            if (!alive) throw IOException("Antigravity: агент не запущен")
            val id = ids.getAndIncrement()
            val fut = CompletableFuture<JSONObject>()
            pending[id] = fut
            write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params))
            val res = try {
                fut.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                pending.remove(id)
                throw IOException("Antigravity: нет ответа от агента (${e.message ?: e})")
            }
            if (res.has("error")) {
                val msg = res.optJSONObject("error")?.optString("message").orEmpty()
                throw IOException(msg.ifEmpty { "Antigravity: ошибка агента" })
            }
            return res.optJSONObject("result") ?: JSONObject()
        }

        fun close() {
            alive = false
            try { proc.destroy() } catch (_: Exception) {}
        }
    }

    private fun resetSession() {
        val s = session
        session = null
        try { s?.close() } catch (_: Exception) {}
    }

    private fun ensureSession(c: Context, uid: String): AcpSession {
        val cur = session
        if (cur != null && cur.alive) return cur
        ensureBinary(c)
        val p = Runtime.prootCmdSplit(c, uid, listOf("/usr/local/bin/agy", "acp", "--disable-telemetry"))
        val s = AcpSession(p)
        try {
            s.call(
                "initialize",
                JSONObject()
                    .put("protocolVersion", 1)
                    .put(
                        "clientCapabilities",
                        JSONObject()
                            .put("fs", JSONObject().put("readTextFile", false).put("writeTextFile", false))
                            .put("terminal", false)
                    )
                    .put("clientInfo", JSONObject().put("name", "ocm-ag").put("version", "1.0.0")),
                30_000
            )
            val res = s.call(
                "session/new",
                JSONObject().put("cwd", "/root").put("mcpServers", JSONArray()),
                90_000
            )
            s.sessionId = res.optString("sessionId")
            val m = res.optJSONObject("models")
            if (m != null) {
                s.currentModel = m.optString("currentModelId")
                val arr = m.optJSONArray("availableModels") ?: JSONArray()
                val list = ArrayList<AgModel>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val mid = o.optString("modelId").ifEmpty { o.optString("id") }
                    if (mid.isEmpty()) continue
                    list.add(AgModel(mid, o.optString("name").ifEmpty { mid }))
                }
                s.models = list
                if (list.isNotEmpty()) cacheModels(c, list)
            }
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            if ((e.message ?: "").contains("Authentication", true)) Prefs.putFlag(c, PREF_LOGGED_IN, false)
            throw e
        }
        Prefs.putFlag(c, PREF_LOGGED_IN, true)
        session = s
        return s
    }

    private fun cacheModels(c: Context, list: List<AgModel>) {
        val arr = JSONArray()
        for (m in list) arr.put(JSONObject().put("id", m.id).put("name", m.name))
        Prefs.put(c, PREF_MODELS, arr.toString())
    }

    fun models(c: Context): List<AgModel> {
        val raw = Prefs.get(c, PREF_MODELS)
        if (raw.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<AgModel>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotEmpty()) out.add(AgModel(id, o.optString("name").ifEmpty { id }))
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    /** Reads the model catalogue Antigravity offers to this signed-in account. */
    fun refreshModels(c: Context, uid: String): List<AgModel> = try {
        synchronized(lock) {
            val s = ensureSession(c, uid)
            s.models.ifEmpty { models(c) }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun selectModel(s: AcpSession, want: String) {
        if (want.isEmpty() || want == "auto" || want == s.currentModel) return
        try {
            s.call(
                "session/set_model",
                JSONObject().put("sessionId", s.sessionId).put("modelId", want),
                20_000
            )
            s.currentModel = want
            return
        } catch (_: Exception) {}
        // Older builds expose model switching as a slash command instead of a JSON-RPC method.
        try {
            s.call(
                "session/prompt",
                JSONObject().put("sessionId", s.sessionId).put(
                    "prompt", JSONArray().put(JSONObject().put("type", "text").put("text", "/model $want"))
                ),
                120_000
            )
            s.currentModel = want
        } catch (_: Exception) {}
    }

    /**
     * Sends one prompt and returns the whole answer. Text is buffered; [onDelta] is only used for
     * progress, never to render partial output.
     */
    fun ask(c: Context, uid: String, modelId: String, prompt: String, onDelta: ((String) -> Unit)? = null): String {
        synchronized(lock) {
            val s = ensureSession(c, uid)
            selectModel(s, modelId)
            val sb = StringBuilder()
            s.onUpdate = { u ->
                if (u.optString("sessionUpdate") == "agent_message_chunk") {
                    val content = u.optJSONObject("content")
                    if (content != null && content.optString("type") == "text") {
                        val t = content.optString("text")
                        if (t.isNotEmpty()) {
                            sb.append(t)
                            try { onDelta?.invoke(t) } catch (_: Exception) {}
                        }
                    }
                }
            }
            try {
                s.call(
                    "session/prompt",
                    JSONObject().put("sessionId", s.sessionId)
                        .put("prompt", JSONArray().put(JSONObject().put("type", "text").put("text", prompt))),
                    45L * 60_000
                )
            } finally {
                s.onUpdate = null
            }
            val text = sb.toString().trim()
            if (text.isEmpty()) throw IOException("Antigravity: пустой ответ")
            return text
        }
    }

    /** Background startup: download the CLI, sign in, and refresh the model list. */
    fun bootstrap(c: Context, uid: String, openBrowser: (String) -> Unit) {
        thread(isDaemon = true) {
            try {
                ensureBinary(c)
                if (!loggedIn(c)) {
                    if (loginPending()) return@thread
                    val last = Prefs.get(c, "agLoginAt").toLongOrNull() ?: 0L
                    // Do not reopen the browser on every service restart.
                    if (System.currentTimeMillis() - last < 10 * 60_000) return@thread
                    Prefs.put(c, "agLoginAt", System.currentTimeMillis().toString())
                    val url = startLogin(c, uid)
                    openBrowser(url)
                } else {
                    refreshModels(c, uid)
                    Runtime.ensureAntigravity(c, uid)
                }
            } catch (_: Exception) {
            }
        }
    }
}

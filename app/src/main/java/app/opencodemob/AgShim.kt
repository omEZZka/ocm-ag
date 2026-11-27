package app.opencodemob

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Loopback OpenAI-compatible endpoint backed by Antigravity.
 *
 * opencode still owns sessions, files, agents and the UI. This shim only answers model calls: it
 * flattens the conversation into one prompt, hands it to `agy acp`, and returns the finished
 * answer. Streaming requests get a single content chunk, so nothing is rendered token by token.
 */
object AgShim {
    private const val PREF_PORT = "agShimPort"
    private const val PREF_TOKEN = "agShimToken"

    private val pool = Executors.newCachedThreadPool()
    private val seq = AtomicLong(0)

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var port = 0

    fun currentPort(c: Context): Int {
        if (port > 0) return port
        return Prefs.get(c, PREF_PORT).toIntOrNull() ?: 0
    }

    fun token(c: Context): String {
        val t = Prefs.get(c, PREF_TOKEN)
        if (t.length >= 24) return t
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        val n = bytes.joinToString("") { "%02x".format(it) }
        Prefs.put(c, PREF_TOKEN, n)
        return n
    }

    fun baseUrl(c: Context): String {
        val p = currentPort(c)
        return if (p > 0) "http://127.0.0.1:$p" else ""
    }

    fun isRunning(): Boolean = running

    @Synchronized
    fun start(c: Context, uid: String): Int {
        if (running && port > 0) return port
        val preferred = Prefs.get(c, PREF_PORT).toIntOrNull() ?: 0
        var candidate: ServerSocket? = null
        if (preferred in 1024..65535) {
            candidate = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferred))
                }
            } catch (_: Exception) { null }
        }
        val ss = candidate ?: ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = ss
        port = ss.localPort
        running = true
        Prefs.put(c, PREF_PORT, port.toString())
        pool.execute {
            while (running) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                pool.execute { try { handle(c, uid, s) } catch (_: Exception) {} }
            }
        }
        return port
    }

    @Synchronized
    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        server = null
        port = 0
    }

    // ---------- http ----------

    private fun handle(c: Context, uid: String, socket: Socket) {
        socket.use { s ->
            s.soTimeout = 60_000
            val inp = s.getInputStream()
            val out = BufferedOutputStream(s.getOutputStream())
            val requestLine = readLine(inp) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            if (method == "GET" && (path == "/health" || path == "/")) {
                writeJson(out, 200, JSONObject().put("ok", true).put("service", "ocm-ag-antigravity"))
                return
            }
            if (method == "GET" && (path == "/v1/models" || path == "/models")) {
                if (!authorized(c, headers)) { writeJson(out, 401, err("invalid api key")); return }
                writeJson(out, 200, modelsJson(c))
                return
            }
            if (method == "POST" && (path == "/v1/responses" || path == "/responses")) {
                if (!authorized(c, headers)) { writeJson(out, 401, err("invalid api key")); return }
                val raw = readBody(inp, headers)
                val body = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                handleResponses(c, uid, body, out)
                return
            }
            if (method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions")) {
                if (!authorized(c, headers)) { writeJson(out, 401, err("invalid api key")); return }
                val raw = readBody(inp, headers)
                val body = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                handleChat(c, uid, body, out)
                return
            }
            writeJson(out, 404, err("not found"))
        }
    }

    private fun authorized(c: Context, headers: Map<String, String>): Boolean {
        val want = token(c)
        val got = headers["authorization"]?.removePrefix("Bearer ")?.trim()
            ?: headers["x-api-key"]?.trim()
            ?: return false
        return got == want
    }

    private fun modelsJson(c: Context): JSONObject {
        val data = JSONArray()
        for (m in Antigravity.models(c)) {
            data.put(JSONObject().put("id", m.id).put("object", "model").put("owned_by", "antigravity").put("name", m.name))
        }
        if (data.length() == 0) {
            data.put(JSONObject().put("id", "auto").put("object", "model").put("owned_by", "antigravity").put("name", "Antigravity"))
        }
        return JSONObject().put("object", "list").put("data", data)
    }

    // ---------- responses api ----------

    private fun handleResponses(c: Context, uid: String, body: JSONObject, out: BufferedOutputStream) {
        val model = body.optString("model").substringAfter("antigravity/")
        val stream = body.optBoolean("stream", false)
        val prompt = promptFromResponses(body)
        if (prompt.isEmpty()) {
            if (stream) { writeFailedStream(out, model, "empty prompt") } else writeJson(out, 400, err("empty prompt"))
            return
        }
        val text = try {
            Antigravity.ask(c, uid, model, prompt)
        } catch (e: Exception) {
            val msg = friendly(e)
            if (stream) writeFailedStream(out, model, msg) else writeJson(out, 502, err(msg))
            return
        }
        val id = "resp_" + System.currentTimeMillis().toString(36)
        if (!stream) {
            val resp = baseResponse(id, model, "completed", JSONArray().put(messageItem("msg_" + id, text)))
            resp.put("usage", usageJson(prompt, text))
            writeJson(out, 200, resp)
            return
        }
        writeStreamHeaders(out)
        val created = baseResponse(id, model, "in_progress", JSONArray())
        emit(out, "response.created", JSONObject().put("type", "response.created").put("sequence_number", seq.incrementAndGet()).put("response", created))
        emit(out, "response.in_progress", JSONObject().put("type", "response.in_progress").put("sequence_number", seq.incrementAndGet()).put("response", created))
        val itemId = "msg_" + System.currentTimeMillis().toString(36)
        val item = JSONObject().put("id", itemId).put("type", "message").put("status", "in_progress")
            .put("role", "assistant").put("content", JSONArray())
        emit(out, "response.output_item.added", JSONObject().put("type", "response.output_item.added")
            .put("sequence_number", seq.incrementAndGet()).put("output_index", 0).put("item", item))
        val part = JSONObject().put("type", "output_text").put("text", "").put("annotations", JSONArray())
        emit(out, "response.content_part.added", JSONObject().put("type", "response.content_part.added")
            .put("sequence_number", seq.incrementAndGet()).put("item_id", itemId)
            .put("output_index", 0).put("content_index", 0).put("part", part))
        // One delta carries the whole answer: the UI never renders a partial response.
        emit(out, "response.output_text.delta", JSONObject().put("type", "response.output_text.delta")
            .put("sequence_number", seq.incrementAndGet()).put("item_id", itemId)
            .put("output_index", 0).put("content_index", 0).put("delta", text))
        emit(out, "response.output_text.done", JSONObject().put("type", "response.output_text.done")
            .put("sequence_number", seq.incrementAndGet()).put("item_id", itemId)
            .put("output_index", 0).put("content_index", 0).put("text", text))
        val donePart = JSONObject().put("type", "output_text").put("text", text).put("annotations", JSONArray())
        emit(out, "response.content_part.done", JSONObject().put("type", "response.content_part.done")
            .put("sequence_number", seq.incrementAndGet()).put("item_id", itemId)
            .put("output_index", 0).put("content_index", 0).put("part", donePart))
        val doneItem = JSONObject().put("id", itemId).put("type", "message").put("status", "completed")
            .put("role", "assistant").put("content", JSONArray().put(donePart))
        emit(out, "response.output_item.done", JSONObject().put("type", "response.output_item.done")
            .put("sequence_number", seq.incrementAndGet()).put("output_index", 0).put("item", doneItem))
        val finalResp = baseResponse(id, model, "completed", JSONArray().put(doneItem))
        finalResp.put("usage", usageJson(prompt, text))
        emit(out, "response.completed", JSONObject().put("type", "response.completed")
            .put("sequence_number", seq.incrementAndGet()).put("response", finalResp))
        try { out.flush() } catch (_: Exception) {}
    }

    // ---------- chat completions ----------

    private fun handleChat(c: Context, uid: String, body: JSONObject, out: BufferedOutputStream) {
        val model = body.optString("model").substringAfter("antigravity/")
        val stream = body.optBoolean("stream", false)
        val prompt = promptFromMessages(body.optJSONArray("messages") ?: JSONArray())
        if (prompt.isEmpty()) {
            if (stream) writeFailedStream(out, model, "empty prompt") else writeJson(out, 400, err("empty prompt"))
            return
        }
        val text = try {
            Antigravity.ask(c, uid, model, prompt)
        } catch (e: Exception) {
            val msg = friendly(e)
            if (stream) writeFailedStream(out, model, msg) else writeJson(out, 502, err(msg))
            return
        }
        val id = "chatcmpl_" + System.currentTimeMillis().toString(36)
        val created = System.currentTimeMillis() / 1000
        val usage = JSONObject()
            .put("prompt_tokens", estimate(prompt))
            .put("completion_tokens", estimate(text))
            .put("total_tokens", estimate(prompt) + estimate(text))
        if (!stream) {
            writeJson(out, 200, JSONObject()
                .put("id", id).put("object", "chat.completion").put("created", created).put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("message", JSONObject().put("role", "assistant").put("content", text))
                    .put("finish_reason", "stop")))
                .put("usage", usage))
            return
        }
        writeStreamHeaders(out)
        fun chunk(delta: JSONObject, finish: String?) {
            val o = JSONObject()
                .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
                .put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL)))
            out.write("data: ${o}\n\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }
        chunk(JSONObject().put("role", "assistant"), null)
        chunk(JSONObject().put("content", text), null)
        chunk(JSONObject(), "stop")
        out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    // ---------- prompt building ----------

    private fun promptFromResponses(body: JSONObject): String {
        val sb = StringBuilder()
        val instructions = body.optString("instructions")
        if (instructions.isNotEmpty()) sb.append(instructions.trim()).append("\n\n")
        when (val input = body.opt("input")) {
            is String -> sb.append(input)
            is JSONArray -> {
                for (i in 0 until input.length()) {
                    val item = input.optJSONObject(i) ?: continue
                    val type = item.optString("type")
                    if (type == "function_call_output" || type == "function_call") continue
                    val role = item.optString("role").ifEmpty { "user" }
                    val text = flatten(item.opt("content"))
                    if (text.isNotEmpty()) sb.append(role).append(":\n").append(text).append("\n\n")
                }
            }
            is JSONObject -> sb.append(flatten(input.opt("content")))
        }
        return sb.toString().trim()
    }

    private fun promptFromMessages(messages: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role").ifEmpty { "user" }
            val text = flatten(m.opt("content"))
            if (text.isEmpty()) continue
            sb.append(role).append(":\n").append(text).append("\n\n")
        }
        return sb.toString().trim()
    }

    private fun flatten(content: Any?): String = when (content) {
        null -> ""
        is String -> content
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val p = content.optJSONObject(i)
                if (p == null) { sb.append(content.optString(i)); continue }
                val t = p.optString("text")
                if (t.isNotEmpty()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(t) }
            }
            sb.toString()
        }
        is JSONObject -> content.optString("text")
        else -> content.toString()
    }

    // ---------- low level ----------

    private fun baseResponse(id: String, model: String, status: String, output: JSONArray): JSONObject =
        JSONObject()
            .put("id", id)
            .put("object", "response")
            .put("created_at", System.currentTimeMillis() / 1000)
            .put("status", status)
            .put("model", model)
            .put("output", output)
            .put("parallel_tool_calls", true)
            .put("tool_choice", "auto")
            .put("tools", JSONArray())
            .put("store", false)
            .put("truncation", "disabled")
            .put("metadata", JSONObject())
            .put("error", JSONObject.NULL)
            .put("incomplete_details", JSONObject.NULL)
            .put("usage", JSONObject.NULL)

    private fun messageItem(id: String, text: String): JSONObject {
        val part = JSONObject().put("type", "output_text").put("text", text).put("annotations", JSONArray())
        return JSONObject().put("id", id).put("type", "message").put("status", "completed")
            .put("role", "assistant").put("content", JSONArray().put(part))
    }

    private fun estimate(s: String): Int = (s.length / 4).coerceAtLeast(1)

    private fun usageJson(prompt: String, answer: String): JSONObject {
        val input = estimate(prompt)
        val output = estimate(answer)
        return JSONObject()
            .put("input_tokens", input)
            .put("output_tokens", output)
            .put("total_tokens", input + output)
            .put("input_tokens_details", JSONObject().put("cached_tokens", 0))
            .put("output_tokens_details", JSONObject().put("reasoning_tokens", 0))
    }

    private fun friendly(e: Exception): String {
        val m = e.message ?: e.toString()
        return if (m.contains("Authentication", true) || m.contains("auth", true))
            "Antigravity: войдите в аккаунт Google (Настройки → вход выполняется в браузере)"
        else m
    }

    private fun err(msg: String) = JSONObject().put("error", JSONObject().put("message", msg).put("type", "antigravity_error"))

    private fun emit(out: OutputStream, event: String, data: JSONObject) {
        out.write("event: $event\n".toByteArray(Charsets.UTF_8))
        out.write("data: $data\n\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun writeStreamHeaders(out: BufferedOutputStream) {
        val h = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n" +
            "X-Accel-Buffering: no\r\n\r\n"
        out.write(h.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun writeFailedStream(out: BufferedOutputStream, model: String, msg: String) {
        writeStreamHeaders(out)
        val r = baseResponse("resp_" + System.currentTimeMillis().toString(36), model, "failed", JSONArray())
        r.put("error", JSONObject().put("code", "antigravity_error").put("message", msg))
        emit(out, "response.failed", JSONObject().put("type", "response.failed").put("sequence_number", 1).put("response", r))
    }

    private fun writeJson(out: BufferedOutputStream, code: Int, obj: JSONObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 500 -> "Internal Server Error"; 502 -> "Bad Gateway"; else -> "Error"
        }
        val h = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 16384) break
        }
        return sb.toString()
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): String {
        val max = 32 * 1024 * 1024
        val te = headers["transfer-encoding"] ?: ""
        if (te.contains("chunked", true)) {
            val sb = StringBuilder()
            while (true) {
                val sizeLine = readLine(input) ?: break
                val n = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: break
                if (n == 0) { readLine(input); break }
                if (n < 0 || sb.length + n > max) break
                val buf = ByteArray(n)
                var off = 0
                while (off < n) {
                    val r = input.read(buf, off, n - off)
                    if (r < 0) break
                    off += r
                }
                sb.append(String(buf, 0, off, Charsets.UTF_8))
                readLine(input)
            }
            return sb.toString()
        }
        val len = (headers["content-length"]?.toIntOrNull() ?: return "").coerceIn(0, max)
        if (len <= 0) return ""
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(buf, off, len - off)
            if (r < 0) break
            off += r
        }
        return String(buf, 0, off, Charsets.UTF_8)
    }
}

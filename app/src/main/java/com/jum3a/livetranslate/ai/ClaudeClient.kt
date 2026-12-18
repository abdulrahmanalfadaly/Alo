package com.jum3a.livetranslate.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/** Why a Claude request failed, so the translator can decide what to do next. */
class ClaudeException(val kind: Kind, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Kind { AUTH, RATE_LIMIT, BUSY, MODEL, REFUSED, NETWORK, OTHER }
}

/** What the translator needs from Claude (separate interface so it can be tested offline). */
interface ClaudeBackend {
    /**
     * Plain-text request. [cached] are blocks of the talk so far that never change once written
     * (served from the prompt cache); [fresh] is the new part. Effort: "low", "medium" or "high".
     * After [timeoutMs] the request is abandoned (live speech can't wait). With [onText], the reply
     * is streamed and [onText] gets all of its text so far each time more arrives.
     */
    suspend fun complete(
        apiKey: String,
        model: String,
        system: String,
        cached: List<String>,
        fresh: String,
        effort: String,
        timeoutMs: Long = 60_000,
        onText: ((String) -> Unit)? = null,
    ): Reply

    /** Checks the key without spending tokens (lists the models). */
    suspend fun checkKey(apiKey: String)

    class Reply(
        val text: String,
        val inputTokens: Long = 0,
        val cacheReadTokens: Long = 0,
        val cacheWriteTokens: Long = 0,
        val outputTokens: Long = 0,
        /** The model that answered (a fallback model if the first one declined), when the API says. */
        val model: String? = null,
    )
}

/**
 * Claude's Messages API over plain HTTPS, through the same OkHttp client the app uses for Groq.
 * Used only when the user adds their own Claude key. (Anthropic's Java SDK did the same job but
 * made the app about five times bigger and the release build several minutes slower.)
 */
class ClaudeClient(private val http: OkHttpClient) : ClaudeBackend {

    override suspend fun complete(
        apiKey: String,
        model: String,
        system: String,
        cached: List<String>,
        fresh: String,
        effort: String,
        timeoutMs: Long,
        onText: ((String) -> Unit)?,
    ): ClaudeBackend.Reply = withContext(Dispatchers.IO) {
        val fallback = hasServerFallback(model)
        fun request(stream: Boolean) = Request.Builder().url("$BASE/messages")
            .claudeHeaders(apiKey, beta = if (fallback) FALLBACK_BETA else null)
            .post(body(model, system, cached, fresh, effort, fallback, stream).toString().toRequestBody(JSON_TYPE))
            .build()
        // Live speech: past the timeout, give up and let Groq take over rather than keep waiting.
        val client = http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        if (onText == null || !streamWorks) return@withContext parseReply(send(client, request(false)))
        try {
            sendStreaming(client, request(true), onText)
        } catch (e: ClaudeException) {
            // A stream that ends without Claude's closing event: stop streaming until the app restarts.
            if (e.message != StreamReader.CUT_OFF) throw e
            streamWorks = false
            parseReply(send(client, request(false)))
        }
    }

    @Volatile private var streamWorks = true

    /**
     * Streams the reply. Retried once (like [send]) only if it failed before any text was shown;
     * once words are on screen a failure goes to the translator, which uses Groq instead.
     */
    private suspend fun sendStreaming(client: OkHttpClient, request: Request, onText: (String) -> Unit): ClaudeBackend.Reply {
        var shown = false
        val show: (String) -> Unit = { shown = true; onText(it) }
        return try {
            stream(client, request, show)
        } catch (e: ClaudeException) {
            val dropped = e.kind == ClaudeException.Kind.NETWORK && e.cause != null && e.cause !is InterruptedIOException
            if (shown || (e.kind != ClaudeException.Kind.BUSY && !dropped)) throw e
            delay(RETRY_DELAY_MS)
            stream(client, request, show)
        }
    }

    private fun stream(client: OkHttpClient, request: Request, onText: (String) -> Unit): ClaudeBackend.Reply {
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw errorFor(response.code, response.body?.string().orEmpty())
                val source = response.body?.source()
                    ?: throw ClaudeException(ClaudeException.Kind.OTHER, "Claude sent an empty reply")
                val reader = StreamReader(onText)
                while (!reader.done) {
                    val line = source.readUtf8Line() ?: break
                    reader.line(line)
                }
                return reader.reply()
            }
        } catch (e: ClaudeException) {
            throw e
        } catch (e: InterruptedIOException) {
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Claude took too long to answer", e)
        } catch (e: IOException) {
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Can't reach Claude", e)
        }
    }

    override suspend fun checkKey(apiKey: String) = withContext(Dispatchers.IO) {
        send(http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build(), Request.Builder().url("$BASE/models?limit=1").claudeHeaders(apiKey).get().build())
        Unit
    }

    /** Sends the request, with one quick retry when Claude is busy or the connection drops. */
    private suspend fun send(client: OkHttpClient, request: Request): String = try {
        call(client, request)
    } catch (e: ClaudeException) {
        val dropped = e.kind == ClaudeException.Kind.NETWORK && e.cause !is InterruptedIOException // not a timeout
        if (e.kind != ClaudeException.Kind.BUSY && !dropped) throw e
        delay(RETRY_DELAY_MS)
        call(client, request)
    }

    private fun call(client: OkHttpClient, request: Request): String {
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw errorFor(response.code, text)
                return text
            }
        } catch (e: ClaudeException) {
            throw e
        } catch (e: InterruptedIOException) {
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Claude took too long to answer", e)
        } catch (e: IOException) {
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Can't reach Claude", e)
        }
    }

    private fun Request.Builder.claudeHeaders(apiKey: String, beta: String? = null) = apply {
        header("x-api-key", apiKey)
        header("anthropic-version", API_VERSION)
        if (beta != null) header("anthropic-beta", beta)
    }

    internal companion object {
        const val BASE = "https://api.anthropic.com/v1"
        const val API_VERSION = "2026-10-21"
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
        private const val MAX_TOKENS = 16000
        private const val RETRY_DELAY_MS = 500L
        private val JSON_TYPE = "application/json".toMediaType()

        /** Models where, if Claude declines a passage, the server retries it on a fallback model. */
        fun hasServerFallback(model: String) =
            model.startsWith("claude-opus-5-5") || model.startsWith("claude-sonnet-5-5") || model.startsWith("claude-fable-5")

        /** The request body. The instructions and every finished block of the talk are cached. */
        fun body(
            model: String,
            system: String,
            cached: List<String>,
            fresh: String,
            effort: String,
            fallback: Boolean,
            stream: Boolean = false,
        ): JSONObject {
            val cache = JSONObject().put("type", "ephemeral")
            val content = JSONArray()
            // Finished blocks never change, so everything up to the last one is read from the cache
            // (earlier requests wrote it); only the new part is processed in full.
            val blocks = cached.filter { it.isNotBlank() }
            blocks.forEachIndexed { i, block ->
                content.put(text(block).apply { if (i == blocks.lastIndex) put("cache_control", cache) })
            }
            content.put(text(fresh))
            return JSONObject()
                .put("model", model)
                .put("max_tokens", MAX_TOKENS)
                .put("system", JSONArray().put(text(system).put("cache_control", cache)))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                .put("output_config", JSONObject().put("effort", effort))
                .apply { if (fallback) put("fallbacks", "default") }
                .apply { if (stream) put("stream", true) }
        }

        private fun text(value: String) = JSONObject().put("type", "text").put("text", value)

        /** The reply's text and token counts. Throws [ClaudeException] (REFUSED) if Claude declined. */
        fun parseReply(body: String): ClaudeBackend.Reply {
            val json = try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw ClaudeException(ClaudeException.Kind.OTHER, "Claude sent an unreadable reply", e)
            }
            if (json.optString("stop_reason") == "refusal") {
                throw ClaudeException(ClaudeException.Kind.REFUSED, "Claude declined this passage")
            }
            val content = json.optJSONArray("content") ?: JSONArray()
            val text = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                if (block.optString("type") == "text") text.append(block.optString("text"))
            }
            val usage = json.optJSONObject("usage") ?: JSONObject()
            return ClaudeBackend.Reply(
                text = text.toString(),
                inputTokens = usage.optLong("input_tokens"),
                cacheReadTokens = usage.optLong("cache_read_input_tokens"),
                cacheWriteTokens = usage.optLong("cache_creation_input_tokens"),
                outputTokens = usage.optLong("output_tokens"),
                model = json.optString("model").ifBlank { null },
            )
        }

        /** An error sent inside a stream (where it can't be an HTTP status), by its type. */
        fun streamError(type: String, message: String): ClaudeException = when (type) {
            "overloaded_error", "api_error" -> ClaudeException(ClaudeException.Kind.BUSY, "Claude is busy")
            "rate_limit_error" -> ClaudeException(ClaudeException.Kind.RATE_LIMIT, "Claude rate limit reached")
            "authentication_error", "permission_error" -> ClaudeException(ClaudeException.Kind.AUTH, "Claude key rejected")
            "not_found_error" -> ClaudeException(ClaudeException.Kind.MODEL, "This Claude model isn't available on your key")
            else -> ClaudeException(ClaudeException.Kind.OTHER, message.ifBlank { "Claude error" })
        }

        /** Turns an HTTP error into what the translator acts on, by status code. */
        fun errorFor(code: Int, body: String): ClaudeException {
            val message = runCatching { JSONObject(body).getJSONObject("error").optString("message") }
                .getOrNull()?.ifBlank { null } ?: "HTTP $code"
            return when {
                code == 401 || code == 403 -> ClaudeException(ClaudeException.Kind.AUTH, "Claude key rejected")
                code == 429 -> ClaudeException(ClaudeException.Kind.RATE_LIMIT, "Claude rate limit reached")
                code == 404 -> ClaudeException(ClaudeException.Kind.MODEL, "This Claude model isn't available on your key")
                code == 402 -> ClaudeException(ClaudeException.Kind.OTHER, "Claude account billing problem: $message")
                code >= 500 -> ClaudeException(ClaudeException.Kind.BUSY, "Claude is busy")
                else -> ClaudeException(ClaudeException.Kind.OTHER, message)
            }
        }
    }
}

/**
 * Reads a streamed Claude reply (server-sent events), one line at a time. Text from every text block
 * is joined in order: after a server-side fallback the fallback model carries on from the partial
 * text, and a `fallback` block names it. Throws [ClaudeException] on an error event or a refusal.
 */
internal class StreamReader(private val onText: (String) -> Unit) {
    private val text = StringBuilder()
    private var model: String? = null
    private var input = 0L
    private var cacheRead = 0L
    private var cacheWrite = 0L
    private var output = 0L
    private var stopReason: String? = null
    var done = false
        private set

    fun line(line: String) {
        if (!line.startsWith("data:")) return // "event:" names repeat the data's type; blank lines end events
        val json = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: return
        when (json.optString("type")) {
            "message_start" -> json.optJSONObject("message")?.let { m ->
                model = m.optString("model").ifBlank { model }
                usage(m.optJSONObject("usage"))
            }
            "content_block_start" -> json.optJSONObject("content_block")?.let { b ->
                when (b.optString("type")) {
                    "fallback" -> model = b.optJSONObject("to")?.optString("model")?.ifBlank { null } ?: model
                    "text" -> b.optString("text").takeIf { it.isNotEmpty() }?.let(::append)
                }
            }
            "content_block_delta" -> json.optJSONObject("delta")?.let { d ->
                if (d.optString("type") == "text_delta") append(d.optString("text"))
            }
            "message_delta" -> {
                json.optJSONObject("delta")?.optString("stop_reason")?.ifBlank { null }?.takeIf { it != "null" }?.let { stopReason = it }
                usage(json.optJSONObject("usage"))
            }
            "message_stop" -> done = true
            "error" -> json.optJSONObject("error").let { e ->
                throw ClaudeClient.streamError(e?.optString("type").orEmpty(), e?.optString("message").orEmpty())
            }
        }
    }

    private fun append(more: String) {
        if (more.isEmpty()) return
        text.append(more)
        onText(text.toString())
    }

    /** Counts are cumulative: a later event's value replaces the earlier one. */
    private fun usage(u: JSONObject?) {
        if (u == null) return
        if (u.has("input_tokens")) input = u.optLong("input_tokens")
        if (u.has("cache_read_input_tokens")) cacheRead = u.optLong("cache_read_input_tokens")
        if (u.has("cache_creation_input_tokens")) cacheWrite = u.optLong("cache_creation_input_tokens")
        if (u.has("output_tokens")) output = u.optLong("output_tokens")
    }

    fun reply(): ClaudeBackend.Reply {
        if (stopReason == "refusal") throw ClaudeException(ClaudeException.Kind.REFUSED, "Claude declined this passage")
        if (!done) throw ClaudeException(ClaudeException.Kind.NETWORK, CUT_OFF)
        return ClaudeBackend.Reply(text.toString(), input, cacheRead, cacheWrite, output, model)
    }

    companion object {
        const val CUT_OFF = "Claude's reply was cut off"
    }
}

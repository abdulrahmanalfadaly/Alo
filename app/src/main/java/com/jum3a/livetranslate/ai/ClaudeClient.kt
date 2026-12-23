package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.usage.CallUsage
import com.jum3a.livetranslate.usage.Prices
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

    /** What Claude may still bill for this failed request (a refusal, a cut-off reply, a timeout). */
    @Volatile var spent: List<CallUsage> = emptyList()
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

    /** Opens the connection ahead of the first request, so it doesn't wait for the handshake. Best effort. */
    suspend fun warm() {}

    data class Reply(
        val text: String,
        val inputTokens: Long = 0,
        val cacheReadTokens: Long = 0,
        val cacheWriteTokens: Long = 0,
        val outputTokens: Long = 0,
        /** The model that answered (a fallback model if the first one declined), when the API says. */
        val model: String? = null,
        /**
         * Every attempt Claude bills for this reply, one per model and try: a model that declined
         * before a fallback answered, a retry after a dropped connection, the answer itself. Empty
         * when the backend doesn't say (then the counts above are all there is).
         */
        val spent: List<CallUsage> = emptyList(),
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
        // Every attempt that Claude may bill, so the usage meter counts failures and retries too.
        val spent = Spent(model)
        try {
            val reply = if (onText == null || !streamWorks) {
                spent.reply(send(client, request(false), spent))
            } else {
                try {
                    sendStreaming(client, request(true), onText, spent)
                } catch (e: ClaudeException) {
                    // A stream that ends without Claude's closing event: stop streaming until the app restarts.
                    if (e.message != StreamReader.CUT_OFF) throw e
                    streamWorks = false
                    spent.reply(send(client, request(false), spent))
                }
            }
            reply.copy(spent = spent.list())
        } catch (e: ClaudeException) {
            e.spent = spent.list()
            throw e
        }
    }

    /** Collects what one [complete] call may be billed for, attempt by attempt. */
    private class Spent(val model: String) {
        private val items = mutableListOf<CallUsage>()
        private val started = System.currentTimeMillis()

        fun add(more: List<CallUsage>) = synchronized(items) { items += more }

        /** Abandoned before any usage arrived: Claude may still bill it, the tokens aren't known. */
        fun unknown() = add(listOf(CallUsage(model = model, cutOff = true)))

        /** Counts a whole (non-streamed) answer, refused or not, then reads it. */
        fun reply(body: String): ClaudeBackend.Reply {
            add(usageFromBody(body, model))
            return parseReply(body)
        }

        fun list(): List<CallUsage> = synchronized(items) {
            val ms = System.currentTimeMillis() - started
            items.mapIndexed { i, c -> if (i == items.lastIndex) c.copy(ms = ms) else c }
        }
    }

    @Volatile private var streamWorks = true

    /**
     * Streams the reply. Retried once (like [send]) only if it failed before any text was shown;
     * once words are on screen a failure goes to the translator, which uses Groq instead.
     */
    private suspend fun sendStreaming(client: OkHttpClient, request: Request, onText: (String) -> Unit, spent: Spent): ClaudeBackend.Reply {
        var shown = false
        val show: (String) -> Unit = { shown = true; onText(it) }
        return try {
            stream(client, request, show, spent)
        } catch (e: ClaudeException) {
            val dropped = e.kind == ClaudeException.Kind.NETWORK && e.cause != null && e.cause !is InterruptedIOException
            if (shown || (e.kind != ClaudeException.Kind.BUSY && !dropped)) throw e
            delay(RETRY_DELAY_MS)
            stream(client, request, show, spent)
        }
    }

    private fun stream(client: OkHttpClient, request: Request, onText: (String) -> Unit, spent: Spent): ClaudeBackend.Reply {
        var reader: StreamReader? = null
        try {
            client.newCall(request).execute().use { response ->
                // An HTTP error (busy, limit, bad key) is not billed.
                if (!response.isSuccessful) throw errorFor(response.code, response.body.string())
                val source = response.body.source()
                val r = StreamReader(onText).also { reader = it }
                while (!r.done) {
                    val line = source.readUtf8Line() ?: break
                    r.line(line)
                }
                return r.reply().also { spent.add(r.spent(spent.model)) }
            }
        } catch (e: ClaudeException) {
            // A refusal or a reply cut off midway is billed for what Claude read and wrote; an error
            // event (Claude busy) is not.
            val billed = e.kind == ClaudeException.Kind.REFUSED || e.kind == ClaudeException.Kind.NETWORK
            if (billed) reader?.let { spent.add(it.spent(spent.model, cutOff = e.kind == ClaudeException.Kind.NETWORK)) }
            throw e
        } catch (e: InterruptedIOException) {
            reader.billedOrUnknown(spent)
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Claude took too long to answer", e)
        } catch (e: IOException) {
            reader.billedOrUnknown(spent)
            throw ClaudeException(ClaudeException.Kind.NETWORK, "Can't reach Claude", e)
        }
    }

    /** The connection broke: count what the stream reported so far, or an attempt of unknown cost. */
    private fun StreamReader?.billedOrUnknown(spent: Spent) {
        val partial = this?.spent(spent.model, cutOff = true).orEmpty()
        if (partial.isEmpty()) spent.unknown() else spent.add(partial)
    }

    override suspend fun warm() = withContext(Dispatchers.IO) {
        warmUp(http, "$BASE/models")
    }

    override suspend fun checkKey(apiKey: String) = withContext(Dispatchers.IO) {
        send(http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build(), Request.Builder().url("$BASE/models?limit=1").claudeHeaders(apiKey).get().build())
        Unit
    }

    /** Sends the request, with one quick retry when Claude is busy or the connection drops. */
    private suspend fun send(client: OkHttpClient, request: Request, spent: Spent? = null): String = try {
        call(client, request, spent)
    } catch (e: ClaudeException) {
        val dropped = e.kind == ClaudeException.Kind.NETWORK && e.cause !is InterruptedIOException // not a timeout
        if (e.kind != ClaudeException.Kind.BUSY && !dropped) throw e
        delay(RETRY_DELAY_MS)
        call(client, request, spent)
    }

    private fun call(client: OkHttpClient, request: Request, spent: Spent? = null): String {
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                if (!response.isSuccessful) throw errorFor(response.code, text)
                return text
            }
        } catch (e: ClaudeException) {
            throw e
        } catch (e: InterruptedIOException) {
            // Given up on while Claude was (probably) still working on it: it may be billed in full.
            spent?.unknown()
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
            model.startsWith("claude-opus-5-6") || model.startsWith("claude-sonnet-5-6") ||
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

        /** What a whole (non-streamed) answer is billed for; empty if it can't be read. */
        fun usageFromBody(body: String, requested: String): List<CallUsage> {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val model = json.optString("model").ifBlank { requested }
            return attempts(json.optJSONObject("usage") ?: return emptyList(), model)
        }

        /**
         * One [CallUsage] per billed attempt. After a server-side fallback, `usage.iterations` lists
         * each model that ran (the top-level counts cover only the one that answered); otherwise the
         * top-level counts are the whole bill. Output tokens include Claude's thinking.
         */
        fun attempts(usage: JSONObject, model: String, cutOff: Boolean = false): List<CallUsage> {
            val iterations = usage.optJSONArray("iterations")
            val entries = if (iterations != null && iterations.length() > 0) {
                (0 until iterations.length()).mapNotNull { iterations.optJSONObject(it) }
            } else {
                listOf(usage)
            }
            return entries.mapIndexed { i, u ->
                usageOf(
                    u.optString("model").ifBlank { model },
                    u.optLong("input_tokens"), u.optLong("cache_creation_input_tokens"),
                    u.optLong("cache_read_input_tokens"), u.optLong("output_tokens"),
                    cutOff && i == entries.lastIndex,
                )
            }
        }

        fun usageOf(model: String, input: Long, cacheWrite: Long, cacheRead: Long, output: Long, cutOff: Boolean = false) = CallUsage(
            model = model,
            inputTokens = input,
            outputTokens = output,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            costUsd = Prices.claudeCost(model, input, cacheWrite, cacheRead, output),
            cutOff = cutOff,
        )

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
    private var started = false
    /** `usage.iterations` from the closing event, after a server-side fallback. */
    private var iterations: JSONObject? = null
    var done = false
        private set

    fun line(line: String) {
        if (!line.startsWith("data:")) return // "event:" names repeat the data's type; blank lines end events
        val json = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: return
        when (json.optString("type")) {
            "message_start" -> json.optJSONObject("message")?.let { m ->
                started = true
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
        if ((u.optJSONArray("iterations")?.length() ?: 0) > 0) iterations = u
    }

    /**
     * What this stream is billed for so far: nothing before Claude's first event, otherwise its
     * counts (only partly known when it was [cutOff] before the closing event).
     */
    fun spent(requested: String, cutOff: Boolean = false): List<CallUsage> {
        if (!started) return emptyList()
        val m = model ?: requested
        iterations?.let { return ClaudeClient.attempts(it, m, cutOff) }
        return listOf(ClaudeClient.usageOf(m, input, cacheWrite, cacheRead, output, cutOff))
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

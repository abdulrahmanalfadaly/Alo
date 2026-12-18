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
     * After [timeoutMs] the request is abandoned (live speech can't wait).
     */
    suspend fun complete(
        apiKey: String,
        model: String,
        system: String,
        cached: List<String>,
        fresh: String,
        effort: String,
        timeoutMs: Long = 60_000,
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
    ): ClaudeBackend.Reply = withContext(Dispatchers.IO) {
        val fallback = hasServerFallback(model)
        val request = Request.Builder().url("$BASE/messages")
            .claudeHeaders(apiKey, beta = if (fallback) FALLBACK_BETA else null)
            .post(body(model, system, cached, fresh, effort, fallback).toString().toRequestBody(JSON_TYPE))
            .build()
        // Live speech: past the timeout, give up and let Groq take over rather than keep waiting.
        val client = http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        parseReply(send(client, request))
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

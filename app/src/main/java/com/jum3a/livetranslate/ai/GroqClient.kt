package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.usage.GroqLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

class GroqException(
    val httpCode: Int,
    message: String,
    val errorCode: String? = null,
    val retryAfterSec: Double? = null,
) : IOException(message) {
    val isRateLimit: Boolean get() = httpCode == 429
    val isAuth: Boolean get() = httpCode == 401
    val isModelUnavailable: Boolean
        get() {
            if (errorCode in setOf("model_decommissioned", "model_not_found", "model_not_active")) return true
            if (httpCode == 404) return true
            val m = message.orEmpty().lowercase()
            return (httpCode == 400 || httpCode == 403) && "model" in m &&
                ("decommission" in m || "does not exist" in m || "not supported" in m ||
                    "not found" in m || "blocked" in m || "access" in m)
        }

    /** Groq couldn't read the uploaded audio file. */
    val isBadAudio: Boolean
        get() {
            if (httpCode != 400) return false
            val m = message.orEmpty().lowercase()
            return "file" in m || "audio" in m || "decode" in m || "format" in m || "media" in m
        }
}

data class AsrSegment(val text: String, val noSpeechProb: Double, val avgLogprob: Double, val compressionRatio: Double)
data class AsrResult(val text: String, val segments: List<AsrSegment>, val language: String?)

/** A chat answer with its token counts. */
class ChatReply(val text: String, val inputTokens: Long = 0, val outputTokens: Long = 0, val cachedTokens: Long = 0)

/** Chat completions, separated out so the translator can be tested without the network. */
interface ChatBackend {
    /**
     * @param responseFormat Groq `response_format`, e.g. a strict JSON schema or `{"type":"json_object"}`;
     *   null for plain text.
     */
    suspend fun chat(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        temperature: Double = 0.2,
        maxTokens: Int = 1500,
        responseFormat: JSONObject? = null,
    ): String

    /** The same request, with the tokens it used. */
    suspend fun chatWithUsage(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        temperature: Double = 0.2,
        maxTokens: Int = 1500,
        responseFormat: JSONObject? = null,
    ): ChatReply = ChatReply(chat(apiKey, model, system, user, temperature, maxTokens, responseFormat))
}

/** Speech recognition, separated out so the pipeline can be tested without the network. */
interface SpeechToText {
    /** [audio] is a WAV or M4A file; [fileName] says which ("speech.wav", "speech.m4a"). */
    suspend fun transcribe(apiKey: String, audio: ByteArray, fileName: String, model: String, language: String?, prompt: String?): AsrResult

    /** Opens the connection ahead of the first request, so it doesn't wait for the handshake. Best effort. */
    suspend fun warm() {}
}

/**
 * A request without a key: the server refuses it at once, but the connection (DNS, TCP, TLS) stays
 * open in OkHttp's pool and the first real request of a session reuses it. Errors are ignored.
 */
internal fun warmUp(http: OkHttpClient, url: String) {
    runCatching {
        http.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url(url).head().build()).execute().close()
    }
}

/** Minimal client for Groq's OpenAI-compatible API (free tier at console.groq.com). */
class GroqClient(private val http: OkHttpClient) : ChatBackend, SpeechToText {
    private val base = "https://api.groq.com/openai/v1"
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** Called with Groq's rate-limit headers after every answer (requests left today, tokens left this minute). */
    var onLimit: ((model: String, limit: GroqLimit) -> Unit)? = null

    override suspend fun warm() = withContext(Dispatchers.IO) {
        warmUp(http, "$base/models")
    }

    override suspend fun transcribe(
        apiKey: String,
        audio: ByteArray,
        fileName: String,
        model: String,
        language: String?,
        prompt: String?,
    ): AsrResult = withContext(Dispatchers.IO) {
        val mime = if (fileName.endsWith(".m4a")) "audio/mp4" else "audio/wav"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, audio.toRequestBody(mime.toMediaType()))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .apply {
                if (!language.isNullOrBlank()) addFormDataPart("language", language)
                if (!prompt.isNullOrBlank()) addFormDataPart("prompt", prompt)
            }
            .build()
        val json = execute(
            model,
            Request.Builder().url("$base/audio/transcriptions")
                .header("Authorization", "Bearer $apiKey")
                .post(body)
                .build(),
        )
        val segments = json.optJSONArray("segments")?.let { arr ->
            (0 until arr.length()).map { i ->
                val s = arr.getJSONObject(i)
                AsrSegment(
                    text = s.optString("text"),
                    noSpeechProb = s.optDouble("no_speech_prob", 0.0),
                    avgLogprob = s.optDouble("avg_logprob", 0.0),
                    compressionRatio = s.optDouble("compression_ratio", 1.0),
                )
            }
        } ?: emptyList()
        AsrResult(json.optString("text"), segments, json.optString("language").ifBlank { null })
    }

    override suspend fun chat(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        temperature: Double,
        maxTokens: Int,
        responseFormat: JSONObject?,
    ): String = chatWithUsage(apiKey, model, system, user, temperature, maxTokens, responseFormat).text

    override suspend fun chatWithUsage(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        temperature: Double,
        maxTokens: Int,
        responseFormat: JSONObject?,
    ): ChatReply = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("model", model)
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
            put("temperature", temperature)
            put("max_completion_tokens", maxTokens)
            if (responseFormat != null) put("response_format", responseFormat)
            when {
                // Reasoning models: think briefly and don't send the reasoning back.
                model.startsWith("openai/gpt-oss") -> {
                    put("reasoning_effort", "low")
                    put("include_reasoning", false)
                }
                model.contains("qwen3", ignoreCase = true) -> put("reasoning_effort", "none")
            }
        }
        val json = execute(
            model,
            Request.Builder().url("$base/chat/completions")
                .header("Authorization", "Bearer $apiKey")
                .post(payload.toString().toRequestBody(jsonType))
                .build(),
        )
        val usage = json.optJSONObject("usage")
        ChatReply(
            text = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content").trim(),
            inputTokens = usage?.optLong("prompt_tokens") ?: 0,
            outputTokens = usage?.optLong("completion_tokens") ?: 0,
            cachedTokens = usage?.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens") ?: 0,
        )
    }

    suspend fun listModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val json = execute(
            null,
            Request.Builder().url("$base/models").header("Authorization", "Bearer $apiKey").get().build(),
        )
        val data = json.optJSONArray("data") ?: JSONArray()
        (0 until data.length()).map { data.getJSONObject(it).optString("id") }.filter { it.isNotBlank() }
    }

    private fun execute(model: String?, request: Request): JSONObject {
        http.newCall(request).execute().use { resp ->
            if (model != null) reportLimit(model, resp)
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                var message = "HTTP ${resp.code}"
                var code: String? = null
                runCatching {
                    val err = JSONObject(text).getJSONObject("error")
                    message = err.optString("message", message)
                    code = err.optString("code").ifBlank { null }
                }
                val retryAfter = resp.header("retry-after")?.toDoubleOrNull()
                throw GroqException(resp.code, message, code, retryAfter)
            }
            return JSONObject(text)
        }
    }

    private fun reportLimit(model: String, resp: Response) {
        val cb = onLimit ?: return
        val reqLeft = resp.header("x-ratelimit-remaining-requests")?.toLongOrNull()
        val tokLeft = resp.header("x-ratelimit-remaining-tokens")?.toLongOrNull()
        if (reqLeft == null && tokLeft == null) return
        cb(
            model,
            GroqLimit(
                requestsLeft = reqLeft,
                requestsLimit = resp.header("x-ratelimit-limit-requests")?.toLongOrNull(),
                tokensLeft = tokLeft,
                tokensLimit = resp.header("x-ratelimit-limit-tokens")?.toLongOrNull(),
                at = System.currentTimeMillis(),
            ),
        )
    }
}

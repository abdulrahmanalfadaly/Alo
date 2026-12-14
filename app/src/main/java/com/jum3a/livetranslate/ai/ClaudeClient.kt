package com.jum3a.livetranslate.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Why a Claude request failed, so the translator can decide what to do next. */
class ClaudeException(val kind: Kind, message: String) : IOException(message) {
    enum class Kind { AUTH, RATE_LIMIT, BUSY, MODEL, REFUSED, NETWORK, OTHER }
}

/** What the translator needs from Claude (separate interface so it can be tested offline). */
interface ClaudeBackend {
    /** One interpretation request; returns the JSON text the model produced. */
    suspend fun interpret(apiKey: String, model: String, system: String, user: String, schema: JSONObject): String

    /**
     * Plain-text request. [cached] are blocks of the talk so far that never change once written
     * (served from the prompt cache); [fresh] is the new part. Effort: "low", "medium" or "high".
     */
    suspend fun complete(apiKey: String, model: String, system: String, cached: List<String>, fresh: String, effort: String): Reply =
        throw UnsupportedOperationException()

    /** Checks the key without spending tokens (lists the models). */
    suspend fun checkKey(apiKey: String)

    class Reply(
        val text: String,
        val inputTokens: Long = 0,
        val cacheReadTokens: Long = 0,
        val cacheWriteTokens: Long = 0,
        val outputTokens: Long = 0,
    )
}

/** Claude API via Anthropic's official Java SDK. Used only when the user adds their own Claude key. */
class ClaudeClient : ClaudeBackend {
    private val clients = ConcurrentHashMap<String, AnthropicClient>()

    private fun client(apiKey: String): AnthropicClient = clients.getOrPut(apiKey) {
        AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .maxRetries(1) // live speech: fall back to Groq rather than wait on long retries
            .timeout(Duration.ofSeconds(60))
            .build()
    }

    override suspend fun interpret(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        schema: JSONObject,
    ): String = withContext(Dispatchers.IO) {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            // The fixed instructions come first and are marked for caching; only the user message changes.
            .systemOfBetaTextBlockParams(
                listOf(
                    BetaTextBlockParam.builder()
                        .text(system)
                        .cacheControl(BetaCacheControlEphemeral.builder().build())
                        .build(),
                ),
            )
            .addUserMessage(user)
            .outputConfig(
                BetaOutputConfig.builder()
                    // Live interpretation: keep thinking short so the English/Arabic arrives quickly.
                    .effort(BetaOutputConfig.Effort.LOW)
                    .format(BetaJsonOutputFormat.builder().schema(schemaOf(schema)).build())
                    .build(),
            )
            .apply {
                // If Claude declines a passage, the server retries it on a fallback model.
                if (hasServerFallback(model)) {
                    fallbacksDefault()
                    addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                }
            }
            .build()
        val message = try {
            client(apiKey).beta().messages().create(params)
        } catch (e: Exception) {
            throw classify(e)
        }
        if (message.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
            throw ClaudeException(ClaudeException.Kind.REFUSED, "Claude declined this passage")
        }
        message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
    }

    override suspend fun complete(
        apiKey: String,
        model: String,
        system: String,
        cached: List<String>,
        fresh: String,
        effort: String,
    ): ClaudeBackend.Reply = withContext(Dispatchers.IO) {
        val cache = BetaCacheControlEphemeral.builder().build()
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(system).cacheControl(cache).build()))
            .addUserMessageOfContentBlockParams(
                // Finished blocks of the talk never change, so everything up to the last one is read
                // from the cache (earlier requests wrote it); only the new part is processed in full.
                cached.mapIndexed { i, text ->
                    val block = BetaTextBlockParam.builder().text(text)
                    if (i == cached.lastIndex) block.cacheControl(cache)
                    BetaContentBlockParam.ofText(block.build())
                } + BetaContentBlockParam.ofText(fresh),
            )
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(effort)).build())
            .apply {
                if (hasServerFallback(model)) {
                    fallbacksDefault()
                    addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                }
            }
            .build()
        val message = try {
            client(apiKey).beta().messages().create(params)
        } catch (e: Exception) {
            throw classify(e)
        }
        if (message.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
            throw ClaudeException(ClaudeException.Kind.REFUSED, "Claude declined this passage")
        }
        val usage = message.usage()
        ClaudeBackend.Reply(
            text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString(""),
            inputTokens = usage.inputTokens(),
            cacheReadTokens = usage.cacheReadInputTokens().orElse(0L),
            cacheWriteTokens = usage.cacheCreationInputTokens().orElse(0L),
            outputTokens = usage.outputTokens(),
        )
    }

    override suspend fun checkKey(apiKey: String) = withContext(Dispatchers.IO) {
        try {
            client(apiKey).models().list()
            Unit
        } catch (e: Exception) {
            throw classify(e)
        }
    }

    private fun hasServerFallback(model: String) =
        model.startsWith("claude-opus-5-5") || model.startsWith("claude-sonnet-5-5") || model.startsWith("claude-fable-5")

    private fun classify(e: Exception): ClaudeException = when (e) {
        is ClaudeException -> e
        is UnauthorizedException, is PermissionDeniedException ->
            ClaudeException(ClaudeException.Kind.AUTH, "Claude key rejected")
        is RateLimitException -> ClaudeException(ClaudeException.Kind.RATE_LIMIT, "Claude rate limit reached")
        is OverloadedException, is InternalServerException ->
            ClaudeException(ClaudeException.Kind.BUSY, "Claude is busy")
        is NotFoundException -> ClaudeException(ClaudeException.Kind.MODEL, "This Claude model isn't available on your key")
        is BadRequestException -> ClaudeException(ClaudeException.Kind.OTHER, e.message ?: "Claude rejected the request")
        is AnthropicIoException -> ClaudeException(ClaudeException.Kind.NETWORK, "Can't reach Claude")
        is AnthropicServiceException -> ClaudeException(ClaudeException.Kind.OTHER, e.message ?: "Claude error")
        else -> ClaudeException(ClaudeException.Kind.OTHER, e.message ?: e.javaClass.simpleName)
    }

    /** Our JSON schema (org.json) as the SDK's schema object. */
    private fun schemaOf(schema: JSONObject): BetaJsonOutputFormat.Schema {
        val b = BetaJsonOutputFormat.Schema.builder()
        for (key in schema.keys()) b.putAdditionalProperty(key, JsonValue.from(plain(schema.get(key))))
        return b.build()
    }

    private fun plain(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { plain(v.get(it)) }
        is JSONArray -> (0 until v.length()).map { plain(v.get(it)) }
        JSONObject.NULL -> null
        else -> v
    }
}

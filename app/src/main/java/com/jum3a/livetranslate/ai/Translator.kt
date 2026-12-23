package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.usage.CallUsage
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Interprets live speech-recognition text into one or two languages, the way a human interpreter
 * would rather than line by line.
 *
 * With a Claude key, Claude does it from a few lines of instruction and the whole talk so far
 * ([ClaudeInterpreter]). Otherwise (or when Claude can't answer) the free Groq models do it with a
 * structured prompt:
 * - repair the recognition errors using the context;
 * - translate only complete sentences and hold back an unfinished tail ("carry"), joined to the next chunk;
 * - use the last few interpreted lines and a running summary of the talk for consistency.
 *
 * Models are tried in order. A rate-limited model cools down for the time Groq asks for; a retired
 * one is skipped for the rest of the session.
 */
class Translator(
    private val backend: ChatBackend,
    private val claude: ClaudeBackend? = null,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    /** Use Claude for this request (the user's own key and chosen model). */
    data class ClaudeChoice(val apiKey: String, val model: String)

    /**
     * Called for every AI request that may be billed (translations and summaries), for the usage
     * meter: also a Claude request that was declined, cut off or abandoned, and each retry.
     */
    @Volatile var onUsage: ((CallUsage) -> Unit)? = null

    /** Why Claude isn't being used right now (shown to the user), or null when all is well. */
    @Volatile
    var claudeProblem: String? = null
        private set

    @Volatile private var claudeCoolUntil = 0L
    /** "key|model" that Claude rejected; not retried until the key or model changes. */
    @Volatile private var claudeRejected: String? = null

    /** A line that was already interpreted, given back as context. */
    data class Turn(val source: String, val text: String?, val text2: String?)

    data class Request(
        /** Context: the mode's description and the listener's notes (may be empty). */
        val setting: String,
        /** Running summary of the talk so far (may be empty). */
        val summary: String,
        /** The last few interpreted lines, oldest first. */
        val previous: List<Turn>,
        /** Unfinished speech held back from the previous chunk. */
        val carry: String,
        /** The new speech-recognition text. */
        val speech: String,
        /** The spoken language's name, or "" if unknown (then it is detected). */
        val from: String,
        /** The language(s) to translate into: one or two. */
        val targets: List<String>,
        /** Translate everything now and hold nothing back (end of the talk, or a retry). */
        val finish: Boolean,
        /** For Claude: every line interpreted so far, oldest first (it reads the whole talk). */
        val history: List<Turn> = emptyList(),
        /** For Claude: the Speed setting (how pieces are handled, how hard it thinks). */
        val mode: ClaudeInterpreter.Mode = ClaudeInterpreter.Mode.BALANCED,
        /**
         * [from] was chosen by the user, not detected on this piece. Claude is told the language only
         * then: a per-piece guess is often wrong (Quran verses heard as "English") and would change
         * Claude's instructions, so its cached copy of the talk couldn't be reused.
         */
        val fromChosen: Boolean = true,
    ) {
        val joined: String get() = listOf(carry, speech).filter { it.isNotBlank() }.joinToString(" ") { it.trim() }
        val two: Boolean get() = targets.size > 1
    }

    data class Result(
        /** The (repaired) original text of the part that was translated. */
        val source: String,
        /** Translation into the first target language. */
        val text: String?,
        /** Translation into the second target language, if any. */
        val text2: String?,
        /** Unfinished speech held back, to be completed with the next chunk. */
        val carry: String,
        val model: String,
        /** Claude's corrected translation of the previous line (first language), if it changed it. */
        val revised: String? = null,
        /** Claude's corrected translation of the previous line (second language), if it changed it. */
        val revised2: String? = null,
        /** Claude held the whole piece back (in [carry]) to translate it with the rest of the thought. */
        val waiting: Boolean = false,
        /** The request that produced this result: model, tokens, cost, time. */
        val usage: CallUsage? = null,
    ) {
        val isEmpty: Boolean get() = text.isNullOrBlank() && text2.isNullOrBlank()
        val revisesPrevious: Boolean get() = !revised.isNullOrBlank() || !revised2.isNullOrBlank()
    }

    private fun count(usage: List<CallUsage>) = usage.forEach { onUsage?.invoke(it) }

    private val deadModels: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val coolUntil = ConcurrentHashMap<String, Long>()
    /** Models that rejected a JSON schema / JSON mode: use the next simpler output format for them. */
    private val noSchema: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val noJson: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Interprets one chunk. With [claudeChoice], Claude is used first; if it can't answer (bad key,
     * limit, outage, declined passage), the free Groq models take over automatically.
     */
    /** [onPartial]: Claude's translation so far (first and second language), while it is still writing. */
    suspend fun translate(
        apiKey: String,
        models: List<String>,
        req: Request,
        claudeChoice: ClaudeChoice? = null,
        onPartial: ((String?, String?) -> Unit)? = null,
    ): Result {
        val result = tryClaude(claudeChoice, req, onPartial)
            ?: withModels(models) { model -> attempt(apiKey, model, req, FORMAT_SCHEMA) }
        // A suspiciously long "unfinished" tail would delay too much speech: translate everything instead.
        if (!req.finish && !result.waiting && result.carry.length > MAX_CARRY_CHARS) {
            return translate(apiKey, models, req.copy(finish = true), claudeChoice, onPartial)
        }
        return result
    }

    private suspend fun tryClaude(choice: ClaudeChoice?, req: Request, onPartial: ((String?, String?) -> Unit)? = null): Result? {
        val api = claude ?: return null
        if (choice == null || choice.apiKey.isBlank()) {
            claudeProblem = null
            return null
        }
        val id = "${choice.apiKey}|${choice.model}"
        if (id == claudeRejected || System.currentTimeMillis() < claudeCoolUntil) return null
        val started = System.currentTimeMillis()
        return try {
            // Claude gets only a few lines of instruction and the whole talk so far, and works out the rest itself.
            // Counted as soon as Claude answers, before the answer is read, so nothing billed is missed.
            val interpreter = ClaudeInterpreter(api).also { i ->
                i.onReply = { reply -> count(ClaudeInterpreter.billed(reply, choice.model, System.currentTimeMillis() - started)) }
            }
            val result = interpreter.interpret(
                choice.apiKey, choice.model, req.setting, if (req.fromChosen) req.from else "", req.targets,
                history = req.history.ifEmpty { req.previous },
                carry = req.carry, speech = req.speech,
                // A retry of an older line is translated on its own: the line before it isn't "previous".
                revise = !req.finish,
                mode = req.mode,
                notes = req.summary,
                onPartial = onPartial,
            )
            claudeProblem = null
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ClaudeException) {
            count(e.spent)
            when (e.kind) {
                ClaudeException.Kind.AUTH -> {
                    claudeRejected = id
                    claudeProblem = "Claude key rejected · using Groq"
                }
                ClaudeException.Kind.MODEL -> {
                    claudeRejected = id
                    claudeProblem = "Claude model unavailable · using Groq"
                }
                ClaudeException.Kind.RATE_LIMIT -> {
                    claudeCoolUntil = System.currentTimeMillis() + 60_000
                    claudeProblem = "Claude limit · using Groq for a minute"
                }
                ClaudeException.Kind.REFUSED -> Unit // just this passage goes to Groq
                else -> {
                    claudeCoolUntil = System.currentTimeMillis() + 15_000
                    claudeProblem = "${e.message} · using Groq"
                }
            }
            null
        } catch (e: Exception) {
            claudeCoolUntil = System.currentTimeMillis() + 15_000
            claudeProblem = "Claude error · using Groq"
            null
        }
    }

    /**
     * Updates the running summary of the talk from the given lines. With a Claude key, Claude Haiku
     * writes it; otherwise (or if that fails) the small Groq models do. Best effort: returns null if
     * no model is available, and the interpretation simply continues with the old summary.
     */
    suspend fun summarize(
        apiKey: String,
        models: List<String>,
        setting: String,
        current: String,
        recent: List<Turn>,
        claudeChoice: ClaudeChoice? = null,
    ): String? {
        if (recent.isEmpty()) return null
        val perLine = if (recent.size > 10) 220 else 400
        val user = buildString {
            appendLine("SETTING: ${setting.ifBlank { "(general)" }}")
            appendLine("CURRENT NOTES: ${current.ifBlank { "(none yet)" }}")
            appendLine("LATEST INTERPRETED LINES (oldest first):")
            recent.forEachIndexed { i, t ->
                appendLine("${i + 1}. Said: ${t.source.take(perLine)}")
                t.text?.let { appendLine("   Translation: ${it.take(perLine)}") }
                t.text2?.let { appendLine("   Second translation: ${it.take(perLine)}") }
            }
            appendLine()
            appendLine(
                "Write the updated notes in English, at most 100 words, as four short lines:\n" +
                    "Topic: …\nPoints so far: …\nNames: …\nTerms: original term → translation used\n" +
                    "Keep what is still relevant, drop what isn't. No commentary.",
            )
        }
        val api = claude
        if (api != null && claudeChoice != null && claudeChoice.apiKey.isNotBlank()) {
            val started = System.currentTimeMillis()
            val viaClaude = try {
                val reply = api.complete(claudeChoice.apiKey, SUMMARY_CLAUDE_MODEL, SUMMARY_SYSTEM, emptyList(), user, "low", 20_000)
                count(ClaudeInterpreter.billed(reply, SUMMARY_CLAUDE_MODEL, System.currentTimeMillis() - started))
                reply.text.trim()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                (e as? ClaudeException)?.let { count(it.spent) }
                null
            }
            if (!viaClaude.isNullOrBlank()) return viaClaude.take(900)
        }
        return runCatching {
            withModels(models, rounds = 1) { model ->
                val started = System.currentTimeMillis()
                val reply = backend.chatWithUsage(apiKey, model, SUMMARY_SYSTEM, user, temperature = 0.1, maxTokens = 700)
                onUsage?.invoke(groqUsage(model, reply, System.currentTimeMillis() - started))
                reply.text.trim().takeIf { it.isNotBlank() } ?: throw IOException("empty summary")
            }
        }.getOrNull()?.take(900)
    }

    private fun groqUsage(model: String, reply: ChatReply, ms: Long) = CallUsage(
        model = model,
        inputTokens = reply.inputTokens - reply.cachedTokens,
        outputTokens = reply.outputTokens,
        cacheReadTokens = reply.cachedTokens,
        ms = ms,
    )

    // ------------------------------------------------------------------------ model handling

    private suspend fun <T> withModels(models: List<String>, rounds: Int = 2, block: suspend (String) -> T): T {
        if (models.isEmpty()) throw IOException("No translation models set. Check Settings.")
        var lastError: Exception? = null
        for (round in 0 until rounds) {
            for (model in models) {
                if (model in deadModels) continue
                if ((coolUntil[model] ?: 0L) > System.currentTimeMillis()) continue
                try {
                    return block(model)
                } catch (e: GroqException) {
                    lastError = e
                    when {
                        e.isAuth -> throw e
                        e.isRateLimit -> {
                            val waitSec = (e.retryAfterSec ?: 20.0).coerceIn(2.0, 300.0)
                            coolUntil[model] = System.currentTimeMillis() + (waitSec * 1000).toLong()
                        }
                        e.isModelUnavailable -> deadModels += model
                        // Other server errors: try the next model.
                    }
                } catch (e: IOException) {
                    lastError = e
                }
            }
            if (round < rounds - 1) {
                val now = System.currentTimeMillis()
                val soonest = models.filter { it !in deadModels }.mapNotNull { coolUntil[it] }.minOrNull()
                sleep(((soonest ?: (now + 3000)) - now).coerceIn(1000L, 20_000L))
            }
        }
        throw lastError ?: IOException("No translation model is available right now.")
    }

    /** One request to one model, stepping down to a simpler output format if the model rejects one. */
    private suspend fun attempt(apiKey: String, model: String, req: Request, format: Int): Result {
        val level = when {
            model in noJson -> FORMAT_PLAIN
            model in noSchema || !supportsSchema(model) -> minOf(format, FORMAT_JSON)
            else -> format
        }
        val responseFormat = when (level) {
            FORMAT_SCHEMA -> schemaFormat(req.two)
            FORMAT_JSON -> JSONObject().put("type", "json_object")
            else -> null
        }
        val started = System.currentTimeMillis()
        val reply = try {
            backend.chatWithUsage(
                apiKey, model, SYSTEM_PROMPT, userPrompt(req, level != FORMAT_PLAIN),
                temperature = 0.2,
                maxTokens = if (req.two) 2200 else 1600,
                responseFormat = responseFormat,
            )
        } catch (e: GroqException) {
            if (level > FORMAT_PLAIN && isFormatError(e)) {
                // This model (or this answer) didn't work with structured output: try a simpler format.
                if (isUnsupported(e)) {
                    if (level == FORMAT_SCHEMA) noSchema += model else noJson += model
                }
                return attempt(apiKey, model, req, level - 1)
            }
            throw e
        }
        val usage = groqUsage(model, reply, System.currentTimeMillis() - started)
        onUsage?.invoke(usage)
        return parse(reply.text, req, model).copy(usage = usage)
    }

    private fun isFormatError(e: GroqException): Boolean {
        if (e.httpCode != 400) return false
        val m = (e.message.orEmpty() + " " + e.errorCode.orEmpty()).lowercase()
        return "json" in m || "schema" in m || "response_format" in m || "validate" in m
    }

    private fun isUnsupported(e: GroqException): Boolean {
        val m = e.message.orEmpty().lowercase()
        return "not supported" in m || "unsupported" in m || "does not support" in m
    }

    private fun supportsSchema(model: String) =
        model.startsWith("openai/gpt-oss") || model.startsWith("qwen/qwen3.8") || model.startsWith("meta-models/muse")

    // ------------------------------------------------------------------------ prompts

    internal fun userPrompt(req: Request, json: Boolean): String = buildString {
        appendLine("SETTING: ${req.setting.trim().ifBlank { "(general)" }}")
        appendLine("FROM: ${req.from.ifBlank { "detect" }}")
        appendLine("NOTES: ${req.summary.trim().ifBlank { "(none yet)" }}")
        if (req.previous.isNotEmpty()) {
            appendLine("PREVIOUS (oldest first, already interpreted, do not repeat):")
            val limit = if (req.two) 220 else 300
            req.previous.forEachIndexed { i, t ->
                appendLine("${i + 1}. Said: ${t.source.take(limit)}")
                t.text?.let { appendLine("   ${req.targets[0]}: ${it.take(limit)}") }
                if (req.two) t.text2?.let { appendLine("   ${req.targets[1]}: ${it.take(limit)}") }
            }
        } else {
            appendLine("PREVIOUS: (this is the start of the talk)")
        }
        appendLine("CARRY: ${req.carry.trim().ifBlank { "(none)" }}")
        appendLine("NEW: ${req.speech.trim()}")
        appendLine("TO: ${req.targets.joinToString(" and ")}")
        appendLine(
            if (req.finish) "FINISH: yes (translate everything now; carry must be empty)"
            else "FINISH: no (you may hold back an unfinished last sentence in carry)",
        )
        if (json) {
            append("Reply with JSON only, keys: source, translation (${req.targets[0]}), ")
            if (req.two) append("translation2 (${req.targets[1]}), ")
            append("carry.")
        } else {
            append("Reply with the ${req.targets[0]} translation only.")
        }
    }

    /** The JSON schema of one interpretation, with a second translation when [two]. */
    internal fun schema(two: Boolean): JSONObject {
        val keys = buildList {
            add("source")
            add("translation")
            if (two) add("translation2")
            add("carry")
        }
        val props = JSONObject()
        keys.forEach { props.put(it, JSONObject().put("type", "string")) }
        return JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("required", JSONArray(keys))
            .put("additionalProperties", false)
    }

    private fun schemaFormat(two: Boolean): JSONObject =
        JSONObject()
            .put("type", "json_schema")
            .put(
                "json_schema",
                JSONObject().put("name", "interpretation").put("strict", true).put("schema", schema(two)),
            )

    // ------------------------------------------------------------------------ parsing

    internal fun parse(raw: String, req: Request, model: String): Result {
        val json = extractJson(raw)
        if (json == null) {
            // Plain-text answer: all of it is the translation, nothing held back.
            val text = clean(raw)
            return Result(
                source = if (text.isBlank()) "" else req.joined,
                text = text.ifBlank { null },
                text2 = null,
                carry = "",
                model = model,
            )
        }
        val text = clean(json.optString("translation")).ifBlank { null }
        val text2 = if (req.two) clean(json.optString("translation2")).ifBlank { null } else null
        val carry = if (req.finish) "" else json.optString("carry").trim().let { if (isEmptyMarker(it)) "" else it }
        var source = json.optString("source").trim()
        // The repaired text should cover only what was translated, not the held-back tail.
        if (carry.isNotEmpty() && source.endsWith(carry)) source = source.removeSuffix(carry).trim()
        if (source.isBlank() && (text != null || text2 != null)) source = req.joined
        return Result(source, text, text2, carry, model)
    }

    private fun extractJson(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }

    private fun clean(s: String): String {
        var t = s.trim()
        t = t.replace(Regex("^(translation|terjemahan)\\s*:\\s*", RegexOption.IGNORE_CASE), "")
        if (t.length >= 2 && t.first() == '"' && t.last() == '"') t = t.substring(1, t.length - 1)
        t = t.trim()
        return if (isEmptyMarker(t)) "" else t
    }

    private fun isEmptyMarker(s: String) = s.isBlank() || s == "…" || s == "..." || s.equals("(none)", true)

    companion object {
        /** Longer "unfinished" tails than this are not held back. */
        const val MAX_CARRY_CHARS = 220

        private const val FORMAT_PLAIN = 0
        private const val FORMAT_JSON = 1
        private const val FORMAT_SCHEMA = 2

        /** Claude writes the summary with its smallest model: it is cheap and the notes are short. */
        const val SUMMARY_CLAUDE_MODEL = "claude-haiku-5-5"

        private const val SUMMARY_SYSTEM =
            "You keep brief running notes about a talk that is being interpreted live, " +
                "so the interpreter stays consistent. Be factual and concise."

        /** Identical on every request so it is served from Groq's prompt cache. */
        internal val SYSTEM_PROMPT = """
You are an expert live interpreter. Someone is speaking, their words are captured by speech recognition (ASR), and reach you in chunks of about ten seconds. You give a listener a faithful, natural and easy-to-follow interpretation in the requested language(s).

Each request contains:
- SETTING: what kind of talk it is, and notes from the listener. May be general.
- FROM: the spoken language, or "detect".
- NOTES: a running summary of the talk so far (topic, points, names, terms). May be empty.
- PREVIOUS: the last lines you already interpreted. Use them only for continuity; never translate them again.
- CARRY: the unfinished end of the previous chunk that you held back. It comes directly before NEW.
- NEW: the new ASR text.
- TO: the language(s) to translate into.
- FINISH: whether you must translate everything now.

Steps:
1. Join CARRY and NEW. Repair the ASR text using the context and the setting: misheard words, wrong word boundaries, missing punctuation, mangled names and terms. Do not invent content that was not said.
2. Translate every complete sentence. If the text ends in the middle of a sentence or thought, leave that unfinished tail untranslated and return it, in the original language, as "carry" (at most about 15 words); it will be joined with the next chunk. If FINISH is yes, translate everything and return an empty carry.
3. "source" is the repaired original text of exactly the part you translated, without the carry.

How to translate:
- Translate the meaning, in fluent complete sentences, not word for word. Be faithful and complete: no summarising, no additions, no commentary or notes.
- Use PREVIOUS and NOTES to resolve pronouns, references and ambiguous words, and keep names and terminology the same as you translated them before.
- Leave out pure fillers and stammered repetitions when they add nothing.
- Use the natural register of the target language for this kind of talk. Keep technical terms recognisable.
- If the speech is already in the target language, give it back cleaned up.
- If the text is only noise, music or unintelligible, return empty strings.

Reply with a single JSON object and nothing else, with the keys named in the request: "source", "translation" (into the first TO language), "translation2" (into the second TO language, only when there are two) and "carry".
""".trim()
    }
}

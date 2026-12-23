package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.usage.CallUsage
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Claude as the interpreter sitting between two people (Conversation). It gets a few lines of
 * instruction, the conversation so far (who said what, and how it was interpreted) and the new turn,
 * and it decides itself who spoke (people mix languages) and how to say it in the other language.
 * Without a Claude key, or when Claude can't answer, the free Groq models get the same request.
 */
class ConversationInterpreter(
    private val chat: ChatBackend,
    private val claude: ClaudeBackend?,
) {
    /** Called for every request that may be billed, for the usage meter. */
    @Volatile var onUsage: ((CallUsage) -> Unit)? = null

    /** Why Claude isn't being used right now (shown to the user), or null when all is well. */
    @Volatile var claudeProblem: String? = null
        private set
    @Volatile private var claudeCoolUntil = 0L
    @Volatile private var claudeRejected: String? = null

    /** One earlier turn: who said it (0 = person A, 1 = person B), what they said, how it was interpreted. */
    data class Turn(val side: Int, val said: String, val interpreted: String?)

    data class Request(
        /** Person A's and person B's languages (names). */
        val languageA: String,
        val languageB: String,
        val history: List<Turn>,
        val speech: String,
        /** Who probably said it, from the language heard and whose turn it is; null if unknown. */
        val guess: Int?,
        /** The speaker tapped My turn: [guess] is certain. */
        val sure: Boolean = false,
        /** The listener's notes (names, subject); may be empty. */
        val notes: String = "",
    ) {
        fun language(side: Int) = if (side == 0) languageA else languageB
    }

    data class Result(
        /** Who said it, as the interpreter understood it. */
        val side: Int,
        /** The interpretation for the other person, or (with [ask]) the request to say it again. */
        val text: String?,
        val keys: String? = null,
        val note: String? = null,
        /** Too unclear: [text] asks the speaker, in their own language, to say it again. */
        val ask: Boolean = false,
        val model: String = "",
        val usage: CallUsage? = null,
    ) {
        val isEmpty: Boolean get() = text.isNullOrBlank()
    }

    /** Claude, or Groq's [models] in order. [onPartial]: who is speaking and the words so far, while Claude writes. */
    suspend fun interpret(
        groqKey: String,
        models: List<String>,
        claudeKey: String?,
        claudeModel: String,
        req: Request,
        onPartial: ((Int, String) -> Unit)? = null,
    ): Result {
        tryClaude(claudeKey, claudeModel, req, onPartial)?.let { return it }
        var last: Exception? = null
        for (model in models) {
            try {
                val started = System.currentTimeMillis()
                val reply = chat.chatWithUsage(groqKey, model, system(req), plainHistory(req) + ask(req), temperature = 0.2, maxTokens = 900)
                val usage = CallUsage(
                    model = model, inputTokens = reply.inputTokens - reply.cachedTokens, outputTokens = reply.outputTokens,
                    cacheReadTokens = reply.cachedTokens, ms = System.currentTimeMillis() - started,
                )
                onUsage?.invoke(usage)
                return parse(reply.text, req).copy(model = model, usage = usage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GroqException) {
                if (e.isAuth) throw e
                last = e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("No translation model is available right now.")
    }

    private suspend fun tryClaude(key: String?, model: String, req: Request, onPartial: ((Int, String) -> Unit)?): Result? {
        val api = claude ?: return null
        if (key.isNullOrBlank()) {
            claudeProblem = null
            return null
        }
        val id = "$key|$model"
        if (id == claudeRejected || System.currentTimeMillis() < claudeCoolUntil) return null
        val started = System.currentTimeMillis()
        return try {
            val blocks = historyBlocks(req)
            val full = blocks.dropLast(1)
            val fresh = blocks.last() + ask(req)
            val reply = api.complete(
                key, model, system(req), full, fresh, effort = "low", timeoutMs = 20_000,
                onText = onPartial?.let { show -> { text: String -> partial(text, req)?.let { (side, words) -> show(side, words) } } },
            )
            ClaudeInterpreter.billed(reply, model, System.currentTimeMillis() - started).forEach { onUsage?.invoke(it) }
            claudeProblem = null
            parse(reply.text, req).copy(
                model = reply.model ?: model,
                usage = ClaudeInterpreter.usageOf(reply, model, System.currentTimeMillis() - started),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ClaudeException) {
            e.spent.forEach { onUsage?.invoke(it) }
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
                ClaudeException.Kind.REFUSED -> Unit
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
     * A short summary of the whole conversation in both languages, for History. Best effort: null if
     * no model answers.
     */
    suspend fun summarize(groqKey: String, models: List<String>, claudeKey: String?, req: Request): String? {
        if (req.history.isEmpty()) return null
        val ask = "Summarize this conversation in two or three short lines in ${req.languageA}, then the same in " +
            "${req.languageB}. Reply with only <a>${req.languageA} summary</a> <b>${req.languageB} summary</b>."
        val text = runCatching {
            if (claude != null && !claudeKey.isNullOrBlank()) {
                val started = System.currentTimeMillis()
                val reply = claude.complete(claudeKey, SUMMARY_MODEL, system(req), emptyList(), plainHistory(req) + ask, "low", 30_000)
                ClaudeInterpreter.billed(reply, SUMMARY_MODEL, System.currentTimeMillis() - started).forEach { onUsage?.invoke(it) }
                reply.text
            } else {
                null
            }
        }.getOrNull() ?: models.firstNotNullOfOrNull { model ->
            runCatching {
                val reply = chat.chatWithUsage(groqKey, model, system(req), plainHistory(req) + ask, temperature = 0.2, maxTokens = 700)
                onUsage?.invoke(CallUsage(model = model, inputTokens = reply.inputTokens, outputTokens = reply.outputTokens))
                reply.text
            }.getOrNull()
        } ?: return null
        val a = tag(text, "a")
        val b = tag(text, "b")
        return listOfNotNull(a, b).joinToString("\n\n").ifBlank { clean(text) }
    }

    /** One short phrase (the opening greeting) in [language]; null if no model answers. */
    suspend fun phrase(groqKey: String, models: List<String>, claudeKey: String?, text: String, language: String): String? {
        val ask = "Translate into $language, warm and natural, and reply with only the translation:\n$text"
        val system = "You translate short phrases."
        val reply = runCatching {
            if (claude != null && !claudeKey.isNullOrBlank()) {
                val started = System.currentTimeMillis()
                val r = claude.complete(claudeKey, SUMMARY_MODEL, system, emptyList(), ask, "low", 15_000)
                ClaudeInterpreter.billed(r, SUMMARY_MODEL, System.currentTimeMillis() - started).forEach { onUsage?.invoke(it) }
                r.text
            } else {
                null
            }
        }.getOrNull() ?: models.firstNotNullOfOrNull { model ->
            runCatching {
                val r = chat.chatWithUsage(groqKey, model, system, ask, temperature = 0.2, maxTokens = 200)
                onUsage?.invoke(CallUsage(model = model, inputTokens = r.inputTokens, outputTokens = r.outputTokens))
                r.text
            }.getOrNull()
        }
        return reply?.let(::clean)
    }

    // ------------------------------------------------------------------------ prompt

    /** The few lines of instruction: who the two people are, and how a good interpreter works. */
    internal fun system(req: Request) = buildString {
        append(
            "You are an interpreter sitting between two people talking face to face. Person A speaks ${req.languageA}; " +
                "person B speaks ${req.languageB}. Speech recognition hears them both, with mistakes, and people sometimes " +
                "mix in words from another language. Interpret each new turn for the other person: speak as the speaker " +
                "does, in first person, and keep the meaning and the tone natural in the other language.",
        )
        if (req.notes.isNotBlank()) append("\nNotes from person A: ").append(req.notes.trim())
    }

    /** The conversation so far in blocks of [BLOCK] turns (full blocks never change, so Claude caches them); the last block may be empty. */
    internal fun historyBlocks(req: Request): List<String> {
        val start = ClaudeInterpreter.windowStart(req.history.size)
        val turns = req.history.subList(start, req.history.size)
        val blocks = turns.chunked(BLOCK).map { lines -> lines.joinToString("") { line(it, req) } }.toMutableList()
        if (blocks.isEmpty() || turns.size % BLOCK == 0) blocks += ""
        if (blocks.size > 1 || turns.isNotEmpty()) blocks[0] = "The conversation so far:\n\n" + blocks[0]
        return blocks
    }

    private fun plainHistory(req: Request): String = historyBlocks(req).joinToString("")

    private fun line(t: Turn, req: Request): String = buildString {
        val who = if (t.side == 0) "A" else "B"
        val other = if (t.side == 0) "B" else "A"
        appendLine("$who: ${t.said}")
        t.interpreted?.let { appendLine("To $other: $it") }
        appendLine()
    }

    internal fun ask(req: Request): String = buildString {
        if (req.history.isEmpty()) appendLine("The conversation has just started.").appendLine()
        val who = when {
            req.guess == null -> ""
            req.sure -> " (person ${letter(req.guess)} said it)"
            else -> " (probably person ${letter(req.guess)})"
        }
        appendLine("New turn$who:")
        appendLine(req.speech.trim())
        appendLine()
        append(
            "Reply <to lang=\"${req.languageB}\">the interpretation</to> if A said it, or <to lang=\"${req.languageA}\">…</to> " +
                "if B did. Add <key>the numbers, prices, times or names in it</key> if there are any, and <note>a few words " +
                "for the listener</note> only when an idiom or a cultural point needs it. If it is too unclear to interpret, " +
                "reply only <ask>a short request, in the speaker's language, to say it again</ask>.",
        )
    }

    private fun letter(side: Int) = if (side == 0) "A" else "B"

    // ------------------------------------------------------------------------ reply

    internal fun parse(text: String, req: Request): Result {
        val guess = req.guess ?: 0
        ASK.find(text)?.let { m ->
            val words = clean(m.groupValues[1])
            if (words != null) return Result(side = guess, text = words, ask = true)
        }
        val to = TO.find(text)
        if (to == null) {
            // No tags (a small model may forget them): the whole reply is the interpretation.
            val plain = clean(text.replace(ANY_TAG, ""))
            return Result(side = guess, text = plain)
        }
        val side = sideFor(to.groupValues[1], req) ?: guess
        return Result(
            side = side,
            text = clean(to.groupValues[2]),
            keys = tag(text, "key"),
            note = tag(text, "note"),
        )
    }

    /** The language named in `<to lang="…">` is the listener's: the speaker is the other person. */
    internal fun sideFor(lang: String, req: Request): Int? {
        val l = lang.trim()
        val toA = l.equals(req.languageA, true)
        val toB = l.equals(req.languageB, true)
        return when {
            toA && !toB -> 1
            toB && !toA -> 0
            else -> null
        }
    }

    /** While Claude writes: who it says is speaking, and the whole words of the interpretation so far. */
    internal fun partial(text: String, req: Request): Pair<Int, String>? {
        val open = TO_OPEN.find(text) ?: return null
        val side = sideFor(open.groupValues[1], req) ?: req.guess ?: return null
        var body = text.substring(open.range.last + 1)
        val end = body.indexOf("</to>")
        if (end >= 0) {
            return clean(body.substring(0, end))?.let { side to it }
        }
        body.lastIndexOf('<').takeIf { it >= 0 }?.let { body = body.substring(0, it) }
        val wordEnd = body.indexOfLast { it.isWhitespace() }
        if (wordEnd < 0) return null
        return clean(body.substring(0, wordEnd))?.let { side to it }
    }

    private fun tag(text: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)?.let(::clean)

    private fun clean(s: String): String? =
        s.trim().replace(Regex("\\n\\s*\\n+"), "\n").takeIf { it.isNotEmpty() && it != "…" && it != "..." && it != "-" }

    companion object {
        /** Turns per cached block of the conversation. */
        const val BLOCK = 10
        /** Summaries and the greeting: small, quick jobs. */
        const val SUMMARY_MODEL = "claude-haiku-5-5"
        private val TO = Regex("<to\\s+lang=\"([^\"]*)\"\\s*>(.*?)</to>", RegexOption.DOT_MATCHES_ALL)
        private val TO_OPEN = Regex("<to\\s+lang=\"([^\"]*)\"\\s*>")
        private val ASK = Regex("<ask>(.*?)</ask>", RegexOption.DOT_MATCHES_ALL)
        private val ANY_TAG = Regex("</?[a-z]+[^>]*>")
    }
}

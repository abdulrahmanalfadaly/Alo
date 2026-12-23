package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.usage.CallUsage
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Claude as the translator of a meeting around a table (Meeting). Each line is translated with the
 * meeting so far as context: who said what, in which language, and how it was translated. It also
 * catches the user up on the last few minutes and writes the notes at the end.
 * Without a Claude key, or when Claude can't answer, the Groq models get the same request.
 */
class MeetingInterpreter(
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

    /** One line of the meeting: who said it ("Speaker 1", or the name it was given), in what language, and its translation. */
    data class Line(val speaker: String, val language: String?, val said: String, val translated: String?, val bookmark: Boolean = false)

    data class Request(
        /** The user's language (name): what the meeting is translated into. */
        val myLanguage: String,
        /** This line's translation language (name): the user's, or the room's for the user's own words. */
        val target: String,
        val history: List<Line>,
        val speaker: String,
        val language: String?,
        val speech: String,
        /** Names and jargon from the user's notes and glossary; may be empty. */
        val terms: String = "",
    )

    data class Reply(val text: String?, val model: String, val usage: CallUsage?)

    /** The translation of the new line. [onPartial]: the whole words so far, while Claude writes. */
    suspend fun translate(
        groqKey: String,
        models: List<String>,
        claudeKey: String?,
        claudeModel: String,
        req: Request,
        onPartial: ((String) -> Unit)? = null,
    ): Reply {
        val blocks = historyBlocks(req.history)
        val r = ask(
            groqKey, models, claudeKey, claudeModel, system(req.myLanguage, req.terms), blocks.dropLast(1), blocks.last() + newLine(req),
            maxTokens = 900, timeoutMs = 20_000, onText = onPartial?.let { show -> { text: String -> partial(text)?.let(show) } },
        )
        return r.copy(text = r.text?.let(::clean))
    }

    /** "What did I miss": the last few minutes in a few short points, in the user's language. Null if no model answers. */
    suspend fun catchUp(groqKey: String, models: List<String>, claudeKey: String?, myLanguage: String, lines: List<Line>, terms: String): String? {
        if (lines.isEmpty()) return null
        val ask = "The listener looked away for a few minutes. In $myLanguage, sum up what was said in these lines in 2 to 4 " +
            "short points starting with •, saying who said what when it matters. Reply with only the points."
        return runCatching {
            ask(groqKey, models, claudeKey, SUMMARY_MODEL, system(myLanguage, terms), emptyList(), plain(lines) + ask, 600, 25_000).text
        }.getOrNull()?.let(::clean)
    }

    /** The notes at the end: a short summary, the decisions and the action items, in the user's language. */
    suspend fun summarize(
        groqKey: String,
        models: List<String>,
        claudeKey: String?,
        claudeModel: String,
        myLanguage: String,
        lines: List<Line>,
        terms: String,
    ): String? {
        if (lines.isEmpty()) return null
        val ask = "Write the notes of this meeting in $myLanguage: a summary in two or three lines, then the decisions, then the " +
            "action items (who does what, and by when if it was said). Put each part under its heading (Summary, Decisions, " +
            "Action items, in $myLanguage), points starting with •, and \"—\" under a heading with nothing. Lines marked ★ were " +
            "bookmarked as key moments. Plain text only."
        return runCatching {
            ask(groqKey, models, claudeKey, claudeModel, system(myLanguage, terms), emptyList(), plain(lines) + ask, 1500, 60_000).text
        }.getOrNull()?.let(::clean)
    }

    // ------------------------------------------------------------------------ calls

    private suspend fun ask(
        groqKey: String,
        models: List<String>,
        claudeKey: String?,
        claudeModel: String,
        system: String,
        cached: List<String>,
        fresh: String,
        maxTokens: Int,
        timeoutMs: Long,
        onText: ((String) -> Unit)? = null,
    ): Reply {
        tryClaude(claudeKey, claudeModel, system, cached, fresh, timeoutMs, onText)?.let { return it }
        var last: Exception? = null
        for (model in models) {
            try {
                val started = System.currentTimeMillis()
                val reply = chat.chatWithUsage(groqKey, model, system, cached.joinToString("") + fresh, temperature = 0.2, maxTokens = maxTokens)
                val usage = CallUsage(
                    model = model, inputTokens = reply.inputTokens - reply.cachedTokens, outputTokens = reply.outputTokens,
                    cacheReadTokens = reply.cachedTokens, ms = System.currentTimeMillis() - started,
                )
                onUsage?.invoke(usage)
                return Reply(reply.text, model, usage)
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

    private suspend fun tryClaude(
        key: String?,
        model: String,
        system: String,
        cached: List<String>,
        fresh: String,
        timeoutMs: Long,
        onText: ((String) -> Unit)?,
    ): Reply? {
        val api = claude ?: return null
        if (key.isNullOrBlank()) {
            claudeProblem = null
            return null
        }
        val id = "$key|$model"
        if (id == claudeRejected || System.currentTimeMillis() < claudeCoolUntil) return null
        val started = System.currentTimeMillis()
        return try {
            val reply = api.complete(key, model, system, cached, fresh, effort = "low", timeoutMs = timeoutMs, onText = onText)
            ClaudeInterpreter.billed(reply, model, System.currentTimeMillis() - started).forEach { onUsage?.invoke(it) }
            claudeProblem = null
            Reply(reply.text, reply.model ?: model, ClaudeInterpreter.usageOf(reply, model, System.currentTimeMillis() - started))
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

    // ------------------------------------------------------------------------ prompt

    internal fun system(myLanguage: String, terms: String) = buildString {
        append(
            "You translate a meeting for a listener who speaks $myLanguage. Several people talk around a table; speech " +
                "recognition writes down what each one says, with mistakes, and labels the voices, which may be wrong. People " +
                "may speak different languages. Translate each new line faithfully and naturally into the language asked, " +
                "keeping the speaker's meaning and tone, in first person as they said it.",
        )
        if (terms.isNotBlank()) append("\nNames and terms: ").append(terms.trim())
    }

    /** The meeting so far in blocks of [BLOCK] lines (full blocks never change, so Claude caches them); the last block may be empty. */
    internal fun historyBlocks(history: List<Line>): List<String> {
        val start = ClaudeInterpreter.windowStart(history.size)
        val lines = history.subList(start, history.size)
        val blocks = lines.chunked(BLOCK).map { it.joinToString("") { l -> line(l) } }.toMutableList()
        if (blocks.isEmpty() || lines.size % BLOCK == 0) blocks += ""
        if (lines.isNotEmpty()) blocks[0] = "The meeting so far:\n\n" + blocks[0]
        return blocks
    }

    private fun plain(lines: List<Line>) = "The meeting:\n\n" + lines.joinToString("") { line(it) }

    private fun line(l: Line): String = buildString {
        if (l.bookmark) append("★ ")
        append(l.speaker)
        l.language?.let { append(" ($it)") }
        appendLine(": ${l.said}")
        l.translated?.takeIf { it != l.said }?.let { appendLine("→ $it") }
        appendLine()
    }

    internal fun newLine(req: Request): String = buildString {
        if (req.history.isEmpty()) appendLine("The meeting has just started.").appendLine()
        append("New line, ").append(req.speaker)
        req.language?.let { append(" ($it)") }
        appendLine(":")
        appendLine(req.speech.trim())
        appendLine()
        append("Reply with only its translation into ${req.target}. If it is already in ${req.target}, reply with it unchanged.")
    }

    /** While Claude writes: the whole words so far. */
    internal fun partial(text: String): String? {
        var body = text
        body.lastIndexOf('<').takeIf { it >= 0 && body.indexOf('>', it) < 0 }?.let { body = body.substring(0, it) }
        val wordEnd = body.indexOfLast { it.isWhitespace() }
        if (wordEnd < 0) return null
        return clean(body.substring(0, wordEnd))
    }

    private fun clean(s: String): String? =
        s.replace(ANY_TAG, "").trim().replace(Regex("\\n\\s*\\n\\s*\\n+"), "\n\n")
            .takeIf { it.isNotEmpty() && it != "…" && it != "..." && it != "-" }

    companion object {
        /** Lines per cached block of the meeting. */
        const val BLOCK = 10
        /** "What did I miss": a small, quick job. */
        const val SUMMARY_MODEL = "claude-haiku-5-5"
        private val ANY_TAG = Regex("</?[a-z]+[^>]*>")
    }
}

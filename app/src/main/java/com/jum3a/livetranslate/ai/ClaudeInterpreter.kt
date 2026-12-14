package com.jum3a.livetranslate.ai

/**
 * Claude as a live interpreter, kept deliberately simple: a few lines of instruction, the whole
 * talk so far (what was said, with Claude's own earlier translations) and the new few seconds of
 * speech. Seeing everything that was said lets Claude connect sentences, fix recognition errors
 * from the context and keep the same wording for the same ideas, without rules from us.
 *
 * Each piece is translated at once. When the new speech shows what the previous piece meant (it
 * finishes a cut-off sentence, makes a misheard word clear), Claude may rewrite that previous line,
 * and the app shows the edit. The Speed setting ([Mode]) changes how this works:
 * - Fast: tiny pieces, translated even mid-sentence; the line grows and is corrected as the sentence goes on.
 * - Balanced: pieces of a few seconds; the previous line is rewritten only when it really helps.
 * - Accurate: long pieces; Claude thinks harder and may wait for the rest of an unfinished thought.
 *
 * The talk so far is sent in blocks that never change once full, so it is read from the prompt cache.
 */
class ClaudeInterpreter(private val api: ClaudeBackend) {

    /** How the translation is paced (the Speed setting), and how hard Claude thinks. */
    enum class Mode(val effort: String) {
        FAST("low"),
        BALANCED("low"),
        ACCURATE("high"),
    }

    /** Optional: called with each reply, for measuring cost in tests. */
    var onReply: ((ClaudeBackend.Reply) -> Unit)? = null

    /**
     * [context]: the mode's description and the listener's notes (may be empty).
     * [from]: the spoken language's name, or "" to detect it. [targets]: one or two language names.
     * [revise]: the last line of [history] is the previous piece, which Claude may rewrite.
     * In [Mode.ACCURATE], Claude may hold back a piece that stops mid-thought (only when nothing is
     * held back already): the result is then [Translator.Result.waiting], with the speech in its carry.
     */
    suspend fun interpret(
        apiKey: String,
        model: String,
        context: String,
        from: String,
        targets: List<String>,
        history: List<Translator.Turn>,
        carry: String,
        speech: String,
        revise: Boolean,
        mode: Mode = Mode.BALANCED,
    ): Translator.Result {
        val newSpeech = listOf(carry, speech).filter { it.isNotBlank() }.joinToString(" ") { it.trim() }
        val previous = if (revise) history.lastOrNull() else null
        val earlier = if (previous != null) history.dropLast(1) else history
        val canWait = mode == Mode.ACCURATE && revise && carry.isBlank()
        val reply = api.complete(
            apiKey, model, system(context, from, mode), talkBlocks(earlier, targets),
            request(previous, newSpeech, targets, earlier.isEmpty() && previous == null, mode, canWait), mode.effort,
        )
        onReply?.invoke(reply)
        return parse(reply.text, newSpeech, targets, previous != null, model, canWait)
    }

    internal fun system(context: String, from: String, mode: Mode = Mode.BALANCED) = buildString {
        val pace = when (mode) {
            Mode.FAST -> "captures it a second or two at a time, and you translate each piece for a listener the moment " +
                "it arrives: speed matters most."
            Mode.BALANCED -> "captures it a few seconds at a time, and you translate each piece for a listener as soon as it arrives."
            Mode.ACCURATE -> "captures it in long pieces, and you translate them for a listener who wants the most accurate, " +
                "natural translation: take the time to get the meaning and the wording right."
        }
        appendLine("You are a live interpreter. Someone is speaking${if (from.isBlank()) "" else " in $from"}; speech recognition $pace")
        appendLine(
            "The transcript has recognition errors and cuts sentences anywhere. Use everything said so far to understand " +
                "what the speaker means, and write clear, natural sentences. Never repeat what you already translated.",
        )
        append(
            "When the speaker recites the Quran, a hadith or a du'a in Arabic, do not quote or reconstruct it from memory: " +
                "mark it as [Quran recitation] in the listener's language, then translate the speaker's own explanation.",
        )
        if (context.isNotBlank()) append("\n").append(context.trim())
    }

    /**
     * The talk so far in blocks of [BLOCK] lines. A full block never changes, so the cache keeps it;
     * the window moves in steps of [WINDOW_STEP] lines so it stays the same between requests.
     */
    internal fun talkBlocks(history: List<Translator.Turn>, targets: List<String>): List<String> {
        if (history.isEmpty()) return emptyList()
        val start = ((history.size - 1) / WINDOW_STEP - 1).coerceAtLeast(0) * WINDOW_STEP
        return history.subList(start, history.size).chunked(BLOCK).mapIndexed { i, lines ->
            buildString {
                if (i == 0) appendLine("The talk so far, with your translation:").appendLine()
                for (t in lines) appendTurn(t, targets)
            }
        }
    }

    private fun StringBuilder.appendTurn(t: Translator.Turn, targets: List<String>) {
        appendLine("Said: ${t.source}")
        t.text?.let { appendLine("${targets[0]}: $it") }
        if (targets.size > 1) t.text2?.let { appendLine("${targets[1]}: $it") }
        appendLine()
    }

    internal fun request(
        previous: Translator.Turn?,
        newSpeech: String,
        targets: List<String>,
        start: Boolean,
        mode: Mode = Mode.BALANCED,
        canWait: Boolean = false,
    ) = buildString {
        if (start) appendLine("The talk has just started.").appendLine()
        val two = targets.size > 1
        if (previous != null) {
            appendLine("Previous piece:")
            appendTurn(previous, targets)
        }
        appendLine("New speech:")
        appendLine(newSpeech)
        appendLine()
        append("Translate the new speech into ${targets[0]}")
        if (two) append(" and into ${targets[1]}")
        if (mode == Mode.FAST) append(" right away, even if it is only part of a sentence")
        append(". Reply with only <new>${targets[0]} translation</new>")
        if (two) append(" <new2>${targets[1]} translation</new2>")
        append(".")
        val previousTags = "<previous>…</previous>" + (if (two) " <previous2>…</previous2>" else "")
        if (previous != null && mode == Mode.FAST) {
            append(
                " The pieces are short and often stop mid-sentence. If the new speech continues the sentence of the previous " +
                    "piece, put that whole sentence so far in $previousTags, corrected now that you hear more, and leave <new> " +
                    "empty; use <new> only for words that start a new sentence. If your translation of the previous piece was " +
                    "wrong, correct it in <previous> as well.",
            )
        } else if (previous != null) {
            append(
                " If the new speech shows that your translation of the previous piece should change (it finishes a sentence " +
                    "that was cut off, or makes a misheard word clear), first give the whole corrected previous translation in " +
                    previousTags +
                    ". Do this only when it really helps the listener. If the new speech only completes the previous sentence, " +
                    "you may put the whole sentence in <previous> and leave <new> empty.",
            )
        }
        if (canWait) {
            append(
                " If the new speech stops in the middle of a thought and you need the rest to translate it well, reply with " +
                    "only <wait/> instead: this speech will come back to you together with the next piece.",
            )
        }
    }

    internal fun parse(
        text: String,
        newSpeech: String,
        targets: List<String>,
        revise: Boolean,
        model: String,
        canWait: Boolean = false,
    ): Translator.Result {
        val two = targets.size > 1
        val tagged = TAG.containsMatchIn(text)
        val new = if (tagged) tag(text, "new") else clean(text.replace(WAIT, ""))
        val new2 = if (two && tagged) tag(text, "new2") else null
        val prev = if (revise && tagged) tag(text, "previous") else null
        val prev2 = if (revise && two && tagged) tag(text, "previous2") else null
        if (canWait && WAIT.containsMatchIn(text) && new == null && new2 == null) {
            // Hold the whole piece back: it is translated with the next one (or when the speaker stops).
            return Translator.Result("", null, null, carry = newSpeech, model = model, revised = prev, revised2 = prev2, waiting = true)
        }
        val anything = new != null || new2 != null || prev != null || prev2 != null
        return Translator.Result(
            source = if (anything) newSpeech else "",
            text = new,
            text2 = new2,
            carry = "",
            model = model,
            revised = prev,
            revised2 = prev2,
        )
    }

    private fun tag(text: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)?.let(::clean)

    private fun clean(s: String): String? =
        s.trim().replace(Regex("\\n\\s*\\n+"), "\n").takeIf { it.isNotEmpty() && !isEmptyMarker(it) }

    private fun isEmptyMarker(s: String) = s == "…" || s == "..." || s == "—" || s == "-"

    companion object {
        /** The talk-so-far window covers 40–80 lines (roughly 7–14 minutes) and moves 40 lines at a time. */
        const val WINDOW_STEP = 40
        /** Lines per cached block of the talk so far. */
        const val BLOCK = 10
        private val TAG = Regex("</?(new|new2|previous|previous2)>")
        private val WAIT = Regex("<wait\\s*/?>")
    }
}

package com.jum3a.livetranslate.ai

/**
 * Claude as a live interpreter, kept deliberately simple: a few lines of instruction, the whole
 * talk so far (what was said, with Claude's own earlier translations) and the new few seconds of
 * speech. Seeing everything that was said lets Claude connect sentences, fix recognition errors
 * from the context and keep the same wording for the same ideas, without rules from us.
 *
 * The talk so far only grows at its end, so it is served from the prompt cache on every request.
 */
class ClaudeInterpreter(private val api: ClaudeBackend) {

    /** Optional: called with each reply, for measuring cost in tests. */
    var onReply: ((ClaudeBackend.Reply) -> Unit)? = null

    /**
     * [context]: the mode's description and the listener's notes (may be empty).
     * [from]: the spoken language's name, or "" to detect it. [targets]: one or two language names.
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
        holdBack: Boolean,
        effort: String = "low",
    ): Translator.Result {
        val newSpeech = listOf(carry, speech).filter { it.isNotBlank() }.joinToString(" ") { it.trim() }
        val reply = api.complete(apiKey, model, system(context, from), talkSoFar(history, targets), request(newSpeech, targets, holdBack), effort)
        onReply?.invoke(reply)
        return parse(reply.text, newSpeech, targets, holdBack, model)
    }

    internal fun system(context: String, from: String) = buildString {
        appendLine(
            "You are a live interpreter. Someone is speaking${if (from.isBlank()) "" else " in $from"}; speech recognition " +
                "captures it a few seconds at a time, and you translate it for a listener.",
        )
        appendLine(
            "The transcript has recognition errors and cuts sentences anywhere. Use everything said so far to understand " +
                "what the speaker means, and write clear, natural, complete sentences.",
        )
        append(
            "When the speaker recites the Quran, a hadith or a du'a in Arabic, do not quote or reconstruct it from memory: " +
                "mark it as [Quran recitation] in the listener's language, then translate the speaker's own explanation.",
        )
        if (context.isNotBlank()) append("\n").append(context.trim())
    }

    /** The talk so far. A stable window (it moves in steps) so the cached prefix stays valid. */
    internal fun talkSoFar(history: List<Translator.Turn>, targets: List<String>): String {
        if (history.isEmpty()) return "The talk has just started."
        val start = ((history.size - 1) / WINDOW_STEP - 1).coerceAtLeast(0) * WINDOW_STEP
        return buildString {
            appendLine("The talk so far, with your translation:")
            appendLine()
            for (t in history.subList(start, history.size)) {
                appendLine("Said: ${t.source}")
                t.text?.let { appendLine("${targets[0]}: $it") }
                if (targets.size > 1) t.text2?.let { appendLine("${targets[1]}: $it") }
                appendLine()
            }
        }.trimEnd()
    }

    internal fun request(newSpeech: String, targets: List<String>, holdBack: Boolean) = buildString {
        appendLine("New speech:")
        appendLine(newSpeech)
        appendLine()
        if (targets.size > 1) {
            append("Translate the new speech into ${targets[0]}, then write a line with only --- and then the translation into ${targets[1]}.")
        } else {
            append("Translate the new speech into ${targets[0]}.")
        }
        append(" Reply with the translation only.")
        if (holdBack) {
            append(
                " If the new speech ends in the middle of a sentence, translate up to the end of the last complete " +
                    "sentence, then add a last line starting with >> followed by the untranslated rest, as it was said.",
            )
        }
    }

    internal fun parse(text: String, newSpeech: String, targets: List<String>, holdBack: Boolean, model: String): Translator.Result {
        val lines = text.trim().lines()
        val carryLine = if (holdBack) lines.lastOrNull { it.trimStart().startsWith(">>") } else null
        val carry = carryLine?.trimStart()?.removePrefix(">>")?.trim().orEmpty()
        val body = lines.filterNot { it === carryLine }
        val split = if (targets.size > 1) body.indexOfFirst { it.trim().matches(Regex("-{3,}")) } else -1
        val first = clean(if (split >= 0) body.subList(0, split) else body)
        val second = if (split >= 0) clean(body.subList(split + 1, body.size)) else null
        val translated = if (carry.isNotEmpty() && newSpeech.endsWith(carry)) newSpeech.removeSuffix(carry).trim() else newSpeech
        return Translator.Result(
            source = if (first == null && second == null) "" else translated,
            text = first,
            text2 = second,
            carry = carry,
            model = model,
        )
    }

    private fun clean(lines: List<String>): String? =
        lines.joinToString("\n").trim().replace(Regex("\\n\\s*\\n+"), "\n").takeIf { it.isNotEmpty() && !isEmptyMarker(it) }

    private fun isEmptyMarker(s: String) = s == "…" || s == "..." || s == "—" || s == "-"

    companion object {
        /** The talk-so-far window covers 40–80 lines (roughly 7–14 minutes) and moves 40 lines at a time. */
        const val WINDOW_STEP = 40
    }
}

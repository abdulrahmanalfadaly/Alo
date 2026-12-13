package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.settings.TargetLang

/**
 * Claude as a live interpreter, kept deliberately simple: a few lines of instruction, the whole
 * talk so far (Malay with Claude's own earlier translations) and the new few seconds of speech.
 * Seeing everything that was said lets Claude connect sentences, fix recognition errors from the
 * context and keep the same wording for the same ideas, without rules from us.
 *
 * The talk so far only grows at its end, so it is served from the prompt cache on every request.
 */
class ClaudeInterpreter(private val api: ClaudeBackend) {

    /** Optional: called with each reply, for measuring cost in tests. */
    var onReply: ((ClaudeBackend.Reply) -> Unit)? = null

    suspend fun interpret(
        apiKey: String,
        model: String,
        talk: String,
        target: TargetLang,
        history: List<Translator.Turn>,
        carry: String,
        malay: String,
        holdBack: Boolean,
        effort: String = "low",
    ): Translator.Result {
        val newSpeech = listOf(carry, malay).filter { it.isNotBlank() }.joinToString(" ") { it.trim() }
        val reply = api.complete(apiKey, model, system(talk), talkSoFar(history, target), request(newSpeech, target, holdBack), effort)
        onReply?.invoke(reply)
        return parse(reply.text, newSpeech, target, holdBack, model)
    }

    /** [talk] is a short description such as "a Friday khutbah at a mosque in Malaysia", optionally followed by the listener's notes. */
    internal fun system(talk: String) = """
You are a live interpreter. The speaker is giving ${talk.ifBlank { "a talk" }}, in Malay. Speech recognition captures it a few seconds at a time, and you translate it for a listener who does not understand Malay.
The transcript has recognition errors and cuts sentences anywhere. Use everything said so far to understand what the speaker means, and write clear, natural, complete sentences.
When the speaker recites the Quran, a hadith or a du'a in Arabic, do not quote or reconstruct it from memory: write [Quran recitation] (Arabic: [تلاوة قرآنية]), then translate the speaker's own Malay explanation.
""".trim()

    /** The talk so far. A stable window (it moves in steps) so the cached prefix stays valid. */
    internal fun talkSoFar(history: List<Translator.Turn>, target: TargetLang): String {
        if (history.isEmpty()) return "The talk has just started."
        val start = ((history.size - 1) / WINDOW_STEP - 1).coerceAtLeast(0) * WINDOW_STEP
        return buildString {
            appendLine("The talk so far, with your translation:")
            appendLine()
            for (t in history.subList(start, history.size)) {
                appendLine("Malay: ${t.malay}")
                if (target.english) t.english?.let { appendLine("English: $it") }
                if (target.arabic) t.arabic?.let { appendLine("Arabic: $it") }
                if (!target.english && t.arabic == null) t.english?.let { appendLine("English: $it") }
                if (!target.arabic && t.english == null) t.arabic?.let { appendLine("Arabic: $it") }
                appendLine()
            }
        }.trimEnd()
    }

    internal fun request(newSpeech: String, target: TargetLang, holdBack: Boolean) = buildString {
        appendLine("New speech:")
        appendLine(newSpeech)
        appendLine()
        append(
            when (target) {
                TargetLang.ENGLISH -> "Translate the new speech into English."
                TargetLang.ARABIC -> "Translate the new speech into Arabic (Modern Standard Arabic)."
                TargetLang.BOTH -> "Translate the new speech into English, then into Arabic (Modern Standard Arabic) as a separate paragraph."
            },
        )
        append(" Reply with the translation only.")
        if (holdBack) {
            append(
                " If the new speech ends in the middle of a sentence, translate up to the end of the last complete " +
                    "sentence, then add a last line starting with >> followed by the untranslated Malay rest.",
            )
        }
    }

    internal fun parse(text: String, newSpeech: String, target: TargetLang, holdBack: Boolean, model: String): Translator.Result {
        val lines = text.trim().lines()
        val carryLine = if (holdBack) lines.lastOrNull { it.trimStart().startsWith(">>") } else null
        val carry = carryLine?.trimStart()?.removePrefix(">>")?.trim().orEmpty()
        val body = lines.filterNot { it === carryLine }.joinToString("\n").trim()
        val paragraphs = body.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() && !isEmptyMarker(it) }
        val arabicParas = paragraphs.filter { isArabic(it) }
        val otherParas = paragraphs - arabicParas.toSet()
        val english = if (target.english) otherParas.joinToString("\n").ifBlank { null } else null
        val arabic = if (target.arabic) arabicParas.joinToString("\n").ifBlank { null }
            ?: if (!target.english) otherParas.joinToString("\n").ifBlank { null } else null
        else null
        val translated = if (carry.isNotEmpty() && newSpeech.endsWith(carry)) newSpeech.removeSuffix(carry).trim() else newSpeech
        return Translator.Result(
            malay = if (english == null && arabic == null) "" else translated,
            english = english,
            arabic = arabic,
            carry = carry,
            model = model,
        )
    }

    private fun isArabic(s: String): Boolean {
        val letters = s.count { it.isLetter() }
        return letters > 0 && s.count { it in '؀'..'ۿ' } * 2 >= letters
    }

    private fun isEmptyMarker(s: String) = s == "…" || s == "..." || s == "—" || s == "-"

    companion object {
        /** The talk-so-far window covers 40–80 lines (roughly 7–14 minutes) and moves 40 lines at a time. */
        const val WINDOW_STEP = 40
    }
}

package com.jum3a.livetranslate.ai

/**
 * Whisper sometimes "hallucinates" text on silence, music or noise. In Malay the classic ones are
 * YouTube-style sign-offs ("Terima kasih kerana menonton"). This drops those, and drops pieces the
 * model itself flags as probably-not-speech.
 */
object AsrFilter {
    private val junkPhrases = listOf(
        "terima kasih kerana menonton",
        "terima kasih kerana menyaksikan",
        "terima kasih kerana mendengar",
        "terima kasih menonton",
        "terima kasih",
        "jangan lupa subscribe",
        "jangan lupa langgan",
        "sila langgan",
        "sila subscribe",
        "like dan subscribe",
        "like share dan subscribe",
        "subscribe",
        "sarikata oleh",
        "terjemahan oleh",
        "disarikan oleh",
        "thank you for watching",
        "thanks for watching",
        "thank you",
        "please subscribe",
        "amara org",
    )

    fun clean(result: AsrResult, prompt: String?): String {
        val parts = if (result.segments.isNotEmpty()) {
            result.segments
                .filterNot { s ->
                    (s.noSpeechProb > 0.6 && s.avgLogprob < -1.0) || s.compressionRatio > 2.6
                }
                .map { it.text.trim() }
        } else {
            listOf(result.text.trim())
        }
        val normPrompt = prompt?.let { normalize(it) }.orEmpty()
        val kept = parts.filter { p ->
            val n = normalize(p)
            n.isNotEmpty() && !isJunk(n) && !(n.length > 12 && normPrompt.contains(n)) // echoed prompt
        }
        var text = kept.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        text = collapseRepeats(stripPromptOverlap(text, prompt))
        if (text.count { it.isLetter() } < 2) return ""
        return text
    }

    /**
     * Whisper sometimes writes a phrase twice in a row ("A B C A B C") when it was said once.
     * Keeps one copy of any back-to-back repeat of three words or more.
     */
    internal fun collapseRepeats(text: String): String {
        val words = text.split(' ').filter { it.isNotEmpty() }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            search@ for (len in words.size / 2 downTo MIN_REPEAT_WORDS) {
                for (i in 0..words.size - 2 * len) {
                    if ((0 until len).all { key(words[i + it]) == key(words[i + len + it]) }) {
                        repeat(len) { words.removeAt(i + len) }
                        changed = true
                        break@search
                    }
                }
            }
        }
        return words.joinToString(" ")
    }

    /**
     * Whisper is given the end of the previous chunk as a prompt and sometimes starts its answer by
     * repeating it. Drops a start of the text that repeats the end of the prompt (four words or more).
     */
    internal fun stripPromptOverlap(text: String, prompt: String?): String {
        if (prompt.isNullOrBlank()) return text
        val words = text.split(' ').filter { it.isNotEmpty() }
        val tail = prompt.split(' ').filter { it.isNotEmpty() }.takeLast(40).map(::key)
        for (len in minOf(words.size - 1, tail.size) downTo MIN_OVERLAP_WORDS) {
            if ((0 until len).all { key(words[it]) == tail[tail.size - len + it] }) {
                return words.drop(len).joinToString(" ")
            }
        }
        return text
    }

    private fun key(word: String) = word.lowercase().trim { !it.isLetterOrDigit() }

    private const val MIN_REPEAT_WORDS = 3
    private const val MIN_OVERLAP_WORDS = 4

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun isJunk(n: String): Boolean = junkPhrases.any { phrase ->
        n == phrase || (phrase.length > 12 && n.contains(phrase) && n.length < phrase.length + 15)
    }
}

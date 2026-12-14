package com.jum3a.livetranslate.ui

/**
 * Which part of a line to animate when its translation changes, so only the changed sentence
 * moves: the text from [typeStart] to [typeEnd] is typed out again; with [correction], the
 * sentence from [highlightStart] is highlighted as it is typed. With [whole], almost the whole
 * line changed, so it is simply shown again as a whole.
 */
data class TextChange(
    val highlightStart: Int,
    val typeStart: Int,
    val typeEnd: Int,
    val correction: Boolean,
    val whole: Boolean = false,
) {
    companion object {
        private const val SENTENCE_END = ".!?…؟。"
        private const val TRAILING = ".!?…؟。,;:،-—… "

        /** Null when there is nothing to animate (no change, or a brand-new line that just appears). */
        fun of(old: String, new: String): TextChange? {
            if (old == new || old.isBlank() || new.isBlank()) return null
            var p = 0
            val maxP = minOf(old.length, new.length)
            while (p < maxP && old[p] == new[p]) p++
            var s = 0
            while (s < old.length - p && s < new.length - p && old[old.length - 1 - s] == new[new.length - 1 - s]) s++

            // The sentence just went on: type the new words, nothing to highlight.
            val stem = old.trimEnd { it in TRAILING }.length
            if (p >= stem) {
                val start = stem.coerceAtMost(new.length)
                return TextChange(start, start, new.length, correction = false)
            }

            // Almost everything changed: show the line again as a whole.
            if (p + s < new.length / 4) return TextChange(0, 0, new.length, correction = true, whole = true)

            // A correction: retype from the first changed word to the end of its sentence.
            var start = p
            while (start > 0 && !new[start - 1].isWhitespace()) start--
            var end = maxOf(new.length - s, start)
            while (end < new.length && !new[end].isWhitespace() && new[end] !in SENTENCE_END) end++
            while (end < new.length && new[end] !in SENTENCE_END) end++
            if (end < new.length) end++ // include the full stop
            var sentence = start
            while (sentence > 0 && !(new[sentence - 1].isWhitespace() && sentence >= 2 && new[sentence - 2] in SENTENCE_END)) sentence--
            return TextChange(sentence, start, end, correction = true)
        }
    }
}

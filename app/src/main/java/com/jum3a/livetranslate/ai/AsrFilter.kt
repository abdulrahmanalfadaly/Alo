package com.jum3a.livetranslate.ai

/**
 * Whisper sometimes "hallucinates" text on silence, music or noise: video sign-offs ("Thanks for
 * watching", "Terima kasih kerana menonton", "ترجمة نانسي قنقر"), subtitle credits, or a lone "Thank
 * you". This drops those in the languages where they are common, and drops pieces the model itself
 * flags as probably-not-speech or stuck in a loop.
 */
object AsrFilter {
    /** Sign-offs and credits nobody says in a live talk: dropped whenever they make up the piece. */
    private val junkPhrases = listOf(
        // English
        "thank you for watching", "thanks for watching", "please subscribe", "subscribe to my channel",
        "like and subscribe", "subtitles by", "captions by", "transcribed by", "amara org", "see you in the next video",
        // Malay / Indonesian
        "terima kasih kerana menonton", "terima kasih kerana menyaksikan", "terima kasih kerana mendengar",
        "terima kasih menonton", "terima kasih telah menonton", "terima kasih sudah menonton",
        "jangan lupa subscribe", "jangan lupa langgan", "jangan lupa like dan subscribe", "sila langgan",
        "sila subscribe", "like dan subscribe", "like share dan subscribe", "sarikata oleh", "terjemahan oleh",
        "disarikan oleh",
        // Arabic, Urdu, Hindi
        "شكرا للمشاهدة", "شكرا على المشاهدة", "اشتركوا في القناة", "اشترك في القناة", "لا تنسوا الاشتراك",
        "نانسي قنقر", "دیکھنے کا شکریہ", "देखने के लिए धन्यवाद",
        // European
        "gracias por ver", "subtítulos realizados por la comunidad de amara org", "suscríbete al canal",
        "merci d avoir regardé", "sous titres réalisés par la communauté d amara org", "abonnez vous",
        "untertitel im auftrag des zdf", "untertitelung des zdf", "untertitel von stephanie geiges",
        "vielen dank fürs zuschauen", "sottotitoli creati dalla comunità amara org", "grazie per la visione",
        "obrigado por assistir", "inscreva se no canal", "ondertiteling door", "bedankt voor het kijken",
        "napisy stworzone przez społeczność amara org", "dziękuję za obejrzenie",
        "субтитры сделал dimatorzok", "субтитры создавал dimatorzok", "редактор субтитров",
        "спасибо за просмотр", "подписывайтесь на канал", "izlediğiniz için teşekkürler",
        "abone olmayı unutmayın",
        // East and South-East Asian
        "ご視聴ありがとうございました", "チャンネル登録", "시청해주셔서 감사합니다", "구독과 좋아요",
        "谢谢观看", "感谢观看", "字幕由amara org社区提供", "请不吝点赞 订阅 转发 打赏支持明镜与点点栏目",
        "hãy subscribe cho kênh", "cảm ơn các bạn đã theo dõi", "ghiền mì gõ", "ขอบคุณที่รับชม",
    ).map { normalize(it) }

    /**
     * Short phrases Whisper also invents on silence, but that people really say. Dropped only when
     * the piece is nothing but the phrase and Whisper wasn't sure there was speech at all.
     */
    private val weakPhrases = listOf(
        "thank you", "thank you very much", "thanks", "you", "bye", "bye bye", "terima kasih",
        "شكرا", "شكرا لكم", "شكرا جزيلا", "gracias", "merci", "danke", "obrigado", "grazie", "спасибо",
        "teşekkürler", "ありがとうございました", "감사합니다", "谢谢", "धन्यवाद",
    ).map { normalize(it) }.toSet()

    fun clean(result: AsrResult, prompt: String?): String {
        val parts = if (result.segments.isNotEmpty()) {
            result.segments
                .filterNot { s -> isNoise(s) || (isWeak(normalize(s.text)) && unsure(s)) }
                .map { it.text.trim() }
        } else {
            listOf(result.text.trim()).filterNot { isWeak(normalize(it)) }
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

    /** Whisper's own signs that a piece isn't speech, or that it got stuck repeating itself. */
    private fun isNoise(s: AsrSegment) = (s.noSpeechProb > 0.6 && s.avgLogprob < -1.0) || s.compressionRatio > 2.4

    private fun unsure(s: AsrSegment) = s.noSpeechProb > 0.3 || s.avgLogprob < -0.8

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
        s.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    internal fun isJunk(n: String): Boolean = junkPhrases.any { phrase ->
        n == phrase || (n.contains(phrase) && n.length <= phrase.length * 2 + 12)
    }

    private fun isWeak(n: String): Boolean = n in weakPhrases

    /**
     * The whole piece is one of the short phrases Whisper also invents on near-silence ("you",
     * "thank you", "شكرا"). The caller decides from how much speech the piece really had.
     */
    fun isLoneWeak(text: String): Boolean = isWeak(normalize(text))
}

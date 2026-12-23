package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.ConversationInterpreter
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.audio.Voice
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Language
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

/** Conversation helpers that need no phone: who is speaking, and is it the phone hearing itself. */
internal object Sides {
    /** Languages speech recognition often mixes up: a guess of one counts as the other. */
    private val CLOSE = listOf(setOf("ms", "id"), setOf("hi", "ur"), setOf("sr", "hr", "bs"), setOf("no", "nb", "nn", "da"))

    /** The same language, or two that speech recognition often mixes up. */
    fun same(a: String, b: String) = a == b || CLOSE.any { a in it && b in it }

    /** The side whose language [code] is (or is close to), or null if it is neither or both. */
    fun ofLanguage(code: String?, mine: Language, theirs: Language): Int? {
        val c = code?.lowercase()?.substringBefore('-') ?: return null
        val m = same(c, mine.code)
        val t = same(c, theirs.code)
        return when {
            m && !t -> SIDE_MINE
            t && !m -> SIDE_THEIRS
            else -> null
        }
    }

    /**
     * Who probably said it: My turn wins; then the language heard; then the voice, if that voice
     * was placed before; otherwise people take turns, so it is whoever didn't speak last.
     */
    fun guess(forced: Int?, language: String?, voiceTag: String?, voices: Map<String, Int>, last: Int?, mine: Language, theirs: Language): Int =
        forced ?: ofLanguage(language, mine, theirs) ?: voiceTag?.let { voices[it] } ?: last?.let { 1 - it } ?: SIDE_MINE

    /** True if [heard] is mostly the words the phone just said: its own voice came back through the mic. */
    fun isEcho(heard: String, said: List<String>): Boolean {
        val words = words(heard)
        if (words.size < 2) return false
        return said.any { s ->
            val spoken = words(s).toSet()
            spoken.isNotEmpty() && words.count { it in spoken } >= (words.size * 0.6)
        }
    }

    private fun words(s: String): List<String> =
        s.lowercase().split(Regex("[\\s\\p{Punct}،؟。，！？]+")).filter { it.isNotBlank() }
}

/**
 * Conversation, part 2: each line heard becomes an interpretation for the other person, in order,
 * with the conversation so far as context, and is read aloud to them. Claude decides who spoke (the
 * guess from the language heard and whose turn it is goes with the request), so people can mix
 * languages freely.
 */
internal class Interpreting(
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val interpreter: ConversationInterpreter,
    private val voice: Voice,
    /** The phone's voice came back through the mic: its echo canceller isn't working. */
    private val onEcho: () -> Unit,
) {
    private val queue = Channel<Long>(Channel.UNLIMITED)
    /** Who spoke last, and which voice (Soniox's tag) belongs to whom. */
    @Volatile var lastSide: Int? = null
        private set
    private val voices = HashMap<String, Int>()

    fun add(id: Long) {
        queue.trySend(id)
    }

    fun clear() {
        lastSide = null
        synchronized(voices) { voices.clear() }
    }

    /** Who the app thinks is speaking, for a line still being heard. */
    fun guess(language: String?, voiceTag: String?): Int? {
        val s = settings.value
        val theirs = s.theirs ?: return null
        val known = synchronized(voices) { HashMap(voices) }
        return Sides.guess(board.value.forcedSide, language, voiceTag, known, lastSide, s.mine, theirs)
    }

    suspend fun run() {
        while (true) {
            val id = queue.receive()
            interpret(id)
        }
    }

    private suspend fun interpret(id: Long) {
        val entry = board.find(id) ?: return
        val said = entry.asr ?: return
        val s = settings.value
        val theirs = s.theirs ?: return
        val mine = s.mine
        // The phone heard its own voice (the echo canceller let it through): not a person speaking.
        if (Sides.isEcho(said, voice.saidRecently(ECHO_WINDOW_MS))) {
            diag.log("conv", "#$id is the phone's own voice: dropped")
            board.remove(id)
            onEcho()
            return
        }
        val forced = board.value.forcedSide
        if (forced != null) board.set { it.copy(forcedSide = null) }
        val known = synchronized(voices) { HashMap(voices) }
        val language = entry.lang?.let { Languages.byName(it)?.code ?: it }
        val guess = Sides.guess(forced, language, entry.voiceTag, known, lastSide, mine, theirs)
        val history = board.value.entries
            .filter { it.id < id && it.status == EntryStatus.DONE && it.speaker != null && it.source != null }
            .map { ConversationInterpreter.Turn(it.speaker!!, it.source!!, it.text) }
        val mtStart = System.currentTimeMillis()
        board.update(id) { it.copy(speaker = guess, status = EntryStatus.TRANSLATING, error = null) }

        // Spoken as it is written: each finished sentence goes to the voice at once.
        var firstWords = 0L
        var spokenUpTo = 0
        var streamingSide = guess
        val speak = s.speakAloud
        fun languageFor(listener: Int) = if (listener == SIDE_MINE) mine.code else theirs.code
        val onPartial: (Int, String) -> Unit = { side, words ->
            if (firstWords == 0L) firstWords = System.currentTimeMillis()
            streamingSide = side
            board.update(id) { if (it.status == EntryStatus.TRANSLATING) it.copy(speaker = side, text = words) else it }
            if (speak) {
                val (done, upTo) = Voice.sentences(words, spokenUpTo)
                if (done.isNotEmpty()) {
                    spokenUpTo = upTo
                    voice.say(done.map { Voice.Line(id, 1 - side, it, languageFor(1 - side)) })
                }
            }
        }
        try {
            val r = interpreter.interpret(
                s.apiKey, s.modelList(), s.claudeKey.takeIf { it.isNotBlank() }, s.claudeModel.resolve(s.pace).id,
                ConversationInterpreter.Request(
                    languageA = mine.name, languageB = theirs.name, history = history, speech = said,
                    guess = guess, sure = forced != null, notes = s.notes,
                ),
                onPartial,
            )
            val mtEnd = System.currentTimeMillis()
            board.value.aiNotice.let { if (it != interpreter.claudeProblem) board.set { st -> st.copy(aiNotice = interpreter.claudeProblem) } }
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            diag.log(
                "conv",
                "#$id ${if (r.side == SIDE_MINE) "mine" else "theirs"} (guess ${if (guess == SIDE_MINE) "mine" else "theirs"}) $model " +
                    "${mtEnd - mtStart} ms" + (if (firstWords > 0) " (first words ${firstWords - mtStart} ms)" else "") +
                    " · \$${"%.4f".format(cost)}" + (if (r.ask) " · asked to repeat" else "") + (if (r.note != null) " · note" else ""),
            )
            if (r.isEmpty) {
                board.remove(id)
                return
            }
            lastSide = r.side
            entry.voiceTag?.let { tag -> synchronized(voices) { voices[tag] = r.side } }
            board.update(id) {
                it.copy(
                    speaker = r.side, text = r.text, keys = r.keys, note = r.note, ask = r.ask, status = EntryStatus.DONE,
                    timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                        t.copy(mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost, mtFirst = firstWords.takeIf { f -> f > 0 })
                    },
                )
            }
            if (speak) {
                val text = r.text.orEmpty()
                if (r.ask) {
                    // The request to say it again goes to the speaker, in their language.
                    voice.say(listOf(Voice.Line(id, r.side, text, languageFor(r.side))))
                } else {
                    // If Claude changed its mind about who spoke while writing, what it said so far went
                    // to the wrong person: say the whole thing to the right one.
                    val from = if (streamingSide == r.side) spokenUpTo else 0
                    val rest = text.substring(from.coerceAtMost(text.length)).trim()
                    if (rest.isNotEmpty()) voice.say(listOf(Voice.Line(id, 1 - r.side, rest, languageFor(1 - r.side))))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("conv", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            board.update(id) { it.copy(text = null, status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}") }
            if (e is GroqException && e.isAuth) board.set { it.copy(error = friendly(e)) }
        }
    }

    /** Retry of a failed line. */
    fun retry(id: Long) = add(id)

    /** The conversation so far for the summary. */
    fun request(s: AppSettings): ConversationInterpreter.Request? {
        val theirs = s.theirs ?: return null
        val history = board.value.entries
            .filter { it.status == EntryStatus.DONE && it.speaker != null && it.source != null && !it.ask }
            .map { ConversationInterpreter.Turn(it.speaker!!, it.source!!, it.text) }
        return ConversationInterpreter.Request(s.mine.name, theirs.name, history, speech = "", guess = null, notes = s.notes)
    }

    private companion object {
        /** The phone's own words heard back within this time count as its echo. */
        const val ECHO_WINDOW_MS = 12_000L
    }
}

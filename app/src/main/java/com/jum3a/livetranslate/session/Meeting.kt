package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.ai.MeetingInterpreter
import com.jum3a.livetranslate.audio.Voice
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Language
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Meeting: the phone in the middle of the table. Each line heard is translated into the user's
 * language, with the meeting so far as context, and labelled with its speaker. Silent unless the
 * user turns on reading aloud (their earphones) or saying their own words to the room.
 */
internal class Meeting(
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val interpreter: MeetingInterpreter,
    private val voice: Voice,
    private val scope: CoroutineScope,
) {
    private val queue = Channel<Long>(Channel.UNLIMITED)

    fun add(id: Long) {
        queue.trySend(id)
    }

    fun retry(id: Long) = add(id)

    suspend fun run() {
        while (true) translate(queue.receive())
    }

    fun start() {
        val s = settings.value
        voice.callPath = false
        if (s.meetingReadAloud || s.meetingSpeakMine) voice.prepare()
        board.set { it.copy(catchUp = null, notice = if (s.useSoniox) it.notice else "Turn on live listening in Settings to tell the speakers apart") }
        diag.log("meeting", "start · to ${s.toLanguage.code} · room ${s.fromLanguage?.code ?: "auto"} · read aloud ${s.meetingReadAloud} · my words aloud ${s.meetingSpeakMine}")
    }

    /** Listening stopped: once the last lines are translated, the notes are written. */
    fun ended() {
        voice.stop()
        scope.launch {
            val until = System.currentTimeMillis() + LAST_LINES_WAIT_MS
            while (System.currentTimeMillis() < until && board.value.entries.any { it.pending }) delay(500)
            if (board.value.summary == null && lines().size >= MIN_LINES_FOR_NOTES) summarize()
        }
    }

    // ---------------------------------------------------------------- speakers and bookmarks

    /** What a voice is called: the name the user gave it, or "Speaker 1", "Speaker 2"… */
    fun label(tag: String?, names: Map<String, String> = board.value.speakerNames): String =
        tag?.let { names[it] ?: "Speaker $it" } ?: "Someone"

    fun rename(tag: String, name: String) {
        val n = name.trim().take(40)
        board.set { st -> st.copy(speakerNames = if (n.isEmpty()) st.speakerNames - tag else st.speakerNames + (tag to n)) }
    }

    fun bookmark(id: Long) = board.update(id) { it.copy(bookmark = !it.bookmark) }

    // ---------------------------------------------------------------- catch up and notes

    /** "What did I miss": the last few minutes in short. */
    fun catchUp() {
        if (board.value.catchingUp) return
        val since = System.currentTimeMillis() - CATCH_UP_MS
        val recent = lines { it.time >= since }
        if (recent.isEmpty()) {
            board.set { it.copy(catchUp = "Nothing was said in the last few minutes.") }
            return
        }
        board.set { it.copy(catchingUp = true, catchUp = null) }
        scope.launch {
            val s = settings.value
            val text = interpreter.catchUp(s.apiKey, s.modelList(), claudeKey(s), s.toLanguage.name, recent, s.terms)
            diag.log("meeting", "catch up · ${recent.size} lines · ${if (text == null) "failed" else "ok"}")
            board.set { it.copy(catchingUp = false, catchUp = text ?: "Couldn't sum it up right now. Try again in a moment.") }
        }
    }

    fun dismissCatchUp() = board.set { it.copy(catchUp = null) }

    /** The notes: a summary, the decisions and the action items. */
    fun summarize() {
        if (board.value.summarizing) return
        val all = lines()
        if (all.isEmpty()) return
        board.set { it.copy(summarizing = true) }
        scope.launch {
            val s = settings.value
            val notes = interpreter.summarize(
                s.apiKey, s.modelList(), claudeKey(s), s.claudeModel.resolve(s.pace).id, s.toLanguage.name, all, s.terms,
            )
            diag.log("meeting", "notes · ${all.size} lines · ${if (notes == null) "failed" else "${notes.length} chars"}")
            board.set { it.copy(summarizing = false, summary = notes ?: it.summary) }
            if (notes == null) board.set { it.copy(notice = "Couldn't write the meeting notes · try again from the menu") }
        }
    }

    /** The meeting so far, for the catch-up and the notes. */
    private fun lines(filter: (Entry) -> Boolean = { true }): List<MeetingInterpreter.Line> {
        val st = board.value
        return st.entries.filter { it.status == EntryStatus.DONE && it.source != null && filter(it) }.map { line(it, st.speakerNames) }
    }

    private fun line(e: Entry, names: Map<String, String>) =
        MeetingInterpreter.Line(label(e.voiceTag, names), e.lang, e.source!!, e.text, e.bookmark)

    // ---------------------------------------------------------------- translation

    private suspend fun translate(id: Long) {
        val entry = board.find(id) ?: return
        val said = entry.asr ?: return
        val s = settings.value
        val me = s.toLanguage
        // Reading aloud without earphones: the phone may hear itself.
        if (Sides.isEcho(said, voice.saidRecently(ECHO_WINDOW_MS))) {
            diag.log("meeting", "#$id is the phone's own voice: dropped")
            board.remove(id)
            return
        }
        val code = entry.lang?.let { Languages.byName(it)?.code ?: it.lowercase() }
        val mine = code != null && Sides.same(code, me.code)
        val room = if (mine) roomLanguage(s, id) else null
        if (mine && (room == null || !s.meetingSpeakMine)) {
            // The user's own language: nothing to translate.
            board.update(id) { it.copy(text = said, status = EntryStatus.DONE) }
            return
        }
        val target = if (mine) room!! else me
        val st = board.value
        val history = st.entries
            .filter { it.id < id && it.status == EntryStatus.DONE && it.source != null }
            .map { line(it, st.speakerNames) }
        val mtStart = System.currentTimeMillis()
        var firstWords = 0L
        board.update(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
        val onPartial: (String) -> Unit = { words ->
            if (firstWords == 0L) firstWords = System.currentTimeMillis()
            board.update(id) {
                if (it.status != EntryStatus.TRANSLATING) it else if (mine) it.copy(text = said, text2 = words) else it.copy(text = words)
            }
        }
        try {
            val r = interpreter.translate(
                s.apiKey, s.modelList(), claudeKey(s), s.claudeModel.resolve(s.pace).id,
                MeetingInterpreter.Request(
                    myLanguage = me.name, target = target.name, history = history,
                    speaker = label(entry.voiceTag), language = entry.lang, speech = said, terms = s.terms,
                ),
                onPartial,
            )
            val mtEnd = System.currentTimeMillis()
            board.value.aiNotice.let { if (it != interpreter.claudeProblem) board.set { st2 -> st2.copy(aiNotice = interpreter.claudeProblem) } }
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            diag.log(
                "meeting",
                "#$id ${label(entry.voiceTag)} ${entry.lang ?: "?"} → ${target.code} $model ${mtEnd - mtStart} ms" +
                    (if (firstWords > 0) " (first words ${firstWords - mtStart} ms)" else "") + " · \$${"%.4f".format(cost)}",
            )
            val text = r.text
            if (text.isNullOrBlank()) {
                board.update(id) { it.copy(text = said, status = EntryStatus.DONE) }
                return
            }
            board.update(id) {
                it.copy(
                    text = if (mine) said else text, text2 = if (mine) text else null, status = EntryStatus.DONE,
                    timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                        t.copy(mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost, mtFirst = firstWords.takeIf { f -> f > 0 })
                    },
                )
            }
            val now = settings.value
            when {
                mine && now.meetingSpeakMine -> voice.say(listOf(Voice.Line(id, 1, text, target.code)))
                !mine && now.meetingReadAloud -> voice.say(listOf(Voice.Line(id, 0, text, me.code)))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("meeting", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            board.update(id) { it.copy(text = null, status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}") }
            if (e is GroqException && e.isAuth) board.set { it.copy(error = friendly(e)) }
        }
    }

    /**
     * The language the room speaks, for the user's own words: the one set as "from", else the one
     * heard most among the other people's recent lines.
     */
    private fun roomLanguage(s: AppSettings, before: Long): Language? {
        s.fromLanguage?.takeIf { !Sides.same(it.code, s.toLanguage.code) }?.let { return it }
        return board.value.entries.asSequence()
            .filter { it.id < before && it.lang != null }
            .toList().takeLast(30)
            .mapNotNull { e -> e.lang?.let { Languages.byName(it) ?: Languages.find(it) } }
            .filter { !Sides.same(it.code, s.toLanguage.code) }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
    }

    private fun claudeKey(s: AppSettings) = s.claudeKey.takeIf { it.isNotBlank() }

    private companion object {
        const val ECHO_WINDOW_MS = 12_000L
        /** "What did I miss" looks back this far. */
        const val CATCH_UP_MS = 5 * 60_000L
        const val LAST_LINES_WAIT_MS = 30_000L
        /** A meeting this short gets no notes by itself (they can still be asked for from the menu). */
        const val MIN_LINES_FOR_NOTES = 3
    }
}

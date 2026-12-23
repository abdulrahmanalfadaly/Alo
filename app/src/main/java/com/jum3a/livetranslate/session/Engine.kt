package com.jum3a.livetranslate.session

import android.content.Context
import com.jum3a.livetranslate.ai.ChatBackend
import com.jum3a.livetranslate.ai.ClaudeBackend
import com.jum3a.livetranslate.ai.ConversationInterpreter
import com.jum3a.livetranslate.ai.MeetingInterpreter
import com.jum3a.livetranslate.ai.LiveSpeech
import com.jum3a.livetranslate.ai.SpeechToText
import com.jum3a.livetranslate.ai.Translator
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.audio.Voice
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.diag.Reports
import com.jum3a.livetranslate.settings.AppMode
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.usage.CallUsage
import com.jum3a.livetranslate.usage.UsageMeter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** WAITING: Claude (Accurate) is holding the line until the rest of the thought arrives. */
enum class EntryStatus { QUEUED, TRANSCRIBING, TRANSLATING, WAITING, DONE, FAILED }

/** How long one line took, step by step, and what it cost. Times are wall-clock milliseconds; 0 = not yet. */
data class LineTiming(
    /** When the piece of speech was complete (the pause after it was heard). */
    val spokenEnd: Long,
    val audioMs: Long = 0,
    val asrStart: Long = 0,
    val asrEnd: Long = 0,
    val asrModel: String? = null,
    /** Bytes sent for recognition, and their format ("m4a" or "wav"). */
    val uploadBytes: Int = 0,
    val uploadFormat: String? = null,
    val mtStart: Long = 0,
    val mtEnd: Long = 0,
    val mtModel: String? = null,
    val costUsd: Double = 0.0,
    /** When Claude's first words appeared (its reply is streamed); null when the translation came all at once. */
    val mtFirst: Long? = null,
) {
    val asrMs: Long? get() = if (asrStart > 0 && asrEnd >= asrStart) asrEnd - asrStart else null
    val mtMs: Long? get() = if (mtStart > 0 && mtEnd >= mtStart) mtEnd - mtStart else null

    /** From the end of the speech to the translation on screen. */
    val totalMs: Long? get() = if (mtEnd > 0 && spokenEnd > 0 && mtEnd >= spokenEnd) mtEnd - spokenEnd else null

    /** From the end of the speech to the first translated words on screen. */
    val firstMs: Long? get() = mtFirst?.takeIf { spokenEnd > 0 && it >= spokenEnd }?.let { it - spokenEnd }
}

data class Entry(
    val id: Long,
    val time: Long,
    val durationMs: Long,
    /** The speech as recognised by Whisper. */
    val asr: String? = null,
    /** The original text shown on screen: the recognised text, replaced by the interpreter's repaired version. */
    val source: String? = null,
    /** Translation into the first language. */
    val text: String? = null,
    /** Translation into the second language, if one is set. */
    val text2: String? = null,
    /** The spoken language Whisper detected (name), when it was detected. */
    val lang: String? = null,
    /** How many times the translation was rewritten after it was first shown (the screen flashes it). */
    val edits: Int = 0,
    val status: EntryStatus = EntryStatus.QUEUED,
    val error: String? = null,
    val timing: LineTiming? = null,
    /**
     * Only a short phrase Whisper often invents ("you", "thank you") over little real speech: it may
     * not have been said, so it is shown faded.
     */
    val doubtful: Boolean = false,
    /** Conversation: who said it, [SIDE_MINE] (the phone's owner) or [SIDE_THEIRS]; null until known. */
    val speaker: Int? = null,
    /** Conversation: numbers, prices, times or names in it, shown big on both halves. */
    val keys: String? = null,
    /** Conversation: a few words for the listener when an idiom or a cultural point needs it. */
    val note: String? = null,
    /** Conversation: the interpreter asks the speaker to say it again ([text] is in the speaker's language). */
    val ask: Boolean = false,
    /** The voice Soniox heard it in ("1", "2"…): tells the two people apart (Conversation), names the speaker (Meeting). */
    val voiceTag: String? = null,
    /** Meeting: bookmarked as a key moment. */
    val bookmark: Boolean = false,
) {
    val hasTranslation: Boolean get() = !text.isNullOrBlank() || !text2.isNullOrBlank()
    val pending: Boolean
        get() = status == EntryStatus.QUEUED || status == EntryStatus.TRANSCRIBING ||
            status == EntryStatus.TRANSLATING || status == EntryStatus.WAITING
}

/** Conversation: the two people. The owner's half faces the owner, the other half faces the other person. */
const val SIDE_MINE = 0
const val SIDE_THEIRS = 1

data class Meter(
    val db: Float = -90f,
    val thresholdDb: Float = -60f,
    val speaking: Boolean = false,
    val capturingMs: Int = 0,
    /** Background level the app has learned. */
    val noiseDb: Float = -90f,
    /** The speaker's typical level, once known. */
    val voiceDb: Float? = null,
)

data class EngineState(
    val running: Boolean = false,
    val micInfo: String = "",
    val lastBoostDb: Float? = null,
    val error: String? = null,
    /** Network and free-limit messages. */
    val notice: String? = null,
    /** Microphone advice: too loud, blocked, switching modes. */
    val micHint: String? = null,
    /** Why Claude isn't translating right now (Groq is used instead). */
    val aiNotice: String? = null,
    val entries: List<Entry> = emptyList(),
    /** When this transcript was started (it is saved under this time). */
    val sessionStarted: Long = 0,
    /** Conversation: whose half is lit up, the person the app thinks is talking now. */
    val liveSide: Int? = null,
    /** Conversation: the phone is speaking a translation (to this side's person). */
    val speakingTo: Int? = null,
    /** Conversation: someone tapped My turn; the next thing heard is theirs. */
    val forcedSide: Int? = null,
    /** Conversation: it ended and has lines: ask whether to save it. */
    val askSave: Boolean = false,
    /** Conversation: the conversation is being saved (its summary is being written). */
    val saving: Boolean = false,
    /** Meeting: names given to the voices (Soniox's tag → name). */
    val speakerNames: Map<String, String> = emptyMap(),
    /** Meeting: "What did I miss", the last few minutes in short; [catchingUp] while it is written. */
    val catchUp: String? = null,
    val catchingUp: Boolean = false,
    /** Meeting: the notes at the end (summary, decisions, action items); [summarizing] while they are written. */
    val summary: String? = null,
    val summarizing: Boolean = false,
)

/**
 * The live session, in three parts that each do one job:
 * - listening: [Microphone] (mic → pieces of speech) and [Listening] (pieces → text, with Whisper),
 *   or [LiveListening] (the sound streamed to Soniox, words while they are said; Whisper is its backup);
 * - translating: [Translating] (text → translation, in order, with the talk as context);
 * - output: [Board] (the lines on screen), saved as the transcript and in reports.
 * Recognition and translation run as two queues, so the next piece is recognised while the
 * previous one is translated. The engine wires the parts together and runs the session.
 */
class Engine(
    private val app: Context,
    private val settings: SettingsStore,
    chat: ChatBackend,
    private val speech: SpeechToText,
    private val claude: ClaudeBackend? = null,
    private val diag: Diagnostics,
    private val usage: UsageMeter,
    private val store: TranscriptStore,
    private val reports: Reports? = null,
    /** Live listening (Soniox), used when it is turned on in Settings. */
    soniox: LiveSpeech? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val board = Board(EngineState(sessionStarted = System.currentTimeMillis()))
    val state: StateFlow<EngineState> = board.state

    internal val recognizer = Recognizer(speech, app.cacheDir, diag, { c -> recordUsage(c) }) { n ->
        if (board.value.notice != n) board.set { it.copy(notice = n) }
    }
    private val translator = Translator(chat, claude).also { it.onUsage = { c -> recordUsage(c) } }

    private lateinit var translating: Translating
    /** Conversation: the interpreter between two people, and the phone's voice. */
    private val voice = Voice(app)
    private val interpreter = ConversationInterpreter(chat, claude).also { it.onUsage = { c -> recordUsage(c) } }
    private lateinit var conversation: ConversationSession
    private val interpreting = Interpreting(settings, diag, board, interpreter, voice) { conversation.echoHeard() }
    /** Meeting: each line translated for the user, with its speaker. */
    private val meetingInterpreter = MeetingInterpreter(chat, claude).also { it.onUsage = { c -> recordUsage(c) } }
    private val meeting = Meeting(settings, diag, board, meetingInterpreter, voice, scope)

    /**
     * A line was heard: Listen translates it for the listener, Conversation interprets it for the
     * other person, Meeting translates it for the user with its speaker.
     */
    private fun heard(id: Long) {
        val s = settings.value
        when {
            s.conversation -> interpreting.add(id)
            s.meeting -> meeting.add(id)
            else -> translating.add(id)
        }
    }

    private val listening = Listening(settings, diag, board, recognizer) { id -> heard(id) }
    private val live = soniox?.let {
        LiveListening(settings, diag, board, it, scope, { c -> recordUsage(c) }) { id -> heard(id) }
            .also { l -> l.sideOf = { language, tag -> interpreting.guess(language, tag) } }
    }
    @Volatile private var liveThisRun = false
    private val microphone = Microphone(
        app, settings, diag, board,
        onPiece = { seg, startWall -> onPiece(seg, startWall) },
        onFrame = { frame, count -> if (liveThisRun) live?.onFrame(frame, count) },
        muted = { settings.value.conversation && conversation.muted() },
    )
    init {
        translating = Translating(
            settings, diag, board, translator, scope,
            hearing = { microphone.hearing },
            onSpoken = { listening.lastSpeech = it },
        )
    }

    val meter: StateFlow<Meter> = microphone.meter

    init {
        conversation = ConversationSession(app, settings, diag, board, voice, interpreter, interpreting, meter, { microphone.levelDb }, scope)
    }

    /** Conversation: a voice is missing on this phone for this language (name), or null. */
    val missingVoice: StateFlow<String?> = voice.missing

    private var captureJob: Job? = null

    /** The transcript as last saved (lines, speaker names, meeting notes), to save only when it changed. */
    @Volatile private var savedKey: Triple<List<Entry>, Map<String, String>, String?>? = null

    private fun meetingRecord(st: EngineState) = SessionRecord(
        st.sessionStarted, System.currentTimeMillis(), st.entries.filter { !it.pending },
        meeting = true, mine = settings.value.toLanguage.name, speakers = st.speakerNames, summary = st.summary,
    )

    init {
        restore()
        scope.launch { listening.run() }
        scope.launch { translating.run() }
        scope.launch { interpreting.run() }
        scope.launch { meeting.run() }
        scope.launch { autosave() }
    }

    val isRunning: Boolean get() = captureJob?.isActive == true

    fun start(): Boolean {
        if (isRunning) return true
        val s = settings.value
        if (s.apiKey.isBlank()) {
            board.set { it.copy(error = "Add a Groq key") }
            return false
        }
        if (s.conversation && s.theirs == null) {
            board.set { it.copy(error = "Choose the other person's language") }
            return false
        }
        val started = System.currentTimeMillis()
        diag.log("session", "start · ${describe(s)}")
        board.set { it.copy(running = true, error = null, notice = null, micHint = null, micInfo = "Starting…") }
        // The first piece is ready only after a pause in the speech; by then the connections are open.
        scope.launch(Dispatchers.IO) { speech.warm() }
        if (s.claudeKey.isNotBlank()) scope.launch(Dispatchers.IO) { claude?.warm() }
        liveThisRun = s.useSoniox && live != null
        if (liveThisRun) live?.start()
        val conversing = s.conversation
        val inMeeting = s.meeting
        if (conversing) {
            board.set { it.copy(askSave = false) }
            conversation.start()
        }
        if (inMeeting) meeting.start()
        captureJob = scope.launch(Dispatchers.IO) {
            try {
                microphone.run(started)
            } finally {
                if (liveThisRun) live?.stop()
                liveThisRun = false
                if (conversing) conversation.ended()
                if (inMeeting) meeting.ended()
                onRunEnded(started)
            }
        }
        return true
    }

    fun stop() {
        captureJob?.cancel()
    }

    fun dismissError() = board.set { it.copy(error = null) }

    fun clear() {
        live?.clear()
        listening.clear()
        translating.clear()
        interpreting.clear()
        voice.stop()
        usage.resetSession()
        diag.log("session", "cleared")
        val now = System.currentTimeMillis()
        store.markCleared(now)
        board.set {
            it.copy(
                entries = emptyList(), notice = null, sessionStarted = now, askSave = false,
                speakerNames = emptyMap(), catchUp = null, summary = null,
            )
        }
    }

    // ---------------------------------------------------------------- conversation

    /** Listen, Conversation or Meeting. The screen starts empty in the new mode (a talk or a meeting is already in History). */
    fun setMode(mode: AppMode) {
        if (isRunning || settings.value.mode == mode) return
        if (board.value.entries.isNotEmpty()) clear()
        settings.update { it.copy(mode = mode) }
        diag.log("session", "mode ${mode.title}")
    }

    /** Saves the conversation that just ended to History (with a summary), then clears the screen. */
    fun saveConversation() {
        scope.launch {
            conversation.save(store)
            clear()
        }
    }

    /** The conversation that just ended is not kept. */
    fun discardConversation() = clear()

    /** The ask to save is put away; the conversation stays on screen (it can still be saved from the menu). */
    fun keepConversationOpen() = board.set { it.copy(askSave = false) }

    /** My turn: the next words are [side]'s. */
    fun myTurn(side: Int) = conversation.myTurn(side)

    /** A tap on a half while the phone speaks: stop speaking. */
    fun interrupt() = conversation.interrupt()

    /** A tapped line is said again. */
    fun replay(id: Long) = conversation.replay(id)

    fun retry(id: Long) {
        val e = board.find(id) ?: return
        when {
            e.asr != null -> {
                board.update(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
                val s = settings.value
                when {
                    s.conversation -> interpreting.retry(id)
                    s.meeting -> meeting.retry(id)
                    else -> translating.retry(id)
                }
            }
            listening.retry(id) -> board.update(id) { it.copy(status = EntryStatus.QUEUED, error = null) }
            else -> board.remove(id)
        }
    }

    // ---------------------------------------------------------------- meeting

    /** A tapped star: the line is (or no longer is) a key moment. */
    fun bookmark(id: Long) = meeting.bookmark(id)

    /** The user named a voice ("Speaker 2" → "Aisyah"); empty goes back to the number. */
    fun renameSpeaker(tag: String, name: String) = meeting.rename(tag, name)

    /** "What did I miss": the last few minutes in short. */
    fun catchUp() = meeting.catchUp()

    fun dismissCatchUp() = meeting.dismissCatchUp()

    /** The meeting notes (summary, decisions, action items), written again. */
    fun summarizeMeeting() = meeting.summarize()

    /** What a voice is called on screen. */
    fun speakerLabel(tag: String?, names: Map<String, String>) = meeting.label(tag, names)

    /** A finished piece of speech from the microphone (tests call it directly). */
    internal fun onSegment(seg: Segment, startWall: Long) = listening.onSegment(seg, startWall)

    /**
     * Pieces go to Whisper, unless Soniox is hearing them live. A piece that began before Soniox
     * was hearing (it just connected, or failed) goes to Whisper too, so no speech is lost.
     */
    private fun onPiece(seg: Segment, startWall: Long) {
        val l = live
        if (liveThisRun && l != null && l.active && startWall + seg.startOffsetMs >= l.activeSince) return
        listening.onSegment(seg, startWall)
    }

    fun exportText(): String {
        val st = board.value
        val s = settings.value
        if (s.meeting) return TranscriptStore.text(meetingRecord(st))
        if (!s.conversation) return TranscriptStore.text(st.entries, st.sessionStarted)
        return TranscriptStore.text(SessionRecord(st.sessionStarted, System.currentTimeMillis(), st.entries, true, s.mine.name, s.theirs?.name))
    }

    /** A report of the transcript on screen, for "Send report". */
    fun report(): String {
        val st = board.value
        return SessionReport.build(
            device = diag.deviceLine(),
            settings = describe(settings.value),
            started = st.sessionStarted,
            ended = System.currentTimeMillis(),
            lines = st.entries,
            events = diag.since(st.sessionStarted),
            usage = usage.session.value,
            limits = usage.groqLimits.value,
        )
    }

    // ---------------------------------------------------------------- session

    /** Brings back the transcript if the app was closed or killed in the middle of it. */
    private fun restore() {
        // A conversation is kept only if it is saved at the end; a talk comes back in Listen, a meeting in Meeting.
        val s = settings.value
        if (s.conversation) return
        val r = runCatching { store.latest(RESTORE_WITHIN_MS) }.getOrNull()
            ?.takeIf { !it.conversation && it.meeting == s.meeting } ?: return
        val kept = r.entries.filter { !it.pending && (it.hasTranslation || it.source != null) }
        if (kept.isEmpty()) return
        board.ids.set(kept.maxOf { it.id })
        translating.restoredUpTo(board.ids.get())
        savedKey = Triple(kept, r.speakers, r.summary)
        board.set { EngineState(entries = kept, sessionStarted = r.started, speakerNames = r.speakers, summary = r.summary) }
        diag.log("session", "restored ${kept.size} lines")
    }

    /** Saves the transcript every couple of seconds while it changes. */
    private suspend fun autosave() {
        while (true) {
            delay(AUTOSAVE_MS)
            if (settings.value.conversation) continue
            val st = board.value
            val kept = st.entries.filter { !it.pending }
            val key = Triple(kept, st.speakerNames, st.summary)
            if (key == savedKey || kept.none { it.hasTranslation }) continue
            savedKey = key
            val record = if (settings.value.meeting) meetingRecord(st) else SessionRecord(st.sessionStarted, System.currentTimeMillis(), kept)
            withContext(Dispatchers.IO) {
                runCatching { store.save(record) }
                    .onFailure { diag.log("store", "save failed: ${it.message}") }
            }
        }
    }

    /** After Stop: once the last pieces are translated, a report of this run is saved (and uploaded). */
    private fun onRunEnded(started: Long) {
        diag.log("session", "stop")
        val r = reports ?: return
        scope.launch {
            val until = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < until && board.value.entries.any { it.pending }) delay(1_000)
            val lines = board.value.entries.filter { (it.timing?.spokenEnd?.takeIf { t -> t > 0 } ?: it.time) >= started }
            val error = board.value.error
            if (lines.isEmpty() && error == null) return@launch
            val s = settings.value
            val text = SessionReport.build(
                diag.deviceLine(), describe(s), started, System.currentTimeMillis(), lines, diag.since(started),
                usage.session.value, usage.groqLimits.value,
            )
            runCatching { r.save("session", text, send = s.autoSendReports && s.githubToken.isNotBlank()) }
        }
    }

    private fun recordUsage(c: CallUsage) = usage.record(c)

    /** The settings that matter for a report, without any keys. */
    private fun describe(s: AppSettings): String = buildString {
        append("speed ${s.pace.title} · from ${s.fromLanguage?.name ?: "auto"} · to ${s.targets.joinToString(" + ") { it.name }}")
        append(" · mode ${s.talkType.title}")
        append(" · translator ${if (s.claudeKey.isBlank()) "Groq" else "Claude ${s.claudeModel.title} → ${s.claudeModel.resolve(s.pace).title}"}")
        append(" · mic ${s.micSource.short}${s.testedSource?.let { " (tested ${it.short})" } ?: ""}")
        append(" · device ${if (s.inputDeviceId == 0) "auto" else s.inputDeviceId}")
        append(" · sensitivity ${if (s.autoSensitivity) "auto" else s.sensitivity}")
        append(" · phone processing ${if (s.phoneProcessing) "on" else "off"}")
        append(" · groq ${s.modelList().joinToString(",")}")
        append(" · listening ${if (s.useSoniox) "live (Soniox)" else "Whisper"}")
        if (s.meeting) {
            append(" · MEETING to ${s.toLanguage.name} · room ${s.fromLanguage?.name ?: "auto"}")
            append(" · read aloud ${if (s.meetingReadAloud) "on" else "off"} · my words aloud ${if (s.meetingSpeakMine) "on" else "off"}")
        }
        if (s.conversation) {
            append(" · CONVERSATION ${s.mine.name} + ${s.theirs?.name ?: "?"}")
            append(" · voice ${if (s.speakAloud) "on" else "off"} · cut-in ${if (s.autoCutIn) "auto" else "tap"}")
            append(" · echo ${if (!s.echoChecked) "unchecked" else if (s.echoCancels) "cancelled" else "mic pauses"}")
        }
    }


    private companion object {
        /** A transcript last changed within this time is shown again when the app reopens. */
        const val RESTORE_WITHIN_MS = 60 * 60 * 1000L
        const val AUTOSAVE_MS = 1_500L
    }
}

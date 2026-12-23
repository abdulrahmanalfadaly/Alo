package com.jum3a.livetranslate.session

import android.content.Context
import com.jum3a.livetranslate.ai.ConversationInterpreter
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.Voice
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Conversation, part 3: the phone as the interpreter's body while two people talk. It greets the
 * other person, checks once whether the phone can hear past its own voice, keeps the halves lit for
 * whoever is talking, and handles someone cutting in while the phone speaks: it pauses, and either
 * stops (real words came) or carries on (a cough, a bang, a false alarm).
 */
internal class ConversationSession(
    private val app: Context,
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val voice: Voice,
    private val interpreter: ConversationInterpreter,
    private val interpreting: Interpreting,
    private val meter: StateFlow<Meter>,
    /** The mic's level right now, even while muted. */
    private val level: () -> Float,
    private val scope: CoroutineScope,
) {
    private val prefs = app.getSharedPreferences("conversation", Context.MODE_PRIVATE)
    private var jobs = emptyList<Job>()
    private var restoreAudio: (() -> Unit)? = null
    /** The echo check is playing its sound: nothing the mic hears is passed on. */
    @Volatile private var checking = false
    /** The phone heard its own voice this session: the mic pauses while it speaks from now on. */
    @Volatile private var echoFailed = false

    /** The mic can stay on while the phone speaks (its echo canceller takes the phone's voice out). */
    private val echoOk: Boolean get() = settings.value.echoCancels && !echoFailed

    /** What the mic hears now is not passed on: the echo check, or the phone speaking without an echo canceller. */
    fun muted(): Boolean {
        if (checking) return true
        if (echoOk) return false
        return voice.speaking.value != null || voice.isPaused ||
            System.currentTimeMillis() - voice.lastEnded < AFTER_VOICE_MS
    }

    fun start() {
        val s = settings.value
        echoFailed = false
        val callPath = !s.echoChecked || s.echoCancels
        voice.callPath = callPath
        restoreAudio = if (callPath) Voice.useCallAudio(app) else null
        voice.prepare()
        jobs = listOf(
            scope.launch { greet() },
            scope.launch { watch() },
        )
        diag.log("conv", "start · ${s.mine.code} + ${s.theirs?.code} · echo ${if (!s.echoChecked) "to check" else if (s.echoCancels) "cancelled" else "mic pauses"}")
    }

    /** Listening stopped. */
    fun ended() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        checking = false
        voice.stop()
        restoreAudio?.invoke()
        restoreAudio = null
        board.set { st ->
            st.copy(
                liveSide = null, speakingTo = null, forcedSide = null,
                askSave = st.entries.any { it.speaker != null && it.status == EntryStatus.DONE && it.asr != null },
            )
        }
    }

    /** Someone tapped My turn on their half: the next words are theirs, and the phone stops talking. */
    fun myTurn(side: Int) {
        voice.stop()
        board.set { it.copy(forcedSide = if (it.forcedSide == side) null else side) }
    }

    /** Someone tapped their half while the phone was speaking: stop now. */
    fun interrupt() {
        if (voice.speaking.value != null || voice.isPaused) diag.log("conv", "stopped by a tap")
        voice.stop()
    }

    /** Says a line again (it was tapped). */
    fun replay(id: Long) {
        val e = board.find(id) ?: return
        val side = e.speaker ?: return
        val text = e.text ?: return
        val s = settings.value
        val theirs = s.theirs ?: return
        val to = if (e.ask) side else 1 - side
        voice.stop()
        voice.say(listOf(Voice.Line(id, to, text, if (to == SIDE_MINE) s.mine.code else theirs.code)))
    }

    /** The phone heard its own voice: its echo canceller doesn't work here, so the mic pauses while it speaks. */
    fun echoHeard() {
        if (!echoOk) return
        echoFailed = true
        diag.log("conv", "echo heard: the mic now pauses while the phone speaks")
        settings.update { it.copy(echoCancels = false) }
        voice.callPath = false
        restoreAudio?.invoke()
        restoreAudio = null
        board.set { it.copy(notice = "The phone heard itself · the mic now pauses while it speaks") }
    }

    /** Save the conversation to History, with a short summary in both languages. */
    suspend fun save(store: TranscriptStore) {
        val st = board.value
        val s = settings.value
        val theirs = s.theirs
        board.set { it.copy(askSave = false, saving = true) }
        val summary = interpreting.request(s)?.let { req ->
            withTimeoutOrNull(SUMMARY_WAIT_MS) {
                runCatching { interpreter.summarize(s.apiKey, s.modelList(), s.claudeKey.takeIf { it.isNotBlank() }, req) }.getOrNull()
            }
        }
        val kept = st.entries.filter { !it.pending && (it.hasTranslation || it.source != null) }
        runCatching {
            store.save(
                SessionRecord(
                    st.sessionStarted, System.currentTimeMillis(), kept,
                    conversation = true, mine = s.mine.name, theirs = theirs?.name, summary = summary,
                ),
            )
        }.onFailure { diag.log("store", "conversation save failed: ${it.message}") }
        diag.log("conv", "saved ${kept.size} lines" + if (summary != null) " with a summary" else "")
        board.set { it.copy(saving = false) }
    }

    // ---------------------------------------------------------------- greeting and echo check

    /**
     * Greets the other person in their language. The first time, the greeting is also the echo check:
     * while the phone says it, the mic listens. If the phone's voice comes through hardly louder than
     * the room, the echo canceller works and the mic can stay on while the phone speaks.
     */
    private suspend fun greet() {
        val s = settings.value
        val theirs = s.theirs ?: return
        delay(GREETING_DELAY_MS) // the mic opens and learns the room
        val mineText = if (s.mine.code == "en") GREETING else phrase(GREETING, s.mine.code, s.mine.name)
        val theirsText = phrase(GREETING, theirs.code, theirs.name) ?: return
        val id = board.ids.incrementAndGet()
        board.set {
            it.copy(
                entries = it.entries + Entry(
                    id, System.currentTimeMillis(), 0, source = mineText ?: GREETING, text = theirsText,
                    status = EntryStatus.DONE, speaker = SIDE_MINE,
                ),
            )
        }
        val line = Voice.Line(id, SIDE_THEIRS, theirsText, theirs.code)
        if (s.echoChecked) {
            if (s.speakAloud) voice.say(listOf(line))
            return
        }
        // The one-time echo check.
        val room = sample(ROOM_SAMPLE_MS)
        checking = true
        try {
            voice.say(listOf(line))
            val started = withTimeoutOrNull(VOICE_START_WAIT_MS) { while (voice.speaking.value == null) delay(30) }
            if (started == null) {
                diag.log("conv", "echo check skipped: no voice for ${theirs.name}")
                return
            }
            val heard = mutableListOf<Float>()
            while (voice.speaking.value != null && heard.size < 400) {
                heard += level()
                delay(30)
            }
            if (heard.size < 10) return
            val during = heard.sorted()[heard.size / 2]
            val leak = during - room
            val cancels = AudioCapture.echoCancellerAvailable() && leak < ECHO_LEAK_DB
            diag.log("conv", "echo check: room ${"%.0f".format(room)} dB, while speaking ${"%.0f".format(during)} dB → ${if (cancels) "cancelled" else "mic pauses"}")
            settings.update { it.copy(echoChecked = true, echoCancels = cancels) }
            if (!cancels) {
                voice.callPath = false
                restoreAudio?.invoke()
                restoreAudio = null
            }
        } finally {
            delay(AFTER_VOICE_MS)
            checking = false
        }
    }

    /** The room's level: the median of what the mic hears over [ms]. */
    private suspend fun sample(ms: Long): Float {
        val xs = mutableListOf<Float>()
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            xs += level()
            delay(30)
        }
        return xs.sorted().getOrElse(xs.size / 2) { -90f }
    }

    /** [text] in [language], translated once and then kept on the phone. */
    private suspend fun phrase(text: String, code: String, language: String): String? {
        val key = "greeting.$code"
        prefs.getString(key, null)?.let { return it }
        val s = settings.value
        val out = runCatching { interpreter.phrase(s.apiKey, s.modelList(), s.claudeKey.takeIf { it.isNotBlank() }, text, language) }.getOrNull()
        if (out != null) prefs.edit().putString(key, out).apply()
        return out
    }

    // ---------------------------------------------------------------- live state and cut-ins

    private suspend fun watch() {
        var loudSince = 0L
        var pausedAt = 0L
        var quietSince = 0L
        while (currentContextActive()) {
            delay(WATCH_MS)
            val now = System.currentTimeMillis()
            val st = board.value
            val m = meter.value

            // Whose half is lit: the live words' speaker, or, while someone is heard, whose turn it is.
            val live = st.entries.lastOrNull { it.status == EntryStatus.TRANSCRIBING && it.source != null }
            val hearing = m.capturingMs > 0 && !muted()
            val side = live?.speaker ?: if (hearing) st.forcedSide ?: interpreting.lastSide?.let { 1 - it } else null
            val to = voice.speaking.value?.side
            if (side != st.liveSide || to != st.speakingTo) board.set { it.copy(liveSide = side, speakingTo = to) }

            val s = settings.value
            if (!echoOk || !s.autoCutIn) continue
            if (voice.speaking.value != null) {
                // Only a close, loud voice counts: as loud as the people at the table usually are.
                val loud = m.speaking && m.db >= (m.voiceDb ?: m.thresholdDb) - CUT_IN_MARGIN_DB
                if (!loud) {
                    loudSince = 0
                } else if (loudSince == 0L) {
                    loudSince = now
                } else if (now - loudSince >= CUT_IN_MS) {
                    voice.pause()
                    pausedAt = now
                    quietSince = 0
                    loudSince = 0
                    diag.log("conv", "paused: someone is talking")
                }
            } else if (voice.isPaused) {
                // Real words: stop for good. Only noise: carry on where it stopped.
                val words = st.entries.any { e ->
                    maxOf(e.timing?.spokenEnd ?: 0L, e.time) >= pausedAt - 1_500 &&
                        (e.source ?: "").trim().split(Regex("\\s+")).count { it.isNotBlank() } >= 2
                }
                if (words) {
                    voice.stop()
                    diag.log("conv", "cut in: stopped")
                    continue
                }
                val stillTalking = m.capturingMs > 0 ||
                    st.entries.any { it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING }
                if (stillTalking) quietSince = 0 else if (quietSince == 0L) quietSince = now
                if ((quietSince != 0L && now - quietSince >= FALSE_ALARM_MS) || now - pausedAt >= PAUSE_MAX_MS) {
                    voice.resume()
                    diag.log("conv", "false alarm: carrying on")
                }
            }
        }
    }

    private suspend fun currentContextActive() = kotlinx.coroutines.currentCoroutineContext().isActive

    private companion object {
        const val GREETING = "Hi! I'm translating this conversation. Just speak normally."
        /** After the phone stops speaking, the mic waits this long (the room's echo dies down). */
        const val AFTER_VOICE_MS = 300L
        const val GREETING_DELAY_MS = 1_200L
        const val ROOM_SAMPLE_MS = 600L
        const val VOICE_START_WAIT_MS = 6_000L
        /** The phone's voice louder than the room by this much: the echo canceller isn't removing it. */
        const val ECHO_LEAK_DB = 10f
        const val WATCH_MS = 100L
        /** A voice this close to the people's usual level, for this long, pauses the phone. */
        const val CUT_IN_MARGIN_DB = 6f
        const val CUT_IN_MS = 450L
        /** Paused, and quiet again this long with no words: a false alarm. */
        const val FALSE_ALARM_MS = 1_500L
        const val PAUSE_MAX_MS = 8_000L
        const val SUMMARY_WAIT_MS = 25_000L
    }
}

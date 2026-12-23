package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.LiveSpeech
import com.jum3a.livetranslate.ai.SonioxClient
import com.jum3a.livetranslate.ai.SonioxException
import com.jum3a.livetranslate.ai.SonioxToken
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.usage.CallUsage
import com.jum3a.livetranslate.usage.Prices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Where a live line ends, which is how often it is translated. A line always ends where Soniox
 * marks the end of a thought (`<end>`, after the speaker pauses for up to [endpointMs]); it also
 * ends at one of [breaks] once it is [softMs] long, and at [hardMs] it is cut anyway.
 */
internal data class Cut(val breaks: String, val softMs: Long, val hardMs: Long, val endpointMs: Int) {
    companion object {
        private const val SENTENCE_ENDS = ".?!…。？！؟।۔"
        private const val PHRASE_ENDS = ",;:،؛、，；："

        /**
         * - Fast: each phrase as it comes (at a comma or full stop, after a second or so of speech).
         * - Balanced: each full sentence.
         * - Accurate: a complete thought, when the speaker pauses (a very long one at a full stop).
         */
        /** Conversation: a turn ends when the person pauses 0.8 s; a very long one is cut at 25 s. */
        val CONVERSATION = Cut("", softMs = Long.MAX_VALUE, hardMs = 25_000, endpointMs = 800)

        fun of(pace: Pace): Cut = when (pace) {
            Pace.FAST -> Cut(SENTENCE_ENDS + PHRASE_ENDS, softMs = 1_200, hardMs = 6_000, endpointMs = 500)
            Pace.BALANCED -> Cut(SENTENCE_ENDS, softMs = 0, hardMs = 16_000, endpointMs = 1_000)
            Pace.ACCURATE -> Cut(SENTENCE_ENDS, softMs = 20_000, hardMs = 28_000, endpointMs = 2_000)
        }
    }
}

/**
 * Builds lines from the words Soniox streams back. Confirmed words collect until the line ends as
 * [cut] says; at its longest it is cut before the last word, which may still be growing.
 * Times are milliseconds from the start of the stream. Not thread-safe: [LiveListening] locks it.
 */
internal class LiveTranscript(var cut: Cut, var splitOnSpeaker: Boolean = false) {
    data class Line(val text: String, val startMs: Long, val endMs: Long, val language: String?, val speaker: String? = null)

    private val finals = mutableListOf<SonioxToken>()
    private var guesses: List<SonioxToken> = emptyList()

    /** Everything heard for the line being built: confirmed words, then the current guesses. */
    val text: String get() = (finals + guesses).joinToString("") { it.text }.trim()

    val startMs: Long? get() = (finals.firstOrNull() ?: guesses.firstOrNull())?.startMs

    /** The language and the voice of the words being heard (the most common so far). */
    val language: String? get() = majority((finals + guesses).mapNotNull { it.language })
    val speaker: String? get() = majority((finals + guesses).mapNotNull { it.speaker })

    private fun majority(xs: List<String>): String? = xs.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    /** Takes one answer from Soniox; returns the lines it completed, oldest first. */
    fun add(newFinals: List<SonioxToken>, newGuesses: List<SonioxToken>): List<Line> {
        val out = mutableListOf<Line>()
        for (t in newFinals) {
            if (t.isMarker) {
                take(finals.size)?.let(out::add)
                continue
            }
            if (t.text.isEmpty()) continue
            // Conversation: another voice took over, so the line so far was the other person's.
            if (splitOnSpeaker && t.speaker != null && finals.isNotEmpty()) {
                val current = finals.lastOrNull { it.speaker != null }?.speaker
                if (current != null && current != t.speaker) take(finals.size)?.let(out::add)
            }
            finals += t
            val length = t.endMs - finals.first().startMs
            if (length >= cut.softMs && endsWith(t.text, cut.breaks)) {
                take(finals.size)?.let(out::add)
            } else if (length >= cut.hardMs) {
                // Cut before the last word: its next part may not have arrived yet.
                val lastWord = finals.indexOfLast { it.text.startsWith(" ") }
                take(if (lastWord > 0) lastWord else finals.size)?.let(out::add)
            }
        }
        guesses = newGuesses.filter { !it.isMarker && it.text.isNotEmpty() }
        return out
    }

    /** The rest, as a line (after Stop, or before Whisper takes over). [withGuesses]: also the unconfirmed words. */
    fun flush(withGuesses: Boolean): Line? {
        if (withGuesses) finals += guesses
        guesses = emptyList()
        return take(finals.size)
    }

    fun clear() {
        finals.clear()
        guesses = emptyList()
    }

    private fun take(count: Int): Line? {
        if (count <= 0) return null
        val words = finals.subList(0, count).toList()
        repeat(count) { finals.removeAt(0) }
        val text = words.joinToString("") { it.text }.trim()
        if (text.isBlank()) return null
        return Line(
            text, words.first().startMs, words.last().endMs,
            majority(words.mapNotNull { it.language }), majority(words.mapNotNull { it.speaker }),
        )
    }

    private companion object {
        fun endsWith(text: String, breaks: String): Boolean = text.trimEnd().lastOrNull()?.let { it in breaks } == true
    }
}

/**
 * Live listening: the microphone's sound streams to Soniox while it is recorded, and the words
 * appear on the line as they are said. When a thought is finished the line goes to [onHeard]
 * (translating), the same way Whisper's lines do. If Soniox can't be reached, [active] turns false
 * and the engine sends the pieces to Whisper instead; Soniox is tried again a little later (not
 * after a refused key).
 */
internal class LiveListening(
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val client: LiveSpeech,
    private val scope: CoroutineScope,
    private val onUsage: (CallUsage) -> Unit,
    private val onHeard: (Long) -> Unit,
) {
    /** Conversation: who the app thinks is speaking, from the language and the voice heard so far. */
    var sideOf: ((language: String?, voiceTag: String?) -> Int?)? = null
    private val lock = Any()
    private val transcript = LiveTranscript(Cut.of(Pace.BALANCED))

    private var stream: LiveSpeech.Stream? = null
    /** Each connection's number: answers from an older one are ignored. */
    private var generation = 0
    private var running = false
    /** Wall-clock time of the stream's first sample. */
    private var streamWall = 0L
    private var samplesSent = 0L
    private var samplesBilled = 0L
    /** The line on screen being built from the live words; 0 if none. */
    private var liveId = 0L
    private var failures = 0
    private var retryJob: Job? = null
    private var finishJob: Job? = null

    /** Soniox is connected and hearing: the engine doesn't send pieces to Whisper. */
    @Volatile var active = false
        private set
    /** Since when Soniox has been hearing; a piece that began before this goes to Whisper. */
    @Volatile var activeSince = Long.MAX_VALUE
        private set

    fun start() {
        synchronized(lock) {
            running = true
            failures = 0
            connect()
        }
    }

    /** Stop: Soniox confirms the last words and the line is finished. */
    fun stop() {
        synchronized(lock) {
            running = false
            retryJob?.cancel()
            val s = stream ?: return
            s.finish()
            val gen = generation
            finishJob = scope.launch {
                delay(FINISH_WAIT_MS)
                synchronized(lock) { if (gen == generation) close(withGuesses = true) }
            }
        }
    }

    /** One 30 ms frame of 16 kHz audio from the microphone. */
    fun onFrame(frame: ShortArray, count: Int) {
        synchronized(lock) {
            val s = stream ?: return
            if (samplesSent == 0L) streamWall = System.currentTimeMillis() - count * 1000L / AudioCapture.SAMPLE_RATE
            if (s.send(frame, count)) samplesSent += count
        }
    }

    /** The transcript was cleared: the line being built goes too. */
    fun clear() {
        synchronized(lock) {
            transcript.clear()
            liveId = 0
        }
    }

    private fun connect() {
        val s = settings.value
        val conversation = s.conversation
        val cut = cutFor(s)
        transcript.cut = cut
        transcript.splitOnSpeaker = s.manyVoices
        val gen = ++generation
        samplesSent = 0
        samplesBilled = 0
        val config = if (conversation) {
            SonioxClient.config(listOfNotNull(s.mine.code, s.theirs?.code), s.notes, cut.endpointMs, speakers = true)
        } else if (s.meeting) {
            // Meeting: anyone may speak any language; the user's and the room's are the likeliest.
            SonioxClient.config(listOfNotNull(s.toLanguage.code, s.fromLanguage?.code).distinct(), s.terms, cut.endpointMs, speakers = true)
        } else {
            SonioxClient.config(s.fromLanguage?.code, s.notes, cut.endpointMs)
        }
        diag.log(
            "live",
            "connecting · ${SonioxClient.MODEL} · " +
                when {
                    conversation -> "conversation ${s.mine.code}+${s.theirs?.code}"
                    s.meeting -> "meeting ${s.toLanguage.code}+${s.fromLanguage?.code ?: "any"}"
                    else -> s.fromLanguage?.code ?: "any language"
                },
        )
        stream = client.open(
            s.sonioxKey, config,
            object : LiveSpeech.Listener {
                override fun onTokens(finals: List<SonioxToken>, guesses: List<SonioxToken>) {
                    synchronized(lock) { if (gen == generation) heard(finals, guesses) }
                }

                override fun onFinished() {
                    synchronized(lock) { if (gen == generation) close(withGuesses = true) }
                }

                override fun onFailure(e: IOException) {
                    synchronized(lock) { if (gen == generation) failed(e) }
                }
            },
        )
        active = true
        activeSince = System.currentTimeMillis()
    }

    private fun heard(finals: List<SonioxToken>, guesses: List<SonioxToken>) {
        if (failures > 0 && finals.isNotEmpty()) {
            failures = 0
            if (board.value.notice?.startsWith(NOTICE_PREFIX) == true) board.set { it.copy(notice = null) }
            diag.log("live", "hearing again")
        }
        // Speed can change while listening: it applies from the next line.
        transcript.cut = cutFor(settings.value)
        for (line in transcript.add(finals, guesses)) commit(line)
        showLive()
    }

    /** The words being heard, on a line of their own until the thought is finished. */
    private fun showLive() {
        val text = transcript.text
        if (text.isBlank()) {
            if (liveId != 0L && board.find(liveId)?.asr == null) {
                board.remove(liveId)
                liveId = 0
            }
            return
        }
        val start = streamWall + (transcript.startMs ?: 0)
        val side = sideOf?.invoke(transcript.language, transcript.speaker)
        if (liveId == 0L || board.find(liveId) == null) {
            liveId = board.ids.incrementAndGet()
            val e = Entry(
                liveId, start, 0, source = text, status = EntryStatus.TRANSCRIBING, timing = LineTiming(spokenEnd = 0),
                speaker = side, voiceTag = transcript.speaker,
            )
            board.set { it.copy(entries = it.entries + e) }
        } else {
            board.update(liveId) { it.copy(source = text, time = start, speaker = side ?: it.speaker, voiceTag = transcript.speaker ?: it.voiceTag) }
        }
    }

    private fun commit(line: LiveTranscript.Line) {
        val now = System.currentTimeMillis()
        val spokenEnd = (streamWall + line.endMs).coerceAtMost(now)
        val audioMs = line.endMs - line.startMs
        val conversation = settings.value.manyVoices
        val lang = when {
            conversation -> Languages.find(line.language)?.name ?: line.language
            settings.value.fromLanguage == null -> Languages.find(line.language)?.name
            else -> null
        }
        val timing = LineTiming(
            spokenEnd = spokenEnd, audioMs = audioMs, asrStart = spokenEnd, asrEnd = now,
            asrModel = SonioxClient.MODEL_NAME, uploadFormat = "stream",
        )
        val id = liveId.takeIf { it != 0L && board.find(it) != null } ?: board.ids.incrementAndGet().also { newId ->
            board.set { it.copy(entries = it.entries + Entry(newId, streamWall + line.startMs, audioMs)) }
        }
        liveId = 0
        board.update(id) {
            it.copy(
                time = streamWall + line.startMs, durationMs = audioMs, asr = line.text, source = line.text,
                lang = lang, status = EntryStatus.TRANSLATING, error = null, timing = timing,
                voiceTag = line.speaker,
            )
        }
        diag.log("live", "#$id ${audioMs} ms · ${line.language ?: "?"} · ${now - spokenEnd} ms after the words · \"${line.text.take(100)}\"")
        bill()
        onHeard(id)
    }

    /** The stream ended (after Stop, or before Whisper takes over): the rest becomes a line. */
    private fun close(withGuesses: Boolean) {
        finishJob?.cancel()
        transcript.flush(withGuesses)?.let(::commit)
        if (liveId != 0L) {
            board.remove(liveId)
            liveId = 0
        }
        bill()
        stream?.cancel()
        stream = null
        generation++
        active = false
        activeSince = Long.MAX_VALUE
    }

    private fun failed(e: IOException) {
        val auth = e is SonioxException && e.isAuth
        diag.log("live", "failed: ${e.javaClass.simpleName}: ${e.message}")
        // The words Soniox confirmed are kept; the guesses are heard again by Whisper.
        close(withGuesses = false)
        if (!running) return
        failures++
        val notice = if (auth) "$NOTICE_PREFIX key rejected · using Whisper" else "$NOTICE_PREFIX unavailable · using Whisper"
        board.set { it.copy(notice = notice) }
        if (auth) return
        val wait = (RETRY_FIRST_MS shl (failures - 1).coerceAtMost(3)).coerceAtMost(RETRY_MAX_MS)
        retryJob = scope.launch {
            delay(wait)
            synchronized(lock) { if (running && stream == null) connect() }
        }
    }

    /** Counts the audio streamed since the last count (Soniox charges by the hour of audio). */
    private fun bill() {
        val ms = (samplesSent - samplesBilled) * 1000 / AudioCapture.SAMPLE_RATE
        if (ms < 1_000) return
        samplesBilled = samplesSent
        onUsage(CallUsage(SonioxClient.MODEL_NAME, audioMs = ms, costUsd = Prices.sonioxCost(ms)))
    }

    /** Conversation: a line is a turn, so it ends when the person stops (or another voice starts). */
    private fun cutFor(s: AppSettings): Cut = if (s.conversation) Cut.CONVERSATION else Cut.of(s.pace)

    private companion object {
        const val NOTICE_PREFIX = "Live listening"
        /** After Stop, how long to wait for Soniox's last words. */
        const val FINISH_WAIT_MS = 5_000L
        const val RETRY_FIRST_MS = 15_000L
        const val RETRY_MAX_MS = 120_000L
    }
}

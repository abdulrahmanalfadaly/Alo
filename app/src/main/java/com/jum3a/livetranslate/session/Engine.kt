package com.jum3a.livetranslate.session

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.jum3a.livetranslate.ai.AsrFilter
import com.jum3a.livetranslate.ai.ChatBackend
import com.jum3a.livetranslate.ai.ClaudeBackend
import com.jum3a.livetranslate.ai.ClaudeInterpreter
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.ai.SpeechToText
import com.jum3a.livetranslate.ai.Translator
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.AudioUtil
import com.jum3a.livetranslate.audio.MicConfig
import com.jum3a.livetranslate.audio.OpenedMic
import com.jum3a.livetranslate.audio.Resampler
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.audio.Segmenter
import com.jum3a.livetranslate.audio.SegmenterParams
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.diag.Reports
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Defaults
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.MicSource
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.usage.CallUsage
import com.jum3a.livetranslate.usage.UsageMeter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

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
) {
    val hasTranslation: Boolean get() = !text.isNullOrBlank() || !text2.isNullOrBlank()
    val pending: Boolean
        get() = status == EntryStatus.QUEUED || status == EntryStatus.TRANSCRIBING ||
            status == EntryStatus.TRANSLATING || status == EntryStatus.WAITING
}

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
)

/**
 * The live pipeline:
 *   microphone → (resample to 16 kHz) → [Segmenter] → utterance audio → Whisper (speech text) → Claude / Groq (translation) → screen.
 * Speech recognition and translation run as two queues so the next utterance can be
 * transcribed while the previous one is being translated.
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
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(EngineState(sessionStarted = System.currentTimeMillis()))
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _meter = MutableStateFlow(Meter())
    val meter: StateFlow<Meter> = _meter.asStateFlow()

    private val translator = Translator(chat, claude).also { it.onUsage = { c -> recordUsage(c) } }
    internal val recognizer = Recognizer(speech, app.cacheDir, diag, { c -> recordUsage(c) }) { n ->
        if (_state.value.notice != n) _state.update { it.copy(notice = n) }
    }

    /** Each piece's audio (16 kHz PCM) until it has been recognised. */
    private val audio = ConcurrentHashMap<Long, ShortArray>()
    /** How much of each piece was speech (ms), to judge a lone "you" or "thank you" from Whisper. */
    private val speechMs = ConcurrentHashMap<Long, Int>()
    private val asrQueue = Channel<Long>(Channel.UNLIMITED)
    private val mtQueue = Channel<Long>(Channel.UNLIMITED)
    private val ids = AtomicLong(0)
    private var captureJob: Job? = null

    @Volatile private var lastSpeech = ""
    /** Recent languages Whisper detected on its own (codes), newest last. */
    private val detected = ArrayDeque<String>()
    /** Chunks recognised since the language was last checked. */
    private var sinceCheck = 0

    // Interpreter memory (only touched by the translation worker, apart from clear()).
    /** Unfinished speech held back from the last chunk, completed with the next one. */
    @Volatile private var carry = ""
    /** The entry whose text the carry came from; a late flush is appended to it. */
    @Volatile private var carryEntryId = 0L
    /** The line Claude is holding until the rest of the thought arrives (Accurate); 0 if none. */
    @Volatile private var waitingId = 0L
    /** Last entry translated in order; older ids (retries) are translated on their own. */
    @Volatile private var lastMtId = 0L
    /** Running summary of the talk: topic, points, names, terms. */
    @Volatile private var summary = ""
    private var doneSinceSummary = 0
    /** With Claude: how many of the talk's lines the notes already cover (lines Claude is no longer sent). */
    @Volatile private var summarizedUpTo = 0
    private var summaryJob: Job? = null

    /** The transcript as last saved, to save only when it changed. */
    @Volatile private var savedEntries: List<Entry>? = null

    init {
        restore()
        scope.launch { asrWorker() }
        scope.launch { mtWorker() }
        scope.launch { autosave() }
    }

    val isRunning: Boolean get() = captureJob?.isActive == true

    fun start(): Boolean {
        if (isRunning) return true
        val s = settings.value
        if (s.apiKey.isBlank()) {
            _state.update { it.copy(error = "Add a Groq key") }
            return false
        }
        val started = System.currentTimeMillis()
        diag.log("session", "start · ${describe(s)}")
        _state.update { it.copy(running = true, error = null, notice = null, micHint = null, micInfo = "Starting…") }
        // The first piece is ready only after a pause in the speech; by then the connections are open.
        scope.launch(Dispatchers.IO) { speech.warm() }
        if (s.claudeKey.isNotBlank()) scope.launch(Dispatchers.IO) { claude?.warm() }
        captureJob = scope.launch(Dispatchers.IO) {
            try {
                capture(started)
            } finally {
                onRunEnded(started)
            }
        }
        return true
    }

    fun stop() {
        captureJob?.cancel()
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    fun clear() {
        audio.clear()
        speechMs.clear()
        lastSpeech = ""
        synchronized(detected) { detected.clear() }
        carry = ""
        waitingId = 0
        summaryJob?.cancel()
        summary = ""
        doneSinceSummary = 0
        summarizedUpTo = 0
        usage.resetSession()
        diag.log("session", "cleared")
        val now = System.currentTimeMillis()
        store.markCleared(now)
        _state.update { it.copy(entries = emptyList(), notice = null, sessionStarted = now) }
    }

    fun retry(id: Long) {
        val e = find(id) ?: return
        when {
            e.asr != null -> {
                updateEntry(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
                mtQueue.trySend(id)
            }
            audio.containsKey(id) -> {
                updateEntry(id) { it.copy(status = EntryStatus.QUEUED, error = null) }
                asrQueue.trySend(id)
            }
            else -> removeEntry(id)
        }
    }

    fun exportText(): String = TranscriptStore.text(_state.value.entries, _state.value.sessionStarted)

    /** A report of the transcript on screen, for "Send report". */
    fun report(): String {
        val st = _state.value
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
        val r = runCatching { store.latest(RESTORE_WITHIN_MS) }.getOrNull() ?: return
        val kept = r.entries.filter { !it.pending && (it.hasTranslation || it.source != null) }
        if (kept.isEmpty()) return
        ids.set(kept.maxOf { it.id })
        lastMtId = ids.get()
        savedEntries = kept
        _state.value = EngineState(entries = kept, sessionStarted = r.started)
        diag.log("session", "restored ${kept.size} lines")
    }

    /** Saves the transcript every couple of seconds while it changes. */
    private suspend fun autosave() {
        while (true) {
            delay(AUTOSAVE_MS)
            val st = _state.value
            val kept = st.entries.filter { !it.pending }
            if (kept == savedEntries || kept.none { it.hasTranslation }) continue
            savedEntries = kept
            withContext(Dispatchers.IO) {
                runCatching { store.save(SessionRecord(st.sessionStarted, System.currentTimeMillis(), kept)) }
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
            while (System.currentTimeMillis() < until && _state.value.entries.any { it.pending }) delay(1_000)
            val lines = _state.value.entries.filter { (it.timing?.spokenEnd?.takeIf { t -> t > 0 } ?: it.time) >= started }
            val error = _state.value.error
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

    // ---------------------------------------------------------------- capture

    private fun segmenterParams(s: AppSettings) = SegmenterParams(
        sensitivity = if (s.autoSensitivity) null else s.sensitivity,
        minSegMs = s.pace.minSegMs,
        maxSegMs = s.pace.maxSegMs,
        pauseStartMs = s.pace.pauseStartMs,
        pauseEndMs = s.pace.pauseEndMs,
    )

    private fun micConfig(s: AppSettings) = MicConfig(s.micSource, s.testedSource, s.inputDeviceId, s.phoneProcessing)

    private suspend fun capture(startWall: Long) {
        val segmenter = Segmenter(AudioCapture.SAMPLE_RATE, segmenterParams(settings.value)) { seg -> onSegment(seg, startWall) }
        var config = micConfig(settings.value)
        val am = app.getSystemService(AudioManager::class.java)

        val silentSources = mutableSetOf<MicSource>()
        var allSilent = false
        val devicesChanged = AtomicBoolean(false)
        val silenced = AtomicBoolean(false)
        val stopWatchingDevices = AudioCapture.watchDevices(app) { devicesChanged.set(true) }
        var recordingCb: AudioManager.AudioRecordingCallback? = null
        var mic: OpenedMic? = null

        try {
            val frame = ShortArray(segmenter.frameSize)
            var frameFill = 0
            var meterTick = 0
            var chunks = 0L

            while (currentCoroutineContext().isActive) {
                // Open the best mode that hasn't been silent. If every mode was silent, stay on the
                // first one and keep advising the user rather than giving up.
                val opened = try {
                    AudioCapture.open(app, config, if (allSilent) emptySet() else silentSources)
                } catch (e: IllegalStateException) {
                    if (allSilent || silentSources.isEmpty()) throw e
                    allSilent = true // the remaining modes won't open: go back to the first one
                    _state.update { it.copy(micHint = NO_SOUND_HINT) }
                    continue
                }
                mic = opened
                val rec = opened.record
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("Mic busy")
                silenced.set(false)
                recordingCb = watchSilencing(am, rec, silenced)
                diag.log("mic", "open ${opened.description} · ${opened.sampleRate} Hz · ${opened.source}")
                _state.update { it.copy(micInfo = opened.description) }

                val resampler = Resampler(opened.sampleRate, AudioCapture.SAMPLE_RATE)
                val chunk = ShortArray(opened.sampleRate * Segmenter.FRAME_MS / 1000)
                var heardAnything = false
                var zeroMs = 0
                var clipChunks = 0

                reading@ while (currentCoroutineContext().isActive) {
                    var filled = 0
                    while (filled < chunk.size) {
                        val n = rec.read(chunk, filled, chunk.size - filled)
                        if (n < 0) error("Mic stopped (code $n)")
                        filled += n
                    }

                    // Raw-signal checks: pure digital silence (blocked/broken mode) and clipping.
                    var peak = 0
                    var clipped = 0
                    for (i in 0 until filled) {
                        val a = abs(chunk[i].toInt())
                        if (a > peak) peak = a
                        if (a >= CLIP_LEVEL) clipped++
                    }
                    if (peak > 0) heardAnything = true
                    zeroMs = if (peak == 0 && !silenced.get()) zeroMs + Segmenter.FRAME_MS else 0
                    if (clipped > filled / 100) clipChunks++

                    if (!heardAnything && !allSilent && zeroMs >= SILENT_SWITCH_MS) {
                        silentSources += opened.source
                        if (AudioCapture.candidates(app, config, silentSources).isEmpty()) allSilent = true
                        diag.log("mic", "no sound from ${opened.source}")
                        _state.update { it.copy(micHint = if (allSilent) NO_SOUND_HINT else "No sound · trying another mic mode") }
                        break@reading
                    }

                    if (++chunks % HINT_WINDOW_CHUNKS == 0L) {
                        val hint = when {
                            silenced.get() -> SILENCED_HINT
                            !heardAnything -> NO_SOUND_HINT.takeIf { allSilent || zeroMs >= SILENT_SWITCH_MS }
                            clipChunks >= 3 -> TOO_LOUD_HINT
                            else -> null
                        }
                        clipChunks = 0
                        if (_state.value.micHint != hint) {
                            if (hint != null) diag.log("mic", "hint: $hint")
                            _state.update { it.copy(micHint = hint) }
                        }
                        // Recognition falling behind (slow internet, free limit): send fewer, longer chunks.
                        val backlog = _state.value.entries.count {
                            it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING
                        }
                        val stretch = when {
                            backlog >= 3 -> 1.5f
                            backlog <= 1 -> 1f
                            else -> segmenter.stretch
                        }
                        if (stretch != segmenter.stretch) diag.log("mic", "backlog $backlog · pieces x$stretch")
                        segmenter.stretch = stretch

                        // Settings changed while listening: Speed and sensitivity apply at once,
                        // a different microphone choice reopens the mic.
                        val now = settings.value
                        val params = segmenterParams(now)
                        if (params != segmenter.params) {
                            segmenter.params = params
                            diag.log("mic", "speed ${now.pace.title} · sensitivity ${params.sensitivity ?: "auto"}")
                        }
                        if (micConfig(now) != config) {
                            config = micConfig(now)
                            silentSources.clear()
                            allSilent = false
                            diag.log("mic", "mic settings changed, reopening")
                            break@reading
                        }
                    }

                    // Convert to 16 kHz and feed whole 30 ms frames to the segmenter.
                    for (v in resampler.process(chunk, filled)) {
                        frame[frameFill++] = v
                        if (frameFill == frame.size) {
                            frameFill = 0
                            val st = segmenter.process(frame, frame.size)
                            if (++meterTick % 2 == 0) {
                                _meter.value = Meter(st.db, st.thresholdDb, st.speaking, st.capturingMs, st.noiseDb, st.voiceDb)
                            }
                        }
                    }

                    // A USB mic was plugged in or removed: reopen on the right device.
                    if (devicesChanged.getAndSet(false) &&
                        AudioCapture.preferredDeviceId(app, config.deviceId) != opened.deviceId
                    ) {
                        diag.log("mic", "input device changed")
                        break@reading
                    }
                }
                recordingCb?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
                recordingCb = null
                opened.release()
                mic = null
            }
        } catch (e: CancellationException) {
            // Normal stop.
        } catch (e: Throwable) {
            diag.log("mic", "error: ${e.javaClass.simpleName}: ${e.message}")
            _state.update { it.copy(error = e.message ?: "Mic error") }
        } finally {
            runCatching { segmenter.flush() }
            recordingCb?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
            stopWatchingDevices()
            mic?.release()
            _meter.value = Meter()
            _state.update { it.copy(running = false, micHint = null) }
        }
    }

    /** Android 10+ tells us when another app (a call, a recorder) has taken the microphone. */
    private fun watchSilencing(am: AudioManager, rec: AudioRecord, silenced: AtomicBoolean): AudioManager.AudioRecordingCallback? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val session = rec.audioSessionId
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                configs.firstOrNull { it.clientAudioSessionId == session }?.let { silenced.set(it.isClientSilenced) }
            }
        }
        am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
        rec.activeRecordingConfiguration?.let { silenced.set(it.isClientSilenced) }
        return cb
    }

    /** A finished piece of speech from the microphone (tests call it directly). */
    internal fun onSegment(seg: Segment, startWall: Long) {
        val norm = AudioUtil.normalize(seg.samples, seg.speechRms, MAX_BOOST_DB)
        val id = ids.incrementAndGet()
        val now = System.currentTimeMillis()

        // If the internet is down for a long time, don't hold unlimited audio in memory.
        while (audio.size >= MAX_BACKLOG) {
            val oldest = audio.keys.minOrNull() ?: break
            audio.remove(oldest)
            speechMs.remove(oldest)
            diag.log("seg", "#$oldest skipped: backlog full")
            updateEntry(oldest) { it.copy(status = EntryStatus.FAILED, error = "Skipped · too far behind") }
        }
        audio[id] = norm.pcm
        speechMs[id] = seg.speechMs
        diag.log("seg", "#$id ${seg.durationMs} ms · speech ${seg.speechMs} ms · gain ${"%+.0f".format(norm.gainDb)} dB")
        _state.update {
            it.copy(
                entries = it.entries + Entry(
                    id, startWall + seg.startOffsetMs, seg.durationMs,
                    timing = LineTiming(spokenEnd = now, audioMs = seg.durationMs),
                ),
                lastBoostDb = norm.gainDb,
            )
        }
        asrQueue.trySend(id)
    }

    // ---------------------------------------------------------------- workers

    /**
     * Recognises speech piece by piece. Pieces that piled up while waiting (Groq's free limit, slow
     * internet) are sent together in one request, so recognition catches up instead of falling
     * further behind.
     */
    private suspend fun asrWorker() {
        var next: Long? = null
        while (true) {
            val first = next ?: asrQueue.receive()
            next = null
            if (audio[first] == null) continue
            if (find(first) == null) {
                audio.remove(first)
                continue
            }
            recognizer.awaitModel()
            val batch = mutableListOf(first)
            var samples = audio[first]?.size ?: 0
            while (true) {
                val id = asrQueue.tryReceive().getOrNull() ?: break
                val pcm = audio[id]
                if (pcm == null || find(id) == null) {
                    audio.remove(id)
                    continue
                }
                // Only later pieces join, and only up to Whisper's 30 s window; the rest waits its turn.
                if (id < batch.last() || samples + pcm.size > MAX_MERGE_SAMPLES) {
                    next = id
                    break
                }
                batch += id
                samples += pcm.size
            }
            transcribeBatch(batch)
        }
    }

    private suspend fun transcribeBatch(batch: List<Long>) {
        val id = batch.first()
        val s = settings.value
        val asrStart = System.currentTimeMillis()
        for (b in batch) {
            updateEntry(b) { it.copy(status = EntryStatus.TRANSCRIBING, error = null, timing = it.timing?.copy(asrStart = asrStart)) }
        }
        try {
            val pcm = joinAudio(batch.mapNotNull { audio[it] })
            val asrLanguage = s.fromLanguage?.code ?: autoLanguage()
            // While the language is still being detected, the previous words (maybe in another
            // language) would push Whisper to write in that language: e.g. Malay speech written in English.
            val prompt = whisperPrompt(s, withPrevious = asrLanguage != null)
            val result = recognizer.transcribe(s.apiKey, pcm, AudioCapture.SAMPLE_RATE, prompt, asrLanguage)
            val asrEnd = System.currentTimeMillis()
            batch.forEach { audio.remove(it) }
            val pieceSpeechMs = batch.sumOf { speechMs.remove(it) ?: 0 }
            // The merged pieces become one line.
            val pieces = batch.mapNotNull { find(it) }
            if (batch.size > 1) batch.drop(1).forEach { removeEntry(it) }
            val spokenEnd = pieces.mapNotNull { it.timing?.spokenEnd }.maxOrNull() ?: asrEnd
            val audioMs = pcm.size * 1000L / AudioCapture.SAMPLE_RATE
            updateEntry(id) { e ->
                e.copy(
                    durationMs = pieces.sumOf { it.durationMs },
                    timing = LineTiming(
                        spokenEnd = spokenEnd, audioMs = audioMs, asrStart = asrStart, asrEnd = asrEnd,
                        asrModel = result.model, uploadBytes = result.bytes, uploadFormat = result.format,
                    ),
                )
            }
            val text = AsrFilter.clean(result.asr, prompt)
            diag.log(
                "asr",
                "#$id ${batch.size} piece(s) $audioMs ms → ${result.model} ${result.format} ${result.bytes / 1024} KB " +
                    "(encode ${result.encodeMs} ms) ${result.ms} ms · ${result.asr.language ?: "?"} · " +
                    "\"${text.ifBlank { "(dropped: ${result.asr.text.trim().take(60)})" }.take(100)}\"",
            )
            if (text.isBlank()) {
                removeEntry(id)
                return
            }
            // A lone "you" / "thank you": dropped when there was hardly any speech (Whisper made it up
            // from noise), shown faded when there was a little, kept as it is when clearly spoken.
            val spoken = pieceSpeechMs
            val lone = AsrFilter.isLoneWeak(text)
            if (lone && spoken < MADE_UP_SPEECH_MS) {
                diag.log("asr", "#$id dropped \"$text\": only $spoken ms of speech")
                removeEntry(id)
                return
            }
            val doubtful = lone && spoken < DOUBTFUL_SPEECH_MS
            lastSpeech = text
            val lang = if (s.fromLanguage == null) {
                (Languages.byName(result.asr.language) ?: Languages.find(asrLanguage))?.also { l ->
                    if (asrLanguage == null) synchronized(detected) {
                        detected.addLast(l.code)
                        while (detected.size > 3) detected.removeFirst()
                    }
                }?.name
            } else {
                null
            }
            updateEntry(id) { it.copy(asr = text, source = text, lang = lang, status = EntryStatus.TRANSLATING, doubtful = doubtful) }
            mtQueue.send(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("asr", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            // Each piece keeps its own audio, so Retry works on any of them.
            for (b in batch) updateEntry(b) { it.copy(status = EntryStatus.FAILED, error = friendly(e)) }
            if (e is GroqException && e.isAuth) _state.update { it.copy(error = friendly(e)) }
        }
    }

    /** Pieces back to back, with a short silence between them so words don't run together. */
    private fun joinAudio(pieces: List<ShortArray>): ShortArray {
        if (pieces.size == 1) return pieces[0]
        val gap = AudioCapture.SAMPLE_RATE * MERGE_GAP_MS / 1000
        val out = ShortArray(pieces.sumOf { it.size } + gap * (pieces.size - 1))
        var pos = 0
        pieces.forEachIndexed { i, p ->
            if (i > 0) pos += gap
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }

    /**
     * Interprets entries in order, like a human interpreter: each request carries the unfinished
     * sentence held back last time, the last few interpreted lines and a running summary of the talk.
     */
    private suspend fun mtWorker() {
        while (true) {
            val id = nextForTranslation()
            if (id == null) {
                flushCarry() // the held-back sentence never got its ending (pause or Stop)
                continue
            }
            translateEntry(id)
        }
    }

    /**
     * The next entry to translate, or null when held-back speech should be translated on its own:
     * the speaker has gone quiet (nothing being recorded or recognised) for a moment, or it has
     * waited too long.
     */
    private suspend fun nextForTranslation(): Long? {
        if (carry.isBlank()) return mtQueue.receive()
        val start = System.currentTimeMillis()
        var quietSince = start
        while (true) {
            mtQueue.tryReceive().getOrNull()?.let { return it }
            val now = System.currentTimeMillis()
            if (moreSpeechComing()) quietSince = now
            if (now - quietSince >= CARRY_QUIET_MS || now - start >= CARRY_MAX_WAIT_MS) return null
            delay(200)
        }
    }

    /** The speaker is in the middle of saying something, or a piece is still being recognised. */
    private fun moreSpeechComing(): Boolean {
        val st = _state.value
        return (st.running && _meter.value.capturingMs > 0) ||
            st.entries.any { it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING }
    }

    private suspend fun translateEntry(id: Long) {
        val entry = find(id) ?: return
        val asr = entry.asr ?: return
        val s = settings.value
        val inOrder = id > lastMtId // retries of older lines are translated on their own
        val carryIn = if (inOrder) carry else ""
        // A line Claude held back (Accurate) joins this one: their words are translated together now.
        val held = if (inOrder && carryIn.isNotBlank()) find(waitingId)?.takeIf { it.status == EntryStatus.WAITING } else null
        if (inOrder) waitingId = 0
        if (held != null) {
            removeEntry(held.id)
            updateEntry(id) {
                it.copy(
                    time = held.time, durationMs = held.durationMs + it.durationMs, lang = it.lang ?: held.lang, source = "$carryIn $asr",
                    timing = it.timing?.copy(costUsd = it.timing.costUsd + (held.timing?.costUsd ?: 0.0)),
                )
            }
        }
        // The line Claude may rewrite now that it hears what came next.
        val previous = if (inOrder) lastTranslated(before = id) else null
        val mtStart = System.currentTimeMillis()
        val before = find(id)
        updateEntry(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
        // Claude's words appear as they are written; the finished reply then replaces them.
        var firstWords = 0L
        val onPartial: (String?, String?) -> Unit = { t1, t2 ->
            if (firstWords == 0L) firstWords = System.currentTimeMillis()
            updateEntry(id) { if (it.status == EntryStatus.TRANSLATING) it.copy(text = t1 ?: it.text, text2 = t2 ?: it.text2) else it }
        }
        try {
            val r = translator.translate(
                s.apiKey,
                s.modelList(),
                Translator.Request(
                    setting = s.topic,
                    summary = summary,
                    previous = recentTurns(before = id, count = if (s.targets.size > 1) 2 else 3),
                    carry = carryIn,
                    speech = asr,
                    from = s.fromLanguage?.name ?: entry.lang.orEmpty(),
                    fromChosen = s.fromLanguage != null,
                    targets = s.targets.map { it.name },
                    finish = !inOrder,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = id, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
                onPartial,
            )
            val mtEnd = System.currentTimeMillis()
            postAiNotice()
            if (inOrder) {
                lastMtId = id
                carry = r.carry
                if (r.waiting) {
                    waitingId = id
                } else if (r.carry.isNotBlank()) {
                    // If the whole chunk was held back, a late flush belongs to the line before it.
                    carryEntryId = if (r.isEmpty) {
                        if (carryIn.isNotBlank() && find(carryEntryId) != null) carryEntryId else lastDoneId(before = id)
                    } else {
                        id
                    }
                }
            }
            lastSpeech = "${r.source} ${r.carry}".trim().ifBlank { lastSpeech }
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            val outcome = when {
                r.waiting -> "waiting"
                r.isEmpty && r.revisesPrevious -> "joined previous"
                r.isEmpty -> "empty"
                else -> "done"
            }
            diag.log(
                "mt",
                "#$id $model ${mtEnd - mtStart} ms" + (if (firstWords > 0) " (first words ${firstWords - mtStart} ms)" else "") +
                    " · in ${r.usage?.inputTokens ?: 0} cache ${r.usage?.cacheReadTokens ?: 0}" +
                    "/${r.usage?.cacheWriteTokens ?: 0} out ${r.usage?.outputTokens ?: 0} · \$${"%.4f".format(cost)} · $outcome" +
                    (if (r.revisesPrevious) " · revised previous" else "") +
                    (if (r.carry.isNotBlank()) " · carry \"${r.carry.take(60)}\"" else ""),
            )
            if (previous != null && r.revisesPrevious) {
                updateEntry(previous.id) {
                    val text = r.revised ?: it.text
                    val text2 = r.revised2 ?: it.text2
                    val joined = r.isEmpty && !r.waiting
                    it.copy(
                        text = text,
                        text2 = text2,
                        // Everything went into the previous line: its original text grows too.
                        source = if (joined) join(it.source, r.source.ifBlank { asr }) else it.source,
                        // Words added to the end of a sentence just appear; a real correction is highlighted.
                        edits = if (extends(it.text, text) && extends(it.text2, text2)) it.edits else it.edits + 1,
                        // This piece added no line of its own: its request is counted on the line it went into.
                        timing = if (joined) it.timing?.copy(costUsd = it.timing.costUsd + cost) else it.timing,
                    )
                }
            }
            if (r.waiting) {
                updateEntry(id) {
                    it.copy(
                        status = EntryStatus.WAITING, text = null, text2 = null,
                        timing = it.timing?.copy(costUsd = it.timing.costUsd + cost),
                    )
                }
            } else if (r.isEmpty) {
                removeEntry(id) // noise, merged into the previous line, or held back to finish the sentence next time
            } else {
                updateEntry(id) {
                    it.copy(
                        source = r.source.ifBlank { asr }, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                        timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                            t.copy(
                                mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost,
                                mtFirst = firstWords.takeIf { f -> f > 0 },
                            )
                        },
                    )
                }
                afterLineDone(s)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("mt", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            // Words streamed before the failure go away again.
            updateEntry(id) { it.copy(text = before?.text, text2 = before?.text2) }
            if (inOrder) {
                // Keep the held-back words with this line, so Retry translates them together.
                lastMtId = id
                carry = ""
                if (carryIn.isNotBlank()) updateEntry(id) { it.copy(asr = "$carryIn $asr", source = "$carryIn $asr") }
            }
            updateEntry(id) { it.copy(status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}") }
            if (e is GroqException && e.isAuth) _state.update { it.copy(error = friendly(e)) }
        }
    }

    /** Translates a held-back sentence that never got its ending, and adds it to its line. */
    private suspend fun flushCarry() {
        val text = carry
        if (text.isBlank()) return
        carry = ""
        val s = settings.value
        val held = find(waitingId)?.takeIf { it.status == EntryStatus.WAITING }
        waitingId = 0
        val line = if (held != null) null else find(carryEntryId)?.takeIf { it.status == EntryStatus.DONE }
        val mtStart = System.currentTimeMillis()
        try {
            val r = translator.translate(
                s.apiKey,
                s.modelList(),
                Translator.Request(
                    setting = s.topic,
                    summary = summary,
                    previous = recentTurns(before = Long.MAX_VALUE, count = 2),
                    carry = "",
                    speech = text,
                    from = s.fromLanguage?.name ?: line?.lang.orEmpty(),
                    fromChosen = s.fromLanguage != null,
                    targets = s.targets.map { it.name },
                    finish = true,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = Long.MAX_VALUE, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
            )
            val mtEnd = System.currentTimeMillis()
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            diag.log("mt", "flush $model ${mtEnd - mtStart} ms · \$${"%.4f".format(cost)} · \"${text.take(60)}\"")
            postAiNotice()
            if (held != null) {
                // The speaker stopped before finishing the thought: translate what was said.
                if (r.isEmpty) {
                    removeEntry(held.id)
                } else {
                    updateEntry(held.id) {
                        it.copy(
                            source = r.source.ifBlank { text }, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                            timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                                t.copy(mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost)
                            },
                        )
                    }
                    afterLineDone(s)
                }
                return
            }
            if (r.isEmpty) return
            if (line != null) {
                updateEntry(line.id) {
                    it.copy(
                        source = join(it.source, r.source), text = join(it.text, r.text), text2 = join(it.text2, r.text2),
                        timing = it.timing?.copy(costUsd = it.timing.costUsd + cost),
                    )
                }
            } else {
                val added = Entry(
                    ids.incrementAndGet(), System.currentTimeMillis(), 0, asr = text,
                    source = r.source, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                    timing = LineTiming(spokenEnd = 0, mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = cost),
                )
                _state.update { it.copy(entries = it.entries + added) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("mt", "flush failed: ${e.javaClass.simpleName}: ${e.message}")
            // Keep the words visible even if the translation failed.
            if (held != null) {
                updateEntry(held.id) {
                    it.copy(asr = text, source = text, status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}")
                }
            } else if (line != null) {
                updateEntry(line.id) { it.copy(source = join(it.source, text)) }
            }
        }
    }

    /**
     * Keeps the notes the translator reads. Groq sees only the last few lines, so its running
     * summary is refreshed every few lines. Claude reads the talk so far, so notes are only needed
     * for the lines that no longer fit in what it is sent.
     */
    private fun afterLineDone(s: AppSettings) {
        val claudeOn = s.claudeKey.isNotBlank() && translator.claudeProblem == null
        if (claudeOn) summarizeDropped(s) else maybeUpdateSummary(s)
    }

    private fun maybeUpdateSummary(s: AppSettings) {
        if (++doneSinceSummary < SUMMARY_EVERY || summaryJob?.isActive == true) return
        doneSinceSummary = 0
        val recent = recentTurns(before = Long.MAX_VALUE, count = 6)
        val current = summary
        summaryJob = scope.launch {
            translator.summarize(s.apiKey, Defaults.SUMMARY_MODELS, s.topic, current, recent)?.let {
                summary = it
                diag.log("notes", "updated (${it.length} chars)")
            }
        }
    }

    private fun summarizeDropped(s: AppSettings) {
        if (summaryJob?.isActive == true) return
        val history = recentTurns(before = Long.MAX_VALUE, count = Int.MAX_VALUE)
        // The next request sends Claude the talk minus its newest line, from this line on.
        val start = ClaudeInterpreter.windowStart(history.size - 1).coerceAtMost(history.size)
        val from = summarizedUpTo.coerceAtMost(start)
        if (start <= from) return
        val dropped = history.subList(from, start)
        val choice = claudeChoice(s)
        summaryJob = scope.launch {
            var notes = summary
            for (part in dropped.chunked(SUMMARY_CHUNK)) {
                notes = translator.summarize(s.apiKey, Defaults.SUMMARY_MODELS, s.topic, notes, part, choice) ?: return@launch
            }
            summary = notes
            summarizedUpTo = start
            diag.log("notes", "cover the first $start lines (${notes.length} chars)")
        }
    }

    private fun claudeMode(s: AppSettings): ClaudeInterpreter.Mode = when (s.pace) {
        Pace.FAST -> ClaudeInterpreter.Mode.FAST
        Pace.BALANCED -> ClaudeInterpreter.Mode.BALANCED
        Pace.ACCURATE -> ClaudeInterpreter.Mode.ACCURATE
    }

    /** True if [new] only adds words to the end of [old] (the sentence went on) rather than changing it. */
    private fun extends(old: String?, new: String?): Boolean {
        if (old == new) return true
        if (old.isNullOrBlank()) return true
        if (new == null) return false
        val stem = old.trim().trimEnd('.', '…', ',', ';', ':', '!', '?', '-', '—', '،', '؟', '۔', ' ')
        return new.trim().startsWith(stem)
    }

    private fun claudeChoice(s: AppSettings): Translator.ClaudeChoice? =
        s.claudeKey.takeIf { it.isNotBlank() }?.let { Translator.ClaudeChoice(it, s.claudeModel.resolve(s.pace).id) }

    private fun postAiNotice() {
        val problem = translator.claudeProblem
        if (_state.value.aiNotice != problem) {
            diag.log("claude", problem ?: "back")
            _state.update { it.copy(aiNotice = problem) }
        }
    }

    private fun recentTurns(before: Long, count: Int): List<Translator.Turn> =
        _state.value.entries
            .filter { it.id < before && it.status == EntryStatus.DONE && it.hasTranslation }
            .takeLast(count)
            .map { Translator.Turn(it.source.orEmpty(), it.text, it.text2) }

    private fun lastTranslated(before: Long): Entry? =
        _state.value.entries.lastOrNull { it.id < before && it.status == EntryStatus.DONE && it.hasTranslation }

    /**
     * With "Detect language", Whisper guesses the language of every chunk, and on a short chunk it
     * sometimes guesses wrong. Once two guesses in a row agree, that language is used, and every few
     * chunks Whisper guesses again so a change of language is still noticed.
     */
    private fun autoLanguage(): String? = synchronized(detected) {
        val last = detected.takeLast(2)
        val locked = last.size == 2 && last[0] == last[1]
        if (!locked || ++sinceCheck >= RECHECK_EVERY) {
            sinceCheck = 0
            null
        } else {
            last[1]
        }
    }

    private fun lastDoneId(before: Long): Long =
        _state.value.entries.lastOrNull { it.id < before && it.status == EntryStatus.DONE }?.id ?: 0L

    private fun join(a: String?, b: String?): String? =
        listOfNotNull(a?.takeIf { it.isNotBlank() }, b?.takeIf { it.isNotBlank() }).joinToString(" ").ifBlank { null }

    /** Vocabulary hint + the tail of what was just said, so Whisper keeps names and spelling consistent. */
    private fun whisperPrompt(s: AppSettings, withPrevious: Boolean = true): String {
        // Whisper reads at most ~224 tokens of prompt: the latest words matter most, so they go last
        // and the vocabulary hint is trimmed to fit around them.
        val tail = if (withPrevious) lastSpeech.takeLast(250).trim() else ""
        val hint = s.asrHint.trim().take(560 - tail.length)
        return "$hint $tail".trim()
    }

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
    }

    // ---------------------------------------------------------------- helpers

    private fun find(id: Long): Entry? = _state.value.entries.firstOrNull { it.id == id }

    private fun updateEntry(id: Long, transform: (Entry) -> Entry) = _state.update { st ->
        st.copy(entries = st.entries.map { if (it.id == id) transform(it) else it })
    }

    private fun removeEntry(id: Long) = _state.update { st -> st.copy(entries = st.entries.filterNot { it.id == id }) }

    private fun friendly(e: Throwable): String = when {
        e is GroqException && e.isAuth -> "Groq key rejected"
        e is GroqException && e.isRateLimit -> "Groq limit reached"
        e is GroqException -> "Groq: ${e.message}"
        e is UnknownHostException -> "No internet"
        e is SocketTimeoutException -> "Timed out"
        e is IOException && e.message.isNullOrBlank() -> "Connection problem"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        private const val MAX_BACKLOG = 40
        /** Pieces sent together in one recognition request: at most 28 s of audio. */
        private const val MAX_MERGE_SAMPLES = AudioCapture.SAMPLE_RATE * 28
        private const val MERGE_GAP_MS = 300
        /** A lone "you" / "thank you" over less speech than this is taken as made up by Whisper and dropped… */
        private const val MADE_UP_SPEECH_MS = 600
        /** …and over less than this it is shown faded. */
        private const val DOUBTFUL_SPEECH_MS = 1_200
        /** Held-back speech is translated on its own once the speaker has been quiet this long… */
        private const val CARRY_QUIET_MS = 3_000L
        /** …or once it has waited this long in any case. */
        private const val CARRY_MAX_WAIT_MS = 45_000L
        /** Without Claude, refresh the running summary of the talk after this many translated lines. */
        private const val SUMMARY_EVERY = 4
        /** With Claude, lines that leave its window are summarised this many at a time. */
        private const val SUMMARY_CHUNK = 20
        /** With "Detect language", Whisper re-checks the language every this many chunks. */
        private const val RECHECK_EVERY = 4
        /** Soft voices are boosted up to this much; the limiter stops loud ones clipping. */
        private const val MAX_BOOST_DB = 40f
        private const val CLIP_LEVEL = 32_000
        /** A mode that gives nothing but zeros for this long from the start is treated as not working. */
        private const val SILENT_SWITCH_MS = 4_000
        /** Hints are re-evaluated (and settings re-read) every ~3 s. */
        private const val HINT_WINDOW_CHUNKS = 100
        /** A transcript last changed within this time is shown again when the app reopens. */
        private const val RESTORE_WITHIN_MS = 60 * 60 * 1000L
        private const val AUTOSAVE_MS = 1_500L

        private const val NO_SOUND_HINT = "No sound from the mic"
        private const val SILENCED_HINT = "Mic in use by another app"
        private const val TOO_LOUD_HINT = "Too loud · move the phone back"
    }
}

package com.jum3a.livetranslate.session

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.jum3a.livetranslate.ai.AsrFilter
import com.jum3a.livetranslate.ai.AsrResult
import com.jum3a.livetranslate.ai.ClaudeInterpreter
import com.jum3a.livetranslate.ai.GroqClient
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.ai.Translator
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.AudioUtil
import com.jum3a.livetranslate.audio.MicConfig
import com.jum3a.livetranslate.audio.OpenedMic
import com.jum3a.livetranslate.audio.Resampler
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.audio.Segmenter
import com.jum3a.livetranslate.audio.SegmenterParams
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Defaults
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.MicSource
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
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
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** WAITING: Claude (Accurate) is holding the line until the rest of the thought arrives. */
enum class EntryStatus { QUEUED, TRANSCRIBING, TRANSLATING, WAITING, DONE, FAILED }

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
) {
    val hasTranslation: Boolean get() = !text.isNullOrBlank() || !text2.isNullOrBlank()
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
)

/**
 * The live pipeline:
 *   microphone → (resample to 16 kHz) → [Segmenter] → utterance WAV → Whisper (speech text) → Claude / Groq (translation) → screen.
 * Speech recognition and translation run as two queues so the next utterance can be
 * transcribed while the previous one is being translated.
 */
class Engine(
    private val app: Context,
    private val settings: SettingsStore,
    private val groq: GroqClient,
    claude: com.jum3a.livetranslate.ai.ClaudeBackend? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _meter = MutableStateFlow(Meter())
    val meter: StateFlow<Meter> = _meter.asStateFlow()

    private val translator = Translator(groq, claude)
    /** Each piece's audio (16 kHz PCM) until it has been recognised. */
    private val audio = ConcurrentHashMap<Long, ShortArray>()
    private val asrQueue = Channel<Long>(Channel.UNLIMITED)
    private val mtQueue = Channel<Long>(Channel.UNLIMITED)
    private val ids = AtomicLong(0)
    private var captureJob: Job? = null

    // Speech models that hit their free limit cool down; retired ones are skipped for the session.
    private val asrCoolUntil = ConcurrentHashMap<String, Long>()
    private val asrDead: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile private var lastSpeech = ""
    /** Recent languages Whisper detected on its own (codes), newest last. */
    private val detected = ArrayDeque<String>()
    /** Chunks recognised since the language was last checked. */
    private var sinceCheck = 0
    @Volatile private var transcriptFile: File? = null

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
    private var summaryJob: Job? = null

    init {
        scope.launch { asrWorker() }
        scope.launch { mtWorker() }
    }

    val isRunning: Boolean get() = captureJob?.isActive == true

    fun start(): Boolean {
        if (isRunning) return true
        val s = settings.value
        if (s.apiKey.isBlank()) {
            _state.update { it.copy(error = "Add your free Groq API key in Settings first.") }
            return false
        }
        _state.update { it.copy(running = true, error = null, notice = null, micHint = null, micInfo = "Starting microphone…") }
        captureJob = scope.launch(Dispatchers.IO) { capture(s) }
        return true
    }

    fun stop() {
        captureJob?.cancel()
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    fun clear() {
        audio.clear()
        lastSpeech = ""
        synchronized(detected) { detected.clear() }
        carry = ""
        waitingId = 0
        summaryJob?.cancel()
        summary = ""
        doneSinceSummary = 0
        transcriptFile = null
        _state.update { it.copy(entries = emptyList(), notice = null) }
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

    fun exportText(): String = buildString {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US)
        appendLine("Jum3a Translate — ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}")
        appendLine()
        for (e in _state.value.entries) {
            if (e.source == null && !e.hasTranslation) continue
            appendLine("[${time.format(Date(e.time))}]")
            e.text?.let { appendLine(it) }
            e.text2?.let { appendLine(it) }
            e.source?.let { appendLine("(${e.lang ?: "Original"}) $it") }
            appendLine()
        }
    }

    // ---------------------------------------------------------------- capture

    private suspend fun capture(s: AppSettings) {
        val startWall = System.currentTimeMillis()
        val segmenter = Segmenter(
            AudioCapture.SAMPLE_RATE,
            SegmenterParams(
                sensitivity = if (s.autoSensitivity) null else s.sensitivity,
                minSegMs = s.pace.minSegMs,
                maxSegMs = s.pace.maxSegMs,
                pauseStartMs = s.pace.pauseStartMs,
                pauseEndMs = s.pace.pauseEndMs,
            ),
        ) { seg -> onSegment(seg, startWall) }
        val config = MicConfig(s.micSource, s.testedSource, s.inputDeviceId, s.phoneProcessing)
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
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    error("The microphone is busy. Close other apps that may be recording and try again.")
                }
                silenced.set(false)
                recordingCb = watchSilencing(am, rec, silenced)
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
                        if (n < 0) error("Microphone stopped working (code $n).")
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
                        _state.update { it.copy(micHint = if (allSilent) NO_SOUND_HINT else "No sound from ${opened.source.short}, trying another mode…") }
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
                        if (_state.value.micHint != hint) _state.update { it.copy(micHint = hint) }
                        // Recognition falling behind (slow internet, free limit): send fewer, longer chunks.
                        val backlog = _state.value.entries.count {
                            it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING
                        }
                        segmenter.stretch = when {
                            backlog >= 3 -> 1.5f
                            backlog <= 1 -> 1f
                            else -> segmenter.stretch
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
            _state.update { it.copy(error = e.message ?: "Microphone error") }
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

    private fun onSegment(seg: Segment, startWall: Long) {
        val norm = AudioUtil.normalize(seg.samples, seg.speechRms, MAX_BOOST_DB)
        val id = ids.incrementAndGet()

        // If the internet is down for a long time, don't hold unlimited audio in memory.
        while (audio.size >= MAX_BACKLOG) {
            val oldest = audio.keys.minOrNull() ?: break
            audio.remove(oldest)
            updateEntry(oldest) { it.copy(status = EntryStatus.FAILED, error = "Skipped: fell too far behind (check your internet)") }
        }
        audio[id] = norm.pcm
        _state.update {
            it.copy(
                entries = it.entries + Entry(id, startWall + seg.startOffsetMs, seg.durationMs),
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
            awaitAsrModel()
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

    /** Waits (showing why) while every speech-recognition model is at Groq's free limit. */
    private suspend fun awaitAsrModel() {
        while (true) {
            val now = System.currentTimeMillis()
            val live = Defaults.ASR_MODELS.filter { it !in asrDead }
            if (live.isEmpty() || live.any { (asrCoolUntil[it] ?: 0L) <= now }) return
            val waitMs = (live.minOf { asrCoolUntil[it] ?: now } - now).coerceIn(1_000L, 60_000L)
            _state.update { it.copy(notice = "Groq free limit reached — waiting ${(waitMs + 999) / 1000}s…") }
            delay(waitMs)
        }
    }

    private suspend fun transcribeBatch(batch: List<Long>) {
        val id = batch.first()
        val s = settings.value
        for (b in batch) updateEntry(b) { it.copy(status = EntryStatus.TRANSCRIBING, error = null) }
        try {
            val pcm = joinAudio(batch.mapNotNull { audio[it] })
            val wav = AudioUtil.wav(pcm, AudioCapture.SAMPLE_RATE)
            val prompt = whisperPrompt(s)
            val asrLanguage = s.fromLanguage?.code ?: autoLanguage()
            val result = transcribe(s, wav, prompt, asrLanguage)
            batch.forEach { audio.remove(it) }
            // The merged pieces become one line.
            if (batch.size > 1) {
                val rest = batch.drop(1).mapNotNull { find(it) }
                batch.drop(1).forEach { removeEntry(it) }
                updateEntry(id) { e -> e.copy(durationMs = e.durationMs + rest.sumOf { it.durationMs }) }
            }
            val text = AsrFilter.clean(result, prompt)
            if (text.isBlank()) {
                removeEntry(id)
                return
            }
            lastSpeech = text
            val lang = if (s.fromLanguage == null) {
                (Languages.byName(result.language) ?: Languages.find(asrLanguage))?.also { l ->
                    if (asrLanguage == null) synchronized(detected) {
                        detected.addLast(l.code)
                        while (detected.size > 3) detected.removeFirst()
                    }
                }?.name
            } else {
                null
            }
            updateEntry(id) { it.copy(asr = text, source = text, lang = lang, status = EntryStatus.TRANSLATING) }
            mtQueue.send(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
                it.copy(time = held.time, durationMs = held.durationMs + it.durationMs, lang = it.lang ?: held.lang, source = "$carryIn $asr")
            }
        }
        // The line Claude may rewrite now that it hears what came next.
        val previous = if (inOrder) lastTranslated(before = id) else null
        updateEntry(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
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
                    targets = s.targets.map { it.name },
                    finish = !inOrder,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = id, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
            )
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
            if (previous != null && r.revisesPrevious) {
                updateEntry(previous.id) {
                    val text = r.revised ?: it.text
                    val text2 = r.revised2 ?: it.text2
                    it.copy(
                        text = text,
                        text2 = text2,
                        // Everything went into the previous line: its original text grows too.
                        source = if (r.isEmpty && !r.waiting) join(it.source, r.source.ifBlank { asr }) else it.source,
                        // Words added to the end of a sentence just appear; a real correction is highlighted.
                        edits = if (extends(it.text, text) && extends(it.text2, text2)) it.edits else it.edits + 1,
                    )
                }
            }
            if (r.waiting) {
                updateEntry(id) { it.copy(status = EntryStatus.WAITING) }
            } else if (r.isEmpty) {
                removeEntry(id) // noise, merged into the previous line, or held back to finish the sentence next time
            } else {
                updateEntry(id) {
                    it.copy(source = r.source.ifBlank { asr }, text = r.text, text2 = r.text2, status = EntryStatus.DONE)
                }
                find(id)?.let { saveToTranscript(it) }
                maybeUpdateSummary(s)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
                    targets = s.targets.map { it.name },
                    finish = true,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = Long.MAX_VALUE, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
            )
            postAiNotice()
            if (held != null) {
                // The speaker stopped before finishing the thought: translate what was said.
                if (r.isEmpty) {
                    removeEntry(held.id)
                } else {
                    updateEntry(held.id) {
                        it.copy(source = r.source.ifBlank { text }, text = r.text, text2 = r.text2, status = EntryStatus.DONE)
                    }
                    find(held.id)?.let { saveToTranscript(it) }
                    maybeUpdateSummary(s)
                }
                return
            }
            if (r.isEmpty) return
            if (line != null) {
                updateEntry(line.id) {
                    it.copy(source = join(it.source, r.source), text = join(it.text, r.text), text2 = join(it.text2, r.text2))
                }
            } else {
                val added = Entry(
                    ids.incrementAndGet(), System.currentTimeMillis(), 0, asr = text,
                    source = r.source, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                )
                _state.update { it.copy(entries = it.entries + added) }
            }
            saveToTranscript(Entry(0, System.currentTimeMillis(), 0, source = r.source, text = r.text, text2 = r.text2, lang = line?.lang))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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

    /** Every few lines, refresh the running summary in the background (topic, points, names, terms). */
    private fun maybeUpdateSummary(s: AppSettings) {
        if (++doneSinceSummary < SUMMARY_EVERY || summaryJob?.isActive == true) return
        doneSinceSummary = 0
        val recent = recentTurns(before = Long.MAX_VALUE, count = 6)
        val current = summary
        summaryJob = scope.launch {
            translator.summarize(s.apiKey, Defaults.SUMMARY_MODELS, s.topic, current, recent)?.let { summary = it }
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
        s.claudeKey.takeIf { it.isNotBlank() }?.let { Translator.ClaudeChoice(it, s.claudeModel.id) }

    private fun postAiNotice() {
        val problem = translator.claudeProblem
        if (_state.value.aiNotice != problem) _state.update { it.copy(aiNotice = problem) }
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

    /**
     * Speech recognition with automatic fallback: if the main Whisper model hits its free limit,
     * the backup model (separate quota) is used until the main one is available again.
     */
    private suspend fun transcribe(s: AppSettings, wav: ByteArray, prompt: String, language: String?): AsrResult {
        var failures = 0
        var limitWaits = 0
        var lastError: Exception? = null
        while (true) {
            val now = System.currentTimeMillis()
            val live = Defaults.ASR_MODELS.filter { it !in asrDead }
            if (live.isEmpty()) throw lastError ?: IOException("Speech recognition isn't available on Groq right now.")
            val model = live.firstOrNull { (asrCoolUntil[it] ?: 0L) <= now }
            if (model == null) {
                // Every model is at its free limit: wait for the first one to come back.
                if (++limitWaits > 3) throw lastError ?: IOException("Groq's free limit was reached.")
                val waitMs = (live.minOf { asrCoolUntil[it] ?: now } - now).coerceIn(1_000L, 60_000L)
                _state.update { it.copy(notice = "Groq free limit reached — waiting ${(waitMs + 999) / 1000}s…") }
                delay(waitMs)
                continue
            }
            try {
                val result = groq.transcribe(s.apiKey, wav, model, language, prompt)
                if (_state.value.notice != null) _state.update { it.copy(notice = null) }
                return result
            } catch (e: GroqException) {
                lastError = e
                when {
                    e.isAuth -> throw e
                    e.isRateLimit -> {
                        val coolSec = (e.retryAfterSec ?: 20.0).coerceIn(2.0, 300.0)
                        asrCoolUntil[model] = System.currentTimeMillis() + (coolSec * 1000).toLong()
                    }
                    e.isModelUnavailable -> asrDead += model
                    e.httpCode in 400..499 -> throw e
                    else -> {
                        if (++failures >= 4) throw e
                        delay(1500L * failures)
                    }
                }
            } catch (e: IOException) {
                lastError = e
                if (++failures >= 4) throw e
                _state.update { it.copy(notice = "Connection problem — retrying…") }
                delay(2000L * failures)
            }
        }
    }

    /** Vocabulary hint + the tail of what was just said, so Whisper keeps names and spelling consistent. */
    private fun whisperPrompt(s: AppSettings): String {
        // Whisper reads at most ~224 tokens of prompt: the latest words matter most, so they go last
        // and the vocabulary hint is trimmed to fit around them.
        val tail = lastSpeech.takeLast(250).trim()
        val hint = s.asrHint.trim().take(560 - tail.length)
        return "$hint $tail".trim()
    }

    private suspend fun saveToTranscript(e: Entry) = withContext(Dispatchers.IO) {
        runCatching {
            val file = transcriptFile ?: File(app.filesDir, "transcripts").let { dir ->
                dir.mkdirs()
                File(dir, SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date(e.time)) + ".txt")
            }.also { transcriptFile = it }
            val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(e.time))
            val lines = listOfNotNull(e.text, e.text2, e.source?.let { "(${e.lang ?: "Original"}) $it" }).joinToString("\n")
            file.appendText("[$t]\n$lines\n\n")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun find(id: Long): Entry? = _state.value.entries.firstOrNull { it.id == id }

    private fun updateEntry(id: Long, transform: (Entry) -> Entry) = _state.update { st ->
        st.copy(entries = st.entries.map { if (it.id == id) transform(it) else it })
    }

    private fun removeEntry(id: Long) = _state.update { st -> st.copy(entries = st.entries.filterNot { it.id == id }) }

    private fun friendly(e: Throwable): String = when {
        e is GroqException && e.isAuth -> "Your Groq API key was rejected. Check it in Settings."
        e is GroqException && e.isRateLimit -> "Groq's free limit was reached. Wait a minute and tap Retry."
        e is GroqException -> "Groq error: ${e.message}"
        e is UnknownHostException -> "No internet connection."
        e is SocketTimeoutException -> "The connection timed out."
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        private const val MAX_BACKLOG = 40
        /** Pieces sent together in one recognition request: at most 28 s of audio. */
        private const val MAX_MERGE_SAMPLES = AudioCapture.SAMPLE_RATE * 28
        private const val MERGE_GAP_MS = 300
        /** Held-back speech is translated on its own once the speaker has been quiet this long… */
        private const val CARRY_QUIET_MS = 3_000L
        /** …or once it has waited this long in any case. */
        private const val CARRY_MAX_WAIT_MS = 45_000L
        /** Refresh the running summary of the talk after this many translated lines. */
        private const val SUMMARY_EVERY = 4
        /** With "Detect language", Whisper re-checks the language every this many chunks. */
        private const val RECHECK_EVERY = 4
        /** Soft voices are boosted up to this much; the limiter stops loud ones clipping. */
        private const val MAX_BOOST_DB = 40f
        private const val CLIP_LEVEL = 32_000
        /** A mode that gives nothing but zeros for this long from the start is treated as not working. */
        private const val SILENT_SWITCH_MS = 4_000
        /** Hints are re-evaluated every ~3 s. */
        private const val HINT_WINDOW_CHUNKS = 100

        private const val NO_SOUND_HINT =
            "The microphone gives no sound. Check that microphone access is on " +
                "(quick settings → Microphone access) and that no call or recorder app is using it."
        private const val SILENCED_HINT =
            "Another app (a call or recorder) is using the microphone. Translation continues when it stops."
        private const val TOO_LOUD_HINT =
            "Too loud: the sound is distorting. Move the phone a little further from the loudspeaker."
    }
}

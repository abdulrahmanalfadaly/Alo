package com.jum3a.livetranslate.session

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.AudioUtil
import com.jum3a.livetranslate.audio.MicConfig
import com.jum3a.livetranslate.audio.OpenedMic
import com.jum3a.livetranslate.audio.Resampler
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.audio.Segmenter
import com.jum3a.livetranslate.audio.SegmenterParams
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.MicSource
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Listening, part 1: the microphone. Opens the best mic mode (and switches when one gives only
 * silence), converts to 16 kHz, and cuts the sound into pieces of speech at natural pauses
 * ([Segmenter]). Each piece goes to [onPiece], and the sound itself to [onFrame] as it comes; the
 * level meter and mic hints go to the screen.
 */
internal class Microphone(
    private val app: Context,
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val onPiece: (Segment, Long) -> Unit,
    /** Every 30 ms of 16 kHz sound as it is recorded (for live listening). */
    private val onFrame: (ShortArray, Int) -> Unit = { _, _ -> },
    /**
     * Conversation: the phone is speaking and can't tell its own voice from a person's, so what the
     * mic hears now is not passed on (live listening gets silence, no piece is cut).
     */
    private val muted: () -> Boolean = { false },
) {
    /** The level of the last 30 ms the mic heard, in dB, even while [muted] (for the echo check). */
    @Volatile var levelDb: Float = -90f
        private set

    private val _meter = MutableStateFlow(Meter())
    val meter: StateFlow<Meter> = _meter.asStateFlow()

    /** The speaker is in the middle of saying something. */
    val hearing: Boolean get() = _meter.value.capturingMs > 0

    private fun segmenterParams(s: AppSettings) = if (s.conversation) {
        // Conversation: a turn can be one word ("ok"), and it ends when the person stops for a moment.
        SegmenterParams(
            sensitivity = if (s.autoSensitivity) null else s.sensitivity,
            minSegMs = 400,
            maxSegMs = 20_000,
            pauseStartMs = 750,
            pauseEndMs = 450,
        )
    } else SegmenterParams(
        sensitivity = if (s.autoSensitivity) null else s.sensitivity,
        minSegMs = s.pace.minSegMs,
        maxSegMs = s.pace.maxSegMs,
        pauseStartMs = s.pace.pauseStartMs,
        pauseEndMs = s.pace.pauseEndMs,
    )

    /** Conversation uses call mode: close voices, the phone's own clean-up, and its echo canceller. */
    private fun micConfig(s: AppSettings) = if (s.conversation) {
        MicConfig(MicSource.CALL, null, s.inputDeviceId, phoneProcessing = true)
    } else {
        MicConfig(s.micSource, s.testedSource, s.inputDeviceId, s.phoneProcessing)
    }

    suspend fun run(startWall: Long) {
        val segmenter = Segmenter(AudioCapture.SAMPLE_RATE, segmenterParams(settings.value)) { seg -> onPiece(seg, startWall) }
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
            val silence = ShortArray(segmenter.frameSize)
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
                    board.set { it.copy(micHint = NO_SOUND_HINT) }
                    continue
                }
                mic = opened
                val rec = opened.record
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("Mic busy")
                silenced.set(false)
                recordingCb = watchSilencing(am, rec, silenced)
                diag.log("mic", "open ${opened.description} · ${opened.sampleRate} Hz · ${opened.source}")
                board.set { it.copy(micInfo = opened.description) }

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
                        board.set { it.copy(micHint = if (allSilent) NO_SOUND_HINT else "No sound · trying another mic mode") }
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
                        if (board.value.micHint != hint) {
                            if (hint != null) diag.log("mic", "hint: $hint")
                            board.set { it.copy(micHint = hint) }
                        }
                        // Recognition falling behind (slow internet, free limit): send fewer, longer chunks.
                        val backlog = board.value.entries.count {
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
                            levelDb = AudioUtil.rmsDb(frame, frame.size)
                            if (muted()) {
                                silence.fill(0)
                                onFrame(silence, silence.size)
                                continue
                            }
                            onFrame(frame, frame.size)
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
            board.set { it.copy(error = e.message ?: "Mic error") }
        } finally {
            runCatching { segmenter.flush() }
            recordingCb?.let { runCatching { am.unregisterAudioRecordingCallback(it) } }
            stopWatchingDevices()
            mic?.release()
            _meter.value = Meter()
            board.set { it.copy(running = false, micHint = null) }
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

    private companion object {
        const val CLIP_LEVEL = 32_000
        /** A mode that gives nothing but zeros for this long from the start is treated as not working. */
        const val SILENT_SWITCH_MS = 4_000
        /** Hints are re-evaluated (and settings re-read) every ~3 s. */
        const val HINT_WINDOW_CHUNKS = 100

        const val NO_SOUND_HINT = "No sound from the mic"
        const val SILENCED_HINT = "Mic in use by another app"
        const val TOO_LOUD_HINT = "Too loud · move the phone back"
    }
}

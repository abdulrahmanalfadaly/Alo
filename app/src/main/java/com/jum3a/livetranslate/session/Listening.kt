package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.AsrFilter
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.AudioUtil
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap

/**
 * Listening, part 2: pieces of speech from the [Microphone] become text, with Whisper on Groq
 * ([Recognizer]). Each piece is a line on the screen from the moment it is heard; once its text is
 * known, the line goes to [onHeard] (translating). Pieces that pile up are sent together.
 */
internal class Listening(
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val recognizer: Recognizer,
    private val onHeard: suspend (Long) -> Unit,
) {
    /** Each piece's audio (16 kHz PCM) until it has been recognised. */
    private val audio = ConcurrentHashMap<Long, ShortArray>()
    /** How much of each piece was speech (ms), to judge a lone "you" or "thank you" from Whisper. */
    private val speechMs = ConcurrentHashMap<Long, Int>()
    private val asrQueue = Channel<Long>(Channel.UNLIMITED)

    /** The latest words said (repaired by the translator when it can), given to Whisper as context. */
    @Volatile var lastSpeech = ""
    /** Recent languages Whisper detected on its own (codes), newest last. */
    private val detected = ArrayDeque<String>()
    /** Chunks recognised since the language was last checked. */
    private var sinceCheck = 0

    /** Recognises a failed piece again, if its audio is still kept; false if it isn't. */
    fun retry(id: Long): Boolean {
        if (!audio.containsKey(id)) return false
        asrQueue.trySend(id)
        return true
    }

    fun clear() {
        audio.clear()
        speechMs.clear()
        lastSpeech = ""
        synchronized(detected) { detected.clear() }
    }

    /** A finished piece of speech from the microphone (tests call it directly). */
    fun onSegment(seg: Segment, startWall: Long) {
        val norm = AudioUtil.normalize(seg.samples, seg.speechRms, MAX_BOOST_DB)
        val id = board.ids.incrementAndGet()
        val now = System.currentTimeMillis()

        // If the internet is down for a long time, don't hold unlimited audio in memory.
        while (audio.size >= MAX_BACKLOG) {
            val oldest = audio.keys.minOrNull() ?: break
            audio.remove(oldest)
            speechMs.remove(oldest)
            diag.log("seg", "#$oldest skipped: backlog full")
            board.update(oldest) { it.copy(status = EntryStatus.FAILED, error = "Skipped · too far behind") }
        }
        audio[id] = norm.pcm
        speechMs[id] = seg.speechMs
        diag.log("seg", "#$id ${seg.durationMs} ms · speech ${seg.speechMs} ms · gain ${"%+.0f".format(norm.gainDb)} dB")
        board.set {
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
    suspend fun run() {
        var next: Long? = null
        while (true) {
            val first = next ?: asrQueue.receive()
            next = null
            if (audio[first] == null) continue
            if (board.find(first) == null) {
                audio.remove(first)
                continue
            }
            recognizer.awaitModel()
            val batch = mutableListOf(first)
            var samples = audio[first]?.size ?: 0
            // Conversation: each turn is someone's own; joining two would mix two people's words.
            while (!settings.value.conversation) {
                val id = asrQueue.tryReceive().getOrNull() ?: break
                val pcm = audio[id]
                if (pcm == null || board.find(id) == null) {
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
            board.update(b) { it.copy(status = EntryStatus.TRANSCRIBING, error = null, timing = it.timing?.copy(asrStart = asrStart)) }
        }
        try {
            val pcm = joinAudio(batch.mapNotNull { audio[it] })
            // Conversation: two languages, so Whisper detects each turn's language afresh, with only the
            // listener's notes as a hint (the other person's last words would pull it to their language).
            val conversation = s.conversation
            val asrLanguage = if (conversation) null else s.fromLanguage?.code ?: autoLanguage()
            // While the language is still being detected, the previous words (maybe in another
            // language) would push Whisper to write in that language: e.g. Malay speech written in English.
            val prompt = if (conversation) s.notes.trim().take(560) else whisperPrompt(s, withPrevious = asrLanguage != null)
            val result = recognizer.transcribe(s.apiKey, pcm, AudioCapture.SAMPLE_RATE, prompt, asrLanguage)
            val asrEnd = System.currentTimeMillis()
            batch.forEach { audio.remove(it) }
            val pieceSpeechMs = batch.sumOf { speechMs.remove(it) ?: 0 }
            // The merged pieces become one line.
            val pieces = batch.mapNotNull { board.find(it) }
            if (batch.size > 1) batch.drop(1).forEach { board.remove(it) }
            val spokenEnd = pieces.mapNotNull { it.timing?.spokenEnd }.maxOrNull() ?: asrEnd
            val audioMs = pcm.size * 1000L / AudioCapture.SAMPLE_RATE
            board.update(id) { e ->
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
                board.remove(id)
                return
            }
            // A lone "you" / "thank you": dropped when there was hardly any speech (Whisper made it up
            // from noise), shown faded when there was a little, kept as it is when clearly spoken.
            val spoken = pieceSpeechMs
            val lone = AsrFilter.isLoneWeak(text)
            if (lone && spoken < MADE_UP_SPEECH_MS) {
                diag.log("asr", "#$id dropped \"$text\": only $spoken ms of speech")
                board.remove(id)
                return
            }
            val doubtful = lone && spoken < DOUBTFUL_SPEECH_MS
            lastSpeech = text
            val lang = if (conversation) {
                Languages.byName(result.asr.language)?.name ?: result.asr.language
            } else if (s.fromLanguage == null) {
                (Languages.byName(result.asr.language) ?: Languages.find(asrLanguage))?.also { l ->
                    if (asrLanguage == null) synchronized(detected) {
                        detected.addLast(l.code)
                        while (detected.size > 3) detected.removeFirst()
                    }
                }?.name
            } else {
                null
            }
            board.update(id) { it.copy(asr = text, source = text, lang = lang, status = EntryStatus.TRANSLATING, doubtful = doubtful) }
            onHeard(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("asr", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            // Each piece keeps its own audio, so Retry works on any of them.
            for (b in batch) board.update(b) { it.copy(status = EntryStatus.FAILED, error = friendly(e)) }
            if (e is GroqException && e.isAuth) board.set { it.copy(error = friendly(e)) }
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


    /** Vocabulary hint + the tail of what was just said, so Whisper keeps names and spelling consistent. */
    private fun whisperPrompt(s: AppSettings, withPrevious: Boolean = true): String {
        // Whisper reads at most ~224 tokens of prompt: the latest words matter most, so they go last
        // and the vocabulary hint is trimmed to fit around them.
        val tail = if (withPrevious) lastSpeech.takeLast(250).trim() else ""
        val hint = s.asrHint.trim().take(560 - tail.length)
        return "$hint $tail".trim()
    }


    private companion object {
        const val MAX_BACKLOG = 40
        /** Pieces sent together in one recognition request: at most 28 s of audio. */
        const val MAX_MERGE_SAMPLES = AudioCapture.SAMPLE_RATE * 28
        const val MERGE_GAP_MS = 300
        /** A lone "you" / "thank you" over less speech than this is taken as made up by Whisper and dropped… */
        const val MADE_UP_SPEECH_MS = 600
        /** …and over less than this it is shown faded. */
        const val DOUBTFUL_SPEECH_MS = 1_200
        /** With "Detect language", Whisper re-checks the language every this many chunks. */
        const val RECHECK_EVERY = 4
        /** Soft voices are boosted up to this much; the limiter stops loud ones clipping. */
        const val MAX_BOOST_DB = 40f
    }
}

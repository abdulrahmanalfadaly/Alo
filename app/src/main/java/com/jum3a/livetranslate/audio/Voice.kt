package com.jum3a.livetranslate.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * The phone's voice (Android text-to-speech, free and on the phone): Conversation reads each
 * interpretation aloud to the person it is for, a sentence at a time so it can start before the
 * whole translation is written. It can be paused (someone started talking) and resumed from the
 * sentence it was saying, or stopped.
 */
class Voice(private val context: Context) {
    /** One sentence to say, to [side]'s person, in [language] (code). */
    data class Line(val key: Long, val side: Int, val text: String, val language: String)

    /** What the phone is saying right now (null when quiet or paused). */
    private val _speaking = MutableStateFlow<Line?>(null)
    val speaking: StateFlow<Line?> = _speaking.asStateFlow()

    /** A voice is missing for this language on this phone (shown once), or null. */
    private val _missing = MutableStateFlow<String?>(null)
    val missing: StateFlow<String?> = _missing.asStateFlow()

    private val lock = Any()
    private val queue = ArrayDeque<Line>()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var paused = false
    private var current: Line? = null
    private var number = 0
    /** What was said lately, with when it ended, to recognise the phone hearing itself. */
    private val recent = ArrayDeque<Pair<Long, String>>()
    @Volatile var lastEnded = 0L
        private set
    /** Use the call audio path, so the phone's echo canceller can take its own voice out of the mic. */
    @Volatile var callPath = false

    val isPaused: Boolean get() = synchronized(lock) { paused && current != null }

    /** Starts the voice engine ahead of the first sentence (it takes a moment). */
    fun prepare() {
        synchronized(lock) {
            if (tts != null) return
            tts = TextToSpeech(context.applicationContext) { status ->
                synchronized(lock) {
                    ready = status == TextToSpeech.SUCCESS
                    if (ready) {
                        tts?.setOnUtteranceProgressListener(listener)
                        next()
                    } else {
                        queue.clear()
                    }
                }
            }
        }
    }

    /** Adds sentences to say after what is already queued. */
    fun say(lines: List<Line>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            prepare()
            queue.addAll(lines.filter { it.text.isNotBlank() })
            if (current == null && !paused) next()
        }
    }

    /** Someone started talking: stop now, and keep the sentence to say it again if it was a false alarm. */
    fun pause() {
        synchronized(lock) {
            if (paused || current == null) return
            paused = true
            tts?.stop()
            _speaking.value = null
        }
    }

    /** A false alarm: say the interrupted sentence again, and go on. */
    fun resume() {
        synchronized(lock) {
            if (!paused) return
            paused = false
            val line = current
            current = null
            if (line != null) queue.addFirst(line)
            next()
        }
    }

    /** Stop and forget everything queued (someone really cut in, or the conversation ended). */
    fun stop() {
        synchronized(lock) {
            queue.clear()
            paused = false
            current = null
            tts?.stop()
            _speaking.value = null
        }
    }

    /** Stops for good (the app is closing). */
    fun shutdown() {
        synchronized(lock) {
            stop()
            tts?.shutdown()
            tts = null
            ready = false
        }
    }

    /** What the phone said in the last [withinMs] (to tell its own voice from a person's). */
    fun saidRecently(withinMs: Long): List<String> = synchronized(lock) {
        val since = System.currentTimeMillis() - withinMs
        recent.filter { it.first >= since }.map { it.second } + listOfNotNull(current?.text)
    }

    private fun next() {
        val engine = tts ?: return
        if (!ready || paused || current != null) return
        val line = queue.removeFirstOrNull() ?: return
        val locale = Locale.forLanguageTag(line.language)
        val ok = engine.setLanguage(locale)
        if (ok == TextToSpeech.LANG_MISSING_DATA || ok == TextToSpeech.LANG_NOT_SUPPORTED) {
            _missing.value = Locale.forLanguageTag(line.language).getDisplayLanguage(Locale.ENGLISH)
            queue.removeAll { it.language == line.language }
            next()
            return
        }
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(if (callPath) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        current = line
        _speaking.value = line
        engine.speak(line.text, TextToSpeech.QUEUE_FLUSH, null, "alo-${++number}")
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) = finished(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) = Unit
    }

    private fun finished(utteranceId: String?) {
        synchronized(lock) {
            if (utteranceId != "alo-$number" || paused) return
            current?.let {
                val now = System.currentTimeMillis()
                recent.addLast(now to it.text)
                while (recent.size > 12) recent.removeFirst()
                lastEnded = now
            }
            current = null
            _speaking.value = null
            next()
        }
    }

    companion object {
        /**
         * Whole sentences at the start of [text] beyond the first [done] characters, and how far they
         * reach. Used to speak a translation while it is still being written.
         */
        fun sentences(text: String, done: Int): Pair<List<String>, Int> {
            val out = mutableListOf<String>()
            var start = done.coerceAtMost(text.length)
            var i = start
            while (i < text.length) {
                val c = text[i]
                val endsHere = c in ENDS && (i + 1 == text.length || text[i + 1].isWhitespace())
                if (endsHere && i + 1 < text.length) {
                    text.substring(start, i + 1).trim().takeIf { it.isNotEmpty() }?.let(out::add)
                    start = i + 1
                }
                i++
            }
            return out to start
        }

        private const val ENDS = ".?!…。？！؟।۔"

        /**
         * Conversation audio: on the call path (with the echo canceller) the sound must come from the
         * loudspeaker, not the earpiece. Returns a function that puts things back.
         */
        fun useCallAudio(context: Context): () -> Unit {
            val am = context.getSystemService(AudioManager::class.java)
            val oldMode = am.mode
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { runCatching { am.setCommunicationDevice(it) } }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.isSpeakerphoneOn = true }
            }
            return {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { am.clearCommunicationDevice() }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching { am.isSpeakerphoneOn = false }
                }
                runCatching { am.mode = oldMode }
            }
        }
    }
}

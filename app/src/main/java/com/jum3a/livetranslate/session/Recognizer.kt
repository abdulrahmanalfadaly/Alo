package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.AsrResult
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.ai.SpeechToText
import com.jum3a.livetranslate.audio.AacEncoder
import com.jum3a.livetranslate.audio.AudioUtil
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.Defaults
import com.jum3a.livetranslate.usage.CallUsage
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Speech recognition on Groq's Whisper, with automatic fallback: if the main model hits its free
 * limit, the backup model (separate quota) is used until the main one is available again.
 * Audio is sent as AAC (.m4a, about 8× smaller than WAV); if the phone can't encode it or Groq
 * can't read it, WAV is used for the rest of the session.
 */
class Recognizer(
    private val groq: SpeechToText,
    private val cacheDir: File,
    private val diag: Diagnostics,
    private val onUsage: (CallUsage) -> Unit,
    /** Shows or clears a short notice ("Groq limit · waiting 20s"). */
    private val notice: (String?) -> Unit,
) {
    class Result(
        val asr: AsrResult,
        val model: String,
        val bytes: Int,
        val format: String,
        /** The request to Groq. */
        val ms: Long,
        /** Compressing the audio before sending it. */
        val encodeMs: Long = 0,
    )

    private val coolUntil = ConcurrentHashMap<String, Long>()
    private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** False: always send WAV (tests, or after the phone's encoder or Groq failed with AAC). */
    @Volatile var useAac = true

    /** Waits (showing why) while every speech-recognition model is at Groq's free limit. */
    suspend fun awaitModel() {
        while (true) {
            val now = System.currentTimeMillis()
            val live = Defaults.ASR_MODELS.filter { it !in dead }
            if (live.isEmpty() || live.any { (coolUntil[it] ?: 0L) <= now }) return
            val waitMs = (live.minOf { coolUntil[it] ?: now } - now).coerceIn(1_000L, 60_000L)
            notice("Groq limit · waiting ${(waitMs + 999) / 1000}s")
            delay(waitMs)
        }
    }

    suspend fun transcribe(apiKey: String, pcm: ShortArray, sampleRate: Int, prompt: String, language: String?): Result {
        val audioMs = pcm.size * 1000L / sampleRate
        val encodeStart = System.currentTimeMillis()
        var (audio, name) = encode(pcm, sampleRate)
        val encodeMs = System.currentTimeMillis() - encodeStart
        if (name.endsWith(".m4a") && encodeMs > SLOW_ENCODE_MS) {
            // Compressing took longer than sending the bigger file would: send WAV from now on.
            useAac = false
            diag.log("asr", "AAC encoding took $encodeMs ms, using wav")
        }
        var failures = 0
        var limitWaits = 0
        var lastError: Exception? = null
        while (true) {
            val now = System.currentTimeMillis()
            val live = Defaults.ASR_MODELS.filter { it !in dead }
            if (live.isEmpty()) throw lastError ?: IOException("Speech recognition unavailable on Groq")
            val model = live.firstOrNull { (coolUntil[it] ?: 0L) <= now }
            if (model == null) {
                // Every model is at its free limit: wait for the first one to come back.
                if (++limitWaits > 3) throw lastError ?: IOException("Groq limit reached")
                val waitMs = (live.minOf { coolUntil[it] ?: now } - now).coerceIn(1_000L, 60_000L)
                notice("Groq limit · waiting ${(waitMs + 999) / 1000}s")
                delay(waitMs)
                continue
            }
            val started = System.currentTimeMillis()
            try {
                val asr = groq.transcribe(apiKey, audio, name, model, language, prompt)
                val ms = System.currentTimeMillis() - started
                notice(null)
                onUsage(CallUsage(model = model, audioMs = audioMs, ms = ms))
                return Result(asr, model, audio.size, name.substringAfterLast('.'), ms, encodeMs)
            } catch (e: GroqException) {
                lastError = e
                diag.log("asr", "$model failed HTTP ${e.httpCode}: ${e.message}")
                when {
                    e.isAuth -> throw e
                    e.isRateLimit -> {
                        val coolSec = (e.retryAfterSec ?: 20.0).coerceIn(2.0, 300.0)
                        coolUntil[model] = System.currentTimeMillis() + (coolSec * 1000).toLong()
                    }
                    e.isModelUnavailable -> dead += model
                    e.isBadAudio && name.endsWith(".m4a") -> {
                        // Groq couldn't read the compressed audio: send WAV from now on.
                        useAac = false
                        diag.log("asr", "m4a rejected, switching to wav")
                        audio = AudioUtil.wav(pcm, sampleRate)
                        name = "speech.wav"
                    }
                    e.httpCode in 400..499 -> throw e
                    else -> {
                        if (++failures >= 4) throw e
                        delay(1500L * failures)
                    }
                }
            } catch (e: IOException) {
                lastError = e
                diag.log("asr", "$model network: ${e.message}")
                if (++failures >= 4) throw e
                notice("Connection problem · retrying")
                delay(2000L * failures)
            }
        }
    }

    private fun encode(pcm: ShortArray, sampleRate: Int): Pair<ByteArray, String> {
        if (useAac) {
            try {
                return AacEncoder.encode(pcm, sampleRate, File(cacheDir, "asr")) to "speech.m4a"
            } catch (e: Throwable) {
                useAac = false
                diag.log("asr", "AAC encoding failed (${e.javaClass.simpleName}: ${e.message}), using wav")
            }
        }
        return AudioUtil.wav(pcm, sampleRate) to "speech.wav"
    }

    private companion object {
        /** Slower than this, compressing costs more time than it saves on the upload. */
        const val SLOW_ENCODE_MS = 1_200L
    }
}

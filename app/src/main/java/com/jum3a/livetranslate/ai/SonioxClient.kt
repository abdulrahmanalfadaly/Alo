package com.jum3a.livetranslate.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** A word (or part of one) Soniox heard. Times are from the start of the stream. */
data class SonioxToken(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val isFinal: Boolean,
    /** ISO 639-1 code, when language identification is on. */
    val language: String?,
    /** Which voice said it ("1", "2"…), when speaker diarization is on. */
    val speaker: String? = null,
) {
    /** Marks the end of an utterance (endpoint detection) or of a manual finalize. */
    val isMarker: Boolean get() = text == "<end>" || text == "<fin>"
}

class SonioxException(val code: Int, message: String) : IOException(message) {
    val isAuth: Boolean get() = code == 401 || code == 403
}

/** Speech recognised while it is spoken: a stream of sound up, words back. */
interface LiveSpeech {
    interface Listener {
        /** One answer: the newly confirmed tokens, and the current guesses after them (replacing the last ones). */
        fun onTokens(finals: List<SonioxToken>, guesses: List<SonioxToken>)

        /** The server finalized everything after [Stream.finish] and closed the stream. */
        fun onFinished()

        /** The stream broke (refused key, network, server error). Nothing more arrives. */
        fun onFailure(e: IOException)
    }

    interface Stream {
        /** Sends [count] samples of 16 kHz mono audio. Returns false if the stream is closed. */
        fun send(pcm: ShortArray, count: Int): Boolean

        /** No more audio: the server confirms what is left, answers, and closes. */
        fun finish()

        fun cancel()
    }

    fun open(apiKey: String, config: JSONObject, listener: Listener): Stream
}

/**
 * Soniox real-time speech recognition (soniox.com): one WebSocket per session. Audio goes up as it is
 * recorded (16 kHz, 16-bit mono PCM) and words come back while the person is still speaking: first
 * as guesses ("non-final"), then confirmed ("final", sent once). With endpoint detection on, a
 * final `<end>` token marks where the speaker finished a thought.
 */
class SonioxClient(private val http: OkHttpClient) : LiveSpeech {

    private class Socket(private val ws: WebSocket) : LiveSpeech.Stream {
        override fun send(pcm: ShortArray, count: Int): Boolean {
            val bytes = ByteArray(count * 2)
            for (i in 0 until count) {
                val v = pcm[i].toInt()
                bytes[2 * i] = v.toByte()
                bytes[2 * i + 1] = (v shr 8).toByte()
            }
            return ws.send(bytes.toByteString())
        }

        override fun finish() {
            ws.send("")
        }

        override fun cancel() = ws.cancel()
    }

    override fun open(apiKey: String, config: JSONObject, listener: LiveSpeech.Listener): LiveSpeech.Stream {
        val request = Request.Builder().url(URL).header("Authorization", "Bearer $apiKey").build()
        var done = false
        val ws = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (done) return
                    val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                    if (json.has("error_code") || json.has("error_message")) {
                        done = true
                        listener.onFailure(SonioxException(json.optInt("error_code"), json.optString("error_message", "Soniox error")))
                        webSocket.cancel()
                        return
                    }
                    val tokens = parseTokens(json.optJSONArray("tokens"))
                    if (tokens.isNotEmpty()) listener.onTokens(tokens.filter { it.isFinal }, tokens.filterNot { it.isFinal })
                    if (json.optBoolean("finished")) {
                        done = true
                        listener.onFinished()
                        webSocket.close(1000, null)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = Unit

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (done) return
                    done = true
                    val code = response?.code ?: 0
                    listener.onFailure(
                        when {
                            code == 401 || code == 403 -> SonioxException(code, "Soniox key rejected")
                            t is IOException -> t
                            else -> IOException(t.message ?: t.javaClass.simpleName, t)
                        },
                    )
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    if (done) return
                    done = true
                    listener.onFailure(SonioxException(code, reason.ifBlank { "Soniox closed the connection" }))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (done) return
                    done = true
                    listener.onFailure(SonioxException(code, reason.ifBlank { "Soniox closed the connection" }))
                }
            },
        )
        // Queued before any audio, so the settings go first once the connection opens.
        ws.send(config.toString())
        return Socket(ws)
    }

    /** Checks the key: opens a stream, sends no audio and waits for the answer. Throws if refused. */
    suspend fun checkKey(apiKey: String) {
        val result = CompletableDeferred<IOException?>()
        val stream = open(
            apiKey,
            config(language = null, notes = "", endpointDelayMs = 1000),
            object : LiveSpeech.Listener {
                override fun onTokens(finals: List<SonioxToken>, guesses: List<SonioxToken>) = Unit
                override fun onFinished() {
                    result.complete(null)
                }
                override fun onFailure(e: IOException) {
                    result.complete(e)
                }
            },
        )
        stream.finish()
        try {
            withTimeout(15_000) { result.await() }?.let { throw it }
        } finally {
            stream.cancel()
        }
    }

    companion object {
        const val URL = "wss://stt-rt.soniox.com/transcribe-websocket"
        const val MODEL = "stt-rt-v6"
        /** Shown in reports and the usage meter. */
        const val MODEL_NAME = "soniox-$MODEL"

        /**
         * [language]: the spoken language's code if the user chose one (a hint, not a restriction).
         * [notes]: names and terms the listener expects. [endpointDelayMs]: how long Soniox may wait
         * after speech stops before it marks the end (500–3000).
         */
        fun config(language: String?, notes: String, endpointDelayMs: Int): JSONObject =
            config(listOfNotNull(language?.takeIf { it.isNotBlank() }), notes, endpointDelayMs, speakers = false)

        /**
         * [languages]: the languages to expect (hints, not a restriction: mixed-in words are still heard).
         * [speakers]: tell the voices apart (Conversation), each word then says who said it.
         */
        fun config(languages: List<String>, notes: String, endpointDelayMs: Int, speakers: Boolean): JSONObject = JSONObject().apply {
            put("model", MODEL)
            put("audio_format", "pcm_s16le")
            put("sample_rate", 16_000)
            put("num_channels", 1)
            if (languages.isNotEmpty()) put("language_hints", JSONArray().apply { languages.distinct().forEach { put(it) } })
            if (speakers) put("enable_speaker_diarization", true)
            put("enable_language_identification", true)
            put("enable_endpoint_detection", true)
            put("max_endpoint_delay_ms", endpointDelayMs.coerceIn(500, 3000))
            if (notes.isNotBlank()) put("context", JSONObject().put("text", notes.trim()))
        }

        internal fun parseTokens(arr: JSONArray?): List<SonioxToken> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { i ->
                val t = arr.getJSONObject(i)
                SonioxToken(
                    text = t.optString("text"),
                    startMs = t.optLong("start_ms"),
                    endMs = t.optLong("end_ms"),
                    isFinal = t.optBoolean("is_final"),
                    language = t.optString("language").ifBlank { null },
                    speaker = t.optString("speaker").takeIf { it.isNotBlank() && it != "null" },
                )
            }
        }
    }
}

package com.jum3a.livetranslate.session

import android.content.Context
import com.jum3a.livetranslate.ai.AsrResult
import com.jum3a.livetranslate.ai.AsrSegment
import com.jum3a.livetranslate.ai.ChatBackend
import com.jum3a.livetranslate.ai.SpeechToText
import com.jum3a.livetranslate.audio.Segment
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.KeyCipher
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.usage.UsageMeter
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

/** The whole pipeline after the microphone: pieces of speech → recognition → translation → saved transcript. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EngineTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = RuntimeEnvironment.getApplication()

    private val said = listOf("Selamat pagi semua.", "Hari ini kita belajar.", "Terima kasih kerana hadir.")

    /** "Recognises" the pieces in the order they were spoken. */
    private inner class FakeSpeech : SpeechToText {
        var calls = 0
        val names = mutableListOf<String>()
        override suspend fun transcribe(apiKey: String, audio: ByteArray, fileName: String, model: String, language: String?, prompt: String?): AsrResult {
            val text = said[calls++]
            names += fileName
            return AsrResult(text, listOf(AsrSegment(text, 0.02, -0.2, 1.3)), "malay")
        }
    }

    /** Translates by echoing the Malay text with a marker, as Groq's JSON reply. */
    private class FakeChat : ChatBackend {
        override suspend fun chat(
            apiKey: String, model: String, system: String, user: String,
            temperature: Double, maxTokens: Int, responseFormat: JSONObject?,
        ): String {
            val speech = listOf("Selamat pagi semua.", "Hari ini kita belajar.", "Terima kasih kerana hadir.").last { user.contains(it) }
            return JSONObject().put("source", speech).put("translation", "EN: $speech").put("carry", "").toString()
        }
    }

    private class PlainCipher : KeyCipher {
        override fun encrypt(plain: String): String? = null
        override fun decrypt(stored: String): String? = null
    }

    private fun piece(ms: Int, start: Long): Segment {
        val n = 16_000 * ms / 1000
        val samples = FloatArray(n) { i -> (0.2 * sin(2 * PI * 220 * i / 16_000)).toFloat() }
        return Segment(samples, 16_000, start, ms, 0.14f)
    }

    private fun engine(store: TranscriptStore, speech: SpeechToText = FakeSpeech(), usage: UsageMeter = UsageMeter(null)): Engine {
        val settings = SettingsStore(context, PlainCipher())
        settings.update { it.copy(apiKey = "gsk_test", claudeKey = "", from = "ms", to = "en", to2 = "") }
        return Engine(
            context, settings, FakeChat(), speech, null,
            Diagnostics(tmp.newFolder(), "test"), usage, store, null,
        ).also { it.recognizer.useAac = false }
    }

    private fun waitFor(e: Engine, what: String, done: (EngineState) -> Boolean) = runBlocking {
        try {
            withTimeout(15_000) { while (!done(e.state.value)) delay(50) }
        } catch (t: Throwable) {
            throw AssertionError("Timed out waiting for $what: ${e.state.value.entries}", t)
        }
    }

    @Test
    fun `pieces of speech become translated lines in order, with timing and usage`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        val speech = FakeSpeech()
        val usage = UsageMeter(null)
        val e = engine(store, speech, usage)
        e.onSegment(piece(3_000, 0), 1_000_000)
        waitFor(e, "first line") { st -> st.entries.count { it.status == EntryStatus.DONE } == 1 }
        e.onSegment(piece(2_500, 3_500), 1_000_000)
        waitFor(e, "second line") { st -> st.entries.count { it.status == EntryStatus.DONE } == 2 }
        e.onSegment(piece(2_000, 6_500), 1_000_000)
        waitFor(e, "all lines") { st -> st.entries.count { it.status == EntryStatus.DONE } == 3 }

        val lines = e.state.value.entries
        assertEquals(said.map { "EN: $it" }, lines.map { it.text })
        assertEquals(said, lines.map { it.source })
        val t = lines[0].timing!!
        assertEquals("whisper-large-v3", t.asrModel)
        assertEquals("wav", t.uploadFormat)
        assertTrue(t.uploadBytes > 90_000)
        assertTrue("total ${t.totalMs}", (t.totalMs ?: -1) >= 0)
        assertEquals(listOf("speech.wav", "speech.wav", "speech.wav"), speech.names)
        // Three recognitions and three translations were counted.
        assertEquals(6L, usage.session.value.calls)
        assertEquals(7_500L, usage.session.value.audioMs)
    }

    @Test
    fun `a lone "you" over near-silence is dropped, over a little speech faded, and kept when clearly spoken`() {
        val heard = listOf("you", "Thank you.", "Thank you.")
        val speech = object : SpeechToText {
            var calls = 0
            override suspend fun transcribe(apiKey: String, audio: ByteArray, fileName: String, model: String, language: String?, prompt: String?): AsrResult {
                val text = heard[calls++]
                return AsrResult(text, listOf(AsrSegment(text, 0.02, -0.2, 1.3)), "english")
            }
        }
        val echo = object : ChatBackend {
            override suspend fun chat(
                apiKey: String, model: String, system: String, user: String,
                temperature: Double, maxTokens: Int, responseFormat: JSONObject?,
            ): String {
                val said = Regex("NEW: (.*)").find(user)!!.groupValues[1].trim()
                return JSONObject().put("source", said).put("translation", "AR: $said").put("carry", "").toString()
            }
        }
        val settings = SettingsStore(context, PlainCipher())
        settings.update { it.copy(apiKey = "gsk_test", claudeKey = "", from = "en", to = "ar", to2 = "") }
        val e = Engine(
            context, settings, echo, speech, null, Diagnostics(tmp.newFolder(), "test"), UsageMeter(null),
            TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts")), null,
        ).also { it.recognizer.useAac = false }

        e.onSegment(piece(500, 0), 1_000_000)
        waitFor(e, "the made-up word to go") { st -> speech.calls == 1 && st.entries.isEmpty() }
        e.onSegment(piece(900, 2_000), 1_000_000)
        waitFor(e, "the faded line") { st -> st.entries.count { it.status == EntryStatus.DONE } == 1 }
        e.onSegment(piece(2_000, 4_000), 1_000_000)
        waitFor(e, "the clear line") { st -> st.entries.count { it.status == EntryStatus.DONE } == 2 }

        val lines = e.state.value.entries
        assertEquals(listOf("Thank you.", "Thank you."), lines.map { it.source })
        assertEquals(listOf(true, false), lines.map { it.doubtful })
    }

    @Test
    fun `the transcript is saved as it goes and comes back after the app is closed`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        val e = engine(store)
        e.onSegment(piece(3_000, 0), 1_000_000)
        waitFor(e, "first line") { st -> st.entries.count { it.status == EntryStatus.DONE } == 1 }
        e.onSegment(piece(2_500, 3_500), 1_000_000)
        waitFor(e, "two lines") { st -> st.entries.count { it.status == EntryStatus.DONE } == 2 }
        runBlocking {
            withTimeout(10_000) { while (store.latest(Long.MAX_VALUE)?.entries?.size != 2) delay(100) }
        }
        val reopened = engine(store)
        assertEquals(listOf("EN: Selamat pagi semua.", "EN: Hari ini kita belajar."), reopened.state.value.entries.map { it.text })

        reopened.clear()
        assertEquals(0, engine(store).state.value.entries.size)
    }
}

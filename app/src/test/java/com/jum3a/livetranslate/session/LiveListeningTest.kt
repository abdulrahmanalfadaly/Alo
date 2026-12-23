package com.jum3a.livetranslate.session

import android.content.Context
import com.jum3a.livetranslate.ai.LiveSpeech
import com.jum3a.livetranslate.ai.SonioxException
import com.jum3a.livetranslate.ai.SonioxToken
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.KeyCipher
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.usage.CallUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

private fun fin(text: String, start: Long, end: Long, lang: String? = "en") = SonioxToken(text, start, end, true, lang)
private fun guess(text: String, start: Long, end: Long) = SonioxToken(text, start, end, false, "en")
private val END = SonioxToken("<end>", 0, 0, true, null)

/** How words streamed from Soniox become lines. */
class LiveTranscriptTest {
    @Test
    fun `a line ends where Soniox marks the end of a thought`() {
        val t = LiveTranscript(Cut.of(Pace.ACCURATE))
        assertTrue(t.add(listOf(fin("Good", 0, 300), fin(" morning", 300, 700)), listOf(guess(" every", 700, 900))).isEmpty())
        assertEquals("Good morning every", t.text)
        val lines = t.add(listOf(fin(" everyone", 700, 1_100), END), emptyList())
        assertEquals(listOf("Good morning everyone"), lines.map { it.text })
        assertEquals(0L, lines[0].startMs)
        assertEquals(1_100L, lines[0].endMs)
        assertEquals("en", lines[0].language)
        assertEquals("", t.text)
    }

    @Test
    fun `Fast ends at each phrase, Balanced at each sentence, Accurate only when the thought is finished`() {
        val words = listOf(fin("So", 0, 300), fin(" today,", 300, 1_500), fin(" we start.", 1_500, 2_800), fin(" Then", 2_900, 3_200))

        val fast = LiveTranscript(Cut.of(Pace.FAST))
        assertEquals(listOf("So today,", "we start."), fast.add(words, emptyList()).map { it.text })

        val balanced = LiveTranscript(Cut.of(Pace.BALANCED))
        assertEquals(listOf("So today, we start."), balanced.add(words, emptyList()).map { it.text })
        assertEquals("Then", balanced.text)

        val accurate = LiveTranscript(Cut.of(Pace.ACCURATE))
        assertTrue(accurate.add(words, emptyList()).isEmpty())
        assertEquals(listOf("So today, we start. Then"), accurate.add(listOf(END), emptyList()).map { it.text })
    }

    @Test
    fun `a very long line is cut before its last word, which may still be growing`() {
        val t = LiveTranscript(Cut.of(Pace.BALANCED))
        val words = (1..45).map { i -> fin(" w$i", i * 400L, i * 400L + 400) }
        val cut = t.add(words + fin("ord", 18_400, 18_500), emptyList())
        assertEquals(1, cut.size)
        assertTrue(cut[0].text, cut[0].text.startsWith("w1 w2"))
        assertTrue(t.text, t.text.endsWith("ord"))
    }

    @Test
    fun `the line's language is the one most of its words were in`() {
        val t = LiveTranscript(Cut.of(Pace.BALANCED))
        val lines = t.add(listOf(fin("Selamat", 0, 300, "ms"), fin(" pagi", 300, 600, "ms"), fin(" Ok.", 600, 800, "en")), emptyList())
        assertEquals(listOf("Selamat pagi Ok."), lines.map { it.text })
        assertEquals("ms", lines[0].language)
    }

    @Test
    fun `what is left is kept on Stop, with or without the unconfirmed words`() {
        val t = LiveTranscript(Cut.of(Pace.BALANCED))
        t.add(listOf(fin("Thank", 0, 200)), listOf(guess(" you", 200, 400)))
        assertEquals("Thank you", t.flush(withGuesses = true)?.text)
        t.add(listOf(fin("Bye", 0, 200)), listOf(guess(" now", 200, 400)))
        assertEquals("Bye", t.flush(withGuesses = false)?.text)
        assertNull(t.flush(withGuesses = true))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveListeningTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() = scope.cancel()

    private class PlainCipher : KeyCipher {
        override fun encrypt(plain: String): String? = null
        override fun decrypt(stored: String): String? = null
    }

    /** Records what is sent and lets the test answer as Soniox would. */
    private class FakeSoniox : LiveSpeech {
        var listener: LiveSpeech.Listener? = null
        var config: JSONObject? = null
        var key = ""
        var samples = 0
        var finished = false
        var opened = 0
        override fun open(apiKey: String, config: JSONObject, listener: LiveSpeech.Listener): LiveSpeech.Stream {
            key = apiKey
            this.config = config
            this.listener = listener
            opened++
            return object : LiveSpeech.Stream {
                override fun send(pcm: ShortArray, count: Int): Boolean {
                    samples += count
                    return true
                }
                override fun finish() {
                    finished = true
                }
                override fun cancel() = Unit
            }
        }
    }

    @Test
    fun `words show while spoken, finished thoughts go to translating, and a failure hands over to Whisper`() {
        val settings = SettingsStore(context, PlainCipher())
        settings.update { it.copy(sonioxKey = "soniox_test", liveListening = true, from = Languages.AUTO, to = "ar", pace = Pace.BALANCED) }
        val board = Board(EngineState())
        val heard = mutableListOf<Long>()
        val usage = mutableListOf<CallUsage>()
        val fake = FakeSoniox()
        val live = LiveListening(settings, Diagnostics(tmp.newFolder(), "test"), board, fake, scope, { usage += it }) { heard += it }

        live.start()
        assertTrue(live.active)
        assertEquals("soniox_test", fake.key)
        assertEquals(1_000, fake.config!!.getInt("max_endpoint_delay_ms"))
        repeat(100) { live.onFrame(ShortArray(480), 480) } // 3 s of sound
        assertEquals(48_000, fake.samples)

        // Guesses appear on a line of their own while the person speaks.
        fake.listener!!.onTokens(listOf(fin("Good", 0, 300)), listOf(guess(" morn", 300, 500)))
        val showing = board.value.entries.single()
        assertEquals("Good morn", showing.source)
        assertEquals(EntryStatus.TRANSCRIBING, showing.status)
        assertNull(showing.asr)

        // The end of the thought: the same line is finished and goes to translating.
        fake.listener!!.onTokens(listOf(fin(" morning", 300, 800), END), emptyList())
        val line = board.value.entries.single()
        assertEquals(showing.id, line.id)
        assertEquals("Good morning", line.asr)
        assertEquals(EntryStatus.TRANSLATING, line.status)
        assertEquals("English", line.lang)
        assertEquals("soniox-stt-rt-v6", line.timing?.asrModel)
        assertEquals(800L, line.timing?.audioMs)
        assertEquals(listOf(line.id), heard)
        assertEquals(3_000L, usage.sumOf { it.audioMs })

        // The connection breaks: confirmed words are kept, the guess is left for Whisper.
        fake.listener!!.onTokens(listOf(fin("Today", 1_000, 1_300)), listOf(guess(" we", 1_300, 1_500)))
        fake.listener!!.onFailure(IOException("Connection reset"))
        assertFalse(live.active)
        assertEquals(listOf("Good morning", "Today"), board.value.entries.map { it.asr })
        assertEquals(2, heard.size)
        assertTrue(board.value.notice!!, board.value.notice!!.contains("using Whisper"))

        live.stop()
        assertFalse(live.active)
    }

    @Test
    fun `a refused key is not tried again, and Stop keeps the last words`() {
        val settings = SettingsStore(context, PlainCipher())
        settings.update { it.copy(sonioxKey = "bad", liveListening = true, from = "en", to = "ar") }
        val board = Board(EngineState())
        val heard = mutableListOf<Long>()
        val fake = FakeSoniox()
        val live = LiveListening(settings, Diagnostics(tmp.newFolder(), "test"), board, fake, scope, {}) { heard += it }

        live.start()
        fake.listener!!.onFailure(SonioxException(401, "Invalid API key"))
        assertFalse(live.active)
        assertTrue(board.value.notice!!.contains("key rejected"))
        assertEquals(1, fake.opened)

        // With a working key: Stop asks Soniox for the last words, and they become a line.
        settings.update { it.copy(sonioxKey = "good") }
        live.start()
        fake.listener!!.onTokens(listOf(fin("Thank", 0, 300)), listOf(guess(" you", 300, 500)))
        live.stop()
        assertTrue(fake.finished)
        fake.listener!!.onTokens(listOf(fin(" you", 300, 500)), emptyList())
        fake.listener!!.onFinished()
        assertEquals(listOf("Thank you"), board.value.entries.map { it.asr })
        assertNull(board.value.entries.single().lang) // a chosen spoken language isn't shown on each line
        assertEquals(1, heard.size)
        assertFalse(live.active)
    }
}

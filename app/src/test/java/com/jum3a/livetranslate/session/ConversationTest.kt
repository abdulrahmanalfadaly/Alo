package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.ChatBackend
import com.jum3a.livetranslate.ai.ConversationInterpreter
import com.jum3a.livetranslate.ai.SonioxToken
import com.jum3a.livetranslate.audio.Voice
import com.jum3a.livetranslate.settings.Language
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val english = Language("en", "English", "English")
    private val malay = Language("ms", "Malay", "Bahasa Melayu")

    private object NoChat : ChatBackend {
        override suspend fun chat(
            apiKey: String, model: String, system: String, user: String,
            temperature: Double, maxTokens: Int, responseFormat: JSONObject?,
        ): String = error("not used")
    }

    private val interpreter = ConversationInterpreter(NoChat, null)
    private fun req(guess: Int? = 0, history: List<ConversationInterpreter.Turn> = emptyList()) =
        ConversationInterpreter.Request("English", "Malay", history, "berapa harga dia", guess)

    // ---------------------------------------------------------------- who is speaking

    @Test
    fun `close languages count as the same side`() {
        assertEquals(SIDE_THEIRS, Sides.ofLanguage("id", english, malay))
        assertEquals(SIDE_THEIRS, Sides.ofLanguage("ms-MY", english, malay))
        assertEquals(SIDE_MINE, Sides.ofLanguage("en", english, malay))
        assertNull(Sides.ofLanguage("fr", english, malay))
        assertNull(Sides.ofLanguage(null, english, malay))
    }

    @Test
    fun `my turn beats the language, and turns alternate when nothing else is known`() {
        assertEquals(SIDE_MINE, Sides.guess(SIDE_MINE, "ms", null, emptyMap(), null, english, malay))
        assertEquals(SIDE_THEIRS, Sides.guess(null, "ms", "1", mapOf("1" to SIDE_MINE), null, english, malay))
        assertEquals(SIDE_MINE, Sides.guess(null, "fr", "1", mapOf("1" to SIDE_MINE), SIDE_MINE, english, malay))
        assertEquals(SIDE_THEIRS, Sides.guess(null, null, null, emptyMap(), SIDE_MINE, english, malay))
        assertEquals(SIDE_MINE, Sides.guess(null, null, null, emptyMap(), null, english, malay))
    }

    @Test
    fun `the phone hearing its own voice is an echo`() {
        assertTrue(Sides.isEcho("berapa harga ini", listOf("Berapa harga ini, encik?")))
        assertFalse(Sides.isEcho("yes", listOf("yes please")))
        assertFalse(Sides.isEcho("okay I will come tomorrow", listOf("Berapa harga ini?")))
    }

    // ---------------------------------------------------------------- the interpreter's reply

    @Test
    fun `the listener's language says who spoke`() {
        val r = interpreter.parse("<to lang=\"English\">How much is it?</to><key>RM 50</key>", req(guess = 0))
        assertEquals(SIDE_THEIRS, r.side)
        assertEquals("How much is it?", r.text)
        assertEquals("RM 50", r.keys)
        assertNull(r.note)
        assertFalse(r.ask)
    }

    @Test
    fun `a request to say it again goes back to the speaker`() {
        val r = interpreter.parse("<ask>Maaf, boleh ulang?</ask>", req(guess = 1))
        assertTrue(r.ask)
        assertEquals(SIDE_THEIRS, r.side)
        assertEquals("Maaf, boleh ulang?", r.text)
    }

    @Test
    fun `a reply without tags is still used`() {
        val r = interpreter.parse("How much is it?", req(guess = 1))
        assertEquals("How much is it?", r.text)
        assertEquals(SIDE_THEIRS, r.side)
    }

    @Test
    fun `partial replies show whole words only`() {
        assertNull(interpreter.partial("<to lang=\"Eng", req()))
        assertEquals(SIDE_THEIRS to "How much", interpreter.partial("<to lang=\"English\">How much is", req()))
        assertEquals(SIDE_THEIRS to "How much is it?", interpreter.partial("<to lang=\"English\">How much is it?</to><ke", req()))
    }

    @Test
    fun `full history blocks stay the same as the conversation grows`() {
        val turns = (1..12).map { ConversationInterpreter.Turn(it % 2, "said $it", "meant $it") }
        val early = interpreter.historyBlocks(req(history = turns.take(11)))
        val later = interpreter.historyBlocks(req(history = turns))
        assertEquals(early[0], later[0])
        assertTrue(early[0].startsWith("The conversation so far:"))
        assertEquals(2, later.size)
        assertEquals(listOf(""), interpreter.historyBlocks(req()))
    }

    // ---------------------------------------------------------------- voice and live words

    @Test
    fun `finished sentences are spoken while the rest is still coming`() {
        val (first, upTo) = Voice.sentences("Hello there. How are", 0)
        assertEquals(listOf("Hello there."), first)
        val (next, _) = Voice.sentences("Hello there. How are you? Fine", upTo)
        assertEquals(listOf("How are you?"), next)
    }

    @Test
    fun `a new voice starts a new line`() {
        val t = LiveTranscript(Cut.CONVERSATION, splitOnSpeaker = true)
        val lines = t.add(
            listOf(
                SonioxToken("How", 0, 200, true, "en", "1"),
                SonioxToken(" much?", 200, 500, true, "en", "1"),
                SonioxToken(" Lima", 900, 1_200, true, "ms", "2"),
                SonioxToken(" puluh", 1_200, 1_500, true, "ms", "2"),
            ),
            emptyList(),
        )
        assertEquals(1, lines.size)
        assertEquals("How much?", lines[0].text)
        assertEquals("1", lines[0].speaker)
        assertEquals("en", lines[0].language)
        assertEquals("Lima puluh", t.text)
        assertEquals("2", t.speaker)
    }

    // ---------------------------------------------------------------- saving

    @Test
    fun `a saved conversation comes back with its speakers and summary`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        val line = Entry(
            id = 1, time = 1_700_000_000_000, durationMs = 2_000, source = "Berapa harga?", text = "How much?", status = EntryStatus.DONE,
            speaker = SIDE_THEIRS, keys = "RM 50", note = "Polite form",
        )
        store.save(SessionRecord(1_700_000_000_000, 1_700_000_100_000, listOf(line), conversation = true, mine = "English", theirs = "Malay", summary = "A: price\nB: harga"))
        val back = store.latest(Long.MAX_VALUE)!!
        assertTrue(back.conversation)
        assertEquals("Malay", back.theirs)
        assertEquals("A: price\nB: harga", back.summary)
        assertEquals(SIDE_THEIRS, back.entries[0].speaker)
        assertEquals("RM 50", back.entries[0].keys)
        assertTrue(TranscriptStore.text(back).contains("How much?"))
    }
}

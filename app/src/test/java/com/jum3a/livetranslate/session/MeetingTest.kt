package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.ChatBackend
import com.jum3a.livetranslate.ai.MeetingInterpreter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingTest {
    @get:Rule val tmp = TemporaryFolder()

    private object NoChat : ChatBackend {
        override suspend fun chat(
            apiKey: String, model: String, system: String, user: String,
            temperature: Double, maxTokens: Int, responseFormat: JSONObject?,
        ): String = error("not used")
    }

    private val interpreter = MeetingInterpreter(NoChat, null)

    @Test
    fun `the new line names its speaker and language and the target`() {
        val req = MeetingInterpreter.Request("English", "English", emptyList(), "Aisyah", "Malay", "Kita mula pukul tiga.")
        val ask = interpreter.newLine(req)
        assertTrue(ask.startsWith("The meeting has just started."))
        assertTrue(ask.contains("New line, Aisyah (Malay):\nKita mula pukul tiga."))
        assertTrue(ask.endsWith("Reply with only its translation into English. If it is already in English, reply with it unchanged."))
    }

    @Test
    fun `the glossary goes into the instruction`() {
        assertTrue(interpreter.system("English", "PO = purchase order").endsWith("Names and terms: PO = purchase order"))
        assertTrue(!interpreter.system("English", "").contains("Names and terms"))
    }

    @Test
    fun `full history blocks stay the same as the meeting grows`() {
        val lines = (1..12).map { MeetingInterpreter.Line("Speaker ${it % 3}", "Malay", "said $it", "meant $it", bookmark = it == 2) }
        val early = interpreter.historyBlocks(lines.take(11))
        val later = interpreter.historyBlocks(lines)
        assertEquals(early[0], later[0])
        assertTrue(early[0].contains("★ Speaker 2 (Malay): said 2\n→ meant 2"))
        assertEquals(listOf(""), interpreter.historyBlocks(emptyList()))
    }

    @Test
    fun `partial translations show whole words only`() {
        assertNull(interpreter.partial("We"))
        assertEquals("We start", interpreter.partial("We start at"))
    }

    @Test
    fun `a saved meeting comes back with names, bookmarks and notes, and can be searched`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        val lines = listOf(
            Entry(1, 1_700_000_000_000, 2_000, asr = "Kita mula pukul tiga.", source = "Kita mula pukul tiga.", text = "We start at three.",
                lang = "Malay", status = EntryStatus.DONE, voiceTag = "1", bookmark = true),
            Entry(2, 1_700_000_005_000, 2_000, asr = "Fine by me.", source = "Fine by me.", text = "Fine by me.",
                lang = "English", status = EntryStatus.DONE, voiceTag = "2"),
        )
        store.save(
            SessionRecord(
                1_700_000_000_000, 1_700_000_100_000, lines, meeting = true, mine = "English",
                speakers = mapOf("1" to "Aisyah"), summary = "Summary\n• Start at three",
            ),
        )
        val back = store.latest(Long.MAX_VALUE)!!
        assertTrue(back.meeting)
        assertEquals(mapOf("1" to "Aisyah"), back.speakers)
        assertEquals("1", back.entries[0].voiceTag)
        assertTrue(back.entries[0].bookmark)
        assertEquals("Aisyah", back.speakerName("1"))
        assertEquals("Speaker 2", back.speakerName("2"))

        val info = store.list().single()
        assertTrue(info.preview.startsWith("Meeting · Aisyah, Speaker 2"))
        assertTrue("three" in info.searchable && "aisyah" in info.searchable)

        val text = TranscriptStore.text(back)
        assertTrue(text.contains("★ Aisyah (Malay): Kita mula pukul tiga."))
        assertTrue(text.contains("  → We start at three."))
        assertTrue(!text.contains("  → Fine by me."))
    }
}

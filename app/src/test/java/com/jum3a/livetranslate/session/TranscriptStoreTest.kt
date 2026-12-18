package com.jum3a.livetranslate.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranscriptStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val line = Entry(
        id = 3, time = 1_700_000_000_000, durationMs = 4_200, asr = "selamat pagi", source = "Selamat pagi",
        text = "Good morning", text2 = "صباح الخير", lang = "Malay", edits = 1, status = EntryStatus.DONE,
        timing = LineTiming(spokenEnd = 10, audioMs = 4_200, asrStart = 20, asrEnd = 900, asrModel = "whisper-large-v3",
            uploadBytes = 17_000, uploadFormat = "m4a", mtStart = 950, mtEnd = 2_300, mtModel = "claude-sonnet-5-5", costUsd = 0.0021),
    )

    @Test
    fun `a saved session comes back the same`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        store.save(SessionRecord(1_700_000_000_000, 1_700_000_100_000, listOf(line)))
        val back = store.latest(Long.MAX_VALUE)!!
        assertEquals(listOf(line), back.entries)
        assertEquals(1_700_000_000_000, back.started)
        assertEquals(1, store.list().size)
        assertEquals(2_290L, back.entries[0].timing!!.totalMs)
    }

    @Test
    fun `an old session is not restored but is listed`() {
        val dir = tmp.newFolder("sessions")
        val store = TranscriptStore(dir, tmp.newFolder("transcripts"))
        store.save(SessionRecord(1_700_000_000_000, 1_700_000_100_000, listOf(line)))
        dir.listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L) }
        assertNull(store.latest(60 * 60 * 1000L))
        assertEquals(1, store.list().size)
    }

    @Test
    fun `transcripts from before 3_3 are listed`() {
        val legacy = tmp.newFolder("transcripts")
        File(legacy, "2026-05-01_13-05.txt").writeText("[13:05:10]\nGood morning\n(Malay) Selamat pagi\n\n[13:05:20]\nHello\n\n")
        val list = TranscriptStore(tmp.newFolder("sessions"), legacy).list()
        assertEquals(1, list.size)
        assertEquals(2, list[0].lines)
        assertEquals("Good morning", list[0].preview)
    }

    @Test
    fun `a cleared transcript is not brought back`() {
        val store = TranscriptStore(tmp.newFolder("sessions"), tmp.newFolder("transcripts"))
        store.save(SessionRecord(1_700_000_000_000, 1_700_000_100_000, listOf(line)))
        store.markCleared(1_700_000_200_000)
        assertNull(store.latest(Long.MAX_VALUE))
        assertEquals(1, store.list().size)
    }
}

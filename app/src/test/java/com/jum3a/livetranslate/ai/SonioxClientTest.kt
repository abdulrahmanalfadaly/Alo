package com.jum3a.livetranslate.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonioxClientTest {
    @Test
    fun `the settings sent first ask for 16 kHz PCM, language hints, endpoints and the listener's notes`() {
        val c = SonioxClient.config(language = "ms", notes = " Ustaz Ahmad ", endpointDelayMs = 100)
        assertEquals("stt-rt-v6", c.getString("model"))
        assertEquals("pcm_s16le", c.getString("audio_format"))
        assertEquals(16_000, c.getInt("sample_rate"))
        assertEquals(1, c.getInt("num_channels"))
        assertEquals("ms", c.getJSONArray("language_hints").getString(0))
        assertTrue(c.getBoolean("enable_endpoint_detection"))
        assertTrue(c.getBoolean("enable_language_identification"))
        assertEquals(500, c.getInt("max_endpoint_delay_ms")) // kept within Soniox's 500–3000
        assertEquals("Ustaz Ahmad", c.getJSONObject("context").getString("text"))
        // The key goes in the connection's header, never in the settings.
        assertFalse(c.has("api_key"))

        val auto = SonioxClient.config(language = null, notes = "", endpointDelayMs = 1000)
        assertFalse(auto.has("language_hints"))
        assertFalse(auto.has("context"))
    }

    @Test
    fun `tokens are read with their times, language and whether they are final`() {
        val arr = JSONArray()
            .put(JSONObject().put("text", "Hel").put("start_ms", 100).put("end_ms", 200).put("is_final", true).put("language", "en"))
            .put(JSONObject().put("text", "<end>").put("is_final", true))
            .put(JSONObject().put("text", " lo").put("start_ms", 200).put("end_ms", 300).put("is_final", false))
        val t = SonioxClient.parseTokens(arr)
        assertEquals(listOf("Hel", "<end>", " lo"), t.map { it.text })
        assertEquals(100L, t[0].startMs)
        assertEquals(300L, t[2].endMs)
        assertEquals(listOf(true, true, false), t.map { it.isFinal })
        assertEquals("en", t[0].language)
        assertNull(t[2].language)
        assertTrue(t[1].isMarker)
        assertFalse(t[0].isMarker)
    }
}

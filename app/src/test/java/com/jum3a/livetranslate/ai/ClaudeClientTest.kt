package com.jum3a.livetranslate.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ClaudeClientTest {

    @Test
    fun `request caches the instructions and the last finished block only`() {
        val body = ClaudeClient.body(
            "claude-opus-5-5", "You are a live interpreter.", listOf("Block 1", "", "Block 2"), "New speech: hello", "low", true,
        )
        assertEquals("claude-opus-5-5", body.getString("model"))
        assertEquals("low", body.getJSONObject("output_config").getString("effort"))
        assertEquals("default", body.getString("fallbacks"))
        assertTrue(body.getInt("max_tokens") > 0)

        val system = body.getJSONArray("system").getJSONObject(0)
        assertEquals("You are a live interpreter.", system.getString("text"))
        assertEquals("ephemeral", system.getJSONObject("cache_control").getString("type"))

        val messages = body.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        val content = messages.getJSONObject(0).getJSONArray("content")
        assertEquals(3, content.length()) // the blank block is dropped
        assertEquals("Block 1", content.getJSONObject(0).getString("text"))
        assertFalse(content.getJSONObject(0).has("cache_control"))
        assertEquals("Block 2", content.getJSONObject(1).getString("text"))
        assertTrue(content.getJSONObject(1).has("cache_control"))
        assertEquals("New speech: hello", content.getJSONObject(2).getString("text"))
        assertFalse(content.getJSONObject(2).has("cache_control"))
        for (i in 0 until content.length()) assertEquals("text", content.getJSONObject(i).getString("type"))
    }

    @Test
    fun `no fallback field for models without server fallback`() {
        val body = ClaudeClient.body("claude-haiku-5-5", "s", emptyList(), "f", "low", ClaudeClient.hasServerFallback("claude-haiku-5-5"))
        assertFalse(body.has("fallbacks"))
        assertEquals(1, body.getJSONArray("messages").getJSONObject(0).getJSONArray("content").length())
        assertTrue(ClaudeClient.hasServerFallback("claude-opus-5-5"))
        assertTrue(ClaudeClient.hasServerFallback("claude-sonnet-5-5"))
    }

    @Test
    fun `reply text skips thinking and fallback blocks and reads token counts`() {
        val reply = ClaudeClient.parseReply(
            """
            {"type":"message","stop_reason":"end_turn","content":[
              {"type":"thinking","thinking":"","signature":"x"},
              {"type":"fallback","from":{"model":"a"},"to":{"model":"b"}},
              {"type":"text","text":"<new>Hello</new>"},
              {"type":"text","text":" world"}],
             "usage":{"input_tokens":12,"output_tokens":7,"cache_read_input_tokens":900,"cache_creation_input_tokens":null}}
            """.trimIndent(),
        )
        assertEquals("<new>Hello</new> world", reply.text)
        assertEquals(12L, reply.inputTokens)
        assertEquals(7L, reply.outputTokens)
        assertEquals(900L, reply.cacheReadTokens)
        assertEquals(0L, reply.cacheWriteTokens)
    }

    @Test
    fun `a refusal is reported as REFUSED`() {
        try {
            ClaudeClient.parseReply("""{"stop_reason":"refusal","content":[],"usage":{}}""")
            fail("expected a refusal")
        } catch (e: ClaudeException) {
            assertEquals(ClaudeException.Kind.REFUSED, e.kind)
        }
    }

    @Test
    fun `HTTP errors map to what the translator acts on`() {
        val body = """{"type":"error","error":{"type":"invalid_request_error","message":"max_tokens: too big"}}"""
        assertEquals(ClaudeException.Kind.AUTH, ClaudeClient.errorFor(401, body).kind)
        assertEquals(ClaudeException.Kind.AUTH, ClaudeClient.errorFor(403, body).kind)
        assertEquals(ClaudeException.Kind.RATE_LIMIT, ClaudeClient.errorFor(429, body).kind)
        assertEquals(ClaudeException.Kind.MODEL, ClaudeClient.errorFor(404, body).kind)
        assertEquals(ClaudeException.Kind.BUSY, ClaudeClient.errorFor(529, body).kind)
        assertEquals(ClaudeException.Kind.BUSY, ClaudeClient.errorFor(500, "not json").kind)
        val bad = ClaudeClient.errorFor(400, body)
        assertEquals(ClaudeException.Kind.OTHER, bad.kind)
        assertEquals("max_tokens: too big", bad.message)
        assertEquals("HTTP 418", ClaudeClient.errorFor(418, "").message)
    }
}

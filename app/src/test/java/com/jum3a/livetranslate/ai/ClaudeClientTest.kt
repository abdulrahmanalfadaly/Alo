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
        assertTrue(ClaudeClient.hasServerFallback("claude-opus-5-6"))
        assertTrue(ClaudeClient.hasServerFallback("claude-sonnet-5-6"))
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

    private fun events(vararg data: String) = data.flatMap { listOf("event: x", "data: $it", "") }

    private fun read(lines: List<String>, seen: MutableList<String> = mutableListOf()): ClaudeBackend.Reply {
        val r = StreamReader { seen += it }
        for (l in lines) {
            r.line(l)
            if (r.done) break
        }
        return r.reply()
    }

    @Test
    fun `a streamed reply is shown as it arrives and counted at the end`() {
        val seen = mutableListOf<String>()
        val reply = read(
            events(
                """{"type":"message_start","message":{"model":"claude-sonnet-5-5","usage":{"input_tokens":30,"cache_read_input_tokens":900,"cache_creation_input_tokens":12,"output_tokens":1}}}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"abc"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"ping"}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"<new>Good "}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"morning.</new>"}}""",
                """{"type":"content_block_stop","index":1}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":42}}""",
                """{"type":"message_stop"}""",
            ),
            seen,
        )
        assertEquals(listOf("<new>Good ", "<new>Good morning.</new>"), seen)
        assertEquals("<new>Good morning.</new>", reply.text)
        assertEquals("claude-sonnet-5-5", reply.model)
        assertEquals(30, reply.inputTokens)
        assertEquals(900, reply.cacheReadTokens)
        assertEquals(12, reply.cacheWriteTokens)
        assertEquals(42, reply.outputTokens)
    }

    @Test
    fun `after a fallback the reply goes on and names the model that finished it`() {
        val reply = read(
            events(
                """{"type":"message_start","message":{"model":"claude-opus-5-5","usage":{"input_tokens":10,"output_tokens":1}}}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"<new>Part one, "}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"fallback","from":{"model":"claude-opus-5-5"},"to":{"model":"claude-opus-4-8"},"trigger":{"type":"refusal","category":null}}}""",
                """{"type":"content_block_stop","index":1}""",
                """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":2,"delta":{"type":"text_delta","text":"part two.</new>"}}""",
                """{"type":"content_block_stop","index":2}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":11,"output_tokens":20}}""",
                """{"type":"message_stop"}""",
            ),
        )
        assertEquals("<new>Part one, part two.</new>", reply.text)
        assertEquals("claude-opus-4-8", reply.model)
        assertEquals(11, reply.inputTokens)
    }

    @Test
    fun `a refusal, an error event or a cut-off stream is an error`() {
        fun kind(lines: List<String>) = try {
            read(lines)
            fail("expected an error")
            null
        } catch (e: ClaudeException) {
            e.kind
        }
        val start = """{"type":"message_start","message":{"model":"claude-opus-5-5","usage":{"input_tokens":10}}}"""
        assertEquals(
            ClaudeException.Kind.REFUSED,
            kind(events(start, """{"type":"message_delta","delta":{"stop_reason":"refusal"}}""", """{"type":"message_stop"}""")),
        )
        assertEquals(
            ClaudeException.Kind.BUSY,
            kind(events(start, """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")),
        )
        assertEquals(
            ClaudeException.Kind.NETWORK,
            kind(events(start, """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"<new>Hal"}}""")),
        )
    }

    @Test
    fun `a streamed request asks for a stream`() {
        assertTrue(ClaudeClient.body("claude-haiku-5-5", "s", emptyList(), "f", "low", false, stream = true).getBoolean("stream"))
        assertFalse(ClaudeClient.body("claude-haiku-5-5", "s", emptyList(), "f", "low", false).has("stream"))
    }
}

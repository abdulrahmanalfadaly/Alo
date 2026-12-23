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

    @Test
    fun `after a fallback every model that ran is billed at its own price`() {
        val usage = ClaudeClient.usageFromBody(
            """{"model":"claude-sonnet-5","stop_reason":"end_turn","content":[],
             "usage":{"input_tokens":400,"output_tokens":200,"iterations":[
               {"type":"message","model":"claude-sonnet-5-6","input_tokens":500,"output_tokens":50,"cache_read_input_tokens":1000,"cache_creation_input_tokens":0},
               {"type":"fallback_message","model":"claude-sonnet-5","input_tokens":400,"output_tokens":200,"cache_read_input_tokens":0,"cache_creation_input_tokens":100}]}}""",
            "claude-sonnet-5-6",
        )
        assertEquals(listOf("claude-sonnet-5-6", "claude-sonnet-5"), usage.map { it.model })
        // Sonnet 5.6: $2 in, $0.10 cache read, $10 out. Sonnet 5: $2 in, $2.50 cache write, $10 out.
        assertEquals((500 * 2.0 + 1000 * 0.10 + 50 * 10.0) / 1e6, usage[0].costUsd, 1e-12)
        assertEquals((400 * 2.0 + 100 * 2.5 + 200 * 10.0) / 1e6, usage[1].costUsd, 1e-12)
    }

    @Test
    fun `a refused answer is still counted, since Claude may bill it`() {
        val body = """{"model":"claude-opus-5-6","stop_reason":"refusal","content":[],"usage":{"input_tokens":300,"output_tokens":20}}"""
        val usage = ClaudeClient.usageFromBody(body, "claude-opus-5-6").single()
        assertEquals(300, usage.inputTokens)
        assertEquals((300 * 4.0 + 20 * 20.0) / 1e6, usage.costUsd, 1e-12)
        assertTrue(ClaudeClient.usageFromBody("not json", "claude-opus-5-6").isEmpty())
    }

    @Test
    fun `a stream counts what it reported, also when it is cut off or refused`() {
        val start = """{"type":"message_start","message":{"model":"claude-sonnet-5-6","usage":{"input_tokens":40,"cache_read_input_tokens":2000,"cache_creation_input_tokens":300,"output_tokens":1}}}"""
        // Nothing arrived yet: nothing known to count.
        assertTrue(StreamReader {}.spent("claude-sonnet-5-6").isEmpty())

        val cut = StreamReader {}
        events(start, """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"<new>Hal"}}""").forEach(cut::line)
        val partial = cut.spent("claude-sonnet-5-6", cutOff = true).single()
        assertTrue(partial.cutOff)
        assertEquals(2000, partial.cacheReadTokens)
        assertEquals(300, partial.cacheWriteTokens)

        val refused = StreamReader {}
        events(
            start,
            """{"type":"message_delta","delta":{"stop_reason":"refusal"},"usage":{"output_tokens":15}}""",
            """{"type":"message_stop"}""",
        ).forEach(refused::line)
        val billed = refused.spent("claude-sonnet-5-6").single()
        assertEquals(15, billed.outputTokens)
        assertEquals((40 * 2.0 + 2000 * 0.10 + 300 * 2.5 + 15 * 10.0) / 1e6, billed.costUsd, 1e-12)
    }

    @Test
    fun `a streamed fallback reads every attempt from the closing event`() {
        val r = StreamReader {}
        events(
            """{"type":"message_start","message":{"model":"claude-opus-5-6","usage":{"input_tokens":10,"output_tokens":1}}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":11,"output_tokens":20,"iterations":[
              {"type":"message","model":"claude-opus-5-6","input_tokens":10,"output_tokens":5},
              {"type":"fallback_message","model":"claude-opus-4-8","input_tokens":11,"output_tokens":20}]}}""".replace("\n", "").replace(Regex("\\s+"), " "),
            """{"type":"message_stop"}""",
        ).forEach(r::line)
        assertEquals(listOf("claude-opus-5-6", "claude-opus-4-8"), r.spent("claude-opus-5-6").map { it.model })
    }
}

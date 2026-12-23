package com.jum3a.livetranslate.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageTest {
    @Test
    fun `Claude cost counts cache reads and writes at their own price`() {
        // Sonnet 5.5: $2 input, $2.5 cache write, $0.10 cache read, $10 output per million tokens.
        val cost = Prices.claudeCost("claude-sonnet-5-5", input = 1_000, cacheWrite = 2_000, cacheRead = 10_000, output = 500)
        assertEquals(0.002 + 0.005 + 0.001 + 0.005, cost, 1e-9)
    }

    @Test
    fun `the 5_6 models cost the same as 5_5`() {
        for ((new, old) in listOf("claude-sonnet-5-6" to "claude-sonnet-5-5", "claude-opus-5-6" to "claude-opus-5-5")) {
            assertEquals(
                Prices.claudeCost(old, input = 1_000, cacheWrite = 2_000, cacheRead = 10_000, output = 500),
                Prices.claudeCost(new, input = 1_000, cacheWrite = 2_000, cacheRead = 10_000, output = 500),
                1e-12,
            )
        }
    }

    @Test
    fun `Haiku costs more past 100K tokens of prompt`() {
        val small = Prices.claudeCost("claude-haiku-5-5", input = 50_000, cacheWrite = 0, cacheRead = 0, output = 0)
        val large = Prices.claudeCost("claude-haiku-5-5", input = 150_000, cacheWrite = 0, cacheRead = 0, output = 0)
        assertEquals(0.005, small, 1e-9)
        assertEquals(0.075, large, 1e-9)
    }

    @Test
    fun `Groq models have no price and totals add up per model`() {
        var t = UsageTotals()
        t = t.add(CallUsage("whisper-large-v3", audioMs = 60_000))
        t = t.add(CallUsage("claude-opus-5-5", inputTokens = 1_000, outputTokens = 100, costUsd = 0.006))
        t = t.add(CallUsage("claude-opus-5-5", inputTokens = 1_000, outputTokens = 100, costUsd = 0.006))
        assertEquals(3L, t.calls)
        assertEquals(0.012, t.cost, 1e-9)
        assertEquals(60_000L, t.audioMs)
        assertEquals(t, UsageTotals.fromJson(t.toJson().toString()))
        assertEquals(0.0, Prices.claudeCost("openai/gpt-oss-120b", 1_000, 0, 0, 1_000), 0.0)
    }

    @Test
    fun `labels are short`() {
        assertEquals("Sonnet", UsageMeter.shortModel("claude-sonnet-5-5"))
        assertEquals("whisper-v3", UsageMeter.shortModel("whisper-large-v3"))
        assertEquals("llama-3.3-70b", UsageMeter.shortModel("llama-3.3-70b-versatile"))
        assertEquals("$0.0042", UsageMeter.money(0.0042))
        assertTrue(UsageMeter.minutes(150_000) == "2 min")
    }

    @Test
    fun `cut-off requests are counted and kept`() {
        var t = UsageTotals()
        t = t.add(CallUsage("claude-sonnet-5-6", cutOff = true))
        t = t.add(CallUsage("claude-sonnet-5-6", inputTokens = 10, costUsd = 0.001))
        assertEquals(1L, t.cutOff)
        assertEquals(2L, t.calls)
        assertEquals(t, UsageTotals.fromJson(t.toJson().toString()))
        // Totals saved by older versions have no cut-off count.
        assertEquals(0L, UsageTotals.fromJson("""{"claude-opus-5-5":{"calls":3,"cost":0.5}}""").cutOff)
    }
}

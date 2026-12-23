package com.jum3a.livetranslate.ai

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorTest {
    private class Call(val model: String, val system: String, val user: String, val format: JSONObject?)

    /** Plays back scripted replies; a reply may throw to simulate a Groq error. */
    private class FakeBackend(vararg replies: (Call) -> String) : ChatBackend {
        private val queue = replies.toMutableList()
        val calls = mutableListOf<Call>()
        override suspend fun chat(
            apiKey: String, model: String, system: String, user: String,
            temperature: Double, maxTokens: Int, responseFormat: JSONObject?,
        ): String {
            val call = Call(model, system, user, responseFormat)
            calls += call
            return queue.removeAt(0)(call)
        }
    }

    private val models = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.3-70b-versatile")

    private fun request(targets: List<String> = listOf("English"), carry: String = "", finish: Boolean = false) =
        Translator.Request(
            setting = "Friday khutbah",
            summary = "Topic: trust (amanah).",
            previous = listOf(Translator.Turn("Amanah ialah tanggungjawab.", "Trust is a responsibility.", "الأمانة مسؤولية.")),
            carry = carry,
            speech = "Rasulullah SAW bersabda tidak ada iman bagi orang yang tidak ada amanah padanya dan tidak ada",
            from = "Malay",
            targets = targets,
            finish = finish,
        )

    private fun translator(backend: FakeBackend) = Translator(backend, sleep = {})

    @Test
    fun `complete sentences are translated and the unfinished tail is held back`() = runBlocking {
        val backend = FakeBackend({
            """{"source":"Rasulullah SAW bersabda: Tidak ada iman bagi orang yang tidak amanah.","translation":"The Prophet ﷺ said: There is no faith for one who is not trustworthy.","carry":"dan tidak ada"}"""
        })
        val r = translator(backend).translate("k", models, request())
        assertEquals("The Prophet ﷺ said: There is no faith for one who is not trustworthy.", r.text)
        assertNull(r.text2)
        assertEquals("dan tidak ada", r.carry)
        assertFalse(r.source.contains("dan tidak ada"))
        assertEquals("openai/gpt-oss-120b", r.model)
    }

    @Test
    fun `the request carries context, the held-back text and the target`() = runBlocking {
        val backend = FakeBackend({ """{"source":"x","translation":"y","carry":""}""" })
        translator(backend).translate("k", models, request(carry = "Sidang Jumaat sekalian,"))
        val user = backend.calls.single().user
        assertTrue(user.contains("NOTES: Topic: trust (amanah)."))
        assertTrue(user.contains("Trust is a responsibility."))
        assertTrue(user.contains("CARRY: Sidang Jumaat sekalian,"))
        assertTrue(user.contains("NEW: Rasulullah SAW bersabda"))
        assertTrue(user.contains("TO: English"))
        assertTrue(user.contains("FROM: Malay"))
        assertTrue(user.contains("FINISH: no"))
    }

    @Test
    fun `the fixed instructions are identical on every request so they can be cached`() = runBlocking {
        val reply: (Call) -> String = { """{"source":"x","translation":"ص","carry":""}""" }
        val backend = FakeBackend(reply, reply)
        val t = translator(backend)
        t.translate("k", models, request(listOf("Arabic")))
        t.translate("k", models, request(listOf("Arabic"), carry = "lain"))
        assertSame(backend.calls[0].system, backend.calls[1].system)
        assertTrue(backend.calls[0].user != backend.calls[1].user)
    }

    @Test
    fun `one or two languages use a strict schema with the right keys`() = runBlocking {
        val backend = FakeBackend(
            { """{"source":"a","translation":"قال رسول الله ﷺ: لا إيمان لمن لا أمانة له.","carry":""}""" },
            { """{"source":"a","translation":"No faith without trust.","translation2":"لا إيمان لمن لا أمانة له.","carry":""}""" },
        )
        val t = translator(backend)
        val ar = t.translate("k", models, request(listOf("Arabic")))
        assertNull(ar.text2)
        assertTrue(ar.text!!.contains("رسول الله"))
        val both = t.translate("k", models, request(listOf("English", "Arabic")))
        assertEquals("No faith without trust.", both.text)
        assertEquals("لا إيمان لمن لا أمانة له.", both.text2)

        val arSchema = backend.calls[0].format!!.getJSONObject("json_schema")
        assertTrue(arSchema.getBoolean("strict"))
        val arKeys = arSchema.getJSONObject("schema").getJSONArray("required").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("source", "translation", "carry"), arKeys)
        val bothKeys = backend.calls[1].format!!.getJSONObject("json_schema").getJSONObject("schema").getJSONArray("required")
            .let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("source", "translation", "translation2", "carry"), bothKeys)
    }

    @Test
    fun `finish means nothing is held back`() = runBlocking {
        val backend = FakeBackend({ """{"source":"a","translation":"b","carry":"should be ignored"}""" })
        val r = translator(backend).translate("k", models, request(finish = true))
        assertEquals("", r.carry)
        assertTrue(backend.calls.single().user.contains("FINISH: yes"))
    }

    @Test
    fun `a too-long held-back tail is translated in full instead`() = runBlocking {
        val longTail = "kata ".repeat(60).trim()
        val backend = FakeBackend(
            { """{"source":"a","translation":"b","carry":"$longTail"}""" },
            { """{"source":"a $longTail","translation":"b and the rest","carry":""}""" },
        )
        val r = translator(backend).translate("k", models, request())
        assertEquals("b and the rest", r.text)
        assertEquals("", r.carry)
        assertTrue(backend.calls[1].user.contains("FINISH: yes"))
    }

    @Test
    fun `a model that rejects the schema gets plain JSON mode, and it is remembered`() = runBlocking {
        val ok: (Call) -> String = { """{"source":"a","translation":"b","carry":""}""" }
        val backend = FakeBackend(
            { throw GroqException(400, "response_format `json_schema` is not supported with this model", "invalid_request_error") },
            ok,
            ok,
        )
        val t = translator(backend)
        assertEquals("b", t.translate("k", models, request()).text)
        assertEquals("json_object", backend.calls[1].format!!.getString("type"))
        assertEquals("openai/gpt-oss-120b", backend.calls[1].model) // same model, not marked dead
        t.translate("k", models, request())
        assertEquals("json_object", backend.calls[2].format!!.getString("type"))
    }

    @Test
    fun `invalid JSON from the model is retried in a simpler format`() = runBlocking {
        val backend = FakeBackend(
            { throw GroqException(400, "Failed to generate JSON. Please adjust your prompt.", "json_validate_failed") },
            { """{"source":"a","translation":"b","carry":""}""" },
            { """{"source":"a","translation":"c","carry":""}""" },
        )
        val t = translator(backend)
        assertEquals("b", t.translate("k", models, request()).text)
        // A one-off validation failure doesn't stop the schema being used next time.
        t.translate("k", models, request())
        assertEquals("json_schema", backend.calls[2].format!!.getString("type"))
    }

    @Test
    fun `a rate-limited model hands over to the next one`() = runBlocking {
        val backend = FakeBackend(
            { throw GroqException(429, "Rate limit reached for tokens per day", "rate_limit_exceeded", 600.0) },
            { """{"source":"a","translation":"from the second model","carry":""}""" },
        )
        val r = translator(backend).translate("k", models, request())
        assertEquals("openai/gpt-oss-20b", r.model)
        assertEquals("from the second model", r.text)
    }

    @Test
    fun `models without schema support use JSON mode`() = runBlocking {
        val backend = FakeBackend({ """{"source":"a","translation":"b","carry":""}""" })
        translator(backend).translate("k", listOf("llama-3.3-70b-versatile"), request())
        assertEquals("json_object", backend.calls.single().format!!.getString("type"))
    }

    @Test
    fun `a plain-text answer is used as the translation`() = runBlocking {
        val backend = FakeBackend({ "Translation: The Prophet said there is no faith without trust." })
        val r = translator(backend).translate("k", models, request())
        assertEquals("The Prophet said there is no faith without trust.", r.text)
        assertEquals("", r.carry)
    }

    @Test
    fun `noise gives an empty result`() = runBlocking {
        val backend = FakeBackend({ """{"source":"","translation":"","carry":""}""" })
        assertTrue(translator(backend).translate("k", models, request()).isEmpty)
    }

    private class FakeClaude(vararg replies: () -> String) : ClaudeBackend {
        private val queue = replies.toMutableList()
        val systems = mutableListOf<String>()
        val cached = mutableListOf<String>()
        val fresh = mutableListOf<String>()
        val efforts = mutableListOf<String>()
        var calls = 0
        override suspend fun complete(
            apiKey: String, model: String, system: String, cached: List<String>, fresh: String, effort: String, timeoutMs: Long,
            onText: ((String) -> Unit)?,
        ): ClaudeBackend.Reply {
            calls++
            systems += system
            efforts += effort
            this.cached += cached.joinToString("")
            this.fresh += fresh
            val text = queue.removeAt(0)()
            // Streams the reply a few characters at a time, like the real API.
            if (onText != null) for (end in 5..text.length step 5) onText(text.substring(0, end))
            onText?.invoke(text)
            return ClaudeBackend.Reply(text)
        }
        override suspend fun checkKey(apiKey: String) = Unit
    }

    private val choice = Translator.ClaudeChoice("sk-ant-test", "claude-opus-5-5")

    @Test
    fun `the cached part stays the same from piece to piece, whatever language was detected`() = runBlocking {
        val claude = FakeClaude({ "<new>a</new>" }, { "<new>b</new>" }, { "<new>c</new>" })
        val t = Translator(FakeBackend(), claude, sleep = {})
        val history = (1..23).map { Translator.Turn("Ayat $it.", "Line $it.", null) }
        // Whisper guessed a different language for each piece.
        for ((n, lang) in listOf(23 to "Malay", 24 to "English", 25 to "Arabic")) {
            val h = history + (24..n).map { Translator.Turn("Ayat $it.", "Line $it.", null) }
            t.translate("k", models, request().copy(history = h.take(n), from = lang, fromChosen = false), choice)
        }
        assertEquals(1, claude.systems.distinct().size)
        assertTrue(!claude.systems.first().contains("Malay"))
        assertEquals(1, claude.cached.distinct().size) // lines 1-20, read from the cache every time
        assertTrue(claude.cached.first().contains("English: Line 20.") && !claude.cached.first().contains("Line 21."))
    }

    @Test
    fun `a language the user chose is in Claude's instructions`() = runBlocking {
        val claude = FakeClaude({ "x" })
        Translator(FakeBackend(), claude, sleep = {}).translate("k", models, request().copy(from = "Malay", fromChosen = true), choice)
        assertTrue(claude.systems.single().contains("speaking in Malay"))
    }

    @Test
    fun `Claude's words are shown while it writes, whole words only`() = runBlocking {
        val claude = FakeClaude({ "<previous>Fixed.</previous> <new>Good morning to you all.</new> <new2>صباح الخير للجميع.</new2>" })
        val seen = mutableListOf<Pair<String?, String?>>()
        val r = Translator(FakeBackend(), claude, sleep = {})
            .translate("k", models, request(targets = listOf("English", "Arabic")), choice) { a, b -> seen += a to b }
        assertEquals("Good morning to you all.", r.text)
        assertTrue(seen.size >= 3)
        assertEquals("Good morning to you all." to "صباح الخير للجميع.", seen.last())
        // Every step is whole words that grow, never a half word or a tag.
        for ((a, _) in seen) a?.let { assertTrue(it, "Good morning to you all.".startsWith(it) && !it.contains("<")) }
        assertTrue(seen.zipWithNext().all { (x, y) -> (y.first?.length ?: 0) >= (x.first?.length ?: 0) })
    }

    @Test
    fun `partial text stops at the last whole word and hides a half-written tag`() {
        val i = ClaudeInterpreter(FakeClaude())
        assertNull(i.partial("<previous>x</previous> <ne", "new"))
        assertNull(i.partial("<new>Goo", "new"))
        assertEquals("Good", i.partial("<new>Good mor", "new"))
        assertEquals("Good morning.", i.partial("<new>Good morning. </", "new"))
        assertEquals("Good morning.", i.partial("<new>Good morning.</new> <new2>صباح", "new"))
        assertNull(i.partial("<new>Good morning.</new> <new2>صباح", "new2"))
        assertNull(i.partial("<new>Good morning.</new>", "new2"))
    }

    @Test
    fun `with a Claude key, Claude translates and Groq is not called`() = runBlocking {
        val groq = FakeBackend()
        val claude = FakeClaude({ "<new>From Claude.</new>" })
        val t = Translator(groq, claude, sleep = {})
        val r = t.translate("k", models, request(), choice)
        assertEquals("From Claude.", r.text)
        assertEquals("", r.carry)
        assertEquals("claude-opus-5-5", r.model)
        assertTrue(groq.calls.isEmpty())
        assertNull(t.claudeProblem)
    }

    @Test
    fun `Claude gets a short prompt, the whole talk so far and the new speech`() = runBlocking {
        val claude = FakeClaude({ "x" })
        val history = (1..50).map { Translator.Turn("Ayat $it.", "Line $it.", null) }
        Translator(FakeBackend(), claude, sleep = {})
            .translate("k", models, request(carry = "Sidang Jumaat").copy(setting = "It is the Friday khutbah.", history = history), choice)
        assertTrue(claude.systems.single().contains("speaking in Malay"))
        assertTrue(claude.systems.single().contains("It is the Friday khutbah."))
        assertTrue(claude.systems.single().length < 800)
        assertTrue(claude.cached.single().contains("Said: Ayat 1.")) // whole talk while under 80 lines
        // Full blocks of ten lines are cached; the unfinished block goes with the new speech.
        assertTrue(claude.cached.single().contains("English: Line 40."))
        assertTrue(!claude.cached.single().contains("Line 41."))
        assertTrue(claude.fresh.single().contains("Said: Ayat 41."))
        assertTrue(claude.fresh.single().contains("English: Line 49."))
        assertTrue(!claude.cached.single().contains("Line 50.")) // the previous piece is sent separately
        assertTrue(claude.fresh.single().contains("Previous piece:\nSaid: Ayat 50.\nEnglish: Line 50."))
        assertTrue(claude.fresh.single().contains("Sidang Jumaat Rasulullah SAW bersabda"))
        assertTrue(claude.fresh.single().contains("<previous>"))
    }

    @Test
    fun `Claude translates at once and may rewrite the previous line`() = runBlocking {
        val claude = FakeClaude({
            "<previous>The Messenger of Allah ﷺ said there is no faith for one who has no trust.</previous>\n<new>And there is no religion for one who doesn't keep his promises.</new>"
        })
        val r = Translator(FakeBackend(), claude, sleep = {}).translate("k", models, request(), choice)
        assertEquals("And there is no religion for one who doesn't keep his promises.", r.text)
        assertEquals("The Messenger of Allah ﷺ said there is no faith for one who has no trust.", r.revised)
        assertEquals("", r.carry) // nothing is held back any more
        assertTrue(r.source.endsWith("dan tidak ada"))
    }

    @Test
    fun `Claude may fold the new speech into the previous line`() = runBlocking {
        val claude = FakeClaude({ "<previous>The whole sentence.</previous><new></new>" })
        val r = Translator(FakeBackend(), claude, sleep = {}).translate("k", models, request(), choice)
        assertTrue(r.isEmpty)
        assertTrue(r.revisesPrevious)
        assertTrue(r.source.isNotEmpty())
    }

    @Test
    fun `Claude's two translations are split`() = runBlocking {
        val claude = FakeClaude({ "<new>There is no faith without trust.</new>\n<new2>لا إيمان لمن لا أمانة له.</new2>" })
        val r = Translator(FakeBackend(), claude, sleep = {}).translate("k", models, request(listOf("English", "Arabic"), finish = true), choice)
        assertEquals("There is no faith without trust.", r.text)
        assertEquals("لا إيمان لمن لا أمانة له.", r.text2)
        assertTrue(claude.fresh.single().contains("<new2>Arabic translation</new2>"))
        assertTrue(!claude.fresh.single().contains("<previous>")) // a finishing retry doesn't rewrite other lines
    }

    private val history = listOf(Translator.Turn("Saya pergi ke", "I went to", null))

    @Test
    fun `Balanced keeps its instructions and low effort`() = runBlocking {
        val claude = FakeClaude({ "<new>the market.</new>" })
        Translator(FakeBackend(), claude, sleep = {}).translate("k", models, request().copy(history = history), choice)
        assertEquals("low", claude.efforts.single())
        assertTrue(claude.systems.single().contains("a few seconds at a time"))
        assertTrue(claude.systems.single().contains("[brackets]"))
        assertTrue(claude.fresh.single().contains("Do this only when it really helps the listener."))
        assertTrue(!claude.fresh.single().contains("right away"))
        assertTrue(!claude.fresh.single().contains("<wait/>"))
    }

    @Test
    fun `Fast translates part of a sentence at once and grows the previous line`() = runBlocking {
        val claude = FakeClaude({ "<previous>I went to the market</previous><new></new>" })
        val r = Translator(FakeBackend(), claude, sleep = {})
            .translate("k", models, request().copy(history = history, mode = ClaudeInterpreter.Mode.FAST), choice)
        assertEquals("low", claude.efforts.single())
        assertTrue(claude.systems.single().contains("the moment it arrives"))
        assertTrue(claude.fresh.single().contains("right away, even mid-sentence"))
        assertTrue(claude.fresh.single().contains("put the whole sentence there"))
        assertEquals("I went to the market", r.revised)
        assertTrue(r.isEmpty) // everything went into the previous line
        assertTrue(!r.waiting)
    }

    @Test
    fun `Accurate thinks harder and may wait for the rest of the thought`() = runBlocking {
        val longPiece = "Rasulullah SAW bersabda ".repeat(20).trim() // longer than a normal held-back tail
        val claude = FakeClaude({ "<wait/>" })
        val r = Translator(FakeBackend(), claude, sleep = {}).translate(
            "k", models, request().copy(speech = longPiece, history = history, mode = ClaudeInterpreter.Mode.ACCURATE), choice,
        )
        assertEquals("high", claude.efforts.single())
        assertTrue(claude.fresh.single().contains("<wait/>"))
        assertTrue(r.waiting)
        assertTrue(r.isEmpty)
        assertEquals(longPiece, r.carry)
        assertEquals(1, claude.calls) // a long held piece is not forced through a second request
    }

    @Test
    fun `Accurate waits only once`() = runBlocking {
        val claude = FakeClaude({ "<wait/>" })
        val r = Translator(FakeBackend(), claude, sleep = {}).translate(
            "k", models, request(carry = "Sidang Jumaat").copy(history = history, mode = ClaudeInterpreter.Mode.ACCURATE), choice,
        )
        assertTrue(!claude.fresh.single().contains("<wait/>"))
        assertTrue(!r.waiting)
        assertNull(r.text) // the stray tag is not shown as a translation
        assertEquals("", r.carry)
    }

    @Test
    fun `a rejected Claude key falls back to Groq and is not retried`() = runBlocking {
        val groqReply: (Call) -> String = { """{"source":"a","translation":"From Groq.","carry":""}""" }
        val groq = FakeBackend(groqReply, groqReply)
        val claude = FakeClaude({ throw ClaudeException(ClaudeException.Kind.AUTH, "Claude key rejected") })
        val t = Translator(groq, claude, sleep = {})
        assertEquals("From Groq.", t.translate("k", models, request(), choice).text)
        assertTrue(t.claudeProblem!!.contains("rejected"))
        t.translate("k", models, request(), choice)
        assertEquals(1, claude.calls) // not tried again with the same key
    }

    @Test
    fun `a declined passage goes to Groq without a warning`() = runBlocking {
        val groq = FakeBackend({ """{"source":"a","translation":"From Groq.","carry":""}""" })
        val claude = FakeClaude({ throw ClaudeException(ClaudeException.Kind.REFUSED, "declined") })
        val t = Translator(groq, claude, sleep = {})
        assertEquals("From Groq.", t.translate("k", models, request(), choice).text)
        assertNull(t.claudeProblem)
    }

    @Test
    fun `a refused or abandoned Claude request still goes into the usage meter`() = runBlocking {
        val groq = FakeBackend(
            { """{"source":"a","translation":"From Groq.","carry":""}""" },
            { """{"source":"b","translation":"From Groq too.","carry":""}""" },
        )
        val refused = ClaudeClient.usageOf("claude-opus-5-5", 1_000, 0, 0, 10)
        val claude = FakeClaude(
            { throw ClaudeException(ClaudeException.Kind.REFUSED, "declined").apply { spent = listOf(refused) } },
            {
                throw ClaudeException(ClaudeException.Kind.NETWORK, "Claude took too long to answer")
                    .apply { spent = listOf(com.jum3a.livetranslate.usage.CallUsage("claude-opus-5-5", cutOff = true)) }
            },
        )
        val counted = mutableListOf<com.jum3a.livetranslate.usage.CallUsage>()
        val t = Translator(groq, claude, sleep = {}).also { it.onUsage = { c -> counted += c } }
        t.translate("k", models, request(), choice)
        t.translate("k", models, request(), Translator.ClaudeChoice("sk-ant-test2", "claude-opus-5-5"))
        val claudeCalls = counted.filter { it.isClaude }
        assertEquals(2, claudeCalls.size)
        assertEquals(refused.costUsd, claudeCalls[0].costUsd, 1e-12)
        assertTrue(claudeCalls[1].cutOff)
    }

    @Test
    fun `a Claude answer is counted once, with every attempt it was billed for`() = runBlocking {
        val declined = ClaudeClient.usageOf("claude-sonnet-5-6", 500, 0, 0, 0)
        val answered = ClaudeClient.usageOf("claude-sonnet-5", 500, 0, 0, 40)
        val claude = object : ClaudeBackend {
            override suspend fun complete(
                apiKey: String, model: String, system: String, cached: List<String>, fresh: String, effort: String, timeoutMs: Long,
                onText: ((String) -> Unit)?,
            ) = ClaudeBackend.Reply("<new>Hello.</new>", 500, 0, 0, 40, "claude-sonnet-5", spent = listOf(declined, answered))
            override suspend fun checkKey(apiKey: String) = Unit
        }
        val counted = mutableListOf<com.jum3a.livetranslate.usage.CallUsage>()
        val t = Translator(FakeBackend(), claude, sleep = {}).also { it.onUsage = { c -> counted += c } }
        val r = t.translate("k", models, request(), Translator.ClaudeChoice("sk-ant-test", "claude-sonnet-5-6"))
        assertEquals(listOf("claude-sonnet-5-6", "claude-sonnet-5"), counted.map { it.model })
        assertEquals(declined.costUsd + answered.costUsd, r.usage!!.costUsd, 1e-12)
    }

    @Test
    fun `without a Claude key only Groq is used`() = runBlocking {
        val groq = FakeBackend({ """{"source":"a","translation":"From Groq.","carry":""}""" })
        val claude = FakeClaude()
        assertEquals("From Groq.", Translator(groq, claude, sleep = {}).translate("k", models, request(), null).text)
        assertEquals(0, claude.calls)
    }

    @Test
    fun `the running summary is produced from recent lines`() = runBlocking {
        val backend = FakeBackend({ "Topic: trust (amanah)\nPoints so far: faith needs trust\nNames: —\nTerms: amanah → trust / الأمانة" })
        val notes = translator(backend).summarize(
            "k", listOf("llama-3.1-8b-instant"), "Friday khutbah", "",
            listOf(Translator.Turn("Amanah ialah tanggungjawab.", "Trust is a responsibility.", null)),
        )
        assertTrue(notes!!.startsWith("Topic: trust"))
        assertTrue(backend.calls.single().user.contains("Trust is a responsibility."))
    }
}

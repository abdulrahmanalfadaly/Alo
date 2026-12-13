package com.jum3a.livetranslate.ai

import com.jum3a.livetranslate.settings.TalkType
import com.jum3a.livetranslate.settings.TargetLang
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Compares translation strategies on a sample khutbah with real Claude calls (costs a few cents).
 * Skipped unless ANTHROPIC_API_KEY is set. Results go to EVAL_OUT (a folder) or the temp folder.
 */
class ClaudeKhutbahEval {
    private val chunks = listOf(
        "segala puji bagi allah tuhan sekalian alam aku naik saksi bahawa tiada tuhan melainkan allah dan aku naik saksi bahawa nabi muhammad itu hamba dan rasul nya",
        "sidang jumaat yang dirahmati allah sekalian marilah kita sama sama meningkatkan ketakwaan kepada allah subhanahu wa taala dengan melaksanakan segala perintah nya dan menjauhi segala",
        "larangan nya mudah mudahan kita tergolong dalam golongan hamba nya yang beruntung di dunia dan di akhirat mimbar pada hari ini akan membicarakan khutbah yang bertajuk",
        "menghargai nikmat masa muslimin yang dirahmati allah masa adalah anugerah allah yang sangat berharga ia tidak boleh dibeli dengan wang ringgit dan apabila ia berlalu ia tidak akan",
        "kembali lagi buat selama lamanya oleh sebab itu allah bersumpah dengan masa di dalam al quran firman allah subhanahu wa taala dalam surah al asr ayat satu hingga tiga",
        "wal asri innal insaana lafi khusrin illallazina amanu wa amilus solihati wa tawa saubil haqqi wa tawa saubis sabr",
        "yang bermaksud demi masa sesungguhnya manusia itu benar benar berada dalam kerugian kecuali orang orang yang beriman dan beramal soleh serta saling berpesan pesan dengan kebenaran dan",
        "saling berpesan pesan dengan kesabaran sidang jumaat sekalian ayat ini menjelaskan bahawa manusia yang tidak menghargai masa akan rugi walaupun dia memiliki harta yang banyak",
        "rasul lullah saw telah bersabda dua nikmat yang ramai manusia tertipu padanya iaitu nikmat kesihatan dan masa lapang hadis riwayat al bukhari",
        "muslimin sekalian dalam dunia moden hari ini ramai di kalangan kita terutamanya golongan remaja yang menghabiskan masa berjam jam di hadapan telefon pintar dan media sosial tanpa",
        "matlamat yang jelas masa yang sepatutnya digunakan untuk menuntut ilmu beribadah dan berbakti kepada ibu bapa telah dibazirkan begitu sahaja perkara ini amat membimbangkan kerana",
        "generasi yang tidak tahu menghargai masa tidak akan mampu membina umat yang cemerlang dan berdaya saing mengakhiri khutbah ini mimbar ingin mengajak sidang jemaah sekalian untuk",
        "pertama merancang masa harian dengan baik dan tidak bertangguh dalam melakukan kebaikan kedua menjaga solat fardu pada awal waktu kerana ia melatih diri untuk berdisiplin dengan masa",
        "ketiga memanfaatkan masa lapang dengan perkara yang bermanfaat seperti membaca al quran menghadiri majlis ilmu dan menziarahi sanak saudara",
        "allahumma solli ala sayyidina muhammad wa ala alihi wa sohbihi ajmain ya allah kurniakanlah keampunan kepada kaum muslimin dan muslimat",
        "ya allah peliharalah kebawah duli yang maha mulia seri paduka baginda yang di pertuan agong dan raja permaisuri agong serta kurniakanlah negara kami keamanan dan kesejahteraan",
    )

    private val model = System.getenv("EVAL_MODEL") ?: "claude-opus-5-5"
    private val target = TargetLang.valueOf(System.getenv("EVAL_TARGET") ?: "ENGLISH")

    private class Cost {
        var input = 0L; var cacheRead = 0L; var cacheWrite = 0L; var output = 0L
        fun add(r: ClaudeBackend.Reply) { input += r.inputTokens; cacheRead += r.cacheReadTokens; cacheWrite += r.cacheWriteTokens; output += r.outputTokens }
        // Claude Opus 5.5 list prices per million tokens: input $4, cache write $5, cache read $0.20, output $20.
        fun dollars() = (input * 4.0 + cacheWrite * 5.0 + cacheRead * 0.2 + output * 20.0) / 1_000_000
        override fun toString() = "input $input, cache write $cacheWrite, cache read $cacheRead, output $output ≈ $" + "%.3f".format(dollars())
    }

    @Test
    fun `compare strategies on a sample khutbah`() = runBlocking {
        val key = System.getenv("ANTHROPIC_API_KEY")
        assumeTrue("Set ANTHROPIC_API_KEY to run the Claude evaluation", !key.isNullOrBlank())
        val out = File(System.getenv("EVAL_OUT") ?: System.getProperty("java.io.tmpdir")).apply { mkdirs() }
        val claude = ClaudeClient()

        val strategies = (System.getenv("EVAL_STRATEGIES") ?: "old,new-hold-low,new-all-low,new-hold-medium").split(',')
        for (name in strategies) {
            val report = StringBuilder("# $name — $model — ${target.name}\n\n")
            val cost = Cost()
            val turns = ArrayList<Translator.Turn>()
            var carry = ""
            val started = System.currentTimeMillis()
            for ((i, chunk) in chunks.withIndex()) {
                val last = i == chunks.lastIndex
                val r = try {
                    if (name == "old") {
                        oldStrategy(claude, key!!, turns, carry, chunk, last)
                    } else {
                        val interpreter = ClaudeInterpreter(claude).apply { onReply = { cost.add(it) } }
                        interpreter.interpret(
                            key!!, model, "the Friday khutbah (sermon) at a mosque in Malaysia", target, turns, carry, chunk,
                            holdBack = name.contains("hold") && !last,
                            effort = name.substringAfterLast('-'),
                        )
                    }
                } catch (e: Exception) {
                    report.append("[$i] FAILED: ${e.message}\n\n")
                    continue
                }
                report.append("[${i + 1}] ASR:  $chunk\n")
                r.english?.let { report.append("     EN:   $it\n") }
                r.arabic?.let { report.append("     AR:   $it\n") }
                if (r.carry.isNotBlank()) report.append("     held: ${r.carry}\n")
                report.append("\n")
                carry = r.carry
                if (!r.isEmpty) turns += Translator.Turn(r.malay, r.english, r.arabic)
            }
            report.append("time: ${(System.currentTimeMillis() - started) / 1000}s for ${chunks.size} chunks\n")
            if (name != "old") report.append("tokens: $cost\n")
            report.append("\nFULL ${if (target.arabic && !target.english) "ARABIC" else "ENGLISH"}:\n")
            report.append(turns.joinToString(" ") { (if (target.english) it.english else it.arabic).orEmpty() })
            File(out, "eval-$name-${target.name.lowercase()}.txt").writeText(report.toString())
            println(report)
        }
    }

    /** The approach in the app until now: structured JSON with carry, 3 previous lines, long prompt. */
    private suspend fun oldStrategy(
        claude: ClaudeClient, key: String, turns: List<Translator.Turn>, carry: String, chunk: String, last: Boolean,
    ): Translator.Result {
        val noGroq = object : ChatBackend {
            override suspend fun chat(apiKey: String, model: String, system: String, user: String, temperature: Double, maxTokens: Int, responseFormat: JSONObject?): String =
                throw java.io.IOException("Claude failed and Groq is not used in this evaluation")
        }
        val t = Translator(noGroq, sleep = {})
        val req = Translator.Request(TalkType.KHUTBAH.topic, "", turns.takeLast(3), carry, chunk, target, finish = last)
        val raw = claude.interpret(key, model, Translator.SYSTEM_PROMPT, t.userPrompt(req, json = true), t.schema(target))
        return t.parse(raw, req, model)
    }

    @Suppress("unused")
    private val keepOkHttp = OkHttpClient::class
}

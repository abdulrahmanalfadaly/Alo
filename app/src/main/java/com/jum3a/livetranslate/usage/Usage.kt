package com.jum3a.livetranslate.usage

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One AI request: who answered, the tokens it used and what it cost. */
data class CallUsage(
    val model: String,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    /** Seconds of audio, for speech recognition. */
    val audioMs: Long = 0,
    val costUsd: Double = 0.0,
    /** How long the request took. */
    val ms: Long = 0,
    /**
     * The request was abandoned or cut off (timeout, dropped connection) after Claude got it. Claude
     * may still bill it; the tokens above are only what arrived before it stopped, often none.
     */
    val cutOff: Boolean = false,
) {
    val isClaude: Boolean get() = model.startsWith("claude")
}

/**
 * Claude prices in US dollars per million tokens (platform.claude.com pricing, December 2026), and
 * Soniox per hour of audio. Groq is used on its free plan, so it is counted but has no price.
 */
object Prices {
    class Rate(val input: Double, val cacheWrite: Double, val cacheRead: Double, val output: Double)

    fun claude(model: String, promptTokens: Long): Rate? = when {
        model.startsWith("claude-opus-5-6") || model.startsWith("claude-opus-5-5") -> Rate(4.0, 5.0, 0.20, 20.0)
        model.startsWith("claude-sonnet-5-6") || model.startsWith("claude-sonnet-5-5") -> Rate(2.0, 2.5, 0.10, 10.0)
        model.startsWith("claude-haiku-5-5") ->
            if (promptTokens > 100_000) Rate(0.50, 0.625, 0.05, 2.50) else Rate(0.10, 0.125, 0.01, 0.50)
        // Models a refused passage can fall back to.
        model.startsWith("claude-opus-5") || model.startsWith("claude-opus-4") -> Rate(5.0, 6.25, 0.50, 25.0)
        model.startsWith("claude-sonnet-5") -> Rate(2.0, 2.5, 0.20, 10.0)
        model.startsWith("claude-fable-5-2") -> Rate(8.0, 10.0, 0.20, 40.0)
        model.startsWith("claude-fable-5-1") -> Rate(10.0, 12.5, 0.25, 50.0)
        model.startsWith("claude-fable") -> Rate(10.0, 12.5, 1.0, 50.0)
        else -> null
    }

    /** Soniox real-time recognition: US$0.12 per hour of audio streamed (soniox.com/pricing, December 2026). */
    const val SONIOX_PER_HOUR = 0.12

    fun sonioxCost(audioMs: Long): Double = audioMs / 3_600_000.0 * SONIOX_PER_HOUR

    /** Cost of one Claude reply. [input] excludes cached tokens, as the API reports it. */
    fun claudeCost(model: String, input: Long, cacheWrite: Long, cacheRead: Long, output: Long): Double {
        val r = claude(model, input + cacheWrite + cacheRead) ?: return 0.0
        return (input * r.input + cacheWrite * r.cacheWrite + cacheRead * r.cacheRead + output * r.output) / 1_000_000.0
    }
}

/** Totals for one model. */
data class ModelUse(
    val calls: Long = 0,
    val input: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
    val output: Long = 0,
    val audioMs: Long = 0,
    val cost: Double = 0.0,
    /** Requests that were cut off: their cost is at most partly in [cost]. */
    val cutOff: Long = 0,
) {
    operator fun plus(o: ModelUse) = ModelUse(
        calls + o.calls, input + o.input, cacheRead + o.cacheRead, cacheWrite + o.cacheWrite,
        output + o.output, audioMs + o.audioMs, cost + o.cost, cutOff + o.cutOff,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("calls", calls).put("in", input).put("cr", cacheRead).put("cw", cacheWrite)
        .put("out", output).put("audioMs", audioMs).put("cost", cost).put("cut", cutOff)

    companion object {
        fun of(c: CallUsage) = ModelUse(
            1, c.inputTokens, c.cacheReadTokens, c.cacheWriteTokens, c.outputTokens, c.audioMs, c.costUsd,
            if (c.cutOff) 1 else 0,
        )

        fun fromJson(j: JSONObject) = ModelUse(
            j.optLong("calls"), j.optLong("in"), j.optLong("cr"), j.optLong("cw"),
            j.optLong("out"), j.optLong("audioMs"), j.optDouble("cost", 0.0), j.optLong("cut"),
        )
    }
}

/** Usage over some period, per model. */
data class UsageTotals(val models: Map<String, ModelUse> = emptyMap()) {
    val cost: Double get() = models.values.sumOf { it.cost }
    val audioMs: Long get() = models.values.sumOf { it.audioMs }
    val calls: Long get() = models.values.sumOf { it.calls }
    val cutOff: Long get() = models.values.sumOf { it.cutOff }
    val isEmpty: Boolean get() = models.isEmpty()

    fun add(c: CallUsage): UsageTotals =
        UsageTotals(models + (c.model to ((models[c.model] ?: ModelUse()) + ModelUse.of(c))))

    fun toJson(): JSONObject = JSONObject().apply { models.forEach { (m, u) -> put(m, u.toJson()) } }

    companion object {
        fun fromJson(text: String?): UsageTotals {
            if (text.isNullOrBlank()) return UsageTotals()
            return runCatching {
                val j = JSONObject(text)
                UsageTotals(j.keys().asSequence().associateWith { ModelUse.fromJson(j.getJSONObject(it)) })
            }.getOrDefault(UsageTotals())
        }
    }
}

/** What Groq's rate-limit headers said on the last answer for one model (requests per day, tokens per minute). */
data class GroqLimit(
    val requestsLeft: Long?,
    val requestsLimit: Long?,
    val tokensLeft: Long?,
    val tokensLimit: Long?,
    val at: Long,
)

/**
 * Counts every AI request: this session (since the transcript was last cleared), today, this month
 * and all time. Kept on the phone only, so it knows nothing of what the same Claude key spent before
 * Version 3.3 (when counting began), on another phone or in other apps. Claude's own bill is the
 * Claude Console's ([BILLING_URL]).
 */
class UsageMeter(context: Context?) {
    private val prefs = context?.getSharedPreferences("usage", Context.MODE_PRIVATE)
    private val lock = Any()

    private val _session = MutableStateFlow(UsageTotals())
    val session: StateFlow<UsageTotals> = _session.asStateFlow()

    private val _limits = MutableStateFlow<Map<String, GroqLimit>>(emptyMap())
    val groqLimits: StateFlow<Map<String, GroqLimit>> = _limits.asStateFlow()

    /** Bumped on every change, so screens showing today/month/all time refresh. */
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun record(c: CallUsage) {
        synchronized(lock) {
            _session.value = _session.value.add(c)
            val p = prefs ?: return@synchronized
            val now = Date()
            val day = DAY.get()!!.format(now)
            val month = day.take(7)
            val dayTotals = if (p.getString("day", null) == day) UsageTotals.fromJson(p.getString("dayData", null)) else UsageTotals()
            val monthTotals = if (p.getString("month", null) == month) UsageTotals.fromJson(p.getString("monthData", null)) else UsageTotals()
            val all = UsageTotals.fromJson(p.getString("all", null))
            p.edit()
                .putString("day", day).putString("dayData", dayTotals.add(c).toJson().toString())
                .putString("month", month).putString("monthData", monthTotals.add(c).toJson().toString())
                .putString("all", all.add(c).toJson().toString())
                .apply()
        }
        _version.value++
    }

    fun resetSession() {
        _session.value = UsageTotals()
        _version.value++
    }

    fun today(): UsageTotals = period("day", "dayData", DAY.get()!!.format(Date()))
    fun month(): UsageTotals = period("month", "monthData", DAY.get()!!.format(Date()).take(7))
    fun allTime(): UsageTotals = UsageTotals.fromJson(prefs?.getString("all", null))

    private fun period(key: String, data: String, current: String): UsageTotals {
        val p = prefs ?: return UsageTotals()
        return if (p.getString(key, null) == current) UsageTotals.fromJson(p.getString(data, null)) else UsageTotals()
    }

    fun recordLimit(model: String, limit: GroqLimit) {
        _limits.value = _limits.value + (model to limit)
    }

    companion object {
        /** Where the Claude key's real balance and spending are. */
        const val BILLING_URL = "https://platform.claude.com/settings/billing"

        private val DAY = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }

        /** "$0.0042", "$0.42", "$12.30". */
        fun money(usd: Double): String = when {
            usd <= 0.0 -> "$0"
            usd < 0.01 -> String.format(Locale.US, "$%.4f", usd)
            usd < 10 -> String.format(Locale.US, "$%.2f", usd)
            else -> String.format(Locale.US, "$%.1f", usd)
        }

        /** "45 s", "38 min", "2.4 h". */
        fun minutes(ms: Long): String = when {
            ms < 60_000 -> "${ms / 1000} s"
            ms < 3_600_000 -> "${ms / 60_000} min"
            else -> String.format(Locale.US, "%.1f h", ms / 3_600_000.0)
        }

        /** "12K", "1.2M". */
        fun tokens(n: Long): String = when {
            n < 1_000 -> "$n"
            n < 1_000_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0).replace(".0K", "K")
            else -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
        }

        /** Short model names for small labels: "Sonnet", "gpt-oss-120b", "whisper-v3". */
        fun shortModel(model: String?): String {
            if (model.isNullOrBlank()) return ""
            val m = model.substringAfter('/')
            return when {
                m.startsWith("claude-") -> m.removePrefix("claude-").substringBefore('-').replaceFirstChar { it.uppercase() }
                m == "whisper-large-v3" -> "whisper-v3"
                m == "whisper-large-v3-turbo" -> "whisper-turbo"
                m.startsWith("soniox") -> "Soniox"
                else -> m.removeSuffix("-versatile").removeSuffix("-instant")
            }
        }
    }
}

package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.usage.GroqLimit
import com.jum3a.livetranslate.usage.UsageMeter
import com.jum3a.livetranslate.usage.UsageTotals
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A Markdown report of one listening session: settings, timing, cost, every line, and the event log. */
object SessionReport {
    /** GitHub's file API takes up to about 1 MB; the event log is trimmed to stay under it. */
    private const val MAX_CHARS = 900_000

    fun build(
        device: String,
        settings: String,
        started: Long,
        ended: Long,
        lines: List<Entry>,
        events: List<String>,
        usage: UsageTotals,
        limits: Map<String, GroqLimit>,
    ): String {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
        val head = buildString {
            appendLine("# Alo session · ${day.format(Date(started))} ${clock.format(Date(started))}–${clock.format(Date(ended))} (${UsageMeter.minutes(ended - started)})")
            appendLine()
            appendLine(device)
            appendLine()
            appendLine("Settings: $settings")
            appendLine()
            appendLine("## Summary")
            val done = lines.filter { it.status == EntryStatus.DONE }
            val failed = lines.filter { it.status == EntryStatus.FAILED }
            val timings = done.mapNotNull { it.timing }
            appendLine("- Lines: ${done.size} translated, ${failed.size} failed, ${lines.size - done.size - failed.size} unfinished")
            appendLine("- Audio: ${UsageMeter.minutes(timings.sumOf { it.audioMs })}")
            stats("Speech end → first words", timings.mapNotNull { it.firstMs })?.let { appendLine("- $it") }
            stats("Speech end → translation", timings.mapNotNull { it.totalMs })?.let { appendLine("- $it") }
            stats("Recognition", timings.mapNotNull { it.asrMs })?.let { appendLine("- $it") }
            stats("Translation", timings.mapNotNull { it.mtMs })?.let { appendLine("- $it") }
            val bytes = timings.sumOf { it.uploadBytes.toLong() }
            if (bytes > 0) {
                val formats = timings.mapNotNull { it.uploadFormat }.groupingBy { it }.eachCount()
                appendLine("- Uploaded: ${bytes / 1024} KB (${formats.entries.joinToString { "${it.value} ${it.key}" }})")
            }
            appendLine(
                "- Cost: ${UsageMeter.money(usage.cost)} (this session, all requests, refused and retried ones too)" +
                    if (usage.cutOff > 0) " · ${usage.cutOff} Claude requests cut off, cost not fully known" else "",
            )
            if (!usage.isEmpty) {
                appendLine()
                appendLine("| Model | Calls | Input | Cache read | Cache write | Output | Audio | Cost |")
                appendLine("|---|---:|---:|---:|---:|---:|---:|---:|")
                usage.models.entries.sortedByDescending { it.value.cost }.forEach { (m, u) ->
                    appendLine(
                        "| $m | ${u.calls} | ${u.input} | ${u.cacheRead} | ${u.cacheWrite} | ${u.output} | " +
                            "${if (u.audioMs > 0) UsageMeter.minutes(u.audioMs) else ""} | ${UsageMeter.money(u.cost)} |",
                    )
                }
            }
            if (limits.isNotEmpty()) {
                appendLine()
                appendLine("Groq limits left: " + limits.entries.joinToString(" · ") { (m, l) ->
                    "$m ${l.requestsLeft ?: "?"}/${l.requestsLimit ?: "?"} requests today" +
                        (l.tokensLimit?.let { ", ${l.tokensLeft ?: "?"}/$it tokens this minute" } ?: "")
                })
            }
            appendLine()
            appendLine("## Lines")
            appendLine("| # | Time | Audio | Recognition | Translation | First words | Total | Model | Upload | Cost | Status |")
            appendLine("|---:|---|---:|---:|---:|---:|---:|---|---:|---:|---|")
            for (e in lines) {
                val t = e.timing
                appendLine(
                    "| ${e.id} | ${clock.format(Date(e.time))} | ${sec(t?.audioMs)} | ${sec(t?.asrMs)} ${t?.asrModel.orEmpty()} | " +
                        "${sec(t?.mtMs)} | ${sec(t?.firstMs)} | ${sec(t?.totalMs)} | ${t?.mtModel.orEmpty()} | " +
                        "${t?.uploadBytes?.takeIf { it > 0 }?.let { "${it / 1024} KB ${t.uploadFormat.orEmpty()}" }.orEmpty()} | " +
                        "${t?.costUsd?.takeIf { it > 0 }?.let { "%.4f".format(it) }.orEmpty()} | ${e.status.name.lowercase()}${e.error?.let { ": $it" }.orEmpty()} |",
                )
            }
            appendLine()
            appendLine("## Text")
            for (e in lines) {
                appendLine("**${e.id} · ${clock.format(Date(e.time))}${e.lang?.let { " · $it" }.orEmpty()}${if (e.edits > 0) " · edited ${e.edits}×" else ""}**")
                e.asr?.takeIf { it != e.source }?.let { appendLine("> heard: $it") }
                e.source?.let { appendLine("> $it") }
                e.text?.let { appendLine("- $it") }
                e.text2?.let { appendLine("- $it") }
                e.error?.let { appendLine("- ⚠ $it") }
                appendLine()
            }
            appendLine("## Events")
        }
        val room = (MAX_CHARS - head.length).coerceAtLeast(10_000)
        var log = events.joinToString("\n")
        if (log.length > room) log = "…(earlier events cut)\n" + log.takeLast(room)
        return "$head```\n$log\n```\n"
    }

    private fun sec(ms: Long?): String = ms?.let { "%.1fs".format(it / 1000.0) }.orEmpty()

    private fun stats(label: String, values: List<Long>): String? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        fun p(q: Double) = sorted[((sorted.size - 1) * q).toInt()]
        return "$label: median ${sec(p(0.5))}, 90% ${sec(p(0.9))}, worst ${sec(sorted.last())} (${values.size})"
    }
}

package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.ClaudeInterpreter
import com.jum3a.livetranslate.ai.GroqException
import com.jum3a.livetranslate.ai.Translator
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Defaults
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Translating: recognised lines become translations, in order, like a human interpreter. Each
 * request carries the unfinished sentence held back last time, the talk so far and running notes;
 * Claude (or Groq) may correct the line before. Reads and writes the lines on the [Board].
 */
internal class Translating(
    private val settings: SettingsStore,
    private val diag: Diagnostics,
    private val board: Board,
    private val translator: Translator,
    private val scope: CoroutineScope,
    /** Someone is speaking right now (a piece is being recorded). */
    private val hearing: () -> Boolean,
    /** The repaired text of what was just said, for the recogniser's context. */
    private val onSpoken: (String) -> Unit,
) {
    private val mtQueue = Channel<Long>(Channel.UNLIMITED)

    // Interpreter memory (only touched by the translation worker, apart from clear()).
    /** Unfinished speech held back from the last chunk, completed with the next one. */
    @Volatile private var carry = ""
    /** The entry whose text the carry came from; a late flush is appended to it. */
    @Volatile private var carryEntryId = 0L
    /** The line Claude is holding until the rest of the thought arrives (Accurate); 0 if none. */
    @Volatile private var waitingId = 0L
    /** Last entry translated in order; older ids (retries) are translated on their own. */
    @Volatile private var lastMtId = 0L
    /** Running summary of the talk: topic, points, names, terms. */
    @Volatile private var summary = ""
    private var doneSinceSummary = 0
    /** With Claude: how many of the talk's lines the notes already cover (lines Claude is no longer sent). */
    @Volatile private var summarizedUpTo = 0
    private var summaryJob: Job? = null

    /** A recognised line to translate (in order), or a failed one to translate again. */
    fun add(id: Long) {
        mtQueue.trySend(id)
    }

    fun retry(id: Long) {
        mtQueue.trySend(id)
    }

    /** Lines up to [id] came back from a saved transcript: they count as translated in order. */
    fun restoredUpTo(id: Long) {
        lastMtId = id
    }

    fun clear() {
        carry = ""
        waitingId = 0
        summaryJob?.cancel()
        summary = ""
        doneSinceSummary = 0
        summarizedUpTo = 0
    }

    /**
     * Interprets entries in order, like a human interpreter: each request carries the unfinished
     * sentence held back last time, the last few interpreted lines and a running summary of the talk.
     */
    suspend fun run() {
        while (true) {
            val id = nextForTranslation()
            if (id == null) {
                flushCarry() // the held-back sentence never got its ending (pause or Stop)
                continue
            }
            translateEntry(id)
        }
    }

    /**
     * The next entry to translate, or null when held-back speech should be translated on its own:
     * the speaker has gone quiet (nothing being recorded or recognised) for a moment, or it has
     * waited too long.
     */
    private suspend fun nextForTranslation(): Long? {
        if (carry.isBlank()) return mtQueue.receive()
        val start = System.currentTimeMillis()
        var quietSince = start
        while (true) {
            mtQueue.tryReceive().getOrNull()?.let { return it }
            val now = System.currentTimeMillis()
            if (moreSpeechComing()) quietSince = now
            if (now - quietSince >= CARRY_QUIET_MS || now - start >= CARRY_MAX_WAIT_MS) return null
            delay(200)
        }
    }

    /** The speaker is in the middle of saying something, or a piece is still being recognised. */
    private fun moreSpeechComing(): Boolean {
        val st = board.value
        return (st.running && hearing()) ||
            st.entries.any { it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING }
    }

    private suspend fun translateEntry(id: Long) {
        val entry = board.find(id) ?: return
        val asr = entry.asr ?: return
        val s = settings.value
        val inOrder = id > lastMtId // retries of older lines are translated on their own
        val carryIn = if (inOrder) carry else ""
        // A line Claude held back (Accurate) joins this one: their words are translated together now.
        val held = if (inOrder && carryIn.isNotBlank()) board.find(waitingId)?.takeIf { it.status == EntryStatus.WAITING } else null
        if (inOrder) waitingId = 0
        if (held != null) {
            board.remove(held.id)
            board.update(id) {
                it.copy(
                    time = held.time, durationMs = held.durationMs + it.durationMs, lang = it.lang ?: held.lang, source = "$carryIn $asr",
                    timing = it.timing?.copy(costUsd = it.timing.costUsd + (held.timing?.costUsd ?: 0.0)),
                )
            }
        }
        // The line Claude may rewrite now that it hears what came next.
        val previous = if (inOrder) lastTranslated(before = id) else null
        val mtStart = System.currentTimeMillis()
        val before = board.find(id)
        board.update(id) { it.copy(status = EntryStatus.TRANSLATING, error = null) }
        // Claude's words appear as they are written; the finished reply then replaces them.
        var firstWords = 0L
        val onPartial: (String?, String?) -> Unit = { t1, t2 ->
            if (firstWords == 0L) firstWords = System.currentTimeMillis()
            board.update(id) { if (it.status == EntryStatus.TRANSLATING) it.copy(text = t1 ?: it.text, text2 = t2 ?: it.text2) else it }
        }
        try {
            val r = translator.translate(
                s.apiKey,
                s.modelList(),
                Translator.Request(
                    setting = s.topic,
                    summary = summary,
                    previous = recentTurns(before = id, count = if (s.targets.size > 1) 2 else 3),
                    carry = carryIn,
                    speech = asr,
                    from = s.fromLanguage?.name ?: entry.lang.orEmpty(),
                    fromChosen = s.fromLanguage != null,
                    targets = s.targets.map { it.name },
                    finish = !inOrder,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = id, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
                onPartial,
            )
            val mtEnd = System.currentTimeMillis()
            postAiNotice()
            if (inOrder) {
                lastMtId = id
                carry = r.carry
                if (r.waiting) {
                    waitingId = id
                } else if (r.carry.isNotBlank()) {
                    // If the whole chunk was held back, a late flush belongs to the line before it.
                    carryEntryId = if (r.isEmpty) {
                        if (carryIn.isNotBlank() && board.find(carryEntryId) != null) carryEntryId else lastDoneId(before = id)
                    } else {
                        id
                    }
                }
            }
            "${r.source} ${r.carry}".trim().takeIf { it.isNotBlank() }?.let(onSpoken)
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            val outcome = when {
                r.waiting -> "waiting"
                r.isEmpty && r.revisesPrevious -> "joined previous"
                r.isEmpty -> "empty"
                else -> "done"
            }
            diag.log(
                "mt",
                "#$id $model ${mtEnd - mtStart} ms" + (if (firstWords > 0) " (first words ${firstWords - mtStart} ms)" else "") +
                    " · in ${r.usage?.inputTokens ?: 0} cache ${r.usage?.cacheReadTokens ?: 0}" +
                    "/${r.usage?.cacheWriteTokens ?: 0} out ${r.usage?.outputTokens ?: 0} · \$${"%.4f".format(cost)} · $outcome" +
                    (if (r.revisesPrevious) " · revised previous" else "") +
                    (if (r.carry.isNotBlank()) " · carry \"${r.carry.take(60)}\"" else ""),
            )
            if (previous != null && r.revisesPrevious) {
                board.update(previous.id) {
                    val text = r.revised ?: it.text
                    val text2 = r.revised2 ?: it.text2
                    val joined = r.isEmpty && !r.waiting
                    it.copy(
                        text = text,
                        text2 = text2,
                        // Everything went into the previous line: its original text grows too.
                        source = if (joined) join(it.source, r.source.ifBlank { asr }) else it.source,
                        // Words added to the end of a sentence just appear; a real correction is highlighted.
                        edits = if (extends(it.text, text) && extends(it.text2, text2)) it.edits else it.edits + 1,
                        // This piece added no line of its own: its request is counted on the line it went into.
                        timing = if (joined) it.timing?.copy(costUsd = it.timing.costUsd + cost) else it.timing,
                    )
                }
            }
            if (r.waiting) {
                board.update(id) {
                    it.copy(
                        status = EntryStatus.WAITING, text = null, text2 = null,
                        timing = it.timing?.copy(costUsd = it.timing.costUsd + cost),
                    )
                }
            } else if (r.isEmpty) {
                board.remove(id) // noise, merged into the previous line, or held back to finish the sentence next time
            } else {
                board.update(id) {
                    it.copy(
                        source = r.source.ifBlank { asr }, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                        timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                            t.copy(
                                mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost,
                                mtFirst = firstWords.takeIf { f -> f > 0 },
                            )
                        },
                    )
                }
                afterLineDone(s)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("mt", "#$id failed: ${e.javaClass.simpleName}: ${e.message}")
            // Words streamed before the failure go away again.
            board.update(id) { it.copy(text = before?.text, text2 = before?.text2) }
            if (inOrder) {
                // Keep the held-back words with this line, so Retry translates them together.
                lastMtId = id
                carry = ""
                if (carryIn.isNotBlank()) board.update(id) { it.copy(asr = "$carryIn $asr", source = "$carryIn $asr") }
            }
            board.update(id) { it.copy(status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}") }
            if (e is GroqException && e.isAuth) board.set { it.copy(error = friendly(e)) }
        }
    }

    /** Translates a held-back sentence that never got its ending, and adds it to its line. */
    private suspend fun flushCarry() {
        val text = carry
        if (text.isBlank()) return
        carry = ""
        val s = settings.value
        val held = board.find(waitingId)?.takeIf { it.status == EntryStatus.WAITING }
        waitingId = 0
        val line = if (held != null) null else board.find(carryEntryId)?.takeIf { it.status == EntryStatus.DONE }
        val mtStart = System.currentTimeMillis()
        try {
            val r = translator.translate(
                s.apiKey,
                s.modelList(),
                Translator.Request(
                    setting = s.topic,
                    summary = summary,
                    previous = recentTurns(before = Long.MAX_VALUE, count = 2),
                    carry = "",
                    speech = text,
                    from = s.fromLanguage?.name ?: line?.lang.orEmpty(),
                    fromChosen = s.fromLanguage != null,
                    targets = s.targets.map { it.name },
                    finish = true,
                    history = if (s.claudeKey.isBlank()) emptyList() else recentTurns(before = Long.MAX_VALUE, count = Int.MAX_VALUE),
                    mode = claudeMode(s),
                ),
                claudeChoice(s),
            )
            val mtEnd = System.currentTimeMillis()
            val cost = r.usage?.costUsd ?: 0.0
            val model = r.usage?.model ?: r.model
            diag.log("mt", "flush $model ${mtEnd - mtStart} ms · \$${"%.4f".format(cost)} · \"${text.take(60)}\"")
            postAiNotice()
            if (held != null) {
                // The speaker stopped before finishing the thought: translate what was said.
                if (r.isEmpty) {
                    board.remove(held.id)
                } else {
                    board.update(held.id) {
                        it.copy(
                            source = r.source.ifBlank { text }, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                            timing = (it.timing ?: LineTiming(spokenEnd = 0)).let { t ->
                                t.copy(mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = t.costUsd + cost)
                            },
                        )
                    }
                    afterLineDone(s)
                }
                return
            }
            if (r.isEmpty) return
            if (line != null) {
                board.update(line.id) {
                    it.copy(
                        source = join(it.source, r.source), text = join(it.text, r.text), text2 = join(it.text2, r.text2),
                        timing = it.timing?.copy(costUsd = it.timing.costUsd + cost),
                    )
                }
            } else {
                val added = Entry(
                    board.ids.incrementAndGet(), System.currentTimeMillis(), 0, asr = text,
                    source = r.source, text = r.text, text2 = r.text2, status = EntryStatus.DONE,
                    timing = LineTiming(spokenEnd = 0, mtStart = mtStart, mtEnd = mtEnd, mtModel = model, costUsd = cost),
                )
                board.set { it.copy(entries = it.entries + added) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag.log("mt", "flush failed: ${e.javaClass.simpleName}: ${e.message}")
            // Keep the words visible even if the translation failed.
            if (held != null) {
                board.update(held.id) {
                    it.copy(asr = text, source = text, status = EntryStatus.FAILED, error = "Translation failed: ${friendly(e)}")
                }
            } else if (line != null) {
                board.update(line.id) { it.copy(source = join(it.source, text)) }
            }
        }
    }

    /**
     * Keeps the notes the translator reads. Groq sees only the last few lines, so its running
     * summary is refreshed every few lines. Claude reads the talk so far, so notes are only needed
     * for the lines that no longer fit in what it is sent.
     */
    private fun afterLineDone(s: AppSettings) {
        val claudeOn = s.claudeKey.isNotBlank() && translator.claudeProblem == null
        if (claudeOn) summarizeDropped(s) else maybeUpdateSummary(s)
    }

    private fun maybeUpdateSummary(s: AppSettings) {
        if (++doneSinceSummary < SUMMARY_EVERY || summaryJob?.isActive == true) return
        doneSinceSummary = 0
        val recent = recentTurns(before = Long.MAX_VALUE, count = 6)
        val current = summary
        summaryJob = scope.launch {
            translator.summarize(s.apiKey, Defaults.SUMMARY_MODELS, s.topic, current, recent)?.let {
                summary = it
                diag.log("notes", "updated (${it.length} chars)")
            }
        }
    }

    private fun summarizeDropped(s: AppSettings) {
        if (summaryJob?.isActive == true) return
        val history = recentTurns(before = Long.MAX_VALUE, count = Int.MAX_VALUE)
        // The next request sends Claude the talk minus its newest line, from this line on.
        val start = ClaudeInterpreter.windowStart(history.size - 1).coerceAtMost(history.size)
        val from = summarizedUpTo.coerceAtMost(start)
        if (start <= from) return
        val dropped = history.subList(from, start)
        val choice = claudeChoice(s)
        summaryJob = scope.launch {
            var notes = summary
            for (part in dropped.chunked(SUMMARY_CHUNK)) {
                notes = translator.summarize(s.apiKey, Defaults.SUMMARY_MODELS, s.topic, notes, part, choice) ?: return@launch
            }
            summary = notes
            summarizedUpTo = start
            diag.log("notes", "cover the first $start lines (${notes.length} chars)")
        }
    }

    private fun claudeMode(s: AppSettings): ClaudeInterpreter.Mode = when (s.pace) {
        Pace.FAST -> ClaudeInterpreter.Mode.FAST
        Pace.BALANCED -> ClaudeInterpreter.Mode.BALANCED
        Pace.ACCURATE -> ClaudeInterpreter.Mode.ACCURATE
    }

    /** True if [new] only adds words to the end of [old] (the sentence went on) rather than changing it. */
    private fun extends(old: String?, new: String?): Boolean {
        if (old == new) return true
        if (old.isNullOrBlank()) return true
        if (new == null) return false
        val stem = old.trim().trimEnd('.', '…', ',', ';', ':', '!', '?', '-', '—', '،', '؟', '۔', ' ')
        return new.trim().startsWith(stem)
    }

    private fun claudeChoice(s: AppSettings): Translator.ClaudeChoice? =
        s.claudeKey.takeIf { it.isNotBlank() }?.let { Translator.ClaudeChoice(it, s.claudeModel.resolve(s.pace).id) }

    private fun postAiNotice() {
        val problem = translator.claudeProblem
        if (board.value.aiNotice != problem) {
            diag.log("claude", problem ?: "back")
            board.set { it.copy(aiNotice = problem) }
        }
    }

    private fun recentTurns(before: Long, count: Int): List<Translator.Turn> =
        board.value.entries
            .filter { it.id < before && it.status == EntryStatus.DONE && it.hasTranslation }
            .takeLast(count)
            .map { Translator.Turn(it.source.orEmpty(), it.text, it.text2) }

    private fun lastTranslated(before: Long): Entry? =
        board.value.entries.lastOrNull { it.id < before && it.status == EntryStatus.DONE && it.hasTranslation }


    private fun lastDoneId(before: Long): Long =
        board.value.entries.lastOrNull { it.id < before && it.status == EntryStatus.DONE }?.id ?: 0L

    private fun join(a: String?, b: String?): String? =
        listOfNotNull(a?.takeIf { it.isNotBlank() }, b?.takeIf { it.isNotBlank() }).joinToString(" ").ifBlank { null }


    private companion object {
        /** Held-back speech is translated on its own once the speaker has been quiet this long… */
        const val CARRY_QUIET_MS = 3_000L
        /** …or once it has waited this long in any case. */
        const val CARRY_MAX_WAIT_MS = 45_000L
        /** Without Claude, refresh the running summary of the talk after this many translated lines. */
        const val SUMMARY_EVERY = 4
        /** With Claude, lines that leave its window are summarised this many at a time. */
        const val SUMMARY_CHUNK = 20
    }
}

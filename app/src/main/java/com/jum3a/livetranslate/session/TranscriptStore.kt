package com.jum3a.livetranslate.session

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A saved talk: every line with its original text, translations and timing. */
data class SessionRecord(
    val started: Long,
    val updated: Long,
    val entries: List<Entry>,
    /** A conversation between two people (lines have speakers), not a talk. */
    val conversation: Boolean = false,
    /** Conversation: the owner's and the other person's language names. */
    val mine: String? = null,
    val theirs: String? = null,
    /** Conversation: a short summary, in both languages. */
    val summary: String? = null,
)

/** One row of the History list. [file] is a saved session (.json) or a transcript from before 3.3 (.txt). */
data class SessionInfo(
    val file: File,
    val started: Long,
    val updated: Long,
    val lines: Int,
    val preview: String,
)

/**
 * Keeps each talk in files/sessions as JSON, rewritten as it grows, so it survives the app being
 * closed or killed and can be read again from History.
 */
class TranscriptStore(private val dir: File, private val legacyDir: File) {

    fun save(record: SessionRecord) {
        dir.mkdirs()
        val target = fileFor(record.started)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(toJson(record).toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    fun delete(file: File) {
        file.delete()
    }

    fun load(file: File): SessionRecord? = runCatching { fromJson(JSONObject(file.readText())) }.getOrNull()

    /** The newest saved session, if it was still being added to within [maxAgeMs]. */
    fun latest(maxAgeMs: Long): SessionRecord? {
        val newest = dir.listFiles { f -> f.name.endsWith(".json") }?.maxByOrNull { it.lastModified() } ?: return null
        if (System.currentTimeMillis() - newest.lastModified() > maxAgeMs) return null
        val cleared = runCatching { File(dir, CLEARED).readText().trim().toLong() }.getOrDefault(0L)
        return load(newest)?.takeIf { it.started >= cleared }
    }

    /** The transcript on screen was cleared at [at]: sessions started before it aren't brought back on reopen. */
    fun markCleared(at: Long) {
        dir.mkdirs()
        runCatching { File(dir, CLEARED).writeText(at.toString()) }
    }

    fun list(): List<SessionInfo> {
        val sessions = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            val r = load(f) ?: return@mapNotNull null
            val done = r.entries.filter { it.hasTranslation }
            val preview = if (r.conversation) {
                listOfNotNull("Conversation · ${r.mine} · ${r.theirs}", r.summary?.lineSequence()?.firstOrNull()).joinToString("\n")
            } else {
                done.firstOrNull()?.let { it.text ?: it.text2 }.orEmpty()
            }
            SessionInfo(f, r.started, r.updated, done.size, preview)
        }
        val legacy = legacyDir.listFiles { f -> f.name.endsWith(".txt") }.orEmpty().map { f ->
            val started = runCatching { LEGACY_NAME.parse(f.nameWithoutExtension)?.time }.getOrNull() ?: f.lastModified()
            val text = runCatching { f.readText() }.getOrDefault("")
            val blocks = text.split("\n\n").filter { it.trim().startsWith("[") }
            val preview = blocks.firstOrNull()?.lines()?.getOrNull(1).orEmpty()
            SessionInfo(f, started, f.lastModified(), blocks.size, preview)
        }
        return (sessions + legacy).sortedByDescending { it.started }
    }

    private fun fileFor(started: Long) = File(dir, FILE_NAME.format(Date(started)) + ".json")

    companion object {
        private const val CLEARED = ".cleared"
        private val FILE_NAME get() = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        private val LEGACY_NAME get() = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US)

        fun toJson(r: SessionRecord): JSONObject = JSONObject()
            .put("version", 1)
            .put("started", r.started)
            .put("updated", r.updated)
            .put("entries", JSONArray().apply { r.entries.forEach { put(entryJson(it)) } })
            .apply {
                if (r.conversation) put("conversation", true)
                r.mine?.let { put("mine", it) }
                r.theirs?.let { put("theirs", it) }
                r.summary?.let { put("summary", it) }
            }

        fun fromJson(j: JSONObject): SessionRecord {
            val arr = j.optJSONArray("entries") ?: JSONArray()
            val entries = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::entry) }
            return SessionRecord(
                j.optLong("started"), j.optLong("updated"), entries,
                conversation = j.optBoolean("conversation"),
                mine = j.optString("mine").ifEmpty { null },
                theirs = j.optString("theirs").ifEmpty { null },
                summary = j.optString("summary").ifEmpty { null },
            )
        }

        private fun entryJson(e: Entry): JSONObject = JSONObject().apply {
            put("id", e.id)
            put("time", e.time)
            put("durationMs", e.durationMs)
            e.asr?.let { put("asr", it) }
            e.source?.let { put("source", it) }
            e.text?.let { put("text", it) }
            e.text2?.let { put("text2", it) }
            e.lang?.let { put("lang", it) }
            put("edits", e.edits)
            put("status", e.status.name)
            e.error?.let { put("error", it) }
            if (e.doubtful) put("doubtful", true)
            e.speaker?.let { put("speaker", it) }
            e.keys?.let { put("keys", it) }
            e.note?.let { put("note", it) }
            if (e.ask) put("ask", true)
            e.timing?.let { t ->
                put(
                    "timing",
                    JSONObject()
                        .put("spokenEnd", t.spokenEnd).put("audioMs", t.audioMs)
                        .put("asrStart", t.asrStart).put("asrEnd", t.asrEnd).put("asrModel", t.asrModel ?: "")
                        .put("uploadBytes", t.uploadBytes).put("uploadFormat", t.uploadFormat ?: "")
                        .put("mtStart", t.mtStart).put("mtEnd", t.mtEnd).put("mtModel", t.mtModel ?: "")
                        .put("cost", t.costUsd)
                        .apply { t.mtFirst?.let { put("mtFirst", it) } },
                )
            }
        }

        private fun entry(j: JSONObject): Entry = Entry(
            id = j.optLong("id"),
            time = j.optLong("time"),
            durationMs = j.optLong("durationMs"),
            asr = j.optString("asr").ifEmpty { null },
            source = j.optString("source").ifEmpty { null },
            text = j.optString("text").ifEmpty { null },
            text2 = j.optString("text2").ifEmpty { null },
            lang = j.optString("lang").ifEmpty { null },
            edits = j.optInt("edits"),
            status = runCatching { EntryStatus.valueOf(j.optString("status")) }.getOrDefault(EntryStatus.DONE),
            error = j.optString("error").ifEmpty { null },
            doubtful = j.optBoolean("doubtful"),
            speaker = if (j.has("speaker")) j.optInt("speaker") else null,
            keys = j.optString("keys").ifEmpty { null },
            note = j.optString("note").ifEmpty { null },
            ask = j.optBoolean("ask"),
            timing = j.optJSONObject("timing")?.let { t ->
                LineTiming(
                    spokenEnd = t.optLong("spokenEnd"), audioMs = t.optLong("audioMs"),
                    asrStart = t.optLong("asrStart"), asrEnd = t.optLong("asrEnd"), asrModel = t.optString("asrModel").ifEmpty { null },
                    uploadBytes = t.optInt("uploadBytes"), uploadFormat = t.optString("uploadFormat").ifEmpty { null },
                    mtStart = t.optLong("mtStart"), mtEnd = t.optLong("mtEnd"), mtModel = t.optString("mtModel").ifEmpty { null },
                    costUsd = t.optDouble("cost", 0.0),
                    mtFirst = t.optLong("mtFirst").takeIf { it > 0 },
                )
            },
        )

        /** A saved conversation as plain text: the summary, then who said what and how it was interpreted. */
        fun text(r: SessionRecord): String {
            if (!r.conversation) return text(r.entries, r.started)
            return buildString {
                appendLine("Alo conversation — ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(r.started))}")
                appendLine("${r.mine} · ${r.theirs}")
                r.summary?.let { appendLine().appendLine(it) }
                appendLine()
                val time = SimpleDateFormat("HH:mm:ss", Locale.US)
                for (e in r.entries) {
                    if (e.source == null && !e.hasTranslation) continue
                    val who = when (e.speaker) {
                        SIDE_MINE -> r.mine
                        SIDE_THEIRS -> r.theirs
                        else -> "?"
                    }
                    appendLine("[${time.format(Date(e.time))}] $who: ${e.source.orEmpty()}")
                    e.text?.let { appendLine("  → $it") }
                    e.note?.let { appendLine("  ($it)") }
                    appendLine()
                }
            }
        }

        /** Plain text for sharing: time, translations, then the original. */
        fun text(entries: List<Entry>, started: Long): String = buildString {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US)
            appendLine("Alo — ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(started))}")
            appendLine()
            for (e in entries) {
                if (e.source == null && !e.hasTranslation) continue
                appendLine("[${time.format(Date(e.time))}]")
                e.text?.let { appendLine(it) }
                e.text2?.let { appendLine(it) }
                e.source?.let { appendLine("(${e.lang ?: "Original"}) $it") }
                appendLine()
            }
        }
    }
}

package com.jum3a.livetranslate.diag

import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the app did, for reading later: mic changes, every request with its timing, errors.
 * Kept in memory (the last few thousand events) and in files/diag/log.txt, so it survives a crash.
 */
class Diagnostics(private val dir: File, private val appVersion: String) {
    class Event(val at: Long, val line: String)

    private val lock = Any()
    private val ring = ArrayDeque<Event>()
    private val logFile = File(dir, "log.txt")
    private var writer: FileWriter? = null
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Crash reports and unsent session reports wait here until they are sent. */
    val pendingDir: File get() = File(dir, "pending").apply { mkdirs() }

    fun log(tag: String, message: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val line = "${time.format(Date(now))} ${tag.padEnd(7)} ${message.replace('\n', ' ')}"
            ring.addLast(Event(now, line))
            while (ring.size > MAX_EVENTS) ring.removeFirst()
            runCatching {
                if (writer == null) {
                    dir.mkdirs()
                    if (logFile.length() > MAX_LOG_BYTES) {
                        logFile.renameTo(File(dir, "log.1.txt"))
                    }
                    writer = FileWriter(logFile, true)
                }
                writer!!.apply {
                    write(SimpleDateFormat("yyyy-MM-dd ", Locale.US).format(Date(now)))
                    write(line)
                    write("\n")
                    flush()
                }
                if (logFile.length() > MAX_LOG_BYTES) {
                    writer?.close()
                    writer = null
                }
            }
        }
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "$tag $message")
    }

    /** Events logged at or after [since] (wall clock), oldest first. */
    fun since(since: Long): List<String> = synchronized(lock) { ring.filter { it.at >= since }.map { it.line } }

    fun recent(count: Int): List<String> = synchronized(lock) { ring.toList().takeLast(count).map { it.line } }

    /** Deletes the event log (in memory and in files) and every saved report on the phone; returns how many reports went. */
    fun clear(): Int = synchronized(lock) {
        ring.clear()
        runCatching { writer?.close() }
        writer = null
        listOf(logFile, File(dir, "log.1.txt")).forEach { it.delete() }
        listOf(pendingDir, File(dir, "sent")).sumOf { d ->
            d.listFiles()?.count { it.isFile && it.delete() } ?: 0
        }
    }

    /** Writes a crash report before the app dies, then lets Android handle the crash as usual. */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrash(thread: Thread, error: Throwable) {
        val now = System.currentTimeMillis()
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val text = buildString {
            appendLine("# Alo crash · ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))}")
            appendLine()
            appendLine(deviceLine())
            appendLine("Thread: ${thread.name}")
            appendLine()
            appendLine("```")
            appendLine(trace.trim())
            appendLine("```")
            appendLine()
            appendLine("## Last events")
            appendLine("```")
            recent(400).forEach { appendLine(it) }
            appendLine("```")
        }
        File(pendingDir, "${FILE_TIME.format(Date(now))}_crash.md").writeText(text)
    }

    fun deviceLine(): String =
        "Alo $appVersion · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    companion object {
        private const val TAG = "Alo"
        private const val MAX_EVENTS = 4000
        private const val MAX_LOG_BYTES = 1_500_000L
        val FILE_TIME = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
    }
}

package com.jum3a.livetranslate

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.jum3a.livetranslate.ai.ClaudeClient
import com.jum3a.livetranslate.ai.GroqClient
import com.jum3a.livetranslate.ai.SonioxClient
import com.jum3a.livetranslate.diag.Diagnostics
import com.jum3a.livetranslate.diag.Reports
import com.jum3a.livetranslate.session.Engine
import com.jum3a.livetranslate.session.TranscriptStore
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.update.UpdateManager
import com.jum3a.livetranslate.usage.UsageMeter
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Graph.diag.installCrashHandler()
        Graph.diag.log("app", "launch · ${Graph.diag.deviceLine()}")
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_LIVE, "Live translation", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Stopped listening", NotificationManager.IMPORTANCE_DEFAULT),
        )
        // Crash reports from last time, and session reports that couldn't be sent.
        val s = Graph.settings.value
        if (s.autoSendReports && s.githubToken.isNotBlank()) Graph.reports.sendPending()
    }

    companion object {
        const val CHANNEL_LIVE = "live_translation"
        const val CHANNEL_STATUS = "status"
    }
}

/** Tiny service locator: one instance of each long-lived component for the whole app process. */
object Graph {
    lateinit var app: Application
        private set

    fun init(app: Application) {
        this.app = app
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    val settings: SettingsStore by lazy { SettingsStore(app) }
    val diag: Diagnostics by lazy { Diagnostics(File(app.filesDir, "diag"), BuildConfig.VERSION_NAME) }
    val usage: UsageMeter by lazy { UsageMeter(app) }
    val groq: GroqClient by lazy { GroqClient(http).also { it.onLimit = { m, l -> usage.recordLimit(m, l) } } }
    val claude: ClaudeClient by lazy { ClaudeClient(http) }
    val transcripts: TranscriptStore by lazy { TranscriptStore(File(app.filesDir, "sessions"), File(app.filesDir, "transcripts")) }
    val reports: Reports by lazy { Reports(app, http, diag, { settings.value.githubToken }, BuildConfig.DIAG_REPO) }
    val soniox: SonioxClient by lazy { SonioxClient(http) }
    val engine: Engine by lazy { Engine(app, settings, groq, groq, claude, diag, usage, transcripts, reports, soniox) }
    val updates: UpdateManager by lazy { UpdateManager(app, http) }
}

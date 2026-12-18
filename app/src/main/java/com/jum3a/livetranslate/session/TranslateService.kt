package com.jum3a.livetranslate.session

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jum3a.livetranslate.App
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.MainActivity
import com.jum3a.livetranslate.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the microphone running when the screen turns off or you switch apps
 * (Android only allows background recording from a visible "foreground service").
 */
class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Graph.engine.stop()
            shutdown()
            return START_NOT_STICKY
        }
        // No intent: Android closed the app while it was listening and is starting the service again.
        val restarted = intent == null
        if (restarted) Graph.diag.log("service", "restarted by Android")

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Listening…"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        } catch (e: Exception) {
            // Android doesn't let the microphone start again from the background.
            Graph.diag.log("service", "can't listen: ${e.javaClass.simpleName}: ${e.message}")
            if (restarted) notifyStopped(this, "Tap to continue")
            shutdown()
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jum3a:live")
                .apply { acquire(6 * 60 * 60 * 1000L) }
        }

        if (!Graph.engine.start()) {
            if (restarted) notifyStopped(this, Graph.engine.state.value.error ?: "Tap to continue")
            shutdown()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(STOPPED_ID)

        if (observer == null) {
            observer = scope.launch {
                launch {
                    Graph.engine.state.map { it.running }.distinctUntilChanged().collect { running ->
                        if (!running) {
                            // Stopped by a problem, not by the user: say so even if the app isn't open.
                            Graph.engine.state.value.error?.let { notifyStopped(this@TranslateService, it) }
                            shutdown()
                        }
                    }
                }
                Graph.engine.state
                    .map { st -> st.entries.lastOrNull { it.hasTranslation }?.let { it.text ?: it.text2 } }
                    .distinctUntilChanged()
                    .collect { latest ->
                        if (latest != null) {
                            getSystemService(NotificationManager::class.java)
                                .notify(NOTIFICATION_ID, buildNotification(latest))
                        }
                    }
            }
        }
        // If Android has to close the app while listening, it starts the service again.
        return START_STICKY
    }

    private fun shutdown() {
        observer?.cancel()
        observer = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Graph.engine.stop()
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TranslateService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(Graph.settings.value.let { "Translating ${it.fromLanguage?.name ?: "Auto"} → ${it.targets.joinToString(" + ") { t -> t.name }}" })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stop, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 42
        private const val STOPPED_ID = 43
        private const val ACTION_START = "com.jum3a.livetranslate.START"
        private const val ACTION_STOP = "com.jum3a.livetranslate.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, TranslateService::class.java).setAction(ACTION_START),
            )
        }

        /** "Alo stopped listening": shown when listening ended without the user pressing Stop. */
        fun notifyStopped(context: Context, why: String) {
            val open = PendingIntent.getActivity(
                context, 2,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, App.CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Alo stopped listening")
                .setContentText(why)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { context.getSystemService(NotificationManager::class.java).notify(STOPPED_ID, n) }
        }

        fun stop(context: Context) {
            Graph.engine.stop()
            context.startService(Intent(context, TranslateService::class.java).setAction(ACTION_STOP))
        }
    }
}

package com.ajzz.depthwall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * Runs the subject analysis as a foreground service, so it keeps going when the app is closed or
 * another app is open. Shows progress in a notification and a second one when it is done.
 */
class AnalyzeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            analyzer?.cancelled = true
            return START_NOT_STICKY
        }
        if (running || intent == null) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        val path = intent.getStringExtra("path") ?: run { stopSelf(); return START_NOT_STICKY }
        val fps = intent.getIntExtra("fps", 30)
        val maxDim = intent.getIntExtra("maxDim", 960)
        val secs = intent.getIntExtra("secs", 8)
        val sens = intent.getIntExtra("sens", 0)
        val kind = intent.getIntExtra("kind", 0)

        createChannel()
        val first = progressNotification(0, "Starting…")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ONGOING_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ONGOING_ID, first)
        }

        running = true
        progress = 0f
        message = "Starting…"
        pendingResult = false
        lastTargetFps = fps
        lastKind = kind
        notifyUi()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "depthwall:analyze").apply {
            acquire(45L * 60L * 1000L)
        }

        val an = Analyzer(this)
        analyzer = an
        Thread {
            val out = an.run(File(path), fps, maxDim, secs, sens, kind) { p, msg ->
                progress = p
                message = msg
                val now = System.currentTimeMillis()
                if (now - lastNotify > 700L) {
                    lastNotify = now
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(ONGOING_ID, progressNotification((p * 100).toInt(), msg))
                }
                notifyUi()
            }
            if (out.error == null) {
                Prefs.get(this).edit().putLong("ver", System.currentTimeMillis()).apply()
            }
            last = out
            analyzer = null
            running = false
            pendingResult = true
            try {
                wake?.release()
            } catch (e: Exception) {
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (out.error != "Cancelled.") postDone(out)
            notifyUi()
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        analyzer?.cancelled = true
        try {
            wake?.release()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    private fun notifyUi() {
        val l = listener ?: return
        main.post { l() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Video analysis", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Analysis finished", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun progressNotification(pct: Int, msg: String): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, AnalyzeService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("DepthWall is analysing your video")
            .setContentText(msg)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun postDone(out: Analyzer.Outcome) {
        val ok = out.error == null
        val text = if (ok) "Done: ${out.frames} frames. Tap to preview and set the wallpaper."
        else out.error ?: "Analysis failed."
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (ok) "Video analysis finished" else "Video analysis stopped")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
        } catch (e: SecurityException) {
            // Notifications are switched off for this app. The result still shows in the app.
        }
    }

    companion object {
        const val ACTION_CANCEL = "com.ajzz.depthwall.CANCEL"
        private const val CHANNEL = "analysis"
        private const val CHANNEL_DONE = "analysis_done"
        private const val ONGOING_ID = 71
        private const val DONE_ID = 72

        @Volatile
        var analyzer: Analyzer? = null

        @Volatile
        var running = false

        @Volatile
        var progress = 0f

        @Volatile
        var message = ""

        @Volatile
        var last: Analyzer.Outcome? = null

        /** True from the moment a run finishes until the app has shown the result. */
        @Volatile
        var pendingResult = false

        @Volatile
        var lastTargetFps = 30

        @Volatile
        var lastKind = 0

        /** Set by the app screen while it is visible. Called on the main thread. */
        @Volatile
        var listener: (() -> Unit)? = null

        fun start(ctx: Context, path: String, fps: Int, maxDim: Int, secs: Int, sens: Int, kind: Int) {
            val i = Intent(ctx, AnalyzeService::class.java)
                .putExtra("path", path).putExtra("fps", fps).putExtra("maxDim", maxDim)
                .putExtra("secs", secs).putExtra("sens", sens).putExtra("kind", kind)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            analyzer?.cancelled = true
        }
    }
}

package com.projectrend.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.content.SharedPreferences
import android.os.IBinder
import android.os.Process
import android.util.Log
import java.util.Date

/**
 * Keeps recording while the game runs. A foreground service, because cloud phones are left running
 * for hours with nobody looking at this app, and a background job would be throttled to one run
 * every 15 minutes or killed.
 *
 * It shares the phone with the game, so it is built to cost next to nothing between exports: one
 * background-priority thread that sleeps between checks, a check that is a single file stat (or a
 * command to one long-lived root shell), no wake lock (the game keeps the phone awake while it
 * plays, and while the phone sleeps the game writes nothing to miss), folders resolved once and
 * again only when a setting changes or a check fails, and the notification touched only when a
 * reading lands.
 */
class RecorderService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var settings: Settings
    private lateinit var recorder: Recorder
    private var game: GameFolder? = null
    private var output: GameFolder? = null
    private val settingsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { game = null; output = null }
    }

    private val loop = object : Runnable {
        override fun run() {
            try {
                val g = game ?: settings.resolveGameFolder()?.also { game = it; output = null }
                if (g == null) {
                    Status.problem = "No access to the game's folder. Open Rend Companion and grant it."
                } else {
                    val out = output ?: settings.resolveOutputFolder(g).also { output = it }
                    if (recorder.tick(g, out, settings.windowHours, settings.copyExport, settings.archiveSentAt + SENT_HOLD_MS)) updateNotification()
                    // A failed check resolves the folders again next time; a healthy one keeps them.
                    if (Status.problem != null) game = null
                }
            } catch (e: Exception) {
                Log.w(TAG, "tick failed", e)
                Status.problem = e.message ?: e.javaClass.simpleName
                game = null
            }
            handler.postDelayed(this, settings.pollSeconds * 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        recorder = Recorder(version, settings.archiveDir())
        thread = HandlerThread("recorder", Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
        handler = Handler(thread.looper)
        createChannel()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        settings.listen(settingsChanged)
        handler.post(loop)
        running = true
        Status.sessionStartedAt = System.currentTimeMillis()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        settings.unlisten(settingsChanged)
        handler.removeCallbacksAndMessages(null)
        handler.post {
            recorder.close()
            RootShell.close()
        }
        thread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (Status.lastReadAt > 0) {
            "Last read " + android.text.format.DateFormat.getTimeFormat(this).format(Date(Status.lastReadAt)) +
                " · ${Status.framesThisSession} readings"
        } else "Waiting for the game to write its export"
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(R.drawable.ic_stat_rend)
            .setContentTitle("Recording Tower Exports")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    private fun updateNotification() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        private const val TAG = "RendCompanion"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1
        /** How long a sent archive stays in the sync folder for the sync tool and Rend to pick up. */
        const val SENT_HOLD_MS = 3L * 24 * 60 * 60 * 1000

        @Volatile var running = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, RecorderService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecorderService::class.java))
        }
    }
}

/** Resumes recording after the phone restarts, when the player left it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Settings(context).recording) RecorderService.start(context)
    }
}

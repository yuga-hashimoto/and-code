package com.yugahashimoto.andcode.runtime.local

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R

/**
 * Keeps the app in the foreground while Codex is signing in or running a turn.
 *
 * Codex is a child process of the app, so Android applies the app's own network rules to it - and
 * an app with nothing in the foreground is cut off from the network on some devices (a write to a
 * DNS server fails with EPERM). The ChatGPT sign-in is the obvious casualty: the browser takes over
 * the screen, and Codex's token exchange with auth.openai.com then fails the moment the callback
 * arrives. OpenCode's runtime is spared this by [LocalRuntimeService]; a setup with Codex alone has
 * no such service, so this one exists to give it the same standing for exactly as long as it is
 * needed. It owns no work of its own: [CodexRuntime.needsForeground] starts and stops it. With the
 * "keep between replies" setting on it stays after a turn, and its notification then offers Stop (#1012).
 */
class CodexKeepAliveService : Service() {
    private var betweenTurns = false

    // Kept on the notification so a re-post doesn't read "just now" (#1036).
    private val startedAt = System.currentTimeMillis()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // The platform can refuse the promotion for a service started while the app was in the
        // background; giving up beats being killed for never calling startForeground.
        if (!enterForeground()) stopSelf()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // Every startForegroundService() has to be answered by startForeground(), not only the one
        // that created the service, so a start that reaches an instance already running is answered
        // here too. Repeating the call only refreshes the same notification.
        if (intent?.action == ACTION_STOP) {
            // Releases every kept hold; the app then stops this service.
            LocalRuntimeStops.request()
            betweenTurns = false
        } else {
            betweenTurns = intent?.getBooleanExtra(EXTRA_BETWEEN_TURNS, false) == true
        }
        if (!enterForeground()) stopSelf()
        return START_NOT_STICKY
    }

    private fun enterForeground(): Boolean =
        runCatching { startForeground(NOTIFICATION_ID, notification()) }
            .onFailure { error -> Log.w(TAG, "Could not enter the foreground", error) }
            .isSuccess

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_codex), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val builder =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.codex_keepalive_notification_title))
                .setContentText(getString(R.string.codex_keepalive_notification_text))
                .setContentIntent(openIntent)
                .setWhen(startedAt)
                .setOngoing(true)
        if (betweenTurns) {
            val stopIntent =
                PendingIntent.getService(
                    this,
                    STOP_REQUEST_CODE,
                    Intent(this, CodexKeepAliveService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(0, getString(R.string.notification_runtime_stop), stopIntent)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "CodexKeepAlive"
        private const val CHANNEL_ID = "andcode_codex_keepalive"
        private const val NOTIFICATION_ID = 4301
        private const val STOP_REQUEST_CODE = 1
        private const val ACTION_STOP = "com.yugahashimoto.andcode.codex.STOP_KEEP_ALIVE"
        private const val EXTRA_BETWEEN_TURNS = "com.yugahashimoto.andcode.codex.BETWEEN_TURNS"

        fun start(
            context: Context,
            betweenTurns: Boolean = false,
        ) {
            val intent = Intent(context, CodexKeepAliveService::class.java).putExtra(EXTRA_BETWEEN_TURNS, betweenTurns)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { error -> Log.w(TAG, "Foreground start refused", error) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CodexKeepAliveService::class.java))
        }
    }
}

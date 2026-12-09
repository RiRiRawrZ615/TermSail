package app.termsail

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps the app process alive while SSH sessions exist, so stepping out of TermSail (recents,
 * another app, a locked screen) no longer drops shells. Sessions themselves stay in the
 * SessionManager singleton; this service just makes the process survivable and shows an ongoing
 * notification with a Stop-all action.
 */
class TermSailService : Service() {

    companion object {
        const val CHANNEL = "termsail_sessions"
        const val ACTION_STOP_ALL = "app.termsail.STOP_ALL"
        private const val NOTIF_ID = 42

        fun ensure(ctx: Context) {
            try {
                val i = Intent(ctx, TermSailService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                // background-start limits: sessions still live, the service is only a shield
            }
        }
    }

    private val watcher = object : SessionManager.Listener {
        override fun onSessionsChanged() {
            if (SessionManager.all().isEmpty()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                refreshNotification()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "TermSail sessions", NotificationManager.IMPORTANCE_LOW)
            )
        }
        SessionManager.addListener(watcher)
        startForeground(NOTIF_ID, build())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) SessionManager.closeAll()
        if (SessionManager.all().isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            refreshNotification()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        SessionManager.removeListener(watcher)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun build(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TermSailService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val names = SessionManager.all().take(3).joinToString(", ") { it.host.name }
        val extra = (SessionManager.all().size - 3).coerceAtLeast(0)
        val text = when {
            SessionManager.all().isEmpty() -> "No active sessions"
            extra > 0 -> "${SessionManager.all().size} sessions: $names, +$extra more"
            else -> "${SessionManager.all().size} session(s): $names"
        }
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("TermSail")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, "Stop all", stop)
            .build()
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, build())
    }
}

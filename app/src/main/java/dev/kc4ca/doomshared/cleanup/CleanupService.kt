package dev.kc4ca.doomshared.cleanup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Thin foreground wrapper around [CleanupScheduler.sweep] for cases where the
 * sweep is triggered while the app is in the background and took longer than
 * trivial. The sweep itself is quick and file-local; FGS keeps it lawful on
 * Android 15+ if it ever needs to run deferred.
 */
class CleanupService : Service() {

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                FGS_CHANNEL, "Doomshared temizlik", NotificationManager.IMPORTANCE_MIN,
            ),
        )
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, dev.kc4ca.doomshared.settings.SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, FGS_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_delete)
            .setContentIntent(pi)
            .build()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startForeground(FGS_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(FGS_ID, n)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val removed = CleanupScheduler.sweep(this)
        Log.i(TAG, "cleanup service removed $removed copies")
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "Doomshared.CleanupSvc"
        private const val FGS_CHANNEL = "doomshared_cleanup_fgs"
        private const val FGS_ID = 9002
    }
}

package dev.kc4ca.doomshared

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import dev.kc4ca.doomshared.cleanup.CleanupScheduler

class DoomsharedApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        // Sweep stale temp copies from crashed/interrupted runs — source files are
        // never touched by this; it only deletes our own cache dir leftovers.
        CleanupScheduler.sweepOnBoot(applicationContext)
        // Start/stop privileged watcher strictly matching the selected CaptureMode.
        dev.kc4ca.doomshared.mode.ModeCoordinator.apply(applicationContext)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_VERIFY,
                getString(dev.kc4ca.doomshared.R.string.notif_channel_verify),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(dev.kc4ca.doomshared.R.string.notif_channel_verify)
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_WATCHER,
                getString(dev.kc4ca.doomshared.R.string.notif_channel_watcher),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = getString(dev.kc4ca.doomshared.R.string.watcher_notif_text)
                setShowBadge(false)
            }
        )
    }

    companion object {
        const val CHANNEL_VERIFY = "verify"
        const val CHANNEL_WATCHER = "watcher"
    }
}

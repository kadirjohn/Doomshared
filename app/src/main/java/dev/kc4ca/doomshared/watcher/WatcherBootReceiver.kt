package dev.kc4ca.doomshared.watcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.mode.ModeCoordinator
import dev.kc4ca.doomshared.settings.Prefs

/** Restarts [ShareWatcherService] on boot or app update when ROOT or SHIZUKU mode is active. */
class WatcherBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val mode = Prefs.get(context).captureMode
        if (mode == CaptureMode.ROOT || mode == CaptureMode.SHIZUKU) {
            ModeCoordinator.apply(context)
        }
    }
}

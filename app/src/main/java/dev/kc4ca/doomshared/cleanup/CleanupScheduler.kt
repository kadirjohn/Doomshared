package dev.kc4ca.doomshared.cleanup

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.FileObserver
import android.os.IBinder
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns the temp-copy lifecycle: every copy created by ShareCopyManager is
 * registered here, kept for the receiver-access window, then deleted. Startup
 * sweep removes partial files from crashed runs (copy-in-progress never
 * deletes the source — Sweep only touches OUR cache dir).
 */
object CleanupScheduler {

    private const val TAG = "Doomshared.Cleanup"
    private const val SWEEP_ACTION = "dev.kc4ca.doomshared.SWEEP_COPIES"
    private const val CLEANUP_CHANNEL = "doomshared_cleanup_fgs"

    /** In-memory registry of pending copy cleanups: sessionId → keepUntil. */
    private val pending = ConcurrentHashMap<String, Long>()

    fun scheduleCopyCleanup(context: Context, sessionId: String, keepMs: Long) {
        pending[sessionId] = System.currentTimeMillis() + keepMs
        // Accurate-enough: schedule a one-shot through AlarmManager.
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            context,
            sessionId.hashCode(),
            Intent(SWEEP_ACTION).apply {
                setClass(context, SweepReceiver::class.java)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            am.set(
                AlarmManager.RTC,
                System.currentTimeMillis() + keepMs + 5_000,
                pi,
            )
        }
    }

    /** Deletes our own expired/partial copies. NEVER touches source media. */
    fun sweep(context: Context): Int {
        val dir = File(context.cacheDir, "share")
        if (!dir.isDirectory) return 0
        val now = System.currentTimeMillis()
        var removed = 0
        dir.listFiles()?.forEach { f ->
            val id = f.name.substringBeforeLast('.')
            val keepUntil = pending[id]
            val expired = keepUntil?.let { now >= it } ?: false
            // Orphan: no registry entry after process restart → old files sweep too.
            val stale = f.lastModified() < now - ORPHAN_MS
            if (expired || stale) {
                if (f.delete()) {
                    pending.remove(id)
                    removed++
                }
            }
        }
        if (removed > 0) Log.i(TAG, "sweep removed $removed copies")
        return removed
    }

    fun sweepOnBoot(context: Context) {
        // Direct synchronous sweep — cache dir is small, no service cost.
        sweep(context)
    }

    private const val ORPHAN_MS = 10L * 60 * 1000

    /** Broadcast receiver that runs the sweep. */
    class SweepReceiver : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            sweep(context)
        }
    }
}

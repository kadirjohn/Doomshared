package dev.kc4ca.doomshared.cleanup

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns the temp-copy lifecycle: every copy created by ShareCopyManager is
 * registered here, kept for the receiver-access window, then deleted. Startup
 * sweep removes partial files from crashed runs (copy-in-progress never
 * deletes the source — Sweep only touches OUR cache dir).
 *
 * Redesign B6: pending schedule rows are persisted to an app-private
 * SharedPreferences file (NOT the remote-prefs bridge the module reads), and
 * the sweep revokes the URI grant before deleting. Rows carry the copy URI so
 * revocation survives process death. Cleanup for CLAIMED copies
 * (copyServed) is armed at target-open time for now + copyKeepMs by
 * TargetOpenedReceiver; unclaimed copies keep the prepare-time window.
 */
object CleanupScheduler {

    private const val TAG = "Doomshared.Cleanup"
    private const val SWEEP_ACTION = "dev.kc4ca.doomshared.SWEEP_COPIES"
    private const val PERSIST_FILE = "doomshared_cleanup"
    private const val PERSIST_KEY = "pending"

    /** In-memory mirror of the persisted rows: sessionId → (keepUntil, copyUri). */
    private data class Pending(val keepUntil: Long, val copyUri: String?)

    private val pending = ConcurrentHashMap<String, Pending>()

    /** copyKeepMs seçenekleri + pay — kopyanın izin penceresi (B6). */
    private const val ORPHAN_MS = 20L * 60 * 1000

    fun scheduleCopyCleanup(context: Context, sessionId: String, keepMs: Long) {
        scheduleCopyCleanup(context, sessionId, keepMs, copyUri = null)
    }

    /** B6: the row carries the served copy URI for grant revocation. */
    fun scheduleCopyCleanup(context: Context, sessionId: String, keepMs: Long, copyUri: String?) {
        val row = Pending(System.currentTimeMillis() + keepMs, copyUri)
        pending[sessionId] = row
        persist(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            context,
            sessionId.hashCode(),
            Intent(SWEEP_ACTION).apply { setClass(context, SweepReceiver::class.java) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching { am.set(AlarmManager.RTC, row.keepUntil + 5_000, pi) }
    }

    /** Deletes our own expired/partial copies. NEVER touches source media. */
    fun sweep(context: Context): Int {
        val shareDir = File(context.cacheDir, "share")
        if (!shareDir.isDirectory) return 0
        val now = System.currentTimeMillis()
        var removed = 0
        shareDir.listFiles()?.forEach { sessionDir ->
            if (!sessionDir.isDirectory) {
                // Legacy flat layout (pre-B3) / stray files.
                val id = sessionDir.name.substringBeforeLast('.')
                if (shouldRemove(id, sessionDir.lastModified(), now)) {
                    if (sessionDir.delete()) removed++
                }
                return@forEach
            }
            val id = sessionDir.name
            val row = pending[id]
            val anyFile = sessionDir.listFiles()?.firstOrNull { it.isFile }
            when {
                row != null && now >= row.keepUntil -> {
                    revoke(context, row.copyUri)
                    if (sessionDir.deleteRecursively()) {
                        pending.remove(id)
                        removed++
                    }
                }
                // Orphan: no registry row after a process restart — copies
                // older than the longest keep window sweep too.
                row == null && anyFile != null &&
                    anyFile.lastModified() < now - ORPHAN_MS -> {
                    if (sessionDir.deleteRecursively()) removed++
                }
            }
        }
        if (removed > 0) {
            Log.i(TAG, "sweep removed $removed copies")
            persist(context)
        }
        return removed
    }

    fun sweepOnBoot(context: Context) {
        loadPersisted(context)
        sweep(context)
    }

    /** Revoke the read grant before deleting the copy (B6). */
    private fun revoke(context: Context, copyUri: String?) {
        if (copyUri == null) return
        runCatching {
            context.revokeUriPermission(Uri.parse(copyUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { Log.w(TAG, "revokeUriPermission failed: ${it.message}") }
    }

    private fun shouldRemove(id: String, lastModified: Long, now: Long): Boolean {
        val row = pending[id]
        return when {
            row != null -> now >= row.keepUntil
            lastModified < now - ORPHAN_MS -> true
            else -> false
        }
    }

    // -------------------------------------------------------- persistence

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PERSIST_FILE, Context.MODE_PRIVATE)

    private fun persist(context: Context) {
        val json = JSONObject()
        pending.forEach { (id, row) ->
            json.put(id, JSONObject().put("until", row.keepUntil).put("uri", row.copyUri ?: ""))
        }
        prefs(context).edit().putString(PERSIST_KEY, json.toString()).apply()
    }

    private fun loadPersisted(context: Context) {
        if (pending.isNotEmpty()) return
        val raw = prefs(context).getString(PERSIST_KEY, null) ?: return
        runCatching {
            val json = JSONObject(raw)
            json.keys().forEach { id ->
                val row = json.getJSONObject(id)
                pending[id] = Pending(row.getLong("until"), row.optString("uri").ifEmpty { null })
            }
            Log.i(TAG, "restored ${pending.size} cleanup rows")
        }.onFailure { Log.w(TAG, "restoring cleanup rows failed: ${it.message}") }
    }

    /** Broadcast receiver that runs the sweep. */
    class SweepReceiver : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            sweep(context)
        }
    }

    // -------------------------------------------------------- test hooks

    @androidx.annotation.VisibleForTesting
    fun clearForTest() = pending.clear()

    @androidx.annotation.VisibleForTesting
    fun reloadForTest() {
        pending.clear()
    }

    @androidx.annotation.VisibleForTesting
    fun scheduleForTest(context: Context, id: String, keepUntil: Long, uri: String?) {
        pending[id] = Pending(keepUntil, uri)
    }

    @androidx.annotation.VisibleForTesting
    fun expireForTest(id: String) {
        pending[id]?.let { pending[id] = it.copy(keepUntil = System.currentTimeMillis() - 1) }
    }

    /** Expire a row in the PERSISTED file only (restart simulation). */
    @androidx.annotation.VisibleForTesting
    fun expirePersistedForTest(context: Context, id: String) {
        val raw = prefs(context).getString(PERSIST_KEY, null) ?: return
        runCatching {
            val json = org.json.JSONObject(raw)
            if (json.has(id)) {
                json.getJSONObject(id).put("until", System.currentTimeMillis() - 1)
                prefs(context).edit().putString(PERSIST_KEY, json.toString()).apply()
            }
        }
    }
}

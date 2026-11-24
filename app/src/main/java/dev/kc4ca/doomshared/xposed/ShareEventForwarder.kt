package dev.kc4ca.doomshared.xposed

import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridge from module code (running inside the hooked SystemUI process) to the
 * app's ShareFlowActivity.
 *
 * Delivery: explicit intent to a non-exported activity. The hooked process is
 * SystemUI (system uid) which holds the privilege to start non-exported
 * components of other packages.
 *
 * Dedup: SystemUI can hit Context.startActivity multiple times per share flow.
 * The same MediaStore URI observed again within [DEDUP_WINDOW_MS] is ignored so
 * one share = one session.
 */
internal object ShareEventForwarder {

    private const val TAG = "Doomshared.Fwd"
    private const val ACTION = "dev.kc4ca.doomshared.SHARE_STARTED"
    private const val APP_PKG = "dev.kc4ca.doomshared"
    private const val TARGET_CLASS = "$APP_PKG.share.ShareFlowActivity"
    private const val DEDUP_WINDOW_MS = 5_000L

    private const val EXTRA_SESSION_ID = "session_id"
    private const val EXTRA_SOURCE_URI = "source_uri"
    private const val EXTRA_MIME = "mime_type"
    private const val EXTRA_KIND = "capture_kind"
    private const val EXTRA_USER_HASH = "user_hash"

    private class Seen(val at: Long)

    private val recent = ConcurrentHashMap<String, Seen>()

    fun forward(ctx: Context, uri: String, mime: String, kind: String) {
        val now = SystemClock.elapsedRealtime()

        val existing = recent[uri]
        if (existing != null && now - existing.at < DEDUP_WINDOW_MS) {
            info { "duplicate share event for $uri; ignored" }
            return
        }
        recent[uri] = Seen(now)
        if (recent.size > 16) {
            recent.entries.removeIf { now - it.value.at > DEDUP_WINDOW_MS }
        }

        val sessionId = UUID.randomUUID().toString()
        val intent = Intent(ACTION).apply {
            setClassName(APP_PKG, TARGET_CLASS)
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SOURCE_URI, uri)
            putExtra(EXTRA_MIME, mime)
            putExtra(EXTRA_KIND, kind)
            putExtra(EXTRA_USER_HASH, Process.myUserHandle().hashCode())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { ctx.startActivity(intent) }
            .onFailure { error { "forward to app failed: ${it.message}" } }
    }

    private inline fun info(msg: () -> String) {
        DoomsharedModule.instance?.log(4, TAG, msg())
    }

    private inline fun error(msg: () -> String) {
        DoomsharedModule.instance?.log(6, TAG, msg())
    }
}

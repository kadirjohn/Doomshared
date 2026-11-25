package dev.kc4ca.doomshared.xposed

import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridge from module code (hooked processes) to the app.
 *
 * Two events, both explicit-intent deliveries to non-exported app components
 * (the hooked processes are system-privileged and may start them):
 *
 *  - SHARE_STARTED (from SystemUI): app registers the session and prepares
 *    the temp copy while the user is still looking at the SYSTEM chooser.
 *  - TARGET_OPENED (from IntentResolver): the user's chosen target actually
 *    launched — the positive-target signal. App shows the bubble / auto-deletes.
 *
 * Session linkage: TARGET_OPENED carries the source URI; the app matches it
 * against the most recent open session with the same URI (dedup window
 * guards double delivery).
 */
internal object ShareEventForwarder {

    private const val TAG = "Doomshared.Fwd"
    private const val APP_PKG = "dev.kc4ca.doomshared"

    const val ACTION_SHARE_STARTED = "dev.kc4ca.doomshared.SHARE_STARTED"
    const val ACTION_TARGET_OPENED = "dev.kc4ca.doomshared.TARGET_OPENED_TRAMPOLINE"

    private const val TARGET_ACTIVITY = "$APP_PKG.share.ShareFlowActivity"
    private const val TARGET_TRAMPOLINE = "$APP_PKG.share.TargetTrampolineActivity"

    private const val EXTRA_SESSION_ID = "session_id"
    private const val EXTRA_SOURCE_URI = "source_uri"
    private const val EXTRA_MIME = "mime_type"
    private const val EXTRA_KIND = "capture_kind"
    private const val EXTRA_USER_HASH = "user_hash"

    /** SystemUI → app: session start. */
    fun forwardShareStarted(ctx: Context, uri: String, mime: String, kind: String) {
        val now = SystemClock.elapsedRealtime()
        dedup(uri)?.let { /* recent duplicate; skip */ return }

        val sessionId = UUID.randomUUID().toString()
        val intent = Intent(ACTION_SHARE_STARTED).apply {
            setClassName(APP_PKG, TARGET_ACTIVITY)
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SOURCE_URI, uri)
            putExtra(EXTRA_MIME, mime)
            putExtra(EXTRA_KIND, kind)
            putExtra(EXTRA_USER_HASH, Process.myUserHandle().hashCode())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { ctx.startActivity(intent) }
            .onFailure { err(TAG) { "share-started forward failed: ${it.message}" } }
    }

    /**
     * IntentResolver/SystemUI → app: target actually launched.
     *
     * Delivery: explicit activity trampoline (NOT a broadcast — explicit
     * broadcasts from the resolver process to the app's non-exported
     * receiver proved unreliable on this ROM, while starting the app's
     * non-exported activities from the same privileged caller demonstrably
     * works: the SHARE_STARTED path uses exactly that and lands each time).
     */
    fun forwardTargetOpened(ctx: Context, uri: String) {
        val intent = Intent(ACTION_TARGET_OPENED).apply {
            setClassName(APP_PKG, TARGET_TRAMPOLINE)
            putExtra(EXTRA_SOURCE_URI, uri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { ctx.startActivity(intent) }
            .onFailure { err(TAG) { "target-opened forward failed: ${it.message}" } }
    }

    // --------------------------------------------------------------- dedup

    private class Seen(val at: Long)
    private val recent = ConcurrentHashMap<String, Seen>()
    private const val DEDUP_WINDOW_MS = 5_000L

    /** Returns non-null when this uri was seen within the dedup window. */
    private fun dedup(uri: String): Any? {
        val now = SystemClock.elapsedRealtime()
        val existing = recent[uri]
        return if (existing != null && now - existing.at < DEDUP_WINDOW_MS) {
            existing
        } else {
            recent[uri] = Seen(now)
            if (recent.size > 16) {
                recent.entries.removeIf { now - it.value.at > DEDUP_WINDOW_MS }
            }
            null
        }
    }

    private inline fun info(msg: () -> String) {
        DoomsharedModule.instance?.log(4, TAG, msg())
    }

    private inline fun err(tag: String, msg: () -> String) {
        DoomsharedModule.instance?.log(6, tag, msg())
    }
}

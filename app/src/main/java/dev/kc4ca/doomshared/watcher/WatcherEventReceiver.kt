package dev.kc4ca.doomshared.watcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.util.Log
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.MediaIdentity
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.share.ShareSessionDispatcher
import dev.kc4ca.doomshared.util.Broadcasts
import java.security.MessageDigest

/**
 * Receives share-resolved wake-up broadcasts from the notification-free
 * Shizuku daemon ([ShizukuShellUserService]).
 *
 * Strictly authenticated by:
 * 1. Active mode must be [CaptureMode.SHIZUKU] with `shizukuDaemonMode == true`.
 * 2. Constant-time match of the 128-bit per-install [Prefs.watcherToken] shared
 *    over Shizuku Binder IPC (blocks spoofing by any untrusted app on all API levels).
 */
class WatcherEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Broadcasts.ACTION_WATCHER_SHARE_RESOLVED) return

        val prefs = Prefs.get(context)
        if (prefs.captureMode != CaptureMode.SHIZUKU || !prefs.shizukuDaemonMode) {
            Log.i(TAG, "[SHIZUKU-DAEMON] ignored wake-up; mode=${prefs.captureMode.logTag} daemon=${prefs.shizukuDaemonMode}")
            return
        }

        val receivedToken = intent.getStringExtra(Broadcasts.EXTRA_WATCHER_TOKEN)
        val expectedToken = prefs.watcherToken
        if (receivedToken == null || !MessageDigest.isEqual(
                receivedToken.toByteArray(),
                expectedToken.toByteArray(),
            )
        ) {
            Log.w(TAG, "[SHIZUKU-DAEMON] rejected broadcast with invalid token")
            return
        }

        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID) ?: return
        val uriString = intent.getStringExtra(Broadcasts.EXTRA_SOURCE_URI) ?: return
        val mimeType = intent.getStringExtra(Broadcasts.EXTRA_MIME) ?: return
        val isVideo = intent.getBooleanExtra(Broadcasts.EXTRA_IS_VIDEO, false)
        val targetPkg = intent.getStringExtra(Broadcasts.EXTRA_TARGET_PKG)
        val verifyOwner = intent.getBooleanExtra(Broadcasts.EXTRA_VERIFY_OWNER, false)

        if (verifyOwner && !ownerCheck(context, uriString)) {
            Log.i(TAG, "[SHIZUKU-DAEMON] ignored non-SystemUI media URI: $uriString")
            return
        }

        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
        if (uri.scheme != "content") return

        val volume = uri.pathSegments.firstOrNull { seg ->
            seg != "video" && seg != "images" && seg != "media"
        } ?: "external"

        val session = ShareSession(
            id = sessionId,
            source = MediaIdentity(
                uri = uri,
                userHash = Process.myUserHandle().hashCode(),
                volume = volume,
                mimeType = mimeType,
            ),
            kind = if (isVideo) CaptureKind.SCREEN_RECORDING else CaptureKind.SCREENSHOT,
            startedAt = System.currentTimeMillis(),
        )

        Log.i(TAG, "[SHIZUKU] daemon wake-up session=$sessionId target=$targetPkg uri=$uriString")
        val started = ShareSessionDispatcher.onShareStarted(context, session, CaptureMode.SHIZUKU)
        if (!started) return

        ShareSessionDispatcher.onTargetOpened(
            context = context,
            sessionId = sessionId,
            uriString = uriString,
            copyServed = false,
            source = CaptureMode.SHIZUKU,
            targetPackage = targetPkg,
        )
    }

    /** Overridable in Robolectric tests where MediaStore is absent. */
    internal var ownerCheck: (Context, String) -> Boolean = MediaStoreOwnerCheck::isSystemUiOwnedMedia

    private companion object {
        const val TAG = "Doomshared.DaemonRcv"
    }
}

package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import android.util.Log
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * Receives the LSPosed chooser's target-launch signal on Doomshared's main thread.
 *
 * Enforces Gate 2 of strict mode isolation: only processes signals when
 * [Prefs.captureMode] is [CaptureMode.LSPOSED].
 */
class TargetOpenedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Broadcasts.ACTION_TARGET_OPENED) return

        val activeMode = Prefs.get(context).captureMode
        if (activeMode != CaptureMode.LSPOSED) {
            Log.i(TAG, "[LSPOSED] TargetOpenedReceiver ignored; active mode is ${activeMode.logTag}")
            return
        }

        if (android.os.Build.VERSION.SDK_INT >= 34 || senderPackageForTest != null || senderUidForTest >= 0) {
            val senderUid = senderUid()
            val senderPackage = senderPackage()
            if (senderPackage != Broadcasts.RESOLVER_PACKAGE || senderUid < 0 ||
                UserHandle.getUserHandleForUid(senderUid) != Process.myUserHandle()
            ) {
                Log.w(TAG, "rejected target signal from package=$senderPackage uid=$senderUid")
                return
            }
        }
        // On API 31–33 (Android 12–13), BroadcastReceiver.getSentFromPackage()
        // does not exist; the receiver is still protected by the privileged
        // START_ACTIVITY_AS_CALLER manifest permission plus UUID + URI match.

        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID) ?: return
        val uri = intent.getStringExtra(Broadcasts.EXTRA_SOURCE_URI) ?: return
        val copyServed = intent.getBooleanExtra(Broadcasts.EXTRA_COPY_SERVED, false)

        ShareSessionDispatcher.onTargetOpened(
            context = context,
            sessionId = sessionId,
            uriString = uri,
            copyServed = copyServed,
            source = CaptureMode.LSPOSED,
        )
    }

    /**
     * Sender identity, overridable in tests. Production path reads the
     * share-identity extras the system attaches to the ordered broadcast
     * (null in Robolectric — receivers there deliberately stay rejected).
     */
    internal var senderPackageForTest: String? = null
    internal var senderUidForTest: Int = -1

    private fun senderPackage(): String? = senderPackageForTest ?: if (android.os.Build.VERSION.SDK_INT >= 34) {
        getSentFromPackage()
    } else null

    private fun senderUid(): Int = if (senderUidForTest >= 0) {
        senderUidForTest
    } else if (android.os.Build.VERSION.SDK_INT >= 34) {
        getSentFromUid()
    } else -1

    private companion object {
        const val TAG = "Doomshared.Target"
    }
}

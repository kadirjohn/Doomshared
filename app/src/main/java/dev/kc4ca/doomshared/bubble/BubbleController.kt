package dev.kc4ca.doomshared.bubble

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * Decides HOW the manual-mode confirmation reaches the user:
 *
 *  - Overlay permitted → [BubbleService] shows the draggable bubble.
 *  - Overlay NOT permitted (denied or hidden by the target app) →
 *    notification fallback with an explicit confirm step.
 *
 * The decision is made at show time, not cached — the recipient app may hide
 * overlays precisely while it is in the foreground.
 */
object BubbleController {

    private const val TAG = "Doomshared.BubbleCtrl"

    fun show(context: Context, sessionId: String, dockLeft: Boolean = false) {
        if (canDrawOverlays(context)) {
            val i = Intent(context, BubbleService::class.java).apply {
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_DOCK_LEFT, dockLeft)
            }
            runCatching {
                context.startForegroundService(i)
                Log.i(TAG, "bubble service started for $sessionId dockLeft=$dockLeft")
            }.onFailure {
                Log.w(TAG, "bubble service failed: ${it.message}; falling back to notification")
                FallbackNotifier.show(context, sessionId)
            }
        } else {
            Log.i(TAG, "overlay permission missing; notification fallback for $sessionId")
            FallbackNotifier.show(context, sessionId)
        }
    }

    fun canDrawOverlays(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 23) Settings.canDrawOverlays(context) else false

    const val EXTRA_SESSION_ID = "session_id"
    const val EXTRA_DOCK_LEFT = "dock_left"
}

package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import android.util.Log
import dev.kc4ca.doomshared.bubble.BubbleController
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts

/** Receives the chooser's target launch signal on Doomshared's main thread. */
class TargetOpenedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Broadcasts.ACTION_TARGET_OPENED) return
        val senderUid = getSentFromUid()
        val senderPackage = getSentFromPackage()
        if (senderPackage != Broadcasts.RESOLVER_PACKAGE || senderUid < 0 ||
            UserHandle.getUserHandleForUid(senderUid) != Process.myUserHandle()
        ) {
            Log.w(TAG, "rejected target signal from package=$senderPackage uid=$senderUid")
            return
        }

        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID) ?: return
        val uri = intent.getStringExtra(Broadcasts.EXTRA_SOURCE_URI) ?: return
        if (SessionRepository.acceptTargetOpened(sessionId, uri) == null) {
            Log.i(TAG, "ignored target signal for inactive or mismatched session $sessionId")
            return
        }
        Log.i(TAG, "target opened for $sessionId")

        // The target receives the original URI and may open it after launch.
        // A private cache copy cannot protect sharing through that URI.
        if (Prefs.get(context).bubbleManualMode) {
            BubbleController.show(context, sessionId)
        } else {
            SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
    }

    private companion object {
        const val TAG = "Doomshared.Target"
    }
}

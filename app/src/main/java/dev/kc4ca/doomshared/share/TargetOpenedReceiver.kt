package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import android.util.Log
import dev.kc4ca.doomshared.bubble.BubbleController
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts

/** Receives the chooser's target launch signal on Doomshared's main thread. */
class TargetOpenedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Broadcasts.ACTION_TARGET_OPENED) return
        val senderUid = senderUid()
        val senderPackage = senderPackage()
        if (senderPackage != Broadcasts.RESOLVER_PACKAGE || senderUid < 0 ||
            UserHandle.getUserHandleForUid(senderUid) != Process.myUserHandle()
        ) {
            Log.w(TAG, "rejected target signal from package=$senderPackage uid=$senderUid")
            return
        }

        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID) ?: return
        val uri = intent.getStringExtra(Broadcasts.EXTRA_SOURCE_URI) ?: return
        val accepted = SessionRepository.acceptTargetOpened(sessionId, uri)
        if (accepted == null) {
            Log.i(TAG, "ignored target signal for inactive or mismatched session $sessionId")
            return
        }
        Log.i(TAG, "target opened for $sessionId")

        val prefs = Prefs.get(context)
        when {
            // Manual mode: the confirm bubble takes it from here.
            prefs.bubbleManualMode -> BubbleController.show(context, sessionId)

            // Auto mode (Phase 5): delete without prompt per media kind when
            // the user opted in AND the temp copy is ready (the receiver may
            // still be streaming the ORIGINAL uri; deleting before the copy
            // lands breaks the share — TEST-PLANI late-read row).
            copyReady(context, accepted.session.id) &&
                accepted.session.kind == CaptureKind.SCREENSHOT &&
                prefs.autoScreenshots -> autoDelete(context, sessionId)

            copyReady(context, accepted.session.id) &&
                accepted.session.kind == CaptureKind.SCREEN_RECORDING &&
                prefs.autoRecordings -> autoDelete(context, sessionId)

            // Neither enabled → treat as kept (no bubble, no deletion).
            else -> SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
    }

    /**
     * Sender identity, overridable in tests. Production path reads the
     * share-identity extras the system attaches to the ordered broadcast
     * (null in Robolectric — receivers there deliberately stay rejected).
     */
    internal var senderPackageForTest: String? = null
    internal var senderUidForTest: Int = -1

    private fun senderPackage(): String? = senderPackageForTest ?: getSentFromPackage()
    private fun senderUid(): Int = if (senderUidForTest >= 0) senderUidForTest else getSentFromUid()

    /**
     * The auto-delete precondition: our temp copy exists on disk (the
     * receiver may be about to stream the ORIGINAL uri; without a ready
     * copy an auto delete breaks the share — TEST-PLANI late-read row).
     */
    private fun copyReady(context: Context, sessionId: String): Boolean =
        dev.kc4ca.doomshared.copy.ShareCopyManager(context).copyExists(sessionId)

    private fun autoDelete(context: Context, sessionId: String) {
        when (val result = DeletionCoordinator.request(context, sessionId)) {
            is DeletionCoordinator.Attempt.DoneVerified -> {
                Log.i(TAG, "auto deletion verified for $sessionId")
                ResultNotifier.notifyDeleteDone(context, sessionId)
            }
            is DeletionCoordinator.Attempt.DialogRequired ->
                ResultNotifier.launchDeleteDialog(context, sessionId, result.intentSender)
            is DeletionCoordinator.Attempt.Failed -> {
                Log.w(TAG, "auto deletion failed for $sessionId: ${result.reason}")
                ResultNotifier.notifyDeleteFailed(context, sessionId)
            }
        }
    }

    private companion object {
        const val TAG = "Doomshared.Target"
    }
}

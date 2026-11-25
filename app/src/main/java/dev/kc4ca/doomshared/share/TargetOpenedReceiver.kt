package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.kc4ca.doomshared.bubble.BubbleController
import dev.kc4ca.doomshared.copy.CopyProbe
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession

/**
 * TARGET_OPENED event from the IntentResolver-side hook: the user's chosen
 * share target actually launched (the positive-target signal — the same
 * contract the plan document derives from AOSP's maybeSendShareResult).
 *
 * Matches the source URI against the most recent open session:
 *  - found + copy ready → manual: bubble; auto: deletion request
 *  - found + copy missing → session kept (safe)
 *  - not found → ignore (event for a share we never tracked)
 */
class TargetOpenedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "receiver invoked, action=${intent.action}")
        val uri = intent.getStringExtra(EXTRA_SOURCE_URI)
        if (uri == null) {
            Log.w(TAG, "receiver: EXTRA_SOURCE_URI missing — broadcast malformed")
            return
        }
        Log.i(TAG, "receiver: target-opened for uri=$uri")
        val entry = SessionRepository.findByUri(uri)
        if (entry == null) {
            Log.i(TAG, "target opened for untracked uri $uri; ignoring")
            return
        }
        val sessionId = entry.session.id
        if (SessionRepository.isTerminal(entry.stage)) {
            Log.w(TAG, "session $sessionId already terminal (${entry.stage}); ignoring")
            return
        }

        // Positive target signal received.
        SessionRepository.advance(sessionId, SessionStage.TARGET_OPEN)
        Log.i(TAG, "target opened for session $sessionId")

        val prefs = Prefs.get(context)
        val auto = when (entry.session.kind) {
            dev.kc4ca.doomshared.session.CaptureKind.SCREENSHOT -> prefs.autoScreenshots
            dev.kc4ca.doomshared.session.CaptureKind.SCREEN_RECORDING -> prefs.autoRecordings
        }

        if (auto) {
            if (!CopyProbe.existsFor(context, sessionId)) {
                Log.w(TAG, "auto: temp copy missing for $sessionId; keeping source")
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                return
            }
            when (val r = DeletionCoordinator.request(context, sessionId)) {
                is DeletionCoordinator.Attempt.DoneVerified ->
                    ResultNotifier.notifyDeleteDone(context, sessionId)
                is DeletionCoordinator.Attempt.DialogRequired ->
                    ResultNotifier.launchDeleteDialog(context, sessionId, r.intentSender)
                is DeletionCoordinator.Attempt.Failed ->
                    ResultNotifier.notifyDeleteFailed(context, sessionId)
            }
        } else if (prefs.bubbleManualMode) {
            BubbleController.show(context, sessionId)
        } else {
            SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
    }

    companion object {
        private const val TAG = "Doomshared.Target"
        const val ACTION = "dev.kc4ca.doomshared.TARGET_OPENED"
        const val EXTRA_SOURCE_URI = "source_uri"
    }
}

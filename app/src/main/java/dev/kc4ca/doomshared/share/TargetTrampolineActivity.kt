package dev.kc4ca.doomshared.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.kc4ca.doomshared.bubble.BubbleController
import dev.kc4ca.doomshared.copy.CopyProbe
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * Headless trampoline for the TARGET_OPENED signal (replaces the broadcast —
 * cross-process explicit broadcasts from the resolver proved unreliable on
 * this ROM, while starting a non-exported activity from the same privileged
 * caller demonstrably works: the module's SHARE_STARTED path does exactly
 * that and lands).
 *
 * Lifecycle: invisible, no history; routes the session to bubble/auto and
 * finishes immediately.
 */
class TargetTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "trampoline: target-opened arrived")

        val uri = intent.getStringExtra(TargetOpenedReceiver.EXTRA_SOURCE_URI)
        if (uri == null) {
            Log.w(TAG, "trampoline: missing EXTRA_SOURCE_URI")
            finish()
            return
        }

        val entry = SessionRepository.findByUri(uri)
        if (entry == null) {
            Log.w(TAG, "trampoline: no open session for uri=$uri — ignoring")
            finish()
            return
        }
        val sessionId = entry.session.id
        if (SessionRepository.isTerminal(entry.stage)) {
            Log.w(TAG, "trampoline: session $sessionId terminal (${entry.stage}) — ignoring")
            finish()
            return
        }

        SessionRepository.advance(sessionId, SessionStage.TARGET_OPEN)
        Log.i(TAG, "trampoline: TARGET_OPEN for session $sessionId")

        val prefs = Prefs.get(this)
        val auto = when (entry.session.kind) {
            dev.kc4ca.doomshared.session.CaptureKind.SCREENSHOT -> prefs.autoScreenshots
            dev.kc4ca.doomshared.session.CaptureKind.SCREEN_RECORDING -> prefs.autoRecordings
        }

        when {
            auto -> {
                if (!CopyProbe.existsFor(this, sessionId)) {
                    Log.w(TAG, "auto: temp copy missing for $sessionId; keeping source")
                    SessionRepository.advance(sessionId, SessionStage.KEPT)
                } else {
                    when (val r = DeletionCoordinator.request(this, sessionId)) {
                        is DeletionCoordinator.Attempt.DoneVerified ->
                            ResultNotifier.notifyDeleteDone(this, sessionId)
                        is DeletionCoordinator.Attempt.DialogRequired ->
                            ResultNotifier.launchDeleteDialog(this, sessionId, r.intentSender)
                        is DeletionCoordinator.Attempt.Failed ->
                            ResultNotifier.notifyDeleteFailed(this, sessionId)
                    }
                }
            }
            prefs.bubbleManualMode -> BubbleController.show(this, sessionId)
            else -> SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
        finish()
    }

    companion object {
        private const val TAG = "Doomshared.Trampoline"

        const val ACTION = "dev.kc4ca.doomshared.TARGET_OPENED_TRAMPOLINE"
        const val EXTRA_SOURCE_URI = "source_uri"
    }
}

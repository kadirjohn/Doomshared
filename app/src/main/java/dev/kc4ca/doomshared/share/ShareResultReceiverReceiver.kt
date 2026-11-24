package dev.kc4ca.doomshared.share

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.kc4ca.doomshared.copy.CopyProbe
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * The chooser's chosen-component callback lands here.
 *
 * This is THE positive-target signal (AOSP-documented EXTRA_CHOSEN_COMPONENT_
 * INTENT_SENDER contract). It fires only when a target actually launched.
 * Menu dismissed / Back / outside-tap: never fires → session times out KEPT.
 */
class ShareResultReceiverReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID)
            ?: return
        val entry = SessionRepository.get(sessionId) ?: return

        // Extract which component was chosen (useful for diagnostics/meta only;
        // deletion decision does NOT depend on which app was chosen).
        val chosen: ComponentName? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(
                Intent.EXTRA_CHOSEN_COMPONENT,
                ComponentName::class.java,
            )
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT)
        }
        Log.i(
            TAG,
            "target chosen for $sessionId → $chosen (stage=${entry.stage})",
        )

        if (SessionRepository.isTerminal(entry.stage)) {
            Log.w(TAG, "session $sessionId already terminal (${entry.stage}); ignoring duplicate")
            return
        }

        // Advance to TARGET_OPEN — idempotent under duplicate delivery.
        SessionRepository.advance(sessionId, SessionStage.TARGET_OPEN)

        val prefs = Prefs.get(context)
        val auto = when (entry.session.kind) {
            dev.kc4ca.doomshared.session.CaptureKind.SCREENSHOT -> prefs.autoScreenshots
            dev.kc4ca.doomshared.session.CaptureKind.SCREEN_RECORDING -> prefs.autoRecordings
        }

        if (auto) {
            // Auto mode contract (TEST-PLANI): target opened + temp copy ready.
            // The stage graph already guarantees AWAITING_TARGET was reached
            // (copy prepared); double-check the file still exists so a swept
            // or crashed copy can never allow an unshielded deletion.
            val copyReady = CopyProbe.existsFor(context, sessionId)
            if (!copyReady) {
                Log.w(TAG, "auto mode: temp copy missing for $sessionId; keeping source")
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                return
            }
            Log.i(TAG, "auto mode: requesting deletion for $sessionId")
            when (val attempt = dev.kc4ca.doomshared.delete.DeletionCoordinator.request(context, sessionId)) {
                is dev.kc4ca.doomshared.delete.DeletionCoordinator.Attempt.DoneVerified ->
                    Notify.deleteDone(context, sessionId)
                is dev.kc4ca.doomshared.delete.DeletionCoordinator.Attempt.DialogRequired ->
                    Notify.launchDeleteDialog(context, sessionId, attempt.intentSender)
                is dev.kc4ca.doomshared.delete.DeletionCoordinator.Attempt.Failed ->
                    Notify.deleteFailed(context, sessionId)
            }
        } else if (prefs.bubbleManualMode) {
            Log.i(TAG, "manual mode: showing bubble for $sessionId")
            dev.kc4ca.doomshared.bubble.BubbleController.show(context, sessionId)
        } else {
            // Manual mode disabled AND auto off → keep, silently.
            SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
    }

    /** Small notification surface — keeps receiver free of android.app imports. */
    private object Notify {
        fun deleteDone(context: Context, sessionId: String) {
            dev.kc4ca.doomshared.notify.ResultNotifier.notifyDeleteDone(context, sessionId)
        }

        fun deleteFailed(context: Context, sessionId: String) {
            dev.kc4ca.doomshared.notify.ResultNotifier.notifyDeleteFailed(context, sessionId)
        }

        fun launchDeleteDialog(
            context: Context,
            sessionId: String,
            sender: android.content.IntentSender,
        ) {
            dev.kc4ca.doomshared.notify.ResultNotifier.launchDeleteDialog(context, sessionId, sender)
        }
    }

    companion object {
        private const val TAG = "Doomshared.Result"
    }
}

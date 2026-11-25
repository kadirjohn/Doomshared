package dev.kc4ca.doomshared.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.kc4ca.doomshared.copy.ShareCopyManager
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * Invisible headless activity: the module starts it when the user hits Share
 * in the system capture flow (the system chooser is ALREADY launching — we
 * never open a second one).
 *
 * Responsibilities:
 *  1. Validate the module event; register the session (idempotent by id).
 *  2. Prepare the temp share copy silently while the user picks a target in
 *     the system chooser.
 *  3. If copy fails: session → ABORTED_COPY. The system share continues
 *     untouched (the user shares the ORIGINAL uri through the system flow
 *     — same behavior they'd get without Doomshared), source preserved.
 *
 * The positive-target signal arrives later via [TargetOpenedReceiver].
 */
class ShareFlowActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val session = EventParser.parse(intent)
        if (session == null) {
            Log.w(TAG, "invalid module event; finishing without action")
            finish()
            return
        }

        if (SessionRepository.get(session.id) != null) {
            Log.i(TAG, "duplicate session event ${session.id}; ignoring")
            finish()
            return
        }
        SessionRepository.put(session, SessionStage.PREPARING)

        prepareCopy(session)
        finish()
    }

    private fun prepareCopy(session: ShareSession) {
        val copyManager = ShareCopyManager(this)
        val copy = copyManager.prepare(session.id, session.source)

        if (copy == null) {
            SessionRepository.advance(session.id, SessionStage.ABORTED_COPY)
            Log.w(TAG, "copy failed for ${session.id}; system share continues with original")
            // No fallback intent of our own: the SYSTEM chooser is already on
            // screen (the module observed it launching). Doing nothing here is
            // exactly the plain-share fallback.
            return
        }

        SessionRepository.advance(session.id, SessionStage.AWAITING_TARGET)
        copyManager.scheduleCleanup(session.id, Prefs.get(this).copyKeepMs)
        Log.i(TAG, "copy ready for ${session.id} while system chooser is open")
    }

    companion object {
        private const val TAG = "Doomshared.Flow"
    }
}

package dev.kc4ca.doomshared.delete

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.util.Log
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * Coordinates a deletion request end-to-end; source of truth is the session
 * stage graph:
 *
 *   TARGET_OPEN ──(request)──▶ DELETE_REQUESTED ──(verified)──▶ DELETED_VERIFIED
 *                                │
 *                                ├─(verification failed)──▶ DELETE_FAILED (source kept)
 *                                └─(rejected/canceled)────▶ KEPT (source kept)
 *
 * Repeated requests are idempotent: only the first TARGET_OPEN→DELETE_REQUESTED
 * advance wins; duplicates see FAILED("in flight") or the dialog again.
 */
object DeletionCoordinator {

    private const val TAG = "Doomshared.Coord"

    const val ACTION_DELETE_DIALOG_RESULT = "dev.kc4ca.doomshared.DELETE_DIALOG_RESULT"
    const val EXTRA_SESSION_ID = "session_id"
    const val EXTRA_DIALOG_RESULT_CODE = "dialog_result_code"

    sealed class Attempt {
        data object DoneVerified : Attempt()
        data class DialogRequired(val intentSender: IntentSender) : Attempt()
        data class Failed(val reason: String) : Attempt()
    }

    /** Called by bubble-hold, notification confirm, or auto mode. */
    fun request(context: Context, sessionId: String): Attempt {
        val advanced = SessionRepository.advance(sessionId, SessionStage.DELETE_REQUESTED)
        if (advanced == null) {
            val current = SessionRepository.get(sessionId)
            return when {
                current?.stage == SessionStage.DELETE_REQUESTED ->
                    Attempt.Failed("deletion already in flight")

                current != null && SessionRepository.isTerminal(current.stage) ->
                    Attempt.Failed("session terminal (${current.stage})")

                else -> Attempt.Failed("session $sessionId missing or not deletable")
            }
        }

        val deleter = SourceDeleter(context)
        return when (val r = deleter.deletePermanently(advanced.session.source)) {
            is SourceDeleter.Result.VerifiedDeleted -> {
                SessionRepository.advance(sessionId, SessionStage.DELETED_VERIFIED)
                Log.i(TAG, "deletion verified for $sessionId")
                Attempt.DoneVerified
            }

            is SourceDeleter.Result.DialogRequired -> {
                Log.i(TAG, "delete-request dialog required for $sessionId")
                Attempt.DialogRequired(r.intentSender)
            }

            is SourceDeleter.Result.VerificationFailed -> {
                SessionRepository.advance(sessionId, SessionStage.DELETE_FAILED)
                Log.w(TAG, "verification failed for $sessionId: ${r.reason}")
                Attempt.Failed(r.reason)
            }

            is SourceDeleter.Result.Rejected -> {
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                Log.w(TAG, "rejected for $sessionId: ${r.reason}")
                Attempt.Failed(r.reason)
            }
        }
    }

    /** After the system delete-request dialog completes. */
    fun onDialogResult(context: Context, sessionId: String, ok: Boolean) {
        if (!ok) {
            SessionRepository.advance(sessionId, SessionStage.KEPT)
            Log.i(TAG, "delete dialog canceled for $sessionId; source kept")
            return
        }
        val entry = SessionRepository.get(sessionId) ?: return
        val deleter = SourceDeleter(context)
        when (val r = deleter.verifyAfterDialog(entry.session.source)) {
            is SourceDeleter.Result.VerifiedDeleted -> {
                SessionRepository.advance(sessionId, SessionStage.DELETED_VERIFIED)
                Log.i(TAG, "post-dialog deletion verified for $sessionId")
            }

            is SourceDeleter.Result.VerificationFailed -> {
                SessionRepository.advance(sessionId, SessionStage.DELETE_FAILED)
                Log.w(TAG, "post-dialog verification failed: ${r.reason}")
            }

            else -> {
                SessionRepository.advance(sessionId, SessionStage.DELETE_FAILED)
                Log.w(TAG, "unexpected post-dialog state for $sessionId")
            }
        }
    }

    /** PendingIntent that routes the system delete-request dialog result back to us. */
    fun dialogResultPendingIntent(context: Context, sessionId: String, initialCode: Int): PendingIntent {
        val intent = Intent(ACTION_DELETE_DIALOG_RESULT).apply {
            setClass(context, DeleteDialogResultReceiver::class.java)
            putExtra(EXTRA_SESSION_ID, sessionId)
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(
            context,
            sessionId.hashCode(),
            intent,
            flags,
        ).also { /* initialCode unused beyond request disambiguation */ }
    }

    /** Used by the trampoline failure path so a session never dangles. */
    fun markKept(sessionId: String) {
        SessionRepository.advance(sessionId, SessionStage.KEPT)
    }
}

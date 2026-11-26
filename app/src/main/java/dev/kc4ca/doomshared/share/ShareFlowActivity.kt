package dev.kc4ca.doomshared.share

import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.kc4ca.doomshared.copy.ShareCopyManager
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import java.util.concurrent.Executors

/**
 * Invisible headless activity: the module starts it when the user hits Share
 * in the system capture flow (the system chooser is ALREADY launching — we
 * never open a second one).
 *
 * Responsibilities:
 *  1. Validate the module event; register the session (idempotent by id).
 *  2. Prepare the temp share copy silently while the user picks a target in
 *     the system chooser — on a background thread (the copy may be a multi-
 *     GB recording with a SHA-256 pass; doing it on main risked an ANR in
 *     the flow the SystemUI module just started).
 *  3. If copy fails: session → ABORTED_COPY. The system share continues
 *     untouched (the user shares the ORIGINAL uri through the system flow
 *     — same behavior they'd get without Doomshared), source preserved.
 *
 * The positive-target signal arrives later via [TargetOpenedReceiver]. If it
 * arrives BEFORE the copy finishes, the receiver finds PREPARING and keeps
 * the session — manual mode still gets its bubble; the copy simply lands
 * later (the auto path re-checks readiness at delete time).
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

        // The module's event reaching us IS the live proof that the hook is
        // wired (Vector 2.2 remote-prefs editors are read-only, so the module
        // itself cannot record a heartbeat — A2 accuracy relies on this).
        Prefs.get(this).apply {
            hookActive = true
            lastHookHeartbeat = System.currentTimeMillis()
        }

        // Owner-requested capture-time debug window: tail our own logcat
        // into a file while the share resolves (bubble, deletion, any force
        // close) so bugs are inspectable afterwards from settings.
        runCatching {
            dev.kc4ca.doomshared.debug.DebugLog.beginSession(this, session.id)
        }

        val prefs = Prefs.get(this)
        if (!copyRequired(prefs, session.kind)) {
            // Observer architecture: the receiver reads the ORIGINAL uri —
            // the temp copy only serves as the auto-delete readiness gate.
            // Manual mode / auto-off sessions never auto-delete, so a copy
            // would be pure IO waste (GB-scale for recordings).
            SessionRepository.put(session, SessionStage.AWAITING_TARGET)
            Log.i(TAG, "no copy needed for ${session.id} (kind: ${session.kind})")
            finish()
            return
        }

        SessionRepository.put(session, SessionStage.PREPARING)
        prepareCopyAsync(session)
        finish()
    }

    /**
     * When a temp copy is prepared (redesign B3):
     *  - screenshots: ALWAYS (the swap gate serves them to targets and
     *    screenshots are small — both manual and auto modes benefit)
     *  - recordings: only when auto mode could delete them (the recording
     *    swap path is out of scope this round; the copy remains the auto
     *    readiness gate only)
     */
    private fun copyRequired(prefs: Prefs, kind: CaptureKind): Boolean {
        // "Kapalı" (copyKeepMs == 0): no temp copy at all. Manual long-press
        // deletes immediately exactly as the owner wants; auto mode's
        // copyServed gate naturally stays off without a copy.
        if (prefs.copyKeepMs <= 0) return false
        return when (kind) {
            CaptureKind.SCREENSHOT -> true
            CaptureKind.SCREEN_RECORDING -> !prefs.bubbleManualMode && prefs.autoRecordings
        }
    }

    private fun prepareCopyAsync(session: ShareSession) {
        COPY_EXECUTOR.execute {
            val copyManager = ShareCopyManager(this)
            val copy = copyManager.prepare(session.id, session.source)

            // Only PREPARING may be advanced by the copy result: if the
            // target already opened (TARGET_OPEN+) the session keeps its
            // stage — a late/failed copy must never abort an open session
            // (the delete path re-checks copy readiness itself).
            when (SessionRepository.get(session.id)?.stage) {
                SessionStage.PREPARING -> {
                    if (copy != null) {
                        SessionRepository.advance(session.id, SessionStage.AWAITING_TARGET)
                        // Cleanup timing (B6): a CLAIMED screenshot copy gets
                        // its keep-window armed at copyServed time (receiver
                        // starts reading then). READY-but-unclaimed copies
                        // still need a sweeper window — schedule the
                        // prepare-time fallback; a later claim re-arms it.
                        copyManager.scheduleCleanup(session.id, Prefs.get(this).copyKeepMs)
                        Log.i(TAG, "copy ready for ${session.id} while system chooser is open")
                    } else {
                        SessionRepository.advance(session.id, SessionStage.ABORTED_COPY)
                        Log.w(TAG, "copy failed for ${session.id}; system share continues with original")
                    }
                }
                else -> Log.i(
                    TAG, "copy result for ${session.id} after stage moved on; not advanced",
                )
            }
        }
    }

    companion object {
        private const val TAG = "Doomshared.Flow"

        /** Copies run here, not on main — 4 GiB + digest must never ANR. */
        private val COPY_EXECUTOR = Executors.newSingleThreadExecutor { r ->
            Thread(r, "doomshared-copy").apply { isDaemon = true }
        }
    }
}

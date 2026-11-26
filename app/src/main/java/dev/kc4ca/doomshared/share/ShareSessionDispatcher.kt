package dev.kc4ca.doomshared.share

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.kc4ca.doomshared.bubble.BubbleController
import dev.kc4ca.doomshared.cleanup.CleanupScheduler
import dev.kc4ca.doomshared.copy.ShareCopyManager
import dev.kc4ca.doomshared.debug.DebugLog
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import java.util.concurrent.Executors

/**
 * Single unified intake for all capture modes (LSPOSED, ROOT, SHIZUKU).
 *
 * Enforces strict mode isolation at the front door: a signal whose [source]
 * does not match the user's selected [Prefs.captureMode] is always dropped.
 */
object ShareSessionDispatcher {

    private const val TAG = "Doomshared.Dispatch"

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Copies run off-main — multi-GB recordings + SHA-256 must never ANR. */
    private val copyExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "doomshared-copy").apply { isDaemon = true }
    }

    /**
     * Register a newly observed capture share session and prepare its optional
     * temp copy in the background. Returns false if rejected by mode isolation
     * or duplicate session id.
     */
    fun onShareStarted(
        context: Context,
        session: ShareSession,
        source: CaptureMode,
    ): Boolean {
        val appContext = context.applicationContext
        val prefs = Prefs.get(appContext)
        if (prefs.captureMode != source) {
            Log.i(
                TAG,
                "[${source.logTag}] ignored share-started ${session.id}; active mode is ${prefs.captureMode.logTag}",
            )
            return false
        }

        if (SessionRepository.get(session.id) != null) {
            Log.i(TAG, "[${source.logTag}] duplicate session ${session.id}; ignoring")
            return false
        }

        if (source == CaptureMode.LSPOSED) {
            prefs.hookActive = true
            prefs.lastHookHeartbeat = System.currentTimeMillis()
        }

        runCatching {
            DebugLog.beginSession(appContext, session.id, mode = source.logTag)
        }

        if (!copyRequired(prefs, session.kind)) {
            SessionRepository.put(session, SessionStage.AWAITING_TARGET)
            Log.i(TAG, "[${source.logTag}] session ${session.id} awaiting target (no copy needed, kind=${session.kind})")
            return true
        }

        SessionRepository.put(session, SessionStage.PREPARING)
        prepareCopyAsync(appContext, session, source)
        return true
    }

    /**
     * Handle a verified target-app launch for [sessionId] and [uriString].
     * Safe to call from any thread — UI/overlay interactions hop to Main when
     * invoked from a background watcher thread, and stay synchronous when
     * already on Main (preserving Robolectric test determinism).
     */
    fun onTargetOpened(
        context: Context,
        sessionId: String,
        uriString: String,
        copyServed: Boolean,
        source: CaptureMode,
        targetPackage: String? = null,
    ): Boolean {
        val appContext = context.applicationContext
        val prefs = Prefs.get(appContext)
        if (prefs.captureMode != source) {
            Log.i(
                TAG,
                "[${source.logTag}] ignored target-opened $sessionId; active mode is ${prefs.captureMode.logTag}",
            )
            return false
        }

        val accepted = SessionRepository.acceptTargetOpened(sessionId, uriString)
        if (accepted == null) {
            Log.i(TAG, "[${source.logTag}] ignored target signal for inactive or mismatched session $sessionId")
            return false
        }
        Log.i(
            TAG,
            "[${source.logTag}] target opened for $sessionId" +
                (if (targetPackage != null) " target=$targetPackage" else ""),
        )

        if (copyServed) {
            SessionRepository.markCopyServed(sessionId)
            CleanupScheduler.scheduleCopyCleanup(
                appContext, sessionId, prefs.copyKeepMs,
                ShareCopyManager(appContext).copyUriFor(sessionId)?.toString(),
            )
        }

        runOnMain {
            when {
                // Manual mode (never shown when fullAutoMode is enabled).
                !prefs.fullAutoMode && prefs.bubbleManualMode -> BubbleController.show(appContext, sessionId)

                // Auto mode — screenshots: requires copyServed (B1 safety gate).
                accepted.copyServed &&
                    accepted.session.kind == CaptureKind.SCREENSHOT &&
                    prefs.autoScreenshots -> autoDelete(appContext, sessionId, source)

                // Auto mode — recordings: disk-copy readiness gate.
                copyReady(appContext, accepted.session.id) &&
                    accepted.session.kind == CaptureKind.SCREEN_RECORDING &&
                    prefs.autoRecordings -> autoDelete(appContext, sessionId, source)

                // Neither enabled → treat as kept (no bubble, no deletion).
                else -> SessionRepository.advance(sessionId, SessionStage.KEPT)
            }
        }
        return true
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun copyRequired(prefs: Prefs, kind: CaptureKind): Boolean {
        if (prefs.copyKeepMs <= 0) return false
        return when (kind) {
            CaptureKind.SCREENSHOT -> true
            CaptureKind.SCREEN_RECORDING -> !prefs.bubbleManualMode && prefs.autoRecordings
        }
    }

    private fun prepareCopyAsync(context: Context, session: ShareSession, source: CaptureMode) {
        copyExecutor.execute {
            val copyManager = ShareCopyManager(context)
            val copy = copyManager.prepare(session.id, session.source)

            when (SessionRepository.get(session.id)?.stage) {
                SessionStage.PREPARING -> {
                    if (copy != null) {
                        SessionRepository.advance(session.id, SessionStage.AWAITING_TARGET)
                        copyManager.scheduleCleanup(session.id, Prefs.get(context).copyKeepMs)
                        Log.i(TAG, "[${source.logTag}] copy ready for ${session.id}")
                    } else {
                        SessionRepository.advance(session.id, SessionStage.ABORTED_COPY)
                        Log.w(TAG, "[${source.logTag}] copy failed for ${session.id}; source preserved")
                    }
                }
                else -> Log.i(
                    TAG,
                    "[${source.logTag}] copy result for ${session.id} after stage moved on; not advanced",
                )
            }
        }
    }

    private fun copyReady(context: Context, sessionId: String): Boolean =
        ShareCopyManager(context).copyExists(sessionId)

    private fun autoDelete(context: Context, sessionId: String, source: CaptureMode) {
        when (val result = DeletionCoordinator.request(context, sessionId)) {
            is DeletionCoordinator.Attempt.DoneVerified -> {
                Log.i(TAG, "[${source.logTag}] auto deletion verified for $sessionId")
                ResultNotifier.notifyDeleteDone(context, sessionId)
            }
            is DeletionCoordinator.Attempt.DialogRequired ->
                ResultNotifier.launchDeleteDialog(context, sessionId, result.intentSender)
            is DeletionCoordinator.Attempt.Failed -> {
                Log.w(TAG, "[${source.logTag}] auto deletion failed for $sessionId: ${result.reason}")
                ResultNotifier.notifyDeleteFailed(context, sessionId)
            }
        }
    }
}

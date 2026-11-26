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
import java.util.concurrent.ConcurrentHashMap

/**
 * Single unified intake for all capture modes (LSPOSED, ROOT, SHIZUKU).
 *
 * Enforces strict mode isolation at the front door: a signal whose [source]
 * does not match the user's selected [Prefs.captureMode] is always dropped.
 */
object ShareSessionDispatcher {

    private const val TAG = "Doomshared.Dispatch"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingAutoDeletes = ConcurrentHashMap<String, Runnable>()

    /**
     * Register a newly observed capture share session.
     * Returns false if rejected by mode isolation or duplicate session id.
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

        SessionRepository.put(session, SessionStage.AWAITING_TARGET)
        Log.i(TAG, "[${source.logTag}] session ${session.id} awaiting target (kind=${session.kind})")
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

        val autoEnabledForKind = when (accepted.session.kind) {
            CaptureKind.SCREENSHOT -> prefs.autoScreenshots
            CaptureKind.SCREEN_RECORDING -> prefs.autoRecordings
        }

        runOnMain {
            when {
                // Manual mode: show delete bubble unless full auto mode hides it.
                !prefs.fullAutoMode && prefs.bubbleManualMode ->
                    BubbleController.show(appContext, sessionId)

                // Auto mode: delete immediately (delay == 0) or after the user's delay.
                autoEnabledForKind -> {
                    val delayMs = prefs.copyKeepMs.coerceAtLeast(0L)
                    if (delayMs <= 0L) {
                        autoDelete(appContext, sessionId, source)
                    } else {
                        scheduleDelayedAutoDelete(appContext, sessionId, delayMs, source)
                    }
                }

                // Neither enabled → treat as kept (no bubble, no deletion).
                else -> SessionRepository.advance(sessionId, SessionStage.KEPT)
            }
        }
        return true
    }

    private fun scheduleDelayedAutoDelete(
        context: Context,
        sessionId: String,
        delayMs: Long,
        source: CaptureMode,
    ) {
        pendingAutoDeletes.remove(sessionId)?.let { mainHandler.removeCallbacks(it) }
        // Extend debug log capture window so the delayed deletion lands in the log.
        DebugLog.extendWindow(delayMs + 15_000L)
        Log.i(TAG, "[${source.logTag}] auto-delete scheduled for $sessionId in ${delayMs}ms")

        val task = Runnable {
            pendingAutoDeletes.remove(sessionId)
            val current = SessionRepository.get(sessionId)
            if (current == null || current.stage != SessionStage.TARGET_OPEN) {
                Log.i(TAG, "[${source.logTag}] delayed auto-delete skipped for $sessionId (stage=${current?.stage})")
                return@Runnable
            }
            Log.i(TAG, "[${source.logTag}] delayed auto-delete firing for $sessionId after ${delayMs}ms")
            autoDelete(context, sessionId, source)
        }
        pendingAutoDeletes[sessionId] = task
        mainHandler.postDelayed(task, delayMs)
    }

    internal fun cancelPendingAutoDeletesForTest() {
        pendingAutoDeletes.values.forEach { mainHandler.removeCallbacks(it) }
        pendingAutoDeletes.clear()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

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

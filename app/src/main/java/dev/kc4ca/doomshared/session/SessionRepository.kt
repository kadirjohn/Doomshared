package dev.kc4ca.doomshared.session

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory session store. Single process (the app process) owns it; the module
 * process only ever sends "share started" events with a fresh UUID it generated,
 * so there is no shared mutable state across processes.
 *
 * Expiry: sessions older than [MAX_AGE_MS] without a terminal stage are dropped
 * by [sweep] on next interaction — a stale resurrecting callback can never
 * trigger deletion.
 */
object SessionRepository {

    private const val TAG = "Doomshared.Session"
    private const val MAX_AGE_MS = 10L * 60 * 1000 // 10 min
    private const val MAX_ENTRIES = 32

    data class Entry(
        val session: ShareSession,
        val stage: SessionStage,
        /**
         * True once the resolver claimed our copy URI for the target app
         * (redesign B4/B6). NOT a stage: claiming does not move the session
         * along, it just records that the receiver holds our FileProvider URI,
         * so cleanup timing (copyKeepMs) and the screenshot auto-delete gate
         * key off it.
         */
        val copyServed: Boolean = false,
    )

    private val sessions = ConcurrentHashMap<String, Entry>()

    /** Injectable clock — tests control time to exercise the sweep/expiry path. */
    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    fun put(session: ShareSession, stage: SessionStage = SessionStage.PREPARING) {
        sweep()
        sessions[session.id] = Entry(session, stage)
        // Bounded growth: drop oldest non-terminal entries beyond capacity.
        if (sessions.size > MAX_ENTRIES) {
            sessions.entries.sortedBy { it.value.session.startedAt }
                .take(sessions.size - MAX_ENTRIES)
                .forEach { (k, v) ->
                    if (!isTerminal(v.stage)) sessions.remove(k)
                }
        }
        Log.d(TAG, "put ${session.id} stage=$stage src=${session.source.uri}")
    }

    fun get(id: String): Entry? = sessions[id]

    /**
     * Accept a single target signal for this chooser's prepared capture.
     * PREPARING is also acceptable: since the copy moved to a background
     * thread, the user can pick a target before the copy lands — the session
     * must still open (the bubble does not need the copy; the delete path
     * re-checks readiness itself).
     */
    fun acceptTargetOpened(sessionId: String, uriString: String): Entry? {
        val entry = sessions[sessionId] ?: return null
        if ((entry.stage != SessionStage.AWAITING_TARGET &&
                entry.stage != SessionStage.PREPARING) ||
            entry.session.startedAt < clock() - MAX_AGE_MS ||
            entry.session.source.uri.toString() != uriString
        ) return null

        val opened = entry.copy(stage = SessionStage.TARGET_OPEN)
        return if (sessions.replace(sessionId, entry, opened)) opened else null
    }

    /**
     * Atomically mark the session's copy as served (B4: idempotent claim).
     * Returns true when THIS call set the flag; repeat calls return true
     * while the session exists and had already been served.
     */
    fun markCopyServed(sessionId: String): Boolean {
        var served = false
        sessions.computeIfPresent(sessionId) { _, entry ->
            served = true
            if (entry.copyServed) entry else entry.copy(copyServed = true)
        }
        return served
    }

    /** Advance stage with a one-way guard: terminal stages never change. */
    fun advance(id: String, to: SessionStage): Entry? {
        val current = sessions[id] ?: return null
        if (isTerminal(current.stage)) {
            Log.w(TAG, "advance($id → $to) blocked: terminal ${current.stage}")
            return null
        }
        val next = current.copy(stage = to)
        sessions[id] = next
        Log.d(TAG, "advance $id ${current.stage} → $to")
        return next
    }

    fun remove(id: String) {
        sessions.remove(id)
    }

    fun isTerminal(stage: SessionStage): Boolean = when (stage) {
        SessionStage.DELETED_VERIFIED,
        SessionStage.DELETE_FAILED,
        SessionStage.KEPT,
        SessionStage.ABORTED_COPY,
        -> true
        else -> false
    }

    /** Drop expired non-terminal sessions. Never touches terminal ones (they self-expire on read). */
    private fun sweep() {
        val cutoff = clock() - MAX_AGE_MS
        sessions.entries.removeIf { (_, e) ->
            !isTerminal(e.stage) && e.session.startedAt < cutoff
        }
    }

    @Suppress("unused")
    fun clearForTesting() = sessions.clear()
}

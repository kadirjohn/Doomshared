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
     * Most recent NON-TERMINAL session whose source uri matches — the
     * URI-shaped join key between the module's SHARE_STARTED and the
     * resolver's TARGET_OPENED events.
     */
    fun findByUri(uriString: String): Entry? =
        sessions.values
            .filter { !isTerminal(it.stage) && it.session.source.uri.toString() == uriString }
            .maxByOrNull { it.session.startedAt }

    /** Accept a single target signal for this chooser's prepared capture. */
    fun acceptTargetOpened(sessionId: String, uriString: String): Entry? {
        val entry = sessions[sessionId] ?: return null
        if (entry.stage != SessionStage.AWAITING_TARGET ||
            entry.session.startedAt < clock() - MAX_AGE_MS ||
            entry.session.source.uri.toString() != uriString
        ) return null

        val opened = entry.copy(stage = SessionStage.TARGET_OPEN)
        return if (sessions.replace(sessionId, entry, opened)) opened else null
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

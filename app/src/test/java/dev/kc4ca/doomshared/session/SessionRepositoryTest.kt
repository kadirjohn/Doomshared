package dev.kc4ca.doomshared.session

import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * In-memory session store behavior: one-way stage guard, sweep expiry under
 * a controllable clock, and bounded-capacity eviction.
 *
 * Robolectric (not plain JUnit) because ShareSession carries a real Uri and
 * android.util.Log calls must not throw.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionRepositoryTest {

    private var fakeNow = 0L

    @Before
    fun setUp() {
        SessionRepository.clearForTesting()
        fakeNow = 1_000_000L
        SessionRepository.clock = { fakeNow }
    }

    @After
    fun tearDown() {
        // Restore the real clock so other test classes are unaffected.
        SessionRepository.clock = System::currentTimeMillis
        SessionRepository.clearForTesting()
    }

    private fun session(id: String, startedAt: Long = fakeNow): ShareSession =
        ShareSession(
            id = id,
            source = MediaIdentity(
                uri = Uri.parse("content://media/external/images/media/$id"),
                userHash = 42,
                volume = "external",
                mimeType = "image/png",
            ),
            kind = CaptureKind.SCREENSHOT,
            startedAt = startedAt,
        )

    // ------------------------------------------------------------ put / get

    @Test
    fun `put stores session with default PREPARING stage`() {
        val s = session("s1")
        SessionRepository.put(s)

        val entry = SessionRepository.get("s1")
        assertNotNull(entry)
        assertEquals(SessionStage.PREPARING, entry?.stage)
        assertEquals(s, entry?.session)
    }

    @Test
    fun `put with explicit stage stores that stage`() {
        val s = session("s2")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)

        assertEquals(SessionStage.AWAITING_TARGET, SessionRepository.get("s2")?.stage)
    }

    @Test
    fun `get unknown id returns null`() {
        assertNull(SessionRepository.get("missing"))
    }

    @Test
    fun `remove drops the session`() {
        SessionRepository.put(session("s3"))
        assertNotNull(SessionRepository.get("s3"))

        SessionRepository.remove("s3")
        assertNull(SessionRepository.get("s3"))
    }

    // --------------------------------------------------------------- advance

    @Test
    fun `advance moves stage forward and returns updated entry`() {
        SessionRepository.put(session("s4"))

        val advanced = SessionRepository.advance("s4", SessionStage.TARGET_OPEN)

        assertNotNull(advanced)
        assertEquals(SessionStage.TARGET_OPEN, advanced?.stage)
        assertEquals(SessionStage.TARGET_OPEN, SessionRepository.get("s4")?.stage)
    }

    @Test
    fun `advance on unknown id returns null`() {
        assertNull(SessionRepository.advance("ghost", SessionStage.KEPT))
    }

    @Test
    fun `advance after DELETED_VERIFIED returns null and stage is frozen`() {
        SessionRepository.put(session("t1"))
        SessionRepository.advance("t1", SessionStage.DELETE_REQUESTED)
        SessionRepository.advance("t1", SessionStage.DELETED_VERIFIED)

        assertNull(SessionRepository.advance("t1", SessionStage.PREPARING))
        assertEquals(SessionStage.DELETED_VERIFIED, SessionRepository.get("t1")?.stage)
    }

    @Test
    fun `advance after KEPT returns null and stage is frozen`() {
        SessionRepository.put(session("t2"))
        SessionRepository.advance("t2", SessionStage.KEPT)

        assertNull(SessionRepository.advance("t2", SessionStage.DELETE_REQUESTED))
        assertEquals(SessionStage.KEPT, SessionRepository.get("t2")?.stage)
    }

    @Test
    fun `advance after DELETE_FAILED returns null and stage is frozen`() {
        SessionRepository.put(session("t3"))
        SessionRepository.advance("t3", SessionStage.DELETE_REQUESTED)
        SessionRepository.advance("t3", SessionStage.DELETE_FAILED)

        assertNull(SessionRepository.advance("t3", SessionStage.DELETED_VERIFIED))
        assertEquals(SessionStage.DELETE_FAILED, SessionRepository.get("t3")?.stage)
    }

    @Test
    fun `advance after ABORTED_COPY returns null and stage is frozen`() {
        SessionRepository.put(session("t4"))
        SessionRepository.advance("t4", SessionStage.ABORTED_COPY)

        assertNull(SessionRepository.advance("t4", SessionStage.AWAITING_TARGET))
        assertEquals(SessionStage.ABORTED_COPY, SessionRepository.get("t4")?.stage)
    }

    @Test
    fun `isTerminal marks exactly the four terminal stages`() {
        val terminal = setOf(
            SessionStage.DELETED_VERIFIED,
            SessionStage.DELETE_FAILED,
            SessionStage.KEPT,
            SessionStage.ABORTED_COPY,
        )
        SessionStage.entries.forEach { stage ->
            assertEquals(terminal.contains(stage), SessionRepository.isTerminal(stage))
        }
    }

    // ----------------------------------------------------------------- sweep

    @Test
    fun `sweep drops non-terminal sessions older than 10 minutes`() {
        SessionRepository.put(session("old", startedAt = fakeNow))
        // Session was started "now"; advance the wall clock past MAX_AGE_MS.
        fakeNow += 10L * 60 * 1000 + 1

        // Any later interaction triggers the internal sweep.
        SessionRepository.put(session("fresh", startedAt = fakeNow))

        assertNull(SessionRepository.get("old"))
        assertNotNull(SessionRepository.get("fresh"))
    }

    @Test
    fun `session started just before cutoff is dropped once window has fully elapsed`() {
        // startedAt = T-1; after the clock moves +10min the cutoff is exactly T,
        // so startedAt < cutoff holds → dropped.
        SessionRepository.put(session("edge", startedAt = fakeNow - 1))
        fakeNow += 10L * 60 * 1000

        SessionRepository.put(session("probe", startedAt = fakeNow))

        assertNull(SessionRepository.get("edge"))
    }

    @Test
    fun `sweep never touches terminal sessions even when far expired`() {
        // Register, then age far beyond MAX_AGE_MS.
        SessionRepository.put(session("done", startedAt = fakeNow))
        SessionRepository.advance("done", SessionStage.KEPT)
        fakeNow += 60L * 60 * 1000 // one hour

        SessionRepository.put(session("other", startedAt = fakeNow))

        assertEquals(SessionStage.KEPT, SessionRepository.get("done")?.stage)
    }

    @Test
    fun `sweep keeps non-terminal sessions younger than the cutoff`() {
        SessionRepository.put(session("young", startedAt = fakeNow))
        fakeNow += 10L * 60 * 1000 - 1 // still inside the window

        SessionRepository.put(session("probe", startedAt = fakeNow))

        assertNotNull(SessionRepository.get("young"))
    }

    // ---------------------------------------------------------- bounded size

    @Test
    fun `exceeding MAX_ENTRIES evicts oldest non-terminal sessions`() {
        // Fill with 33 sessions, each one ms newer than the last.
        repeat(33) { i ->
            SessionRepository.put(session("n$i", startedAt = fakeNow + i))
        }

        // The 32 newest must survive; the oldest non-terminal ones get dropped.
        var survivors = 0
        repeat(33) { i ->
            if (SessionRepository.get("n$i") != null) survivors++
        }
        // Eviction only removes non-terminal entries *until back at capacity;
        // with all non-terminal, exactly MAX_ENTRIES remain.
        assertEquals(32, survivors)
        assertNull(SessionRepository.get("n0"))
        assertNotNull(SessionRepository.get("n32"))
    }

    @Test
    fun `terminal sessions are protected from capacity eviction`() {
        // Make the oldest entries terminal — they must NOT be evicted.
        repeat(32) { i ->
            SessionRepository.put(session("k$i", startedAt = fakeNow + i))
            SessionRepository.advance("k$i", SessionStage.KEPT)
        }
        // This 33rd put overflows capacity; eviction walks oldest-first
        // but may not remove terminal ones.
        SessionRepository.put(session("overflow", startedAt = fakeNow + 100))

        repeat(32) { i ->
            assertNotNull("terminal k$i must survive capacity eviction", SessionRepository.get("k$i"))
        }
        assertNotNull(SessionRepository.get("overflow"))
    }

    // -------------------------------------------------------- findByUri

    /**
     * findByUri is the v0.2 join key: the resolver-side TARGET_OPENED event
     * carries only the source URI — it must resolve to the most recent open
     * session with that URI, never to a terminal one (a stale resurrecting
     * callback must not re-trigger anything).
     */
    @Test
    fun `findByUri returns most recent non-terminal session for uri`() {
        val old = session("older", startedAt = fakeNow)
        val fresh = session("newer", startedAt = fakeNow + 50)
        // Same source URI for both.
        SessionRepository.put(old.copy(source = old.source))
        SessionRepository.put(fresh.copy(source = fresh.source))

        // Advance only the true flow's early session (same uri here; craft distinct uris):
        SessionRepository.clearForTesting()

        val uriA = Uri.parse("content://media/external/images/media/100")
        val uriB = Uri.parse("content://media/external/images/media/101")
        val a1 = ShareSession(
            id = "a1", source = MediaIdentity(uriA, 42, "external", "image/png"),
            kind = CaptureKind.SCREENSHOT, startedAt = fakeNow,
        )
        val a2 = ShareSession(
            id = "a2", source = MediaIdentity(uriA, 42, "external", "image/png"),
            kind = CaptureKind.SCREENSHOT, startedAt = fakeNow + 10,
        )
        val b = ShareSession(
            id = "b", source = MediaIdentity(uriB, 42, "external", "image/png"),
            kind = CaptureKind.SCREENSHOT, startedAt = fakeNow + 20,
        )
        SessionRepository.put(a1, SessionStage.ABORTED_COPY) // terminal
        SessionRepository.put(a2, SessionStage.AWAITING_TARGET)
        SessionRepository.put(b, SessionStage.AWAITING_TARGET)

        val hit = SessionRepository.findByUri(uriA.toString())
        assertNotNull(hit)
        assertEquals("must match the non-terminal one, not the terminal", "a2", hit!!.session.id)

        val hitB = SessionRepository.findByUri(uriB.toString())
        assertNotNull(hitB)
        assertEquals("b", hitB!!.session.id)
    }

    @Test
    fun `findByUri returns null for unknown or all-terminal uris`() {
        val uriC = Uri.parse("content://media/external/video/media/9")
        SessionRepository.put(
            ShareSession(
                id = "c", source = MediaIdentity(uriC, 42, "external", "video/mp4"),
                kind = CaptureKind.SCREEN_RECORDING, startedAt = fakeNow,
            ),
            SessionStage.DELETED_VERIFIED,
        )
        assertNull("terminal-only uri must not resolve", SessionRepository.findByUri(uriC.toString()))
        assertNull("unknown uri must not resolve", SessionRepository.findByUri("content://media/external/images/media/9999"))
    }
}

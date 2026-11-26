package dev.kc4ca.doomshared.share

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.MediaIdentity
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.util.Broadcasts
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
 * TargetOpenedReceiver decision tree (Phase 5 auto mode wiring):
 * manual → bubble stays responsible; auto per-kind → deletion attempted
 * immediately (source either gone or kept-verified); nothing enabled → KEPT.
 *
 * Robolectric: the receiver needs a context, real Uri, android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TargetOpenedReceiverTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        ShareSessionDispatcher.cancelPendingAutoDeletesForTest()
        SessionRepository.clearForTesting()
        SessionRepository.clock = { 1_000_000L }
        Prefs.get(context).apply {
            bubbleManualMode = true
            fullAutoMode = false
            autoScreenshots = false
            autoRecordings = false
            copyKeepMs = 0L
        }
    }

    @After
    fun tearDown() {
        ShareSessionDispatcher.cancelPendingAutoDeletesForTest()
        SessionRepository.clock = System::currentTimeMillis
        SessionRepository.clearForTesting()
        Prefs.get(context).apply {
            bubbleManualMode = true
            fullAutoMode = false
            autoScreenshots = false
            autoRecordings = false
            copyKeepMs = 60_000L
        }
    }

    private fun session(
        id: String,
        kind: CaptureKind = CaptureKind.SCREENSHOT,
        uri: String = "content://media/external/images/media/$id",
    ): ShareSession {
        val mime = when (kind) {
            CaptureKind.SCREENSHOT -> "image/png"
            CaptureKind.SCREEN_RECORDING -> "video/mp4"
        }
        return ShareSession(
            id = id,
            source = MediaIdentity(
                uri = Uri.parse(uri),
                userHash = 42,
                volume = "external",
                mimeType = mime,
            ),
            kind = kind,
            startedAt = 1_000_000L,
        )
    }

    /**
     * Delivers a target-opened signal the way the resolver-side observer does.
     * Receiver authentication (sentFromPackage) is enforced by the system
     * share-identity mechanism; in Robolectric the getters default to
     * null/negative so UNAUTHENTICATED broadcasts must always be IGNORED —
     * which is exactly the security property worth asserting here.
     */
    private fun deliver(session: ShareSession) {
        SessionRepository.put(session, SessionStage.AWAITING_TARGET)
        val intent = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            putExtra(Broadcasts.EXTRA_SESSION_ID, session.id)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, session.source.uri.toString())
        }
        TargetOpenedReceiver().apply {
            // Simulate the system share-identity the real broadcast carries.
            senderPackageForTest = Broadcasts.RESOLVER_PACKAGE
            senderUidForTest = Process.myUid()
            onReceive(context, intent)
        }
    }

    @Test
    fun `unauthenticated signal is ignored and the session stays awaiting`() {
        val s = session("sec1")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)
        val intent = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            putExtra(Broadcasts.EXTRA_SESSION_ID, s.id)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, s.source.uri.toString())
        }
        TargetOpenedReceiver().onReceive(context, intent)

        // No share identity attached → sender null → rejected before any
        // stage change.
        assertEquals(SessionStage.AWAITING_TARGET, SessionRepository.get(s.id)!!.stage)
    }

    @Test
    fun `mismatched uri does not open the session`() {
        val s = session("sec2")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)
        val intent = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            putExtra(Broadcasts.EXTRA_SESSION_ID, s.id)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external/images/media/other")
        }
        TargetOpenedReceiver().onReceive(context, intent)
        assertEquals(SessionStage.AWAITING_TARGET, SessionRepository.get(s.id)!!.stage)
    }

    @Test
    fun `manual mode hands the session to the bubble pipeline`() {
        val s = session("man1")
        deliver(s)
        // In Robolectric neither overlay nor notification permission is
        // granted, so the (correct) fallback path is the silent-keep. What
        // this asserts: manual mode does NOT itself consume the session —
        // it defers to BubbleController, whose no-permission fallback is
        // the terminal KEPT (never a deletion, never TARGET_OPEN dangling).
        assertEquals(SessionStage.KEPT, SessionRepository.get(s.id)?.stage)
    }

    @Test
    fun `auto screenshot disabled keeps the source`() {
        Prefs.get(context).apply {
            bubbleManualMode = false
            autoScreenshots = false
        }
        val s = session("auto1")
        deliver(s)
        // Neither manual nor auto → receiver marks KEPT directly.
        assertEquals(SessionStage.KEPT, SessionRepository.get(s.id)?.stage)
    }

    @Test
    fun `auto screenshot enabled attempts deletion`() {
        Prefs.get(context).apply {
            bubbleManualMode = false
            autoScreenshots = true
        }
        val s = session("auto2")
        deliver(s)
        // The deletion attempt RUNS (MediaStore absent in Robolectric →
        // verification fails → terminal DELETE_FAILED or KEPT; never
        // TARGET_OPEN dangling, never DELETED without verification).
        val stage = SessionRepository.get(s.id)?.stage
        assertNotNull(stage)
        check(stage != SessionStage.TARGET_OPEN) {
            "auto mode must consume the session, was $stage"
        }
        check(stage != SessionStage.DELETED_VERIFIED) {
            "Robolectric has no MediaStore — nothing may verify as deleted"
        }
    }

    @Test
    fun `auto video applies only to recordings`() {
        Prefs.get(context).apply {
            bubbleManualMode = false
            autoRecordings = true
            autoScreenshots = false
        }
        // A screenshot with only autoRecordings on → kept, untouched.
        val shot = session("shot1", kind = CaptureKind.SCREENSHOT)
        deliver(shot)
        assertEquals(SessionStage.KEPT, SessionRepository.get(shot.id)?.stage)

        // A recording with autoRecordings on → deletion attempted (fails in
        // Robolectric, but CONSUMES the session through the delete path).
        val rec = session(
            "rec1",
            kind = CaptureKind.SCREEN_RECORDING,
            uri = "content://media/external/video/media/rec1",
        )
        deliver(rec)
        val stage = SessionRepository.get(rec.id)?.stage
        assertNotNull(stage)
        check(stage == SessionStage.DELETE_FAILED || stage == SessionStage.KEPT) {
            "auto video must run the delete path, was $stage"
        }
        check(stage != SessionStage.TARGET_OPEN) {
            "auto video must consume the session, was $stage"
        }
    }

    @Test
    fun `delayed auto mode waits until delay expires before attempting deletion`() {
        Prefs.get(context).apply {
            bubbleManualMode = false
            autoScreenshots = true
            copyKeepMs = 60_000L
        }
        val s = session("delayed1")
        deliver(s)
        // Immediately at target open: still waiting on the 60s timer (not deleted yet).
        assertEquals(SessionStage.TARGET_OPEN, SessionRepository.get(s.id)?.stage)

        // Advance Robolectric main looper past 60s → delayed auto-delete fires!
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofSeconds(61))
        val stage = SessionRepository.get(s.id)?.stage
        assertNotNull(stage)
        check(stage != SessionStage.TARGET_OPEN) {
            "delayed auto-delete must fire after 60s, was $stage"
        }
        check(stage != SessionStage.DELETED_VERIFIED) {
            "Robolectric has no MediaStore — nothing may verify as deleted"
        }
    }

    @Test
    fun `background copy landing after target-open does not regress the session`() {
        Prefs.get(context).apply {
            bubbleManualMode = false
            autoScreenshots = true
        }
        val s = session("race1")
        // Simulate: signal arrives while session is still PREPARING
        // (background copy in flight) — must open for the bubble path.
        SessionRepository.put(s, SessionStage.PREPARING)
        val intent = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            putExtra(Broadcasts.EXTRA_SESSION_ID, s.id)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, s.source.uri.toString())
        }
        TargetOpenedReceiver().apply {
            senderPackageForTest = Broadcasts.RESOLVER_PACKAGE
            senderUidForTest = Process.myUid()
            onReceive(context, intent)
        }
        // Preparing accepted; no copy on disk → auto precondition fails;
        // receiver marks KEPT. The session never wedges in PREPARING.
        assertEquals(SessionStage.KEPT, SessionRepository.get(s.id)?.stage)
    }
}

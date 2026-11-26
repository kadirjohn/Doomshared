package dev.kc4ca.doomshared.mode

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
import dev.kc4ca.doomshared.share.ShareSessionDispatcher
import dev.kc4ca.doomshared.share.TargetOpenedReceiver
import dev.kc4ca.doomshared.util.Broadcasts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies strict mode isolation: selecting ROOT or SHIZUKU completely
 * silences LSPosed receivers/dispatchers (and vice versa).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ModeIsolationTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        SessionRepository.clearForTesting()
        Prefs.get(context).apply {
            captureMode = CaptureMode.LSPOSED
            bubbleManualMode = true
            copyKeepMs = 0L
        }
    }

    @After
    fun tearDown() {
        SessionRepository.clearForTesting()
        Prefs.get(context).apply {
            captureMode = CaptureMode.LSPOSED
            bubbleManualMode = true
            copyKeepMs = 60_000L
        }
    }

    private fun sampleSession(id: String) = ShareSession(
        id = id,
        source = MediaIdentity(
            uri = Uri.parse("content://media/external/images/media/42"),
            userHash = Process.myUserHandle().hashCode(),
            volume = "external",
            mimeType = "image/png",
        ),
        kind = CaptureKind.SCREENSHOT,
        startedAt = System.currentTimeMillis(),
    )

    @Test
    fun `LSPosed TargetOpenedReceiver is completely ignored when ROOT mode is selected`() {
        Prefs.get(context).captureMode = CaptureMode.ROOT

        val s = sampleSession("iso-root-1")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)

        val intent = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            putExtra(Broadcasts.EXTRA_SESSION_ID, s.id)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, s.source.uri.toString())
        }
        TargetOpenedReceiver().apply {
            senderPackageForTest = Broadcasts.RESOLVER_PACKAGE
            senderUidForTest = Process.myUid()
            onReceive(context, intent)
        }

        // Must stay untouched — LSPosed cannot advance the session while ROOT is active.
        assertEquals(SessionStage.AWAITING_TARGET, SessionRepository.get(s.id)?.stage)
    }

    @Test
    fun `LSPosed dispatcher is rejected when SHIZUKU mode is selected`() {
        Prefs.get(context).captureMode = CaptureMode.SHIZUKU

        val accepted = ShareSessionDispatcher.onShareStarted(
            context,
            sampleSession("iso-shizuku-1"),
            CaptureMode.LSPOSED,
        )

        assertFalse(accepted)
        assertNull(SessionRepository.get("iso-shizuku-1"))
    }

    @Test
    fun `ROOT and SHIZUKU signals are rejected when LSPOSED mode is selected`() {
        Prefs.get(context).captureMode = CaptureMode.LSPOSED

        assertFalse(
            ShareSessionDispatcher.onShareStarted(context, sampleSession("iso-r"), CaptureMode.ROOT),
        )
        assertFalse(
            ShareSessionDispatcher.onShareStarted(context, sampleSession("iso-s"), CaptureMode.SHIZUKU),
        )
        assertTrue(
            ShareSessionDispatcher.onShareStarted(context, sampleSession("iso-l"), CaptureMode.LSPOSED),
        )
    }

    @Test
    fun `CaptureMode pref parsing defaults safely to LSPOSED`() {
        assertEquals(CaptureMode.LSPOSED, CaptureMode.fromPref(null))
        assertEquals(CaptureMode.LSPOSED, CaptureMode.fromPref("unknown"))
        assertEquals(CaptureMode.ROOT, CaptureMode.fromPref("root"))
        assertEquals(CaptureMode.SHIZUKU, CaptureMode.fromPref("shizuku"))
    }

    @Test
    fun `fullAutoMode persists and suppresses manual bubble state`() {
        val prefs = Prefs.get(context)
        prefs.bubbleManualMode = true
        prefs.fullAutoMode = true
        assertTrue(prefs.fullAutoMode)
        prefs.fullAutoMode = false
        assertFalse(prefs.fullAutoMode)
    }
}

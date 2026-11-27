package dev.kc4ca.doomshared.watcher

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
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

/** Security & mode-isolation tests for the notification-free Shizuku daemon receiver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WatcherEventReceiverTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        SessionRepository.clearForTesting()
        Prefs.get(context).apply {
            captureMode = CaptureMode.SHIZUKU
            shizukuDaemonMode = true
            bubbleManualMode = true
            fullAutoMode = false
        }
    }

    @After
    fun tearDown() {
        SessionRepository.clearForTesting()
        Prefs.get(context).apply {
            captureMode = CaptureMode.LSPOSED
            shizukuDaemonMode = true
            bubbleManualMode = true
            fullAutoMode = false
        }
    }

    private fun wakeIntent(
        sessionId: String,
        token: String?,
        verifyOwner: Boolean = false,
    ) = Intent(Broadcasts.ACTION_WATCHER_SHARE_RESOLVED).apply {
        putExtra(Broadcasts.EXTRA_SESSION_ID, sessionId)
        putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external/images/media/901")
        putExtra(Broadcasts.EXTRA_MIME, "image/png")
        putExtra(Broadcasts.EXTRA_IS_VIDEO, false)
        putExtra(Broadcasts.EXTRA_TARGET_PKG, "desu.inugram")
        putExtra(Broadcasts.EXTRA_VERIFY_OWNER, verifyOwner)
        if (token != null) putExtra(Broadcasts.EXTRA_WATCHER_TOKEN, token)
    }

    @Test
    fun `rejects broadcast with forged or missing token`() {
        val rcv = WatcherEventReceiver()
        rcv.onReceive(context, wakeIntent("spoof-1", token = "wrong-token"))
        rcv.onReceive(context, wakeIntent("spoof-2", token = null))

        assertNull(SessionRepository.get("spoof-1"))
        assertNull(SessionRepository.get("spoof-2"))
    }

    @Test
    fun `ignores daemon broadcast when active mode is not SHIZUKU or daemon is off`() {
        val token = Prefs.get(context).watcherToken
        val rcv = WatcherEventReceiver()

        Prefs.get(context).captureMode = CaptureMode.ROOT
        rcv.onReceive(context, wakeIntent("iso-root", token))
        assertNull(SessionRepository.get("iso-root"))

        Prefs.get(context).captureMode = CaptureMode.SHIZUKU
        Prefs.get(context).shizukuDaemonMode = false
        rcv.onReceive(context, wakeIntent("iso-fgs", token))
        assertNull(SessionRepository.get("iso-fgs"))
    }

    @Test
    fun `accepts authenticated daemon wake-up and dispatches session`() {
        val token = Prefs.get(context).watcherToken
        val rcv = WatcherEventReceiver()
        rcv.onReceive(context, wakeIntent("ok-daemon-1", token))

        val entry = SessionRepository.get("ok-daemon-1")
        assertNotNull(entry)
        // In Robolectric overlay/notif permissions are absent, so BubbleController falls back cleanly to KEPT.
        assertEquals(SessionStage.KEPT, entry?.stage)
    }

    @Test
    fun `rejects unverified caller when MediaStore owner check returns false`() {
        val token = Prefs.get(context).watcherToken
        val rcv = WatcherEventReceiver().apply {
            ownerCheck = { _, _ -> false }
        }
        rcv.onReceive(context, wakeIntent("gallery-1", token, verifyOwner = true))
        assertNull(SessionRepository.get("gallery-1"))
    }
}

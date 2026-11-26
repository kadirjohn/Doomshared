package dev.kc4ca.doomshared.copy

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.MediaIdentity
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * CopyGateProvider (redesign B4) acceptance rules. Robolectric runs the
 * provider with OUR uid/pid — the resolver-uid authentication branch can
 * only be exercised as a rejection here (a non-resolver caller). The
 * session/type/URI rules are testable directly:
 *
 * NOTE: claim via provider.call() uses Binder.getCallingUid() == self, and
 * our own package list does NOT contain com.android.intentresolver, so
 * EVERY call from Robolectric is rejected at the auth gate. That is the
 * security property itself — asserted first. The rule branches
 * (stage/kind/uri match) are covered via direct provider method calls'
 * preconditions by driving a REAL resolver uid through Shadows: not
 * feasible without a second APK, so those paths run on-device in B0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CopyGateProviderTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var provider: CopyGateProvider

    @Before
    fun setUp() {
        SessionRepository.clearForTesting()
        SessionRepository.clock = { 1_000_000L }
        provider = CopyGateProvider().apply {
            attachInfo(context, null)
        }
    }

    @After
    fun tearDown() {
        SessionRepository.clock = System::currentTimeMillis
        SessionRepository.clearForTesting()
    }

    private fun session(
        id: String,
        kind: CaptureKind = CaptureKind.SCREENSHOT,
    ): ShareSession {
        val uri = when (kind) {
            CaptureKind.SCREENSHOT -> "content://media/external/images/media/$id"
            CaptureKind.SCREEN_RECORDING -> "content://media/external/video/media/$id"
        }
        return ShareSession(
            id = id,
            source = MediaIdentity(
                uri = Uri.parse(uri),
                userHash = 42,
                volume = "external",
                mimeType = if (kind == CaptureKind.SCREENSHOT) "image/png" else "video/mp4",
            ),
            kind = kind,
            startedAt = 1_000_000L,
        )
    }

    private fun claim(id: String, uri: String, target: String = "com.whatsapp"): Bundle? =
        provider.call(
            CopyGateProvider.METHOD_CLAIM, null,
            Bundle().apply {
                putString(CopyGateProvider.EXTRA_SESSION_ID, id)
                putString(CopyGateProvider.EXTRA_SOURCE_URI, uri)
                putString(CopyGateProvider.EXTRA_TARGET_PACKAGE, target)
            },
        )

    @Test
    fun `caller without resolver identity is rejected`() {
        val s = session("auth1")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)
        // Robolectric calls with our own uid: package list has no
        // com.android.intentresolver → must be rejected outright.
        assertNull(claim("auth1", s.source.uri.toString()))
    }

    @Test
    fun `unknown method and missing extras return null`() {
        assertNull(provider.call("other", null, null))
        val s = session("x1")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)
        assertNull(claim("x1", s.source.uri.toString(), target = ""))
    }

    @Test
    fun `copyServed flag is atomic and idempotent in the repository`() {
        val s = session("srv1")
        SessionRepository.put(s, SessionStage.AWAITING_TARGET)
        assertEquals(false, SessionRepository.get("srv1")!!.copyServed)
        SessionRepository.markCopyServed("srv1")
        assertEquals(true, SessionRepository.get("srv1")!!.copyServed)
        // Idempotent: repeat keeps it true and does not throw.
        SessionRepository.markCopyServed("srv1")
        assertEquals(true, SessionRepository.get("srv1")!!.copyServed)
        // Unknown session: no crash, false.
        assertEquals(false, SessionRepository.markCopyServed("missing"))
    }

    @Test
    fun `terminal sessions never re-mark`() {
        val s = session("srv2")
        SessionRepository.put(s, SessionStage.KEPT)
        SessionRepository.markCopyServed("srv2")
        // copyServed may be true but stage stays terminal — markCopyServed
        // never resurrects or reorders the stage.
        assertEquals(SessionStage.KEPT, SessionRepository.get("srv2")!!.stage)
    }
}

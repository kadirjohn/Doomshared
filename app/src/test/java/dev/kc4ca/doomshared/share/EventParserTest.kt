package dev.kc4ca.doomshared.share

import android.content.Intent
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.util.Broadcasts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Validation rules for the module→app share-started event.
 * Every rejection here is a security boundary: a malformed or doctored
 * event must never produce a session that could later authorize deletion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EventParserTest {

    private fun validIntent(): Intent = Intent(Broadcasts.ACTION_SHARE_STARTED).apply {
        putExtra(Broadcasts.EXTRA_SESSION_ID, "sess-123")
        putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external/images/media/5")
        putExtra(Broadcasts.EXTRA_MIME, "image/png")
        putExtra(Broadcasts.EXTRA_KIND, "screenshot")
        putExtra(Broadcasts.EXTRA_USER_HASH, 42)
    }

    // ------------------------------------------------------------ happy path

    @Test
    fun `valid screenshot event parses into full session`() {
        val session = EventParser.parse(validIntent())

        assertNotNull(session)
        assertEquals("sess-123", session?.id)
        assertEquals(
            "content://media/external/images/media/5",
            session?.source?.uri?.toString(),
        )
        assertEquals("image/png", session?.source?.mimeType)
        assertEquals("external", session?.source?.volume)
        assertEquals(42, session?.source?.userHash)
        assertEquals(CaptureKind.SCREENSHOT, session?.kind)
    }

    @Test
    fun `valid recording event parses with SCREEN_RECORDING kind`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external/video/media/12")
            putExtra(Broadcasts.EXTRA_MIME, "video/mp4")
            putExtra(Broadcasts.EXTRA_KIND, "recording")
        }

        val session = EventParser.parse(intent)

        assertEquals(CaptureKind.SCREEN_RECORDING, session?.kind)
        assertEquals("video/mp4", session?.source?.mimeType)
    }

    // --------------------------------------------------------- wrong action

    @Test
    fun `null intent returns null`() {
        assertNull(EventParser.parse(null))
    }

    @Test
    fun `wrong action returns null`() {
        val intent = validIntent().setAction("dev.kc4ca.doomshared.SOMETHING_ELSE")
        assertNull(EventParser.parse(intent))
    }

    // -------------------------------------------------------- missing extras

    @Test
    fun `missing session id returns null`() {
        val intent = validIntent().apply { removeExtra(Broadcasts.EXTRA_SESSION_ID) }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `missing source uri returns null`() {
        val intent = validIntent().apply { removeExtra(Broadcasts.EXTRA_SOURCE_URI) }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `missing mime returns null`() {
        val intent = validIntent().apply { removeExtra(Broadcasts.EXTRA_MIME) }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `missing kind returns null`() {
        val intent = validIntent().apply { removeExtra(Broadcasts.EXTRA_KIND) }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `missing user hash returns null`() {
        val intent = validIntent().apply { removeExtra(Broadcasts.EXTRA_USER_HASH) }
        assertNull(EventParser.parse(intent))
    }

    // ------------------------------------------------------ invalid contents

    @Test
    fun `unknown kind returns null`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_KIND, "screen_mirror")
        }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `empty kind string returns null`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_KIND, "")
        }
        assertNull(EventParser.parse(intent))
    }

    @Test
    fun `non-content scheme returns null`() {
        listOf(
            "file:///data/media/5.png",
            "https://example.com/media/5.png",
            "media/external/images/media/5", // relative, no scheme
        ).forEach { uri ->
            val intent = validIntent().apply {
                putExtra(Broadcasts.EXTRA_SOURCE_URI, uri)
            }
            assertNull("uri $uri must be rejected", EventParser.parse(intent))
        }
    }

    // ------------------------------------------------------- volume handling

    @Test
    fun `video uri derives volume external`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external/video/media/12")
            putExtra(Broadcasts.EXTRA_KIND, "recording")
        }

        assertEquals("external", EventParser.parse(intent)?.source?.volume)
    }

    @Test
    fun `external_primary images uri derives volume external_primary`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external_primary/images/media/5")
        }

        val session = EventParser.parse(intent)
        assertEquals("external_primary", session?.source?.volume)
    }

    @Test
    fun `external_primary video uri derives volume external_primary`() {
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/external_primary/video/media/9")
            putExtra(Broadcasts.EXTRA_KIND, "recording")
        }

        assertEquals("external_primary", EventParser.parse(intent)?.source?.volume)
    }

    @Test
    fun `uri with no media name-segment falls back to external volume`() {
        // pathSegments = [] → firstOrNull(null) → fallback "external"
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media")
        }

        assertEquals("external", EventParser.parse(intent)?.source?.volume)
    }

    @Test
    fun `numeric-only uri segments are used as the volume as-is`() {
        // Legacy pre-Q style URIs end in a bare id; the production filter keeps
        // the first segment that is not video/images/media — here "5" — so the
        // volume is that segment (source-filter behavior, unchanged).
        val intent = validIntent().apply {
            putExtra(Broadcasts.EXTRA_SOURCE_URI, "content://media/5")
        }

        assertEquals("5", EventParser.parse(intent)?.source?.volume)
    }
}

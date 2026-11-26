package dev.kc4ca.doomshared.watcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** State-machine tests for the shared Root/Shizuku share tracker. */
class ShareStreamTrackerTest {

    private fun grant(
        uri: String,
        targetPkg: String,
        userId: Int = 0,
        persisted: Boolean = false,
    ) = UriPermissionsParser.UriGrant(
        uri = uri,
        userId = userId,
        sourcePkg = "com.android.providers.media.module",
        targetPkg = targetPkg,
        mode = 0x1,
        persisted = persisted,
    )

    @Test
    fun `resolves screenshot share via chooser grant and target grant`() {
        var now = 10_000L
        var grants = listOf(
            grant("content://media/external_primary/images/media/501", "com.android.intentresolver"),
        )
        val resolved = mutableListOf<ShareStreamTracker.ResolvedShare>()

        val tracker = ShareStreamTracker(
            snapshotGrants = { grants },
            isSystemUiOwnedMedia = { false },
            onShareResolved = { resolved += it },
            clock = { now },
            sleepMs = {},
            idGenerator = { "sid-1" },
        )

        tracker.onEvent(EventsLogParser.Event.ChooserCreated(0, "tok1", "com.android.intentresolver"))
        tracker.onEvent(EventsLogParser.Event.ActivityCaller("com.android.intentresolver", "com.android.systemui"))

        now += 800
        grants = listOf(
            grant("content://media/external_primary/images/media/501", "com.whatsapp"),
        )
        tracker.onEvent(
            EventsLogParser.Event.SendCreated(0, "tok2", "com.whatsapp", "image/png", "content://media/..."),
        )

        assertEquals(1, resolved.size)
        assertEquals("sid-1", resolved[0].sessionId)
        assertEquals("content://media/external_primary/images/media/501", resolved[0].uri)
        assertEquals("com.whatsapp", resolved[0].targetPackage)
        assertFalse(resolved[0].isVideo)
    }

    @Test
    fun `ignores stale baseline grant on target and picks brand new URI`() {
        var now = 20_000L
        // WhatsApp already holds stale grant #100 BEFORE chooser opens.
        var grants = listOf(
            grant("content://media/external/images/media/100", "com.whatsapp"),
        )
        val resolved = mutableListOf<ShareStreamTracker.ResolvedShare>()

        val tracker = ShareStreamTracker(
            snapshotGrants = { grants },
            isSystemUiOwnedMedia = { true },
            onShareResolved = { resolved += it },
            clock = { now },
            sleepMs = {},
            idGenerator = { "sid-diff" },
        )

        tracker.onEvent(EventsLogParser.Event.ChooserCreated(0, "tok1", "com.android.intentresolver"))
        tracker.onEvent(EventsLogParser.Event.ActivityCaller("com.android.intentresolver", "com.android.systemui"))

        now += 500
        // Now WhatsApp holds both stale #100 and fresh #999.
        grants = listOf(
            grant("content://media/external/images/media/100", "com.whatsapp"),
            grant("content://media/external/images/media/999", "com.whatsapp"),
        )
        tracker.onEvent(
            EventsLogParser.Event.SendCreated(0, "tok2", "com.whatsapp", "image/png", "content://media/..."),
        )

        assertEquals(1, resolved.size)
        assertEquals("content://media/external/images/media/999", resolved[0].uri)
    }

    @Test
    fun `canceling chooser produces zero shares`() {
        var now = 30_000L
        val grants = listOf(
            grant("content://media/external/images/media/777", "com.android.intentresolver"),
        )
        val resolved = mutableListOf<ShareStreamTracker.ResolvedShare>()

        val tracker = ShareStreamTracker(
            snapshotGrants = { grants },
            isSystemUiOwnedMedia = { true },
            onShareResolved = { resolved += it },
            clock = { now },
            sleepMs = {},
        )

        tracker.onEvent(EventsLogParser.Event.ChooserCreated(0, "tok1", "com.android.intentresolver"))
        tracker.onEvent(EventsLogParser.Event.ActivityCaller("com.android.intentresolver", "com.android.systemui"))
        now += 400
        tracker.onEvent(EventsLogParser.Event.ActivityFinished("tok1", "com.android.intentresolver"))

        assertTrue(resolved.isEmpty())
    }

    @Test
    fun `rejects gallery shares whose caller is not SystemUI`() {
        var now = 40_000L
        var grants = listOf(
            grant("content://media/external/images/media/888", "com.android.intentresolver"),
        )
        val resolved = mutableListOf<ShareStreamTracker.ResolvedShare>()

        val tracker = ShareStreamTracker(
            snapshotGrants = { grants },
            isSystemUiOwnedMedia = { true },
            onShareResolved = { resolved += it },
            clock = { now },
            sleepMs = {},
        )

        tracker.onEvent(EventsLogParser.Event.ChooserCreated(0, "tok1", "com.android.intentresolver"))
        tracker.onEvent(
            EventsLogParser.Event.ActivityCaller("com.android.intentresolver", "com.google.android.apps.photos"),
        )

        now += 500
        grants = listOf(
            grant("content://media/external/images/media/888", "org.telegram.messenger"),
        )
        tracker.onEvent(
            EventsLogParser.Event.SendCreated(0, "tok2", "org.telegram.messenger", "image/png", "content://media/..."),
        )

        assertTrue(resolved.isEmpty())
    }

    @Test
    fun `resolves screen recording video share when caller arrives late using MediaStore owner fallback`() {
        var now = 50_000L
        var grants = emptyList<UriPermissionsParser.UriGrant>()
        val resolved = mutableListOf<ShareStreamTracker.ResolvedShare>()

        val tracker = ShareStreamTracker(
            snapshotGrants = { grants },
            isSystemUiOwnedMedia = { uri -> uri.endsWith("/13087") },
            onShareResolved = { resolved += it },
            clock = { now },
            sleepMs = {},
            idGenerator = { "sid-vid" },
        )

        tracker.onEvent(EventsLogParser.Event.ChooserCreated(0, "tok1", "com.android.intentresolver"))
        now += 150
        grants = listOf(
            grant("content://0@media/external_primary/video/media/13087", "com.whatsapp"),
        )
        tracker.onEvent(
            EventsLogParser.Event.SendCreated(0, "tok2", "com.whatsapp", "video/mp4", "content://media/..."),
        )

        assertEquals(1, resolved.size)
        assertTrue(resolved[0].isVideo)
        assertEquals("content://0@media/external_primary/video/media/13087", resolved[0].uri)
    }
}

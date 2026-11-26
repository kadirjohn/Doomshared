package dev.kc4ca.doomshared.watcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests using verbatim Android 17 `dumpsys activity permissions` blocks. */
class UriPermissionsParserTest {

    private val sampleDump = """
        ACTIVITY MANAGER URI PERMISSIONS (dumpsys activity permissions)
          Granted Uri Permissions:
          * UID 10415 holds:
            UriPermission{cce02bc content://media/external/images/media/12339 [user 0]}
              targetUserId=0 sourcePkg=com.android.providers.media.module targetPkg=com.whatsapp
              mode=0x1 owned=0x0 global=0x1 persistable=0x0 persisted=0x0
          * UID 10418 holds:
            UriPermission{4093d92 content://media/picker/0/com.android.providers.media.photopicker/media/8423 [user 0]}
              targetUserId=0 sourcePkg=com.android.providers.media.module targetPkg=com.niksoftware.snapseed
              mode=0x1 owned=0x0 global=0x0 persistable=0x1 persisted=0x1 persistedCreate=1794165616408
          * UID 10462 holds:
            UriPermission{5142b60 content://downloads/all_downloads/99 [user 0]}
              targetUserId=0 sourcePkg=com.android.providers.downloads targetPkg=com.openai.chatgpt
              mode=0x3 owned=0x0 global=0x3 persistable=0x0 persisted=0x0
            UriPermission{abcd123 content://0@media/external_primary/video/media/13087 [user 0]}
              targetUserId=0 sourcePkg=com.android.providers.media.module targetPkg=com.openai.chatgpt
              mode=0x1 owned=0x1 global=0x0 persistable=0x0 persisted=0x0
    """.trimIndent()

    @Test
    fun `parses all grant blocks and filters live media items accurately`() {
        val grants = UriPermissionsParser.parse(sampleDump)
        assertEquals(4, grants.size)

        val whatsapp = grants[0]
        assertEquals("content://media/external/images/media/12339", whatsapp.uri)
        assertEquals("com.whatsapp", whatsapp.targetPkg)
        assertTrue(whatsapp.isLiveMediaItemGrant())
        assertTrue(whatsapp.matchesMime("image/png"))
        assertFalse(whatsapp.matchesMime("video/mp4"))

        // Photo picker persisted grant must be excluded.
        val snapseed = grants[1]
        assertTrue(snapseed.persisted)
        assertFalse(snapseed.isLiveMediaItemGrant())

        // Non-media downloads provider grant must be excluded.
        val download = grants[2]
        assertFalse(download.isLiveMediaItemGrant())

        // User-prefixed 0@media video grant must be accepted.
        val video = grants[3]
        assertEquals("content://0@media/external_primary/video/media/13087", video.uri)
        assertTrue(video.isLiveMediaItemGrant())
        assertTrue(video.matchesMime("video/mp4"))
    }
}

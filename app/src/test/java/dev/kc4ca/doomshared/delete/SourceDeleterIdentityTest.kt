package dev.kc4ca.doomshared.delete

import android.net.Uri
import dev.kc4ca.doomshared.session.MediaIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The identity guard is the deletion pipeline's tripwire: a tampered volume
 * or a cross-profile item must NEVER reach the delete call. Pure function,
 * but Uri needs a real framework implementation → Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourceDeleterIdentityTest {

    private fun identity(
        uri: String = "content://media/external/images/media/5",
        volume: String? = "external",
        userHash: Int = 42,
    ): MediaIdentity = MediaIdentity(
        uri = Uri.parse(uri),
        userHash = userHash,
        volume = volume,
        mimeType = "image/png",
    )

    private val currentUser = 42

    // ----------------------------------------------------------------- valid

    @Test
    fun `external volume with matching uri is valid`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "external",
            userHash = currentUser,
        )

        assertNull(SourceDeleter.validateIdentity(id, currentUser))
    }

    @Test
    fun `external volume with video uri is valid`() {
        val id = identity(
            uri = "content://media/external/video/media/12",
            volume = "external",
            userHash = currentUser,
        )

        assertNull(SourceDeleter.validateIdentity(id, currentUser))
    }

    @Test
    fun `external_primary volume with matching uri is valid`() {
        val id = identity(
            uri = "content://media/external_primary/images/media/5",
            volume = "external_primary",
            userHash = currentUser,
        )

        assertNull(SourceDeleter.validateIdentity(id, currentUser))
    }

    @Test
    fun `null volume skips volume check and is valid`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = null,
            userHash = currentUser,
        )

        assertNull(SourceDeleter.validateIdentity(id, currentUser))
    }

    // ------------------------------------------------------- volume mismatch

    @Test
    fun `external_primary volume against external uri is rejected as volume mismatch`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "external_primary",
            userHash = currentUser,
        )

        val reason = SourceDeleter.validateIdentity(id, currentUser)
        assertNotNull(reason)
        assertTrue(
            "reason must mention volume, was: $reason",
            reason!!.contains("volume"),
        )
    }

    @Test
    fun `arbitrary non-matching volume is rejected`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "widgets_volume",
            userHash = currentUser,
        )

        assertNotNull(SourceDeleter.validateIdentity(id, currentUser))
    }

    // ------------------------------------------------------- cross-profile

    @Test
    fun `user hash mismatch is rejected as cross-profile`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "external",
            userHash = 77,
        )

        val reason = SourceDeleter.validateIdentity(id, currentUser)
        assertNotNull(reason)
        assertTrue(
            "reason must mention cross-profile, was: $reason",
            reason!!.contains("cross-profile"),
        )
    }

    // ------------------------------------------------------- precedence

    @Test
    fun `volume mismatch is checked before cross-profile`() {
        // Both guards violated: the reported reason must be the volume one,
        // preserving the original check order (source-filter behavior).
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "external_primary",
            userHash = 77,
        )

        val reason = SourceDeleter.validateIdentity(id, currentUser)
        assertNotNull(reason)
        assertTrue(reason!!.contains("volume"))
    }

    @Test
    fun `rejection reasons are stable strings`() {
        val id = identity(
            uri = "content://media/external/images/media/5",
            volume = "external_primary",
            userHash = 77,
        )

        assertEquals(
            "volume mismatch: expected external_primary, uri=content://media/external/images/media/5",
            SourceDeleter.validateIdentity(id, currentUser),
        )
    }
}

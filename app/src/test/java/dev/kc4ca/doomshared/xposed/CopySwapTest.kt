package dev.kc4ca.doomshared.xposed

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rewriteForCopy (redesign B5) — the pure target-intent rewrite:
 * stream/ClipData swap, grant-flag handling per mode, and above all the
 * "any mistake leaves the ORIGINAL intent untouched" guarantee.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CopySwapTest {

    private val original = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, Uri.parse("content://media/external/images/media/42"))
        putExtra(Intent.EXTRA_TEXT, "look")
        putExtra(Intent.EXTRA_SUBJECT, "ss")
    }

    private val claim = CopyClaim.Served(
        uri = Uri.parse("content://dev.kc4ca.doomshared.shareprovider/share/abc/Screenshot_1.png"),
        mime = "image/png",
        mode = CopySwapMode.FLAGS,
    )

    @Test
    fun `swap replaces stream clipdata and adds read grant`() {
        val out = rewriteForCopy(original, claim)
        assertNotNull(out)
        val o = out!!
        assertTrue(o !== original) // never mutates the input
        assertEquals(claim.uri, o.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(claim.uri, o.clipData?.getItemAt(0)?.uri)
        assertTrue(o.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("image/png", o.type)
        // Original stays pristine.
        assertEquals(
            "content://media/external/images/media/42",
            original.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java).toString(),
        )
        assertTrue(original.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0)
    }

    @Test
    fun `explicit mode strips grant flags`() {
        val explicit = claim.copy(mode = CopySwapMode.EXPLICIT)
        val out = rewriteForCopy(original, explicit)
        assertNotNull(out)
        val o2 = out!!
        assertTrue(o2.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0)
        // The stream swap still happened.
        assertEquals(explicit.uri, o2.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
    }

    @Test
    fun `extra text survives the swap`() {
        val o5 = rewriteForCopy(original, claim)!!
        assertEquals("look", o5.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("ss", o5.getStringExtra(Intent.EXTRA_SUBJECT))
    }

    @Test
    fun `blank mime falls back to the original type`() {
        val blank = claim.copy(mime = "")
        val o3 = rewriteForCopy(original, blank)!!
        assertEquals("image/png", o3.type)
    }
}

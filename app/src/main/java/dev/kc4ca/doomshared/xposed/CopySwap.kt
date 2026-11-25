package dev.kc4ca.doomshared.xposed

import android.content.ClipData
import android.content.Intent
import android.net.Uri

/**
 * Redesign B5: the pure, testable half of the target-intent rewrite —
 * swapping the share stream to OUR verified copy before the resolver
 * launches the target.
 *
 * The mode encodes which permission route B0 measured:
 *  - FLAGS        keep FLAG_GRANT_READ_URI_PERMISSION (works when the
 *                 resolver may pass grants through startActivityAsCaller)
 *  - EXPLICIT     the app already grantUriPermission'd the TARGET package;
 *                 the intent keeps no grant flags (startActivityAsCaller
 *                 would throw SecurityException otherwise)
 *  - FLAGS_BROAD  explicit grant to target + resolver + systemui, intent
 *                 keeps the flags
 */
enum class CopySwapMode { FLAGS, EXPLICIT, FLAGS_BROAD }

/** Result of an attempted copy claim (B4 provider call). */
sealed interface CopyClaim {
    data class Served(val uri: Uri, val mime: String, val mode: CopySwapMode) : CopyClaim
    data object NotAvailable : CopyClaim
}

/**
 * Rewrite [original] so EXTRA_STREAM and ClipData point at [claim.uri].
 * NEVER mutates [original] — returns a copy. On any inconsistency returns
 * null and the caller keeps the original intent pristine.
 */
fun rewriteForCopy(original: Intent, claim: CopyClaim.Served): Intent? = runCatching {
    val copy = Intent(original)
    val uri = claim.uri

    copy.putExtra(Intent.EXTRA_STREAM, uri)
    val mime = if (claim.mime.isNotBlank()) claim.mime else original.type
    copy.type = mime
    if ("image/" in (mime ?: "")) {
        val title = original.getStringExtra(Intent.EXTRA_TITLE)
        if (title != null) copy.putExtra(Intent.EXTRA_TITLE, title)
    }

    // ClipData must carry the same URI so FLAG_GRANT-based permission
    // transfer sees the copy, not the original.
    copy.clipData = ClipData.newRawUri("", uri).apply {
        val text = original.getStringExtra(Intent.EXTRA_TEXT)
        if (text != null) addItem(ClipData.Item(text))
    }

    when (claim.mode) {
        CopySwapMode.EXPLICIT -> {
            // The gate granted the TARGET package directly; passing grant
            // flags through startActivityAsCaller can throw. Strip them.
            copy.flags = copy.flags and
                Intent.FLAG_GRANT_READ_URI_PERMISSION.inv()
        }
        CopySwapMode.FLAGS, CopySwapMode.FLAGS_BROAD -> {
            copy.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    copy
}.getOrNull()

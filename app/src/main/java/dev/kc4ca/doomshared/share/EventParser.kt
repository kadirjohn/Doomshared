package dev.kc4ca.doomshared.share

import android.content.Intent
import android.net.Uri
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.MediaIdentity
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * Pure validation of the module's share-started event: Intent in,
 * [ShareSession] out (null = invalid, activity finishes without action).
 *
 * Extracted from [ShareFlowActivity] so the security-relevant rules
 * (mandatory extras, content scheme, known kind, volume derivation) are
 * unit-testable in isolation. Behavior is byte-for-byte the same as the
 * former private parseEvent — no rule was added, removed, or reordered.
 */
object EventParser {

    fun parse(intent: Intent?): ShareSession? {
        if (intent?.action != Broadcasts.ACTION_SHARE_STARTED) return null

        val sessionId = intent.getStringExtra(Broadcasts.EXTRA_SESSION_ID)
            ?: return null
        val uriString = intent.getStringExtra(Broadcasts.EXTRA_SOURCE_URI)
            ?: return null
        val mime = intent.getStringExtra(Broadcasts.EXTRA_MIME)
            ?: return null
        val kindStr = intent.getStringExtra(Broadcasts.EXTRA_KIND)
            ?: return null
        val userHash = intent.getIntExtra(Broadcasts.EXTRA_USER_HASH, Int.MIN_VALUE)
        if (userHash == Int.MIN_VALUE) return null

        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme != "content") return null

        val kind = when (kindStr) {
            "screenshot" -> CaptureKind.SCREENSHOT
            "recording" -> CaptureKind.SCREEN_RECORDING
            else -> return null
        }

        // content://media/external/video/media/12        → volume "external"
        // content://media/external_primary/…              → "external_primary"
        val volume = uri.pathSegments.firstOrNull { seg ->
            seg != "video" && seg != "images" && seg != "media"
        } ?: "external"

        val identity = MediaIdentity(
            uri = uri,
            userHash = userHash,
            volume = volume,
            mimeType = mime,
        )

        return ShareSession(
            id = sessionId,
            source = identity,
            kind = kind,
            startedAt = System.currentTimeMillis(),
        )
    }
}

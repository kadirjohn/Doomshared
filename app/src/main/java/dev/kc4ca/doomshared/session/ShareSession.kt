package dev.kc4ca.doomshared.session

import android.net.Uri
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A single verified source media item tied to a share session.
 *
 * Identity is the exact MediaStore content URI the system capture flow handed
 * us, plus user handle and volume — never file name or timestamp guessing.
 */
@Parcelize
data class MediaIdentity(
    /** Exact MediaStore content URI (external/images/media/N or external/video/media/N). */
    val uri: Uri,
    /** User handle hash of the profile owning the item at capture time. */
    val userHash: Int,
    /** Media volume (e.g. "external", "external_primary"), from the URI itself. */
    val volume: String?,
    /** image/png, video/mp4 — verified from capture entry point + file type. */
    val mimeType: String,
) : Parcelable

/** What kind of system capture started this session. */
enum class CaptureKind { SCREENSHOT, SCREEN_RECORDING }

/**
 * One share session: one capture, one chooser round, at most one deletion.
 * Created from the module's event; id repeats across duplicate deliveries.
 */
@Parcelize
data class ShareSession(
    /** UUID generated module-side; stable across at-least-once delivery. */
    val id: String,
    val source: MediaIdentity,
    val kind: CaptureKind,
    /** Wall-clock ms when the app registered the session. */
    val startedAt: Long,
) : Parcelable

package dev.kc4ca.doomshared.delete

import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import dev.kc4ca.doomshared.session.MediaIdentity

/**
 * Permanent deletion of a verified source media item.
 *
 * Contract (from TEST-PLANI.md — "Silme başarılı" row):
 *   deletion is VERIFIED — both the MediaStore row and the file are gone —
 *   before any success is reported. On failure, source remains intact.
 *
 * Identity check: the exact URI + volume from the session. Name/time are never
 * used for matching (TEST-PLANI "Dosya kimliği" rows).
 */
class SourceDeleter(private val context: Context) {

    sealed class Result {
        /** Both MediaStore row and file verified gone. */
        data object VerifiedDeleted : Result()

        /** Deletion ran but verification failed — success must NOT be reported. */
        data class VerificationFailed(val reason: String) : Result()

        /** Could not even attempt (row missing, permission, cross-profile). */
        data class Rejected(val reason: String) : Result()

        /**
         * System delete-request dialog must be shown (no MANAGE_MEDIA grant).
         * Caller launches [intentSender] with a result PendingIntent and then
         * calls [SourceDeleter.verifyAfterDialog] on its outcome.
         */
        data class DialogRequired(val intentSender: IntentSender) : Result()
    }

    /** The one-way door. Mechanism only — the caller guards stage transitions. */
    fun deletePermanently(identity: MediaIdentity): Result {
        // Pre-check: the exact row still exists? (Also proves URI is a valid media row.)
        val row = queryRow(identity.uri)
            ?: return Result.Rejected("MediaStore row for ${identity.uri} not found")

        validateIdentity(identity, android.os.Process.myUserHandle().hashCode())
            ?.let { return Result.Rejected(it) }

        // MANAGE_MEDIA granted → direct delete allowed without dialog.
        // NOTE (live-tested): canManageMedia() may report true via appop while
        // MediaProvider still rejects the delete for a row this app does not
        // own (Screenshots are written by SystemUI, not by us). The dialog
        // path is the only reliable owner-agnostic option unless the user
        // granted full "media management" special access in Settings.
        val canManage = Build.VERSION.SDK_INT >= 30 && MediaStore.canManageMedia(context)
        if (canManage) {
            val direct = deleteDirect(identity)
            if (direct !is Result.VerificationFailed ||
                !direct.reason.contains("no access") && !direct.reason.contains("denied")
            ) {
                return direct
            }
            // Fall through to the dialog path on owner/permission rejection.
            Log.w(TAG, "direct delete rejected (owner check); falling back to dialog")
        }

        // Without MANAGE_MEDIA the AOSP path is the delete-request dialog.
        return if (Build.VERSION.SDK_INT >= 30) {
            dialogRequest(identity)
        } else {
            deleteDirect(identity)
        }
    }

    /**
     * Build the system delete-request dialog for the identity's row.
     *
     * Live-caught (owner's 12:51 screen-recording session): createDeleteRequest
     * REQUIRES an ID-referenced URI; the recorder's share hand-off produced
     * `content://0@media/external_primary/video/media/13087` (BootClass prefix
     * `0@`), which the call rejected with
     * "All requested items must be referenced by specific ID". The row itself
     * is fully resolvable (queryRow above succeeded — that's how we got here),
     * so the fix is to rewrite the URI into the canonical ID-referenced form
     * before handing it to the dialog: same volume + MIME class + row ID.
     */
    private fun dialogRequest(identity: MediaIdentity): Result {
        val row = queryRow(identity.uri)
            ?: return Result.Rejected("MediaStore row for ${identity.uri} not found")
        val canonical = canonicalMediaUri(row.id, identity.uri)
        try {
            val pi = MediaStore.createDeleteRequest(
                context.contentResolver,
                listOf(canonical ?: identity.uri),
            )
            return Result.DialogRequired(pi.intentSender)
        } catch (e: IllegalArgumentException) {
            // Even the canonical form was refused (row vanished mid-flight,
            // or the provider cannot reference it) — never crash the bubble.
            Log.w(TAG, "delete-request refused (${e.message}); row id=${row.id}")
            return Result.Rejected("delete request refused: ${e.message}")
        }
    }

    /**
     * Canonical ID-referenced media URI for a row: picks the volume actually
     * encoded in the original URI (external_primary vs external) and the MIME
     * class from the original path's type segment. Falls back to null when
     * the original path does not parse into the media scheme (caller then
     * tries the original URI as-is).
     */
    private fun canonicalMediaUri(id: Long, original: Uri): Uri? {
        val s = original.toString()
        val volume = when {
            s.contains("external_primary") -> "external_primary"
            s.contains("/external/") -> "external"
            else -> null
        } ?: return null
        val contentUri = when {
            s.contains("/video/") -> MediaStore.Video.Media.getContentUri(volume)
            s.contains("/audio/") -> MediaStore.Audio.Media.getContentUri(volume)
            else -> MediaStore.Images.Media.getContentUri(volume)
        }
        return ContentUris.withAppendedId(contentUri, id)
    }

    private fun deleteDirect(identity: MediaIdentity): Result {
        return try {
            val deleted = context.contentResolver.delete(identity.uri, null, null)
            if (deleted != 1) {
                return Result.VerificationFailed("delete returned $deleted rows")
            }
            verifyGone(identity)
        } catch (t: Throwable) {
            Log.w(TAG, "direct delete failed: ${t.message}")
            Result.VerificationFailed("direct delete failed: ${t.message}")
        }
    }

    /** After the system delete dialog returns, verify the item is truly gone. */
    fun verifyAfterDialog(identity: MediaIdentity): Result = verifyGone(identity)

    private fun verifyGone(identity: MediaIdentity): Result {
        // Row must be gone from MediaStore…
        if (queryRow(identity.uri) != null) {
            return Result.VerificationFailed("MediaStore row still present")
        }

        // …and the file must be unopenable.
        val openable = runCatching {
            context.contentResolver.openFileDescriptor(identity.uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        if (openable) return Result.VerificationFailed("source file still openable after delete")

        Log.i(TAG, "verified permanent deletion of ${identity.uri}")
        return Result.VerifiedDeleted
    }

    private fun queryRow(uri: Uri): RowInfo? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                ),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    RowInfo(id = c.getLong(0), mime = c.getString(1), owner = c.getString(2))
                } else null
            }
        }.getOrNull()
    }

    data class RowInfo(val id: Long, val mime: String?, val owner: String?)

    companion object {
        private const val TAG = "Doomshared.Delete"

        /**
         * Pure identity guard — no Context needed, unit-testable.
         *
         * Returns null when the identity is safe to act on, or the rejection
         * reason otherwise. Conditions and their order are identical to the
         * former inline checks:
         *
         *  1. Volume match — the URI encodes the volume; identity.volume came
         *     from the same URI at session creation, so a mismatch means someone
         *     handed us a doctored event → reject. A null volume skips this check.
         *  2. Cross-profile — the item must belong to the current user.
         */
        fun validateIdentity(identity: MediaIdentity, currentUserHash: Int): String? {
            identity.volume?.let { expected ->
                if (!identity.uri.toString().contains("/$expected/") &&
                    !(expected == "external" && identity.uri.toString().contains("/external/"))
                ) {
                    return "volume mismatch: expected $expected, uri=${identity.uri}"
                }
            }

            if (identity.userHash != currentUserHash) {
                return "cross-profile identity: ${identity.userHash} ≠ current user"
            }

            return null
        }
    }
}

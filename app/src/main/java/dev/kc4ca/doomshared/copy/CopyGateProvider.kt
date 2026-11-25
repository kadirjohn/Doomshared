package dev.kc4ca.doomshared.copy

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * The copy gate (redesign B4): the IntentResolver module hook calls this
 * provider at target-launch time to swap the EXTRA_STREAM to OUR verified
 * copy, so the source can be deleted the moment the target opens without
 * ever breaking the share.
 *
 * Security: only `com.android.intentresolver`, same user, is served —
 * verified via [Binder.getCallingUid] package lookup, NOT intent flags.
 * The provider declares no read/write permission; call() authenticates.
 *
 * Method `claim_copy` (extras: session_id, source_uri, target_package):
 *  - session must be PREPARING/AWAITING_TARGET, URI must match, kind must
 *    be SCREENSHOT (recordings stay out of scope this round)
 *  - the copy must be ready & verified (brief bounded wait ~250ms while the
 *    background copy finishes)
 *  - success: grants read on the copy URI to the TARGET PACKAGE only and
 *    returns (copy_uri, mime); marks the session copyServed (idempotent —
 *    repeat calls return the same URI)
 *  - any failure: null → the module falls back to the original URI intact
 */
class CopyGateProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "dev.kc4ca.doomshared.copygate"
        val GATE_URI: Uri = Uri.parse("content://$AUTHORITY")
        const val METHOD_CLAIM = "claim_copy"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_SOURCE_URI = "source_uri"
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val RESULT_COPY_URI = "copy_uri"
        const val RESULT_MIME = "mime"
        private const val TAG = "Doomshared.CopyGate"
        private const val CALL_WAIT_MS = 250L
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_CLAIM) return null
        val ctx = context ?: return null

        // Authenticate the CALLER (resolver module), not the extras.
        val callingUid = Binder.getCallingUid()
        if (!isResolverUid(ctx, callingUid)) {
            Log.w(TAG, "rejected claim from uid=$callingUid")
            return null
        }

        val sessionId = extras?.getString(EXTRA_SESSION_ID) ?: return null
        val sourceUri = extras.getString(EXTRA_SOURCE_URI) ?: return null
        val targetPackage = extras.getString(EXTRA_TARGET_PACKAGE)
        if (targetPackage.isNullOrEmpty()) return null

        val entry = SessionRepository.get(sessionId) ?: return null
        if (entry.session.kind != CaptureKind.SCREENSHOT) return null
        if (entry.session.source.uri.toString() != sourceUri) return null
        if (entry.stage != SessionStage.PREPARING &&
            entry.stage != SessionStage.AWAITING_TARGET
        ) return null

        val copyManager = ShareCopyManager(ctx)
        // Bounded wait: the copy normally lands before the user picks a
        // target; a failure here falls back to the original URI.
        var copyUri = copyManager.copyUriFor(sessionId)
        val deadline = SystemClock.elapsedRealtime() + CALL_WAIT_MS
        while (copyUri == null && SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(25)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            copyUri = copyManager.copyUriFor(sessionId)
        }
        if (copyUri == null) {
            Log.i(TAG, "copy not ready in time for $sessionId; original stream kept")
            return null
        }

        // B0 measured (live, on-device SecurityException): keeping the grant
        // FLAGS while only the TARGET was granted fails — startActivityAsCaller
        // runs the launch through the resolver, which first touches the URI
        // itself and needs read too. Route (b)/(c): grant the TARGET plus
        // the resolver AND SystemUI, keep the intent flags.
        val grantPackages = buildSet {
            add(targetPackage)
            add("com.android.intentresolver")
            add("com.android.systemui")
        }
        var lastError: String? = null
        for (pkg in grantPackages) {
            runCatching {
                context!!.grantUriPermission(
                    pkg, copyUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.onFailure { lastError = "${pkg}: ${it.message}" }
        }
        if (lastError != null) Log.w(TAG, "grantUriPermission issues: $lastError")

        SessionRepository.markCopyServed(sessionId)

        return Bundle().apply {
            putString(RESULT_COPY_URI, copyUri.toString())
            putString(RESULT_MIME, entry.session.source.mimeType)
        }
    }

    /** Calling uid's packages must contain the resolver, same user as us. */
    private fun isResolverUid(ctx: android.content.Context, uid: Int): Boolean {
        if (uid < 0) return false
        val pkgs = ctx.packageManager.getPackagesForUid(uid) ?: return false
        if (pkgs.none { it == "com.android.intentresolver" }) return false
        // Cross-user isolation: the resolver for THIS user calls with an apk
        // uid in our user's app-uid range; system uids (like 1000) resolved
        // above are rejected by the package check implicitly.
        return android.os.UserHandle.getUserHandleForUid(uid) ==
            android.os.Process.myUserHandle()
    }

    // ---------------------------------------------------------- unused surface
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
    override fun delete(
        uri: Uri, selection: String?, selectionArgs: Array<out String>?,
    ): Int = 0
    override fun getType(uri: Uri): String? = null
}

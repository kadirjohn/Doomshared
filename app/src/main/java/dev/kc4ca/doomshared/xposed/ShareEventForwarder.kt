package dev.kc4ca.doomshared.xposed

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Process
import dev.kc4ca.doomshared.util.Broadcasts
import java.util.UUID

internal object ShareEventForwarder {
    private const val TAG = "Doomshared.Fwd"
    private const val APP_PKG = "dev.kc4ca.doomshared"

    fun forwardShareStarted(ctx: Context, uri: String, mime: String, kind: String): String {
        val sessionId = UUID.randomUUID().toString()
        val event = Intent(Broadcasts.ACTION_SHARE_STARTED).apply {
            setClassName(APP_PKG, "$APP_PKG.share.ShareFlowActivity")
            putExtra(Broadcasts.EXTRA_SESSION_ID, sessionId)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, uri)
            putExtra(Broadcasts.EXTRA_MIME, mime)
            putExtra(Broadcasts.EXTRA_KIND, kind)
            putExtra(Broadcasts.EXTRA_USER_HASH, Process.myUserHandle().hashCode())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        ctx.startActivity(event)
        DoomsharedModule.instance?.log(4, TAG, "capture share started for $sessionId")
        return sessionId
    }

    fun forwardTargetOpened(ctx: Context, sessionId: String, uri: String, copyServed: Boolean = false) {
        val event = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            setClassName(APP_PKG, "$APP_PKG.share.TargetOpenedReceiver")
            putExtra(Broadcasts.EXTRA_SESSION_ID, sessionId)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, uri)
            putExtra(Broadcasts.EXTRA_COPY_SERVED, copyServed)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
                ctx.sendOrderedBroadcast(event, null, options.toBundle())
            } else {
                ctx.sendBroadcast(event)
            }
        }.onSuccess {
            DoomsharedModule.instance?.log(4, TAG, "target-opened signal sent for $sessionId")
        }.onFailure {
            DoomsharedModule.instance?.log(6, TAG, "target-opened delivery failed", it)
        }
    }

    /**
     * Redesign B5: claim the app's verified copy for the target package via
     * the CopyGateProvider. Never throws — the hook falls back to the
     * ORIGINAL stream on any failure (a share must not break).
     */
    fun claimCopy(
        ctx: Context,
        sessionId: String,
        sourceUri: String,
        targetPackage: String,
    ): CopyClaim {
        val result = runCatching {
            val extras = android.os.Bundle().apply {
                putString("session_id", sessionId)
                putString("source_uri", sourceUri)
                putString("target_package", targetPackage)
            }
            ctx.contentResolver.call(
                android.net.Uri.parse("content://dev.kc4ca.doomshared.copygate"),
                "claim_copy", null, extras,
            )
        }.getOrNull()

        val copyUri = result?.getString("copy_uri") ?: return CopyClaim.NotAvailable
        val mime = result.getString("mime") ?: "image/png"
        // B0 live measurement on the Xiaomi: FLAGS-only (target-grant) hit
        // "UID 10350 does not have permission" in ChooserActivity — the
        // resolver itself needs read on the URI it forwards. The gate now
        // grants target + intentresolver + systemui, so FLAGS_BROAD is the
        // measured working route.
        return CopyClaim.Served(
            uri = android.net.Uri.parse(copyUri),
            mime = mime,
            mode = CopySwapMode.FLAGS_BROAD,
        )
    }
}

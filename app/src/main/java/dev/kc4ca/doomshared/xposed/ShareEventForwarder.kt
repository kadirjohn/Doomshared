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

    fun forwardShareStarted(ctx: Context, chooser: Intent, uri: String, mime: String, kind: String) {
        // Nested ContextImpl overloads may see the same chooser launch.
        if (chooser.hasExtra(Broadcasts.EXTRA_CHOOSER_SESSION)) return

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
        chooser.putExtra(Broadcasts.EXTRA_CHOOSER_SESSION, sessionId)
        runCatching { ctx.startActivity(event) }.onFailure {
            DoomsharedModule.instance?.log(6, TAG, "share-started delivery failed", it)
        }
    }

    fun forwardTargetOpened(ctx: Context, sessionId: String, uri: String) {
        val event = Intent(Broadcasts.ACTION_TARGET_OPENED).apply {
            setClassName(APP_PKG, "$APP_PKG.share.TargetOpenedReceiver")
            putExtra(Broadcasts.EXTRA_SESSION_ID, sessionId)
            putExtra(Broadcasts.EXTRA_SOURCE_URI, uri)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
        runCatching {
            ctx.sendOrderedBroadcast(event, null, options.toBundle())
        }.onSuccess {
            DoomsharedModule.instance?.log(4, TAG, "target-opened signal sent for $sessionId")
        }.onFailure {
            DoomsharedModule.instance?.log(6, TAG, "target-opened delivery failed", it)
        }
    }
}

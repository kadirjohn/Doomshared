package dev.kc4ca.doomshared.share

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.kc4ca.doomshared.copy.ShareCopyManager
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.util.Broadcasts

/**
 * The invisible orchestrator. The module starts this (no UI) when the user hits
 * Share in the system capture flow. This activity:
 *
 *  1. Validates the module event (session id, URI, mime).
 *  2. Registers the session (unique by id — repeated delivery idempotent).
 *  3. Prepares the temp share copy. If it fails: forward the ORIGINAL share
 *     intent untouched, mark session ABORTED_COPY — source never touched.
 *  4. Opens ITS OWN chooser with EXTRA_CHOSEN_COMPONENT_INTENT_SENDER:
 *     the official positive-target callback (AOSP 22+).
 *  5. On target-selected callback → manual mode shows the bubble; auto mode
 *     requests deletion; both via [ResultReceiverActivity].
 *  6. Chooser dismissed without a target: callback never fires ⇒ session
 *     eventually expires KEPT. Source preserved.
 */
class ShareFlowActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val session = EventParser.parse(intent)
        if (session == null) {
            Log.w(TAG, "invalid module event; finishing without action")
            finish()
            return
        }

        // Idempotent registration — duplicate deliveries of the same session id
        // never create a second session nor duplicate the chooser.
        if (SessionRepository.get(session.id) != null) {
            Log.i(TAG, "duplicate session event ${session.id}; ignoring")
            finish()
            return
        }
        SessionRepository.put(session, SessionStage.PREPARING)

        prepareCopyAndShare(session)
    }

    // ------------------------------------------------------- copy + chooser

    private fun prepareCopyAndShare(session: ShareSession) {
        val copyManager = ShareCopyManager(this)
        val copy = copyManager.prepare(session.id, session.source)

        if (copy == null) {
            // Copy failed: share the ORIGINAL uri with a plain chooser, no callback.
            // Source stays; user experience unchanged.
            SessionRepository.advance(session.id, SessionStage.ABORTED_COPY)
            Log.w(TAG, "copy failed for ${session.id}; plain share fallback")
            shareOriginal(session.source.uri, session.source.mimeType)
            finish()
            return
        }

        SessionRepository.advance(session.id, SessionStage.AWAITING_TARGET)

        val send = Intent(Intent.ACTION_SEND).apply {
            type = copy.mime
            putExtra(Intent.EXTRA_STREAM, copy.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        val chooser = Intent.createChooser(send, null).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // The official chosen-component callback — our positive-target signal.
            putExtra(
                Intent.EXTRA_CHOSEN_COMPONENT_INTENT_SENDER,
                ShareResultReceiver.pendingIntent(this@ShareFlowActivity, session.id).intentSender,
            )
        }

        startActivity(chooser)
        Log.i(TAG, "chooser opened for ${session.id}")
        finish()
    }

    private fun shareOriginal(uri: Uri, mime: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, null))
    }

    companion object {
        private const val TAG = "Doomshared.Flow"
    }
}

/**
 * Builds the PendingIntent the chooser calls with the chosen component.
 * Target class: [ShareResultReceiverReceiver] — a manifest receiver buttonless
 * "callback" — started via explicit intent from the PendingIntent with the
 * session id extra so the receiver can route per-session.
 */
internal object ShareResultReceiver {
    private const val ACTION = "dev.kc4ca.doomshared.TARGET_CHOSEN"

    fun pendingIntent(context: Context, sessionId: String): PendingIntent {
        val intent = Intent(ACTION).apply {
            setClass(context, ShareResultReceiverReceiver::class.java)
            putExtra(Broadcasts.EXTRA_SESSION_ID, sessionId)
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(context, sessionId.hashCode(), intent, flags)
    }
}

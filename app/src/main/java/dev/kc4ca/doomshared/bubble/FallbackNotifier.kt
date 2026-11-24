package dev.kc4ca.doomshared.bubble

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.kc4ca.doomshared.DoomsharedApp
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * Notification fallback (manual mode, no overlay permission).
 * Contract from TEST-PLANI.md:
 *   - Single tap on the notification → opens a CONFIRMATION screen, never deletes.
 *   - The "Sil" action button requires a second explicit tap on the confirm sheet.
 *   - Dismissing the notification without action → source kept.
 */
object FallbackNotifier {

    private const val TAG = "Doomshared.Fallback"
    private const val NOTIF_ID_PREFIX = 50_000

    fun show(context: Context, sessionId: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "no notification permission and no overlay — silent keep for $sessionId")
            SessionRepository.advance(sessionId, SessionStage.KEPT)
            return
        }

        val contentPi = PendingIntent.getActivity(
            context,
            sessionId.hashCode(),
            Intent(context, ConfirmDeleteActivity::class.java).apply {
                putExtra(BubbleController.EXTRA_SESSION_ID, sessionId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val keepPi = PendingIntent.getBroadcast(
            context,
            sessionId.hashCode(),
            Intent(context, KeepActionReceiver::class.java).apply {
                putExtra(BubbleController.EXTRA_SESSION_ID, sessionId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val n = NotificationCompat.Builder(context, DoomsharedApp.CHANNEL_VERIFY)
            .setSmallIcon(android.R.drawable.ic_menu_delete)
            .setContentTitle(context.getString(R.string.notif_verify_title))
            .setContentText(context.getString(R.string.notif_verify_text))
            .setContentIntent(contentPi)
            .addAction(0, context.getString(R.string.notif_verify_action_keep), keepPi)
            .setAutoCancel(true)
            .setDeleteIntent(keepPi)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_PREFIX + sessionId.hashCode(), n)
    }

    /** "Keep" action (also fires when the notification is swiped away). */
    class KeepActionReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sessionId = intent.getStringExtra(BubbleController.EXTRA_SESSION_ID) ?: return
            Log.i(TAG, "keep action for $sessionId")
            SessionRepository.advance(sessionId, SessionStage.KEPT)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID_PREFIX + sessionId.hashCode())
        }
    }
}

/**
 * Explicit confirmation sheet shown from notification (and reusable if the
 * bubble's single tap ever needs a text explainer). Deletion only happens by
 * the dedicated confirm button hold — same contract as the bubble.
 */
class ConfirmDeleteActivity : android.app.Activity() {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionId = intent.getStringExtra(BubbleController.EXTRA_SESSION_ID)

        if (sessionId == null) {
            finish()
            return
        }

        val entry = SessionRepository.get(sessionId)
        if (entry == null || SessionRepository.isTerminal(entry.stage)) {
            finish()
            return
        }

        // Minimal, dependency-light confirm UI: AlertDialog with explicit Sil.
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.notif_verify_title))
            .setMessage(getString(R.string.bubble_hint))
            .setPositiveButton(R.string.notif_verify_action_delete) { _, _ ->
                when (val r = DeletionCoordinator.request(this, sessionId)) {
                    is DeletionCoordinator.Attempt.DoneVerified ->
                        ResultNotifier.notifyDeleteDone(this, sessionId)
                    is DeletionCoordinator.Attempt.DialogRequired ->
                        ResultNotifier.launchDeleteDialog(this, sessionId, r.intentSender)
                    is DeletionCoordinator.Attempt.Failed ->
                        ResultNotifier.notifyDeleteFailed(this, sessionId)
                }
                finish()
            }
            .setNegativeButton(R.string.notif_verify_action_keep) { d, _ ->
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                d.dismiss()
                finish()
            }
            .setOnCancelListener {
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                finish()
            }
            .show()
    }
}

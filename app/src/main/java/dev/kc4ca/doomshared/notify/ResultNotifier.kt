package dev.kc4ca.doomshared.notify

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.kc4ca.doomshared.DoomsharedApp
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.delete.DeleteDialogResultReceiver
import dev.kc4ca.doomshared.delete.DeletionCoordinator

/**
 * Single notification surface.
 *
 *  - Result notifications (deleted / failed) — best effort.
 *  - MediaStore consent launcher when the provider requires a delete request.
 */
object ResultNotifier {

    private const val TAG = "Doomshared.Notify"

    private fun notify(context: Context, id: Int, title: String, text: String?, icon: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.d(TAG, "POST_NOTIFICATIONS missing; skipping notification")
            return
        }
        val n = NotificationCompat.Builder(context, DoomsharedApp.CHANNEL_VERIFY)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .apply { text?.let { setContentText(it) } }
            .setAutoCancel(true)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(id, n)
    }

    fun notifyDeleteDone(context: Context, sessionId: String) {
        notify(
            context, sessionId.hashCode(),
            context.getString(R.string.notif_delete_done_title), null,
            android.R.drawable.ic_menu_delete,
        )
    }

    fun notifyDeleteFailed(context: Context, sessionId: String) {
        notify(
            context, sessionId.hashCode(),
            context.getString(R.string.notif_delete_failed_title),
            context.getString(R.string.notif_delete_failed_text),
            android.R.drawable.stat_notify_error,
        )
    }

    fun launchDeleteDialog(context: Context, sessionId: String, sender: IntentSender) {
        val intent = Intent(context, DeleteDialogTrampolineActivity::class.java).apply {
            putExtra(EXTRA_SENDER, sender)
            putExtra(DeletionCoordinator.EXTRA_SESSION_ID, sessionId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Log.w(TAG, "dialog trampoline failed: ${it.message}")
                DeletionCoordinator.markKept(sessionId)
            }
    }

    const val EXTRA_SENDER = "sender_intent_sender"
}

/** Receives the MediaStore result from a transparent task separate from Settings. */
class DeleteDialogTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        val sender = androidx.core.content.IntentCompat.getParcelableExtra(
            intent, ResultNotifier.EXTRA_SENDER, IntentSender::class.java,
        )
        val sessionId = intent.getStringExtra(DeletionCoordinator.EXTRA_SESSION_ID)

        if (sender == null || sessionId == null) {
            sessionId?.let(DeletionCoordinator::markKept)
            closeConsentTask()
            return
        }
        if (savedInstanceState != null) return

        runCatching {
            startIntentSenderForResult(sender, REQUEST_DELETE, null, 0, 0, 0)
        }.onFailure {
            Log.w(TAG, "startIntentSender failed", it)
            DeletionCoordinator.markKept(sessionId)
            closeConsentTask()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_DELETE) return
        val sessionId = intent.getStringExtra(DeletionCoordinator.EXTRA_SESSION_ID)
        if (sessionId != null) {
            val result = Intent(DeletionCoordinator.ACTION_DELETE_DIALOG_RESULT).apply {
                setClass(this@DeleteDialogTrampolineActivity, DeleteDialogResultReceiver::class.java)
                putExtra(DeletionCoordinator.EXTRA_SESSION_ID, sessionId)
                putExtra(DeletionCoordinator.EXTRA_DIALOG_RESULT_CODE, resultCode)
            }
            sendBroadcast(result)
        }
        closeConsentTask()
    }

    private fun closeConsentTask() {
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    companion object {
        private const val TAG = "Doomshared.Trampoline"
        private const val REQUEST_DELETE = 2001
    }
}

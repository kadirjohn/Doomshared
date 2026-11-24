package dev.kc4ca.doomshared.notify

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.kc4ca.doomshared.DoomsharedApp
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.delete.DeletionCoordinator

/**
 * Single notification surface.
 *
 *  - Result notifications (deleted / failed) — best effort.
 *  - Delete-request dialog launcher (deletion without MANAGE_MEDIA grant).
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
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Log.w(TAG, "dialog trampoline failed: ${it.message}")
                DeletionCoordinator.markKept(sessionId)
            }
    }

    const val EXTRA_SENDER = "sender_intent_sender"
}

/**
 * Hosts the MediaStore delete-request dialog. Transparent, no history. The
 * dialog's own fill-in/result is routed through the result PendingIntent we
 * hand to startIntentSenderForResult — the system copies the activity result
 * code into it, and the broadcast receiver feeds the coordinator.
 */
class DeleteDialogTrampolineActivity : android.app.Activity() {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)

        val sender = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(ResultNotifier.EXTRA_SENDER, IntentSender::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(ResultNotifier.EXTRA_SENDER)
        }
        val sessionId = intent.getStringExtra(DeletionCoordinator.EXTRA_SESSION_ID)

        if (sender == null || sessionId == null) {
            finish()
            return
        }

        // The system delete dialog reports its outcome via onActivityResult with
        // therequestCode; no result PendingIntent is needed.
        runCatching {
            startIntentSenderForResult(sender, REQUEST_DELETE, null, 0, 0, 0)
        }.onFailure {
            Log.w(TAG, "startIntentSender failed: ${it.message}")
            // Route an explicit CANCELED so the session doesn't dangle in DELETE_REQUESTED.
            val canceled = Intent(DeletionCoordinator.ACTION_DELETE_DIALOG_RESULT).apply {
                setClass(
                    this@DeleteDialogTrampolineActivity,
                    dev.kc4ca.doomshared.delete.DeleteDialogResultReceiver::class.java,
                )
                putExtra(DeletionCoordinator.EXTRA_SESSION_ID, sessionId)
                putExtra(
                    DeletionCoordinator.EXTRA_DIALOG_RESULT_CODE,
                    android.app.Activity.RESULT_CANCELED,
                )
            }
            sendBroadcast(canceled)
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_DELETE) {
            val sessionId = intent.getStringExtra(DeletionCoordinator.EXTRA_SESSION_ID)
            Log.i(TAG, "delete dialog closed rc=$resultCode session=$sessionId")
            if (sessionId != null) {
                val b = Intent(DeletionCoordinator.ACTION_DELETE_DIALOG_RESULT).apply {
                    setClass(
                        this@DeleteDialogTrampolineActivity,
                        dev.kc4ca.doomshared.delete.DeleteDialogResultReceiver::class.java,
                    )
                    putExtra(DeletionCoordinator.EXTRA_SESSION_ID, sessionId)
                    putExtra(DeletionCoordinator.EXTRA_DIALOG_RESULT_CODE, resultCode)
                }
                sendBroadcast(b)
            }
        }
        finish()
    }

    companion object {
        private const val TAG = "Doomshared.Trampoline"
        private const val REQUEST_DELETE = 2001
    }
}

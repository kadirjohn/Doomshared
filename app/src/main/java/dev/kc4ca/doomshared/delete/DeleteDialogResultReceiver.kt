package dev.kc4ca.doomshared.delete

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Routes the MediaStore consent activity's result to the deletion coordinator. */
class DeleteDialogResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getStringExtra(DeletionCoordinator.EXTRA_SESSION_ID) ?: return
        val code = intent.getIntExtra(
            DeletionCoordinator.EXTRA_DIALOG_RESULT_CODE, Activity.RESULT_CANCELED,
        )
        val ok = code == Activity.RESULT_OK
        Log.i(TAG, "delete dialog result code=$code ok=$ok for $sessionId")
        DeletionCoordinator.onDialogResult(context, sessionId, ok)
    }

    companion object {
        private const val TAG = "Doomshared.DlgResult"
    }
}

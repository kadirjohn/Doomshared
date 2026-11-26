package dev.kc4ca.doomshared.share

import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.settings.Prefs

/**
 * Invisible headless activity launched by the LSPosed module when the user
 * hits Share in the system capture flow.
 *
 * Enforces Gate 2 of strict mode isolation: if the user selected ROOT or
 * SHIZUKU mode, any stray LSPosed intent is ignored immediately.
 */
class ShareFlowActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val activeMode = Prefs.get(this).captureMode
        if (activeMode != CaptureMode.LSPOSED) {
            Log.i(TAG, "[LSPOSED] ShareFlowActivity ignored; active mode is ${activeMode.logTag}")
            finish()
            return
        }

        val session = EventParser.parse(intent)
        if (session == null) {
            Log.w(TAG, "invalid module event; finishing without action")
            finish()
            return
        }

        ShareSessionDispatcher.onShareStarted(this, session, CaptureMode.LSPOSED)
        finish()
    }

    companion object {
        private const val TAG = "Doomshared.Flow"
    }
}

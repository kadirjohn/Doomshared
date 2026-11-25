package dev.kc4ca.doomshared.bubble

import android.content.Context
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager

/** Attaches the edge panel in Doomshared's process, with a notification fallback. */
object BubbleController {
    private const val TAG = "Doomshared.BubbleCtrl"
    const val EXTRA_SESSION_ID = "session_id"

    private var activeOverlay: BubbleOverlay? = null

    fun show(context: Context, sessionId: String) {
        val appContext = context.applicationContext
        if (canDrawOverlays(appContext)) {
            val attached = runCatching {
                val display = appContext.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY) ?: error("default display unavailable")
                val windowContext = appContext.createWindowContext(
                    display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null,
                )
                activeOverlay?.dismiss()
                val overlay = BubbleOverlay(windowContext, sessionId) { closed ->
                    if (activeOverlay === closed) activeOverlay = null
                }
                overlay.show()
                activeOverlay = overlay
                Log.i(TAG, "edge panel attached for $sessionId")
            }.onFailure {
                Log.w(TAG, "edge panel attach failed for $sessionId", it)
            }.isSuccess
            if (attached) return
        } else {
            Log.i(TAG, "overlay permission missing for $sessionId")
        }
        FallbackNotifier.show(appContext, sessionId)
    }

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)
}

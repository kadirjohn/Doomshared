package dev.kc4ca.doomshared.settings

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import dev.kc4ca.doomshared.bubble.HoldPanelView

/**
 * Settings size-preview bubble (owner request): while the user drags the
 * panel/icon size sliders, a live bubble appears so they can SEE the size.
 * This is a plain preview — it never runs a hold, never deletes, ignores
 * touch entirely (touches pass through to the settings screen below).
 *
 * Lifecycle: [show]/[update] while sliders move + a short settle delay;
 * [hide] dismisses. Attached to a window context over the default display.
 */
object SizePreviewOverlay {

    private var windowContext: Context? = null
    private var view: HoldPanelView? = null
    private var hideRunnable: Runnable? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private const val SETTLE_DISMISS_MS = 3200L

    /** Safely non-throwing when the overlay permission is missing. */
    private fun ensureWindow(ctx: Context): Boolean {
        if (!android.provider.Settings.canDrawOverlays(ctx)) return false
        if (view != null) return true
        val appContext = ctx.applicationContext
        return runCatching {
            val display = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                ?: return false
            windowContext = appContext.createWindowContext(
                display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null,
            )
            val wm = windowContext!!.getSystemService(WindowManager::class.java) ?: return false
            val panel = HoldPanelView(windowContext!!).apply {
                // Preview-only: no hold handling.
                onHoldConfirmed = null
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (36 * appContext.resources.displayMetrics.density).toInt()
            }
            wm.addView(panel, params)
            // Small entrance so it clearly appears as feedback.
            panel.alpha = 0f
            panel.scaleX = 0.85f
            panel.scaleY = 0.85f
            panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
            view = panel
            true
        }.getOrDefault(false)
    }

    /** Show/update the preview at the given scale percentages. */
    fun update(ctx: Context, panelScalePercent: Int, iconScalePercent: Int) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            handler.post { update(ctx, panelScalePercent, iconScalePercent) }
            return
        }
        if (!ensureWindow(ctx)) return
        val panel = view ?: return
        panel.setPanelScale(panelScalePercent)
        panel.setIconScale(iconScalePercent)
        scheduleHide()
    }

    private fun scheduleHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = Runnable { hide() }
        handler.postDelayed(hideRunnable!!, SETTLE_DISMISS_MS)
    }

    fun hide() {
        val panel = view ?: return
        view = null
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
        panel.animate()
            .alpha(0f)
            .setDuration(160)
            .withEndAction {
                runCatching {
                    windowContext?.getSystemService(WindowManager::class.java)
                        ?.removeViewImmediate(panel)
                }
                windowContext = null
            }
            .start()
    }
}

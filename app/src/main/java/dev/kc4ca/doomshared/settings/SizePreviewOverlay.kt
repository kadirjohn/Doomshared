package dev.kc4ca.doomshared.settings

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import dev.kc4ca.doomshared.bubble.HoldPanelView

/**
 * Settings size-preview (redesign A7): while the user drags the panel/icon
 * size sliders, the app's OWN delete pill slides in from the edge — exactly
 * where the real bubble docks — so the size is judged in place.
 *
 * Purely visual: FLAG_NOT_TOUCHABLE, no hold handling, no session, no
 * deletion ever. Slides out the same edge 3.2s after the last slider move,
 * and hides on onPause/onDestroy of the settings screen.
 */
object SizePreviewOverlay {

    private var windowContext: Context? = null

    /** Dock basis of the preview pill (A7): matches the real bubble's. */
    private var currentBasisLeft = true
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
                onHoldConfirmed = null // preview only
            }

            // Where the real bubble docks: remembered dock position if the
            // user ever placed one, else the right edge at the panel's
            // default height (spec: sağ kenar ve balonun varsayılan yüksekliği).
            val saved = dev.kc4ca.doomshared.bubble.PanelState.lastPosition(windowContext!!)
            val dockLeft = saved == null ||
                dev.kc4ca.doomshared.bubble.PanelState.isDockLeft(windowContext!!)
            currentBasisLeft = dockLeft

            // Shape BEFORE measuring (window width depends on the morph
            // metrics): morph 0 = flush half-pill on the docked edge,
            // flat side ON that edge (left dock → flat left, right dock →
            // the rounded end faces left, flat side hugs the right edge).
            panel.setMorph(0f, basisLeft = dockLeft)
            panel.measure(
                View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED,
            )

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = if (dockLeft) 0 else {
                    (appContext.resources.displayMetrics.widthPixels -
                        panel.measuredWidth).coerceAtLeast(0)
                }
                y = saved?.second ?: defaultDockTopPx(panel)
            }

            wm.addView(panel, params)
            view = panel

            // The real bubble's entrance choreography: slide in from the
            // docked edge (translationX = slideDistance), fade in.
            val fromX = panel.slideDistancePx
            panel.translationX = if (dockLeft) -fromX else fromX
            panel.alpha = 0f
            panel.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(300)
                .setInterpolator(android.view.animation.PathInterpolator(0.18f, 0.78f, 0.22f, 1f))
                .start()
            true
        }.getOrDefault(false)
    }

    /** Rough equivalent of the bubble's default height: bottom third. */
    private fun defaultDockTopPx(panel: HoldPanelView): Int {
        val dm = panel.resources.displayMetrics
        return (dm.heightPixels * 2 / 3 - panel.measuredHeight / 2).coerceAtLeast(0)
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
        val wm = windowContext?.getSystemService(WindowManager::class.java)
        val ctx = windowContext
        // Slide back out the same edge, then detach (A7 choreography).
        val outX = panel.slideDistancePx
        panel.animate()
            .translationX(if (currentBasisLeft) -outX else outX)
            .alpha(0f)
            .setDuration(240)
            .setInterpolator(android.view.animation.PathInterpolator(0.42f, 0f, 0.78f, 0.30f))
            .withEndAction {
                runCatching { wm?.removeViewImmediate(panel) }
                if (ctx === windowContext) windowContext = null
            }
            .start()
    }
}

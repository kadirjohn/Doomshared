package dev.kc4ca.doomshared.settings

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import dev.kc4ca.doomshared.bubble.HoldPanelView
import dev.kc4ca.doomshared.bubble.PanelState

/**
 * Settings size-preview (redesign A7 + owner's demo request): the app's OWN
 * delete pill glides in from the dock edge while the user drags the size
 * sliders — and it is a fully interactive DEMO:
 *
 *  - draggable with the same live pill↔circle morph as the real bubble
 *  - long-press runs the real hold curve visually (progressive warm-up)
 *  - …but it NEVER deletes: onHoldConfirmed is null, no session, no
 *    MediaStore — after a full hold it plays the confirm exit animation and
 *    glides back in.
 *
 * Purely visual: no session ever, FLAG_NOT_FOCUSABLE but TOUCHABLE (drag
 * needs touches — the pill itself is the touch target; taps outside it fall
 * through to the settings screen).
 */
object SizePreviewOverlay {

    private var windowContext: Context? = null
    private var view: HoldPanelView? = null
    private var hideRunnable: Runnable? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Dock basis of the preview pill (A7): matches the real bubble's. */
    private var currentBasisLeft = true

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
                // DEMO only — the real product hooks nothing here.
                onHoldConfirmed = null
            }

            // Where the real bubble docks: remembered dock position if the
            // user ever placed one, else the right edge at the panel's
            // default height (spec: sağ kenar ve balonun varsayılan yüksekliği).
            val saved = PanelState.lastPosition(windowContext!!)
            val dockLeft = saved == null || PanelState.isDockLeft(windowContext!!)
            currentBasisLeft = dockLeft

            // Shape BEFORE measuring: morph 0 = flush half-pill on that edge.
            panel.setMorph(0f, basisLeft = dockLeft)
            panel.measure(
                View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED,
            )

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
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

            attachDemoTouch(panel)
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

    /**
     * The demo interaction (owner request): drag glides with the live
     * pill↔circle morph; long-press warms the real hold curve; a completed
     * hold plays the confirm exit and glides back — no deletion ever.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachDemoTouch(panel: HoldPanelView) {
        val density = panel.resources.displayMetrics.density
        val slop = 8f * density
        val clampTop = 0

        var downX = 0f
        var downY = 0f
        var rawCenterX = 0f
        var moved = false

        panel.setOnTouchListener { v, ev ->
            if (!v.layoutParams.javaClass.name.contains("WindowManager")) return@setOnTouchListener false
            val p = v.layoutParams as WindowManager.LayoutParams
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Touch only on the pill silhouette — taps outside fall
                    // through to the settings screen behind.
                    if (!panel.hitsButton(ev.x, ev.y)) return@setOnTouchListener false
                    downX = ev.rawX
                    downY = ev.rawY
                    rawCenterX = windowCenterX(panel)
                    moved = false
                    panel.startHold() // demo: the real hold curve, visual only
                    cancelHide()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (moved || kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) {
                        if (!moved) {
                            moved = true
                            panel.cancelHold() // drag cancels the demo hold
                        }
                        val dm = panel.resources.displayMetrics
                        val w = dm.widthPixels.toFloat()
                        val travel = panel.pillWidthPx
                        val flush = panel.pillWidthPx / 2f
                        // Continuous morph from the physical distance, the
                        // same rule the real bubble uses.
                        updateMorph(panel, rawCenterX + dx, w, flush, travel)
                        p.y = (p.y + dy.toInt()).coerceIn(clampTop, dm.heightPixels - panel.measuredHeight)
                        tryPlace(panel, p)
                    }
                    downX = ev.rawX
                    downY = ev.rawY
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved && panel.holdProgress < 1f) {
                        // Released mid-screen: FREE placement if morph is
                        // fully circle (like the real bubble), dock glide
                        // otherwise. Purely visual demo — nothing persists.
                        if (panel.morphT >= 0.999f) panel.settleVisuals()
                        else animateBack(panel)
                    } else if (!moved && panel.holdProgress >= 1f) {
                        // Full demo hold: vibrate + slide out to the dock
                        // corner (the real confirm choreography), then the
                        // pill glides back in for continued sizing play.
                        playConfirmDemo(panel)
                    } else {
                        panel.cancelHold()
                    }
                    scheduleHide()
                    true
                }

                else -> false
            }
        }
    }

    private fun windowCenterX(panel: HoldPanelView): Float {
        val p = panel.layoutParams as WindowManager.LayoutParams
        return p.x + panel.silhouetteLeftFor(
            panel.morphT, currentBasisLeft,
        ) + panel.silhouetteSideFor(panel.morphT) / 2f
    }

    private fun updateMorph(panel: HoldPanelView, center: Float, w: Float, flush: Float, travel: Float) {
        val dMin = if (center < w - center) center else w - center
        val t = ((dMin - flush) / travel).coerceIn(0f, 1f)
        if (t < 1f) currentBasisLeft = center <= w - center
        panel.setMorph(t, currentBasisLeft)
        val p = panel.layoutParams as WindowManager.LayoutParams
        val local = panel.silhouetteLeftFor(t, currentBasisLeft) + panel.silhouetteSideFor(t) / 2f
        p.x = (center - local).toInt().coerceIn(0, (w - panel.measuredWidth).toInt().coerceAtLeast(0))
        tryPlace(panel, p)
    }

    private fun tryPlace(panel: HoldPanelView, p: WindowManager.LayoutParams) {
        val wm = windowContext?.getSystemService(WindowManager::class.java) ?: return
        runCatching { wm.updateViewLayout(panel, p) }
    }

    private fun animateBack(panel: HoldPanelView) {
        val dm = panel.resources.displayMetrics
        val flush = panel.pillWidthPx / 2f
        val target = if (currentBasisLeft) flush else dm.widthPixels - flush
        val from = windowCenterX(panel)
        val start = android.os.SystemClock.uptimeMillis()

        handler.post(object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - start) / 220f).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t)
                updateMorph(panel, from + (target - from) * eased, dm.widthPixels.toFloat(), flush, panel.pillWidthPx)
                if (t < 1f) handler.post(this) else panel.settleVisuals()
            }
        })
    }

    private fun playConfirmDemo(panel: HoldPanelView) {
        // The REAL confirm feel (owner request): haptic pop, then the docked
        // slide-out exit (v3: alpha fade + edge glide — same curves the
        // product bubble runs), and a glide back in for continued play.
        val wctx = windowContext ?: return
        vibrate(wctx, 60)
        val outX = panel.slideDistancePx
        panel.animate()
            .translationX(if (currentBasisLeft) -outX else outX)
            .alpha(0f)
            .setDuration(360)
            .setInterpolator(android.view.animation.PathInterpolator(0.42f, 0f, 0.78f, 0.30f))
            .withEndAction {
                // Glide back in from the same edge (entrance curve).
                vibrate(wctx, 120)
                panel.translationX = if (currentBasisLeft) -outX else outX
                panel.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(460)
                    .setInterpolator(
                        android.view.animation.PathInterpolator(0.18f, 0.78f, 0.22f, 1f),
                    )
                    .start()
            }
            .start()
    }

    private fun vibrate(context: Context, ms: Long) {
        runCatching {
            context.getSystemService(android.os.VibratorManager::class.java)
                ?.defaultVibrator
                ?.vibrate(
                    android.os.VibrationEffect.createOneShot(
                        ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                    ),
                )
        }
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

    private fun cancelHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun scheduleHide() {
        cancelHide()
        hideRunnable = Runnable { hide() }
        handler.postDelayed(hideRunnable!!, SETTLE_DISMISS_MS)
    }

    fun hide() {
        val panel = view ?: return
        view = null
        cancelHide()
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

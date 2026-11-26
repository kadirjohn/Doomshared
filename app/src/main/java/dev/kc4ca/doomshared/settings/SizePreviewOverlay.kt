package dev.kc4ca.doomshared.settings

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import dev.kc4ca.doomshared.bubble.HoldPanelView
import dev.kc4ca.doomshared.bubble.PanelState
import kotlin.math.abs
import kotlin.math.pow

/**
 * Settings size-preview (redesign A7 + owner's demo request): the app's OWN
 * delete pill glides in from the dock edge while the user drags the size
 * sliders — and it is a fully interactive DEMO that plays the REAL
 * BubbleOverlay interaction 1:1:
 *
 *  - drag tracks the finger with the live pill↔circle morph, and RELEASE
 *    runs the real inertia: the same velocity EMA, vx *= 0.92 decay, -0.35
 *    edge bounce on a 16ms timer, and the same settle() — a full circle
 *    rests FREE where it stopped, anything half-morphed eases out (220ms
 *    quad) back to the nearest edge;
 *  - long-press runs the real hold curve at the user's real threshold, and
 *    on completion fires the REAL delete exit: vibrate 60 → 95ms beat → the
 *    pill leaves the screen (free circle fades in place, docked pill slides
 *    out its edge; 120ms confirmation beat as it vanishes) and the window
 *    is REMOVED — a completed hold never pops back in "still red". The demo
 *    reappears the next time a size slider is touched (update()).
 *  - …but it NEVER deletes: the completion hook set here is an overlay-owned
 *    visual-only watch — no session, no MediaStore, and no PanelState
 *    write. The demo's free placement lives in memory alone, so the user's
 *    REAL bubble dock is never moved by a demo.
 *
 * Purely visual: FLAG_NOT_FOCUSABLE but TOUCHABLE (drag needs touches — the
 * pill itself is the touch target; taps outside it fall through to the
 * settings screen behind).
 */
object SizePreviewOverlay {

    private var windowContext: Context? = null
    private var view: HoldPanelView? = null
    private var hideRunnable: Runnable? = null
    private val handler = Handler(Looper.getMainLooper())

    /** Dock basis of the preview pill (A7): mirrors the real bubble's. */
    private var currentBasisLeft = true

    /** On-screen silhouette center X — the single placement state (BubbleOverlay-style). */
    private var demoCenterX = 0f

    // Physics state — the same model the real bubble's startPhysics runs.
    private var vx = 0f
    private var vy = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveTime = 0L

    /** One anim slot at a time: inertia physics OR the dock glide (stopAnim()). */
    private var animRunnable: Runnable? = null

    /** True while the confirm-delete demo exit is playing (window about to vanish). */
    private var confirmPlaying = false

    /** Bumped by hide(): late confirm callbacks from a removed window die. */
    private var generation = 0

    // FREE demo placement — MEMORY ONLY, never written to PanelState: the
    // real bubble's dock/spot must not move because of a settings demo.
    private var freeDemo = false
    private var freeDemoCenterX = 0f
    private var freeDemoTop = 0

    private const val SETTLE_DISMISS_MS = 3200L

    private val enterInterp = PathInterpolator(0.18f, 0.78f, 0.22f, 1f)
    private val exitInterp = PathInterpolator(0.42f, 0f, 0.78f, 0.30f)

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
            val wctx = windowContext!!
            val wm = wctx.getSystemService(WindowManager::class.java) ?: return false
            val prefs = Prefs.get(wctx)
            val panel = HoldPanelView(wctx).apply {
                // Read the SAME sizing + threshold the real bubble would.
                setHoldDuration(prefs.holdThresholdMs)
                setPanelScale(prefs.panelScalePercent)
                setIconScale(prefs.iconScalePercent)
                // Overlay-owned hold-completion watch: fires at the exact
                // instant the real bubble's confirmHold would — but the
                // demo callback only plays the visual exit (no deletion,
                // no session, no MediaStore).
                //
                // Why a hook at all: HoldPanelView.animateHold sets
                // holding=false the frame progress reaches 1f and then
                // keeps scheduling frames while progress > 0 (decay 3.8/s),
                // so `holdProgress >= 1f` is true for at most one frame —
                // the old ACTION_UP test could practically never fire and
                // playConfirmDemo was dead code. Watching the completion
                // event itself fixes that without touching HoldPanelView.
                // hide() clears this before the view detaches.
                onHoldConfirmed = { playConfirmDemo(this) }
            }

            // READ-ONLY: where the real bubble docks decides the demo basis
            // (spec: sağ kenar ve balonun varsayılan yüksekliği). Never written.
            val saved = PanelState.lastPosition(wctx)
            val dockLeft = saved == null || PanelState.isDockLeft(wctx)
            currentBasisLeft = dockLeft

            val dm = wctx.resources.displayMetrics
            val w = dm.widthPixels.toFloat()
            val flush = panel.pillWidthPx / 2f

            // Memory-only free restore: if the pill rested as a circle during
            // this process, it comes back there (never persisted anywhere).
            val restoreFree = freeDemo && freeDemoCenterX > 0f
            val t = if (restoreFree) 1f else 0f

            // Shape BEFORE measuring: morph 0 = flush half-pill, 1 = circle.
            panel.setMorph(t, dockLeft)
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
                // Same full-rate request as the real bubble (the panel
                // rate-caps overlays without an explicit preference).
                preferredRefreshRate = windowContext?.display?.refreshRate ?: 120f
                if (restoreFree) {
                    val center = freeDemoCenterX.coerceIn(flush, w - flush)
                    x = windowXForCenter(panel, center)
                        .coerceIn(0, (dm.widthPixels - panel.measuredWidth).coerceAtLeast(0))
                    y = freeDemoTop.coerceIn(0, bottomLimit(panel))
                } else {
                    x = if (dockLeft) 0 else {
                        (dm.widthPixels - panel.measuredWidth).coerceAtLeast(0)
                    }
                    y = (saved?.second ?: defaultDockTopPx(panel))
                        .coerceIn(0, bottomLimit(panel))
                }
            }

            // Placement truth: the on-screen silhouette center in px.
            demoCenterX = params.x +
                panel.silhouetteLeftFor(t, dockLeft) +
                panel.silhouetteSideFor(t) / 2f
            lastMoveTime = 0L
            vx = 0f
            vy = 0f

            attachDemoTouch(panel)
            wm.addView(panel, params)
            view = panel
            confirmPlaying = false

            // The real bubble's two entrances (v3): docked pills slide in
            // from their edge; FREE circles fade + scale in place.
            if (restoreFree) {
                panel.alpha = 0f
                panel.scaleX = 0.7f
                panel.scaleY = 0.7f
                panel.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(300)
                    .setInterpolator(enterInterp)
                    .start()
            } else {
                val fromX = panel.slideDistancePx
                panel.translationX = if (dockLeft) -fromX else fromX
                panel.alpha = 0f
                panel.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(460)
                    .setInterpolator(enterInterp)
                    .start()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * The demo interaction (owner request): drag glides with the live
     * pill↔circle morph and releases into REAL BubbleOverlay physics;
     * long-press warms the real hold curve; a completed hold plays the
     * delete exit and the pill disappears — no deletion ever (it comes
     * back on the next slider touch).
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachDemoTouch(panel: HoldPanelView) {
        val density = panel.resources.displayMetrics.density
        val slop = 8f * density

        var downX = 0f
        var downY = 0f
        var moved = false

        panel.setOnTouchListener { v, ev ->
            if (!v.layoutParams.javaClass.name.contains("WindowManager")) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Touch only on the pill silhouette — taps outside fall
                    // through to the settings screen behind.
                    if (!panel.hitsButton(ev.x, ev.y)) return@setOnTouchListener false
                    if (confirmPlaying) return@setOnTouchListener true
                    stopAnim()
                    downX = ev.rawX
                    downY = ev.rawY
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY
                    lastMoveTime = ev.eventTime
                    moved = false
                    vx = 0f
                    vy = 0f
                    // Re-derive the tracked center: scale changes or a
                    // pending relayout may have shifted it since last touch.
                    demoCenterX = windowCenterX(panel)
                    cancelHide()
                    panel.startHold() // demo: the real hold curve, visual only
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (confirmPlaying) return@setOnTouchListener true
                    val now = ev.eventTime
                    val dt = (now - (lastMoveTime.takeIf { it > 0 } ?: now)).coerceAtLeast(1L)
                    // Same velocity EMA as the real bubble (16ms-normalized).
                    vx = vx * 0.6f + ((ev.rawX - lastTouchX) / dt * 16f) * 0.4f
                    vy = vy * 0.6f + ((ev.rawY - lastTouchY) / dt * 16f) * 0.4f
                    lastMoveTime = now
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY

                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (moved || abs(dx) > slop || abs(dy) > slop) {
                        if (!moved) {
                            moved = true
                            panel.cancelHold() // drag cancels the demo hold
                        }
                        val p = v.layoutParams as WindowManager.LayoutParams
                        p.y = (p.y + dy.toInt()).coerceIn(0, bottomLimit(panel))
                        // The morph follows the finger in real time —
                        // pill at the edge, circle one pill-width out.
                        updatePlacement(panel, demoCenterX + dx)
                    }
                    downX = ev.rawX
                    downY = ev.rawY
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasMoved = moved
                    moved = false
                    lastMoveTime = 0L
                    if (!confirmPlaying) {
                        when {
                            // The real bubble's flick-to-dock (owner round 4):
                            // a QUICK flick toward an edge docks directly with
                            // the smooth glide — same threshold, same curve.
                            wasMoved && wantsEdgeSnap(vx) -> animateDock(
                                panel,
                                toLeft = vx < 0f,
                            )

                            wasMoved -> startPhysics(panel) // the real release inertia
                            else -> panel.cancelHold()      // plain tap → glow decays
                        }
                    }
                    scheduleHide()
                    true
                }

                else -> false
            }
        }
    }

    // ------------------------------------------------------------- placement

    /**
     * The single placement path, mirroring BubbleOverlay.updatePlacement:
     * derives the morph from the physical distance to the nearest edge
     * (continuous, no flip-flop), pins the window to the on-screen silhouette
     * center, and keeps the tracked center truthful after int rounding.
     */
    private fun updatePlacement(panel: HoldPanelView, center: Float) {
        val p = panel.layoutParams as? WindowManager.LayoutParams ?: return
        val dm = panel.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val flush = panel.pillWidthPx / 2f   // flush center at a screen edge
        val travel = panel.pillWidthPx       // one pill-width = full morph distance

        val dLeft = center
        val dRight = w - center
        val dMin = if (dLeft < dRight) dLeft else dRight
        val t = ((dMin - flush) / travel).coerceIn(0f, 1f)

        // Basis follows the nearer edge, but only inside the morph zone —
        // at t=1 both bases converge (a flip mid-morph would mirror the
        // half-morphed pill: the real bubble's old glitch).
        if (t < 1f) currentBasisLeft = dLeft <= dRight

        demoCenterX = center.coerceIn(flush, w - flush)
        panel.setMorph(t, currentBasisLeft)
        val local = panel.silhouetteLeftFor(t, currentBasisLeft) +
            panel.silhouetteSideFor(t) / 2f
        p.x = (demoCenterX - local).toInt()
            .coerceIn(0, (w - panel.measuredWidth).toInt().coerceAtLeast(0))
        demoCenterX = p.x + local
        tryPlace(panel, p)
    }

    /** Window-left X so the silhouette center sits at [center]. */
    private fun windowXForCenter(panel: HoldPanelView, center: Float): Int {
        val t = panel.morphT
        val local = panel.silhouetteLeftFor(t, currentBasisLeft) +
            panel.silhouetteSideFor(t) / 2f
        return (center - local).toInt()
    }

    /** Truthful center read-back from the placed window (rounding included). */
    private fun windowCenterX(panel: HoldPanelView): Float {
        val p = panel.layoutParams as WindowManager.LayoutParams
        return p.x + panel.silhouetteLeftFor(panel.morphT, currentBasisLeft) +
            panel.silhouetteSideFor(panel.morphT) / 2f
    }

    private fun tryPlace(panel: HoldPanelView, p: WindowManager.LayoutParams) {
        val wm = windowContext?.getSystemService(WindowManager::class.java) ?: return
        runCatching { wm.updateViewLayout(panel, p) }
    }

    private fun bottomLimit(panel: View): Int =
        (panel.resources.displayMetrics.heightPixels - panel.measuredHeight)
            .coerceAtLeast(0)

    // ------------------------------------------------------------- physics

    /**
     * Release inertia — now the REAL bubble's Choreographer physics 1:1
     * (owner's demo rule): frame-clock steps at display vsync (120Hz renders
     * 120 steps/s), dt-aware decay (0.92^frames keeps the glide identical on
     * any refresh rate), the same -0.35 edge bounce, and the same mid-glide
     * edge snap — crossing INTO the morph band with outward velocity docks
     * smoothly instead of bouncing away.
     */
    private fun startPhysics(panel: HoldPanelView) {
        stopAnim()
        lastPhysicsUptime = android.os.SystemClock.uptimeMillis()
        animRunnable = object : Runnable {
            override fun run() {
                val now = android.os.SystemClock.uptimeMillis()
                val frames = ((now - lastPhysicsUptime).coerceAtLeast(1L))
                    .toFloat() / (1_000f / 120f).coerceAtLeast(1f) // ~120fps steps
                lastPhysicsUptime = now

                // Per-step decay keeps the settle curve refresh-rate
                // independent (0.92 was per-16ms; scales for the real dt).
                val decay = 0.92.pow(frames.toDouble()).toFloat().coerceAtMost(0.95f)
                vx *= decay
                vy *= decay

                val p = panel.layoutParams as? WindowManager.LayoutParams ?: return
                val dm = panel.resources.displayMetrics
                val w = dm.widthPixels.toFloat()
                val flush = panel.pillWidthPx / 2f

                // Horizontal bounce off the morph boundary (flush center) —
                // the shape squeezes to a pill for an instant and bounces
                // out, exactly like the real bubble.
                var nc = demoCenterX + vx * frames
                if (nc <= flush) {
                    nc = flush
                    if (vx < 0) vx *= -0.35f
                } else if (nc >= w - flush) {
                    nc = w - flush
                    if (vx > 0) vx *= -0.35f
                }

                val yMax = bottomLimit(panel)
                var ny = (p.y + vy * frames).toInt()
                if (ny <= 0) {
                    ny = 0
                    if (vy < 0) vy *= -0.35f
                } else if (ny >= yMax) {
                    ny = yMax
                    if (vy > 0) vy *= -0.35f
                }
                p.y = ny
                updatePlacement(panel, nc)

                // Mid-glide edge snap (same as the real bubble): crossing
                // INTO the morph band with outward (away-from-dock) velocity
                // docks smoothly instead of bouncing away.
                val dLeft = demoCenterX
                val dRight = w - demoCenterX
                val inBand = dLeft < flush + panel.pillWidthPx ||
                    dRight < flush + panel.pillWidthPx
                if (inBand && (vx < 0f == !currentBasisLeft || vx > 0f == currentBasisLeft) &&
                    abs(vx) > 1.2f * density
                ) {
                    animRunnable = null
                    animateDock(panel, toLeft = vx < 0f)
                    return
                }

                if (abs(vx) > 0.4f || abs(vy) > 0.4f) {
                    android.view.Choreographer.getInstance().postFrameCallback { run() }
                } else {
                    animRunnable = null
                    settle(panel)
                }
            }
        }.also { r ->
            android.view.Choreographer.getInstance().postFrameCallback {
                if (animRunnable === r) r.run()
            }
        }
    }

    /** Timestamp of the last physics step (dt-aware decay). */
    private var lastPhysicsUptime = 0L

    private fun settle(panel: HoldPanelView) {
        if (panel.morphT >= 0.999f) {
            // Full circle: FREE placement — it stays right there. Memory
            // only; PanelState is NEVER written (the real bubble's spot
            // survives the demo untouched).
            freeDemo = true
            freeDemoCenterX = demoCenterX
            freeDemoTop = (panel.layoutParams as? WindowManager.LayoutParams)?.y
                ?: freeDemoTop
            panel.settleVisuals()
        } else {
            animateDock(panel)
        }
    }

    /**
     * The REAL bubble's dock choreography (owner round 6 "still too slow"):
     * distance-scaled duration — a full crossing runs 180ms/ease-out quad,
     * short post-bounce hops land in ~70ms so the pill tacks into the edge
     * instead of crawling. Same curve BubbleOverlay.animateDock uses, so
     * the demo feels identical to the real overlay.
     */
    private fun animateDock(panel: HoldPanelView, toLeft: Boolean? = null) {
        stopAnim()
        freeDemo = false
        if (toLeft != null) currentBasisLeft = toLeft
        val from = demoCenterX
        val startTime = SystemClock.uptimeMillis()
        animRunnable = object : Runnable {
            override fun run() {
                val dm = panel.resources.displayMetrics
                val w = dm.widthPixels.toFloat()
                val flush = panel.pillWidthPx / 2f // adaptive to scale changes
                val target = if (currentBasisLeft) flush else w - flush
                // Duration scales with travel — same formula as the real
                // bubble (full crossing 180ms, short hops ≈70ms minimum).
                val travel = kotlin.math.abs(target - from)
                val duration =
                    (travel / (panel.pillWidthPx * 2.2f)).coerceIn(0.38f, 1f) * 180f
                val t = ((SystemClock.uptimeMillis() - startTime) / duration).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t) // ease-out quad
                updatePlacement(panel, from + (target - from) * eased)
                if (t < 1f) {
                    handler.postDelayed(this, 16)
                } else {
                    animRunnable = null
                    panel.settleVisuals()
                }
            }
        }.also { handler.postDelayed(it, 16) }
    }

    /**
     * Flick threshold — identical to the real bubble's wantsEdgeSnap: a fast
     * release toward an edge docks directly (owner round 4). 4.5dp/frame at
     * the 60-reference separates a deliberate flick from a drag-stop.
     */
    private fun wantsEdgeSnap(velocityX: Float): Boolean =
        abs(velocityX) > (4.5f * density)

    private val density get() = view?.resources?.displayMetrics?.density ?: 3.2f

    private fun stopAnim() {
        animRunnable?.let { handler.removeCallbacks(it) }
        animRunnable = null
    }

    // -------------------------------------------------------------- confirm

    /**
     * The REAL delete feel (owner feedback), demo-safe: haptic pop at the
     * completion instant (the same beat confirmHold uses: vibrate 60 → 95ms
     * → exit), the pill then LEAVES THE SCREEN exactly like a real delete —
     * free circle fades in place, docked pill slides out its edge — with a
     * 120ms confirmation beat as it vanishes, and the window is removed
     * (view=null + windowContext cleanup, like hide()). No return glide: a
     * completed hold must make the icon disappear (owner UAT: it kept
     * popping back in "still red"). No session, no MediaStore, ever; the
     * demo reappears the next time the user plays a size slider
     * (update → ensureWindow rebuilds it — nothing extra).
     */
    private fun playConfirmDemo(panel: HoldPanelView) {
        if (confirmPlaying || view !== panel) return
        confirmPlaying = true
        stopAnim()
        val wctx = windowContext ?: return
        val gen = generation
        vibrate(wctx, 60)
        handler.postDelayed({
            if (gen != generation || view !== panel) return@postDelayed
            // The real per-shape exit — and NO return: the demo pill
            // vanishes on a completed hold (owner feedback R2).
            val gone = Runnable {
                if (gen != generation || view !== panel) return@Runnable
                // Confirmation beat at the moment the pill is gone — the
                // real "delete done" feel.
                vibrate(wctx, 120)
                val wm = windowContext?.getSystemService(WindowManager::class.java)
                val ctx = windowContext
                view = null
                confirmPlaying = false
                cancelHide()
                // Deleted feel: the demo re-births DOCKED on the next slider
                // touch — never back at the free spot it "deleted" from.
                freeDemo = false
                freeDemoCenterX = 0f
                panel.onHoldConfirmed = null
                panel.setOnTouchListener(null)
                runCatching { wm?.removeViewImmediate(panel) }
                if (ctx === windowContext) windowContext = null
            }
            if (panel.isFree) {
                // Real exitFade choreography for the free squircle — plus
                // the same 1-frame-reappear guard the real bubble got.
                panel.markExiting()
                panel.animate()
                    .alpha(0f)
                    .scaleX(0.85f).scaleY(0.85f)
                    .setDuration(260)
                    .setInterpolator(exitInterp)
                    .withEndAction(gone)
                    .start()
            } else {
                // Real exitSlide choreography for the docked pill + guard.
                panel.markExiting()
                val outX = panel.slideDistancePx
                panel.animate()
                    .translationX(if (currentBasisLeft) -outX else outX)
                    .alpha(0f)
                    .setDuration(360)
                    .setInterpolator(exitInterp)
                    .withEndAction(gone)
                    .start()
            }
        }, 95)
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

    // -------------------------------------------------------------- lifecycle

    /** Show/update the preview at the given scale percentages. */
    fun update(ctx: Context, panelScalePercent: Int, iconScalePercent: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { update(ctx, panelScalePercent, iconScalePercent) }
            return
        }
        if (!ensureWindow(ctx)) return
        val panel = view ?: return
        val oldTop = (panel.layoutParams as? WindowManager.LayoutParams)?.y ?: 0
        val oldWindowHeight = panel.measuredHeight
        panel.setPanelScale(panelScalePercent)
        panel.setIconScale(iconScalePercent)
        // The window resizes around its top-left when the pill scale
        // changes; re-derive params AFTER the relayout pass so the on-screen
        // silhouette stays pinned (the pill must not slide while sized) —
        // for the right edge too, since everything anchors to the tracked
        // center rather than to a raw params.x.
        panel.post {
            if (view !== panel) return@post
            val p = panel.layoutParams as? WindowManager.LayoutParams ?: return@post
            p.y = (oldTop + (oldWindowHeight - panel.measuredHeight) / 2)
                .coerceIn(0, bottomLimit(panel))
            if (freeDemo) {
                // Free circle: pin the on-screen center — the circle just
                // breathes smaller/larger in place.
                freeDemoTop = p.y
                updatePlacement(panel, demoCenterX)
            } else {
                // Docked pill: re-derive the FLUSH center for the new pill
                // width — morph returns to exactly 0 (kenara sıfır
                // birleşim), never a half-morphed stuck-off-the-edge shape.
                val w = panel.resources.displayMetrics.widthPixels.toFloat()
                val flush = panel.pillWidthPx / 2f
                updatePlacement(panel, if (currentBasisLeft) flush else w - flush)
            }
        }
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
        generation++
        val panel = view ?: return
        view = null
        stopAnim()
        cancelHide()
        confirmPlaying = false
        val wm = windowContext?.getSystemService(WindowManager::class.java)
        val ctx = windowContext
        panel.animate().cancel()
        panel.onHoldConfirmed = null
        panel.setOnTouchListener(null)
        // Same exit rule as the real bubble's dismissals: the FREE circle
        // fades in place; the docked pill slides back out its edge (A7).
        // markExiting guards the same 1-frame reappear the real bubble had.
        panel.markExiting()
        if (panel.isFree) {
            panel.animate()
                .alpha(0f)
                .scaleX(0.85f).scaleY(0.85f)
                .setDuration(240)
                .setInterpolator(exitInterp)
                .withEndAction {
                    runCatching { wm?.removeViewImmediate(panel) }
                    if (ctx === windowContext) windowContext = null
                }
                .start()
        } else {
            val outX = panel.slideDistancePx
            panel.animate()
                .translationX(if (currentBasisLeft) -outX else outX)
                .alpha(0f)
                .setDuration(240)
                .setInterpolator(exitInterp)
                .withEndAction {
                    runCatching { wm?.removeViewImmediate(panel) }
                    if (ctx === windowContext) windowContext = null
                }
                .start()
        }
    }
}

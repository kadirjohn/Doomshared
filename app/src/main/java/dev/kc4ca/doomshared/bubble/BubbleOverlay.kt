package dev.kc4ca.doomshared.bubble

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A short-lived delete-confirm bubble attached to an application-overlay
 * window context.
 *
 * Owner spec: the bubble morphs CONTINUOUSLY between the docked half-pill
 * (flush at a screen edge) and the free circle (mid-screen). One pill-width
 * of travel from the edge completes the morph; gliding back re-docks with
 * the same curve. The window never re-measures — the silhouette interpolates
 * inside a fixed-size window (glitch fix: the old discrete shape switch
 * re-measured + re-blurred on every flip and the icon popped).
 *
 * Placement state is the on-screen silhouette center; params.x is derived
 * from it each frame, so the shape morph can never move the bubble.
 */
internal class BubbleOverlay(
    private val context: Context,
    private val sessionId: String,
    private val onClosed: (BubbleOverlay) -> Unit,
) {
    private val wm = requireNotNull(context.getSystemService(WindowManager::class.java))
    private val resources get() = context.resources
    private var panel: HoldPanelView? = null

    /** Dock basis (nearest edge memory); meaningful below morphT=1 only. */
    private var basisLeft = true

    /** On-screen silhouette center X in px — the primary placement state. */
    private var centerX = 0f

    private val handler = Handler(Looper.getMainLooper())
    private var autoDismissTimer: CountDownTimer? = null
    private var closing = false

    // Physics state (unchanged from v0.2)
    private var vx = 0f
    private var vy = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveTime = 0L
    private var animRunnable: Runnable? = null

    private val enterInterp = PathInterpolator(0.18f, 0.78f, 0.22f, 1f)
    private val exitInterp = PathInterpolator(0.42f, 0f, 0.78f, 0.30f)
    private val snapDistancePx get() = (16f * resources.displayMetrics.density).toInt()

    @SuppressLint("RtlHardcoded")
    fun show() {
        val prefs = Prefs.get(context)
        val view = HoldPanelView(context).apply {
            setHoldDuration(prefs.holdThresholdMs)
            setPanelScale(prefs.panelScalePercent)
            setIconScale(prefs.iconScalePercent)
            onHoldConfirmed = { confirmHold() }
        }

        val w = resources.displayMetrics.widthPixels.toFloat()
        val flush = flushCenterPx(view)

        // Restore the persisted position — it also decides the shape: offset
        // 0 = docked flush, positive = free (silhouette-center offset from
        // the saved edge).
        val saved = PanelState.lastPosition(context)
        basisLeft = saved == null || PanelState.isDockLeft(context)
        val savedOffset = (saved?.first ?: 0).coerceAtLeast(0)
        val free = savedOffset > snapDistancePx

        centerX = when {
            !free -> if (basisLeft) flush else w - flush
            basisLeft -> savedOffset.toFloat().coerceIn(flush + snapDistancePx, w - flush)
            else -> (w - savedOffset).coerceIn(flush + snapDistancePx, w - flush)
        }

        view.setMorph(if (free) 1f else 0f, basisLeft)
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = windowXFor(view)
            y = (saved?.second ?: bottomLimit(view) / 2).coerceIn(0, bottomLimit(view))
            // 120Hz feel (measured root cause): the panel classifies
            // content without an explicit rate as frameRateCategory
            // "normal" → 60Hz cap (DisplayInfo: renderFrameRate 120 but
            // category normal=60/high=90). Request the display's own
            // rate for this window so drags glide at full speed.
            preferredRefreshRate = context.display?.refreshRate ?: 120f
            preferredDisplayModeId = context.display?.mode?.modeId ?: 0
        }

        // Entrance: free bubbles fade+scale in place; docked ones slide in
        // from their edge (v3 reference choreography).
        if (free) {
            view.alpha = 0f
            view.scaleX = 0.7f
            view.scaleY = 0.7f
        } else {
            val fromX = view.slideDistancePx
            view.translationX = if (basisLeft) -fromX else fromX
            view.alpha = 0f
        }

        wm.addView(view, params)
        panel = view

        if (free) {
            view.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(300)
                .setInterpolator(enterInterp)
                .start()
        } else {
            view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(460)
                .setInterpolator(enterInterp)
                .start()
        }

        // Owner-requested entrance breath: the backspace icon flashes
        // iPhone-camera amber while gliding in, then settles to grey —
        // the 'you can hold me' cue. Runs beside the entrance animation;
        // a hold cancels it instantly (the red curve takes over).
        view.startIntroBreath()

        attachTouch(view)
        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
        registerScreenOffGuard()
    }

    /**
     * Test plan §"Paylaşım sırasında ekran kilitlenmesi": when the screen
     * turns off while the bubble is up, close it SILENTLY and keep the
     * source — a delete-confirm bubble must not linger over the lock
     * screen (sensitive-media disclosure) and lock itself never deletes.
     */
    private fun registerScreenOffGuard() {
        val view = panel ?: return
        context.registerReceiver(
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
        )
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                runCatching { context.unregisterReceiver(screenOffReceiver) }
            }
        })
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closing) return
            closing = true
            stopAnim()
            SessionRepository.advance(sessionId, SessionStage.KEPT)
            panel?.let { exitFade(it) }
        }
    }

    fun dismiss() {
        if (SessionRepository.get(sessionId)?.stage == SessionStage.TARGET_OPEN) {
            SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
        close()
    }

    // ------------------------------------------------------------- placement

    /**
     * The single placement path: derives the morph from the physical
     * distance to the nearest edge (continuous, no flip-flop), keeps the
     * window pinned to the on-screen silhouette center, and re-draws.
     * Cheap: no relayout, masks re-blur only across coarse buckets.
     */
    private fun updatePlacement(center: Float) {
        val view = panel ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val flush = flushCenterPx(view)
        val travel = view.pillWidthPx // one pill-width = full morph distance

        val dLeft = center
        val dRight = w - center
        val dMin = min(dLeft, dRight)
        val t = ((dMin - flush) / travel).coerceIn(0f, 1f)

        // Basis follows the nearer edge, but only inside the morph zone —
        // at t=1 both bases are equivalent (converged silhouette), and a
        // flip mid-morph would mirror a half-morphed pill (the old glitch).
        if (t < 1f) basisLeft = dLeft <= dRight

        centerX = center.coerceIn(flush, w - flush)
        view.setMorph(t, basisLeft)
        params.x = windowXFor(view).coerceIn(0, (w - view.measuredWidth).toInt().coerceAtLeast(0))
        // Keep the tracked center truthful after integer rounding/clamping.
        centerX = params.x + view.silhouetteLeftFor(t, basisLeft) + view.silhouetteSideFor(t) / 2f
        schedulePlacement(view, params)
    }

    /** Window-left X so the silhouette center sits at [centerX]. */
    private fun windowXFor(view: HoldPanelView): Int {
        val local = view.silhouetteLeftFor(view.morphT, basisLeft) + view.silhouetteSideFor(view.morphT) / 2f
        return (centerX - local).roundToInt()
    }

    private fun flushCenterPx(view: HoldPanelView): Float = view.pillWidthPx / 2f

    // -------------------------------------------------------------- touch

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouch(panel: HoldPanelView) {
        val density = resources.displayMetrics.density
        val slop = (8 * density).toInt()

        var downX = 0f
        var downY = 0f
        var movedFar = false

        panel.setOnTouchListener { v, ev ->
            if (closing) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!panel.hitsButton(ev.x, ev.y)) return@setOnTouchListener false
                    stopAnim()
                    downX = ev.rawX
                    downY = ev.rawY
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY
                    lastMoveTime = ev.eventTime
                    movedFar = false
                    vx = 0f
                    vy = 0f
                    cancelAutoDismiss()

                    // Progressive hold begins immediately; the panel drives its
                    // own visual curve (no binary red — spec s.3).
                    panel.startHold()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val now = ev.eventTime
                    val dt = (now - (lastMoveTime.takeIf { it > 0 } ?: now)).coerceAtLeast(1L)
                    vx = vx * 0.6f + ((ev.rawX - lastTouchX) / dt * 16f) * 0.4f
                    vy = vy * 0.6f + ((ev.rawY - lastTouchY) / dt * 16f) * 0.4f
                    lastMoveTime = now
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY

                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (movedFar || abs(dx) > slop || abs(dy) > slop) {
                        if (!movedFar) {
                            movedFar = true
                            // Drag start cancels the hold safely (spec s.6).
                            panel.cancelHold()
                        }
                        val p = v.layoutParams as? WindowManager.LayoutParams
                        if (p != null) {
                            // The morph follows the finger in real time —
                            // pill at the edge, circle one pill-width out.
                            updateLayoutY(p, p.y + dy.toInt())
                            updatePlacement(centerX + dx)
                        }
                        downX = ev.rawX
                        downY = ev.rawY
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    panel.cancelHold()
                    when {
                        // TEST-PLANI "Kapatma alanına sürükleme" — drag-and-
                        // release inside the top dismiss zone closes the
                        // bubble; the source is ALWAYS kept on this path.
                        movedFar && insideDismissZone(ev.rawY) -> dismiss()

                        // Owner request: a QUICK flick toward an edge docks
                        // directly with the smooth re-dock glide — no long
                        // slow drag needed to re-dock anymore.
                        movedFar && wantsEdgeSnap(vx) -> animateDock(
                            toLeft = vx < 0f,
                        )

                        movedFar -> startPhysics()
                        else -> persistCurrentPosition()
                    }
                    scheduleAutoDismiss(Prefs.get(context).bubbleTimeoutMs)
                    lastMoveTime = 0L
                    true
                }

                else -> false
            }
        }
    }

    /**
     * Coalesced window placement (owner: drag still "feels 60fps"): input
     * MOVE events arrive at touch-panel rate (120–480Hz), each previously
     * doing a synchronous updateViewLayout binder hop. Now the params are
     * updated immediately (state stays truthful) but the binder call runs
     * at most ONCE per display frame on the Choreographer.
     *
     * Crash fix (owner's captured debug log): the OLD ArrayMap iteration
     * raced a re-entrant schedulePlacement inside the same frame callback —
     * MapIterator.getKey() hit an empty backing array and killed the
     * process (the "baloncuk birden bire disappear" force-close). The
     * pending work now lives in a plain list snapshot: drained atomically,
     * no live map iterators anywhere.
     */
    private var framePlacementPending = false
    private val pendingPlacements = ArrayList<Pair<HoldPanelView, WindowManager.LayoutParams>>()

    private fun schedulePlacement(view: HoldPanelView, params: WindowManager.LayoutParams) {
        // Replace any queued entry for the same view (last write wins).
        pendingPlacements.removeAll { it.first === view }
        pendingPlacements.add(view to params)
        if (framePlacementPending) return
        framePlacementPending = true
        Choreographer.getInstance().postFrameCallback {
            framePlacementPending = false
            // Drain atomically — a MOVE arriving DURING this loop re-queues
            // for the next frame, never mutating the snapshot we iterate.
            val drained = ArrayList(pendingPlacements)
            pendingPlacements.clear()
            drained.forEach { (v, p) ->
                if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, p) }
            }
        }
    }

    private fun updateLayoutY(params: WindowManager.LayoutParams, y: Int) {
        val view = panel ?: return
        params.y = y.coerceIn(0, bottomLimit(view))
        schedulePlacement(view, params)
    }

    /**
     * Top dismiss zone (TEST-PLANI drag-to-close): the top status-bar band.
     * Release there closes the bubble and keeps the source.
     */
    private fun insideDismissZone(rawY: Float): Boolean =
        rawY <= dismissZoneHeightPx()

    private fun dismissZoneHeightPx(): Float {
        val dm = resources.displayMetrics
        val statusBar = runCatching {
            @Suppress("DEPRECATION")
            dm.heightPixels * 0.03f + 24f * dm.density
        }.getOrDefault(48f * dm.density)
        return statusBar
    }

    // ------------------------------------------------------------- physics

    /**
     * Flick threshold: a fast release toward an edge docks directly
     * (owner request — no more slow-approach hunting to re-dock).
     * px/frame at 60-reference ~ tapping hard; tuned for a deliberate
     * flick vs an accidental drag-stop.
     */
    private fun wantsEdgeSnap(velocityX: Float): Boolean =
        abs(velocityX) > (4.5f * resources.displayMetrics.density)

    private fun startPhysics() {
        stopAnim()
        val v = panel ?: return

        // Frame-clock (Choreographer) physics: matches the display vsync
        // (120Hz renders twice as many steps as 60Hz) instead of the old
        // fixed 16ms handler ticks. dt-aware decay keeps the glide feel
        // identical on any refresh rate.
        lastFrameUptime = android.os.SystemClock.uptimeMillis()
        animRunnable = object : Runnable {
            override fun run() {
                val now = android.os.SystemClock.uptimeMillis()
                val frames = ((now - lastFrameUptime).coerceAtLeast(1L))
                    .toFloat() / (1_000f / 120f).coerceAtLeast(1f) // ~120fps steps
                lastFrameUptime = now

                // Per-step decay keeps the settle curve refresh-rate
                // independent (0.92 was per-16ms; scales for the real dt).
                val decay = 0.92.pow(frames.toDouble()).toFloat().coerceAtMost(0.95f)
                vx *= decay
                vy *= decay

                val p = v.layoutParams as? WindowManager.LayoutParams ?: return
                updateLayoutY(p, p.y + (vy * frames).toInt())
                // Bounce off the morph boundary (flush center) — the shape
                // squeezes back to a pill for an instant and bounces out.
                updatePlacement(centerX + vx * frames)

                // Mid-glide edge snap: crossing INTO the morph band with
                // outward velocity docks smoothly instead of bouncing away.
                val inBand = viewInMorphBand(v)
                if (inBand && (vx < 0f == !basisLeft || vx > 0f == basisLeft) && abs(vx) > 1.2f * density) {
                    animRunnable?.let { handler.removeCallbacks(it) }
                    animRunnable = null
                    animateDock(toLeft = vx < 0f)
                    return
                }

                if (abs(vx) > 0.4f || abs(vy) > 0.4f) {
                    Choreographer.getInstance().postFrameCallback { run() }
                } else {
                    animRunnable = null
                    settle()
                }
            }
        }.also { r ->
            animRunnable = r
            Choreographer.getInstance().postFrameCallback {
                if (animRunnable === r) r.run()
            }
        }
    }

    private val density get() = resources.displayMetrics.density
    private var lastFrameUptime = 0L

    /** True while the silhouette center is inside the edge-morph band. */
    private fun viewInMorphBand(v: HoldPanelView): Boolean {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val flush = flushCenterPx(v)
        val dLeft = centerX
        val dRight = w - centerX
        return dLeft < flush + v.pillWidthPx || dRight < flush + v.pillWidthPx
    }

    private fun settle() {
        val view = panel ?: return
        if (view.morphT < 0.999f) {
            animateDock()
        } else {
            // Free rest: exact masks at the final shape, remember the spot.
            persistCurrentPosition()
            view.settleVisuals()
        }
    }

    /**
     * Smooth re-dock (owner request): glide the center flush to the nearest
     * edge; the morph follows the position curve, so the circle closes into
     * the pill in one continuous motion. Uses the frame clock (vsync), so
     * 120Hz displays animate at 120 steps/s — buttery like the reference.
     */
    private fun animateDock(toLeft: Boolean? = null) {
        val view = panel ?: return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val flush = flushCenterPx(view)
        val dockLeft = toLeft ?: basisLeft
        basisLeft = dockLeft
        val target = if (dockLeft) flush else w - flush
        val from = centerX
        val startTime = android.os.SystemClock.uptimeMillis()
        // Owner (round 6): still too slow after the bounce. Previously
        // flat 220ms; first fix scaled by distance but kept a soft floor.
        // Now a snappier curve: full crossing = 180ms (the whole dock
        // choreography read fast-but-smooth in trials), short post-bounce
        // hops bottom out at ~70ms with a keener ease so the pill "tacks"
        // into the edge instead of crawling.
        val travel = abs(target - from)
        val duration = (travel / (view.pillWidthPx * 2.2f)).coerceIn(0.38f, 1f) * 180L

        animRunnable = object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - startTime)
                    .toFloat() / duration).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t) // ease-out quad
                updatePlacement(from + (target - from) * eased)
                if (t < 1f) {
                    Choreographer.getInstance().postFrameCallback { run() }
                } else {
                    animRunnable = null
                    persistCurrentPosition()
                    view.settleVisuals()
                }
            }
        }.also { r ->
            animRunnable = r
            Choreographer.getInstance().postFrameCallback {
                if (animRunnable === r) r.run()
            }
        }
    }

    /** Remember the current spot: docked = offset 0, free = center offset from edge. */
    private fun persistCurrentPosition() {
        val view = panel ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val w = resources.displayMetrics.widthPixels
        val free = view.morphT >= 0.999f
        val offset = if (free) {
            (if (basisLeft) centerX else w - centerX).toInt().coerceAtLeast(0)
        } else 0
        PanelState.savePosition(context, basisLeft, offset, params.y)
    }

    private fun stopAnim() {
        animRunnable?.let { handler.removeCallbacks(it) }
        animRunnable = null
    }

    private fun bottomLimit(view: View): Int =
        (resources.displayMetrics.heightPixels - view.measuredHeight).coerceAtLeast(0)

    // ----------------------------------------------------------- confirm

    private fun confirmHold() {
        val view = panel ?: return
        if (closing) return
        closing = true
        cancelAutoDismiss()
        vibrate(60)

        handler.postDelayed(
            {
                // Free circle fades out in place (owner request); docked
                // panels keep the v3 edge slide.
                if (view.isFree) exitFade(view) else exitSlide(view)
                when (val result = DeletionCoordinator.request(context, sessionId)) {
                    is DeletionCoordinator.Attempt.DoneVerified -> {
                        vibrate(120)
                        ResultNotifier.notifyDeleteDone(context, sessionId)
                    }
                    is DeletionCoordinator.Attempt.DialogRequired ->
                        ResultNotifier.launchDeleteDialog(context, sessionId, result.intentSender)
                    is DeletionCoordinator.Attempt.Failed ->
                        ResultNotifier.notifyDeleteFailed(context, sessionId)
                }
            },
            95,
        )
    }

    /** Gentle in-place fade for the free squircle. */
    private fun exitFade(view: HoldPanelView) {
        // 1-frame-reappear guard (owner's latest log): no frame callbacks and
        // no draws may fire once the exit starts — a late hold/intro tick
        // could repaint a full silhouette one frame after the fade's zero.
        view.markExiting()
        view.animate()
            .alpha(0f)
            .scaleX(0.85f)
            .scaleY(0.85f)
            .setDuration(260)
            .setInterpolator(exitInterp)
            .withEndAction { close() }
            .start()
    }

    private fun exitSlide(view: HoldPanelView) {
        // Same guard as exitFade — the slide must be the LAST thing drawn.
        view.markExiting()
        val exitX = view.slideDistancePx
        view.animate()
            .translationX(if (basisLeft) -exitX else exitX)
            .alpha(0f)
            .setDuration(360)
            .setInterpolator(exitInterp)
            .withEndAction { close() }
            .start()
    }

    private fun close() {
        val view = panel ?: return
        panel = null
        cancelAutoDismiss()
        handler.removeCallbacksAndMessages(null)
        view.onHoldConfirmed = null
        view.setOnTouchListener(null)
        view.animate().cancel()
        runCatching { wm.removeViewImmediate(view) }.onFailure {
            Log.w("Doomshared.Bubble", "could not detach edge panel for $sessionId", it)
        }
        onClosed(this)
    }

    // ------------------------------------------------------------ timers

    private fun cancelAutoDismiss() {
        autoDismissTimer?.cancel()
    }

    private fun scheduleAutoDismiss(timeoutMs: Long) {
        autoDismissTimer?.cancel()
        autoDismissTimer = object : CountDownTimer(timeoutMs, timeoutMs) {
            override fun onTick(millisUntilDone: Long) {}
            override fun onFinish() {
                val view = panel ?: return
                closing = true
                stopAnim()
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                if (view.isFree) exitFade(view) else exitSlide(view)
            }
        }.start()
    }

    private fun vibrate(ms: Long) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            ?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}

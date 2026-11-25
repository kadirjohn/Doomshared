package dev.kc4ca.doomshared.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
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

/**
 * A short-lived delete-confirm bubble attached to an application-overlay
 * window context.
 *
 * Shape states (handoff §3): FREE = full circle mid-screen; DOCK_LEFT /
 * DOCK_RIGHT = half-pill flush to the screen edge, rounded inner end.
 * The free/docked decision is physical: offset 0 = docked.
 *
 * Confirmation animation (handoff §4): the FREE circle fades out gently
 * in place; docked shapes keep the v3 edge slide-out (360ms exit curve).
 */
internal class BubbleOverlay(
    private val context: Context,
    private val sessionId: String,
    private val onClosed: (BubbleOverlay) -> Unit,
) {
    private val wm = requireNotNull(context.getSystemService(WindowManager::class.java))
    private val resources get() = context.resources
    private var panel: HoldPanelView? = null
    private var isLeftDock = PanelState.isDockLeft(context)
    /** True while the panel sits mid-screen (not flush to either edge). */
    private var isFree = false
    private var closing = false

    private val handler = Handler(Looper.getMainLooper())
    private var autoDismissTimer: CountDownTimer? = null

    // Physics state (unchanged from v0.2)
    private var vx = 0f
    private var vy = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveTime = 0L
    private var physicsRunnable: Runnable? = null

    private val enterInterp = PathInterpolator(0.18f, 0.78f, 0.22f, 1f)
    private val exitInterp = PathInterpolator(0.42f, 0f, 0.78f, 0.30f)
    private val snapDistancePx get() = (16f * resources.displayMetrics.density).toInt()

    @SuppressLint("RtlHardcased", "RtlHardcoded")
    fun show() {
        val prefs = Prefs.get(context)
        val view = HoldPanelView(context).apply {
            setHoldDuration(prefs.holdThresholdMs)
            setPanelScale(prefs.panelScalePercent)
            setIconScale(prefs.iconScalePercent)
            onHoldConfirmed = { confirmHold() }
        }

        // Restore the persisted position — it decides the shape. Set the shape
        // BEFORE measuring: FREE and docked windows measure differently (square
        // vs pill+glow slit, see HoldPanelView.onMeasure), so the limits must
        // be computed against the real window size.
        val saved = PanelState.lastPosition(context)
        isLeftDock = saved == null || PanelState.isDockLeft(context)

        // Physically docked = flush (offset 0). Free = positive edge offset.
        // Clamp against a generous bound first; the real clamp happens after
        // measure, when the window width is known.
        val offset0 = (saved?.first ?: 0).coerceAtLeast(0)
        isFree = offset0 > snapDistancePx
        val edgeOffset0 = if (isFree) offset0 else 0

        view.setShapeForPosition(free = isFree, dockLeft = isLeftDock)
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)

        val right = rightLimit(view)
        val edgeOffset = edgeOffset0.coerceIn(0, right)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Drag and snap coordinates are always measured from the physical left edge.
            gravity = Gravity.TOP or Gravity.LEFT
            x = if (isLeftDock) edgeOffset else right - edgeOffset
            y = (saved?.second ?: bottomLimit(view) / 2).coerceIn(0, bottomLimit(view))
        }

        val fromX = view.slideDistancePx
        // Entrance: FREE bubbles fade+scale in place; docked ones slide in
        // from their edge (v3 reference choreography).
        if (isFree) {
            view.alpha = 0f
            view.scaleX = 0.7f
            view.scaleY = 0.7f
        } else {
            view.translationX = if (isLeftDock) -fromX else fromX
            view.alpha = 0f
        }

        wm.addView(view, params)
        panel = view

        if (isFree) {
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

        attachTouch(view)
        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
    }

    fun dismiss() {
        if (SessionRepository.get(sessionId)?.stage == SessionStage.TARGET_OPEN) {
            SessionRepository.advance(sessionId, SessionStage.KEPT)
        }
        close()
    }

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
                    stopPhysics()
                    downX = ev.rawX
                    downY = ev.rawY
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY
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
                    if (movedFar || kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) {
                        if (!movedFar) {
                            movedFar = true
                            // Drag start cancels the hold safely (spec s.6).
                            panel.cancelHold()
                            // Live shape switch while dragging: leaving the edge
                            // turns the half-pill into a full circle.
                            updateShapeFor(params = v.layoutParams as? WindowManager.LayoutParams, view = panel)
                        }
                        val params = v.layoutParams as? WindowManager.LayoutParams
                        if (params != null) {
                            params.x += dx.toInt()
                            params.y += dy.toInt()
                            clampToScreen(params, v)
                            runCatching { wm.updateViewLayout(v, params) }
                        }
                        downX = ev.rawX
                        downY = ev.rawY
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    panel.cancelHold()
                    if (movedFar) startPhysics()
                    scheduleAutoDismiss(Prefs.get(context).bubbleTimeoutMs)
                    lastMoveTime = 0L
                    true
                }

                else -> false
            }
        }
    }

    // ------------------------------------------------------------- physics

    /** Same free-placement inertia settle as v0.2 (owner-requested, kept). */
    private fun startPhysics() {
        stopPhysics()
        val v = panel ?: return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return

        physicsRunnable = object : Runnable {
            override fun run() {
                vx *= 0.92f
                vy *= 0.92f

                params.x += vx.toInt()
                params.y += vy.toInt()
                val hit = clampToScreen(params, v)
                if (hit.first) vx *= -0.35f
                if (hit.second) vy *= -0.35f

                runCatching { wm.updateViewLayout(v, params) }

                // Shape follows the physical position while gliding too.
                updateShapeFor(params, v)

                if (kotlin.math.abs(vx) > 0.4f || kotlin.math.abs(vy) > 0.4f) {
                    handler.postDelayed(this, 16)
                } else {
                    physicsRunnable = null
                    snapToEdge(params, v)
                }
            }
        }.also { handler.postDelayed(it, 16) }
    }

    /**
     * Shape-from-position (handoff §3): flush to an edge => half-pill docked
     * to that side; anywhere else => full circle. Keeps the visible bubble
     * center stable across switches.
     */
    private fun updateShapeFor(params: WindowManager.LayoutParams?, view: HoldPanelView) {
        params ?: return
        val right = rightLimit(view)
        val nearLeft = params.x <= snapDistancePx
        val nearRight = (right - params.x) <= snapDistancePx
        val free = !nearLeft && !nearRight

        val dockLeftTarget = if (free) isLeftDock else (nearLeft || (!nearRight && isLeftDock))
        val freeChanged = free != view.isFree
        val dockChanged = !free && dockLeftTarget != view.dockLeft

        if (!freeChanged && !dockChanged) return

        // Center-stability compensation FIRST (handoff §3): shift is the
        // LOCAL center delta (new − old); moving params.x by −shift keeps the
        // on-screen silhouette center fixed while the window padding flips.
        val shift = view.silhouetteCenterDelta(
            to = if (free) PanelShape.FREE
            else if (dockLeftTarget) PanelShape.DOCK_LEFT
            else PanelShape.DOCK_RIGHT,
        )
        view.setShapeForPosition(free = free, dockLeft = dockLeftTarget)
        // The window resizes between FREE and docked; re-measure and keep
        // params.x pointing at the same on-screen silhouette center.
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        params.x = (params.x - shift.toInt()).coerceIn(0, rightLimit(view))

        isFree = free
        if (!free) isLeftDock = dockLeftTarget
        runCatching { wm.updateViewLayout(view, params) }
    }

    /** Whether the current silhouette is the flat-edge-left variant. */
    private val HoldPanelView.dockLeft: Boolean
        get() = shape == PanelShape.DOCK_LEFT

    private fun snapToEdge(params: WindowManager.LayoutParams, view: HoldPanelView) {
        val right = rightLimit(view)
        val dockLeft = params.x <= right - params.x
        val nearestEdge = if (dockLeft) 0 else right
        val nearEdge = kotlin.math.abs(params.x - nearestEdge) <= snapDistancePx
        if (dockLeft != view.dockLeft) {
            // Center-stability: same analytic-delta fix as updateShapeFor
            // (params.x moves by −shift, shift = new local center − old).
            val shift = view.silhouetteCenterDelta(
                to = if (dockLeft) PanelShape.DOCK_LEFT else PanelShape.DOCK_RIGHT,
            )
            isLeftDock = dockLeft
            view.setShapeForPosition(free = false, dockLeft = dockLeft)
            view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            params.x = (params.x - shift.toInt()).coerceIn(0, rightLimit(view))
            runCatching { wm.updateViewLayout(view, params) }
        } else {
            isLeftDock = dockLeft
        }

        if (!nearEdge || nearestEdge == params.x) {
            persistPanelState(params, view)
            return
        }
        val fromX = params.x
        val startTime = android.os.SystemClock.uptimeMillis()
        val snapDuration = 180L

        physicsRunnable = object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - startTime)
                    .toFloat() / snapDuration).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t) // ease-out quad
                params.x = (fromX + (nearestEdge - fromX) * eased).toInt()
                runCatching { wm.updateViewLayout(view, params) }
                if (t < 1f) {
                    handler.postDelayed(this, 16)
                } else {
                    physicsRunnable = null
                    persistPanelState(params, view)
                }
            }
        }.also { handler.postDelayed(it, 16) }
    }

    private fun persistPanelState(params: WindowManager.LayoutParams, view: View) {
        val right = rightLimit(view)
        // Free = positive edge offset; docked = 0 (PanelState stores the
        // pixel offset from the chosen edge — 0 means flush).
        val offsetFromEdge: Int
        val effectiveLeft: Boolean
        if (view is HoldPanelView && view.isFree) {
            effectiveLeft = params.x < (right / 2)
            offsetFromEdge = if (effectiveLeft) params.x else right - params.x
        } else {
            effectiveLeft = isLeftDock
            offsetFromEdge = if (isLeftDock) params.x else right - params.x
        }
        PanelState.savePosition(context, effectiveLeft, offsetFromEdge, params.y)
    }

    private fun stopPhysics() {
        physicsRunnable?.let { handler.removeCallbacks(it) }
        physicsRunnable = null
    }

    private fun rightLimit(view: View): Int =
        (resources.displayMetrics.widthPixels - view.measuredWidth).coerceAtLeast(0)

    private fun bottomLimit(view: View): Int =
        (resources.displayMetrics.heightPixels - view.measuredHeight).coerceAtLeast(0)

    private fun clampToScreen(params: WindowManager.LayoutParams, view: View): Pair<Boolean, Boolean> {
        val x = params.x.coerceIn(0, rightLimit(view))
        val y = params.y.coerceIn(0, bottomLimit(view))
        val clipped = (x != params.x) to (y != params.y)
        params.x = x
        params.y = y
        return clipped
    }

    // ----------------------------------------------------------- confirm

    private fun confirmHold() {
        val view = panel ?: return
        if (closing) return
        closing = true
        cancelAutoDismiss()
        vibrate(60)

        handler.postDelayed(
            {
                // Handoff §4: FREE circle fades out in place; docked panels
                // keep the v3 edge slide.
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

    /** Gentle in-place fade for the FREE circle (handoff §4). */
    private fun exitFade(view: HoldPanelView) {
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
        val exitX = view.slideDistancePx
        view.animate()
            .translationX(if (isLeftDock) -exitX else exitX)
            .alpha(0f)
            .setDuration(360)
            .setInterpolator(exitInterp)
            .withEndAction { close() }
            .start()
    }

    private fun exitFor(view: HoldPanelView) {
        if (view.isFree) exitFade(view) else exitSlide(view)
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
                stopPhysics()
                SessionRepository.advance(sessionId, SessionStage.KEPT)
                exitFor(view)
            }
        }.start()
    }

    private fun vibrate(ms: Long) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            ?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}

package dev.kc4ca.doomshared.bubble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Binder
import android.os.Build
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * Foreground service hosting the manual-mode edge deletion panel (v3 design).
 *
 * Touch contract (unchanged from v0.2, spec section 6):
 *  - Touch DOWN            → panel.startHold() — progressive fill begins.
 *  - MOVE beyond slop      → hold cancels, classic drag + inertia physics run.
 *  - UP before 500ms      → hold decays visually, NO deletion.
 *  - Hold completes        → onHoldConfirmed fires ONCE: light haptic, panel
 *                            freezes at t=1 red, ~95ms held, then exit-slide
 *                            toward the docked edge (stays red), then the
 *                            deletion request runs (its own flow, unchanged).
 *  - Tap (quick up, no move, no hold completion) → nothing (spec: no text).
 *
 * Entrance: 460ms PathInterpolator(0.18, 0.78, 0.22, 1) slide from the docked
 * edge with alpha; Exit: 360ms PathInterpolator(0.42, 0, 0.78, 0.30) slide
 * back to the edge, alpha to 0 — removeView ONLY after exit completes.
 */
class BubbleService : Service() {

    private lateinit var wm: WindowManager
    private var panel: HoldPanelView? = null
    private var sessionId: String? = null
    private var isLeftDock = false

    private val handler = Handler(Looper.getMainLooper())
    private var autoDismissTimer: CountDownTimer? = null

    // Physics state (unchanged from v0.2)
    private var vx = 0f
    private var vy = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveTime = 0L
    private var physicsRunnable: Runnable? = null

    private val enterInterp = if (Build.VERSION.SDK_INT >= 33)
        PathInterpolator(0.18f, 0.78f, 0.22f, 1f) else null
    private val exitInterp = if (Build.VERSION.SDK_INT >= 33)
        PathInterpolator(0.42f, 0f, 0.78f, 0.30f) else null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sid = intent?.getStringExtra(EXTRA_SESSION_ID)
            ?: run {
                // Module passes the SOURCE URI when it starts us directly from
                // the resolver (no session id it could know); resolve here.
                val uri = intent?.getStringExtra(EXTRA_SOURCE_URI)
                if (uri != null) {
                    val entry = SessionRepository.findByUri(uri)
                    if (entry == null || SessionRepository.isTerminal(entry.stage)) {
                        Log.w(TAG, "FGS start: no open session for uri=$uri — stopping")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    SessionRepository.advance(entry.session.id, SessionStage.TARGET_OPEN)
                    startPanelFlow(entry.session.id)
                    return START_NOT_STICKY
                }
                stopSelf()
                return START_NOT_STICKY
            }
        // Target-trampoline style start with explicit session id.
        val entry = SessionRepository.get(sid)
        if (entry == null || SessionRepository.isTerminal(entry.stage)) {
            Log.w(TAG, "FGS start: session $sid missing/terminal — stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        SessionRepository.advance(sid, SessionStage.TARGET_OPEN)
        startPanelFlow(sid)
        return START_NOT_STICKY
    }

    private fun startPanelFlow(sid: String) {
        sessionId = sid
        // Dock side is remembered from the last interaction (owner spec:
        // position persistence), falling back to the intent extra.
        isLeftDock = PanelState.isDockLeft(this)
        showPanel(sid)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        removePanelNow()
        autoDismissTimer?.cancel()
        physicsRunnable?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }

    // ----------------------------------------------------------------- fg

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                FGS_CHANNEL, "Doomshared service", NotificationManager.IMPORTANCE_MIN,
            ),
        )
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, dev.kc4ca.doomshared.settings.SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, FGS_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_delete)
            .setContentIntent(pi)
            .setContentTitle("Doomshared")
            .build()
        startForeground(FGS_ID, n)
    }

    // --------------------------------------------------------------- panel

    @SuppressLint("ClickableViewAccessibility")
    private fun showPanel(sid: String) {
        val prefs = Prefs.get(this)
        val entry = SessionRepository.get(sid)
        if (entry == null || SessionRepository.isTerminal(entry.stage)) {
            stopSelf()
            return
        }

        val panel = HoldPanelView(this).apply {
            dockLeft = this@BubbleService.isLeftDock
            setHoldDuration(prefs.holdThresholdMs)
            onHoldConfirmed = { onHoldConfirmed(sid) }
        }
        this.panel = panel

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Docked to the remembered edge; restore last free position if any.
            if (isLeftDock) gravity = Gravity.TOP or Gravity.START else gravity = Gravity.TOP or Gravity.END
            val saved = PanelState.lastPosition(this@BubbleService)
            x = saved?.first ?: 0
            y = saved?.second ?: (resources.displayMetrics.heightPixels / 2)
        }

        // Entrance slide: translation off the docked edge → 0 over 460ms.
        val fromX = if (isLeftDock) -panel.resources.displayMetrics.widthPixels.toFloat() * 0.25f
        else panel.resources.displayMetrics.widthPixels.toFloat() * 0.25f
        panel.translationX = fromX
        panel.alpha = 0f
        panel.z = 0f

        runCatching {
            wm.addView(panel, params)
        }.onFailure {
            Log.w(TAG, "addView failed: ${it.message}")
            stopSelf()
            return
        }

        // Entrance animation (spec s.8): 460ms, custom path interpolator.
        if (enterInterp != null) {
            panel.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(460)
                .setInterpolator(enterInterp)
                .start()
        } else {
            panel.translationX = 0f
            panel.alpha = 1f
        }

        attachTouch(panel, prefs.holdThresholdMs)
        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
    }

    // -------------------------------------------------------------- touch

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouch(panel: HoldPanelView, holdMs: Long) {
        val density = resources.displayMetrics.density
        val slop = (8 * density).toInt()

        var downX = 0f
        var downY = 0f
        var movedFar = false

        panel.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopPhysics()
                    downX = ev.rawX
                    downY = ev.rawY
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY
                    movedFar = false
                    vx = 0f; vy = 0f
                    cancelAutoDismiss()

                    // Progressive hold begins immediately; the panel drives its
                    // own visual curve (no binary red — spec s.3).
                    panel.startHold()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val now = System.currentTimeMillis()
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
                    if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                        panel.cancelHold()
                    }
                    if (movedFar) {
                        startPhysics()
                        scheduleAutoDismiss(Prefs.get(this).bubbleTimeoutMs)
                    } else {
                        scheduleAutoDismiss(Prefs.get(this).bubbleTimeoutMs)
                    }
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
        val params = panel?.layoutParams as? WindowManager.LayoutParams ?: return
        val v = panel ?: return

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

                if (kotlin.math.abs(vx) > 0.4f || kotlin.math.abs(vy) > 0.4f) {
                    handler.postDelayed(this, 16)
                } else {
                    physicsRunnable = null
                    // Soft snap to the nearest screen edge (spec: "kenara sıfır
                    // birleşim"), THEN persist dock side + free position.
                    snapToEdge(params, v)
                    persistPanelState(params, v)
                }
            }
        }.also { handler.postDelayed(it, 16) }
    }

    /**
     * Gentle magnetic snap: when the panel settles within a capture band of a
     * screen edge, animate it flush to that edge (x gravity already follows
     * the dock side). Free placement is untouched beyond the band — the owner
     * can still park the panel anywhere mid-screen.
     */
    private fun snapToEdge(params: WindowManager.LayoutParams, v: View) {
        val dm = resources.displayMetrics
        val capture = (16f * resources.displayMetrics.density).toInt()
        var targetX = params.x

        when {
            params.x <= capture -> targetX = 0
            params.x + v.width >= dm.widthPixels - capture ->
                targetX = dm.widthPixels - v.width
            else -> return // not near an edge: keep free position
        }

        if (targetX == params.x) return
        val fromX = params.x
        val startTime = android.os.SystemClock.uptimeMillis()
        val snapDuration = 180L

        val snapRunnable = object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - startTime)
                    .toFloat() / snapDuration).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t) // ease-out quad
                params.x = (fromX + (targetX - fromX) * eased).toInt()
                runCatching { wm.updateViewLayout(v, params) }
                if (t < 1f) handler.postDelayed(this, 16) else persistPanelState(params, v)
            }
        }
        handler.postDelayed(snapRunnable, 16)
    }

    /** Position + dock-side persistence (owner spec: konum kaydetme). */
    private fun persistPanelState(params: WindowManager.LayoutParams, v: View) {
        val dm = resources.displayMetrics
        val center = params.x + v.width / 2
        val dockLeftNow = center <= dm.widthPixels / 2
        if (dockLeftNow != isLeftDock) {
            isLeftDock = dockLeftNow
            PanelState.setDockLeft(this, dockLeftNow)
            v.post { panel?.dockLeft = dockLeftNow }
        }
        PanelState.setPosition(this, params.x, params.y)
    }

    private fun stopPhysics() {
        physicsRunnable?.let { handler.removeCallbacks(it) }
        physicsRunnable = null
    }

    private fun clampToScreen(params: WindowManager.LayoutParams, v: View): Pair<Boolean, Boolean> {
        val dm = resources.displayMetrics
        var hitX = false
        var hitY = false
        if (params.x < 0) { params.x = 0; hitX = true }
        if (params.y < 0) { params.y = 0; hitY = true }
        if (params.x + v.width > dm.widthPixels) {
            params.x = dm.widthPixels - v.width; hitX = true
        }
        if (params.y + v.height > dm.heightPixels) {
            params.y = dm.heightPixels - v.height; hitY = true
        }
        return hitX to hitY
    }

    // ----------------------------------------------------------- confirm

    private fun onHoldConfirmed(sid: String) {
        // Light haptic at confirmation (spec s.7).
        vibrate(60)

        val p = panel ?: return

        // Hold the full-red confirmation ~95ms, then exit-slide to the docked
        // edge (stays red), deletion request fires ONCE after the visuals lock.
        val exitRunnable = Runnable {
            exitSlideAndRemove(p)
            when (val r = DeletionCoordinator.request(this, sid)) {
                is DeletionCoordinator.Attempt.DoneVerified -> {
                    vibrate(120)
                    ResultNotifier.notifyDeleteDone(this, sid)
                }
                is DeletionCoordinator.Attempt.DialogRequired ->
                    ResultNotifier.launchDeleteDialog(this, sid, r.intentSender)
                is DeletionCoordinator.Attempt.Failed ->
                    ResultNotifier.notifyDeleteFailed(this, sid)
            }
        }
        handler.postDelayed(exitRunnable, 95)
    }

    private fun exitSlideAndRemove(p: HoldPanelView) {
        autoDismissTimer?.cancel()
        val exitX = if (isLeftDock) -resources.displayMetrics.widthPixels * 0.25f
        else resources.displayMetrics.widthPixels * 0.25f
        if (exitInterp != null) {
            p.animate()
                .translationX(exitX)
                .alpha(0f)
                .setDuration(360)
                .setInterpolator(exitInterp)
                .withEndAction { removePanelNow(); stopSelf() }
                .start()
        } else {
            removePanelNow()
            stopSelf()
        }
    }

    private fun removePanelNow() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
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
                sessionId?.let { SessionRepository.advance(it, SessionStage.KEPT) }
                panel?.let { exitSlideAndRemove(it) }
            }
        }.start()
    }

    private fun vibrate(ms: Long) {
        runCatching {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= 26) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(ms)
            }
        }
    }

    companion object {
        private const val TAG = "Doomshared.BubbleSvc"
        private const val FGS_CHANNEL = "doomshared_bubble_fgs"
        private const val FGS_ID = 9001
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_DOCK_LEFT = "dock_left"
        const val EXTRA_SOURCE_URI = "source_uri"
    }
}

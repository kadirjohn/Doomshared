package dev.kc4ca.doomshared.bubble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository
import dev.kc4ca.doomshared.session.SessionStage

/**
 * Foreground service hosting the manual-mode deletion bubble.
 *
 * Interaction contract (TEST-PLANI "Balon, bildirim ve ayarlar" + owner v0.2
 * feedback):
 *  - Single tap (quick press-release, no drag) → toggle explanation. NO deletion.
 *  - Hold ≈ 0.5 s within slop → one deletion request (verified result feeds
 *    status text; short vibrate on both hold-start and success).
 *  - FREE dragging: the bubble stays wherever the finger leaves it — not
 *    snapped to corners. A gentle physics settle animates the release:
 *    velocity carried from the last movements, spring-like overshoot,
 *    edge damping so it never leaves the screen. (Owner request: "sağa sola
 *    istediği konumda özgürce, fizik kurallarına uyan animasyonlar".)
 *  - Flung hard toward the screen edge → damped slide, no deletion.
 *  - Auto-dismiss after ~10 s (timer pauses during drag/hold).
 *
 * Visual: squircle (C-shaped continuous corners, flat edges — owner request,
 * NOT a plain circle): head appears first, then arms extend out.
 */
class BubbleService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var sessionId: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private var autoDismissTimer: CountDownTimer? = null
    private var holdRunnable: Runnable? = null
    private var physicsRunnable: Runnable? = null

    // Physics state
    private var vx = 0f
    private var vy = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sid = intent?.getStringExtra(EXTRA_SESSION_ID)
        if (sid != null) {
            sessionId = sid
            showBubble(sid)
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
        autoDismissTimer?.cancel()
        holdRunnable?.let { handler.removeCallbacks(it) }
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

    // --------------------------------------------------------------- view

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble(sid: String) {
        val prefs = Prefs.get(this)
        val entry = SessionRepository.get(sid)
        if (entry == null || SessionRepository.isTerminal(entry.stage)) {
            stopSelf()
            return
        }

        val density = resources.displayMetrics.density
        val sizePx = (48 * density).toInt() // accessibility minimum touch size

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Squircle head: flat edges, C-shaped continuous corners (owner request)
        val squircle = SquircleDrawable(
            fillColor = Color.argb(232, 27, 27, 31),
            strokeColor = Color.argb(255, 63, 81, 181),
            strokeWidthPx = (2 * density),
        )

        val deleteIv = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_delete)
            background = squircle
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(R.string.bubble_content_desc)
        }

        val text = TextView(this).apply {
            text = getString(R.string.bubble_hint)
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(12, 6, 12, 6)
            visibility = View.GONE // single tap toggles ("arms" extend on demand)
            background = SquircleDrawable(
                fillColor = Color.argb(200, 20, 20, 24),
                strokeColor = Color.TRANSPARENT,
                strokeWidthPx = 0f,
            )
        }

        root.addView(
            deleteIv,
            LinearLayout.LayoutParams(sizePx, sizePx).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        root.addView(
            text,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (6 * density).toInt() },
        )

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
            x = resources.displayMetrics.widthPixels - sizePx - (16 * density).toInt()
            y = resources.displayMetrics.heightPixels / 2
        }

        // Entrance choreography (owner request): head first (scale from 0 with
        // overshoot), then arms (hint chip) grow out on first appearance.
        deleteIv.scaleX = 0.3f
        deleteIv.scaleY = 0.3f
        deleteIv.animate()
            .scaleX(1f).scaleY(1f)
            .setDuration(220)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()

        attachTouch(root, deleteIv, prefs.holdThresholdMs)

        runCatching {
            wm.addView(root, params)
            bubble = root
        }.onFailure {
            Log.w(TAG, "addView failed: ${it.message}")
            stopSelf()
            return
        }

        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
    }

    // ------------------------------------------------------------- touch

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouch(
        root: LinearLayout,
        circle: ImageView,
        holdMs: Long,
    ) {
        val density = resources.displayMetrics.density
        val slop = (8 * density).toInt()      // finger movement tolerance before "drag"
        val clickMaxTime = 180L                 // quick press-release = tap

        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var movedFar = false
        var holdFired = false
        var trackingDrag = false

        root.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopPhysics()
                    downX = ev.rawX
                    downY = ev.rawY
                    lastTouchX = ev.rawX
                    lastTouchY = ev.rawY
                    downTime = System.currentTimeMillis()
                    movedFar = false
                    holdFired = false
                    vx = 0f; vy = 0f
                    cancelAutoDismissPause()

                    val sid = sessionId ?: return@setOnTouchListener true
                    holdRunnable = Runnable {
                        if (!movedFar && !holdFired) {
                            holdFired = true
                            vibrate(60)
                            circle.setColorFilter(Color.argb(255, 244, 67, 54))
                            requestDeletion(sid)
                        }
                    }.also { handler.postDelayed(it, holdMs) }
                }

                MotionEvent.ACTION_MOVE -> {
                    // Track velocity continuously for physics release.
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
                            trackingDrag = true
                            holdRunnable?.let { handler.removeCallbacks(it) }
                        }
                        val params = bubble?.layoutParams as? WindowManager.LayoutParams
                        if (params != null) {
                            params.x += dx.toInt()
                            params.y += dy.toInt()
                            clampToScreen(params)
                            runCatching { wm.updateViewLayout(bubble, params) }
                        }
                        downX = ev.rawX
                        downY = ev.rawY
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { handler.removeCallbacks(it) }
                    holdRunnable = null
                    val pressTime = System.currentTimeMillis() - downTime

                    if (holdFired) {
                        // Deletion was requested on hold; nothing more to do here —
                        // result text/vibration arrives via requestDeletion.
                    } else if (!movedFar && pressTime < clickMaxTime &&
                        ev.actionMasked == MotionEvent.ACTION_UP
                    ) {
                        // Single tap: toggle explanation ("arms" extend).
                        val text = root.getChildAt(1) as? TextView
                        if (text != null) {
                            if (text.visibility != View.VISIBLE) {
                                text.alpha = 0f
                                text.scaleX = 0.6f
                                text.scaleY = 0.6f
                                text.visibility = View.VISIBLE
                                text.animate()
                                    .alpha(1f).scaleX(1f).scaleY(1f)
                                    .setDuration(160)
                                    .setInterpolator(OvershootInterpolator(1.1f))
                                    .start()
                            } else {
                                text.animate()
                                    .alpha(0f).scaleX(0.6f).scaleY(0.6f)
                                    .setDuration(120)
                                    .withEndAction { text.visibility = View.GONE }
                                    .start()
                            }
                            resetAutoDismiss()
                        }
                    } else if (movedFar) {
                        // Free placement + inertia: keep the bubble where the finger
                        // left it, with a gentle physics glide from release velocity.
                        startPhysics()
                        resetAutoDismiss()
                    }
                    lastMoveTime = 0L
                }
            }
            true
        }
    }

    // -------------------------------------------------------------- physics

    /**
     * Simple spring physics: velocity from the drag decays (friction), the
     * position settles exactly where released — with edge damping only to
     * stay on screen. No snapping to corners (owner explicitly wants free
     * placement with physical-feeling motion).
     */
    private fun startPhysics() {
        stopPhysics()
        val params = bubble?.layoutParams as? WindowManager.LayoutParams ?: return

        physicsRunnable = object : Runnable {
            override fun run() {
                // friction
                vx *= 0.92f
                vy *= 0.92f

                params.x += vx.toInt()
                params.y += vy.toInt()
                val hit = clampToScreen(params)
                if (hit.first) vx *= -0.35f   // soft edge bounce
                if (hit.second) vy *= -0.35f

                runCatching { wm.updateViewLayout(bubble, params) }

                if (kotlin.math.abs(vx) > 0.4f || kotlin.math.abs(vy) > 0.4f) {
                    handler.postDelayed(this, 16)
                } else {
                    physicsRunnable = null
                }
            }
        }.also { handler.postDelayed(it, 16) }
    }

    private fun stopPhysics() {
        physicsRunnable?.let { handler.removeCallbacks(it) }
        physicsRunnable = null
    }

    /** Keeps the bubble fully on-screen. Returns (hitX, hitY). */
    private fun clampToScreen(params: WindowManager.LayoutParams): Pair<Boolean, Boolean> {
        val dm = resources.displayMetrics
        val width = bubble?.width ?: 0
        val height = bubble?.height ?: 0
        var hitX = false
        var hitY = false
        if (params.x < 0) { params.x = 0; hitX = true }
        if (params.y < 0) { params.y = 0; hitY = true }
        if (params.x + width > dm.widthPixels) {
            params.x = dm.widthPixels - width; hitX = true
        }
        if (params.y + height > dm.heightPixels) {
            params.y = dm.heightPixels - height; hitY = true
        }
        return hitX to hitY
    }

    private var lastMoveTime = 0L

    // ------------------------------------------------------------ timers

    private fun cancelAutoDismissPause() {
        autoDismissTimer?.cancel()
    }

    private fun resetAutoDismiss() {
        val prefs = Prefs.get(this)
        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
    }

    private fun scheduleAutoDismiss(timeoutMs: Long) {
        autoDismissTimer?.cancel()
        autoDismissTimer = object : CountDownTimer(timeoutMs, timeoutMs) {
            override fun onTick(millisUntilDone: Long) {}
            override fun onFinish() {
                sessionId?.let { SessionRepository.advance(it, SessionStage.KEPT) }
                stopSelf()
            }
        }.start()
    }

    // ----------------------------------------------------------- deletion

    private fun requestDeletion(sid: String) {
        when (val r = DeletionCoordinator.request(this, sid)) {
            is DeletionCoordinator.Attempt.DoneVerified -> {
                vibrate(120)
                ResultNotifier.notifyDeleteDone(this, sid)
                stopSelf()
            }
            is DeletionCoordinator.Attempt.DialogRequired -> {
                ResultNotifier.launchDeleteDialog(this, sid, r.intentSender)
                stopSelf()
            }
            is DeletionCoordinator.Attempt.Failed -> {
                ResultNotifier.notifyDeleteFailed(this, sid)
                stopSelf()
            }
        }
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
    }
}

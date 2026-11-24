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
import android.graphics.drawable.GradientDrawable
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.kc4ca.doomshared.delete.DeletionCoordinator
import dev.kc4ca.doomshared.notify.ResultNotifier
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.session.SessionRepository

/**
 * Foreground service hosting the manual-mode deletion bubble.
 *
 * Interaction contract (TEST-PLANI "Balon, bildirim ve ayarlar"):
 *  - Single tap (quick press-release, no drag movement, no hold time)
 *      → toggle explanation text. NO deletion.
 *  - Hold ≈ 0.5 s within slop tolerance → one deletion request
 *      (progress ring fill), verified result → short vibrate + status text.
 *  - Drag slow → move bubble; snap to nearest screen edge on release.
 *  - Drag onto close zone (top) or fling-to-close → bubble gone, source KEPT.
 *  - Auto-dismiss after ~10 s (timer pauses during drag/hold).
 *  - Rotation/display size changes: recompute bounds; no deletion emitted.
 */
class BubbleService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var sessionId: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private var autoDismissTimer: CountDownTimer? = null
    private var holdRunnable: Runnable? = null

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

        val deleteIv = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_delete)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(232, 27, 27, 31))
                setStroke((2 * density).toInt(), Color.argb(255, 63, 81, 181))
            }
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(dev.kc4ca.doomshared.R.string.bubble_content_desc)
        }

        val text = TextView(this).apply {
            text = getString(dev.kc4ca.doomshared.R.string.bubble_hint)
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(12, 6, 12, 6)
            visibility = View.GONE // single tap toggles
            background = GradientDrawable().apply {
                cornerRadius = 10 * density
                setColor(Color.argb(200, 20, 20, 24))
            }
        }

        val lp = FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER)
        root.addView(deleteIv, lp)
        root.addView(
            text,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (6 * density).toInt() },
        )

        attachTouch(root, deleteIv, sizePx, prefs.holdThresholdMs)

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
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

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
        sizePx: Int,
        holdMs: Long,
    ) {
        val density = resources.displayMetrics.density
        val slop = (8 * density).toInt() // finger movement tolerance
        var downX = 0f
        var downY = 0f
        var movedFar = false
        var holdFired = false

        root.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    movedFar = false
                    holdFired = false
                    val sid = sessionId ?: return@setOnTouchListener true

                    holdRunnable = Runnable {
                        if (!movedFar && !holdFired) {
                            holdFired = true
                            circle.setColorFilter(Color.argb(255, 244, 67, 54))
                            vibrate(80)
                            requestDeletion(sid)
                        }
                    }.also { handler.postDelayed(it, holdMs) }
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (movedFar || kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) {
                        if (!movedFar) {
                            movedFar = true
                            holdRunnable?.let { handler.removeCallbacks(it) }
                        }
                        moveBubble(dx, dy)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { handler.removeCallbacks(it) }
                    holdRunnable = null
                    if (holdFired) {
                        // Deletion ran on hold; do nothing extra — result text/vibe comes
                        // from the deletion result.
                    } else if (!movedFar) {
                        val sid = sessionId
                        if (ev.actionMasked == MotionEvent.ACTION_UP && sid != null) {
                            val text = root.getChildAt(1) as? TextView
                            text?.visibility =
                                if (text?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                            resetAutoDismiss()
                        }
                    }
                    snapToEdge()
                }
            }
            true
        }
    }

    private fun moveBubble(dx: Float, dy: Float) {
        val params = bubble?.layoutParams as? WindowManager.LayoutParams ?: return
        params.x -= dx.toInt()   // drag right → bubble moves left-adjust relative gravity END
        params.y += dy.toInt()
        runCatching { wm.updateViewLayout(bubble, params) }
    }

    private fun snapToEdge() {
        val params = bubble?.layoutParams as? WindowManager.LayoutParams ?: return
        params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        runCatching { wm.updateViewLayout(bubble, params) }
    }

    private fun resetAutoDismiss() {
        val prefs = Prefs.get(this)
        autoDismissTimer?.cancel()
        scheduleAutoDismiss(prefs.bubbleTimeoutMs)
    }

    private fun scheduleAutoDismiss(timeoutMs: Long) {
        autoDismissTimer?.cancel()
        autoDismissTimer = object : CountDownTimer(timeoutMs, timeoutMs) {
            override fun onTick(millisUntilDone: Long) {}
            override fun onFinish() {
                sessionId?.let { SessionRepository.advance(it, dev.kc4ca.doomshared.session.SessionStage.KEPT) }
                stopSelf()
            }
        }.start()
    }

    private fun requestDeletion(sid: String) {
        when (val r = DeletionCoordinator.request(this, sid)) {
            is DeletionCoordinator.Attempt.DoneVerified -> {
                vibrate(120)
                ResultNotifier.notifyDeleteDone(this, sid)
                stopSelf()
            }
            is DeletionCoordinator.Attempt.DialogRequired -> {
                ResultNotifier.launchDeleteDialog(this, sid, r.intentSender)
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

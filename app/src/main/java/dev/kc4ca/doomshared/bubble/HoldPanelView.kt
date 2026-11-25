package dev.kc4ca.doomshared.bubble

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.PathParser
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the delete-confirm bubble and advances the hold animation on
 * display frames.
 *
 * Shape (handoff §3): the physical position picks one of three shapes —
 * free = full circle; docked = half-pill with the flat side flush to the
 * screen edge and the inner end rounded. Shape switches keep the visible
 * bubble center as stable as possible.
 *
 * Size (handoff §1): dp base metrics scale with display density
 * automatically (`dp()`); on top of that the user can scale the panel
 * (and independently the icon) from settings, 60–160% of the default.
 */
class HoldPanelView(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    // Base design metrics (dp) — reference sizes from the v3 spec.
    private val baseWidthDp = 82f
    private val baseHeightDp = 54f
    private val baseIconBoxDp = 33f

    /** User scaling, applied on top of density scaling. 1f = auto default. */
    private var panelScale = 1f
    private var iconScale = 1f

    private val buttonWidthPx get() = dp(baseWidthDp) * panelScale
    private val buttonHeightPx get() = dp(baseHeightDp) * panelScale
    private val iconBoxPx get() = dp(baseIconBoxDp) * panelScale * iconScale

    // Glow/shadow breathing room around the drawn silhouette.
    private val shadowPaddingPx get() = dp(24f) * panelScale

    private val button = RectF()
    private val silhouette = Path()
    private val border = Path()
    private val icon = PathParser().parsePathString(BACKSPACE_PATH).toPath().asAndroidPath()

    internal val slideDistancePx get() = buttonWidthPx + dp(20f)

    /** True when the shape has a flat edge flush to the left screen edge. */
    internal val buttonLeftInsetPx: Float
        get() = when (shape) {
            PanelShape.DOCK_LEFT -> 0f
            else -> shadowPaddingPx
        }

    /** Current shape; FREE panels draw a circle, docked ones a half-pill. */
    var shape: PanelShape = PanelShape.DOCK_RIGHT
        private set(value) {
            if (field == value) return
            field = value
            // The window width class differs between FREE (square, margins on
            // both sides) and docked (glow slit on the inner side only).
            requestLayout()
            updateGeometry()
            invalidate()
        }

    /** Physical position drives the shape (handoff §3): 0 offset = docked. */
    fun setShapeForPosition(free: Boolean, dockLeft: Boolean) {
        shape = when {
            free -> PanelShape.FREE
            dockLeft -> PanelShape.DOCK_LEFT
            else -> PanelShape.DOCK_RIGHT
        }
    }

    /**
     * Silhouette center X in window coordinates for [shape] — analytic, so it
     * is correct even before a relayout. Shape switches compensate params.x
     * with [silhouetteCenterDelta] to keep the visible bubble center stable
     * on screen (handoff §3).
     */
    internal fun silhouetteCenterXFor(shape: PanelShape): Float = when (shape) {
        PanelShape.FREE -> (buttonHeightPx + 2f * shadowPaddingPx) / 2f
        PanelShape.DOCK_LEFT -> buttonWidthPx / 2f
        PanelShape.DOCK_RIGHT -> shadowPaddingPx + buttonWidthPx / 2f
    }

    /** Center shift (window coords) the silhouette undergoes switching to [to]. */
    internal fun silhouetteCenterDelta(to: PanelShape): Float =
        silhouetteCenterXFor(to) - silhouetteCenterXFor(shape)

    val isFree: Boolean get() = shape == PanelShape.FREE

    /** User scaling setters (handoff §1): clamp to 0.6–1.6 of the default. */
    fun setPanelScale(percent: Int) {
        panelScale = (percent.coerceIn(MIN_SCALE_PERCENT, MAX_SCALE_PERCENT)) / 100f
        requestLayout()
        updateGeometry()
        invalidate()
    }

    fun setIconScale(percent: Int) {
        iconScale = (percent.coerceIn(MIN_SCALE_PERCENT, MAX_SCALE_PERCENT)) / 100f
        // Icon-only change needs no re-layout beyond a redraw; keep inside
        // the panel visually by clamping at draw time.
        invalidate()
    }

    var onHoldConfirmed: (() -> Unit)? = null
    var holdProgress: Float = 0f
        private set
    private var holdDurationMs = 500L
    private var holdStartUptime = 0L
    private var lastFrameUptime = 0L
    private var holding = false
    private var frameScheduled = false
    private val frameCallback = Choreographer.FrameCallback { animateHold() }

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillShader = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(0x80FF9B9B.toInt(), 0x52FF3B30, 0x1ADC2626, 0x00DC2626),
        floatArrayOf(0f, 0.40f, 0.72f, 1f),
        Shader.TileMode.CLAMP,
    )
    private val fillMatrix = Matrix()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = fillShader }

    private lateinit var neutralShadow: Bitmap
    private lateinit var nearGlow: Bitmap
    private lateinit var farGlow: Bitmap
    private lateinit var innerGlow: Bitmap

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // FREE = square window (circle + symmetric glow), DOCKED = glow slit on
        // the inner side only. All shapes share the same height.
        val w = when (shape) {
            PanelShape.FREE -> buttonHeightPx + 2f * shadowPaddingPx
            else -> buttonWidthPx + shadowPaddingPx
        }
        setMeasuredDimension(
            resolveSize(w.roundToInt(), widthMeasureSpec),
            resolveSize((buttonHeightPx + 2f * shadowPaddingPx).roundToInt(), heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
    }

    private fun updateGeometry() {
        if (width == 0 || height == 0) return
        if (shape == PanelShape.FREE) {
            // Square window, silhouette a centered square-ish rect: the circle's
            // bounding box is the button HEIGHT (54dp), not the 82dp pill width.
            val side = min(buttonHeightPx, buttonWidthPx)
            val l = (width - side) / 2f
            val t = (height - side) / 2f
            button.set(l, t, l + side, t + side)
            if (button.isEmpty) return
            val r = side / 2f
            silhouette.rewind()
            silhouette.addCircle(button.centerX(), button.centerY(), r, Path.Direction.CW)
            border.rewind()
            border.addCircle(
                button.centerX(), button.centerY(),
                (r - borderPaint.strokeWidth / 2f).coerceAtLeast(0f),
                Path.Direction.CW,
            )
            paintShadersAndShadowMasks()
            return
        }

        val left = min(buttonLeftInsetPx, width.toFloat())
        val rightEdge = min(left + buttonWidthPx, width.toFloat())
        button.set(left, shadowPaddingPx, rightEdge, height - shadowPaddingPx)
        if (button.isEmpty) return

        val dockLeftNow = shape == PanelShape.DOCK_LEFT
        val radius = minOf(dp(29f) * panelScale, button.height() / 2f, button.width())
        // Corner radii: flat (0) on the docked edge, full round on the inner end.
        val corners = if (dockLeftNow) {
            floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        } else {
            floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
        }
        silhouette.rewind()
        silhouette.addRoundRect(button, corners, Path.Direction.CW)
        buildOpenBorder(radius, dockLeftNow)

        paintShadersAndShadowMasks()
    }

    /** Shared shader + shadow-mask rebuild; the caller builds [silhouette]. */
    private fun paintShadersAndShadowMasks() {
        surfacePaint.shader = gradient(115.0, 0xEB36383F.toInt(), 0xEB25272D.toInt())
        redPaint.shader = gradient(120.0, 0xFFA94449.toInt(), 0xFF692C35.toInt())
        sheenPaint.shader = LinearGradient(
            0f, button.top, 0f, button.bottom,
            intArrayOf(0x29FFFFFF, 0x0AFFFFFF, 0x0D000000),
            floatArrayOf(0f, 0.40f, 1f),
            Shader.TileMode.CLAMP,
        )

        val shadowOffsetDir = when (shape) {
            PanelShape.DOCK_LEFT -> 3f
            PanelShape.DOCK_RIGHT -> -3f
            PanelShape.FREE -> 0f
        }
        neutralShadow = makeShadowMask(8f, shadowOffsetDir, 5f)
        nearGlow = makeShadowMask(12f)
        farGlow = makeShadowMask(21f)
        innerGlow = makeShadowMask(8f, inner = true)
    }

    private fun buildOpenBorder(outerRadius: Float, dockLeft: Boolean) {
        val inset = borderPaint.strokeWidth / 2f
        val radius = (outerRadius - inset).coerceAtLeast(0f)
        val top = button.top + inset
        val bottom = button.bottom - inset
        val farEdge = if (dockLeft) button.right - inset else button.left + inset
        val arcLeft = if (dockLeft) farEdge - 2f * radius else farEdge
        val arcRight = arcLeft + 2f * radius
        val startAngle = if (dockLeft) -90f else 90f
        val dockEdge = if (dockLeft) button.left else button.right
        val firstArcTop = if (dockLeft) top else bottom - 2f * radius
        val secondArcTop = if (dockLeft) bottom - 2f * radius else top
        border.rewind()
        border.moveTo(dockEdge, if (dockLeft) top else bottom)
        border.arcTo(arcLeft, firstArcTop, arcRight, firstArcTop + 2f * radius, startAngle, 90f, false)
        border.arcTo(arcLeft, secondArcTop, arcRight, secondArcTop + 2f * radius, startAngle + 90f, 90f, false)
        border.lineTo(dockEdge, if (dockLeft) bottom else top)
    }

    private fun gradient(angle: Double, startColor: Int, endColor: Int): LinearGradient {
        val radians = Math.toRadians(angle)
        val dx = sin(radians).toFloat()
        val dy = -cos(radians).toFloat()
        val halfLength = (abs(dx * button.width()) + abs(dy * button.height())) / 2f
        val x = dx * halfLength
        val y = dy * halfLength
        return LinearGradient(
            button.centerX() - x, button.centerY() - y,
            button.centerX() + x, button.centerY() + y,
            startColor, endColor, Shader.TileMode.CLAMP,
        )
    }

    /** Cache the soft edges on size or side changes so drawing a hold frame needs no new bitmaps. */
    private fun makeShadowMask(
        radius: Float,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        inner: Boolean = false,
    ): Bitmap {
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        mask.density = Bitmap.DENSITY_NONE
        val maskCanvas = Canvas(mask)
        val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            maskFilter = BlurMaskFilter(dp(radius) * panelScale, BlurMaskFilter.Blur.NORMAL)
        }
        if (inner) {
            maskCanvas.clipPath(silhouette)
            val outside = Path(silhouette).apply { toggleInverseFillType() }
            maskCanvas.drawPath(outside, blurPaint)
        } else {
            maskCanvas.translate(dp(offsetX) * panelScale, dp(offsetY) * panelScale)
            maskCanvas.drawPath(silhouette, blurPaint)
        }
        return mask
    }

    internal fun hitsButton(x: Float, y: Float): Boolean = button.contains(x, y)

    fun setHoldDuration(ms: Long) {
        holdDurationMs = ms
    }

    fun startHold() {
        val now = SystemClock.uptimeMillis()
        holdStartUptime = now
        lastFrameUptime = now
        holdProgress = 0f
        holding = true
        invalidate()
        scheduleFrame()
    }

    fun cancelHold() {
        if (!holding) return
        holding = false
        lastFrameUptime = SystemClock.uptimeMillis()
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (frameScheduled) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun animateHold() {
        frameScheduled = false
        val now = SystemClock.uptimeMillis()
        holdProgress = if (holding) {
            ((now - holdStartUptime).toFloat() / holdDurationMs).coerceIn(0f, 1f)
        } else {
            HoldCurve.decay(holdProgress, (now - lastFrameUptime) / 1000f)
        }
        lastFrameUptime = now
        invalidate()

        if (holding && holdProgress == 1f) {
            holding = false
            onHoldConfirmed?.invoke()
        } else if (holding || holdProgress > 0f) {
            scheduleFrame()
        }
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        frameScheduled = false
        holding = false
        holdProgress = 0f
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (button.isEmpty) return
        val t = HoldCurve.visual(holdProgress)

        drawShadow(canvas, neutralShadow, Color.BLACK, 0.27f * (1f - t * 0.5f))
        if (t > 0f) {
            drawShadow(canvas, farGlow, 0xFFFF5252.toInt(), 0.20f * t)
            drawShadow(canvas, nearGlow, 0xFFEF4444.toInt(), 0.40f * t)
        }

        canvas.drawPath(silhouette, surfacePaint)
        if (t > 0f) {
            redPaint.alpha = alpha(t)
            canvas.drawPath(silhouette, redPaint)
            drawFill(canvas, t)
            drawShadow(canvas, innerGlow, 0xFFFF3B30.toInt(), 0.20f * t)
        }
        canvas.drawPath(silhouette, sheenPaint)

        val borderColor = ColorUtils.blendARGB(Color.WHITE, 0xFFF46F6F.toInt(), t)
        borderPaint.color = withOpacity(borderColor, 0.17f + 0.43f * t)
        if (shape == PanelShape.FREE) {
            // Full circle outline.
            canvas.drawPath(border, borderPaint)
        } else {
            canvas.drawPath(border, borderPaint)
        }
        drawIcon(canvas, t)
    }

    private fun drawShadow(canvas: Canvas, mask: Bitmap, color: Int, opacity: Float) {
        shadowPaint.color = withOpacity(color, opacity)
        canvas.drawBitmap(mask, 0f, 0f, shadowPaint)
    }

    private fun drawFill(canvas: Canvas, t: Float) {
        val fillWidth = button.width() * (0.15f + 0.85f * t)
        val fromLeft = when (shape) {
            PanelShape.DOCK_LEFT -> true
            PanelShape.DOCK_RIGHT -> false
            // FREE circle: the red light grows from the panel's own center —
            // visually "fills up" regardless of screen side.
            PanelShape.FREE -> true
        }
        val fillLeft = if (fromLeft) button.left else button.right - fillWidth
        fillMatrix.setScale(fillWidth * ELLIPSE_RADIUS, button.height() * ELLIPSE_RADIUS)
        fillMatrix.postTranslate(fillLeft + fillWidth / 2f, button.centerY())
        fillShader.setLocalMatrix(fillMatrix)
        fillPaint.alpha = alpha(t * 0.95f)
        val save = canvas.save()
        canvas.clipPath(silhouette)
        canvas.drawRect(fillLeft, button.top, fillLeft + fillWidth, button.bottom, fillPaint)
        canvas.restoreToCount(save)
    }

    private fun drawIcon(canvas: Canvas, t: Float) {
        // Icon box may not exceed the silhouette's smaller dimension.
        val maxIconDp = when (shape) {
            PanelShape.FREE -> min(button.width(), button.height()) / density
            else -> button.height() / density
        }
        val iconDp = min(baseIconBoxDp * panelScale * iconScale, maxIconDp * 0.8f)
        val scale = (iconDp * density) / 24f * (1f - 0.07f * t)
        // FREE (circle) centers the icon; docked shapes nudge slightly away
        // from the flat edge, like the v3 reference.
        val centerX = when (shape) {
            PanelShape.FREE -> button.centerX()
            PanelShape.DOCK_LEFT -> button.centerX() + dp(3.5f) * panelScale
            PanelShape.DOCK_RIGHT -> button.centerX() - dp(3.5f) * panelScale
        }
        iconPaint.color = ColorUtils.blendARGB(0xFFEEF0F5.toInt(), 0xFFFFF0F0.toInt(), t)
        iconPaint.setShadowLayer(
            1.45f + 2.9f * t, 0f, 0.73f * (1f - t),
            ColorUtils.blendARGB(0x33000000, 0xFFFFA8A8.toInt(), t),
        )
        val save = canvas.save()
        canvas.translate(centerX - 12f * scale, button.centerY() - 12f * scale)
        canvas.scale(scale, scale)
        canvas.drawPath(icon, iconPaint)
        canvas.restoreToCount(save)
    }

    private fun alpha(opacity: Float): Int = (255f * opacity).roundToInt()

    private fun withOpacity(color: Int, opacity: Float): Int =
        (color and 0x00FFFFFF) or (alpha(opacity) shl 24)

    companion object {
        const val MIN_SCALE_PERCENT = 60
        const val MAX_SCALE_PERCENT = 160
        const val DEFAULT_SCALE_PERCENT = 100
        private const val ELLIPSE_RADIUS = 0.7071068f
        internal const val BACKSPACE_PATH =
            "M9.2 4.8h10.1A2.7 2.7 0 0 1 22 7.5v9a2.7 2.7 0 0 1-2.7 2.7H9.2" +
                "a2.7 2.7 0 0 1-2.06-.95L2.4 12.9a1.35 1.35 0 0 1 0-1.8" +
                "l4.74-5.35A2.7 2.7 0 0 1 9.2 4.8Z M12 9l6 6m0-6-6 6"
    }
}

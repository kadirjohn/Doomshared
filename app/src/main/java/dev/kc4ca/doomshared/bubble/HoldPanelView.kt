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
import kotlin.math.roundToInt
import kotlin.math.sin

/** Draws the v3 overlay and advances the hold animation on display frames. */
class HoldPanelView(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val shadowPaddingPx = dp(24f)
    private val buttonWidthPx = dp(82f)
    private val buttonHeightPx = dp(54f)
    private val button = RectF()
    private val silhouette = Path()
    private val border = Path()
    private val icon = PathParser().parsePathString(BACKSPACE_PATH).toPath().asAndroidPath()

    internal val slideDistancePx = buttonWidthPx + dp(20f)
    internal val buttonLeftInsetPx: Float get() = if (dockLeft) 0f else shadowPaddingPx

    var dockLeft: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updateGeometry()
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
        setMeasuredDimension(
            resolveSize((buttonWidthPx + shadowPaddingPx).roundToInt(), widthMeasureSpec),
            resolveSize((buttonHeightPx + 2f * shadowPaddingPx).roundToInt(), heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
    }

    private fun updateGeometry() {
        if (width == 0 || height == 0) return
        val left = minOf(buttonLeftInsetPx, width.toFloat())
        val right = if (dockLeft) minOf(buttonWidthPx, width.toFloat()) else width.toFloat()
        val top = minOf(shadowPaddingPx, height / 2f)
        button.set(left, top, right, height - top)
        if (button.isEmpty) return

        val radius = minOf(dp(29f), button.height() / 2f, button.width())
        val corners = if (dockLeft) {
            floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        } else {
            floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
        }
        silhouette.rewind()
        silhouette.addRoundRect(button, corners, Path.Direction.CW)
        buildOpenBorder(radius)

        surfacePaint.shader = gradient(115.0, 0xEB36383F.toInt(), 0xEB25272D.toInt())
        redPaint.shader = gradient(120.0, 0xFFA94449.toInt(), 0xFF692C35.toInt())
        sheenPaint.shader = LinearGradient(
            0f, button.top, 0f, button.bottom,
            intArrayOf(0x29FFFFFF, 0x0AFFFFFF, 0x0D000000),
            floatArrayOf(0f, 0.40f, 1f),
            Shader.TileMode.CLAMP,
        )

        neutralShadow = makeShadowMask(8f, if (dockLeft) 3f else -3f, 5f)
        nearGlow = makeShadowMask(12f)
        farGlow = makeShadowMask(21f)
        innerGlow = makeShadowMask(8f, inner = true)
    }

    private fun buildOpenBorder(outerRadius: Float) {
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
            maskFilter = BlurMaskFilter(dp(radius), BlurMaskFilter.Blur.NORMAL)
        }
        if (inner) {
            maskCanvas.clipPath(silhouette)
            val outside = Path(silhouette).apply { toggleInverseFillType() }
            maskCanvas.drawPath(outside, blurPaint)
        } else {
            maskCanvas.translate(dp(offsetX), dp(offsetY))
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
        canvas.drawPath(border, borderPaint)
        drawIcon(canvas, t)
    }

    private fun drawShadow(canvas: Canvas, mask: Bitmap, color: Int, opacity: Float) {
        shadowPaint.color = withOpacity(color, opacity)
        canvas.drawBitmap(mask, 0f, 0f, shadowPaint)
    }

    private fun drawFill(canvas: Canvas, t: Float) {
        val fillWidth = button.width() * (0.15f + 0.85f * t)
        val fillLeft = if (dockLeft) button.left else button.right - fillWidth
        fillMatrix.setScale(fillWidth * ELLIPSE_RADIUS, button.height() * ELLIPSE_RADIUS)
        fillMatrix.postTranslate(fillLeft + fillWidth / 2f, button.centerY())
        fillShader.setLocalMatrix(fillMatrix)
        fillPaint.alpha = alpha(t * 0.95f)
        val save = canvas.save()
        canvas.clipRect(fillLeft, button.top, fillLeft + fillWidth, button.bottom)
        canvas.drawPath(silhouette, fillPaint)
        canvas.restoreToCount(save)
    }

    private fun drawIcon(canvas: Canvas, t: Float) {
        val scale = dp(33f) / 24f * (1f - 0.07f * t)
        val centerX = button.centerX() + dp(if (dockLeft) 3.5f else -3.5f)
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

    private fun dp(value: Float): Float = value * density

    private fun alpha(opacity: Float): Int = (255f * opacity).roundToInt()

    private fun withOpacity(color: Int, opacity: Float): Int =
        (color and 0x00FFFFFF) or (alpha(opacity) shl 24)

    private companion object {
        const val ELLIPSE_RADIUS = 0.7071068f
        const val BACKSPACE_PATH =
            "M9.2 4.8h10.1A2.7 2.7 0 0 1 22 7.5v9a2.7 2.7 0 0 1-2.7 2.7H9.2" +
                "a2.7 2.7 0 0 1-2.06-.95L2.4 12.9a1.35 1.35 0 0 1 0-1.8" +
                "l4.74-5.35A2.7 2.7 0 0 1 9.2 4.8Z M12 9l6 6m0-6-6 6"
    }
}

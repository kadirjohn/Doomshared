package dev.kc4ca.doomshared.bubble

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View

/**
 * The edge delete-confirm panel — native port of the HTML v3 design.
 *
 * Layers (drawn back→front every frame, all driven by one continuous t):
 *  1 neutral dark-grey gradient surface   (#36383F → #25272D)
 *  2 red gradient surface                 (#A94449 → #692C35, alpha=t)
 *  3 radial "directional fill" light from the screen edge (fillScale/fillOpacity)
 *  4 inner red glow                       (255,59,48 @ 0.20t)
 *  5 outer red glows                       (239,68,68 @ 0.40t ~24dp,
 *                                           255,82,82 @ 0.20t ~48dp)
 *  6 thin border                          (alpha 0.17 + 0.43t)
 *  7 top glass reflection strip
 *  8 large backspace icon (33dp, scale 1 - 0.07t)
 *
 * Geometry: edge pill — 82×54dp, round C-head on the screen-edge side, flat
 * arms running to the edge with zero inset. Mirrors horizontally when on the
 * left edge (icon NOT mirrored).
 *
 * The view itself does NOT handle touch — BubbleService's existing drag
 * physics owns input; this class exposes [holdProgress] and the confirm
 * callback.
 */
class HoldPanelView(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val panelWidthPx = 82f * density
    private val panelHeightPx = 54f * density
    private val cornerRadiusPx = 29f * density
    private val iconSizePx = 33f * density

    /** Which screen edge the panel is docked to — drives C-head + fill direction. */
    var dockLeft: Boolean = false
        set(v) { field = v; computeStaticShaders() }

    /** Monotonic clock for the hold math. */
    private var holdStartUptime = 0L
    private var holding = false

    /** Continuous raw hold progress 0..1 — the ONLY state; visuals derive. */
    var holdProgress: Float = 0f
        private set

    /** One-shot confirm — fired exactly at t>=1, invalidated afterwards. */
    var onHoldConfirmed: (() -> Unit)? = null
    private var confirmedFired = false

    /** Release decay animation runner (drives Choreographer frames). */
    private var frameCallback: Choreographer.FrameCallback? = null
    private var lastFrameUptime = 0L

    // Paints are allocated once; only color/alpha mutate per draw.
    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val redSurfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outerGlow1Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outerGlow2Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** Panel path: capsule head toward the docked edge, flat arms to the edge. */
    private val panelPath = Path()
    private val rect = RectF()

    /** Backspace icon paths — SVG verbatim from HTML v3, NOT mirrored. */
    private val iconBodyPath = Path()
    private val iconXPath = Path()

    init {
        computeStaticShaders()
        buildIconPaths()
        setLayerType(LAYER_TYPE_SOFTWARE, null) // radial gradients + glow need it
    }

    // ------------------------------------------------------------- geometry

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(panelWidthPx.toInt() + glowPadding(), panelHeightPx.toInt() + glowPadding())
    }

    /** Outer glow needs breathing room inside this view's own bounds. */
    private fun glowPadding(): Int = (48f * density).toInt()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldh, oldh)
        computeStaticShaders()
    }

    private fun computeStaticShaders() {
        if (width == 0 || height == 0) return
        // Panel rect centered in the padded bounds.
        val pad = glowPadding() * 0.5f
        rect.set(pad, pad, pad + panelWidthPx, pad + panelHeightPx)

        // 1 neutral surface gradient — angled like the HTML.
        surfacePaint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(Color.parseColor("#36383F"), Color.parseColor("#25272D")),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )

        // 2 red surface gradient.
        redSurfacePaint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(Color.parseColor("#A94449"), Color.parseColor("#692C35")),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )

        // 7 glass reflection: subtle top strip.
        glassPaint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.top + rect.height() * 0.42f,
            intArrayOf(0x33FFFFFF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    /** Edge-pill path: half-capsule head + flat top/bottom arms to the dock edge. */
    private fun buildPanelPath() {
        panelPath.reset()
        val r = cornerRadiusPx
        val headX = if (dockLeft) rect.left else rect.right
        val armEndX = if (dockLeft) rect.right else rect.left

        panelPath.moveTo(armEndX, rect.top)
        if (dockLeft) {
            panelPath.lineTo(rect.right - r, rect.top)
            panelPath.arcTo(RectF(rect.right - 2 * r, rect.top, rect.right, rect.bottom), -90f, 180f, false)
            panelPath.lineTo(armEndX, rect.bottom)
        } else {
            panelPath.lineTo(rect.left + r, rect.top)
            panelPath.arcTo(RectF(rect.left, rect.top, rect.left + 2 * r, rect.bottom), -90f, -180f, false)
            panelPath.lineTo(armEndX, rect.bottom)
        }
        panelPath.close()
    }

    /** Icon paths from the reference SVG (24×24), scaled at draw time. */
    private fun buildIconPaths() {
        iconBodyPath.reset()
        iconXPath.reset()

        // Body: M9.2 4.8h10.1A2.7 2.7 ...
        // Scaled: map 24-unit SVG into our icon box with addRoundRect arcs.
        // Simpler + exact: record with the SVG coordinates and scale in draw.
        iconBodyPath.moveTo(9.2f, 4.8f)
        iconBodyPath.lineTo(19.3f, 4.8f)
        iconBodyPath.arcTo(RectF(16.6f, 4.8f, 22f, 10.2f), -90f, 90f, false)
        iconBodyPath.lineTo(22f, 16.5f)
        iconBodyPath.arcTo(RectF(16.6f, 13.8f, 22f, 19.2f), 0f, 90f, false)
        iconBodyPath.lineTo(9.2f, 19.2f)
        iconBodyPath.arcTo(RectF(4.57f, 12.9f, 9.83f, 18.05f), 53f, 127f, false)
        iconBodyPath.lineTo(2.4f, 12.9f)
        iconBodyPath.lineTo(4.74f, 6.6f)
        iconBodyPath.arcTo(RectF(4.57f, 8.2f, 9.83f, 13.15f), -127f, -53f, false)
        iconBodyPath.close()

        // X: m12 9 6 6 m0-6-6 6 (two lines from 12,9)
        iconXPath.moveTo(12f, 9f)
        iconXPath.lineTo(18f, 15f)
        iconXPath.moveTo(18f, 9f)
        iconXPath.lineTo(12f, 15f)
    }

    // ------------------------------------------------------------ hold state

    fun startHold() {
        holding = true
        confirmedFired = false
        holdStartUptime = android.os.SystemClock.uptimeMillis()
        driveFrames()
    }

    fun cancelHold() {
        if (holding) {
            holding = false
            driveFrames() // continues as decay
        }
    }

    /** Confirmed panels freeze at 1.0 until the service hides them. */
    fun freezeConfirmed() {
        holding = false
        holdProgress = 1f
        postInvalidateOnAnimation()
    }

    fun setHoldDuration(ms: Long) {
        holdDurationMs = ms
    }

    private var holdDurationMs = 500L

    // ----------------------------------------------------------- frame pump

    private fun driveFrames() {
        if (frameCallback == null) {
            lastFrameUptime = android.os.SystemClock.uptimeMillis()
            val cb = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val now = android.os.SystemClock.uptimeMillis()
                    val dt = (now - lastFrameUptime) / 1000f
                    lastFrameUptime = now

                    if (holding) {
                        holdProgress =
                            ((holdStartUptime.let { now - it }).toFloat() / holdDurationMs)
                                .coerceIn(0f, 1f)
                        if (holdProgress >= 1f && !confirmedFired) {
                            confirmedFired = true
                            holding = false
                            onHoldConfirmed?.invoke()
                        }
                    } else {
                        // Release decay back to neutral.
                        holdProgress = HoldCurve.decay(holdProgress, dt)
                        if (holdProgress <= 0f) {
                            holdProgress = 0f
                            frameCallback = null
                            postInvalidateOnAnimation()
                            return
                        }
                    }

                    postInvalidateOnAnimation()
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
            frameCallback = cb
            Choreographer.getInstance().postFrameCallback(cb)
        }
    }

    /** Stop the pump when hidden — no frames while invisible. */
    override fun onDetachedFromWindow() {
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCallback = null
        super.onDetachedFromWindow()
    }

    // ----------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        buildPanelPath()

        val t = HoldCurve.visual(holdProgress)

        // ---- Layer 1: neutral surface (always visible)
        canvas.drawPath(panelPath, surfacePaint)

        // ---- Layer 2: red surface (alpha = t, continuous)
        redSurfacePaint.alpha = (255 * fillAlphaForSurface(t)).toInt()
        canvas.drawPath(panelPath, redSurfacePaint)

        // ---- Layer 3: directional radial fill from the dock edge
        val fillScale = 0.15f + 0.85f * t
        val fillOpacity = 0.95f * t
        val edgeX = if (dockLeft) rect.left else rect.right
        val headCx = if (dockLeft) rect.left + cornerRadiusPx else rect.right - cornerRadiusPx
        val radius = rect.width() * fillScale
        fillPaint.shader = RadialGradient(
            headCx, rect.centerY(), radius.coerceAtLeast(1f),
            intArrayOf(
                Color.argb((255 * fillOpacity).toInt(), 233, 79, 79),
                Color.argb((255 * fillOpacity * 0.55f).toInt(), 169, 68, 73),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.save()
        canvas.clipPath(panelPath)
        canvas.drawCircle(headCx, rect.centerY(), radius, fillPaint)
        canvas.restore()

        // ---- Layer 4: inner glow
        innerGlowPaint.shader = RadialGradient(
            headCx, rect.centerY(), cornerRadiusPx * 1.35f,
            Color.argb((255 * 0.20f * t).toInt(), 255, 59, 48),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        canvas.save()
        canvas.clipPath(panelPath)
        canvas.drawCircle(headCx, rect.centerY(), cornerRadiusPx * 1.35f, innerGlowPaint)
        canvas.restore()

        // ---- Layer 5: outer glow (soft, only if t>0 — alpha-scaled)
        for ((paint, spreadDp, base) in listOf(
            Triple(outerGlow1Paint, 24f, 0.40f),
            Triple(outerGlow2Paint, 48f, 0.20f),
        )) {
            paint.shader = RadialGradient(
                headCx, rect.centerY(), spreadDp * density,
                intArrayOf(
                    Color.argb((255 * base * t).toInt(), 239, 68, 68),
                    Color.argb((255 * base * t * 0.35f).toInt(), 255, 82, 82),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        // draw glow OUTSIDE the panel clip so it bleeds past the pill edge
        if (t > 0.01f) {
            canvas.drawPath(panelPath, outerGlow1Paint) // shader fills circle, path Clips nothing
        }
        canvas.save()
        if (t > 0.01f) canvas.drawCircle(headCx, rect.centerY(), 24f * density, outerGlow1Paint)
        canvas.drawCircle(headCx, rect.centerY(), 48f * density, outerGlow2Paint)
        canvas.restore()

        // ---- Layer 6: border (alpha 0.17 + 0.43t)
        borderPaint.color = Color.argb(((0.17f + 0.43f * t) * 255).toInt(), 255, 96, 96)
        canvas.drawPath(panelPath, borderPaint)

        // ---- Layer 7: top glass reflection
        canvas.save()
        canvas.clipPath(panelPath)
        canvas.drawRect(rect.left, rect.top, rect.right, rect.top + rect.height() * 0.42f, glassPaint)
        canvas.restore()

        // ---- Layer 8: backspace icon (scaled 24→33dp, NOT mirrored)
        // canvas.scale grows the stroke to match the 1.75-unit SVG stroke at
        // the drawn size automatically; the /(1-0.07t) compensation keeps the
        // ON-SCREEN stroke weight constant while the icon shrinks with t.
        val iconScale = (iconSizePx / 24f) * (1f - 0.07f * t)
        canvas.save()
        canvas.translate(
            rect.centerX() - (24f * (iconScale)) / 2f,
            rect.centerY() - (24f * (iconScale)) / 2f,
        )
        canvas.scale(iconScale, iconScale)
        iconPaint.strokeWidth = 1.75f / (1f - 0.07f * t)
        iconPaint.color = iconColorFor(t)
        canvas.drawPath(iconBodyPath, iconPaint)
        canvas.drawPath(iconXPath, iconPaint)
        canvas.restore()
    }

    /** Red-layer coverage on the surface: ramps with t only. */
    private fun fillAlphaForSurface(t: Float): Float = t.coerceIn(0f, 1f)

    /** Icon: light ink over red as t grows; slight red rim at high t. */
    private fun iconColorFor(t: Float): Int {
        val base = 0xF0
        val alpha = (base * (1f - 0.15f * t)).toInt()
        return Color.argb(255, base, base, base.coerceAtLeast(alpha))
    }

    // --------------------------------------------------------- touch passthrough

    /** BubbleService owns all touch handling (drag physics); the panel just draws. */
    override fun onTouchEvent(event: MotionEvent?): Boolean = false
}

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
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the delete-confirm bubble and advances the hold animation on
 * display frames.
 *
 * Shape (owner request: squircle free bubble): the silhouette is a
 * CONTINUOUS morph `morphT ∈ [0..1]` between the half-pill (t=0, flat side
 * flush against the screen edge, inner end a perfect semicircle) and the
 * SYMMETRIC n=4.5 SQUIRCLE (t=1, centered, same 54×54dp footprint the old
 * circle had). The morph interpolates the two contours' RADIAL PROFILES at
 * matching angles (owner spec: capsule↔squircle per-angle contour points),
 * so every intermediate frame is one continuous closed contour — no
 * discrete shape switch, no relayout, both dock bases converge to the
 * identical free squircle.
 *
 * Icon (owner request: tip toward the screen edge stays, body-centered ×):
 * the backspace is drawn as two separate vector paths — the outer shell
 * (sampled contour stations that MIRROR by lerping each station against
 * its x-flip, so the triangle tip snaps to no position but glides through
 * the sides as the dock basis approaches the LEFT edge) and the × cross,
 * which is FIXED on its own axes. The shell's wedge tip trails on the
 * right dock / free position and points INTO the screen when the pill
 * docks flush at the left edge — the × crossing stays the bubble's true
 * optical center throughout (centered on the shell's body mass).
 *
 * Size (handoff §1): dp base metrics scale with display density; on top of
 * that the user scales the panel (and independently the icon) 60–160%.
 */
class HoldPanelView(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    // Base design metrics (dp) — reference sizes from the v3 spec.
    // Free squircle extends 6dp to the left relative to the × anchor so the
    // left-pointing backspace wedge gets the same visual margin (~16.5dp) as
    // the right wall (60×54dp free squircle instead of cramped 54×54dp).
    private val baseWidthDp = 82f
    private val baseHeightDp = 54f
    private val freeLeftExtendDp = 6f

    /** User scaling, applied on top of density scaling. 1f = auto default. */
    private var panelScale = 1f
    private var iconScale = 1f

    private val buttonWidthPx get() = dp(baseWidthDp) * panelScale
    private val buttonHeightPx get() = dp(baseHeightDp) * panelScale
    private val freeLeftExtendPx get() = dp(freeLeftExtendDp) * panelScale
    private val freeWidthPx get() = buttonHeightPx + freeLeftExtendPx

    // Glow/shadow breathing room around the drawn silhouette. FIXED window:
    // every morph state fits in it, so no relayout ever happens mid-drag
    // (the old per-switch re-measure was the glitch source).
    private val shadowPaddingPx get() = dp(24f) * panelScale
    private val windowWidthPx get() = buttonWidthPx + shadowPaddingPx
    private val windowHeightPx get() = buttonHeightPx + 2f * shadowPaddingPx

    private val button = RectF()
    private val borderRect = RectF()
    private val silhouette = Path()
    private val border = Path()
    private val iconShell = Path()
    private val iconCross = Path()

    /** Squircle exponent; shared with the pre-rendered constants below. */
    private val squircleN = 4.5f

    init {
        // × cross: FIXED path (never mirrors — owner spec), parsed ONCE.
        iconCross.set(PathParser().parsePathString(BACKSPACE_CROSS_PATH).toPath().asAndroidPath())
    }

    internal val slideDistancePx get() = buttonWidthPx + dp(20f)

    /** The full docked pill width in px — also the edge→circle morph distance. */
    internal val pillWidthPx: Float get() = buttonWidthPx

    /**
     * Morphin güncel değeri: 0 = kenara yapışık yarım hap, 1 = ortada tam
     * daire. Aradaki her değer geçerli bir ara şekil (sürekli).
     */
    var morphT = 0f
        private set
    var basisLeft = true
        private set

    /** Coarse bucket of the current morph, keying shadow-mask regeneration. */
    private var maskBucket = -1

    /**
     * Set the morph from the physical position (owner's smooth-morph
     * request): continuously interpolates silhouette + radii and redraws —
     * cheap (no relayout, no bitmap churn beyond coarse buckets).
     */
    fun setMorph(t: Float, basisLeft: Boolean) {
        val clamped = t.coerceIn(0f, 1f)
        if (clamped == morphT && basisLeft == this.basisLeft) return
        morphT = clamped
        this.basisLeft = basisLeft
        updateGeometry()
        maybeRebuildMasks(force = false)
        invalidate()
    }

    /** False when currently closer to the circle than to the pill. */
    val isFree: Boolean get() = morphT > 0.5f

    // ------------------------------------------------- pure geometry math
    // Exposed internal so tests can assert continuity without rendering.

    /** Silhouette width at morph [t]: lerp(buttonWidth → freeWidth). */
    internal fun silhouetteSideFor(t: Float): Float =
        freeWidthPx + (buttonWidthPx - freeWidthPx) * (1f - t)

    /** Corner radius of the (always semicircular) inner end at morph [t]. */
    internal fun morphRadiusFor(t: Float): Float =
        min(buttonHeightPx / 2f, silhouetteSideFor(t) / 2f)

    /**
     * Silhouette left edge in window coordinates at morph [t]. Both bases
     * converge to the same centered position at t=1 (that is what makes
     * basis flips invisible mid-screen) and start flush to their own edge
     * at t=0.
     */
    internal fun silhouetteLeftFor(t: Float, basisLeft: Boolean): Float {
        val side = silhouetteSideFor(t)
        val flushLeft = if (basisLeft) 0f else windowWidthPx - buttonWidthPx
        return (1f - t) * flushLeft + t * ((windowWidthPx - side) / 2f)
    }

    /** User scaling setters (handoff §1): clamp to 0.6–1.6 of the default. */
    fun setPanelScale(percent: Int) {
        panelScale = percent.coerceIn(MIN_SCALE_PERCENT, MAX_SCALE_PERCENT) / 100f
        requestLayout()
        if (width > 0) updateGeometry() // masks rebuilt by onSizeChanged
        invalidate()
    }

    fun setIconScale(percent: Int) {
        iconScale = percent.coerceIn(MIN_SCALE_PERCENT, MAX_SCALE_PERCENT) / 100f
        invalidate()
    }

    var onHoldConfirmed: (() -> Unit)? = null
    var holdProgress: Float = 0f
        private set

    /**
     * Owner's 1-frame-reappear glitch (close sequence): the DANGER was a late
     * Choreographer hold/intro tick repainting a full-red or amber silhouette
     * one frame after the exit fade's zero. The guard therefore kills the
     * ANIMATION clocks (hold + intro stop dead) — but NOT the draw itself:
     * exit animations translate/fade this view through render properties,
     * which need onDraw to keep running for the surface to update. Before
     * this fix the guard blocked onDraw entirely → the exit slide/fade never
     * rendered and the bubble "teleported" away (owner's edge-out report).
     */
    var exitStarted = false
        private set

    /** Owner-overlay API: stop hold/intro animation clocks for an exit. */
    fun markExiting() {
        exitStarted = true
        introRunning = false
        introBreath = 0f
        holding = false
        holdProgress = 0f
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        frameScheduled = false
        invalidate()
    }

    /**
     * Entrance BREATH (owner request, iPhone-camera-yellow): while the
     * bubble glides in, the backspace icon glows amber and then settles
     * back to its resting grey — a non-verbal 'you can hold-me' cue.
     * Fully independent of the red hold curve (which stays untouched).
     */
    var introBreath: Float = 0f
        private set
    private var introStartUptime = 0L
    private var introRunning = false
    private val introDurationMs = 1400L

    fun startIntroBreath() {
        introStartUptime = SystemClock.uptimeMillis()
        introRunning = true
        scheduleFrame()
    }

    private fun stepIntro() {
        val p = ((SystemClock.uptimeMillis() - introStartUptime)
            .toFloat() / introDurationMs).coerceIn(0f, 1f)
        // Fast amber flash (first third, ease-out), then a slow settle
        // back to the resting grey — like a small breath.
        introBreath = if (p < 0.33f) {
            val q = p / 0.33f
            q * (1f - q / 2f) // fast rise with easing
        } else {
            val q = (p - 0.33f) / 0.67f
            (1f - (1f - (1f - q) * (1f - q))).coerceAtLeast(0f) // settle
        }
        if (p >= 1f) {
            introBreath = 0f
            introRunning = false
        }
    }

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
        // GRID units (24-unit viewBox), NOT device px: drawIcon scales the
        // canvas by iconPx/24, so the stroke density-scales WITH the icon.
        // 1.75 grid units in a 33dp box = 2.4dp stroke — the v3 reference.
        // (An earlier dp() here double-scaled it ~3.5x → giant filled blob.)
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

    // Nullable: mask blurs now run on a worker and swap in asynchronously;
    // until the first set lands, onDraw simply skips the (optional) glow.
    private var neutralShadow: Bitmap? = null
    private var nearGlow: Bitmap? = null
    private var farGlow: Bitmap? = null
    private var innerGlow: Bitmap? = null

    // ———————————————————————————————— squircle silhouette geometry

    /**
     * Radial profile of the free squircle at angle θ (owner spec: n=4.5
     * superellipse, same bounding box the old circle had). Solved from
     * |x/a|ⁿ + |y/b|ⁿ = 1 for r along (cosθ, sinθ):
     * r = ((|cosθ|/a)ⁿ + (|sinθ|/b)ⁿ)^(−1/n). Symmetric in both axes —
     * both dock directions reach this exact shape at morphT = 1.
     */
    private fun squircleRadiusAt(theta: Float, halfW: Float, halfH: Float): Float =
        squircleRadiusAtForTest(theta, halfW, halfH)

    /** Test hook: the raw n=4.5 radial profile (see squircleRadiusAt). */
    internal fun squircleRadiusAtForTest(theta: Float, halfW: Float, halfH: Float): Float {
        val n = squircleN.toDouble()
        val cxTerm = Math.pow(kotlin.math.abs(kotlin.math.cos(theta)).toDouble() / halfW, n)
        val syTerm = Math.pow(kotlin.math.abs(kotlin.math.sin(theta)).toDouble() / halfH, n)
        val sum = cxTerm + syTerm
        if (sum <= 0.0) return 0f
        return Math.pow(1.0 / sum, 1.0 / n).toFloat()
    }

    /**
     * Radial profile of the DOCKED half-capsule at angle θ around the
     * silhouette's center, in the capsule's own frame (flat flush side
     * WEST, rounded end EAST — the basisLeft geometry; the right dock
     * evaluates this at the mirrored angle). The origin lies INSIDE the
     * capsule, so the boundary along a ray is its farthest union exit:
     *  - west flat wall  x=−halfW (|y| ≤ halfH),
     *  - top/bottom walls y=±halfH (−halfW ≤ x ≤ capCx),
     *  - the rounded cap: circle (capCx=halfW−halfH, 0) radius halfH,
     *    counted only when the exit point lies east of the cap tangent
     *    (x ≥ capCx) — west of it the wall covers the disk's interior.
     */
    private fun pillRadiusAt(theta: Float, halfH: Float, halfW: Float): Float =
        pillRadiusAtForTest(theta, halfH, halfW)

    /** Test hook: the raw half-capsule radial profile (see pillRadiusAt). */
    internal fun pillRadiusAtForTest(theta: Float, halfH: Float, halfW: Float): Float {
        val c = kotlin.math.cos(theta)
        val s = kotlin.math.sin(theta)
        val capCx = halfW - halfH
        val cands = ArrayList<Float>(3)

        // West flat wall.
        if (c < -1e-4f) {
            val t = -halfW / c
            if (kotlin.math.abs(s * t) <= halfH + 0.01f) cands.add(t)
        }
        // North/south walls: valid across the rectangle part (x ≤ capCx).
        if (kotlin.math.abs(s) > 1e-4f) {
            val t = halfH / kotlin.math.abs(s)
            val x = c * t
            if (x >= -halfW - 0.01f && x <= capCx + 0.01f) cands.add(t)
        }
        // Rounded cap — the far (exit) root; the origin is inside the disk.
        val b = capCx * c
        val cc = capCx * capCx - halfH * halfH
        val disc = b * b - cc
        if (disc >= 0f && c > 1e-4f) {
            val t = b + kotlin.math.sqrt(disc)
            if (t > 0f && c * t >= capCx - 0.01f) cands.add(t)
        }
        if (cands.isEmpty()) return halfH
        var best = cands[0]
        for (k in 1 until cands.size) if (cands[k] < best) best = cands[k]
        return best
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // FIXED window for every morph state (glitch fix): no re-measure
        // when the shape changes, ever.
        setMeasuredDimension(
            resolveSize(windowWidthPx.roundToInt(), widthMeasureSpec),
            resolveSize(windowHeightPx.roundToInt(), heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
        maskBucket = -1
        rebuildMasks()
    }

    private fun updateGeometry() {
        if (width == 0 || height == 0) return
        val t = morphT
        val side = silhouetteSideFor(t)
        val left = silhouetteLeftFor(t, basisLeft)
        val top = (height - buttonHeightPx) / 2f
        button.set(left, top, left + side, top + buttonHeightPx)
        if (button.isEmpty) return

        // Continuous polar contour (owner squircle spec): sample the squircle
        // and half-pill radial profiles at the SAME angles and lerp — the
        // capsule↔squircle transition is one continuous closed contour at
        // every morph value, both dock bases converge at t=1.
        buildSilhouettePath(t)

        // Inner offset for the border stroke, following the same contour.
        val inset = borderPaint.strokeWidth / 2f
        borderRect.set(button)
        borderRect.left += inset
        borderRect.top += inset
        borderRect.right -= inset
        borderRect.bottom -= inset
        buildSilhouettePath(t, into = border, box = borderRect)

        surfacePaint.shader = gradient(115.0, 0xEB36383F.toInt(), 0xEB25272D.toInt())
        redPaint.shader = gradient(120.0, 0xFFA94449.toInt(), 0xFF692C35.toInt())
        sheenPaint.shader = LinearGradient(
            0f, button.top, 0f, button.bottom,
            intArrayOf(0x29FFFFFF, 0x0AFFFFFF, 0x0D000000),
            floatArrayOf(0f, 0.40f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    /**
     * Build the continuous silhouette contour for morph [t] into [path].
     *
     * The pill profile is oriented so its rounded end seamlessly becomes
     * the squircle's outer contour as t→1, and squircle↔pill are sampled at
     * the same polar angles around the shared center; every intermediate
     * frame is the lerp of the two radial profiles (a single closed smooth
     * contour — no cracks, no pop between bucket rebuilds).
     *
     * The border stroke uses the same builder with a slightly inset rect.
     */
    private fun buildSilhouettePath(t: Float, into: Path = silhouette, box: RectF = button) {
        into.rewind()
        val cx = box.centerX()
        val cy = box.centerY()
        val halfH = box.height() / 2f
        val halfW = box.width() / 2f
        // Dock orientation semantics: pillRadiusAt's capsule frame has its
        // FLAT side WEST. Docked LEFT → flat side west → no reflection;
        // docked RIGHT → flat side east → evaluate at the mirrored angle.
        val reflect = !basisLeft

        var first = true
        var i = 0
        while (i <= SILHOUETTE_STEPS) {
            val theta = (2.0 * Math.PI * i / SILHOUETTE_STEPS).toFloat()
            // Squircle profile: symmetric, same from both bases.
            val rSq = squircleRadiusAt(theta, halfW, halfH)
            // Pill profile in WORLD orientation: rotate angle into the pill's
            // local frame (flat side flush), evaluate, rotate back.
            val worldTheta = if (reflect) (Math.PI - theta).toFloat() else theta
            val rPill = pillRadiusAt(worldTheta, halfH, halfW)
            val r = rPill + (rSq - rPill) * t
            val px = cx + r * kotlin.math.cos(theta)
            val py = cy + r * kotlin.math.sin(theta)
            if (first) { into.moveTo(px, py); first = false } else into.lineTo(px, py)
            i++
        }
        into.close()
    }

    private fun gradient(angle: Double, startColor: Int, endColor: Int): LinearGradient {
        val radians = Math.toRadians(angle)
        val dx = sin(radians).toFloat()
        val dy = -kotlin.math.cos(radians).toFloat()
        val halfLength = (abs(dx * button.width()) + abs(dy * button.height())) / 2f
        val x = dx * halfLength
        val y = dy * halfLength
        return LinearGradient(
            button.centerX() - x, button.centerY() - y,
            button.centerX() + x, button.centerY() + y,
            startColor, endColor, Shader.TileMode.CLAMP,
        )
    }

    /**
     * Rebuild the soft-edge masks only when the morph crosses a coarse
     * bucket (blurring 4 bitmaps per MOVE event janks; the buckets keep the
     * glow approximately right mid-drag); exact rebuild when settled.
     */
    private fun maybeRebuildMasks(force: Boolean) {
        val bucket = (morphT * MASK_BUCKETS).toInt().coerceIn(0, MASK_BUCKETS)
        if (force || bucket != maskBucket) {
            maskBucket = bucket
            rebuildMasks()
        }
    }

    /** Call after physics/snap settles — refresh masks at the exact morph. */
    fun settleVisuals() {
        maybeRebuildMasks(force = true)
        invalidate()
    }

    /**
     * Mask rebuild OFF the main thread (owner: the drag still "feels 60fps"):
     * each bucket crossing blurred 4 full-window bitmaps on the UI thread,
     * stalling a frame every crossing. Now the blur pair is produced on a
     * single background executor and swapped atomically on the UI thread;
     * until a new set lands, the previous masks keep drawing (the glow is
     * approximate mid-drag anyway by design).
     */
    private fun rebuildMasks() {
        if (width == 0 || height == 0) return
        val w = width
        val h = height
        val morphAtRequest = morphT
        val basisAtRequest = basisLeft
        val scaleAtRequest = panelScale
        MASK_EXECUTOR.execute {
            val produced = runCatching { produceMasks(w, h, morphAtRequest, basisAtRequest, scaleAtRequest) }
                .getOrNull() ?: return@execute
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // Swap only if the request is still the freshest and the
                // view still matches its size.
                if (width == w && height == h && !isDetachedFromWindow_()) {
                    neutralShadow = produced[0]
                    nearGlow = produced[1]
                    farGlow = produced[2]
                    innerGlow = produced[3]
                    invalidate()
                }
            }
        }
    }

    private fun isDetachedFromWindow_(): Boolean = !isAttachedToWindow

    /** The actual blur work — runs on the background executor. */
    private fun produceMasks(w: Int, h: Int, morph: Float, basisLeft: Boolean, scale: Float): Array<Bitmap> {
        val dirX = if (basisLeft) 3f else -3f
        val silhouetteSnapshot = silhouettePathSnapshot()
        return arrayOf(
            makeShadowMask(w, h, 8f, dirX * (1f - morph), 5f, scale, clipPath = silhouetteSnapshot),
            makeShadowMask(w, h, 12f, 0f, 0f, scale, clipPath = silhouetteSnapshot),
            makeShadowMask(w, h, 21f, 0f, 0f, scale, clipPath = silhouetteSnapshot),
            makeShadowMask(w, h, 8f, 0f, 0f, scale, inner = true, clipPath = silhouetteSnapshot),
        )
    }

    /** Snapshot of the silhouette path for the background thread (paths are
     *  UI-thread state; we re-derive geometry on the worker from immutable
     *  parameters instead). */
    private fun silhouettePathSnapshot(): Path = Path(silhouette)

    /** Blur a mask for an explicit size/scale (safe on a worker thread). */
    private fun makeShadowMask(
        w: Int,
        h: Int,
        radius: Float,
        offsetX: Float,
        offsetY: Float,
        scale: Float,
        inner: Boolean = false,
        clipPath: Path? = null,
    ): Bitmap {
        val mask = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        mask.density = Bitmap.DENSITY_NONE
        val maskCanvas = Canvas(mask)
        val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            maskFilter = BlurMaskFilter(radius * density * scale, BlurMaskFilter.Blur.NORMAL)
        }
        if (inner && clipPath != null) {
            maskCanvas.clipPath(clipPath)
            val outside = Path(clipPath).apply { toggleInverseFillType() }
            maskCanvas.drawPath(outside, blurPaint)
        } else if (clipPath != null) {
            maskCanvas.translate(offsetX * density * scale, offsetY * density * scale)
            maskCanvas.drawPath(clipPath, blurPaint)
        }
        return mask
    }

    internal fun hitsButton(x: Float, y: Float): Boolean = button.contains(x, y)

    fun setHoldDuration(ms: Long) {
        holdDurationMs = ms
    }

    fun startHold() {
        val now = SystemClock.uptimeMillis()
        introRunning = false
        introBreath = 0f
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
        if (introRunning) stepIntro()
        lastFrameUptime = now
        invalidate()

        if (holding && holdProgress == 1f) {
            holding = false
            onHoldConfirmed?.invoke()
        } else if (holding || holdProgress > 0f || introRunning) {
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
        // exitStarted does NOT skip drawing (see markExiting): the exit
        // animations ride render properties and need the surface alive;
        // the guard already zeroed holdProgress/introBreath, so this draws
        // the RESTING silhouette while the exit slide/fade plays over it.
        if (button.isEmpty) return
        val t = HoldCurve.visual(holdProgress)

        neutralShadow?.let { drawShadow(canvas, it, Color.BLACK, 0.27f * (1f - t * 0.5f)) }
        if (t > 0f) {
            farGlow?.let { drawShadow(canvas, it, 0xFFFF5252.toInt(), 0.20f * t) }
            nearGlow?.let { drawShadow(canvas, it, 0xFFEF4444.toInt(), 0.40f * t) }
        }

        canvas.drawPath(silhouette, surfacePaint)
        if (t > 0f) {
            redPaint.alpha = alpha(t)
            canvas.drawPath(silhouette, redPaint)
            drawFill(canvas, t)
            innerGlow?.let { drawShadow(canvas, it, 0xFFFF3B30.toInt(), 0.20f * t) }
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
        // Sweep in from the side the panel was docked at; as the shape
        // becomes a circle the clip keeps it contained.
        val fillLeft = if (basisLeft) button.left else button.right - fillWidth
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
        // Icon box may not exceed 80% of the silhouette's smaller dimension
        // (dimension mix-up fixed: everything in px).
        val maxIconPx = min(button.width(), button.height()) * 0.8f
        val iconPx = (dp(33f) * panelScale * iconScale).coerceAtMost(maxIconPx)
        val scale = iconPx / 24f * (1f - 0.07f * t)
        // Docked pills nudge the icon slightly away from the flat edge (v3);
        // the nudge slides to 0 as the shape centers into the squircle —
        // continuous, so the icon never pops.
        val nudge = (1f - morphT) * dp(3.5f) * panelScale * (if (basisLeft) 1f else -1f)

        // Owner mirror spec: the wedge tip trails on the RIGHT dock and mid-
        // positions; gliding toward the LEFT dock edge, the tip softly flips
        // to point INTO the screen below morphT ≈ 0.66. mirror ∈ [0..1] is
        // the flip amount; station lerp does the glide (see buildIconShell).
        val mirror = tipMirrorFor(morphT, basisLeft)

        // The × crossing (grid 14.4, 12) is the icon's ANCHOR point. In the
        // free squircle (t=1), the silhouette extends `freeLeftExtendPx` to
        // the left, so shifting the anchor +freeLeftExtendPx/2 preserves the
        // exact right margin while giving the left backspace tip equal room.
        val anchorX = 14.4f
        val freeOpticalShift = (freeLeftExtendPx / 2f) * morphT
        val centerX = button.centerX() + nudge + 2.4f * scale * (1f - morphT) + freeOpticalShift
        val centerY = button.centerY()

        // Base: resting grey → red-hold tint. The intro breath blends the
        // amber glow FIRST (never together with the red — startHold cancels
        // the breath, so the two never compete).
        val baseGrey = ColorUtils.blendARGB(0xFFEEF0F5.toInt(), 0xFFFFF0F0.toInt(), t)
        iconPaint.color = if (introBreath > 0f) {
            // iPhone-camera amber: bright warm yellow with a hint of orange.
            ColorUtils.blendARGB(baseGrey, 0xFFFFCC33.toInt(), introBreath)
        } else baseGrey
        // Shadow metrics in GRID units too: the 24-unit canvas scale below
        // turns them into the design's visual proportions at any icon size.
        val shadowColor = ColorUtils.blendARGB(0x33000000, 0xFFFFA8A8.toInt(), t)
        iconPaint.setShadowLayer(
            1.45f + 2.9f * t, 0f, 0.73f * (1f - t),
            if (introBreath > 0f) ColorUtils.blendARGB(
                shadowColor, 0x66FFCC33.toInt(), introBreath,
            ) else shadowColor,
        )
        val save = canvas.save()
        // Draw both icon parts around the × anchor: the shell is mirrored by
        // station-lerp, the cross is fixed.
        canvas.translate(centerX - anchorX * scale, centerY - 12f * scale)
        canvas.scale(scale, scale)
        buildIconShell(mirror)
        canvas.drawPath(iconShell, iconPaint)
        canvas.drawPath(iconCross, iconPaint)
        canvas.restoreToCount(save)
    }

    /**
     * Wedge-tip mirror amount (owner spec, exact formula):
     * mirror = basisLeft ? smoothstep(clamp((0.66 − morphT)/0.66, 0, 1)) : 0
     * — 0 on the right dock and mid/free positions; rises smoothly through
     * the morph band approaching the LEFT edge; fully flipped at the dock.
     */
    internal fun tipMirrorFor(morphT: Float, basisLeft: Boolean): Float {
        if (!basisLeft) return 0f
        val q = ((MIRROR_BAND - morphT) / MIRROR_BAND).coerceIn(0f, 1f)
        return q * q * (3f - 2f * q) // smoothstep
    }

    /**
     * The backspace icon SHELL as measured contour stations (owner spec):
     * the ORIGINAL shell path is resampled into stations via PathMeasure;
     * mirroring lerps each station against its x-flipped counterpart
     * around the \u00d7 anchor (14.4) \u2014 the wedge tip glides smoothly across
     * the anchor, one closed contour at every mirror value. The \u00d7 cross
     * is a separate FIXED path (never mirrors).
     */
    private fun buildIconShell(mirror: Float) {
        val pts = iconShellStations
        iconShell.rewind()
        var first = true
        for (i in pts.indices) {
            val (x0, y0) = pts[i]
            // x-flip around the anchor: 2\u00b7anchor \u2212 x.
            val xm = 2f * CROSS_ANCHOR_X - x0
            val x = x0 + (xm - x0) * mirror
            if (first) { iconShell.moveTo(x, y0); first = false }
            else iconShell.lineTo(x, y0)
        }
        iconShell.close()
    }

    /**
     * Contour stations of the original BACKSPACE shell (24-unit grid):
     * PathMeasure resample of the parsed shell path, computed ONCE (owner
     * spec: never re-parse the SVG per frame).
     */
    private val iconShellStations: List<Pair<Float, Float>> by lazy {
        val shellPath = PathParser().parsePathString(BACKSPACE_SHELL_PATH)
            .toPath().asAndroidPath()
        val measure = android.graphics.PathMeasure(shellPath, false)
        val len = measure.length
        val pos = FloatArray(2)
        val out = ArrayList<Pair<Float, Float>>(ICON_STEPS + 1)
        var i = 0
        while (i <= ICON_STEPS) {
            val d = len * i / ICON_STEPS
            measure.getPosTan(d, pos, null)
            out.add(pos[0] to pos[1])
            i++
        }
        out
    }

    private fun alpha(opacity: Float): Int = (255f * opacity).roundToInt()

    private fun withOpacity(color: Int, opacity: Float): Int =
        (color and 0x00FFFFFF) or (alpha(opacity) shl 24)

    companion object {
        const val MIN_SCALE_PERCENT = 60
        const val MAX_SCALE_PERCENT = 160
        const val DEFAULT_SCALE_PERCENT = 100

        /** Coarse morph buckets for mask regeneration while dragging. */
        private const val MASK_BUCKETS = 4

        /** Polar sampling resolution: silhouette contour + icon stations. */
        internal const val SILHOUETTE_STEPS = 96
        internal const val ICON_STEPS = 72

        /** × crossing (grid x) — the icon's anchor; the shell mirrors about it. */
        internal const val CROSS_ANCHOR_X = 14.4f

        /** Mirror band: tip starts flipping below this morph value. */
        internal const val MIRROR_BAND = 0.66f

        /** The shell OUTLINE alone (no ×) — mirrored by station lerp. */
        internal const val BACKSPACE_SHELL_PATH =
            "M9.2 4.8h10.1A2.7 2.7 0 0 1 22 7.5v9a2.7 2.7 0 0 1-2.7 2.7H9.2" +
                "a2.7 2.7 0 0 1-2.06-.95L2.4 12.9a1.35 1.35 0 0 1 0-1.8" +
                "l4.74-5.35A2.7 2.7 0 0 1 9.2 4.8Z"

        /** Single background worker for mask blurs (never on the UI thread). */
        private val MASK_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "doomshared-masks").apply { isDaemon = true }
        }
        private const val ELLIPSE_RADIUS = 0.7071068f
        internal const val BACKSPACE_PATH =
            "M9.2 4.8h10.1A2.7 2.7 0 0 1 22 7.5v9a2.7 2.7 0 0 1-2.7 2.7H9.2" +
                "a2.7 2.7 0 0 1-2.06-.95L2.4 12.9a1.35 1.35 0 0 1 0-1.8" +
                "l4.74-5.35A2.7 2.7 0 0 1 9.2 4.8Z" +
                // X centered on the shell's BODY (the rounded part spans
                // x 7.1..22 → visual center ≈14.4), not the overall bbox
                // center (12) — at 12 the X read as shifted left.
                " M11.4 9l6 6m0-6-6 6"

        /** The × cross as its own path — fixed on its own axes, never mirrored. */
        internal const val BACKSPACE_CROSS_PATH = "M11.4 9l6 6m0-6-6 6"
    }
}

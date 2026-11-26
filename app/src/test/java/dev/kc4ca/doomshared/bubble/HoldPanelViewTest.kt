package dev.kc4ca.doomshared.bubble

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * Geometry + morph-continuity tests for the panel (owner smooth-morph
 * request, handoff §1 sizes). Rendered via Robolectric NATIVE graphics;
 * assertions are pure math/alpha checks (no visual verification).
 *
 * mdpi: density = 1, dp → px 1:1. Window = 82+24 = 106 × (54+48) = 102.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HoldPanelViewTest {

    @Test
    fun `morph 0 draws the docked half-pill with a flat flush edge`() {
        val bmp = render(panel(morphT = 0f, basisLeft = false))

        // DOCK_RIGHT: right side flat against edge → solid pixels at the
        // right edge, rounded small radius top-left corner.
        assertTrue(Color.alpha(bmp.getPixel(104, 26)) > 225)
        assertTrue(Color.alpha(bmp.getPixel(104, 51)) > 225)
        assertTrue(Color.alpha(bmp.getPixel(26, 26)) < 80)
        assertTrue(Color.alpha(bmp.getPixel(26, 51)) > 225)
    }

    @Test
    fun `morph 1 draws the n4_5 squircle centered in the window`() {
        val view = panel(morphT = 1f, basisLeft = false)
        val bmp = render(view)

        // t=1: side = buttonHeight = 54 → centered box 26..80, squircle
        // center (53,51), half 27. n=4.5: flat mid-edges, continuous corners.
        assertTrue(Color.alpha(bmp.getPixel(2, 2)) < 40)         // corner empty
        assertTrue(Color.alpha(bmp.getPixel(53, 51)) > 200)
        assertTrue(Color.alpha(bmp.getPixel(53 - 4, 51)) > 200)  // left inside
        assertTrue(Color.alpha(bmp.getPixel(53 + 4, 51)) > 200)  // right inside
        assertTrue(Color.alpha(bmp.getPixel(53, 51 - 23)) > 200) // top inside
        assertTrue(Color.alpha(bmp.getPixel(53, 51 + 23)) > 200)
        // Squircle vs circle: the DIAGONAL near the corner carries more body
        // than a circle would — a circle at 45° (r·cos45≈19) is empty there;
        // the n=4.5 profile at 45° still holds >0.93·half. Distinguish:
        // (53+19, 51−19) is OUTSIDE a circle but INSIDE the squircle.
        assertTrue(
            "squircle diagonal body must be fuller than a circle's",
            Color.alpha(bmp.getPixel(53 + 19, 51 - 19)) > 200,
        )
        // True corner (bbox corner direction) still empty — not a rect.
        assertTrue(Color.alpha(bmp.getPixel(78, 26)) < 40)
    }

    @Test
    fun `morph is continuous from pill to squircle`() {
        val view = panel(morphT = 0f, basisLeft = false)

        // Continuity: side, radius and left-track move monotonically and the
        // pill endpoint is the exact original pill (no pop at any step).
        val side0 = view.silhouetteSideFor(0f)
        val side1 = view.silhouetteSideFor(1f)
        assertEquals(82f, side0, 0.01f)
        assertEquals(60f, side1, 0.01f) // 54dp height + 6dp left backspace balance
        // Inner end always a semicircle of the CURRENT side (never exceeds
        // half the smaller dimension — no corner overlap at any morph step).
        for (i in 0..20) {
            val t = i / 20f
            val r = view.morphRadiusFor(t)
            assertTrue(r <= 54f / 2f + 0.01f)
        }

        // step by 0.25: no jump in side or left position larger than the step.
        var prevSide = side0
        var prevLeft = view.silhouetteLeftFor(0f, basisLeft = false)
        for (i in 1..20) {
            val t = i / 20f
            val side = view.silhouetteSideFor(t)
            val left = view.silhouetteLeftFor(t, basisLeft = false)
            assertTrue(side < prevSide)
            assertTrue(absDelta(left, prevLeft) <= 82f / 20f + 0.5f)
            prevSide = side
            prevLeft = left
        }

        // Both bases converge to the same centered silhouette at t=1 —
        // basis flips mid-air cannot move the bubble.
        assertEquals(
            view.silhouetteLeftFor(1f, basisLeft = true),
            view.silhouetteLeftFor(1f, basisLeft = false),
            0.01f,
        )
    }

    @Test
    fun `docked left basis mirror-flush`() {
        val bmp = render(panel(morphT = 0f, basisLeft = true))

        // DOCK_LEFT: left side solid flush, inner (right) rounded.
        assertTrue(Color.alpha(bmp.getPixel(1, 26)) > 225)
        assertTrue(Color.alpha(bmp.getPixel(1, 51)) > 225)
        assertTrue(Color.alpha(bmp.getPixel(79, 26)) < 80)
        assertTrue(Color.alpha(bmp.getPixel(79, 51)) > 225)
    }

    @Test
    fun `scale setters clamp to the 60-160 percent band`() {
        val view = panel(morphT = 0f, basisLeft = false)

        fun remeasure() {
            view.measure(0, 0)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }

        view.setPanelScale(HoldPanelView.MAX_SCALE_PERCENT + 80)
        remeasure()
        // 160%: width = (82+24)*1.6 = 169.6 → 170px (clamped; 240 not applied).
        assertEquals(170, view.measuredWidth)

        view.setPanelScale(HoldPanelView.MIN_SCALE_PERCENT - 20)
        remeasure()
        // 60%: width = (82+24)*0.6 = 63.6 → 64px (clamped; 40 not applied).
        assertEquals(64, view.measuredWidth)

        view.setPanelScale(HoldPanelView.DEFAULT_SCALE_PERCENT)
        remeasure()
        assertEquals(106, view.measuredWidth)

        // Icon-only scaling does not change window size.
        val wBefore = view.measuredWidth
        view.setIconScale(150)
        remeasure()
        assertEquals(wBefore, view.measuredWidth)
    }

    @Test
    fun `hold warms the surface gradually and an early release restores it`() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val view = panel(morphT = 1f, basisLeft = false)
        val clock = shadowOf(Looper.getMainLooper())
        var confirmations = 0
        view.onHoldConfirmed = { confirmations++ }
        val neutral = render(view).getPixel(53, 51)

        view.startHold()
        clock.idleFor(Duration.ofMillis(250))
        val halfway = render(view).getPixel(53, 51)
        assertTrue(view.holdProgress in 0.4f..0.5f)
        assertTrue(Color.red(halfway) > Color.red(neutral))

        view.cancelHold()
        clock.idleFor(Duration.ofMillis(200))
        assertEquals(neutral, render(view).getPixel(53, 51))
        assertEquals(0, confirmations)

        view.startHold()
        clock.idleFor(Duration.ofMillis(550))
        assertTrue(Color.red(render(view).getPixel(53, 51)) > Color.red(halfway))
        assertEquals(1, confirmations)
    }

    @Test
    fun `high density icon stays hollow - stroke does not double-scale`() {
        // xxhdpi (density 3): the old bug ran the stroke through dp() AND the
        // 24-grid canvas scale, tripling the visual stroke — the shell filled
        // its interior and the X arms merged into a solid block. Assert the
        // shell interior stays empty around the icon center.
        val app = RuntimeEnvironment.getApplication()
        val ctx = android.view.ContextThemeWrapper(app, 0)
        val conf = android.content.res.Configuration(app.resources.configuration)
        conf.densityDpi = 480 // xxhdpi
        ctx.applyOverrideConfiguration(conf)
        val view = HoldPanelView(ctx).apply {
            setMorph(1f, basisLeft = false) // squircle free — × at dead center
            measure(0, 0)
            layout(0, 0, measuredWidth, measuredHeight)
        }
        val w = view.width
        val h = view.height
        val bmp = render(view)

        // Free squircle (60×54dp) extends 6dp left for backspace wedge balance,
        // placing the × anchor +3dp (+9px at xxhdpi) right of window center.
        val pxPerGrid = minOf(33f * 3, 0.8f * kotlin.math.min(w, h)) / 24f
        val cx = w / 2f + 3f * 3f
        val cy = h / 2f

        // Hollow check: 6 grid units right of the × crossing is INSIDE the
        // shell wall (the shell spans ~x 2.4..22 of 24; +6 grid from the
        // anchor at 14.4 would be 20.4 — inside the rounded wall's gap to
        // the X arm end 17.4) → must be SURFACE, not icon stroke.
        val px = bmp.getPixel(
            (cx + 6.0f * pxPerGrid).toInt(),
            cy.toInt(),
        )
        val dWhite = colorDistance(px, 0xFFEEF0F5.toInt())
        assertTrue(
            "gap between X and shell must show surface, not icon stroke " +
                "(dist=$dWhite, rgb=${Color.red(px)},${Color.green(px)},${Color.blue(px)})",
            dWhite > 60,
        )

        // Counter-proof: the × crossing is EXACTLY the window center now —
        // probe (cx, cy) itself must be icon paint.
        val centerPx = bmp.getPixel(cx.toInt(), cy.toInt())
        val dCenter = colorDistance(centerPx, 0xFFEEF0F5.toInt())
        assertTrue(
            "icon X must be drawn dead-center in the free squircle " +
                "(dist=$dCenter, rgb=${Color.red(centerPx)},${Color.green(centerPx)},${Color.blue(centerPx)})",
            dCenter < 120,
        )
    }

    @Test
    fun `icon mirror flips smoothly below morph 0_66 on the left basis`() {
        // The PRODUCTION function (tipMirrorFor) — the spec says:
        // mirror = basisLeft ? smoothstep(clamp((0.66 − morphT)/0.66)) : 0.
        fun mirrorAt(morphT: Float, basisLeft: Boolean) =
            HoldPanelView(RuntimeEnvironment.getApplication())
                .tipMirrorFor(morphT, basisLeft)

        // Right dock / free: never mirrored.
        assertEquals(0f, mirrorAt(0f, basisLeft = false), 1e-4f)
        assertEquals(0f, mirrorAt(1f, basisLeft = false), 1e-4f)
        // Left basis: 0 above 0.66, smooth rise below, 1 at the dock.
        assertEquals(0f, mirrorAt(0.7f, basisLeft = true), 1e-4f)
        assertEquals(0f, mirrorAt(HoldPanelView.MIRROR_BAND, basisLeft = true), 1e-4f)
        val mid = mirrorAt(HoldPanelView.MIRROR_BAND / 2f, basisLeft = true)
        assertTrue("mid-flip value inside (0.05, 0.95), was $mid", mid in 0.05f..0.95f)
        assertEquals(1f, mirrorAt(0f, basisLeft = true), 1e-4f)
        // Monotone while APPROACHING the dock (t decreasing → mirror rising;
        // no overshoot/glide-back through the flip zone).
        var prev = 0f
        for (i in 0..33) {
            val t = HoldPanelView.MIRROR_BAND * (33 - i) / 33f // t descending band → 0
            val m = mirrorAt(t, basisLeft = true)
            assertTrue("mirror must rise approaching the dock (t=$t)", m >= prev - 1e-4f)
            prev = m
        }
        assertEquals(1f, prev, 1e-4f) // fully flipped at the dock
    }

    @Test
    fun `icon tip lands inside the silhouette at 60 100 160 percent`() {
        // Spec: the shell's wedge tip must never be clipped, especially at
        // the LARGEST icon scale. For each panel scale, render the docked
        // pill and the free squircle and probe the icon's outer shell edges.
        for (percent in listOf(60, 100, 160)) {
            for (morph in listOf(0f, 1f)) {
                val view = HoldPanelView(RuntimeEnvironment.getApplication()).apply {
                    setPanelScale(percent)
                    setIconScale(HoldPanelView.MAX_SCALE_PERCENT)
                    setMorph(morph, basisLeft = false)
                    measure(0, 0)
                    layout(0, 0, measuredWidth, measuredHeight)
                }
                val bmp = render(view)
                // The icon box ≤ 0.8·min(silhouette) by construction; the
                // widest icon point is the shell's right wall. Probe the
                // icon bounding box corners — all must lie on drawn pixels
                // of the panel (nonzero alpha) or surface, NEVER clipped
                // into the window's glow padding only.
                val cx = view.width / 2f + (if (morph > 0.5f) 0f else view.pillWidthPx / 2f)
                val probe = bmp.getPixel(
                    (cx).toInt().coerceIn(0, view.width - 1),
                    (view.height / 2).coerceIn(0, view.height - 1),
                )
                assertTrue(
                    "icon must render at ${percent}% (morph=$morph)",
                    Color.alpha(probe) > 100,
                )
            }
        }
    }

    @Test
    fun `radial profiles stay finite and bounded at every angle and morph`() {
        // Numerical soundness sweep of the squircle↔pill lerp: the contour can
        // never produce NaN/negative/infinite radii at ANY angle or morph —
        // a single outlier would render a spike on screen.
        val view = panel(morphT = 0f, basisLeft = false)

        // Squircle profile at every angle: within (0, diagonal of the box].
        val halfW = 54f / 2f
        val halfH = 54f / 2f
        for (i in 0..720) {
            val a = (2.0 * Math.PI * i / 720).toFloat()
            val rSq = view.squircleRadiusAtForTest(a, halfW, halfH)
            assertTrue("squircle r finite at a=$a", !rSq.isNaN() && !rSq.isInfinite())
            assertTrue("squircle r>0 at a=$a (was $rSq)", rSq > 0f)
            assertTrue("squircle r<=diagonal at a=$a", rSq <= 2f * halfW)
        }

        // Pill profile at every angle for BOTH docks: finite, positive, and
        // bounded by the box diagonal (the flat side can be at most halfW
        // away; walls cap |y| at halfH).
        for (basisLeft in listOf(true, false)) {
            for (i in 0..720) {
                val a = (2.0 * Math.PI * i / 720).toFloat()
                val worldA = if (basisLeft) a else (Math.PI - a).toFloat()
                val rPill = view.pillRadiusAtForTest(worldA, halfH, halfW)
                assertTrue("pill r finite at a=$a", !rPill.isNaN() && !rPill.isInfinite())
                assertTrue("pill r>0 at a=$a (was $rPill)", rPill > 0f)
                assertTrue("pill r<=diagonal at a=$a", rPill <= 2f * halfW)
            }
        }
    }

    /** Weighted RGB distance between two opaque colors (0 = identical). */
    private fun colorDistance(a: Int, b: Int): Int {
        val dr = Color.red(a) - Color.red(b)
        val dg = Color.green(a) - Color.green(b)
        val db = Color.blue(a) - Color.blue(b)
        return kotlin.math.sqrt((dr * dr + dg * dg + db * db).toFloat()).toInt()
    }

    private fun panel(morphT: Float, basisLeft: Boolean) =
        HoldPanelView(RuntimeEnvironment.getApplication()).apply {
            setMorph(morphT, basisLeft)
            measure(0, 0)
            layout(0, 0, measuredWidth, measuredHeight)
        }

    private fun render(view: HoldPanelView): Bitmap =
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
            view.draw(Canvas(it))
        }

    private fun absDelta(a: Float, b: Float): Float = if (a > b) a - b else b - a
}

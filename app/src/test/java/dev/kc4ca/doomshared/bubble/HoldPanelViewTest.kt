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
    fun `morph 1 draws the full circle centered in the window`() {
        val view = panel(morphT = 1f, basisLeft = false)
        val bmp = render(view)

        // t=1: side = buttonHeight = 54 → centered square 26..80; circle
        // center (53,51) r27.
        assertTrue(Color.alpha(bmp.getPixel(2, 2)) < 40)         // corner empty
        assertTrue(Color.alpha(bmp.getPixel(53, 51)) > 200)
        assertTrue(Color.alpha(bmp.getPixel(53 - 4, 51)) > 200)  // left inside
        assertTrue(Color.alpha(bmp.getPixel(53 + 4, 51)) > 200)  // right inside
        assertTrue(Color.alpha(bmp.getPixel(53, 51 - 23)) > 200) // top inside
        assertTrue(Color.alpha(bmp.getPixel(53, 51 + 23)) > 200)
        // Diagonal beyond the circle: empty where a pill would be solid.
        assertTrue(Color.alpha(bmp.getPixel(80, 26)) < 80)
    }

    @Test
    fun `morph is continuous from pill to circle`() {
        val view = panel(morphT = 0f, basisLeft = false)

        // Continuity: side, radius and left-track move monotonically and the
        // pill endpooint is the exact original pill (no pop at any step).
        val side0 = view.silhouetteSideFor(0f)
        val side1 = view.silhouetteSideFor(1f)
        assertEquals(82f, side0, 0.01f)
        assertEquals(54f, side1, 0.01f)
        // Inner end always a semicircle of the CURRENT side (never exceeds
        // half the smaller dimension — no corner overlap at any morph step).
        for (i in 0..20) {
            val t = i / 20f
            val r = view.morphRadiusFor(t)
            assertTrue(r <= kotlin.math.min(side0, side1) / 2f + 0.01f)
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
            setMorph(1f, basisLeft = false) // circle, icon dead-center
            measure(0, 0)
            layout(0, 0, measuredWidth, measuredHeight)
        }
        val w = view.width
        val h = view.height
        val bmp = render(view)

        // Hollow check: the X now sits at the shell-BODY center (grid
        // x≈14.4, the rounded part spans 7.1..22 — overall bbox center 12
        // read as visibly left-shifted). Probe (gx=6, gy=0): 2.4 grid right
        // of the X crossing, inside the shell wall — must be SURFACE.
        val pxPerGrid = minOf(33f * 3, 0.8f * kotlin.math.min(w, h)) / 24f
        val cx = w / 2f
        val cy = h / 2f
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

        // Counter-proof: the X crossing (shell-body center, +2.4 grid) IS
        // icon paint — the icon is drawn and centered where it should be.
        val centerPx = bmp.getPixel((cx + 2.4f * pxPerGrid).toInt(), cy.toInt())
        val dCenter = colorDistance(centerPx, 0xFFEEF0F5.toInt())
        assertTrue("icon X must be drawn at its crossing", dCenter < 120)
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

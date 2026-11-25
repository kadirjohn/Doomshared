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
 * Geometry + hold-curve tests for the three-shape panel (handoff §3, §1).
 * Rendered via Robolectric NATIVE graphics; assertions are pure math/alpha
 * checks (no visual verification).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HoldPanelViewTest {

    // mdpi: density = 1, so dp metrics map 1:1 to px.
    private val density get() = 1f

    @Test
    fun `free shape draws a full circle centered in a square window`() {
        val view = panel(shape = PanelShape.FREE)

        // Window square: circle (54dp) + 2x24dp glow padding.
        assertEquals(102, view.width)
        assertEquals(102, view.height)

        val bmp = render(view)
        // Window corners: far outside the glow reach, fully transparent.
        assertTrue(Color.alpha(bmp.getPixel(2, 2)) < 40)
        // Interior of the silhouette, 4dp inside the circle edge on all four
        // axes (center 51,51, radius 27): round, not a pill.
        assertTrue(Color.alpha(bmp.getPixel(51, 51)) > 200)
        assertTrue(Color.alpha(bmp.getPixel(51, 29)) > 200)   // top
        assertTrue(Color.alpha(bmp.getPixel(51, 73)) > 200)   // bottom
        assertTrue(Color.alpha(bmp.getPixel(29, 51)) > 200)   // left
        assertTrue(Color.alpha(bmp.getPixel(73, 51)) > 200)   // right
        // Diagonal beyond the circle: empty where an 82dp pill would be solid.
        assertTrue(Color.alpha(bmp.getPixel(78, 26)) < 80)
    }

    @Test
    fun `docked shapes keep straight flush edges and rounded inner ends`() {
        val right = render(panel(shape = PanelShape.DOCK_RIGHT))
        val left = render(panel(shape = PanelShape.DOCK_LEFT))

        // Docked window: pill (82dp) + single 24dp glow slit on the inner side.
        assertEquals(106, right.width)
        assertEquals(102, right.height)

        // DOCK_RIGHT: right side flat against edge → solid pixels at the
        // right edge; top-left corner rounded.   Circle center (51,51) r27.
        assertTrue(Color.alpha(right.getPixel(104, 26)) > 225)
        assertTrue(Color.alpha(right.getPixel(104, 51)) > 225)
        assertTrue(Color.alpha(right.getPixel(26, 26)) < 80)
        assertTrue(Color.alpha(right.getPixel(26, 51)) > 225)

        // DOCK_LEFT mirrors: left side solid flush, inner (right) end a
        // semicircle centered (55,51) r27.
        assertTrue(Color.alpha(left.getPixel(1, 26)) > 225)
        assertTrue(Color.alpha(left.getPixel(1, 51)) > 225)
        assertTrue(Color.alpha(left.getPixel(79, 26)) < 80)
        assertTrue(Color.alpha(left.getPixel(79, 51)) > 225)
    }

    @Test
    fun `setShapeForPosition maps physical position to shape`() {
        val view = panel(shape = PanelShape.DOCK_RIGHT)
        view.setShapeForPosition(free = true, dockLeft = false)
        assertEquals(PanelShape.FREE, view.shape)
        view.setShapeForPosition(free = false, dockLeft = true)
        assertEquals(PanelShape.DOCK_LEFT, view.shape)
        view.setShapeForPosition(free = false, dockLeft = false)
        assertEquals(PanelShape.DOCK_RIGHT, view.shape)
        assertTrue(view.isFree == (view.shape == PanelShape.FREE))
    }

    @Test
    fun `free-to-dock switch keeps the silhouette center stable`() {
        val view = panel(shape = PanelShape.FREE)
        val centerBefore = view.silhouetteCenterXFor(PanelShape.FREE)
        val delta = view.silhouetteCenterDelta(PanelShape.DOCK_LEFT)
        // FREE circle center = window/2 = 51px; DOCK_LEFT local center = 41px
        // (buttonWidthPx/2 in the narrow no-left-inset window); the window
        // top-left must move by −(41−51) = +10px so the screen center holds.
        assertEquals(51f, centerBefore, 0.5f)
        assertEquals(-10f, delta, 0.5f)

        view.setShapeForPosition(free = false, dockLeft = true)
        view.measure(
            android.view.View.MeasureSpec.UNSPECIFIED,
            android.view.View.MeasureSpec.UNSPECIFIED,
        )
        assertEquals(41f, view.silhouetteCenterXFor(PanelShape.DOCK_LEFT), 0.5f)
    }

    @Test
    fun `scale setters clamp to the 60-160 percent band`() {
        val view = panel(shape = PanelShape.DOCK_RIGHT)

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
        // 60% panel: width = (82+24)*0.6 = 63.6 → 64px (clamped; 40 not applied).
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
        val view = panel(shape = PanelShape.FREE)
        val clock = shadowOf(Looper.getMainLooper())
        var confirmations = 0
        view.onHoldConfirmed = { confirmations++ }
        val neutral = render(view).getPixel(51, 51)

        view.startHold()
        clock.idleFor(Duration.ofMillis(250))
        val halfway = render(view).getPixel(51, 51)
        assertTrue(view.holdProgress in 0.4f..0.5f)
        assertTrue(Color.red(halfway) > Color.red(neutral))

        view.cancelHold()
        clock.idleFor(Duration.ofMillis(200))
        assertEquals(neutral, render(view).getPixel(51, 51))
        assertEquals(0, confirmations)

        view.startHold()
        clock.idleFor(Duration.ofMillis(550))
        assertTrue(Color.red(render(view).getPixel(51, 51)) > Color.red(halfway))
        assertEquals(1, confirmations)
    }

    private fun panel(shape: PanelShape) =
        HoldPanelView(RuntimeEnvironment.getApplication()).apply {
            setShapeForPosition(
                free = shape == PanelShape.FREE,
                dockLeft = shape == PanelShape.DOCK_LEFT,
            )
            measure(0, 0)
            layout(0, 0, measuredWidth, measuredHeight)
        }

    private fun render(view: HoldPanelView): Bitmap =
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
            view.draw(Canvas(it))
        }
}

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HoldPanelViewTest {

    @Test
    fun `both docks have solid straight edges and convex opposite corners`() {
        val right = render(panel(dockLeft = false))
        val left = render(panel(dockLeft = true))

        assertEquals(106, right.width)
        assertEquals(102, right.height)
        assertTrue(Color.alpha(right.getPixel(104, 26)) > 225)
        assertTrue(Color.alpha(left.getPixel(1, 26)) > 225)
        assertTrue(Color.alpha(right.getPixel(26, 26)) < 80)
        assertTrue(Color.alpha(left.getPixel(79, 26)) < 80)
        assertTrue(Color.alpha(right.getPixel(26, 51)) > 225)
        assertTrue(Color.alpha(left.getPixel(79, 51)) > 225)
    }

    @Test
    fun `hold warms the surface gradually and an early release restores it`() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val view = panel(dockLeft = false)
        val clock = shadowOf(Looper.getMainLooper())
        var confirmations = 0
        view.onHoldConfirmed = { confirmations++ }
        val neutral = render(view).getPixel(95, 51)

        view.startHold()
        clock.idleFor(Duration.ofMillis(250))
        val halfway = render(view).getPixel(95, 51)
        assertTrue(view.holdProgress in 0.4f..0.5f)
        assertTrue(Color.red(halfway) > Color.red(neutral))

        view.cancelHold()
        clock.idleFor(Duration.ofMillis(200))
        assertEquals(neutral, render(view).getPixel(95, 51))
        assertEquals(0, confirmations)

        view.startHold()
        clock.idleFor(Duration.ofMillis(550))
        assertTrue(Color.red(render(view).getPixel(95, 51)) > Color.red(halfway))
        assertEquals(1, confirmations)
    }

    private fun panel(dockLeft: Boolean) = HoldPanelView(RuntimeEnvironment.getApplication()).apply {
        this.dockLeft = dockLeft
        measure(0, 0)
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun render(view: HoldPanelView): Bitmap =
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
            view.draw(Canvas(it))
        }
}

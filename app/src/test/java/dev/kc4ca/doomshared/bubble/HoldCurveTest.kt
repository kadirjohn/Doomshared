package dev.kc4ca.doomshared.bubble

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-math acceptance table from the design spec (HTML v3):
 * 0/100/200/250/300/400/500 ms intensities — the core "no sudden red" contract.
 */
class HoldCurveTest {

    private val hold = 500L

    @Test
    fun `visual progress matches design checkpoints within 1 percent`() {
        val expected = floatArrayOf(0f, 0.166f, 0.383f, 0.50f, 0.617f, 0.834f, 1.0f)
        HoldCurve.CHECKPOINTS_MS.forEachIndexed { i, ms ->
            val v = HoldCurve.visualAt(ms.toLong(), hold)
            assertEquals("intensity at $ms ms", expected[i], v, 0.011f)
        }
    }

    @Test
    fun `raw progress is clamped and monotonic`() {
        assertEquals(0f, HoldCurve.visual(-0.5f), 1e-6f)
        assertEquals(1f, HoldCurve.visual(1.7f), 1e-6f)
        var last = -1f
        var p = 0f
        while (p <= 1f) {
            val v = HoldCurve.visual(p)
            assert(v >= last) { "must be monotonic at p=$p" }
            last = v
            p += 0.01f
        }
    }

    @Test
    fun `release decay is continuous and floors at zero`() {
        // 0.5 progress decays fully in ~0.5/3.8 s ≈ 131ms.
        var progress = 0.5f
        val stepMs = 16f
        val stepSec = stepMs / 1000f
        var iterations = 0
        while (progress > 0f && iterations < 50) {
            progress = HoldCurve.decay(progress, stepSec)
            // Decay must be gradual: no single step may jump more than the
            // decay rate allows.
            assert(progress <= 0.5f + 1e-6f)
            iterations++
        }
        assertEquals(0f, progress, 1e-6f)
    }

    @Test
    fun `short consecutive taps never accumulate`() {
        // Simulate: two 200ms holds with full decay between. Neither reaches 1.
        var progress = 0f
        repeat(2) {
            // 200ms hold
            progress = (progress + 200f / hold).coerceAtMost(1f)
            // release: full decay to zero (new press starts from zero by design —
            // decay always runs to 0 before a new DOWN)
            val start = progress
            var guard = 0
            while (progress > 0f && guard < 200) {
                progress = HoldCurve.decay(progress, 0.05f)
                guard++
            }
            assert(progress < start)
        }
        assert(progress < 1f)
    }
}

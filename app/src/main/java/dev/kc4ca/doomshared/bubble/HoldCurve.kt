package dev.kc4ca.doomshared.bubble

/**
 * The single continuous hold-progress curve (design reference: HTML v3).
 *
 * All visual layers derive from [visual] — never from raw progress — so the
 * red never "snaps" in: 0ms→0%, 100ms→16.6%, 200ms→38.3%, 250ms→50%,
 * 300ms→61.7%, 400ms→83.4%, 500ms→100%.
 */
object HoldCurve {

    /** smoothstep blend: t = 0.65p + 0.35 * (p*p*(3-2p)). */
    fun visual(rawProgress: Float): Float {
        val p = rawProgress.coerceIn(0f, 1f)
        val smoothstep = p * p * (3f - 2f * p)
        return 0.65f * p + 0.35f * smoothstep
    }

    /** Release decay (design reference): progress -= deltaSec * 3.8, floor 0. */
    fun decay(current: Float, deltaSeconds: Float): Float =
        (current - deltaSeconds * 3.8f).coerceAtLeast(0f)

    /** Reference checkpoints for tests (design spec acceptance table). */
    val CHECKPOINTS_MS = intArrayOf(0, 100, 200, 250, 300, 400, 500)
    val CHECKPOINT_INTENSITY = floatArrayOf(
        0f, 0.166f, 0.383f, 0.50f, 0.617f, 0.834f, 1f,
    )

    /** Intensity at a given elapsed ms for a holdDurationMs window. */
    fun visualAt(elapsedMs: Long, holdDurationMs: Long): Float =
        visual(elapsedMs.toFloat() / holdDurationMs.toFloat())
}

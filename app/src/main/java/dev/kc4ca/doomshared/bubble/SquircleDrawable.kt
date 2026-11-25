package dev.kc4ca.doomshared.bubble

import android.graphics.Canvas
import kotlin.math.pow
import android.graphics.ColorFilter
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Squircle: flat edges with C-shaped continuous corners — visually the
 * "superellipse" (n≈4-5) look the owner asked for, NOT a plain circle and
 * NOT the system's uniform rounded-rect.
 *
 * Implementation: path built by sampling a superellipse |x/a|^n + |y/b|^n = 1
 * with n = 4.5, which yields flat mid-edges that curve only near the corners
 * in a continuous C arc.
 */
class SquircleDrawable(
    private val fillColor: Int,
    private val strokeColor: Int = android.graphics.Color.TRANSPARENT,
    private val strokeWidthPx: Float = 0f,
) : Drawable() {

    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
    }
    private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
    }

    private val path = Path()

    override fun draw(canvas: Canvas) {
        val r = bounds
        if (r.isEmpty) return
        buildSquircle(path, RectF(r))
        paint.color = fillColor
        canvas.drawPath(path, paint)
        if (strokeColor != android.graphics.Color.TRANSPARENT && strokeWidthPx > 0f) {
            strokePaint.color = strokeColor
            strokePaint.strokeWidth = strokeWidthPx
            canvas.drawPath(path, strokePaint)
        }
    }

    private fun buildSquircle(path: Path, r: RectF) {
        path.reset()
        val a = r.width() / 2f
        val b = r.height() / 2f
        val cx = r.centerX()
        val cy = r.centerY()
        val n = 4.5f
        val steps = 64
        // Inset by stroke so stroke stays inside bounds.
        val inset = if (strokeWidthPx > 0f) strokeWidthPx / 2f else 0f
        val ax = a - inset
        val bx = b - inset

        var first = true
        for (i in 0..steps) {
            val t = Math.PI * 2.0 * i / steps
            val ct = kotlin.math.cos(t).toFloat()
            val st = kotlin.math.sin(t).toFloat()
            // superellipse parametric point
            val px = cx + ax * sign(ct) * powAbs(ct, 2f / n)
            val py = cy + bx * sign(st) * powAbs(st, 2f / n)
            if (first) { path.moveTo(px, py); first = false } else path.lineTo(px, py)
        }
        path.close()
    }

    private fun sign(v: Float) = if (v < 0) -1f else 1f
    private fun powAbs(v: Float, e: Float): Float =
        kotlin.math.abs(v).toDouble().pow(e.toDouble()).toFloat()

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

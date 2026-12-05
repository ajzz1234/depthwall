package com.ajzz.depthwall

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils

/**
 * Black liquid glass: a near-black body, a soft reflection across the top, and an edge that
 * glows in the video's colours (bright at the top left, fading, then a second colour at the
 * bottom right).
 */
class LiquidDrawable(
    private val radius: Float,
    private val stroke: Float,
    private var c1: Int,
    private var c2: Int
) : Drawable() {
    private val rect = RectF()
    private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun setColors(a: Int, b: Int) {
        c1 = a
        c2 = b
        rebuild()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        rebuild()
    }

    private fun rebuild() {
        val b = bounds
        if (b.width() <= 0) return
        val half = stroke / 2f
        rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half)
        val l = b.left.toFloat()
        val t = b.top.toFloat()
        val r = b.right.toFloat()
        val bt = b.bottom.toFloat()
        body.color = 0xE6050507.toInt()
        sheen.shader = LinearGradient(
            0f, t, 0f, t + (bt - t) * 0.55f,
            intArrayOf(0x22FFFFFF, 0x06FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        // A faint wash of the video's colour from the top left corner
        glow.shader = LinearGradient(
            l, t, r, bt,
            intArrayOf(ColorUtils.setAlphaComponent(c1, 0x30), 0x00000000, ColorUtils.setAlphaComponent(c2, 0x1C)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        edge.strokeWidth = stroke
        edge.shader = LinearGradient(
            l, t, r, bt,
            intArrayOf(
                ColorUtils.setAlphaComponent(ColorUtils.blendARGB(c1, 0xFFFFFFFF.toInt(), 0.35f), 0xFF),
                ColorUtils.setAlphaComponent(c1, 0x55),
                ColorUtils.setAlphaComponent(c2, 0x30),
                ColorUtils.setAlphaComponent(c2, 0xE0)
            ),
            floatArrayOf(0f, 0.35f, 0.7f, 1f), Shader.TileMode.CLAMP
        )
        inner.strokeWidth = stroke * 0.6f
        inner.shader = LinearGradient(
            0f, t, 0f, bt,
            intArrayOf(0x40FFFFFF, 0x00FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.25f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        if (bounds.width() <= 0) return
        canvas.drawRoundRect(rect, radius, radius, body)
        canvas.drawRoundRect(rect, radius, radius, glow)
        canvas.drawRoundRect(rect, radius, radius, sheen)
        canvas.drawRoundRect(rect, radius, radius, edge)
        val ins = stroke * 1.4f
        canvas.drawRoundRect(
            rect.left + ins, rect.top + ins, rect.right - ins, rect.bottom - ins,
            max0(radius - ins), max0(radius - ins), inner
        )
    }

    private fun max0(v: Float) = if (v < 0f) 0f else v

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

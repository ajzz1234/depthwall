package com.ajzz.depthwall

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Slowly drifting soft colour blobs. The cards on top of it are translucent, so it shows through. */
class GradientBackdrop(context: Context) : View(context) {
    private var cur = Palette.DEFAULT.copyOf()
    private var from = Palette.DEFAULT.copyOf()
    private var to = Palette.DEFAULT.copyOf()
    private val paints = Array(3) { Paint() }
    private val shaders = arrayOfNulls<RadialGradient>(3)
    private val matrix = Matrix()
    private val t0 = SystemClock.uptimeMillis()
    private var running = false
    private var animator: ValueAnimator? = null
    private val evaluator = ArgbEvaluator()

    fun setColors(colors: IntArray, animate: Boolean) {
        animator?.cancel()
        if (!animate) {
            cur = colors.copyOf()
            rebuild()
            invalidate()
            return
        }
        from = cur.copyOf()
        to = colors.copyOf()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700L
            addUpdateListener {
                val f = it.animatedFraction
                for (i in 0 until 3) cur[i] = evaluator.evaluate(f, from[i], to[i]) as Int
                rebuild()
                invalidate()
            }
            start()
        }
    }

    fun resume() {
        running = true
        invalidate()
    }

    fun pause() {
        running = false
    }

    private fun rebuild() {
        val r = max(max(width, height) * 0.75f, 1f)
        for (i in 0 until 3) {
            val col = cur[i]
            shaders[i] = RadialGradient(
                0f, 0f, r,
                intArrayOf((col and 0x00FFFFFF) or (0x58 shl 24), col and 0x00FFFFFF),
                null, Shader.TileMode.CLAMP
            )
            paints[i].shader = shaders[i]
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(ColorUtils.blendARGB(0xFF000000.toInt(), cur[0], 0.05f))
        val t = (SystemClock.uptimeMillis() - t0) / 1000f
        for (i in 0 until 3) {
            val cx = w * (0.5f + 0.45f * sin(t * 0.13f + i * 2.1f))
            val cy = h * (0.5f + 0.45f * cos(t * 0.11f + i * 1.7f))
            matrix.setTranslate(cx, cy)
            shaders[i]?.setLocalMatrix(matrix)
            paints[i].shader = shaders[i]
            canvas.drawRect(0f, 0f, w, h, paints[i])
        }
        if (running) postInvalidateOnAnimation()
    }
}

package com.ajzz.depthwall

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Colour wheel: the angle picks the hue, the distance from the centre picks how strong the
 * colour is. Brightness is set with [setValue], from a slider next to it.
 */
class ColorWheelView(context: Context) : View(context) {
    var onChange: ((Int) -> Unit)? = null

    private var hue = 0f
    private var sat = 0f
    private var value = 1f
    private var cx = 0f
    private var cy = 0f
    private var radius = 1f

    private val density = resources.displayMetrics.density
    private val hsv = FloatArray(3)
    private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 3f
        color = Color.WHITE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    val color: Int
        get() {
            hsv[0] = hue
            hsv[1] = sat
            hsv[2] = value
            return Color.HSVToColor(hsv)
        }

    fun setColor(c: Int) {
        val t = FloatArray(3)
        Color.colorToHSV(c, t)
        hue = t[0]
        sat = t[1]
        value = t[2]
        invalidate()
    }

    fun setValue(v: Float) {
        value = v.coerceIn(0f, 1f)
        invalidate()
        onChange?.invoke(color)
    }

    val currentValue: Float get() = value

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        radius = min(w, h) / 2f - density * 10f
        val hues = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) }
        wheelPaint.shader = SweepGradient(cx, cy, hues, null)
        whitePaint.shader = RadialGradient(
            cx, cy, radius, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, radius, wheelPaint)
        canvas.drawCircle(cx, cy, radius, whitePaint)
        dimPaint.color = Color.argb(((1f - value) * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawCircle(cx, cy, radius, dimPaint)

        val rad = Math.toRadians(hue.toDouble())
        val px = cx + (cos(rad) * sat * radius).toFloat()
        val py = cy + (sin(rad) * sat * radius).toFloat()
        dotPaint.color = color
        canvas.drawCircle(px, py, density * 12f, dotPaint)
        canvas.drawCircle(px, py, density * 12f, ringPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val dx = e.x - cx
                val dy = e.y - cy
                var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                if (deg < 0f) deg += 360f
                hue = deg
                sat = (hypot(dx, dy) / radius).coerceIn(0f, 1f)
                invalidate()
                onChange?.invoke(color)
            }
        }
        return true
    }
}

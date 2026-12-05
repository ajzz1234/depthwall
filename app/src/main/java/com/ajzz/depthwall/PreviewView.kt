package com.ajzz.depthwall

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * In-app live preview. Same renderer as the wallpaper.
 * Normally a finger tilts the picture. With [moveMode] on, a finger drags the clock instead.
 */
class PreviewView(context: Context) : View(context) {
    val renderer = DepthRenderer(context)
    var screenKind = 1

    /** Called when a clock drag ends, with the new anchor as 0..1 of width and height. */
    var onClockMoved: ((Float, Float) -> Unit)? = null

    /** Called when a pinch ends, with the new clock size in percent. */
    var onClockScaled: ((Int) -> Unit)? = null

    /** Same for the extra text: new centre x and top y as 0..1, and new size in percent. */
    var onTextMoved: ((Float, Float) -> Unit)? = null
    var onTextScaled: ((Int) -> Unit)? = null

    /** 0 = the clock is being moved or pinched, 1 = the extra text. */
    private var target = 0

    /** What a drag moves in move mode: 0 the whole clock, 1 only the hours, 2 only the minutes, 3 only the date. */
    var dragPart = 0

    /** Called when an hours (1) or minutes (2) drag ends, with the new left/right and up/down shift in 1/1000. */
    var onPartMoved: ((Int, Float, Float) -> Unit)? = null
    private var partDownX = 0f
    private var partDownY = 0f
    private var partBaseX = 0f
    private var partBaseY = 0f

    var moveMode = false
        set(v) {
            field = v
            renderer.showBounds = v
        }

    private val tilt = TiltSource(context)
    private val t0 = SystemClock.uptimeMillis()
    private val clip = Path()
    private val density = resources.displayMetrics.density
    private val radius = density * 28f
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 2f
        color = 0x66FFFFFF
    }
    private var running = false
    private var dragX = 0f
    private var dragY = 0f
    private var dragUntil = 0L
    private var grabDx = 0f
    private var grabDy = 0f
    private var needGrab = false
    private var pinchBase = 100f
    private var pinchCum = 1f

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            target = if (renderer.hitText(detector.focusX, detector.focusY)) 1 else 0
            pinchBase = if (target == 1) renderer.config.textSize.toFloat() else renderer.config.sizePct.toFloat()
            pinchCum = 1f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchCum *= detector.scaleFactor
            if (target == 1) renderer.liveTextSize = (pinchBase * pinchCum).coerceIn(20f, 300f)
            else renderer.liveSize = (pinchBase * pinchCum).coerceIn(30f, 200f)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (target == 1) {
                val t = renderer.liveTextSize
                if (t > 0f) onTextScaled?.invoke(t.toInt())
                renderer.liveTextSize = -1f
            } else {
                val v = renderer.liveSize
                if (v > 0f) onClockScaled?.invoke(v.toInt())
                renderer.liveSize = -1f
            }
            renderer.reload()
            // One finger may be left down. Re-grab the clock from where it is now.
            needGrab = true
        }
    })

    init {
        renderer.previewMode = true
        renderer.reload()
    }

    private fun anchorXNow() = if (target == 1) renderer.textAnchorX(width) else renderer.anchorX(width)
    private fun anchorYNow() = if (target == 1) renderer.textAnchorY(height) else renderer.anchorY(height)

    fun resume() {
        running = true
        tilt.start()
        invalidate()
    }

    fun pause() {
        running = false
        tilt.stop()
    }

    fun destroy() {
        renderer.release()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        clip.reset()
        clip.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)

        val now = SystemClock.uptimeMillis()
        val dragging = now < dragUntil
        val gyro = renderer.config.gyro || renderer.config.clockGyro
        if (gyro) tilt.start() else tilt.stop()
        val tx = if (dragging) dragX else if (gyro) tilt.x(now) else 0f
        val ty = if (dragging) dragY else if (gyro) tilt.y(now) else 0f
        renderer.draw(canvas, w, h, tx, ty, now - t0, screenKind)
        canvas.restore()
        canvas.drawPath(clip, border)
        if (running) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (scaler.isInProgress) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (moveMode && dragPart != 0) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val c = renderer.config
                    partDownX = e.x
                    partDownY = e.y
                    partBaseX = when (dragPart) { 1 -> c.hourDx; 2 -> c.minDx; else -> c.dateDx }.toFloat()
                    partBaseY = when (dragPart) { 1 -> c.hourDy; 2 -> c.minDy; else -> c.dateDy }.toFloat()
                    renderer.liveOff = floatArrayOf(
                        c.hourDx.toFloat(), c.hourDy.toFloat(), c.minDx.toFloat(), c.minDy.toFloat(),
                        c.dateDx.toFloat(), c.dateDy.toFloat()
                    )
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val lo = renderer.liveOff
                    if (lo != null) {
                        val nx = (partBaseX + (e.x - partDownX) / width * 1000f).coerceIn(-600f, 600f)
                        val ny = (partBaseY + (e.y - partDownY) / height * 1000f).coerceIn(-600f, 600f)
                        val i = (dragPart - 1) * 2
                        lo[i] = nx
                        lo[i + 1] = ny
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val lo = renderer.liveOff
                    if (lo != null) {
                        val i = (dragPart - 1) * 2
                        onPartMoved?.invoke(dragPart, lo[i], lo[i + 1])
                    }
                    renderer.liveOff = null
                    renderer.reload()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return true
        }
        if (moveMode) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    target = if (renderer.hitText(e.x, e.y)) 1 else 0
                    grabDx = anchorXNow() - e.x
                    grabDy = anchorYNow() - e.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (needGrab) {
                        grabDx = anchorXNow() - e.x
                        grabDy = anchorYNow() - e.y
                        needGrab = false
                    }
                    val nx = ((e.x + grabDx) / width).coerceIn(0f, 1f)
                    val ny = ((e.y + grabDy) / height).coerceIn(0.02f, 0.95f)
                    if (target == 1) {
                        renderer.liveTX = nx
                        renderer.liveTY = ny
                    } else {
                        renderer.liveX = nx
                        renderer.liveY = ny
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (target == 1) {
                        val tx = renderer.liveTX
                        val ty = renderer.liveTY
                        if (tx >= 0f && ty >= 0f) onTextMoved?.invoke(tx, ty)
                        renderer.liveTX = -1f
                        renderer.liveTY = -1f
                    } else {
                        val nx = renderer.liveX
                        val ny = renderer.liveY
                        if (nx >= 0f && ny >= 0f) onClockMoved?.invoke(nx, ny)
                        renderer.liveX = -1f
                        renderer.liveY = -1f
                    }
                    renderer.reload()
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return true
        }

        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            renderer.touch(e.x, e.y, SystemClock.uptimeMillis() - t0, width)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                dragX = ((e.x / width - 0.5f) * 2f).coerceIn(-1f, 1f)
                dragY = ((e.y / height - 0.5f) * 2f).coerceIn(-1f, 1f)
                dragUntil = SystemClock.uptimeMillis() + 1500L
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}

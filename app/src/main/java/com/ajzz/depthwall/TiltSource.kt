package com.ajzz.depthwall

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import kotlin.math.cos
import kotlin.math.sin

/** Turns the accelerometer into a smoothed tilt of -1..1 on both axes. */
class TiltSource(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var started = false

    @Volatile
    private var sx = 0f

    @Volatile
    private var sy = 0f
    private var lastT = 0L
    private var rot = Surface.ROTATION_0
    private var rotAt = 0L

    // Sensor readings arrive on their own thread, so they never compete with drawing on the main thread
    private var thread: HandlerThread? = null

    fun start() {
        if (!started && acc != null) {
            val t = HandlerThread("depthwall-tilt").also { it.start() }
            thread = t
            lastT = 0L
            sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME, Handler(t.looper))
            started = true
        }
    }

    fun stop() {
        if (started) {
            sm.unregisterListener(this)
            thread?.quitSafely()
            thread = null
            started = false
        }
    }

    /** Left/right tilt. Positive when the right edge of the phone goes down. */
    fun x(now: Long): Float = if (acc != null) sx else (sin(now / 1800.0) * 0.8).toFloat()

    /** Forward/back tilt. Positive when the screen turns up toward the ceiling. */
    fun y(now: Long): Float = if (acc != null) sy else (cos(now / 2300.0) * 0.3).toFloat()

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]
        val ay = e.values[1]
        val az = e.values[2]
        // The screen rotation hardly ever changes, so look at it twice a second, not on every reading
        val tn = e.timestamp / 1_000_000L
        if (tn - rotAt > 500L) {
            rotAt = tn
            rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        }
        val screenX = when (rot) {
            Surface.ROTATION_90 -> -ay
            Surface.ROTATION_180 -> -ax
            Surface.ROTATION_270 -> ay
            else -> ax
        }
        val tx = (-screenX / 3.0f).coerceIn(-1f, 1f)
        val ty = ((az - 3.5f) / 6f).coerceIn(-1f, 1f)
        // Smooth by elapsed time, so the feel doesn't depend on how often readings come in.
        // Short on purpose: the drawing side smooths again, and two long smoothings feel laggy.
        val dtMs = if (lastT == 0L) 20L else (tn - lastT).coerceIn(1L, 100L)
        lastT = tn
        val a = 1f - kotlin.math.exp(-dtMs / 40f)
        sx += (tx - sx) * a
        sy += (ty - sy) * a
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

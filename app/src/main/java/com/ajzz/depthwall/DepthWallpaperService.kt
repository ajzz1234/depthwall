package com.ajzz.depthwall

import android.app.KeyguardManager
import android.content.SharedPreferences
import android.graphics.Canvas
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.Choreographer
import android.os.Bundle
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder

class DepthWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = DepthEngine()

    inner class DepthEngine : Engine() {
        private val renderer = DepthRenderer(this@DepthWallpaperService)
        private val tilt = TiltSource(this@DepthWallpaperService)
        private val choreographer = Choreographer.getInstance()
        private val prefs = Prefs.get(this@DepthWallpaperService)
        private val keyguard =
            this@DepthWallpaperService.getSystemService(KEYGUARD_SERVICE) as KeyguardManager

        private var visible = false
        private var pageOffset = 0f
        private var screenKind = 0
        private var lastKindCheck = 0L
        private var lastDraw = 0L
        private var failures = 0
        private var software = false
        private var lastGoodDraw = 0L
        private val t0 = SystemClock.uptimeMillis()

        private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            renderer.reload()
            applyFrameRate()
        }

        // Runs on every screen refresh and draws only when the chosen frame rate calls for it,
        // so 120 draws on every refresh of a 120 Hz screen and 60 on every other one.
        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!visible) return
                val now = SystemClock.uptimeMillis()
                // While anything is moving (tilt, touch, notifications) draw on every screen refresh,
                // so motion stays smooth even when the video itself plays at 24 or 30
                val interval = if (renderer.animating) 0f else 1000f / renderer.config.fps
                if (now - lastDraw >= interval - 2f) {
                    lastDraw = now
                    drawFrame()
                }
                choreographer.postFrameCallback(this)
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            renderer.reload()
            prefs.registerOnSharedPreferenceChangeListener(prefListener)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            applyFrameRate()
            drawFrame()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            choreographer.removeFrameCallback(frameCallback)
            if (visible) {
                // After a long time off, start clean: reopen the frames, restart playback from the
                // first frame, and try hardware drawing again.
                renderer.wake()
                failures = 0
                software = false
                lastKindCheck = 0L
                lastDraw = 0L
                applyFrameRate()
                if (renderer.config.gyro || renderer.config.clockGyro) tilt.start()
                choreographer.postFrameCallback(frameCallback)
                // If nothing reaches the screen shortly after waking, force a clean restart
                choreographer.postFrameCallback(watchdog)
            } else {
                tilt.stop()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder?) {
            visible = false
            choreographer.removeFrameCallback(frameCallback)
            tilt.stop()
            super.onSurfaceDestroyed(holder)
        }

        // One second after waking: if no frame was drawn, switch to plain canvas drawing and go again
        private val watchdog = Choreographer.FrameCallback {
            handler.postDelayed({
                if (visible && SystemClock.uptimeMillis() - lastGoodDraw > 1200L) {
                    software = true
                    renderer.wake()
                    choreographer.removeFrameCallback(frameCallback)
                    choreographer.postFrameCallback(frameCallback)
                }
            }, 1500L)
        }

        private val handler = android.os.Handler(android.os.Looper.getMainLooper())

        override fun onTouchEvent(event: MotionEvent) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                renderer.touch(event.x, event.y, SystemClock.uptimeMillis() - t0, (surfaceHolder?.surfaceFrame?.width() ?: 1080))
            }
            super.onTouchEvent(event)
        }

        // Many launchers send home-screen taps as a command instead of a touch event
        override fun onCommand(
            action: String?, x: Int, y: Int, z: Int, extras: Bundle?, resultRequested: Boolean
        ): Bundle? {
            if (action == "android.wallpaper.tap") {
                renderer.touch(x.toFloat(), y.toFloat(), SystemClock.uptimeMillis() - t0, (surfaceHolder?.surfaceFrame?.width() ?: 1080))
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onOffsetsChanged(
            xOffset: Float, yOffset: Float, xOffsetStep: Float, yOffsetStep: Float,
            xPixelOffset: Int, yPixelOffset: Int
        ) {
            pageOffset = if (xOffsetStep > 0f) (xOffset - 0.5f) * 2f else 0f
            renderer.pageOffset = pageOffset
        }

        override fun onDestroy() {
            visible = false
            choreographer.removeFrameCallback(frameCallback)
            tilt.stop()
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            renderer.release()
            super.onDestroy()
        }

        /** Tells the system how fast this wallpaper wants to run, so a 120 Hz screen can follow. */
        private fun applyFrameRate() {
            try {
                surfaceHolder?.surface?.setFrameRate(
                    renderer.config.fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
            } catch (e: Throwable) {
                // Not supported here. The wallpaper still runs at the screen's normal rate.
            }
        }

        /** Lock screen and home screen share one engine on some phones, so ask the keyguard. */
        private fun refreshKind(now: Long) {
            if (isPreview) {
                screenKind = 0
                return
            }
            if (now - lastKindCheck < 400L) return
            lastKindCheck = now
            screenKind = if (keyguard.isKeyguardLocked) 1 else 2
        }

        private fun drawFrame() {
            val holder = surfaceHolder ?: return
            val useGyro = renderer.config.gyro || renderer.config.clockGyro
            if (useGyro) tilt.start() else tilt.stop()
            val now = SystemClock.uptimeMillis()
            refreshKind(now)
            var canvas: Canvas? = null
            try {
                canvas = if (software) holder.lockCanvas() else try {
                    holder.lockHardwareCanvas()
                } catch (e: Throwable) {
                    holder.lockCanvas()
                }
                if (canvas != null) {
                    renderer.draw(
                        canvas, canvas.width, canvas.height,
                        if (useGyro) tilt.x(now) else 0f, if (useGyro) tilt.y(now) else 0f,
                        now - t0, screenKind
                    )
                    failures = 0
                    lastGoodDraw = now
                } else if (++failures > 30) {
                    software = true
                }
            } catch (e: Exception) {
                // Surface went away mid-frame. After a run of failures, fall back to plain drawing.
                if (++failures > 30) software = true
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (e: Exception) {
                    }
                }
            }
        }
    }
}

package com.ajzz.depthwall

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.format.DateFormat
import androidx.core.graphics.ColorUtils
import java.io.File
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws one frame in this order:
 *   original video frame
 *   clock parts set to "below subject"
 *   a copy of the subject, cut out, on top of the video
 *   clock parts set to "above subject"
 * Hours, minutes and date each choose their own side of the subject.
 * The clock is never moved by tilt. Only the two video layers shift.
 *
 * Used by both the wallpaper service and the in-app preview.
 */
class DepthRenderer(private val ctx: Context) {
    var config: Config = Config.load(Prefs.get(ctx))
        private set
    var debugMask = false

    /** Preview only: outline the clock so it's clear what dragging will move. */
    var showBounds = false

    /** Preview only: clock anchor while it's being dragged, as 0..1 of the screen. -1 = off. */
    @Volatile
    var liveX = -1f
    @Volatile
    var liveY = -1f

    /** Preview only: clock size in percent while pinching. -1 = off. */
    @Volatile
    var liveSize = -1f

    /** Low-res frames of the imported video, shown until the analysed version exists. */
    @Volatile
    var sourceFrames: List<Bitmap>? = null

    /** Small caption at the bottom of the in-app preview. Never set in the wallpaper. */
    @Volatile
    var hint: String? = null

    private var store: FrameStore? = null
    private var loadedVersion = -1L

    private val layerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blendPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glassBgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val keepPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
    }

    // Half-strength green over the subject, so the video stays visible underneath
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    0.5f, 0f, 0f, 0f, 30f,
                    0f, 0.5f, 0f, 0f, 110f,
                    0f, 0f, 0.5f, 0f, 75f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }
    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xDDFFFFFF.toInt()
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val glassFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassPath = Path()
    private val digitBounds = Rect()
    private val clockBounds = RectF()
    private val matrix = Matrix()
    private val shapeM = Matrix()
    private val thickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val thickPath = Path()
    private val videoPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        val cm = ColorMatrix()
        cm.setSaturation(1.25f)
        val lift = ColorMatrix(floatArrayOf(
            1.35f, 0f, 0f, 0f, 38f,
            0f, 1.35f, 0f, 0f, 38f,
            0f, 0f, 1.35f, 0f, 38f,
            0f, 0f, 0f, 1f, 0f
        ))
        cm.postConcat(lift)
        colorFilter = ColorMatrixColorFilter(cm)
    }
    private var autoColor = 0xFFF2E3C2.toInt()
    private val hsvTmp = FloatArray(3)

    /** Preview only: text anchor and size while it is being dragged or pinched. -1 = off. */
    /** Preview only: shift of the hours (0,1) and minutes (2,3) while being dragged, in 1/1000. */
    @Volatile
    var liveOff: FloatArray? = null

    @Volatile
    var liveTX = -1f
    @Volatile
    var liveTY = -1f
    @Volatile
    var liveTextSize = -1f

    /** Where the extra text and the clock were last drawn, in pixels. Empty when not shown. */
    val textBounds = RectF()
    val clockRect: RectF get() = clockBounds

    /** The video frame currently shown. Used by the colour picker to pick colours from the video. */
    @Volatile
    var lastBg: Bitmap? = null
    private var runPath = Path()

    /** A piece of lettering as a ready-made shape. Building one (and thickening it) is slow, so it is kept. */
    private class RunShape(val path: Path, val bounds: RectF, val key: Int)

    private val shapes = LinkedHashMap<Int, RunShape>(48, 0.75f, true)

    /** Glow and blur drawn once into a bitmap (in white), then drawn every frame in any colour. */
    private class Baked(val bmp: Bitmap, val left: Float, val top: Float)

    private val bakes = LinkedHashMap<Int, Baked>(32, 0.75f, true)
    private val bakeTint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var tintColor = 0
    private var tintFilter: android.graphics.PorterDuffColorFilter? = null
    private var direct = false
    private var curShapeKey = 0
    private var lastMoveMs = 0L

    /** True while something on the wallpaper is moving. The service then draws on every screen refresh. */
    @Volatile
    var animating = false
    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var blurRadius = -1f

    private val faces = HashMap<String, Typeface>()
    private var custom: Typeface? = null

    private var gradient: LinearGradient? = null
    private var gradientH = 0
    private val gradientPaint = Paint()

    private var minuteKey = -1L
    private var hh = "00"
    private var mm = "00"
    private var dateStr = ""

    // Tilt is smoothed here, per drawn frame, so the motion stays fluid at 60 and 120 Hz
    private var smoothX = 0f
    private var smoothY = 0f
    private var smoothCX = 0f
    private var smoothCY = 0f
    private var clockDX = 0f
    private var clockDY = 0f
    private var curNow = 0L
    private var smoothNotif = 0f
    private var clockTop = 0f

    /** True for the in-app preview, which can pretend there are notifications. */
    var previewMode = false
    private var playBase = -1L

    /** Home-page swipe position, -1..1. Set by the wallpaper service. */
    @Volatile
    var pageOffset = 0f

    // Touch pop: where and when the clock was last touched (renderer time, ms). 0 = never.
    private var touchX = 0f
    private var touchY = 0f
    private var touchT = 0L
    private var clockCx = 0f
    private var clockCy = 0f
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var glowRadius = -1f
    private val glowFilters = arrayOfNulls<android.graphics.BlurMaskFilter>(5)
    private var currentGlowColor = 0xFFFFFFFF.toInt()
    private var currentGlowDir = 0
    private var currentBlur = 0
    private var currentBlurDir = 0
    private val runB = RectF()
    private val blurPaint2 = Paint(Paint.ANTI_ALIAS_FLAG)
    private var blurRadius2 = -1f
    private val fadePaint = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
    private val layerRect = RectF()
    private var lastMs = 0L

    // Set while drawing, read by the glass clock so its backdrop lines up with the video
    private var curW = 0
    private var curH = 0
    private var curBlur: Bitmap? = null
    private var curBgX = 0f
    private var curBgY = 0f

    /** Re-read settings. Call on the main thread whenever preferences change. */
    fun reload() {
        config = Config.load(Prefs.get(ctx))
        if (config.frameVersion != loadedVersion) {
            store?.close()
            store = FrameStore.open(ctx)
            loadedVersion = config.frameVersion
        }
        custom = null
        faces.keys.removeAll { it.startsWith("file:") }
        minuteKey = -1L
        shapes.clear()
        bakes.clear()
    }

    /** Called when the screen turns on. Reopens the frames and restarts playback from the start. */
    fun wake() {
        store?.close()
        store = FrameStore.open(ctx)
        loadedVersion = config.frameVersion
        smoothX = 0f
        smoothY = 0f
        smoothCX = 0f
        smoothCY = 0f
        playBase = -1L
    }

    fun release() {
        store?.close()
        store = null
    }

    /** Where the clock is anchored, in pixels. Used by the preview for dragging. */
    fun anchorX(w: Int): Float {
        val cfg = config
        if (liveX >= 0f) return liveX * w
        if (cfg.posX >= 0) return cfg.posX / 1000f * w
        val margin = w * 0.07f
        return when (cfg.align) {
            0 -> margin
            2 -> w - margin
            else -> w / 2f
        }
    }

    /** A finger touched the wallpaper at [x],[y]. Starts the pop and ripple if it was near the clock. */
    fun touch(x: Float, y: Float, nowMs: Long, w: Int) {
        if (!config.touchFx) return
        val b = clockBounds
        // Bounds are from the last drawn frame. If there are none yet, don't react.
        if (b.right <= b.left) return
        val pad = w * 0.12f
        if (x < b.left - pad || x > b.right + pad || y < b.top - pad || y > b.bottom + pad) return
        if (nowMs - touchT < 120L && touchT != 0L) return
        touchX = x
        touchY = y
        touchT = if (nowMs == 0L) 1L else nowMs
    }

    private fun drawRipples(c: Canvas, w: Int) {
        if (touchT == 0L) return
        val tt = (curNow - touchT) / 1000f
        if (tt < 0f || tt > 1.9f) return
        for (i in 0 until 3) {
            val ph = (tt - i * 0.14f) / 1.2f
            if (ph < 0f || ph > 1f) continue
            val a = (1f - ph) * (1f - ph)
            val rad = w * (0.05f + 0.62f * ph)
            ringPaint.style = Paint.Style.FILL
            ringPaint.shader = android.graphics.RadialGradient(
                touchX, touchY, rad,
                intArrayOf(0x00FFFFFF, fade(Color.WHITE, 0.05f * a), fade(Color.WHITE, 0.30f * a)),
                floatArrayOf(0f, 0.8f, 1f), Shader.TileMode.CLAMP
            )
            c.drawCircle(touchX, touchY, rad, ringPaint)
            ringPaint.shader = null
            ringPaint.style = Paint.Style.STROKE
            ringPaint.strokeWidth = max(1.5f, w * 0.006f * (1f - ph))
            ringPaint.color = fade(Color.WHITE, 0.55f * a)
            c.drawCircle(touchX, touchY, rad, ringPaint)
        }
    }

    fun textAnchorX(w: Int): Float = (if (liveTX >= 0f) liveTX else config.textX / 1000f) * w
    fun textAnchorY(h: Int): Float = (if (liveTY >= 0f) liveTY else config.textY / 1000f) * h

    /** True when a touch at [x],[y] is on the extra text and not on the clock (or the text is the smaller of the two). */
    fun hitText(x: Float, y: Float): Boolean {
        if (config.text.isBlank() || textBounds.isEmpty) return false
        val pad = 24f
        val t = RectF(textBounds.left - pad, textBounds.top - pad, textBounds.right + pad, textBounds.bottom + pad)
        if (!t.contains(x, y)) return false
        val cb = clockBounds
        if (cb.right <= cb.left) return true
        val c = RectF(cb.left - pad, cb.top - pad, cb.right + pad, cb.bottom + pad)
        if (!c.contains(x, y)) return true
        return t.width() * t.height() <= c.width() * c.height()
    }

    /** Looks at the blurred video and settles on a light, lively colour that suits it. */
    private fun updateAuto(b: Bitmap) {
        var r = 0
        var g = 0
        var bl = 0
        var n = 0
        val sx = max(1, b.width / 8)
        val sy = max(1, b.height / 8)
        var y = 0
        while (y < b.height) {
            var x = 0
            while (x < b.width) {
                val p = b.getPixel(x, y)
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                bl += p and 0xFF
                n++
                x += sx
            }
            y += sy
        }
        if (n == 0) return
        Color.RGBToHSV(r / n, g / n, bl / n, hsvTmp)
        hsvTmp[1] = (hsvTmp[1] * 0.85f + 0.12f).coerceIn(0f, 0.85f)
        hsvTmp[2] = max(hsvTmp[2], 0.82f)
        val target = Color.HSVToColor(hsvTmp)
        autoColor = ColorUtils.blendARGB(autoColor, target, 0.08f)
    }

    private fun resolve(col: Int): Int = if (col == Config.AUTO) autoColor else col

    fun anchorY(h: Int): Float = (if (liveY >= 0f) liveY else config.posY / 1000f) * h

    /**
     * @param tx0,ty0 tilt in -1..1
     * @param screen 0 = preview/unknown (clock always shown), 1 = lock screen, 2 = home screen
     */
    fun draw(c: Canvas, w: Int, h: Int, tx0: Float, ty0: Float, nowMs: Long, screen: Int) {
        val cfg = config
        c.drawColor(0xFF0B0F1A.toInt())
        clockBounds.set(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        curW = w
        curH = h
        curBlur = null
        textBounds.setEmpty()

        val dt = (nowMs - lastMs).coerceIn(1L, 100L)
        lastMs = nowMs
        val k = 1f - exp(-dt / 45f)
        // The picture follows the sensor only when that is on; swiping home pages always adds a little
        val pX = ((if (cfg.gyro) tx0 else 0f) + pageOffset * 0.6f).coerceIn(-1f, 1f)
        val pY = if (cfg.gyro) ty0 else 0f
        val pXgap = pX - smoothX
        val pYgap = pY - smoothY
        smoothX += pXgap * k
        smoothY += pYgap * k
        // The clock has its own switch, so it can move while the picture stays still, or the other way round
        val cXgap = (if (cfg.clockGyro) tx0 else 0f) - smoothCX
        val cYgap = (if (cfg.clockGyro) ty0 else 0f) - smoothCY
        smoothCX += cXgap * k
        smoothCY += cYgap * k
        val tx = smoothX
        val ty = smoothY
        curNow = nowMs
        // Notifications waiting on the lock screen lift the clock (and shrink it a little) to make room
        val nCount = if (screen == 1) (if (previewMode) cfg.notifTest else NotifState.count) else 0
        val nTarget = if (cfg.notifMove) 1f - exp(-nCount / 2.5f) else 0f
        smoothNotif += (nTarget - smoothNotif) * (1f - exp(-dt / 260f))
        // Is anything moving? If so the service draws on every refresh instead of at the video rate.
        if (kotlin.math.abs(pXgap) > 0.01f || kotlin.math.abs(pYgap) > 0.01f ||
            kotlin.math.abs(cXgap) > 0.01f || kotlin.math.abs(cYgap) > 0.01f ||
            kotlin.math.abs(nTarget - smoothNotif) > 0.003f ||
            (touchT != 0L && nowMs - touchT < 1900L)
        ) lastMoveMs = nowMs
        animating = nowMs - lastMoveMs < 350L
        direct = liveSize > 0f || liveX >= 0f || liveTX >= 0f || liveTextSize > 0f || liveOff != null
        clockDX = smoothCX * (if (cfg.invert) -1f else 1f) * (cfg.clockTilt / 100f) * 0.035f * w
        clockDY = smoothCY * (if (cfg.invert) -1f else 1f) * (cfg.clockTilt / 100f) * 0.018f * h

        val showClock = when (screen) {
            1 -> cfg.clockOnLock
            2 -> cfg.clockOnHome
            else -> true
        }

        val d = cfg.depth / 100f
        val sg = if (cfg.invert) -1f else 1f
        val bgX = -tx * sg * d * 0.016f * w
        val bgY = -ty * sg * d * 0.008f * h
        val subX = tx * sg * d * 0.010f * w
        val subY = ty * sg * d * 0.005f * h
        curBgX = bgX
        curBgY = bgY

        val src = sourceFrames
        val st = store
        var a: FrameStore.Frame? = null
        var b: FrameStore.Frame? = null
        var t = 0f
        if (st != null) {
            if (playBase < 0L) playBase = nowMs
            st.setWantFill(cfg.blurUnder, cfg.fillSoft)
            st.update(nowMs - playBase, cfg.pingPong)
            a = st.get(st.idxA)
            t = st.frac
            if (t > 0.02f && st.idxB != st.idxA) b = st.get(st.idxB)
        }

        if (src != null && src.isNotEmpty()) {
            // Video just imported and not analysed yet: play the raw video with the clock on top
            val pos = nowMs / 160f
            val i = pos.toInt() % src.size
            val j = (i + 1) % src.size
            lastBg = src[i]
            drawLayer(c, src[i], w, h, bgX, bgY, layerPaint)
            blendPaint.alpha = ((pos - pos.toInt()) * 255f).toInt().coerceIn(0, 255)
            drawLayer(c, src[j], w, h, bgX, bgY, blendPaint)
            if (showClock) {
                drawClock(c, w, h, cfg, 0)
                drawClock(c, w, h, cfg, 1)
            }
            drawHint(c, w, h)
        } else if (a == null) {
            drawPlaceholder(c, w, h)
            if (showClock) {
                drawClock(c, w, h, cfg, 0)
                drawClock(c, w, h, cfg, 1)
            }
        } else {
            val blendA = (t * 255f).toInt().coerceIn(0, 255)
            lastBg = a.bg
            drawLayer(c, a.bg, w, h, bgX, bgY, layerPaint)
            if (b != null && !debugMask) {
                blendPaint.alpha = blendA
                drawLayer(c, b.bg, w, h, bgX, bgY, blendPaint)
            }
            if (cfg.blurUnder && !debugMask) drawBlurredSubjectUnder(c, a, w, h, bgX, bgY)
            if (debugMask) c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), dimPaint)
            curBlur = a.blur
            updateAuto(a.blur)
            if (showClock) drawClock(c, w, h, cfg, 0)
            drawLayer(c, a.sub, w, h, subX, subY, if (debugMask) maskPaint else layerPaint)
            if (b != null && !debugMask) {
                blendPaint.alpha = blendA
                drawLayer(c, b.sub, w, h, subX, subY, blendPaint)
            }
            if (showClock) drawClock(c, w, h, cfg, 1)
        }
        blendPaint.alpha = 255
        if (showClock && cfg.touchRipple) drawRipples(c, w)
        if (clockBounds.right > clockBounds.left) {
            clockCx = (clockBounds.left + clockBounds.right) / 2f
            clockCy = (clockBounds.top + clockBounds.bottom) / 2f
            clockTop = clockBounds.top
        }

        if ((showBounds || liveTextSize > 0f) && showClock && !textBounds.isEmpty) {
            val pad = w * 0.02f
            c.drawRoundRect(
                textBounds.left - pad, textBounds.top - pad, textBounds.right + pad, textBounds.bottom + pad,
                pad * 2f, pad * 2f, dashPaint
            )
        }
        if ((showBounds || liveSize > 0f) && showClock && clockBounds.right > clockBounds.left) {
            val pad = w * 0.02f
            c.drawRoundRect(
                clockBounds.left - pad, clockBounds.top - pad,
                clockBounds.right + pad, clockBounds.bottom + pad,
                pad * 2f, pad * 2f, dashPaint
            )
        }
    }

    /**
     * Paints the original subject out of the video (the part under the cut-out copy) using the colours
     * around it, with a wide gradient edge, so a tilt never shows a sharp duplicate or a hard blur edge.
     */
    private fun drawBlurredSubjectUnder(
        c: Canvas, f: FrameStore.Frame, w: Int, h: Int, bgX: Float, bgY: Float
    ) {
        val id = c.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
        drawLayer(c, f.fill, w, h, bgX, bgY, layerPaint)
        drawLayer(c, f.soft, w, h, bgX, bgY, keepPaint)
        c.restoreToCount(id)
    }

    private fun drawLayer(
        c: Canvas, bmp: Bitmap, w: Int, h: Int, shiftX: Float, shiftY: Float, paint: Paint
    ) {
        // Cover the screen and add 10% so the layers have room to shift without showing edges.
        val s = max(w / bmp.width.toFloat(), h / bmp.height.toFloat()) * 1.10f
        matrix.setScale(s, s)
        matrix.postTranslate((w - bmp.width * s) / 2f + shiftX, (h - bmp.height * s) / 2f + shiftY)
        c.drawBitmap(bmp, matrix, paint)
    }

    private fun drawPlaceholder(c: Canvas, w: Int, h: Int) {
        if (gradient == null || gradientH != h) {
            gradient = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                0xFF1D3557.toInt(), 0xFF3D405B.toInt(), Shader.TileMode.CLAMP
            )
            gradientH = h
            gradientPaint.shader = gradient
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), gradientPaint)
        text.typeface = Typeface.DEFAULT
        text.color = 0xAAFFFFFF.toInt()
        text.textAlign = Paint.Align.CENTER
        text.textSize = w * 0.04f
        text.clearShadowLayer()
        c.drawText("Open DepthWall and import a video", w / 2f, h * 0.62f, text)
    }

    private fun drawHint(c: Canvas, w: Int, h: Int) {
        val s = hint ?: return
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.CENTER
        text.textSize = w * 0.035f
        text.color = 0xFFFFFFFF.toInt()
        text.setShadowLayer(w * 0.01f, 0f, 0f, 0xFF000000.toInt())
        c.drawText(s, w / 2f, h - w * 0.06f, text)
        text.clearShadowLayer()
    }

    private fun faceFor(cfg: Config, part: Int): Typeface = when (part) {
        1, 3 -> typefaceFor(cfg.hourFont)
        2 -> typefaceFor(cfg.minFont)
        else -> typefaceFor(cfg.font)
    }

    private fun fillFor(cfg: Config, part: Int): Int = when (part) {
        1, 3 -> cfg.hourFill
        2 -> cfg.minFill
        else -> cfg.fill
    }

    private fun typefaceFor(font: String): Typeface {
        if (font == "custom") {
            val f = File(ctx.filesDir, "clock_font.bin")
            if (custom == null && f.exists()) {
                custom = try {
                    Typeface.Builder(f).build()
                } catch (e: Exception) {
                    null
                }
            }
            custom?.let { return it }
            return Typeface.DEFAULT
        }
        if (font.startsWith("file:")) {
            faces[font]?.let { return it }
            val f = File(File(ctx.filesDir, "fonts"), font.removePrefix("file:"))
            val tf = try {
                if (f.exists()) Typeface.Builder(f).build() else null
            } catch (e: Exception) {
                null
            } ?: return Typeface.DEFAULT
            faces[font] = tf
            return tf
        }
        return faces.getOrPut(font) {
            when (font) {
                "condensed-bold" -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
                "condensed-light" -> Typeface.create("sans-serif-condensed-light", Typeface.NORMAL)
                "serif-italic" -> Typeface.create("serif", Typeface.ITALIC)
                "sans-bold" -> Typeface.create("sans-serif", Typeface.BOLD)
                else -> Typeface.create(font, Typeface.NORMAL)
            }
        }
    }

    private var dayStr = ""
    private var dmStr = ""

    private fun updateTime() {
        val now = System.currentTimeMillis()
        val key = now / 60000L
        if (key == minuteKey) return
        minuteKey = key
        val cal = Calendar.getInstance()
        val is24 = DateFormat.is24HourFormat(ctx)
        var hour = cal.get(Calendar.HOUR_OF_DAY)
        if (!is24) {
            hour %= 12
            if (hour == 0) hour = 12
        }
        hh = String.format(Locale.US, "%02d", hour)
        mm = String.format(Locale.US, "%02d", cal.get(Calendar.MINUTE))
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEdMMM")
        dateStr = java.text.SimpleDateFormat(pattern, Locale.getDefault()).format(Date(now))
        dayStr = java.text.SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(now)).uppercase(Locale.getDefault())
        val dm = DateFormat.getBestDateTimePattern(Locale.getDefault(), "dMMM")
        dmStr = java.text.SimpleDateFormat(dm, Locale.getDefault()).format(Date(now)).uppercase(Locale.getDefault())
    }

    private fun digitHeight(): Float {
        text.getTextBounds("0", 0, 1, digitBounds)
        return digitBounds.height().toFloat()
    }

    private fun include(l: Float, t: Float, r: Float, b: Float) {
        if (l < clockBounds.left) clockBounds.left = l
        if (t < clockBounds.top) clockBounds.top = t
        if (r > clockBounds.right) clockBounds.right = r
        if (b > clockBounds.bottom) clockBounds.bottom = b
    }

    /** Multiplies a colour's own alpha by [f]. */
    private fun fade(col: Int, f: Float): Int {
        val a = ((col ushr 24) * f).toInt().coerceIn(0, 255)
        return (col and 0x00FFFFFF) or (a shl 24)
    }

    /**
     * Draws one piece of lettering as a shape, in the chosen fill, [k] times as tall as normal.
     * [left] is the left edge and [baseline] the line the letters stand on.
     */
    private fun drawRun(
        c: Canvas, s: String, left: Float, baseline: Float, col0: Int, op: Float, k: Float, kx: Float = 1f
    ) {
        val col = resolve(col0)
        val fill = currentFill
        val size = text.textSize
        val shape = shapeFor(s, left, baseline, size, k, kx)
        runPath = shape.path
        runB.set(shape.bounds)
        curShapeKey = shape.key
        val top = baseline - size * 0.78f * k
        val pad = size * (if (currentGlow > 0 || currentBlur > 0) 0.9f else 0.3f)
        layerRect.set(runB)
        layerRect.inset(-pad, -pad)
        // With a fade, the letters are drawn on their own layer and then faded along their length
        var layer = -1
        if (currentFade > 0) {
            fadeL = runB.left
            fadeR = runB.right
            layer = c.saveLayer(layerRect, null)
        }
        val opKey = (op * 50f).toInt()
        if (currentGlow > 0) {
            val gdir = currentGlowDir
            bakedTint(c, java.util.Objects.hash(shape.key, 1, currentGlow, gdir, opKey), resolve(currentGlowColor)) { cv, tint ->
                if (gdir != 0) {
                    // Glow only builds up toward one side or corner, from nothing at the opposite one
                    val gl = cv.saveLayer(layerRect, null)
                    drawGlowPasses(cv, size, op, tint)
                    maskToward(cv, gdir, false)
                    cv.restoreToCount(gl)
                } else {
                    drawGlowPasses(cv, size, op, tint)
                }
            }
        }
        if (currentBlur > 0) {
            val dir = currentBlurDir
            if (dir != 0) {
                // Sharp where the blur is not, blurred where it is, with a smooth hand-over between
                val l1 = c.saveLayer(layerRect, null)
                drawBody(c, fill, col, op, size, top, baseline)
                maskToward(c, dir, true)
                c.restoreToCount(l1)
            }
            bakedTint(c, java.util.Objects.hash(shape.key, 2, currentBlur, dir, opKey), col) { cv, tint ->
                if (dir != 0) {
                    val l2 = cv.saveLayer(layerRect, null)
                    drawBlurred(cv, tint, op, size)
                    maskToward(cv, dir, false)
                    cv.restoreToCount(l2)
                } else {
                    drawBlurred(cv, tint, op, size)
                }
            }
        } else {
            drawBody(c, fill, col, op, size, top, baseline)
        }
        if (layer >= 0) {
            // The far end fades out; the other half stays fully bold, with an eased ramp between
            val lo = Color.argb((255f * (1f - 0.97f * currentFade / 100f)).toInt().coerceIn(0, 255), 0, 0, 0)
            fun mix(f: Float): Int = Color.argb(
                (Color.alpha(lo) + (255 - Color.alpha(lo)) * f).toInt().coerceIn(0, 255), 0, 0, 0
            )
            val ramp = intArrayOf(lo, mix(0.12f), mix(0.45f), Color.BLACK, Color.BLACK)
            val posFwd = floatArrayOf(0f, 0.18f, 0.36f, 0.55f, 1f)
            val rev = ramp.reversedArray()
            val posRev = floatArrayOf(0f, 0.45f, 0.64f, 0.82f, 1f)
            val horizontal = currentFadeDir >= 2
            val startFaded = currentFadeDir == 0 || currentFadeDir == 2
            val faded = if (startFaded) ramp else rev
            val pos = if (startFaded) posFwd else posRev
            fadePaint.shader = if (horizontal) {
                LinearGradient(fadeL, 0f, fadeR, 0f, faded, pos, Shader.TileMode.CLAMP)
            } else {
                LinearGradient(0f, top, 0f, baseline, faded, pos, Shader.TileMode.CLAMP)
            }
            c.drawRect(layerRect, fadePaint)
            fadePaint.shader = null
            c.restoreToCount(layer)
        }
    }

    private fun shapeFor(s: String, left: Float, baseline: Float, size: Float, k: Float, kx: Float): RunShape {
        val key = java.util.Objects.hash(
            s, left, baseline, size, k, kx, currentWeight, System.identityHashCode(text.typeface)
        )
        shapes[key]?.let { return it }
        val p = Path()
        text.textAlign = Paint.Align.LEFT
        text.getTextPath(s, 0, s.length, left, baseline, p)
        if (k != 1f || kx != 1f) {
            shapeM.setScale(kx, k, left, baseline)
            p.transform(shapeM)
        }
        if (currentWeight > 0) {
            // Thicken the letters by adding an outline around them
            thickPaint.strokeWidth = size * 0.075f * currentWeight / 100f
            thickPath.rewind()
            thickPaint.getFillPath(p, thickPath)
            p.op(thickPath, Path.Op.UNION)
        }
        val b = RectF()
        p.computeBounds(b, true)
        val shape = RunShape(p, b, key)
        shapes[key] = shape
        if (shapes.size > 48) {
            val it = shapes.entries.iterator()
            it.next()
            it.remove()
        }
        return shape
    }

    /**
     * Draws something soft (glow, blur) from a bitmap made once, tinted to [color] each frame.
     * Soft effects are slow to draw from scratch, and moving them (tilt, touch) forced that every frame.
     * While the clock is being dragged or pinched it is drawn directly instead, because it changes constantly.
     */
    private inline fun bakedTint(c: Canvas, key: Int, color: Int, draw: (Canvas, Int) -> Unit) {
        val r = layerRect
        val area = r.width() * r.height()
        if (direct || area > 2_500_000f || area < 1f) {
            draw(c, color)
            return
        }
        var b = bakes[key]
        if (b == null) {
            val bmp = Bitmap.createBitmap(
                kotlin.math.ceil(r.width()).toInt().coerceAtLeast(1),
                kotlin.math.ceil(r.height()).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            val cv = Canvas(bmp)
            cv.translate(-r.left, -r.top)
            draw(cv, Color.WHITE)
            b = Baked(bmp, r.left, r.top)
            bakes[key] = b
            if (bakes.size > 16) {
                val it = bakes.entries.iterator()
                it.next()
                it.remove()
            }
        }
        val tint = color or (0xFF shl 24)
        if (tintFilter == null || tint != tintColor) {
            tintColor = tint
            tintFilter = android.graphics.PorterDuffColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
        }
        bakeTint.colorFilter = tintFilter
        c.drawBitmap(b.bmp, b.left, b.top, bakeTint)
    }

    /** Several soft passes, wide and faint to narrow and brighter, so the light spreads out gradually. */
    private fun drawGlowPasses(c: Canvas, size: Float, op: Float, gcol: Int) {
        val g = currentGlow / 100f
        val base = max(4f, size * (0.05f + 0.30f * g))
        if (base != glowRadius) {
            glowRadius = base
            for (i in glowFilters.indices) {
                glowFilters[i] = android.graphics.BlurMaskFilter(
                    max(1f, base * GLOW_SCALE[i]), android.graphics.BlurMaskFilter.Blur.NORMAL
                )
            }
        }
        glowPaint.style = Paint.Style.FILL
        for (i in glowFilters.indices) {
            glowPaint.maskFilter = glowFilters[i]
            glowPaint.color = fade(gcol, min(1f, GLOW_ALPHA[i] * (0.4f + 1.2f * g)) * op)
            c.drawPath(runPath, glowPaint)
        }
        glowPaint.maskFilter = null
    }

    /** The letters as a soft, out-of-focus shape in their colour. */
    private fun drawBlurred(c: Canvas, col: Int, op: Float, size: Float) {
        val r = max(1.5f, size * (0.006f + 0.075f * currentBlur / 100f))
        if (r != blurRadius2) {
            blurRadius2 = r
            blurPaint2.maskFilter = android.graphics.BlurMaskFilter(r, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        blurPaint2.color = fade(col, op)
        c.drawPath(runPath, blurPaint2)
    }

    /**
     * Keeps what was just drawn on this layer only toward [dir] (1 top, 2 bottom, 3 left, 4 right,
     * 5 to 8 the corners), fading smoothly to nothing at the opposite side. [inverse] keeps the
     * opposite part instead.
     */
    private fun maskToward(c: Canvas, dir: Int, inverse: Boolean) {
        val b = runB
        val cx = b.centerX()
        val cy = b.centerY()
        // Start of the ramp (no effect) and its end (full effect)
        val p = when (dir) {
            1 -> floatArrayOf(cx, b.bottom, cx, b.top)
            2 -> floatArrayOf(cx, b.top, cx, b.bottom)
            3 -> floatArrayOf(b.right, cy, b.left, cy)
            4 -> floatArrayOf(b.left, cy, b.right, cy)
            5 -> floatArrayOf(b.right, b.bottom, b.left, b.top)
            6 -> floatArrayOf(b.left, b.bottom, b.right, b.top)
            7 -> floatArrayOf(b.right, b.top, b.left, b.bottom)
            else -> floatArrayOf(b.left, b.top, b.right, b.bottom)
        }
        if (p[0] == p[2] && p[1] == p[3]) return
        val steps = floatArrayOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
        val cols = IntArray(steps.size) {
            val t = steps[it]
            val a = t * t * (3f - 2f * t)      // smoothstep, so there is no visible start or end line
            Color.argb(((if (inverse) 1f - a else a) * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
        }
        fadePaint.shader = LinearGradient(p[0], p[1], p[2], p[3], cols, steps, Shader.TileMode.CLAMP)
        c.drawRect(layerRect, fadePaint)
        fadePaint.shader = null
    }

    private fun drawBody(c: Canvas, fill: Int, col: Int, op: Float, size: Float, top: Float, baseline: Float) {
        when (fill) {
            4 -> drawVideoTinted(c, runPath, top, baseline, col, op)
            3 -> drawGlass(c, runPath, top, baseline, col, op)
            1 -> {
                text.clearShadowLayer()
                text.style = Paint.Style.FILL
                text.color = fade(col, 0.10f * op)
                c.drawPath(runPath, text)
                text.style = Paint.Style.STROKE
                text.strokeWidth = max(2f, size * 0.018f)
                text.color = fade(col, op)
                c.drawPath(runPath, text)
                text.style = Paint.Style.FILL
            }
            2 -> bakedTint(c, java.util.Objects.hash(curShapeKey, 3, (op * 50f).toInt()), col) { cv, tint ->
                val r = max(2f, size * 0.035f)
                if (r != blurRadius) {
                    blurRadius = r
                    blurPaint.maskFilter = android.graphics.BlurMaskFilter(r, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                blurPaint.color = fade(tint, op)
                cv.drawPath(runPath, blurPaint)
            }
            else -> {
                text.style = Paint.Style.FILL
                text.color = fade(col, op)
                if (ColorUtils.calculateLuminance(col or (0xFF shl 24)) >= 0.2) {
                    text.setShadowLayer(curW * 0.012f, 0f, curW * 0.004f, fade(0x66000000, op))
                }
                c.drawPath(runPath, text)
                text.clearShadowLayer()
            }
        }
    }

    private val GLOW_SCALE = floatArrayOf(2.4f, 1.6f, 1.0f, 0.6f, 0.3f)
    private val GLOW_ALPHA = floatArrayOf(0.20f, 0.22f, 0.24f, 0.26f, 0.28f)
    private var currentFill = 0
    private var currentWeight = 0
    private var currentGlow = 0
    private var currentFade = 0
    private var currentFadeDir = 0
    private var fadeL = 0f
    private var fadeR = 0f

    /** Letters filled with a brightened, blurred copy of the video behind them, so they take its colours. */
    private fun drawVideoTinted(c: Canvas, path: Path, top: Float, y: Float, col: Int, op: Float) {
        val rgb = col or (0xFF shl 24)
        c.save()
        c.clipPath(path)
        val blur = curBlur
        if (blur != null) {
            videoPaint.alpha = (255 * op).toInt().coerceIn(0, 255)
            drawLayer(c, blur, curW, curH, curBgX, curBgY, videoPaint)
            c.drawColor(fade(rgb, 0.30f * op))
        } else {
            c.drawColor(fade(rgb, op))
        }
        glassFill.shader = LinearGradient(
            0f, top, 0f, y,
            intArrayOf(fade(Color.WHITE, 0.30f * op), fade(Color.WHITE, 0.0f), fade(Color.BLACK, 0.18f * op)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(-curW.toFloat(), top - (y - top), curW * 2f, y + (y - top) * 0.3f, glassFill)
        glassFill.shader = null
        c.restore()
    }

    /**
     * Draws the clock parts that belong to [pass]: 0 = below the subject, 1 = above it.
     * The whole layout is worked out on both passes so the parts line up exactly.
     */
    private fun drawClock(c: Canvas, w: Int, h: Int, cfg: Config, pass: Int) {
        updateTime()
        val color = cfg.clockColor
        val dateColor = cfg.dateColor
        val op = cfg.opacity / 100f
        val scalePct = if (liveSize > 0f) liveSize else cfg.sizePct.toFloat()
        val scale = scalePct / 100f
        val margin = w * 0.07f
        val maxW = w - 2f * margin
        // Above 100% the person is choosing the size, so don't shrink it back to fit
        val fit = scalePct <= 100f
        val tk = cfg.tall / 100f
        val wk = cfg.wide / 100f
        val ax = anchorX(w)
        var y = anchorY(h)
        val pAlign = when (cfg.align) {
            0 -> Paint.Align.LEFT
            2 -> Paint.Align.RIGHT
            else -> Paint.Align.CENTER
        }
        currentFill = cfg.fill
        currentWeight = cfg.weight
        currentGlow = cfg.glow
        currentGlowColor = cfg.glowColor
        currentGlowDir = cfg.glowDir
        currentBlur = cfg.blur
        currentBlurDir = cfg.blurDir
        currentFade = cfg.fade
        currentFadeDir = cfg.fadeDir

        // Only the clock and date get the tilt shift and the touch pop. The extra text stays put.
        c.save()
        c.translate(clockDX, clockDY)
        if (smoothNotif > 0.002f) {
            var lift = smoothNotif * cfg.notifLift / 100f * h
            // Never push the clock off the top of the screen
            lift = min(lift, max(0f, clockTop - h * 0.03f))
            val sc = 1f - cfg.notifShrink / 100f * smoothNotif
            c.translate(0f, -lift)
            c.scale(sc, sc, clockCx, clockTop)
        }
        if (cfg.touchPop && touchT != 0L) {
            val tt = (curNow - touchT) / 1000f
            if (tt in 0f..1.6f) {
                val sp = exp(-5f * tt) * sin(16f * tt)
                val sc = 1f + 0.10f * sp
                c.scale(sc, sc, clockCx, clockCy)
                val dx = clockCx - touchX
                val dy = clockCy - touchY
                val dist = max(1f, kotlin.math.hypot(dx, dy))
                c.translate(dx / dist * w * 0.02f * sp, dy / dist * w * 0.02f * sp)
            }
        }

        val globalFace = typefaceFor(cfg.font)
        text.typeface = globalFace
        text.style = Paint.Style.FILL
        text.clearShadowLayer()
        fun dhG(): Float {
            text.typeface = globalFace
            return digitHeight()
        }
        fun meas(s: String, part: Int): Float {
            text.typeface = faceFor(cfg, part)
            return text.measureText(s)
        }
        val colH = cfg.hourColor
        // In the stacked style the minutes were slightly dimmer. Keep that unless a colour was set for them.
        val colM = if (cfg.style == 1 && cfg.minColor == cfg.clockColor && cfg.minColor != Config.AUTO)
            fade(cfg.minColor, 0xD0 / 255f) else cfg.minColor

        // [k] is the height stretch: the clock digits use it, the date stays normal
        fun emit(s: String, x: Float, baseline0: Float, above: Boolean, a: Paint.Align, col: Int, k: Float, kx: Float = 1f, part: Int = 0, shift: Boolean = true) {
            text.typeface = faceFor(cfg, part)
            val wd = text.measureText(s) * kx
            // Hours and minutes can each be moved on their own
            val lo = liveOff
            // part 0 is the date: it moves on its own too
            val offX = if (!shift) 0f else when (part) {
                1, 3 -> (lo?.get(0) ?: cfg.hourDx.toFloat()) / 1000f * w
                2 -> (lo?.get(2) ?: cfg.minDx.toFloat()) / 1000f * w
                else -> (lo?.get(4) ?: cfg.dateDx.toFloat()) / 1000f * w
            }
            val offY = if (!shift) 0f else when (part) {
                1, 3 -> (lo?.get(1) ?: cfg.hourDy.toFloat()) / 1000f * h
                2 -> (lo?.get(3) ?: cfg.minDy.toFloat()) / 1000f * h
                else -> (lo?.get(5) ?: cfg.dateDy.toFloat()) / 1000f * h
            }
            val baseline = baseline0 + offY
            val left = offX + when (a) {
                Paint.Align.LEFT -> x
                Paint.Align.RIGHT -> x - wd
                else -> x - wd / 2f
            }
            include(left, baseline - text.textSize * 0.78f * k, left + wd, baseline + text.textSize * 0.1f)
            if (above == (pass == 1)) {
                when (part) {
                    1 -> { currentFade = cfg.hourFade; currentFadeDir = cfg.hourFadeDir }
                    2 -> { currentFade = cfg.minFade; currentFadeDir = cfg.minFadeDir }
                    3 -> { currentFade = 0 }
                    else -> { currentFade = cfg.fade; currentFadeDir = cfg.fadeDir }
                }
                currentFill = fillFor(cfg, part)
                when (part) {
                    1, 3 -> {
                        currentGlow = cfg.hourGlow; currentGlowColor = cfg.hourGlowColor; currentGlowDir = cfg.hourGlowDir
                        currentBlur = cfg.hourBlur; currentBlurDir = cfg.hourBlurDir
                    }
                    2 -> {
                        currentGlow = cfg.minGlow; currentGlowColor = cfg.minGlowColor; currentGlowDir = cfg.minGlowDir
                        currentBlur = cfg.minBlur; currentBlurDir = cfg.minBlurDir
                    }
                    else -> {
                        currentGlow = cfg.glow; currentGlowColor = cfg.glowColor; currentGlowDir = cfg.glowDir
                        currentBlur = cfg.blur; currentBlurDir = cfg.blurDir
                    }
                }
                drawRun(c, s, left, baseline, col, op, k, kx)
            }
        }

        val dateSize = w * 0.042f * scale

        if (cfg.style == 0) {
            // OxygenOS: small date above one large line. Hours and minutes are drawn separately.
            if (cfg.showDate) {
                text.textSize = dateSize
                y += dhG()
                emit(dateStr, ax, y, cfg.dateAbove, pAlign, dateColor, 1f)
                y += dateSize * 0.55f
            }
            val colon = if (cfg.colon) ":" else ""
            var size = w * 0.26f * scale
            text.textSize = size
            var wH = meas(hh, 1) * wk
            var wC = if (cfg.colon) meas(colon, 3) * wk else 0f
            var wM = meas(mm, 2) * wk
            val total = wH + wC + wM
            if (fit && total > maxW) {
                size *= maxW / total
                text.textSize = size
                wH = meas(hh, 1) * wk
                wC = if (cfg.colon) meas(colon, 3) * wk else 0f
                wM = meas(mm, 2) * wk
            }
            y += dhG() * tk
            val whole = wH + wC + wM
            val startX = when (cfg.align) {
                0 -> ax
                2 -> ax - whole
                else -> ax - whole / 2f
            }
            emit(hh, startX, y, cfg.hourAbove, Paint.Align.LEFT, colH, tk, wk, 1)
            if (cfg.colon) emit(colon, startX + wH, y, cfg.hourAbove, Paint.Align.LEFT, colH, tk, wk, 3)
            emit(mm, startX + wH + wC, y, cfg.minAbove, Paint.Align.LEFT, colM, tk, wk, 2)
        } else if (cfg.style == 2) {
            // Template: a small clock above huge block letters for the day and the date
            val small = w * 0.085f * scale
            text.textSize = small
            val wH = meas(hh, 1)
            val wC = meas(":", 3)
            val wM = meas(mm, 2)
            val whole = wH + wC + wM
            y += dhG()
            val startX = when (cfg.align) {
                0 -> ax
                2 -> ax - whole
                else -> ax - whole / 2f
            }
            emit(hh, startX, y, cfg.hourAbove, Paint.Align.LEFT, colH, 1f, 1f, 1, false)
            emit(":", startX + wH, y, cfg.hourAbove, Paint.Align.LEFT, colH, 1f, 1f, 3, false)
            emit(mm, startX + wH + wC, y, cfg.minAbove, Paint.Align.LEFT, colM, 1f, 1f, 2, false)
            y += small * 0.45f

            // Each line is sized to fill the width, so the two lines make one solid block
            val blocks = listOf(
                Triple(dayStr, 1, cfg.hourAbove),
                Triple(dmStr, 2, cfg.minAbove)
            )
            for ((str, part, above) in blocks) {
                var size = w * 0.30f * scale
                text.textSize = size
                val ww = meas(str, part) * wk
                if (fit && ww > 0f) size = min(size * maxW / ww, w * 0.5f)
                text.textSize = size
                val dh = dhG() * tk
                y += dh
                emit(str, ax, y, above, pAlign, if (part == 1) colH else colM, tk, wk, part)
                y += dh * 0.16f
            }
        } else {
            // HyperOS: hours stacked over minutes
            var size = w * 0.30f * scale
            text.textSize = size
            val mw = max(meas(hh, 1), meas(mm, 2)) * wk
            if (fit && mw > maxW) {
                size *= maxW / mw
                text.textSize = size
            }
            val dh = dhG() * tk
            y += dh
            emit(hh, ax, y, cfg.hourAbove, pAlign, colH, tk, wk, 1)
            y += dh * 1.14f
            emit(mm, ax, y, cfg.minAbove, pAlign, colM, tk, wk, 2)
            if (cfg.showDate) {
                text.textSize = dateSize
                y += dhG() + dh * 0.22f
                emit(dateStr, ax, y, cfg.dateAbove, pAlign, dateColor, 1f)
            }
        }
        text.clearShadowLayer()
        c.restore()
        drawExtraText(c, w, h, cfg, pass)
    }

    /** The person's own words, placed behind or in front of the subject, in the clock's look. */
    private fun drawExtraText(c: Canvas, w: Int, h: Int, cfg: Config, pass: Int) {
        if (cfg.text.isBlank()) return
        val lines = cfg.text.split("\n").filter { it.isNotBlank() }.take(4)
        if (lines.isEmpty()) return
        val op = cfg.opacity / 100f
        val tk = cfg.tall / 100f
        val wk = cfg.wide / 100f
        val pct = if (liveTextSize > 0f) liveTextSize else cfg.textSize.toFloat()
        text.typeface = typefaceFor(cfg.textFont)
        text.style = Paint.Style.FILL
        text.clearShadowLayer()
        currentFill = cfg.fill
        currentWeight = cfg.weight
        currentGlow = cfg.glow
        currentGlowColor = cfg.glowColor
        currentGlowDir = cfg.glowDir
        currentBlur = cfg.blur
        currentBlurDir = cfg.blurDir
        currentFade = cfg.fade
        currentFadeDir = cfg.fadeDir
        var size = w * 0.22f * pct / 100f
        text.textSize = size
        val widest = lines.maxOf { text.measureText(it) * wk }
        val maxW = w * 0.9f
        if (pct <= 100f && widest > maxW) {
            size *= maxW / widest
            text.textSize = size
        }
        val cx = textAnchorX(w)
        var y = textAnchorY(h)
        val top = y
        val dh = digitHeight() * tk
        var wide = 0f
        val draw = (if (cfg.textAbove) 1 else 0) == pass
        for (line in lines) {
            y += dh
            val wd = text.measureText(line) * wk
            wide = max(wide, wd)
            if (draw) drawRun(c, line, cx - wd / 2f, y, cfg.textColor, op, tk, wk)
            y += dh * 0.18f
        }
        textBounds.set(cx - wide / 2f, top, cx + wide / 2f, y)
    }

    /**
     * Frosted-glass lettering. Inside the letters it shows a blurred copy of the video behind
     * them, a tint of the chosen colour, and a highlight that fades from top to bottom.
     * A thin bright edge finishes it.
     */
    private fun drawGlass(c: Canvas, path: Path, top: Float, y: Float, col: Int, op: Float) {
        val size = y - top
        val rgb = col or (0xFF shl 24)

        c.save()
        c.clipPath(path)
        val blur = curBlur
        if (blur != null) {
            glassBgPaint.alpha = (255 * op).toInt().coerceIn(0, 255)
            drawLayer(c, blur, curW, curH, curBgX, curBgY, glassBgPaint)
        }
        // Tint, stronger when there is no video behind to show through
        c.drawColor(fade(rgb, (if (blur != null) 0.28f else 0.45f) * op))
        glassFill.shader = LinearGradient(
            0f, top, 0f, y,
            intArrayOf(fade(Color.WHITE, 0.55f * op), fade(Color.WHITE, 0.14f * op), fade(Color.WHITE, 0.03f * op)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(-curW.toFloat(), top - size * 0.5f, curW * 2f, y + size * 0.4f, glassFill)
        glassFill.shader = null
        c.restore()

        // Bright rim
        text.style = Paint.Style.STROKE
        text.strokeWidth = max(1.5f, size * 0.012f)
        text.color = fade(Color.WHITE, 0.75f * op)
        c.drawPath(path, text)
        text.style = Paint.Style.FILL
    }
}

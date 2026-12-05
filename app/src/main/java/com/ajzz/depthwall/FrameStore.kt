package com.ajzz.depthwall

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the analysed video back from disk: for every frame the original picture (bg_NNNN.jpg)
 * and a copy of it with only the subject kept (fg_NNNN.png). Frames are decoded a few steps
 * ahead on a worker thread so drawing never waits on the disk.
 *
 * Call [update] once per drawn frame. It sets [idxA], [idxB] and [frac]: draw frame A, then
 * frame B on top at [frac] opacity. That blends in-between frames, so a 30 fps video plays
 * smoothly on a 60 or 120 Hz screen.
 */
class FrameStore private constructor(
    private val dir: File,
    val count: Int,
    val fps: Int
) {
    /** [blur] is a very small, smooth copy of [bg], used for the frosted-glass clock. */
    class Frame(
        val bg: Bitmap,
        val sub: Bitmap,
        val blur: Bitmap,
        val fill: Bitmap,   // small picture with the subject painted out from its surroundings
        val soft: Bitmap    // small alpha mask: 1 over the subject, fading to 0 well outside it
    )

    @Volatile
    var idxA = 0
        private set

    @Volatile
    var idxB = 0
        private set

    @Volatile
    var frac = 0f
        private set

    private val cache = ConcurrentHashMap<Int, Frame>()

    // Two workers decode ahead, so one slow frame doesn't hold up the next ones
    private val workers = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "depthwall-frames")
    }
    private val inflight = ConcurrentHashMap.newKeySet<Int>()

    /** The soft background fill is only built when the "blurred under subject" option is on. */
    @Volatile
    private var wantFill = false

    @Volatile
    private var fillSoft = 30

    /** [soft] 0..100: how wide the gradient edge around the subject is. */
    fun setWantFill(b: Boolean, soft: Int) {
        if (b != wantFill || soft != fillSoft) {
            wantFill = b
            fillSoft = soft
            cache.clear()
        }
    }

    @Volatile
    private var last: Frame? = null
    private var lastV = Int.MIN_VALUE

    private fun map(v: Int, pingPong: Boolean): Int {
        if (count <= 1) return 0
        if (!pingPong) return Math.floorMod(v, count)
        val period = 2 * count - 2
        val k = Math.floorMod(v, period)
        return if (k < count) k else period - k
    }

    /** Works out which frames to show at [ms] and schedules the next few to be decoded. */
    fun update(ms: Long, pingPong: Boolean) {
        val pos = ms.toDouble() * fps / 1000.0
        val v = pos.toInt()
        frac = (pos - v).toFloat()
        idxA = map(v, pingPong)
        idxB = map(v + 1, pingPong)
        if (v != lastV) {
            lastV = v
            // Nearest frames first, a good way ahead so a slow moment doesn't show an old frame
            for (d in 0..8) {
                val i = map(v + d, pingPong)
                if (!cache.containsKey(i) && inflight.add(i)) {
                    workers.execute {
                        try {
                            decode(i)?.let { cache[i] = it }
                        } catch (e: Throwable) {
                            // Skip this frame. It is tried again on the next step.
                        } finally {
                            inflight.remove(i)
                        }
                    }
                }
            }
            val keep = BooleanArray(count)
            for (d in -3..11) keep[map(v + d, pingPong)] = true
            val keys = cache.keys.iterator()
            while (keys.hasNext()) {
                if (!keep[keys.next()]) keys.remove()
            }
        }
    }

    fun get(i: Int): Frame? {
        val f = cache[i] ?: last ?: decode(i)?.also { cache[i] = it }
        if (f != null) last = f
        return f
    }

    private fun decode(i: Int): Frame? {
        val bg = BitmapFactory.decodeFile(File(dir, String.format(Locale.US, "bg_%04d.jpg", i)).path)
            ?: return null
        val sub = BitmapFactory.decodeFile(File(dir, String.format(Locale.US, "fg_%04d.png", i)).path)
            ?: return null
        val (fill, soft) = if (wantFill) makeFill(bg, sub) else (EMPTY_FILL to EMPTY_SOFT)
        return Frame(bg, sub, makeBlur(bg), fill, soft)
    }

    /**
     * Builds, at about 1/16 size, a copy of the picture with the subject painted out using only
     * the colours around it, plus a mask with a wide gradient edge. Drawn together under the cut-out
     * copy they make the background look as if the subject was never there, with no hard edge.
     */
    private fun makeFill(bg: Bitmap, sub: Bitmap): Pair<Bitmap, Bitmap> {
        // 1/8 size: fine enough for a tight edge, still quick to build
        val sw = max(24, bg.width / 8)
        val sh = max(24, (bg.height.toLong() * sw / bg.width).toInt())
        val bgS = Bitmap.createScaledBitmap(bg, sw, sh, true)
        val subS = Bitmap.createScaledBitmap(sub, sw, sh, true)
        val n = sw * sh
        val px = IntArray(n)
        bgS.getPixels(px, 0, sw, 0, 0, sw, sh)
        val sp = IntArray(n)
        subS.getPixels(sp, 0, sw, 0, 0, sw, sh)

        // Only the real subject counts. Faint, half-sure pixels around the frame are dropped, so they
        // can't spread the soft area across the whole picture.
        val alpha = FloatArray(n) {
            val a = (sp[it] ushr 24) / 255f
            val t = ((a - 0.35f) / 0.3f).coerceIn(0f, 1f)
            t * t * (3f - 2f * t)
        }

        // Edge width in pixels at this size: 1 (very tight) to 5 (soft)
        val feather = 1 + (fillSoft * 4 + 50) / 100
        // Grow by the feather and the blur, so the original edge is fully covered and the gradient
        // starts just outside it rather than eating into the picture around it
        val core = maxFilter(alpha, sw, sh, 1)
        val soft = boxBlur(boxBlur(maxFilter(alpha, sw, sh, 1 + feather), sw, sh, feather), sw, sh, max(1, feather / 2))
        for (i in 0 until n) {
            val t = soft[i].coerceIn(0f, 1f)
            soft[i] = max(core[i], t * t * (3f - 2f * t))
        }

        // Paint the hole with the colours just around it. Weight 0 inside the subject, 1 outside.
        val wgt = FloatArray(n) { 1f - core[it].coerceIn(0f, 1f) }
        val ch = Array(3) { c ->
            FloatArray(n) { i -> ((px[i] shr (16 - 8 * c)) and 0xFF) * wgt[i] }
        }
        val plain = Array(3) { c -> FloatArray(n) { i -> ((px[i] shr (16 - 8 * c)) and 0xFF).toFloat() } }
        val r = max(4, max(sw, sh) / 12)
        val den = repeatBlur(wgt, sw, sh, r)
        val num = Array(3) { repeatBlur(ch[it], sw, sh, r) }
        val avg = Array(3) { repeatBlur(plain[it], sw, sh, r) }
        val out = IntArray(n)
        val eps = 0.01f
        for (i in 0 until n) {
            var col = 0xFF shl 24
            for (c in 0 until 3) {
                // Outside the subject keep the real picture, so the edge of the patch matches it exactly
                val filled = (num[c][i] + eps * avg[c][i]) / (den[i] + eps)
                val orig = ((px[i] shr (16 - 8 * c)) and 0xFF).toFloat()
                val v = orig + (filled - orig) * core[i].coerceIn(0f, 1f).let { k -> max(k, soft[i] * 0.6f) }
                col = col or (v.toInt().coerceIn(0, 255) shl (16 - 8 * c))
            }
            out[i] = col
        }
        val fill = Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888)
        val bytes = ByteArray(n) { (soft[it].coerceIn(0f, 1f) * 255f).toInt().toByte() }
        val mask = Bitmap.createBitmap(sw, sh, Bitmap.Config.ALPHA_8)
        mask.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
        bgS.recycle()
        subS.recycle()
        return fill to mask
    }

    private fun repeatBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        var x = a
        repeat(3) { x = boxBlur(x, w, h, r) }
        return x
    }

    /** Box blur with edge clamping, horizontal then vertical, using running sums. */
    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(a.size)
        val out = FloatArray(a.size)
        val k = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var s = 0f
            for (i in -r..r) s += a[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = s / k
                s += a[row + (x + r + 1).coerceIn(0, w - 1)] - a[row + (x - r).coerceIn(0, w - 1)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (i in -r..r) s += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = s / k
                s += tmp[(y + r + 1).coerceIn(0, h - 1) * w + x] - tmp[(y - r).coerceIn(0, h - 1) * w + x]
            }
        }
        return out
    }

    /** Grows bright areas outward by [r] pixels. */
    private fun maxFilter(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(a.size)
        val out = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (i in max(0, x - r)..min(w - 1, x + r)) m = max(m, a[y * w + i])
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (j in max(0, y - r)..min(h - 1, y + r)) m = max(m, tmp[j * w + x])
            out[y * w + x] = m
        }
        return out
    }

    /** Halves the picture repeatedly until it is about 1/24 the size. Each step averages pixels. */
    private fun makeBlur(src: Bitmap): Bitmap {
        var b = src
        val target = max(8, src.width / 24)
        while (b.width / 2 >= target) {
            b = Bitmap.createScaledBitmap(b, b.width / 2, max(1, b.height / 2), true)
        }
        return b
    }

    fun close() {
        workers.shutdownNow()
        cache.clear()
        last = null
    }

    companion object {
        private val EMPTY_FILL: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }
        private val EMPTY_SOFT: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8) }

        fun dir(ctx: Context) = File(ctx.filesDir, "frames")

        fun open(ctx: Context): FrameStore? {
            val d = dir(ctx)
            val meta = File(d, "meta.txt")
            if (!meta.exists()) return null
            return try {
                val p = meta.readText().trim().split(" ").map { it.toInt() }
                if (p.size < 4 || p[0] < 1 || p[1] < 1) null else FrameStore(d, p[0], p[1])
            } catch (e: Exception) {
                null
            }
        }
    }
}

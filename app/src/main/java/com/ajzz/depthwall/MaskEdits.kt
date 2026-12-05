package com.ajzz.depthwall

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The person's own corrections to the detected subject, kept apart from the detection so they can
 * be changed or undone at any time:
 *  - taps that keep or remove one object, followed through the whole video,
 *  - brush strokes that paint the subject in or erase it, on the whole video or on one frame.
 *
 * Taps are applied first, then strokes in the order they were made, so a stroke always wins.
 * Positions are stored as 0..1 of the frame width and height.
 */
class MaskEdits {
    class Stroke(
        val add: Boolean,
        val radius: Float,   // brush radius, as part of the frame width
        val soft: Float,     // 0 = hard edge, 1 = very soft
        val frame: Int,      // -1 = every frame
        val pts: FloatArray, // x0, y0, x1, y1, ... in 0..1
        val seed: Int = -1,  // the frame it was painted on (for a stroke that follows the video)
        val motion: String? = null  // id of its saved movement (regions/[motion].mot), null = fixed in place
    )

    class Tap(val keep: Boolean, val frame: Int, val x: Float, val y: Float)

    /**
     * A tap selection, added to or erased from the subject. Its mask for every frame is saved in
     * regions/[id].bin ([frame] only, unless [whole]).
     */
    class Region(
        val id: String, val add: Boolean, val frame: Int, val x: Float, val y: Float,
        val range: Int, val method: Int, val whole: Boolean
    )

    /** Every edit in the order it was made. Undo removes the last one. */
    val ops = ArrayList<Any>()

    val taps: List<Tap> get() = ops.filterIsInstance<Tap>()
    val strokes: List<Stroke> get() = ops.filterIsInstance<Stroke>()
    val regions: List<Region> get() = ops.filterIsInstance<Region>()

    fun toJson(): String {
        val arr = JSONArray()
        for (o in ops) {
            val j = JSONObject()
            when (o) {
                is Stroke -> {
                    j.put("t", "s").put("add", o.add).put("r", o.radius.toDouble())
                        .put("soft", o.soft.toDouble()).put("f", o.frame)
                    val p = JSONArray()
                    o.pts.forEach { p.put(it.toDouble()) }
                    j.put("p", p)
                    if (o.motion != null) j.put("seed", o.seed).put("mot", o.motion)
                }
                is Tap -> j.put("t", "t").put("keep", o.keep).put("f", o.frame)
                    .put("x", o.x.toDouble()).put("y", o.y.toDouble())
                is Region -> j.put("t", "r").put("id", o.id).put("add", o.add).put("f", o.frame)
                    .put("x", o.x.toDouble()).put("y", o.y.toDouble()).put("range", o.range)
                    .put("m", o.method).put("whole", o.whole)
            }
            arr.put(j)
        }
        return JSONObject().put("v", 1).put("ops", arr).toString()
    }

    companion object {
        fun file(dir: File) = File(dir, "edits.json")
        fun regionDir(dir: File) = File(dir, "regions")
        fun regionFile(dir: File, id: String) = File(regionDir(dir), "$id.bin")
        fun motionFile(dir: File, id: String) = File(regionDir(dir), "$id.mot")

        /** The area a stroke covers, padded by its brush: x0, y0, x1, y1 in 0..1. */
        fun strokeBox(s: Stroke, aspect: Float): FloatArray {
            var x0 = 1f
            var y0 = 1f
            var x1 = 0f
            var y1 = 0f
            var k = 0
            while (k + 1 < s.pts.size) {
                x0 = minOf(x0, s.pts[k]); x1 = maxOf(x1, s.pts[k])
                y0 = minOf(y0, s.pts[k + 1]); y1 = maxOf(y1, s.pts[k + 1])
                k += 2
            }
            val rx = s.radius * (1f + s.soft)
            val ry = rx * aspect   // radius is a part of the width; in height units it is larger on a wide frame
            return floatArrayOf((x0 - rx).coerceIn(0f, 1f), (y0 - ry).coerceIn(0f, 1f), (x1 + rx).coerceIn(0f, 1f), (y1 + ry).coerceIn(0f, 1f))
        }

        fun load(dir: File): MaskEdits {
            val e = MaskEdits()
            val f = file(dir)
            if (!f.exists()) return e
            try {
                val arr = JSONObject(f.readText()).getJSONArray("ops")
                for (i in 0 until arr.length()) {
                    val j = arr.getJSONObject(i)
                    val type = j.getString("t")
                    if (type == "r") {
                        e.ops.add(
                            Region(
                                j.getString("id"), j.getBoolean("add"), j.getInt("f"),
                                j.getDouble("x").toFloat(), j.getDouble("y").toFloat(),
                                j.getInt("range"), j.getInt("m"), j.getBoolean("whole")
                            )
                        )
                    } else if (type == "s") {
                        val p = j.getJSONArray("p")
                        val pts = FloatArray(p.length()) { p.getDouble(it).toFloat() }
                        if (pts.size >= 2) {
                            e.ops.add(
                                Stroke(
                                    j.getBoolean("add"), j.getDouble("r").toFloat(),
                                    j.getDouble("soft").toFloat(), j.getInt("f"), pts,
                                    if (j.has("mot")) j.getInt("seed") else -1,
                                    if (j.has("mot")) j.getString("mot") else null
                                )
                            )
                        }
                    } else {
                        e.ops.add(
                            Tap(
                                j.getBoolean("keep"), j.getInt("f"),
                                j.getDouble("x").toFloat(), j.getDouble("y").toFloat()
                            )
                        )
                    }
                }
            } catch (ex: Exception) {
                e.ops.clear()
            }
            return e
        }
    }
}

/**
 * Does the work for [MaskEdits]: reads the detected masks, follows tapped objects from frame to
 * frame, and writes the corrected subject frames back for the wallpaper.
 *
 * The detected subject of frame i is kept in orig_NNNN.png the first time edits are applied, so
 * edits always start again from the detection and can be undone.
 */
class MaskEngine(val dir: File, val count: Int) {
    // Small copy of each mask, used to tell objects apart and follow them through the video
    val lowW = 192
    var lowH = 108
        private set
    private val low = arrayOfNulls<BitSet>(count)
    private val tracks = IdentityHashMap<MaskEdits.Tap, Array<BitSet?>>()

    fun bgFile(i: Int) = File(dir, String.format(Locale.US, "bg_%04d.jpg", i))
    fun fgFile(i: Int) = File(dir, String.format(Locale.US, "fg_%04d.png", i))
    fun origFile(i: Int) = File(dir, String.format(Locale.US, "orig_%04d.png", i))

    /** The detected (unedited) subject of frame i. */
    fun detectedFile(i: Int): File = origFile(i).takeIf { it.exists() } ?: fgFile(i)

    fun init() {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(bgFile(0).path, o)
        if (o.outWidth > 0) lowH = max(8, (o.outHeight.toLong() * lowW / o.outWidth).toInt())
    }

    /** Reads the small mask of frame i. Call off the main thread. */
    fun lowMask(i: Int): BitSet {
        low[i]?.let { return it }
        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
        val b = BitmapFactory.decodeFile(detectedFile(i).path, opts)
        val bs = BitSet(lowW * lowH)
        if (b != null) {
            val s = Bitmap.createScaledBitmap(b, lowW, lowH, true)
            val px = IntArray(lowW * lowH)
            s.getPixels(px, 0, lowW, 0, 0, lowW, lowH)
            for (k in px.indices) if ((px[k] ushr 24) >= 128) bs.set(k)
            if (s !== b) s.recycle()
            b.recycle()
        }
        low[i] = bs
        return bs
    }

    fun preload(onProgress: (Int) -> Unit) {
        for (i in 0 until count) {
            lowMask(i)
            if (i % 10 == 0) onProgress(i)
        }
    }

    // ------------------------------------------------------------------ objects

    private class Labels(val lab: IntArray, val n: Int, val size: IntArray, val cx: FloatArray, val cy: FloatArray)

    /** Splits a small mask into separate objects (pieces that touch). */
    private fun labels(m: BitSet): Labels {
        val w = lowW
        val h = lowH
        val lab = IntArray(w * h)
        val queue = IntArray(w * h)
        val sizes = ArrayList<Int>()
        val sx = ArrayList<Float>()
        val sy = ArrayList<Float>()
        var n = 0
        var k = m.nextSetBit(0)
        while (k >= 0) {
            if (lab[k] == 0) {
                n++
                var head = 0
                var tail = 0
                queue[tail++] = k
                lab[k] = n
                var cnt = 0
                var ax = 0f
                var ay = 0f
                while (head < tail) {
                    val p = queue[head++]
                    val x = p % w
                    val y = p / w
                    cnt++
                    ax += x
                    ay += y
                    if (x > 0 && m[p - 1] && lab[p - 1] == 0) { lab[p - 1] = n; queue[tail++] = p - 1 }
                    if (x < w - 1 && m[p + 1] && lab[p + 1] == 0) { lab[p + 1] = n; queue[tail++] = p + 1 }
                    if (y > 0 && m[p - w] && lab[p - w] == 0) { lab[p - w] = n; queue[tail++] = p - w }
                    if (y < h - 1 && m[p + w] && lab[p + w] == 0) { lab[p + w] = n; queue[tail++] = p + w }
                }
                sizes.add(cnt)
                sx.add(ax / cnt)
                sy.add(ay / cnt)
            }
            k = m.nextSetBit(k + 1)
        }
        // Index 0 is "no object"
        val size = IntArray(n + 1)
        val cx = FloatArray(n + 1)
        val cy = FloatArray(n + 1)
        for (i in 0 until n) {
            size[i + 1] = sizes[i]
            cx[i + 1] = sx[i]
            cy[i + 1] = sy[i]
        }
        return Labels(lab, n, size, cx, cy)
    }

    private fun pick(l: Labels, c: Int): BitSet {
        val b = BitSet(lowW * lowH)
        for (k in l.lab.indices) if (l.lab[k] == c) b.set(k)
        return b
    }

    /** In the next frame, the objects that overlap (or sit closest to) what was selected before. */
    private fun follow(prev: BitSet, l: Labels): BitSet? {
        if (l.n == 0) return null
        val ov = IntArray(l.n + 1)
        var k = prev.nextSetBit(0)
        var px = 0f
        var py = 0f
        var pc = 0
        while (k >= 0) {
            val c = l.lab[k]
            if (c > 0) ov[c]++
            px += k % lowW
            py += k / lowW
            pc++
            k = prev.nextSetBit(k + 1)
        }
        var best = 0
        for (c in 1..l.n) if (ov[c] > ov[best]) best = c
        val out = BitSet(lowW * lowH)
        if (best > 0 && ov[best] > 0) {
            val keep = BooleanArray(l.n + 1)
            for (c in 1..l.n) keep[c] = c == best || ov[c] >= 0.25f * l.size[c]
            for (i in l.lab.indices) if (keep[l.lab[i]]) out.set(i)
            return out
        }
        if (pc == 0) return null
        // Nothing overlaps: the object moved fast. Take the nearest one, if it is near enough.
        px /= pc
        py /= pc
        var near = 0
        var nd = (lowW * 0.15f) * (lowW * 0.15f)
        for (c in 1..l.n) {
            val dx = l.cx[c] - px
            val dy = l.cy[c] - py
            val d = dx * dx + dy * dy
            if (d < nd) {
                nd = d
                near = c
            }
        }
        return if (near > 0) pick(l, near) else null
    }

    /** The tapped object in every frame (null where it isn't in the picture). */
    fun track(t: MaskEdits.Tap): Array<BitSet?> {
        tracks[t]?.let { return it }
        val res = arrayOfNulls<BitSet>(count)
        val f = t.frame.coerceIn(0, count - 1)
        val l = labels(lowMask(f))
        val x = (t.x * lowW).toInt().coerceIn(0, lowW - 1)
        val y = (t.y * lowH).toInt().coerceIn(0, lowH - 1)
        var c = l.lab[y * lowW + x]
        if (c == 0) {
            // Tapped just off the object: take the nearest one within a small distance
            val r = lowW / 12
            var bd = Int.MAX_VALUE
            for (yy in max(0, y - r)..min(lowH - 1, y + r)) for (xx in max(0, x - r)..min(lowW - 1, x + r)) {
                val cc = l.lab[yy * lowW + xx]
                if (cc != 0) {
                    val d = (xx - x) * (xx - x) + (yy - y) * (yy - y)
                    if (d < bd) {
                        bd = d
                        c = cc
                    }
                }
            }
        }
        if (c != 0) {
            val seed = pick(l, c)
            res[f] = seed
            for (dir in intArrayOf(1, -1)) {
                var prev: BitSet = seed
                var i = f + dir
                var lost = 0
                while (i in 0 until count && lost < 15) {
                    val cur = follow(prev, labels(lowMask(i)))
                    res[i] = cur
                    if (cur != null) {
                        prev = cur
                        lost = 0
                    } else {
                        lost++
                    }
                    i += dir
                }
            }
        }
        tracks[t] = res
        return res
    }

    /** True when the tap would select something. */
    fun tapHits(t: MaskEdits.Tap): Boolean = track(t)[t.frame.coerceIn(0, count - 1)] != null

    fun forget(t: MaskEdits.Tap) {
        tracks.remove(t)
    }

    // ------------------------------------------------------------------ applying

    /** Keep/remove factors for frame i at small size, softened a little so edges stay smooth. */
    private fun tapFactors(i: Int, edits: MaskEdits): Pair<FloatArray?, FloatArray?> {
        val taps = edits.taps
        if (taps.isEmpty()) return null to null
        val n = lowW * lowH
        var keep: FloatArray? = null
        var remove: FloatArray? = null
        for (t in taps) {
            val sel = track(t)[i]
            if (t.keep) {
                if (keep == null) keep = FloatArray(n)
                sel?.let { s -> var k = s.nextSetBit(0); while (k >= 0) { keep[k] = 1f; k = s.nextSetBit(k + 1) } }
            } else {
                if (remove == null) remove = FloatArray(n)
                sel?.let { s -> var k = s.nextSetBit(0); while (k >= 0) { remove[k] = 1f; k = s.nextSetBit(k + 1) } }
            }
        }
        return keep?.let { soften(grow(it)) } to remove?.let { soften(grow(it)) }
    }

    private fun grow(a: FloatArray): FloatArray {
        val w = lowW
        val h = lowH
        val o = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                m = max(m, a[yy * w + xx])
            }
            o[y * w + x] = m
        }
        return o
    }

    private fun soften(a: FloatArray): FloatArray {
        val w = lowW
        val h = lowH
        val o = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var c = 0
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                s += a[yy * w + xx]
                c++
            }
            o[y * w + x] = s / c
        }
        return o
    }

    private var scratch: Bitmap? = null

    // Brush strokes on the whole video look the same on every frame, so each is drawn once and kept
    private val strokeCache = IdentityHashMap<MaskEdits.Stroke, ByteArray>()
    private var cacheW = 0
    private var cacheH = 0

    // Tap selections, read from their files when first needed
    private class RegionMasks(val masks: Array<BitSet?>, val w: Int, val h: Int)

    private val regionCache = HashMap<String, RegionMasks?>()
    private val motionCache = HashMap<String, Motion?>()

    fun putMotion(id: String, m: Motion) {
        motionCache[id] = m
    }

    private fun motionFor(id: String): Motion? {
        if (motionCache.containsKey(id)) return motionCache[id]
        val m = Motion.load(MaskEdits.motionFile(dir, id))
        motionCache[id] = m
        return m
    }

    /**
     * A stroke that follows the video: drawn where it was painted, then bent to where the grid of
     * tracked points has moved to in frame i.
     */
    private fun movedStroke(s: MaskEdits.Stroke, i: Int, w: Int, h: Int): ByteArray? {
        val m = motionFor(s.motion ?: return null) ?: return null
        val p0 = m.pos.getOrNull(m.seed) ?: return null
        val p1 = m.pos.getOrNull(i) ?: return null
        val src = strokeMask(MaskEdits.Stroke(s.add, s.radius, s.soft, -1, s.pts), w, h, s)
        if (i == m.seed) return src
        val gx = m.gx
        val gy = m.gy
        // Grid in the painted frame, in pixels
        val gx0 = p0[0] * w
        val gy0 = p0[1] * h
        val gx1 = p0[(gx - 1) * 2] * w
        val gy1 = p0[((gy - 1) * gx) * 2 + 1] * h
        val cw = max(1e-3f, (gx1 - gx0) / (gx - 1))
        val ch = max(1e-3f, (gy1 - gy0) / (gy - 1))
        val dx = FloatArray(gx * gy) { (p1[it * 2] - p0[it * 2]) * w }
        val dy = FloatArray(gx * gy) { (p1[it * 2 + 1] - p0[it * 2 + 1]) * h }
        var mnx = 0f; var mxx = 0f; var mny = 0f; var mxy = 0f
        for (k in dx.indices) {
            mnx = min(mnx, dx[k]); mxx = max(mxx, dx[k]); mny = min(mny, dy[k]); mxy = max(mxy, dy[k])
        }
        val box = MaskEdits.strokeBox(s, w.toFloat() / h)
        val ox0 = max(0, (box[0] * w + mnx).toInt() - 2)
        val ox1 = min(w - 1, (box[2] * w + mxx).toInt() + 2)
        val oy0 = max(0, (box[1] * h + mny).toInt() - 2)
        val oy1 = min(h - 1, (box[3] * h + mxy).toInt() + 2)
        val out = ByteArray(w * h)
        for (y in oy0..oy1) {
            val fy = ((y - gy0) / ch).coerceIn(0f, gy - 1.001f)
            val j = fy.toInt()
            val ty = fy - j
            for (x in ox0..ox1) {
                val fx = ((x - gx0) / cw).coerceIn(0f, gx - 1.001f)
                val ii = fx.toInt()
                val tx = fx - ii
                val k00 = j * gx + ii
                val k10 = k00 + 1
                val k01 = k00 + gx
                val k11 = k01 + 1
                val ux = (dx[k00] * (1 - tx) + dx[k10] * tx) * (1 - ty) + (dx[k01] * (1 - tx) + dx[k11] * tx) * ty
                val uy = (dy[k00] * (1 - tx) + dy[k10] * tx) * (1 - ty) + (dy[k01] * (1 - tx) + dy[k11] * tx) * ty
                val sx = (x - ux).roundToInt()
                val sy = (y - uy).roundToInt()
                if (sx in 0 until w && sy in 0 until h) out[y * w + x] = src[sy * w + sx]
            }
        }
        return out
    }

    fun resetBrush() {
        strokeCache.clear()
    }

    fun forgetRegion(id: String) {
        regionCache.remove(id)
    }

    /** Puts a just-made selection in the cache, so it isn't read back from its file. */
    fun putRegion(id: String, masks: Array<BitSet?>, w: Int, h: Int) {
        regionCache[id] = RegionMasks(masks, w, h)
    }

    private fun regionFor(id: String): RegionMasks? {
        if (regionCache.containsKey(id)) return regionCache[id]
        val l = RegionSelect.load(MaskEdits.regionFile(dir, id))
        val rm = l?.let { RegionMasks(it.first, it.second, it.third) }
        regionCache[id] = rm
        return rm
    }

    private fun rasterize(s: MaskEdits.Stroke, w: Int, h: Int): ByteArray {
        var b = scratch
        if (b == null || b.width != w || b.height != h) {
            b?.recycle()
            b = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            scratch = b
        }
        val c = Canvas(b)
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val r = s.radius * w
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = r * 2f * (1f - 0.5f * s.soft)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            if (s.soft > 0.01f) maskFilter = BlurMaskFilter(max(1f, r * s.soft), BlurMaskFilter.Blur.NORMAL)
        }
        val path = Path()
        path.moveTo(s.pts[0] * w, s.pts[1] * h)
        if (s.pts.size == 2) {
            path.lineTo(s.pts[0] * w + 0.1f, s.pts[1] * h)
        } else {
            var k = 2
            while (k + 1 < s.pts.size) {
                path.lineTo(s.pts[k] * w, s.pts[k + 1] * h)
                k += 2
            }
        }
        c.drawPath(path, p)
        // An ALPHA_8 row can be padded, so copy row by row
        val rb = b.rowBytes
        val buf = ByteBuffer.allocate(rb * h)
        b.copyPixelsToBuffer(buf)
        val raw = buf.array()
        if (rb == w) return raw
        val out = ByteArray(w * h)
        for (y in 0 until h) System.arraycopy(raw, y * rb, out, y * w, w)
        return out
    }

    private fun strokeMask(s: MaskEdits.Stroke, w: Int, h: Int, key: MaskEdits.Stroke = s): ByteArray {
        if (s.frame >= 0) return rasterize(s, w, h)
        if (w != cacheW || h != cacheH) {
            strokeCache.clear()
            cacheW = w
            cacheH = h
        }
        strokeCache[key]?.let { return it }
        val m = rasterize(s, w, h)
        if (strokeCache.size < 32) strokeCache[key] = m
        return m
    }

    /** A tap selection for frame i at full size, with smooth edges. Null where it has nothing. */
    private fun regionMask(rg: MaskEdits.Region, i: Int, w: Int, h: Int): FloatArray? {
        if (!rg.whole && rg.frame != i) return null
        val rm = regionFor(rg.id) ?: return null
        val m = rm.masks.getOrNull(i) ?: return null
        if (m.isEmpty) return null
        val lw = rm.w
        val lh = rm.h
        // Soften the small mask once (3×3 average), then sample it smoothly at full size
        val f = FloatArray(lw * lh)
        for (y in 0 until lh) for (x in 0 until lw) {
            var sum = 0
            var c = 0
            for (yy in max(0, y - 1)..min(lh - 1, y + 1)) for (xx in max(0, x - 1)..min(lw - 1, x + 1)) {
                if (m[yy * lw + xx]) sum++
                c++
            }
            f[y * lw + x] = sum.toFloat() / c
        }
        val out = FloatArray(w * h)
        val xi = IntArray(w)
        val xf = FloatArray(w)
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * lw / w - 0.5f).coerceIn(0f, lw - 1f)
            xi[x] = min(fx.toInt(), lw - 2).coerceAtLeast(0)
            xf[x] = fx - xi[x]
        }
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * lh / h - 0.5f).coerceIn(0f, lh - 1f)
            val y0 = min(fy.toInt(), lh - 2).coerceAtLeast(0)
            val ty = fy - y0
            val r0 = y0 * lw
            val r1 = r0 + lw
            for (x in 0 until w) {
                // Sharpen the soft edge a little so it isn't blurry at full size
                val v = bil(f, r0, r1, xi[x], xf[x], ty)
                val t = ((v - 0.25f) / 0.5f).coerceIn(0f, 1f)
                out[y * w + x] = t * t * (3f - 2f * t)
            }
        }
        return out
    }

    /** Deletes saved selections no edit uses any more. */
    fun cleanRegions(edits: MaskEdits) {
        val keep = (edits.regions.map { it.id + ".bin" } + edits.strokes.mapNotNull { it.motion?.let { m -> "$m.mot" } }).toSet()
        MaskEdits.regionDir(dir).listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    /** The detected alpha of frame i, 0..255, at full size. */
    fun detectedAlpha(i: Int): Triple<IntArray, Int, Int>? {
        val b = BitmapFactory.decodeFile(detectedFile(i).path) ?: return null
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        b.recycle()
        for (k in px.indices) px[k] = px[k] ushr 24
        return Triple(px, w, h)
    }

    private fun bil(arr: FloatArray, r0: Int, r1: Int, x0: Int, tx: Float, ty: Float): Float {
        val top = arr[r0 + x0] + (arr[r0 + x0 + 1] - arr[r0 + x0]) * tx
        val bot = arr[r1 + x0] + (arr[r1 + x0 + 1] - arr[r1 + x0]) * tx
        return top + (bot - top) * ty
    }

    /** Applies all edits to frame i's detected alpha (changed in place). */
    fun edit(i: Int, edits: MaskEdits, alpha: IntArray, w: Int, h: Int) {
        val (keep, remove) = tapFactors(i, edits)
        if (keep != null || remove != null) {
            // Sample the small factors at full size, smoothly
            val xi = IntArray(w)
            val xf = FloatArray(w)
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * lowW / w - 0.5f).coerceIn(0f, lowW - 1f)
                xi[x] = min(fx.toInt(), lowW - 2).coerceAtLeast(0)
                xf[x] = fx - xi[x]
            }
            for (y in 0 until h) {
                val fy = ((y + 0.5f) * lowH / h - 0.5f).coerceIn(0f, lowH - 1f)
                val y0 = min(fy.toInt(), lowH - 2).coerceAtLeast(0)
                val ty = fy - y0
                val r0 = y0 * lowW
                val r1 = r0 + lowW
                for (x in 0 until w) {
                    val k = y * w + x
                    var a = alpha[k].toFloat()
                    if (a <= 0f) continue
                    val x0 = xi[x]
                    val tx = xf[x]
                    if (keep != null) a *= bil(keep, r0, r1, x0, tx, ty).coerceIn(0f, 1f)
                    if (remove != null) a *= 1f - bil(remove, r0, r1, x0, tx, ty).coerceIn(0f, 1f)
                    alpha[k] = a.toInt().coerceIn(0, 255)
                }
            }
        }
        // Brush strokes and tap selections, in the order they were made:
        // painting in raises the subject, erasing lowers it, and later edits win
        if (edits.ops.none { it is MaskEdits.Stroke || it is MaskEdits.Region }) return
        val keepF = FloatArray(w * h) { 1f }
        val addF = FloatArray(w * h)
        var any = false
        for (op in edits.ops) {
            when (op) {
                is MaskEdits.Stroke -> {
                    if (op.frame >= 0 && op.frame != i) continue
                    val m = if (op.motion != null) (movedStroke(op, i, w, h) ?: continue) else strokeMask(op, w, h)
                    any = true
                    for (k in m.indices) {
                        val v = (m[k].toInt() and 0xFF) / 255f
                        if (v <= 0f) continue
                        if (op.add) {
                            addF[k] = max(addF[k], v)
                        } else {
                            keepF[k] *= 1f - v
                            addF[k] *= 1f - v
                        }
                    }
                }
                is MaskEdits.Region -> {
                    val m = regionMask(op, i, w, h) ?: continue
                    any = true
                    for (k in m.indices) {
                        val v = m[k]
                        if (v <= 0f) continue
                        if (op.add) {
                            addF[k] = max(addF[k], v)
                        } else {
                            keepF[k] *= 1f - v
                            addF[k] *= 1f - v
                        }
                    }
                }
            }
        }
        if (!any) return
        for (k in alpha.indices) {
            val a = max(alpha[k] / 255f * keepF[k], addF[k])
            alpha[k] = (a * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
    }

    /**
     * Writes the corrected subject for every frame, so the wallpaper (and the fill behind the
     * subject, which is worked out from it) uses the edits. Call off the main thread.
     */
    fun applyAll(edits: MaskEdits, onProgress: (Int) -> Unit): Boolean {
        resetBrush()
        val rowSum = DoubleArray(100)
        val rowN = IntArray(100)
        for (i in 0 until count) {
            val orig = origFile(i)
            if (!orig.exists()) {
                val fg = fgFile(i)
                if (!fg.exists() || !fg.renameTo(orig)) {
                    if (!fg.exists()) continue
                    fg.copyTo(orig, overwrite = true)
                }
            }
            val bg = BitmapFactory.decodeFile(bgFile(i).path) ?: continue
            val da = detectedAlpha(i)
            if (da == null) {
                bg.recycle()
                continue
            }
            val (alpha, w0, h0) = da
            var w = w0
            var h = h0
            var a = alpha
            val px = IntArray(bg.width * bg.height)
            bg.getPixels(px, 0, bg.width, 0, 0, bg.width, bg.height)
            if (bg.width != w || bg.height != h) {
                // Shouldn't happen, but keep the frame size if the two ever differ
                val sc = Bitmap.createScaledBitmap(
                    Bitmap.createBitmap(alpha.map { (it shl 24) }.toIntArray(), w, h, Bitmap.Config.ARGB_8888),
                    bg.width, bg.height, true
                )
                w = bg.width
                h = bg.height
                a = IntArray(w * h)
                sc.getPixels(a, 0, w, 0, 0, w, h)
                for (k in a.indices) a[k] = a[k] ushr 24
                sc.recycle()
            }
            bg.recycle()
            edit(i, edits, a, w, h)
            for (k in px.indices) px[k] = (a[k] shl 24) or (px[k] and 0x00FFFFFF)
            for (y in 0 until h) {
                var rs = 0
                val row = y * w
                for (x in 0 until w) rs += a[row + x]
                val b = y * 100 / h
                rowSum[b] += rs / (255.0 * w)
                rowN[b]++
            }
            val out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            val tmp = File(dir, String.format(Locale.US, "fg_%04d.tmp", i))
            FileOutputStream(tmp).use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            out.recycle()
            if (!tmp.renameTo(fgFile(i))) {
                tmp.copyTo(fgFile(i), overwrite = true)
                tmp.delete()
            }
            onProgress(i)
        }
        File(dir, "rows.txt").writeText(
            (0 until 100).joinToString(" ") {
                String.format(Locale.US, "%.3f", if (rowN[it] > 0) rowSum[it] / rowN[it] else 0.0)
            }
        )
        if (edits.ops.isEmpty()) MaskEdits.file(dir).delete() else MaskEdits.file(dir).writeText(edits.toJson())
        cleanRegions(edits)
        return true
    }
}

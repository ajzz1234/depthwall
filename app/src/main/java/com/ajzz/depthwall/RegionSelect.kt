package com.ajzz.depthwall

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.BitSet
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tap to select: finds the object under a tap and follows it through the video.
 *
 * Two ways to find it:
 *  - Object: Google's on-device object finder picks out each separate thing in the picture
 *    (people, pets, cars, products...). The tapped one is used.
 *  - Similar colour: grows outward from the tap over pixels of a similar colour, stopping at
 *    edges. Works for anything, such as sky, a mountain, fire or a wall.
 * Auto tries Object first and falls back to Similar colour.
 *
 * [range] 0..100: for Object it shrinks (below 50) or grows (above 50) the edge; for Similar
 * colour it is how different a colour may be and still count.
 *
 * Selections are kept at a small size ([w] × [h]) and smoothed when drawn at full size.
 */
open class RegionSelect(private val engine: MaskEngine) {
    val w = 320
    var h = 180
        private set

    private var segmenter: SubjectSegmenter? = null

    /** The AI tracker (EdgeTAM), used for method 3 once its model is downloaded. */
    var ai: EdgeTam? = null
    private var segFailed = false

    fun init() {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(engine.bgFile(0).path, o)
        if (o.outWidth > 0) h = max(16, (o.outHeight.toLong() * w / o.outWidth).toInt())
    }

    fun close() {
        try {
            ai?.close()
        } catch (e: Exception) {
        }
        try {
            segmenter?.close()
        } catch (e: Exception) {
        }
        segmenter = null
    }

    /** Result of a selection: the pixels, how it was found, and the colour it was grown from. */
    class Pick(val sel: BitSet, val method: Int, val ref: FloatArray)

    // ------------------------------------------------------------------ reading frames

    /** Frame i at the small size, lightly smoothed so noise doesn't break colour regions. */
    open fun small(i: Int): IntArray? {
        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        val b = BitmapFactory.decodeFile(engine.bgFile(i).path, opts) ?: return null
        val s = Bitmap.createScaledBitmap(b, w, h, true)
        val px = IntArray(w * h)
        s.getPixels(px, 0, w, 0, 0, w, h)
        if (s !== b) s.recycle()
        b.recycle()
        return px
    }

    private fun mediumBitmap(i: Int): Bitmap? {
        val b = BitmapFactory.decodeFile(engine.bgFile(i).path) ?: return null
        val tw = min(640, b.width)
        if (tw == b.width) return b
        val s = Bitmap.createScaledBitmap(b, tw, max(1, (b.height.toLong() * tw / b.width).toInt()), true)
        b.recycle()
        return s
    }

    // ------------------------------------------------------------------ object finder

    /** Every separate object Google's finder sees in frame i, at the small size. Null if it can't run. */
    fun objects(i: Int): List<BitSet>? {
        if (segFailed) return null
        val bmp = mediumBitmap(i) ?: return emptyList()
        try {
            val seg = segmenter ?: SubjectSegmentation.getClient(
                SubjectSegmenterOptions.Builder()
                    .enableMultipleSubjects(
                        SubjectSegmenterOptions.SubjectResultOptions.Builder().enableConfidenceMask().build()
                    )
                    .build()
            ).also { segmenter = it }
            val res = Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)))
            val iw = bmp.width
            val ih = bmp.height
            val out = ArrayList<BitSet>()
            for (s in res.subjects) {
                val m = s.confidenceMask ?: continue
                val sw = s.width
                val sh = s.height
                if (sw <= 0 || sh <= 0) continue
                val bs = BitSet(w * h)
                // Sample the object's mask at the centre of every small pixel it covers
                val x0 = (s.startX.toFloat() * w / iw).toInt().coerceIn(0, w - 1)
                val x1 = ((s.startX + sw).toFloat() * w / iw).toInt().coerceIn(0, w - 1)
                val y0 = (s.startY.toFloat() * h / ih).toInt().coerceIn(0, h - 1)
                val y1 = ((s.startY + sh).toFloat() * h / ih).toInt().coerceIn(0, h - 1)
                for (y in y0..y1) {
                    val sy = ((y + 0.5f) * ih / h).toInt() - s.startY
                    if (sy < 0 || sy >= sh) continue
                    for (x in x0..x1) {
                        val sx = ((x + 0.5f) * iw / w).toInt() - s.startX
                        if (sx < 0 || sx >= sw) continue
                        if (m.get(sy * sw + sx) >= 0.5f) bs.set(y * w + x)
                    }
                }
                if (!bs.isEmpty) out.add(bs)
            }
            return out
        } catch (e: Throwable) {
            // The finder isn't available on this phone (or its download failed). Use colour instead.
            segFailed = true
            return null
        } finally {
            bmp.recycle()
        }
    }

    // ------------------------------------------------------------------ colour regions

    private fun dist(p: Int, ref: FloatArray): Float {
        val dr = ((p shr 16) and 0xFF) - ref[0]
        val dg = ((p shr 8) and 0xFF) - ref[1]
        val db = (p and 0xFF) - ref[2]
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun dist(a: Int, b: Int): Float {
        val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
        val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return sqrt((dr * dr + dg * dg + db * db).toFloat())
    }

    fun tolerance(range: Int) = 10f + range * 1.1f

    /** Average colour in a small square around a point. */
    fun refAt(px: IntArray, x: Int, y: Int): FloatArray {
        var r = 0f
        var g = 0f
        var b = 0f
        var n = 0
        for (yy in max(0, y - 2)..min(h - 1, y + 2)) for (xx in max(0, x - 2)..min(w - 1, x + 2)) {
            val p = px[yy * w + xx]
            r += (p shr 16) and 0xFF
            g += (p shr 8) and 0xFF
            b += p and 0xFF
            n++
        }
        return floatArrayOf(r / n, g / n, b / n)
    }

    /**
     * Grows from [seeds] over pixels close to [ref], not crossing sharp colour edges, staying inside
     * [allowed] (if given). Holes are filled so highlights inside an object don't punch through.
     */
    fun grow(px: IntArray, seeds: BitSet, ref: FloatArray, tol: Float, allowed: IntArray?): BitSet {
        val sel = BitSet(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0
        val step = max(14f, tol * 0.55f)
        var k = seeds.nextSetBit(0)
        while (k >= 0) {
            if (dist(px[k], ref) <= tol && inside(k, allowed)) {
                sel.set(k)
                queue[tail++] = k
            }
            k = seeds.nextSetBit(k + 1)
        }
        while (head < tail) {
            val p = queue[head++]
            val x = p % w
            val y = p / w
            fun visit(q: Int) {
                if (!sel[q] && inside(q, allowed) && dist(px[q], ref) <= tol && dist(px[q], px[p]) <= step) {
                    sel.set(q)
                    queue[tail++] = q
                }
            }
            if (x > 0) visit(p - 1)
            if (x < w - 1) visit(p + 1)
            if (y > 0) visit(p - w)
            if (y < h - 1) visit(p + w)
        }
        return fillHoles(close(sel))
    }

    private fun inside(k: Int, box: IntArray?): Boolean {
        if (box == null) return true
        val x = k % w
        val y = k / w
        return x >= box[0] && x <= box[2] && y >= box[1] && y <= box[3]
    }

    // ------------------------------------------------------------------ shape tools

    fun dilate(a: BitSet, r: Int): BitSet {
        if (r <= 0) return a
        var cur = a
        repeat(r) {
            val o = cur.clone() as BitSet
            var k = cur.nextSetBit(0)
            while (k >= 0) {
                val x = k % w
                val y = k / w
                if (x > 0) o.set(k - 1)
                if (x < w - 1) o.set(k + 1)
                if (y > 0) o.set(k - w)
                if (y < h - 1) o.set(k + w)
                k = cur.nextSetBit(k + 1)
            }
            cur = o
        }
        return cur
    }

    fun erode(a: BitSet, r: Int): BitSet {
        if (r <= 0) return a
        var cur = a
        repeat(r) {
            val o = cur.clone() as BitSet
            var k = cur.nextSetBit(0)
            while (k >= 0) {
                val x = k % w
                val y = k / w
                if (x == 0 || x == w - 1 || y == 0 || y == h - 1 ||
                    !cur[k - 1] || !cur[k + 1] || !cur[k - w] || !cur[k + w]
                ) o.clear(k)
                k = cur.nextSetBit(k + 1)
            }
            cur = o
        }
        return cur
    }

    private fun close(a: BitSet) = erode(dilate(a, 1), 1)

    /**
     * Fills small areas fully surrounded by the selection (a highlight inside an object). Large
     * enclosed areas are left alone, so selecting a background doesn't swallow what sits on it.
     */
    private fun fillHoles(a: BitSet): BitSet {
        val total = a.cardinality()
        val maxHole = min(w * h / 50, total / 4)
        if (maxHole <= 0) return a
        val seen = a.clone() as BitSet
        val out = a.clone() as BitSet
        val queue = IntArray(w * h)
        var start = seen.nextClearBit(0)
        while (start < w * h) {
            // Collect one unselected area
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen.set(start)
            var border = false
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) border = true
                if (x > 0 && !seen[p - 1]) { seen.set(p - 1); queue[tail++] = p - 1 }
                if (x < w - 1 && !seen[p + 1]) { seen.set(p + 1); queue[tail++] = p + 1 }
                if (y > 0 && !seen[p - w]) { seen.set(p - w); queue[tail++] = p - w }
                if (y < h - 1 && !seen[p + w]) { seen.set(p + w); queue[tail++] = p + w }
            }
            if (!border && tail <= maxHole) for (q in 0 until tail) out.set(queue[q])
            start = seen.nextClearBit(start + 1)
        }
        return out
    }

    private fun adjust(sel: BitSet, range: Int): BitSet {
        val k = ((range - 50) / 10f).roundToInt()
        return if (k > 0) dilate(sel, k) else if (k < 0) erode(sel, -k) else sel
    }

    private fun bbox(a: BitSet, pad: Int): IntArray? {
        if (a.isEmpty) return null
        var x0 = w
        var y0 = h
        var x1 = 0
        var y1 = 0
        var k = a.nextSetBit(0)
        while (k >= 0) {
            val x = k % w
            val y = k / w
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
            k = a.nextSetBit(k + 1)
        }
        return intArrayOf(max(0, x0 - pad), max(0, y0 - pad), min(w - 1, x1 + pad), min(h - 1, y1 + pad))
    }

    // ------------------------------------------------------------------ selecting

    /**
     * Selects what is under (x, y) (0..1) in frame i. [method] 0 Auto, 1 Object, 2 Similar colour.
     * Returns null if nothing could be selected there.
     */
    fun select(i: Int, x: Float, y: Float, method: Int, range: Int): Pick? {
        if (method == 3) return ai?.select(i, x, y, range)
        val px = small(i) ?: return null
        val sx = (x * w).toInt().coerceIn(0, w - 1)
        val sy = (y * h).toInt().coerceIn(0, h - 1)
        val ref = refAt(px, sx, sy)
        if (method != 2) {
            val objs = objects(i)
            if (objs != null) {
                val k = sy * w + sx
                var hit = objs.firstOrNull { it[k] }
                if (hit == null) {
                    // Just off an object: take one within a few pixels
                    hit = objs.firstOrNull { o -> dilate(o, 4)[k] }
                }
                if (hit != null) return Pick(adjust(hit, range), 1, ref)
            }
            if (method == 1) return null
        }
        val seeds = BitSet(w * h).apply { set(sy * w + sx) }
        val sel = grow(px, seeds, ref, tolerance(range), null)
        return if (sel.cardinality() < 2) null else Pick(sel, 2, ref)
    }

    /** How much of [b]'s pixels lie in [a]. */
    private fun overlap(a: BitSet, b: BitSet): Int {
        val c = a.clone() as BitSet
        c.and(b)
        return c.cardinality()
    }

    private fun centroid(a: BitSet): FloatArray {
        var sx = 0f
        var sy = 0f
        var n = 0
        var k = a.nextSetBit(0)
        while (k >= 0) {
            sx += k % w
            sy += k / w
            n++
            k = a.nextSetBit(k + 1)
        }
        return if (n == 0) floatArrayOf(-1f, -1f) else floatArrayOf(sx / n, sy / n)
    }

    /** The selection in the next frame, following what was selected in [prev]. */
    private fun next(i: Int, prev: BitSet, pick: Pick, range: Int): BitSet? {
        if (pick.method == 1) {
            val objs = objects(i) ?: return null
            if (objs.isEmpty()) return null
            var best: BitSet? = null
            var bo = 0
            for (o in objs) {
                val ov = overlap(o, prev)
                if (ov > bo) {
                    bo = ov
                    best = o
                }
            }
            if (best == null) {
                // Moved too fast to overlap: take the nearest, if near enough
                val c = centroid(prev)
                var bd = (w * 0.15f) * (w * 0.15f)
                for (o in objs) {
                    val oc = centroid(o)
                    val d = (oc[0] - c[0]) * (oc[0] - c[0]) + (oc[1] - c[1]) * (oc[1] - c[1])
                    if (d < bd) {
                        bd = d
                        best = o
                    }
                }
            }
            return best?.let { adjust(it, range) }
        }
        val px = small(i) ?: return null
        // Start from where it was, allow it to move a little, use the colour picked at the tap
        val seeds = erode(prev, 1).let { if (it.isEmpty) prev else it }
        val box = bbox(prev, (w * 0.08f).toInt() + 2)
        val sel = grow(px, seeds, pick.ref, tolerance(range), box)
        return if (sel.isEmpty) null else sel
    }

    /**
     * Follows a selection made in [frame] through all frames. Returns one mask per frame
     * (null where the object isn't found). [onProgress] gets 0..100.
     */
    fun track(frame: Int, pick: Pick, range: Int, count: Int, cancelled: () -> Boolean, onProgress: (Int) -> Unit): Array<BitSet?> {
        if (pick.method == 3) {
            val a = ai
            if (a != null) return a.track(frame, pick.sel, range, count, cancelled, onProgress) ?: arrayOfNulls(count)
        }
        val out = arrayOfNulls<BitSet>(count)
        out[frame] = pick.sel
        var done = 1
        for (dir in intArrayOf(1, -1)) {
            var prev = pick.sel
            var i = frame + dir
            var lost = 0
            while (i in 0 until count) {
                if (cancelled()) return out
                val cur = if (lost < 12) next(i, prev, pick, range) else null
                out[i] = cur
                if (cur != null) {
                    prev = cur
                    lost = 0
                } else {
                    lost++
                }
                done++
                onProgress(done * 100 / count)
                i += dir
            }
        }
        return out
    }

    // ------------------------------------------------------------------ saving

    fun save(file: File, masks: Array<BitSet?>) {
        file.parentFile?.mkdirs()
        DataOutputStream(GZIPOutputStream(file.outputStream().buffered())).use { o ->
            o.writeInt(masks.size)
            o.writeInt(w)
            o.writeInt(h)
            for (m in masks) {
                val words = m?.toLongArray() ?: LongArray(0)
                o.writeInt(words.size)
                for (v in words) o.writeLong(v)
            }
        }
    }

    companion object {
        /** Reads saved masks. Returns the masks with their small width and height, or null. */
        fun load(file: File): Triple<Array<BitSet?>, Int, Int>? {
            if (!file.exists()) return null
            return try {
                DataInputStream(GZIPInputStream(file.inputStream().buffered())).use { inp ->
                    val n = inp.readInt()
                    val w = inp.readInt()
                    val h = inp.readInt()
                    val arr = arrayOfNulls<BitSet>(n)
                    for (i in 0 until n) {
                        val c = inp.readInt()
                        if (c > 0) arr[i] = BitSet.valueOf(LongArray(c) { inp.readLong() })
                    }
                    Triple(arr, w, h)
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}

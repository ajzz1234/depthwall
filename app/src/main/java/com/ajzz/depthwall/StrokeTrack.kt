package com.ajzz.depthwall

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * How a painted area moves through the video: a grid of points laid over the stroke on the frame
 * it was painted on, each followed from frame to frame. Positions are 0..1 of the frame size.
 */
class Motion(
    val seed: Int,
    val gx: Int,
    val gy: Int,
    val pos: Array<FloatArray?>   // per frame: x0, y0, x1, y1, ... for every grid point (null = not followed)
) {
    fun save(file: File) {
        file.parentFile?.mkdirs()
        DataOutputStream(GZIPOutputStream(file.outputStream().buffered())).use { o ->
            o.writeInt(seed)
            o.writeInt(gx)
            o.writeInt(gy)
            o.writeInt(pos.size)
            for (p in pos) {
                if (p == null) {
                    o.writeBoolean(false)
                } else {
                    o.writeBoolean(true)
                    for (v in p) o.writeFloat(v)
                }
            }
        }
    }

    companion object {
        fun load(file: File): Motion? {
            if (!file.exists()) return null
            return try {
                DataInputStream(GZIPInputStream(file.inputStream().buffered())).use { inp ->
                    val seed = inp.readInt()
                    val gx = inp.readInt()
                    val gy = inp.readInt()
                    val n = inp.readInt()
                    val pos = arrayOfNulls<FloatArray>(n)
                    for (i in 0 until n) {
                        if (inp.readBoolean()) pos[i] = FloatArray(gx * gy * 2) { inp.readFloat() }
                    }
                    Motion(seed, gx, gy, pos)
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}

/**
 * Follows a painted area through the video by matching small patches of the picture from one
 * frame to the next (like a simple optical-flow tracker). The whole area is matched first to get
 * its overall movement, then each grid point refines that locally, and points that disagree with
 * their neighbours are pulled back in line, so the shape bends with the object without tearing.
 */
class StrokeTrack(private val sel: RegionSelect) {
    private val w get() = sel.w
    private val h get() = sel.h

    // Brightness of each frame at the small size, kept while tracking
    private val luma = HashMap<Int, ByteArray>()

    private fun lumaOf(i: Int): ByteArray? {
        luma[i]?.let { return it }
        val px = sel.small(i) ?: return null
        val out = ByteArray(px.size)
        for (k in px.indices) {
            val p = px[k]
            out[k] = ((((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8).toByte()
        }
        if (luma.size > 48) luma.clear()
        luma[i] = out
        return out
    }

    fun clear() = luma.clear()

    private fun at(a: ByteArray, x: Int, y: Int): Int =
        a[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)].toInt() and 0xFF

    /** Difference between a patch of [a] around (ax, ay) and a patch of [b] around (bx, by). */
    private fun sad(a: ByteArray, ax: Int, ay: Int, b: ByteArray, bx: Int, by: Int, r: Int, step: Int): Int {
        var s = 0
        var dy = -r
        while (dy <= r) {
            var dx = -r
            while (dx <= r) {
                s += abs(at(a, ax + dx, ay + dy) - at(b, bx + dx, by + dy))
                dx += step
            }
            dy += step
        }
        return s
    }

    /** How much detail there is around a point. Flat areas (clear sky) can't be matched reliably. */
    private fun texture(a: ByteArray, x: Int, y: Int, r: Int): Int {
        var mn = 255
        var mx = 0
        for (dy in -r..r) for (dx in -r..r) {
            val v = at(a, x + dx, y + dy)
            if (v < mn) mn = v
            if (v > mx) mx = v
        }
        return mx - mn
    }

    /**
     * Follows the area inside [box] (x0, y0, x1, y1 in 0..1) painted on frame [seed].
     * Returns null if the frames can't be read.
     */
    fun track(seed: Int, box: FloatArray, count: Int, cancelled: () -> Boolean, onProgress: (Int) -> Unit): Motion? {
        val bx0 = (box[0] * w).coerceIn(0f, w - 1f)
        val by0 = (box[1] * h).coerceIn(0f, h - 1f)
        val bx1 = (box[2] * w).coerceIn(bx0 + 1f, w.toFloat())
        val by1 = (box[3] * h).coerceIn(by0 + 1f, h.toFloat())
        val bw = bx1 - bx0
        val bh = by1 - by0
        val spacing = max(5f, max(bw, bh) / 8f)
        val gx = min(10, max(2, ceil(bw / spacing).toInt() + 1))
        val gy = min(10, max(2, ceil(bh / spacing).toInt() + 1))
        val n = gx * gy
        val start = FloatArray(n * 2)
        for (j in 0 until gy) for (i in 0 until gx) {
            val k = (j * gx + i) * 2
            start[k] = bx0 + bw * i / (gx - 1)
            start[k + 1] = by0 + bh * j / (gy - 1)
        }
        val seedL = lumaOf(seed) ?: return null
        val strong = BooleanArray(n) { texture(seedL, start[it * 2].roundToInt(), start[it * 2 + 1].roundToInt(), 3) >= 12 }

        val px = arrayOfNulls<FloatArray>(count)
        px[seed] = start.copyOf()
        var done = 1
        val patch = 3
        for (dir in intArrayOf(1, -1)) {
            var prevI = seed
            var prev = start.copyOf()
            var i = seed + dir
            while (i in 0 until count) {
                if (cancelled()) return null
                val a = lumaOf(prevI) ?: break
                val b = lumaOf(i) ?: break
                // 1. Overall movement of the area: match the whole box (every other pixel)
                var cx = 0f
                var cy = 0f
                for (k in 0 until n) {
                    cx += prev[k * 2]
                    cy += prev[k * 2 + 1]
                }
                cx /= n
                cy /= n
                val half = max(3, (max(bw, bh) / 2f).toInt())
                var bestG = Int.MAX_VALUE
                var gdx = 0
                var gdy = 0
                val R = 8
                for (dy in -R..R) for (dx in -R..R) {
                    val s = sad(a, cx.toInt(), cy.toInt(), b, cx.toInt() + dx, cy.toInt() + dy, min(half, 24), 3) +
                        (abs(dx) + abs(dy)) * 2   // prefer small moves when it is unclear
                    if (s < bestG) {
                        bestG = s
                        gdx = dx
                        gdy = dy
                    }
                }
                // 2. Each point refines the overall move a little
                val cur = FloatArray(n * 2)
                val ddx = FloatArray(n)
                val ddy = FloatArray(n)
                for (k in 0 until n) {
                    val x = prev[k * 2].roundToInt()
                    val y = prev[k * 2 + 1].roundToInt()
                    var best = Int.MAX_VALUE
                    var bdx = gdx
                    var bdy = gdy
                    if (strong[k]) {
                        for (dy in -3..3) for (dx in -3..3) {
                            val tx = x + gdx + dx
                            val ty = y + gdy + dy
                            // Compare with the previous frame, and with the frame it was painted on to limit drift
                            val s = sad(a, x, y, b, tx, ty, patch, 1) * 2 +
                                sad(seedL, start[k * 2].roundToInt(), start[k * 2 + 1].roundToInt(), b, tx, ty, patch, 1) +
                                (abs(dx) + abs(dy)) * 6
                            if (s < best) {
                                best = s
                                bdx = gdx + dx
                                bdy = gdy + dy
                            }
                        }
                    }
                    ddx[k] = bdx.toFloat()
                    ddy[k] = bdy.toFloat()
                }
                // 3. Keep the grid smooth: each point moves halfway toward the middle of its neighbours
                for (k in 0 until n) {
                    val gi = k % gx
                    val gj = k / gx
                    val nx = ArrayList<Float>(9)
                    val ny = ArrayList<Float>(9)
                    for (j in max(0, gj - 1)..min(gy - 1, gj + 1)) for (ii in max(0, gi - 1)..min(gx - 1, gi + 1)) {
                        nx.add(ddx[j * gx + ii])
                        ny.add(ddy[j * gx + ii])
                    }
                    nx.sort()
                    ny.sort()
                    val mx = nx[nx.size / 2]
                    val my = ny[ny.size / 2]
                    val far = abs(ddx[k] - mx) + abs(ddy[k] - my) > 3f
                    val fx = if (far) mx else (ddx[k] + mx) / 2f
                    val fy = if (far) my else (ddy[k] + my) / 2f
                    cur[k * 2] = (prev[k * 2] + fx).coerceIn(-w * 0.5f, w * 1.5f)
                    cur[k * 2 + 1] = (prev[k * 2 + 1] + fy).coerceIn(-h * 0.5f, h * 1.5f)
                }
                px[i] = cur
                prev = cur
                prevI = i
                done++
                onProgress(done * 100 / count)
                i += dir
            }
        }
        // Store as 0..1 of the frame
        val pos = arrayOfNulls<FloatArray>(count)
        for (f in 0 until count) {
            val p = px[f] ?: continue
            pos[f] = FloatArray(p.size) { if (it % 2 == 0) p[it] / w else p[it] / h }
        }
        return Motion(seed, gx, gy, pos)
    }
}

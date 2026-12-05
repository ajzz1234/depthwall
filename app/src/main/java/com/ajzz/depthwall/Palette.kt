package com.ajzz.depthwall

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Three glow colours taken from the imported video, used for the app's gradient look. */
object Palette {
    val DEFAULT = intArrayOf(0xFF3B5BDB.toInt(), 0xFF9C36B5.toInt(), 0xFF12B886.toInt())

    fun load(p: SharedPreferences) = intArrayOf(
        p.getInt("pal0", DEFAULT[0]),
        p.getInt("pal1", DEFAULT[1]),
        p.getInt("pal2", DEFAULT[2])
    )

    fun save(p: SharedPreferences, c: IntArray) {
        p.edit().putInt("pal0", c[0]).putInt("pal1", c[1]).putInt("pal2", c[2]).apply()
    }

    /** Picks up to three distinct, vivid colours that dominate the picture. */
    fun fromBitmap(src: Bitmap): IntArray {
        val n = 24
        val small = Bitmap.createScaledBitmap(src, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)

        val weight = FloatArray(12)
        val sSum = FloatArray(12)
        val vSum = FloatArray(12)
        val hsv = FloatArray(3)
        for (c in px) {
            Color.colorToHSV(c, hsv)
            if (hsv[2] < 0.15f || hsv[1] < 0.12f) continue
            val wgt = hsv[1] * hsv[2]
            val b = (hsv[0] / 30f).toInt() % 12
            weight[b] += wgt
            sSum[b] += hsv[1] * wgt
            vSum[b] += hsv[2] * wgt
        }

        val chosen = ArrayList<Int>()
        for (b in (0 until 12).sortedByDescending { weight[it] }) {
            if (weight[b] <= 0f) break
            if (chosen.all { circ(it, b) >= 2 }) chosen.add(b)
            if (chosen.size == 3) break
        }
        if (chosen.isEmpty()) return DEFAULT.copyOf()

        fun colorOf(b: Int): Int {
            val wgt = max(weight[b], 1e-4f)
            val sat = (sSum[b] / wgt * 1.15f).coerceIn(0.55f, 0.95f)
            val v = (vSum[b] / wgt * 1.15f).coerceIn(0.6f, 0.95f)
            return Color.HSVToColor(floatArrayOf(b * 30f + 15f, sat, v))
        }

        val out = IntArray(3)
        for (i in 0 until 3) {
            out[i] = if (i < chosen.size) {
                colorOf(chosen[i])
            } else {
                val hue = (chosen[0] * 30f + 15f + 45f * i) % 360f
                Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.85f))
            }
        }
        return out
    }

    private fun circ(a: Int, b: Int): Int {
        val d = abs(a - b)
        return min(d, 12 - d)
    }
}

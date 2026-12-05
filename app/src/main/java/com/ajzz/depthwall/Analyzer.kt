package com.ajzz.depthwall

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Splits a video into subject and background, once, on the phone.
 *
 * For every sampled frame it writes two images:
 *  - bg_NNNN.jpg: the original frame, untouched
 *  - fg_NNNN.png: a copy of the frame with everything except the person transparent,
 *                 drawn on top of the original
 * It also writes rows.txt: how much of each screen row the person covers, which the app
 * uses to place the clock where the person isn't.
 */
class Analyzer(private val ctx: Context) {
    @Volatile
    var cancelled = false

    class Outcome(
        val error: String?,
        val frames: Int = 0,
        val subjectPct: Int = 0,
        val coveragePct: Int = 0,
        val failedPct: Int = 0,
        val fps: Int = 0
    )

    fun run(
        src: File, targetFps: Int, maxDim: Int, maxSeconds: Int, sensitivity: Int, kind: Int,
        onProgress: (Float, String) -> Unit
    ): Outcome {
        val mmr = MediaMetadataRetriever()
        // kind 0 = people only, 1 = any object (people, pets, cars, products and similar),
        // 2 = AI tracker: only the frames are prepared here; the subject is marked afterwards in the
        // editor and followed through the video by EdgeTAM (SAM 2)
        val anyObject = kind == 1
        val aiLater = kind == 2
        val segmenter = if (anyObject || aiLater) null else Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
        val objSegmenter = if (!anyObject) null else SubjectSegmentation.getClient(
            SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
        )
        val tmp = File(ctx.filesDir, "frames_tmp")
        try {
            mmr.setDataSource(src.absolutePath)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return Outcome("Couldn't read the video length.")
            var vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: return Outcome("Couldn't read the video size.")
            var vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: return Outcome("Couldn't read the video size.")
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) {
                val t = vw; vw = vh; vh = t
            }
            val scale = min(1f, maxDim.toFloat() / max(vw, vh))
            val fw = max(2, (vw * scale).roundToInt() and 1.inv())
            val fh = max(2, (vh * scale).roundToInt() and 1.inv())

            // Pull frames at the video's own rate, up to 30 a second. Playback fills the gaps.
            val frameCount = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toLongOrNull()
            val srcFps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull()
                ?: if (frameCount != null && durMs > 0) frameCount * 1000f / durMs else 30f
            val fps = min(min(targetFps, srcFps.roundToInt()), 30).coerceAtLeast(12)

            val useMs = min(durMs, maxSeconds * 1000L)
            val total = max(2, (useMs * fps / 1000L).toInt())

            tmp.deleteRecursively()
            tmp.mkdirs()

            var w = 0
            var h = 0
            var prev: FloatArray? = null
            var count = 0
            var withSubject = 0
            var degenerate = 0
            var covSum = 0.0
            val rowSum = DoubleArray(100)
            val rowN = IntArray(100)

            for (i in 0 until total) {
                if (cancelled) {
                    tmp.deleteRecursively()
                    return Outcome("Cancelled.")
                }
                onProgress(i / total.toFloat(), "Frame ${i + 1} of $total")

                val tUs = i * 1_000_000L / fps
                var frame = mmr.getScaledFrameAtTime(
                    tUs, MediaMetadataRetriever.OPTION_CLOSEST, fw, fh
                ) ?: break
                if (w == 0) {
                    if (rot != 0 && (frame.width > frame.height) != (fw > fh)) {
                        frame = rotate(frame, rot)
                    }
                    w = frame.width
                    h = frame.height
                } else if (frame.width != w || frame.height != h) {
                    frame = Bitmap.createScaledBitmap(frame, w, h, true)
                }

                // 1. Ask the model where the person is
                val image = InputImage.fromBitmap(frame, 0)
                val mw: Int
                val mh: Int
                val buf: java.nio.FloatBuffer
                if (aiLater) {
                    // No subject yet: it is marked afterwards
                    mw = frame.width
                    mh = frame.height
                    buf = java.nio.FloatBuffer.allocate(mw * mh)
                } else if (objSegmenter != null) {
                    val res = Tasks.await(objSegmenter.process(image))
                    val fb = res.foregroundConfidenceMask
                        ?: return Outcome("The object detector gave no result for a frame.")
                    mw = frame.width
                    mh = frame.height
                    buf = fb
                } else {
                    val mask = Tasks.await(segmenter!!.process(image))
                    mw = mask.width
                    mh = mask.height
                    mask.buffer.rewind()
                    buf = mask.buffer.asFloatBuffer()
                }
                buf.rewind()
                val rawIn = FloatArray(mw * mh)
                for (k in rawIn.indices) rawIn[k] = buf.get()
                val ww = w
                val hh = h
                val conf = if (mw == ww && mh == hh) rawIn else FloatArray(ww * hh) { idx ->
                    rawIn[(idx / ww * mh / hh) * mw + (idx % ww * mw / ww)]
                }

                // 2. Pick the cut-off between person and background for this frame
                val center = if (anyObject || aiLater) 0.5f else pickCenter(conf, w, h, sensitivity)
                val cur = FloatArray(w * h)
                for (k in cur.indices) cur[k] = smoothstep(conf[k], center)

                // If almost the whole frame still counts as the person, the detector failed
                // on this frame. Treat it as "no person" instead of a useless full-frame layer.
                var sum0 = 0f
                for (k in cur.indices) sum0 += cur[k]
                val bad = sum0 / cur.size > 0.9f
                if (bad) {
                    cur.fill(0f)
                    degenerate++
                }

                // Blend with the previous frame so the edge doesn't flicker
                val p = prev
                if (!bad && p != null) {
                    for (k in cur.indices) cur[k] = cur[k] * 0.65f + p[k] * 0.35f
                }
                prev = cur

                var sum = 0f
                val bytes = ByteArray(w * h)
                for (k in cur.indices) {
                    sum += cur[k]
                    bytes[k] = (cur[k] * 255f).toInt().coerceIn(0, 255).toByte()
                }
                val cover = sum / cur.size
                covSum += cover
                if (cover > 0.01f) withSubject++
                for (y in 0 until h) {
                    var rs = 0f
                    val row = y * w
                    for (x in 0 until w) rs += cur[row + x]
                    val b = y * 100 / h
                    rowSum[b] += (rs / w).toDouble()
                    rowN[b]++
                }

                val px = IntArray(w * h)
                frame.getPixels(px, 0, w, 0, 0, w, h)

                // 3. Subject copy: the frame's colours with the mask as transparency.
                // It is drawn on top of the untouched original video, so at rest the two line
                // up exactly and nothing looks cut out or blurred.
                val subPx = IntArray(w * h)
                for (k in px.indices) {
                    subPx[k] = ((bytes[k].toInt() and 0xFF) shl 24) or (px[k] and 0x00FFFFFF)
                }
                val sub = Bitmap.createBitmap(subPx, w, h, Bitmap.Config.ARGB_8888)

                FileOutputStream(File(tmp, String.format(Locale.US, "bg_%04d.jpg", i))).use {
                    frame.compress(Bitmap.CompressFormat.JPEG, 92, it)
                }
                FileOutputStream(File(tmp, String.format(Locale.US, "fg_%04d.png", i))).use {
                    sub.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                count++

                sub.recycle()
                frame.recycle()
            }

            if (count < 2) {
                tmp.deleteRecursively()
                return Outcome("Couldn't read frames from that video.")
            }
            File(tmp, "rows.txt").writeText(
                (0 until 100).joinToString(" ") {
                    String.format(Locale.US, "%.3f", if (rowN[it] > 0) rowSum[it] / rowN[it] else 0.0)
                }
            )
            File(tmp, "meta.txt").writeText("$count $fps $w $h")

            val dst = FrameStore.dir(ctx)
            dst.deleteRecursively()
            if (!tmp.renameTo(dst)) return Outcome("Couldn't save the analysed frames.")

            return Outcome(
                null, count,
                (100f * withSubject / count).roundToInt(),
                (100.0 * covSum / count).roundToInt(),
                (100f * degenerate / count).roundToInt(),
                fps
            )
        } catch (e: OutOfMemoryError) {
            tmp.deleteRecursively()
            return Outcome("Ran out of memory. Try the Fast quality setting.")
        } catch (e: Exception) {
            tmp.deleteRecursively()
            return Outcome("Analysis failed: ${e.message ?: "unknown error"}" + if (anyObject) ". Any-object mode needs internet the first time to download its model." else "")
        } finally {
            segmenter?.close()
            objSegmenter?.close()
            mmr.release()
        }
    }

    private fun smoothstep(v: Float, center: Float): Float {
        val t = ((v - (center - 0.08f)) / 0.16f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Where to cut between "person" and "background" on the model's 0..1 confidence.
     * mode 0 = automatic, 1 = strict, 2 = very strict.
     * If the background itself scores high (the usual reason the whole frame turns green),
     * the cut-off is raised above the background level, measured along the top and sides.
     */
    private fun pickCenter(c: FloatArray, w: Int, h: Int, mode: Int): Float {
        var center = when (mode) {
            1 -> 0.80f
            2 -> 0.95f
            else -> otsu(c)
        }
        var s = 0f
        var n = 0
        val top = max(1, h * 4 / 100)
        for (y in 0 until top) for (x in 0 until w) {
            s += c[y * w + x]; n++
        }
        val side = max(1, w * 3 / 100)
        for (y in top until h * 6 / 10) for (x in 0 until side) {
            s += c[y * w + x] + c[y * w + (w - 1 - x)]; n += 2
        }
        val baseline = if (n > 0) s / n else 0f
        if (baseline > center - 0.1f) center = min(0.985f, baseline + 0.1f)
        return center
    }

    /** Picks the cut-off that best separates the confidence values into two groups. */
    private fun otsu(c: FloatArray): Float {
        val hist = IntArray(32)
        var total = 0
        var i = 0
        while (i < c.size) {
            hist[(c[i] * 31.999f).toInt().coerceIn(0, 31)]++
            total++
            i += 4
        }
        var sumAll = 0.0
        for (b in 0 until 32) sumAll += b * hist[b].toDouble()
        var wB = 0.0
        var sumB = 0.0
        var best = 0.0
        var bestT = 16
        for (t in 0 until 32) {
            wB += hist[t]
            if (wB == 0.0) continue
            val wF = total - wB
            if (wF == 0.0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > best) {
                best = between
                bestT = t
            }
        }
        return ((bestT + 1) / 32f).coerceIn(0.3f, 0.7f)
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }
}

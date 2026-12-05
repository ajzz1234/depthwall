package com.ajzz.depthwall

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The "AI tracker": Meta's EdgeTAM (the phone-sized SAM 2, Apache-2.0), run as a real video tracker on
 * the phone with ONNX Runtime.
 *
 * Unlike asking the model about each frame separately, this keeps SAM 2's memory: the object as you
 * marked it on the first frame, plus its last six frames, are encoded into a memory bank, and every new
 * frame is matched against that memory ("memory attention") before its outline is decoded. That is
 * what lets it stay on the same object instead of jumping to other things.
 *
 * Model files: the four-graph video export jax-image-tools/edgetam-video-onnx (vision encoder, mask
 * decoder, memory attention, memory encoder), downloaded once. How the graphs are chained follows
 * jutsuhq/edgetam-onnx (MIT), which checked this pipeline against the PyTorch model (mean mask IoU
 * 0.97 to 0.998). Its two learned constants ship in assets/edgetam_constants.json.
 *
 * The object is always started from a mask (what was painted, or what a tap selected), so it follows
 * exactly that shape. Masks come out at [RegionSelect]'s small size.
 */
class EdgeTam(
    private val filesDir: File,
    private val sel: RegionSelect,
    private val engine: MaskEngine,
    private val constants: () -> InputStream
) {
    private val rev = "8ca3d3e4169938e65b552cdf14542fde25e8badb"
    private val base = "https://huggingface.co/jax-image-tools/edgetam-video-onnx/resolve/$rev/"
    private val names = listOf("vision_encoder.onnx", "mask_decoder.onnx", "memory_attention.onnx", "memory_encoder.onnx")

    val dir = File(filesDir, "models/edgetam-video")
    private val done = File(dir, "complete-$rev")

    /** Roughly, for the download question. */
    val totalMb = 60

    fun installed(): Boolean = done.exists() && names.all { File(dir, it).length() > 0 }

    /** Downloads the model. [onProgress] gets 0..100. Returns an error message, or null when done. */
    fun download(cancelled: () -> Boolean, onProgress: (Int) -> Unit): String? {
        dir.mkdirs()
        // Older image-only files from the previous version are no longer used
        File(filesDir, "models/edgetam").deleteRecursively()
        for ((n, name) in names.withIndex()) {
            val dst = File(dir, name)
            val tmp = File(dir, "$name.part")
            try {
                var url = java.net.URI(base + name).toURL()
                var conn: HttpURLConnection
                var hops = 0
                while (true) {
                    conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20_000
                    conn.readTimeout = 30_000
                    val code = conn.responseCode
                    if (code in 300..399 && hops < 6) {
                        val loc = conn.getHeaderField("Location") ?: break
                        url = url.toURI().resolve(loc).toURL()
                        conn.disconnect()
                        hops++
                        continue
                    }
                    if (code != 200) return "The download failed (error $code). Check your internet and try again."
                    break
                }
                val expected = conn.contentLengthLong
                if (expected > 0 && dst.length() == expected) {
                    conn.disconnect()
                    continue
                }
                var got = 0L
                conn.inputStream.use { inp ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled()) return "Cancelled."
                            val k = inp.read(buf)
                            if (k < 0) break
                            out.write(buf, 0, k)
                            got += k
                            val part = if (expected > 0) got.toFloat() / expected else 0.5f
                            onProgress(((n + part) * 100 / names.size).toInt())
                        }
                    }
                }
                conn.disconnect()
                if (got == 0L || (expected > 0 && got != expected)) {
                    tmp.delete()
                    return "The downloaded file was incomplete. Try again."
                }
                dst.delete()
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            } catch (e: Exception) {
                tmp.delete()
                return "The download failed. Check your internet and try again."
            }
        }
        done.writeText(rev)
        return null
    }

    // ------------------------------------------------------------------ the model

    private val S = 1024
    private val MEM = 64
    private val BLOCK = 512           // memory tokens per frame
    private val RECENT = 6            // recent frames kept besides the first
    private val SEED_ROW = 6          // temporal row of the first frame's memory

    private var env: OrtEnvironment? = null
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null
    private var attention: OrtSession? = null
    private var memEncoder: OrtSession? = null
    private var noMemory = FloatArray(0)      // 256
    private var temporal = FloatArray(0)      // 7 × 64
    private var pos2Seq: FloatArray? = null   // the image positions in sequence layout, same every frame

    private fun open() {
        if (encoder != null) return
        val j = JSONObject(constants().bufferedReader().use { it.readText() })
        val nm = j.getJSONArray("no_memory_embedding")
        noMemory = FloatArray(nm.length()) { nm.getDouble(it).toFloat() }
        val tp = j.getJSONArray("memory_temporal_positional_encoding")
        temporal = FloatArray(7 * MEM)
        for (r in 0 until 7) {
            val row = tp.getJSONArray(r)
            for (c in 0 until MEM) temporal[r * MEM + c] = row.getDouble(c).toFloat()
        }
        val e = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        env = e
        encoder = e.createSession(File(dir, "vision_encoder.onnx").path, opts)
        decoder = e.createSession(File(dir, "mask_decoder.onnx").path, opts)
        attention = e.createSession(File(dir, "memory_attention.onnx").path, opts)
        memEncoder = e.createSession(File(dir, "memory_encoder.onnx").path, opts)
    }

    fun close() {
        try {
            encoder?.close(); decoder?.close(); attention?.close(); memEncoder?.close()
        } catch (e: Exception) {
        }
        encoder = null
        decoder = null
        attention = null
        memEncoder = null
        pos2Seq = null
        cachedFrame = -1
        cached = null
    }

    private fun f32(a: FloatArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env!!, FloatBuffer.wrap(a), shape)

    private fun outFloats(r: OrtSession.Result, name: String): FloatArray {
        val v = r.get(name).orElse(null) as? OnnxTensor ?: error("no output $name")
        val fb = v.floatBuffer ?: error("output $name is not float")
        val a = FloatArray(fb.remaining())
        fb.get(a)
        return a
    }

    /** One frame through the image encoder. */
    private class Frame(val feats0: FloatArray, val feats1: FloatArray, val feats2: FloatArray)

    private var cachedFrame = -1
    private var cached: Frame? = null

    private fun encode(i: Int): Frame? {
        if (i == cachedFrame) cached?.let { return it }
        open()
        val src = BitmapFactory.decodeFile(engine.bgFile(i).path) ?: return null
        val b = Bitmap.createScaledBitmap(src, S, S, true)
        if (b !== src) src.recycle()
        val px = IntArray(S * S)
        b.getPixels(px, 0, S, 0, 0, S, S)
        b.recycle()
        val plane = S * S
        val arr = FloatArray(3 * plane)
        for (k in 0 until plane) {
            val p = px[k]
            arr[k] = (((p shr 16) and 0xFF) / 255f - 0.485f) / 0.229f
            arr[plane + k] = (((p shr 8) and 0xFF) / 255f - 0.456f) / 0.224f
            arr[2 * plane + k] = ((p and 0xFF) / 255f - 0.406f) / 0.225f
        }
        val enc = encoder!!
        val fr = f32(arr, 1, 3, S.toLong(), S.toLong()).use { input ->
            enc.run(mapOf(enc.inputNames.first() to input)).use { r ->
                if (pos2Seq == null) pos2Seq = toSequence(outFloats(r, "pos2"))
                Frame(outFloats(r, "feats0"), outFloats(r, "feats1"), outFloats(r, "feats2"))
            }
        }
        cachedFrame = i
        cached = fr
        return fr
    }

    /** [1, 256, 64, 64] → [4096, 1, 256]. */
    private fun toSequence(map: FloatArray): FloatArray {
        val out = FloatArray(4096 * 256)
        for (c in 0 until 256) for (t in 0 until 4096) out[t * 256 + c] = map[c * 4096 + t]
        return out
    }

    /** 4096 tokens of 256 → [1, 256, 64, 64]. */
    private fun toMap(tokens: FloatArray): FloatArray {
        val out = FloatArray(256 * 4096)
        for (t in 0 until 4096) for (c in 0 until 256) out[c * 4096 + t] = tokens[t * 256 + c]
        return out
    }

    private class Decoded(val logits: FloatArray, val score: Float, val pointer: FloatArray)

    /** The mask decoder: points in 1024² space, labels 1 = on the object, -1 = none. */
    private fun decode(fr: Frame, feats2: FloatArray, points: FloatArray, labels: IntArray): Decoded {
        val e = env!!
        val dec = decoder!!
        val n = labels.size.toLong()
        val made = ArrayList<OnnxTensor>()
        val feeds = HashMap<String, OnnxTensor>()
        fun put(name: String, t: OnnxTensor) {
            made.add(t)
            feeds[name] = t
        }
        put("feats0", f32(fr.feats0, 1, 32, 256, 256))
        put("feats1", f32(fr.feats1, 1, 64, 128, 128))
        put("feats2", f32(feats2, 1, 256, 64, 64))
        put("input_points", f32(points, 1, 1, n, 2))
        // The labels' number type differs between exports; use whatever this one asks for
        val labelType = (dec.inputInfo["input_labels"]?.info as? TensorInfo)?.type
        put(
            "input_labels",
            when (labelType) {
                OnnxJavaType.INT64 -> OnnxTensor.createTensor(e, LongBuffer.wrap(LongArray(labels.size) { labels[it].toLong() }), longArrayOf(1, 1, n))
                OnnxJavaType.FLOAT -> OnnxTensor.createTensor(e, FloatBuffer.wrap(FloatArray(labels.size) { labels[it].toFloat() }), longArrayOf(1, 1, n))
                else -> OnnxTensor.createTensor(e, IntBuffer.wrap(labels), longArrayOf(1, 1, n))
            }
        )
        try {
            dec.run(feeds).use { r ->
                return Decoded(outFloats(r, "high_res_masks"), outFloats(r, "object_score_logits")[0], outFloats(r, "object_pointer"))
            }
        } finally {
            made.forEach { it.close() }
        }
    }

    /** The memory encoder: this frame's features and mask → 512 memory tokens (and their positions). */
    private fun remember(fr: Frame, maskLogits: FloatArray, fromUser: Boolean): Pair<FloatArray, FloatArray> {
        val e = env!!
        val m = memEncoder!!
        val made = listOf(
            f32(fr.feats2, 1, 256, 64, 64),
            f32(maskLogits, 1, 1, S.toLong(), S.toLong()),
            OnnxTensor.createTensor(e, booleanArrayOf(fromUser))
        )
        try {
            val feeds = mapOf("vision_features" to made[0], "pred_masks_high_res" to made[1], "is_mask_from_pts" to made[2])
            m.run(feeds).use { r -> return outFloats(r, "memory_tokens") to outFloats(r, "memory_pos_enc") }
        } finally {
            made.forEach { it.close() }
        }
    }

    // ------------------------------------------------------------------ masks

    /** A small mask (at [RegionSelect]'s size) as 1024² logits: +10 inside, -10 outside, smooth edge. */
    fun toLogits(m: BitSet): FloatArray {
        val w = sel.w
        val h = sel.h
        val out = FloatArray(S * S)
        for (y in 0 until S) {
            val fy = ((y + 0.5f) * h / S - 0.5f).coerceIn(0f, h - 1.001f)
            val y0 = fy.toInt()
            val ty = fy - y0
            for (x in 0 until S) {
                val fx = ((x + 0.5f) * w / S - 0.5f).coerceIn(0f, w - 1.001f)
                val x0 = fx.toInt()
                val tx = fx - x0
                val k = y0 * w + x0
                val v00 = if (m[k]) 1f else 0f
                val v10 = if (m[k + 1]) 1f else 0f
                val v01 = if (m[k + w]) 1f else 0f
                val v11 = if (m[k + w + 1]) 1f else 0f
                val a = (v00 * (1 - tx) + v10 * tx) * (1 - ty) + (v01 * (1 - tx) + v11 * tx) * ty
                out[y * S + x] = ((a - 0.5f) * 40f).coerceIn(-10f, 10f)
            }
        }
        return out
    }

    /** 1024² logits → a mask at [RegionSelect]'s size, cut at [thr]. */
    fun toSmall(logits: FloatArray, thr: Float): BitSet {
        val w = sel.w
        val h = sel.h
        val bs = BitSet(w * h)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * S / h - 0.5f).coerceIn(0f, S - 1.001f)
            val y0 = fy.toInt()
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * S / w - 0.5f).coerceIn(0f, S - 1.001f)
                val x0 = fx.toInt()
                val tx = fx - x0
                val k = y0 * S + x0
                val v = (logits[k] * (1 - tx) + logits[k + 1] * tx) * (1 - ty) +
                    (logits[k + S] * (1 - tx) + logits[k + S + 1] * tx) * ty
                if (v > thr) bs.set(y * w + x)
            }
        }
        return bs
    }

    /** Range 50 cuts at 0; higher takes in more of the soft edge, lower less. */
    private fun threshold(range: Int) = (50 - range) / 12.5f

    /** A point well inside a mask (in 1024² space), for prompting the decoder. */
    fun innerPoint(m: BitSet): FloatArray? {
        val w = sel.w
        val h = sel.h
        var cur = m
        var last = m
        for (step in 0 until 40) {
            val o = cur.clone() as BitSet
            var k = cur.nextSetBit(0)
            while (k >= 0) {
                val x = k % w
                val y = k / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1 || !cur[k - 1] || !cur[k + 1] || !cur[k - w] || !cur[k + w]) o.clear(k)
                k = cur.nextSetBit(k + 1)
            }
            if (o.isEmpty) break
            last = o
            cur = o
        }
        val k = last.nextSetBit(0)
        if (k < 0) return null
        return floatArrayOf((k % w + 0.5f) / w * S, (k / w + 0.5f) / h * S)
    }

    // ------------------------------------------------------------------ selecting

    /** Finds the object under a tap (x, y in 0..1) in frame i. */
    fun select(i: Int, x: Float, y: Float, range: Int): RegionSelect.Pick? {
        if (!installed()) return null
        val fr = encode(i) ?: return null
        val seedMap = FloatArray(fr.feats2.size) { fr.feats2[it] + noMemory[it / 4096] }
        val d = decode(fr, seedMap, floatArrayOf(x * S, y * S), intArrayOf(1))
        val m = toSmall(d.logits, threshold(range))
        if (m.cardinality() < 2) return null
        val px = sel.small(i) ?: return null
        val sx = (x * sel.w).toInt().coerceIn(0, sel.w - 1)
        val sy = (y * sel.h).toInt().coerceIn(0, sel.h - 1)
        return RegionSelect.Pick(m, 3, sel.refAt(px, sx, sy))
    }

    /** A brush stroke (points in 0..1, radius as part of the width) drawn into a small mask. */
    fun strokeToMask(pts: FloatArray, radius: Float): BitSet {
        val w = sel.w
        val h = sel.h
        val bs = BitSet(w * h)
        val r = max(1f, radius * w)
        fun dot(cx: Float, cy: Float) {
            val x0 = max(0, (cx - r).toInt())
            val x1 = min(w - 1, (cx + r).toInt() + 1)
            val y0 = max(0, (cy - r).toInt())
            val y1 = min(h - 1, (cy + r).toInt() + 1)
            for (y in y0..y1) for (x in x0..x1) {
                val dx = x + 0.5f - cx
                val dy = y + 0.5f - cy
                if (dx * dx + dy * dy <= r * r) bs.set(y * w + x)
            }
        }
        var px = pts[0] * w
        var py = pts[1] * h
        dot(px, py)
        var k = 2
        while (k + 1 < pts.size) {
            val nx = pts[k] * w
            val ny = pts[k + 1] * h
            val steps = max(1, ((abs(nx - px) + abs(ny - py)) / max(1f, r * 0.5f)).toInt())
            for (s in 1..steps) dot(px + (nx - px) * s / steps, py + (ny - py) * s / steps)
            px = nx
            py = ny
            k += 2
        }
        return bs
    }

    /**
     * What a painted area starts the tracking from: exactly what was painted. The tracker remembers
     * that shape and follows it, rather than swapping it for an outline of its own.
     */
    fun fromMask(i: Int, painted: BitSet): BitSet? = if (painted.isEmpty || !installed()) null else painted

    // ------------------------------------------------------------------ following it

    /** How many frames the last [track] call found the object missing in. */
    var lastFallbacks = 0
        private set

    /** One object's memory while it is followed in one direction. */
    private class Bank(val seedTokens: FloatArray, val seedPointer: FloatArray, val latentPos: FloatArray) {
        val recentTokens = ArrayDeque<FloatArray>()     // newest first
        val pointers = ArrayDeque<FloatArray>()         // newest first
    }

    /**
     * Follows [seedMask] (marked on [frame]) through the video with the model's memory. Returns one mask
     * per frame (null where the object isn't in view), or null if cancelled.
     */
    fun track(
        frame: Int, seedMask: BitSet, range: Int, count: Int,
        cancelled: () -> Boolean, onProgress: (Int) -> Unit
    ): Array<BitSet?>? {
        if (!installed()) return null
        open()
        val out = arrayOfNulls<BitSet>(count)
        out[frame] = seedMask
        val thr = threshold(range)
        val pointerRing = max(1, min(count, 16) - 1)
        val seedLogits = toLogits(seedMask)
        val seedPoint = innerPoint(seedMask) ?: return out
        var missing = 0
        var done = 1
        for (dir in intArrayOf(1, -1)) {
            if (frame + dir !in 0 until count) continue
            // Start the memory from the marked frame: its exact mask, and a pointer from a click inside it
            val sf = encode(frame) ?: return out
            val seedMap = FloatArray(sf.feats2.size) { sf.feats2[it] + noMemory[it / 4096] }
            val sd = decode(sf, seedMap, seedPoint, intArrayOf(1))
            val (tok, pos) = remember(sf, seedLogits, true)
            val bank = Bank(tok, sd.pointer, pos)
            var t = 0
            var i = frame + dir
            while (i in 0 until count) {
                if (cancelled()) return null
                t++
                val fr = encode(i) ?: break
                val conditioned = attend(fr, bank, t, pointerRing)
                val d = decode(fr, conditioned, floatArrayOf(0f, 0f), intArrayOf(-1))
                val m = if (d.score > 0f) toSmall(d.logits, thr) else null
                out[i] = if (m != null && !m.isEmpty) m else null
                if (out[i] == null) missing++
                // Remember this frame too, so the tracker keeps up as the object changes
                val (mt, _) = remember(fr, d.logits, false)
                bank.recentTokens.addFirst(mt)
                while (bank.recentTokens.size > RECENT) bank.recentTokens.removeLast()
                bank.pointers.addFirst(d.pointer)
                while (bank.pointers.size > pointerRing) bank.pointers.removeLast()
                done++
                onProgress(done * 100 / count)
                i += dir
            }
        }
        lastFallbacks = missing
        cachedFrame = -1
        cached = null
        return out
    }

    /** Memory attention: this frame's features matched against the memory bank. */
    private fun attend(fr: Frame, bank: Bank, t: Int, pointerRing: Int): FloatArray {
        val recent = min(t - 1, min(RECENT, bank.recentTokens.size))
        val nBlocks = 1 + recent
        val spatial = FloatArray(nBlocks * BLOCK * MEM)
        val spatialPos = FloatArray(nBlocks * BLOCK * MEM)
        fun putBlock(slot: Int, tokens: FloatArray, row: Int) {
            val off = slot * BLOCK * MEM
            System.arraycopy(tokens, 0, spatial, off, BLOCK * MEM)
            for (k in 0 until BLOCK) for (c in 0 until MEM) {
                spatialPos[off + k * MEM + c] = bank.latentPos[k * MEM + c] + temporal[row * MEM + c]
            }
        }
        putBlock(0, bank.seedTokens, SEED_ROW)
        // The frame k back gets temporal row k − 1
        for (k in 1..recent) putBlock(k, bank.recentTokens[k - 1], k - 1)

        val nPointers = 1 + min(t - 1, min(pointerRing, bank.pointers.size))
        val pointers = FloatArray(nPointers * 256)
        System.arraycopy(bank.seedPointer, 0, pointers, 0, 256)
        for (k in 1 until nPointers) System.arraycopy(bank.pointers[k - 1], 0, pointers, k * 256, 256)
        // Pointer positions are all zero in this model
        val pointerPos = FloatArray(nPointers * 256)

        val seq = toSequence(fr.feats2)
        val made = listOf(
            f32(seq, 4096, 1, 256),
            f32(pos2Seq!!, 4096, 1, 256),
            f32(spatial, (nBlocks * BLOCK).toLong(), 1, MEM.toLong()),
            f32(spatialPos, (nBlocks * BLOCK).toLong(), 1, MEM.toLong()),
            f32(pointers, (nPointers * 4).toLong(), 1, MEM.toLong()),
            f32(pointerPos, (nPointers * 4).toLong(), 1, MEM.toLong())
        )
        try {
            val feeds = mapOf(
                "current_vision_features" to made[0],
                "current_vision_position_embeddings" to made[1],
                "spatial_memory" to made[2],
                "spatial_memory_position_embeddings" to made[3],
                "pointer_memory" to made[4],
                "pointer_memory_position_embeddings" to made[5]
            )
            attention!!.run(feeds).use { r -> return toMap(outFloats(r, "conditioned_features")) }
        } finally {
            made.forEach { it.close() }
        }
    }
}

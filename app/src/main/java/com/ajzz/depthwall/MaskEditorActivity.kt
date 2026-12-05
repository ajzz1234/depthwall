package com.ajzz.depthwall

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import java.io.File
import java.util.BitSet
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Lets the person correct the detected subject: paint it in, erase it, or tap an object to keep
 * only it or to remove it. Applying writes the corrected frames; the wallpaper then rebuilds the
 * fill behind the subject from them.
 */
class MaskEditorActivity : AppCompatActivity() {
    private lateinit var engine: MaskEngine
    private var edits = MaskEdits()
    private var savedJson = ""
    private var count = 0
    private var cur = 0
    private var tool = 0          // 0 paint in, 1 erase, 2 tap select
    private var startAi = false   // opened straight after an AI tracker analysis
    private lateinit var selector: RegionSelect
    private var pending: RegionSelect.Pick? = null
    private var pendingFrame = -1
    private var pendingX = 0f
    private var pendingY = 0f
    private var selMethod = 0     // 0 auto, 1 object, 2 similar colour
    private var selRange = 50
    private var selGen = 0
    private lateinit var brushPanel: LinearLayout
    private lateinit var tapPanel: LinearLayout
    private lateinit var selStatus: TextView
    private var scope = 0         // 0 whole video, follows motion; 1 whole video, fixed; 2 this frame only
    private val thisFrameOnly get() = scope == 2
    private lateinit var strokeTrack: StrokeTrack
    private lateinit var aiTracker: EdgeTam
    private var sizePct = 4
    private var softPct = 30
    private var brushFollow = 0   // 0 picture motion, 1 AI tracker

    // Strokes painted with "follow it", shown on their frame only until "Track through video" is pressed
    private val waiting = ArrayList<MaskEdits.Stroke>()
    private var waitingFrame = -1
    private lateinit var waitBar: LinearLayout
    private lateinit var waitText: TextView
    private var showMode = 0      // 0 highlight subject, 1 subject only, 2 original

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "depthwall-mask") }
    private var gen = 0
    private var busy = false

    private lateinit var canvasView: MaskCanvas
    private lateinit var hint: TextView
    private lateinit var frameTv: TextView
    private var accent = 0xFF7A8CFF.toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = Prefs.get(this)
        accent = Palette.load(prefs)[0]

        val dir = FrameStore.dir(this)
        count = try {
            File(dir, "meta.txt").readText().trim().split(" ")[0].toInt()
        } catch (e: Exception) {
            0
        }
        if (count < 2) {
            Toast.makeText(this, "Analyze a video first.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        engine = MaskEngine(dir, count)
        selector = RegionSelect(engine)
        strokeTrack = StrokeTrack(selector)
        aiTracker = EdgeTam(filesDir, selector, engine) { assets.open("edgetam_constants.json") }
        selector.ai = aiTracker
        edits = MaskEdits.load(dir)
        savedJson = edits.toJson()

        startAi = intent.getBooleanExtra("start_ai", false)
        if (startAi) {
            tool = 2
            selMethod = 3
        }
        buildUi()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave()
        })

        hint.text = "Reading the video…"
        val saved = MaskEdits.load(dir)
        worker.execute {
            engine.init()
            selector.init()
            // Selections left over from edits that were never applied
            engine.cleanRegions(saved)
            // Older tap edits (from the first version of this screen) need the small masks
            if (saved.taps.isNotEmpty()) {
                engine.preload { i ->
                    runOnUiThread { hint.text = "Reading the video… ${i * 100 / count}%" }
                }
            }
            runOnUiThread {
                showHint()
                render()
                if (startAi) {
                    canvasView.tool = 2
                    brushPanel.visibility = View.GONE
                    tapPanel.visibility = View.VISIBLE
                    selStatus.text = "Tap your subject. The AI tracker outlines it in yellow; then press Add to subject " +
                        "and it is followed through the whole video. Tap more parts to add them, or paint them in."
                    if (!aiTracker.installed()) askDownload()
                }
            }
        }
        render()
    }

    override fun onDestroy() {
        trackCancel = true
        worker.shutdownNow()
        if (::selector.isInitialized) Thread { selector.close() }.start()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ layout

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        top.addView(flat("Cancel") { leave() })
        top.addView(TextView(this).apply {
            text = "Edit subject"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(flat("Undo") { undo() })
        top.addView(filled("Apply") { apply() })
        root.addView(top)

        canvasView = MaskCanvas(this)
        canvasView.onStroke = { pts -> addStroke(pts) }
        canvasView.onTap = { x, y -> addTap(x, y) }
        root.addView(canvasView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }
        hint = TextView(this).apply {
            textSize = 12f
            setTextColor(0xAAFFFFFF.toInt())
        }
        panel.addView(hint)

        waitBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(4))
        }
        waitText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFFFE14D.toInt())
        }
        waitBar.addView(waitText)
        val waitRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        waitRow.addView(filled("Track through video") { trackWaiting() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        waitRow.addView(flat("Keep on this frame only") { keepWaitingHere() })
        waitBar.addView(waitRow)
        panel.addView(waitBar)

        val frameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        frameTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            minWidth = dp(86)
        }
        frameRow.addView(frameTv)
        val frameSlider = Slider(this).apply {
            valueFrom = 0f
            valueTo = max(1, count - 1).toFloat()
            stepSize = 1f
            value = 0f
            tint(this)
            addOnChangeListener { _, v, fromUser ->
                if (fromUser) {
                    cur = v.toInt().coerceIn(0, count - 1)
                    updateFrameText()
                    if (pending != null && pendingFrame != cur) clearPending() else render()
                }
            }
        }
        frameRow.addView(frameSlider, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(frameRow)
        updateFrameText()

        panel.addView(toggle(listOf("Paint in", "Erase", "Tap select"), tool) {
            tool = it
            canvasView.tool = it
            brushPanel.visibility = if (it <= 1) View.VISIBLE else View.GONE
            tapPanel.visibility = if (it == 2) View.VISIBLE else View.GONE
            if (it != 2) clearPending()
            showHint()
        })
        panel.addView(toggle(listOf("Whole video, follow it", "Whole video, fixed", "This frame"), 0) {
            scope = it
        })

        brushPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brushPanel.addView(slider("Brush size", 1, 15, sizePct, "%") {
            sizePct = it
            canvasView.brushFrac = it / 100f
            canvasView.invalidate()
        })
        canvasView.brushFrac = sizePct / 100f
        brushPanel.addView(slider("Brush softness", 0, 100, softPct, "%") { softPct = it })
        brushPanel.addView(TextView(this).apply {
            textSize = 12f
            setTextColor(0xAAFFFFFF.toInt())
            text = "With Whole video, follow it, the paint follows the video using:"
        })
        brushPanel.addView(toggle(listOf("Picture motion", "AI tracker"), 0) {
            brushFollow = it
            if (it == 1 && !aiTracker.installed()) askDownload()
            updateWaiting()
        })
        panel.addView(brushPanel)

        tapPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        tapPanel.addView(toggle(listOf("Auto", "Object", "Colour", "AI tracker"), selMethod) {
            selMethod = it
            if (it == 3 && !aiTracker.installed()) askDownload() else reselect()
        })
        tapPanel.addView(slider("Selection range", 0, 100, selRange, "") {
            selRange = it
            reselect()
        })
        selStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(0xAAFFFFFF.toInt())
            text = "Tap something in the picture."
        }
        tapPanel.addView(selStatus)
        val selRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        selRow.addView(filled("Add to subject") { commitSelection(true) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        selRow.addView(filled("Erase from subject") { commitSelection(false) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        selRow.addView(flat("Clear") { clearPending() })
        tapPanel.addView(selRow)
        panel.addView(tapPanel)

        panel.addView(toggle(listOf("Highlight", "Subject only", "Original"), 0) {
            showMode = it
            render()
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(flat("Fit to screen") { canvasView.resetZoom() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(flat("Start over") { startOver() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(row)

        root.addView(panel)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
    }

    private fun updateFrameText() {
        frameTv.text = "Frame ${cur + 1}/$count"
    }

    private fun showHint() {
        hint.text = when (tool) {
            0 -> "Paint over parts of the subject that are missing. With Follow it, paint and erase until it looks right on this frame, then press Track through video. Two fingers zoom and move."
            1 -> "Paint over what shouldn't be part of the subject. With Follow it, refine on this frame, then press Track through video. Two fingers zoom and move."
            else -> "Tap an object or area to select it (yellow). Adjust the range, then add it to the subject or erase it. " +
                "With Apply to whole video it is followed through every frame. Fix any leftovers with the brush."
        } + if (edits.ops.isNotEmpty()) "  •  ${edits.ops.size} edit(s)" else ""
    }

    private fun tint(s: Slider) {
        s.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        s.trackActiveTintList = ColorStateList.valueOf(accent)
        s.trackInactiveTintList = ColorStateList.valueOf(0x33FFFFFF)
    }

    private fun flat(label: String, onClick: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            strokeWidth = 0
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setOnClickListener { onClick() }
        }

    private fun filled(label: String, onClick: () -> Unit) = MaterialButton(this).apply {
        text = label
        isAllCaps = false
        cornerRadius = dp(20)
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(accent)
        setOnClickListener { onClick() }
    }

    private fun toggle(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
        val group = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val ids = ArrayList<Int>()
        labels.forEach { l ->
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            b.id = View.generateViewId()
            b.text = l
            b.textSize = 12f
            b.isAllCaps = false
            b.setTextColor(Color.WHITE)
            b.strokeColor = ColorStateList.valueOf(0x55FFFFFF)
            b.backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf((accent and 0x00FFFFFF) or (0xAA shl 24), Color.TRANSPARENT)
            )
            b.minWidth = 0
            b.minimumWidth = 0
            b.maxLines = 1
            b.setPadding(dp(2), 0, dp(2), 0)
            group.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            ids.add(b.id)
        }
        group.check(ids[selected])
        group.addOnButtonCheckedListener { _, id, checked -> if (checked) onSelect(ids.indexOf(id)) }
        group.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) }
        return group
    }

    private fun slider(title: String, from: Int, to: Int, start: Int, suffix: String, onUser: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            minWidth = dp(120)
            text = "$title $start$suffix"
        }
        val s = Slider(this).apply {
            valueFrom = from.toFloat()
            valueTo = to.toFloat()
            stepSize = 1f
            value = start.coerceIn(from, to).toFloat()
            tint(this)
            addOnChangeListener { _, v, fromUser ->
                tv.text = "$title ${v.toInt()}$suffix"
                if (fromUser) onUser(v.toInt())
            }
        }
        row.addView(tv)
        row.addView(s, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    // ------------------------------------------------------------------ edits

    /** A copy for the worker thread. The edits themselves never change, so sharing them is safe. */
    private fun snapshot() = MaskEdits().also { it.ops.addAll(edits.ops) }

    private fun addStroke(pts: FloatArray) {
        if (busy) return
        if (scope == 0) {
            // Follow it: collect strokes on this frame first, so they can be refined, then track all at once
            if (waiting.isNotEmpty() && waitingFrame != cur) {
                toast("Track or keep the strokes on frame ${waitingFrame + 1} first.")
                return
            }
            if (brushFollow == 1 && !aiTracker.installed()) {
                askDownload()
                return
            }
            val s = MaskEdits.Stroke(tool == 0, sizePct / 100f, softPct / 100f, cur, pts)
            waiting.add(s)
            waitingFrame = cur
            edits.ops.add(s)
            updateWaiting()
            showHint()
            render()
            return
        }
        val s = MaskEdits.Stroke(
            add = tool == 0,
            radius = sizePct / 100f,
            soft = softPct / 100f,
            frame = if (thisFrameOnly) cur else -1,
            pts = pts
        )
        edits.ops.add(s)
        showHint()
        render()
    }

    private fun updateWaiting() {
        if (waiting.isEmpty()) {
            waitingFrame = -1
            waitBar.visibility = View.GONE
            return
        }
        waitBar.visibility = View.VISIBLE
        waitText.text = "${waiting.size} stroke(s) on frame ${waitingFrame + 1}, ready to follow with " +
            (if (brushFollow == 1) "the AI tracker" else "picture motion") +
            ". Keep painting or erasing to refine, then track."
    }

    /** Leaves the waiting strokes as they are: on their frame only. */
    private fun keepWaitingHere() {
        waiting.clear()
        updateWaiting()
        showHint()
    }

    /** Follows all the waiting strokes through the video in one go. */
    private fun trackWaiting() {
        if (busy || waiting.isEmpty()) return
        val strokes = ArrayList(waiting)
        val f = waitingFrame
        val useAi = brushFollow == 1
        if (useAi && !aiTracker.installed()) {
            askDownload()
            return
        }
        busy = true
        trackCancel = false
        val bar = LinearProgressIndicator(this).apply {
            max = 100
            setIndicatorColor(accent)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(bar)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (useAi) "AI tracker: following what you painted…" else "Following your strokes through the video…")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> trackCancel = true }
            .show()
        worker.execute {
            var motionId: String? = null
            val regions = ArrayList<MaskEdits.Region>()
            var msg: String? = null
            try {
                if (!useAi) {
                    // One movement grid covering every stroke
                    val aspect = selector.w.toFloat() / selector.h
                    val area = floatArrayOf(1f, 1f, 0f, 0f)
                    for (st in strokes) {
                        val b = MaskEdits.strokeBox(st, aspect)
                        area[0] = minOf(area[0], b[0]); area[1] = minOf(area[1], b[1])
                        area[2] = maxOf(area[2], b[2]); area[3] = maxOf(area[3], b[3])
                    }
                    val m = strokeTrack.track(f, area, count, { trackCancel }) { p -> runOnUiThread { bar.progress = p } }
                    if (m != null && !trackCancel) {
                        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                        m.save(MaskEdits.motionFile(engine.dir, id))
                        engine.putMotion(id, m)
                        motionId = id
                    }
                } else {
                    // What was painted in and what was erased, in painting order, as two areas
                    val add = java.util.BitSet(selector.w * selector.h)
                    val del = java.util.BitSet(selector.w * selector.h)
                    for (st in strokes) {
                        val m = aiTracker.strokeToMask(st.pts, st.radius)
                        if (st.add) { add.or(m); del.andNot(m) } else { del.or(m); add.andNot(m) }
                    }
                    val parts = listOf(true to add, false to del).filter { !it.second.isEmpty }
                    for ((idx, part) in parts.withIndex()) {
                        if (trackCancel) break
                        val seed = aiTracker.fromMask(f, part.second)
                        if (seed == null) {
                            msg = "The AI tracker couldn't find an object under part of what you painted. That part stays on this frame only."
                            continue
                        }
                        val masks = aiTracker.track(f, seed, 50, count, { trackCancel }) { p ->
                            runOnUiThread { bar.progress = (idx * 100 + p) / parts.size }
                        } ?: break
                        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                        selector.save(MaskEdits.regionFile(engine.dir, id), masks)
                        engine.putRegion(id, masks, selector.w, selector.h)
                        regions.add(MaskEdits.Region(id, part.first, f, strokes[0].pts[0], strokes[0].pts[1], 50, 3, true))
                    }
                }
            } catch (e: Throwable) {
                msg = "Tracking stopped with an error. Your strokes stay on this frame; try the other follow method."
            }
            runOnUiThread {
                dlg.dismiss()
                busy = false
                if (trackCancel) return@runOnUiThread
                val mid = motionId
                if (mid != null) {
                    // Each waiting stroke now moves with the video
                    for (k in edits.ops.indices) {
                        val o = edits.ops[k]
                        if (o is MaskEdits.Stroke && strokes.any { it === o }) {
                            edits.ops[k] = MaskEdits.Stroke(o.add, o.radius, o.soft, -1, o.pts, f, mid)
                        }
                    }
                    waiting.clear()
                    toast("Done. Your strokes now follow the video.")
                } else if (regions.isNotEmpty()) {
                    // The AI outlines go in before the strokes, so on this frame your painting stays exact
                    val first = edits.ops.indexOfFirst { o -> strokes.any { it === o } }.let { if (it < 0) edits.ops.size else it }
                    edits.ops.addAll(first, regions)
                    waiting.clear()
                    toast(msg ?: ("Done. The AI tracker follows what you painted." + if (aiTracker.lastFallbacks > 0) " It was out of view in ${aiTracker.lastFallbacks} frame(s)." else ""))
                } else {
                    toast(msg ?: "Couldn't follow those strokes. They stay on this frame.")
                }
                updateWaiting()
                showHint()
                render()
            }
        }
    }

    private fun addTap(x: Float, y: Float) {
        if (busy || tool != 2) return
        pendingFrame = cur
        pendingX = x
        pendingY = y
        reselect()
    }

    /** Works out the selection at the tapped point with the current method and range. */
    private fun reselect() {
        if (pendingFrame < 0) return
        val my = ++selGen
        val f = pendingFrame
        val x = pendingX
        val y = pendingY
        val m = selMethod
        val rg = selRange
        selStatus.text = "Finding what you tapped…"
        worker.execute {
            if (my != selGen) return@execute
            val pick = try {
                selector.select(f, x, y, m, rg)
            } catch (e: Throwable) {
                null
            }
            runOnUiThread {
                if (my != selGen) return@runOnUiThread
                pending = pick
                selStatus.text = when {
                    pick == null && m == 3 && !aiTracker.installed() -> "The AI tracker isn't downloaded yet. Pick AI tracker again to download it."
                    pick == null && m == 3 -> "The AI tracker found nothing there. Tap a bit more inside the object."
                    pick == null && m == 1 -> "No object found there. Try Colour, or paint it in."
                    pick == null -> "Nothing could be selected there. Try a larger range, or paint it in."
                    pick.method == 3 -> "AI tracker outline found. Change the range to grow or shrink its edge. Following it through the video takes a while."
                    pick.method == 1 -> "Object found. Change the range to grow or shrink its edge."
                    else -> "Selected by colour. Raise the range to take in more, lower it to take in less."
                }
                render()
            }
        }
    }

    /** Downloads the AI tracker model, after asking. */
    private fun askDownload() {
        AlertDialog.Builder(this)
            .setTitle("Download the AI tracker?")
            .setMessage(
                "The AI tracker is EdgeTAM, Meta's free on-device version of SAM 2, with its video memory: it remembers " +
                    "what you marked and follows that through the video. It is a one-time download of about ${aiTracker.totalMb} MB."
            )
            .setPositiveButton("Download") { _, _ -> download() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun download() {
        if (busy) return
        busy = true
        trackCancel = false
        val bar = LinearProgressIndicator(this).apply {
            max = 100
            setIndicatorColor(accent)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(bar)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Downloading the AI tracker…")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> trackCancel = true }
            .show()
        Thread {
            val err = aiTracker.download({ trackCancel }) { p -> runOnUiThread { bar.progress = p } }
            runOnUiThread {
                dlg.dismiss()
                busy = false
                if (err == null) {
                    toast("AI tracker ready. Tap something in the picture.")
                    reselect()
                } else if (!trackCancel) {
                    toast(err)
                }
            }
        }.start()
    }

    private fun clearPending() {
        selGen++
        pending = null
        pendingFrame = -1
        if (::selStatus.isInitialized) selStatus.text = "Tap something in the picture."
        render()
    }

    @Volatile
    private var trackCancel = false

    /** Adds the selection to the subject (or erases it), following it through the video if asked. */
    private fun commitSelection(add: Boolean) {
        val pick = pending ?: run {
            toast("Tap something in the picture first.")
            return
        }
        if (busy) return
        busy = true
        val f = pendingFrame
        val whole = !thisFrameOnly
        val rg = selRange
        val region = MaskEdits.Region(
            id = java.util.UUID.randomUUID().toString().replace("-", "").take(16),
            add = add, frame = f, x = pendingX, y = pendingY, range = rg, method = pick.method, whole = whole
        )
        trackCancel = false
        val bar = LinearProgressIndicator(this).apply {
            max = 100
            setIndicatorColor(accent)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(bar)
        }
        val dlg = if (whole) AlertDialog.Builder(this)
            .setTitle("Following it through the video…")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> trackCancel = true }
            .show() else null
        worker.execute {
            val masks: Array<BitSet?>? = try {
                if (whole) {
                    selector.track(f, pick, rg, count, { trackCancel }) { p ->
                        runOnUiThread { bar.progress = p }
                    }
                } else {
                    arrayOfNulls<BitSet>(count).also { it[f] = pick.sel }
                }
            } catch (e: Throwable) {
                null
            }
            var ok = masks != null && !trackCancel
            if (ok && masks != null) {
                try {
                    selector.save(MaskEdits.regionFile(engine.dir, region.id), masks)
                    engine.putRegion(region.id, masks, selector.w, selector.h)
                } catch (e: Exception) {
                    ok = false
                }
            }
            runOnUiThread {
                dlg?.dismiss()
                busy = false
                if (ok && masks != null) {
                    edits.ops.add(region)
                    val found = masks.count { it != null }
                    pending = null
                    pendingFrame = -1
                    selStatus.text = if (whole) "Done: found in $found of $count frames. Tap again to select more."
                    else "Done. Tap again to select more."
                    showHint()
                    render()
                } else if (!trackCancel) {
                    toast("Couldn't finish the selection. Try again.")
                }
            }
        }
    }

    private fun undo() {
        if (busy || edits.ops.isEmpty()) return
        val last = edits.ops.removeAt(edits.ops.size - 1)
        if (last is MaskEdits.Stroke && waiting.isNotEmpty() && waiting.last() === last) {
            waiting.removeAt(waiting.size - 1)
            updateWaiting()
        }
        worker.execute {
            if (last is MaskEdits.Tap) engine.forget(last)
            if (last is MaskEdits.Region) engine.forgetRegion(last.id)
        }
        showHint()
        render()
    }

    private fun startOver() {
        if (busy || edits.ops.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Remove all edits?")
            .setMessage("The subject goes back to what was detected. Tap Apply to save that.")
            .setPositiveButton("Remove") { _, _ ->
                edits.ops.clear()
                waiting.clear()
                updateWaiting()
                worker.execute { engine.resetBrush() }
                showHint()
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun leave() {
        if (busy) return
        if (edits.toJson() == savedJson) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Leave without applying?")
            .setMessage("Your edits since the last Apply will be lost.")
            .setPositiveButton("Leave") { _, _ -> finish() }
            .setNegativeButton("Stay", null)
            .show()
    }

    private fun apply() {
        if (busy) return
        if (waiting.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Strokes are waiting to be tracked")
                .setMessage("Track them through the video first, or apply them to frame ${waitingFrame + 1} only?")
                .setPositiveButton("Track first") { _, _ -> trackWaiting() }
                .setNegativeButton("This frame only") { _, _ ->
                    keepWaitingHere()
                    apply()
                }
                .show()
            return
        }
        busy = true
        val bar = LinearProgressIndicator(this).apply {
            max = 100
            setIndicatorColor(accent)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(bar)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Applying edits to every frame…")
            .setView(box)
            .setCancelable(false)
            .show()
        val snap = snapshot()
        worker.execute {
            val ok = try {
                engine.applyAll(snap) { i -> runOnUiThread { bar.progress = (i + 1) * 100 / count } }
            } catch (e: Throwable) {
                false
            }
            runOnUiThread {
                dlg.dismiss()
                busy = false
                if (ok) {
                    // A new version makes the preview and the wallpaper read the frames again
                    Prefs.get(this).edit().putLong("ver", System.currentTimeMillis()).apply()
                    savedJson = snap.toJson()
                    toast(if (snap.ops.isEmpty()) "Back to the detected subject." else "Edits applied.")
                    finish()
                } else {
                    toast("Couldn't apply the edits. Try again.")
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ preview

    /** Builds the picture of the current frame with the edits applied, off the main thread. */
    private fun render() {
        val my = ++gen
        val i = cur
        val snap = snapshot()
        val mode = showMode
        val hl = accent
        val pend = if (pendingFrame == i) pending?.sel else null
        val sw = if (::selector.isInitialized) selector.w else 1
        val sh = if (::selector.isInitialized) selector.h else 1
        worker.execute {
            if (my != gen) return@execute
            val bg = BitmapFactory.decodeFile(engine.bgFile(i).path) ?: return@execute
            val w = bg.width
            val h = bg.height
            val px = IntArray(w * h)
            bg.getPixels(px, 0, w, 0, 0, w, h)
            bg.recycle()
            if (mode != 2) {
                val da = engine.detectedAlpha(i)
                if (da != null && da.second == w && da.third == h) {
                    val a = da.first
                    try {
                        engine.edit(i, snap, a, w, h)
                    } catch (e: Throwable) {
                        // Show the detection if an edit can't be worked out yet
                    }
                    val hr = (hl shr 16) and 0xFF
                    val hg = (hl shr 8) and 0xFF
                    val hb = hl and 0xFF
                    for (k in px.indices) {
                        val f = a[k] / 255f
                        val p = px[k]
                        val r = (p shr 16) and 0xFF
                        val g = (p shr 8) and 0xFF
                        val b = p and 0xFF
                        val out: Int = if (mode == 1) {
                            // Subject on a checker-free dark grey, so what is cut out is obvious
                            val bgV = 40f * (1f - f)
                            Color.rgb((r * f + bgV).toInt(), (g * f + bgV).toInt(), (b * f + bgV).toInt())
                        } else {
                            // Background dimmed, subject bright with a light tint in the app colour
                            val dr = r * 0.32f
                            val dg = g * 0.32f
                            val db = b * 0.32f
                            val sr = r * 0.75f + hr * 0.25f
                            val sg = g * 0.75f + hg * 0.25f
                            val sb = b * 0.75f + hb * 0.25f
                            Color.rgb(
                                (dr + (sr - dr) * f).toInt().coerceIn(0, 255),
                                (dg + (sg - dg) * f).toInt().coerceIn(0, 255),
                                (db + (sb - db) * f).toInt().coerceIn(0, 255)
                            )
                        }
                        px[k] = out
                    }
                }
            }
            if (pend != null) {
                // The selection waiting to be added or erased, in yellow with a bright edge
                for (y in 0 until h) {
                    val ly = (y.toLong() * sh / h).toInt()
                    for (x in 0 until w) {
                        val lx = (x.toLong() * sw / w).toInt()
                        val k = ly * sw + lx
                        if (!pend[k]) continue
                        val edge = lx == 0 || ly == 0 || lx == sw - 1 || ly == sh - 1 ||
                            !pend[k - 1] || !pend[k + 1] || !pend[k - sw] || !pend[k + sw]
                        val p = px[y * w + x]
                        px[y * w + x] = if (edge) 0xFFFFE14D.toInt() else Color.rgb(
                            (((p shr 16) and 0xFF) * 0.55f + 255 * 0.45f).toInt(),
                            (((p shr 8) and 0xFF) * 0.55f + 225 * 0.45f).toInt(),
                            ((p and 0xFF) * 0.55f + 77 * 0.45f).toInt()
                        )
                    }
                }
            }
            val out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            runOnUiThread {
                if (my == gen) canvasView.setImage(out) else out.recycle()
            }
        }
    }
}

/**
 * The picture to edit. One finger paints or taps, two fingers zoom and move.
 */
class MaskCanvas(context: Context) : View(context) {
    var onStroke: ((FloatArray) -> Unit)? = null
    var onTap: ((Float, Float) -> Unit)? = null
    var tool = 0
    var brushFrac = 0.04f

    private var image: Bitmap? = null
    private val fit = Matrix()
    private val user = Matrix()
    private val total = Matrix()
    private val inv = Matrix()
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 2f * context.resources.displayMetrics.density
    }
    private val livePath = Path()
    private val pts = ArrayList<Float>()
    private var multi = false
    private var downX = 0f
    private var downY = 0f
    private var lastFx = 0f
    private var lastFy = 0f
    private var cursorX = -1f
    private var cursorY = -1f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val curScale = userScale()
            val f = (curScale * d.scaleFactor).coerceIn(1f, 10f) / curScale
            user.postScale(f, f, d.focusX, d.focusY)
            update()
            return true
        }
    })

    fun setImage(b: Bitmap) {
        val old = image
        val sizeChanged = old == null || old.width != b.width || old.height != b.height
        image = b
        if (sizeChanged) computeFit()
        update()
        if (old != null && old !== b) old.recycle()
    }

    fun resetZoom() {
        user.reset()
        update()
    }

    private fun userScale(): Float {
        val v = FloatArray(9)
        user.getValues(v)
        return v[Matrix.MSCALE_X]
    }

    private fun computeFit() {
        val b = image ?: return
        if (width == 0 || height == 0) return
        val s = min(width / b.width.toFloat(), height / b.height.toFloat())
        fit.setScale(s, s)
        fit.postTranslate((width - b.width * s) / 2f, (height - b.height * s) / 2f)
    }

    private fun update() {
        total.set(fit)
        total.postConcat(user)
        total.invert(inv)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeFit()
        update()
    }

    override fun onDraw(c: Canvas) {
        val b = image ?: return
        c.save()
        c.concat(total)
        c.drawBitmap(b, 0f, 0f, bmpPaint)
        if (!livePath.isEmpty) {
            livePaint.strokeWidth = brushFrac * b.width * 2f
            livePaint.color = if (tool == 0) 0x8800FF99.toInt() else 0x88FF4466.toInt()
            c.drawPath(livePath, livePaint)
        }
        c.restore()
        if (tool <= 1 && cursorX >= 0f) {
            val v = FloatArray(9)
            total.getValues(v)
            c.drawCircle(cursorX, cursorY, brushFrac * b.width * v[Matrix.MSCALE_X], cursorPaint)
        }
    }

    private fun toImage(x: Float, y: Float): FloatArray {
        val p = floatArrayOf(x, y)
        inv.mapPoints(p)
        return p
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = image ?: return true
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                multi = false
                downX = e.x
                downY = e.y
                pts.clear()
                livePath.rewind()
                if (tool <= 1) {
                    val p = toImage(e.x, e.y)
                    pts.add(p[0])
                    pts.add(p[1])
                    livePath.moveTo(p[0], p[1])
                    livePath.lineTo(p[0] + 0.1f, p[1])
                    cursorX = e.x
                    cursorY = e.y
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger: this gesture zooms and moves, it doesn't paint
                multi = true
                pts.clear()
                livePath.rewind()
                cursorX = -1f
                focus(e)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (multi) {
                    val fx = lastFx
                    val fy = lastFy
                    focus(e)
                    if (e.pointerCount >= 2) {
                        user.postTranslate(lastFx - fx, lastFy - fy)
                        update()
                    }
                } else if (tool <= 1) {
                    val p = toImage(e.x, e.y)
                    val lx = pts[pts.size - 2]
                    val ly = pts[pts.size - 1]
                    // Skip points that are too close together, to keep strokes small
                    if (abs(p[0] - lx) + abs(p[1] - ly) > max(1f, b.width * 0.003f)) {
                        pts.add(p[0])
                        pts.add(p[1])
                        livePath.lineTo(p[0], p[1])
                    }
                    cursorX = e.x
                    cursorY = e.y
                    invalidate()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Keep moving smoothly with the finger that is left
                val keep = if (e.actionIndex == 0) 1 else 0
                if (keep < e.pointerCount) {
                    lastFx = e.getX(keep)
                    lastFy = e.getY(keep)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!multi) {
                    if (tool <= 1 && pts.size >= 2) {
                        val n = FloatArray(pts.size)
                        for (k in pts.indices) {
                            n[k] = if (k % 2 == 0) (pts[k] / b.width).coerceIn(-0.1f, 1.1f)
                            else (pts[k] / b.height).coerceIn(-0.1f, 1.1f)
                        }
                        onStroke?.invoke(n)
                    } else if (tool >= 2 && abs(e.x - downX) < slop && abs(e.y - downY) < slop) {
                        val p = toImage(e.x, e.y)
                        val nx = p[0] / b.width
                        val ny = p[1] / b.height
                        if (nx in 0f..1f && ny in 0f..1f) onTap?.invoke(nx, ny)
                    }
                }
                pts.clear()
                livePath.rewind()
                cursorX = -1f
                multi = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pts.clear()
                livePath.rewind()
                cursorX = -1f
                multi = false
                invalidate()
            }
        }
        return true
    }

    private fun focus(e: MotionEvent) {
        var sx = 0f
        var sy = 0f
        val n = e.pointerCount
        for (i in 0 until n) {
            sx += e.getX(i)
            sy += e.getY(i)
        }
        lastFx = sx / n
        lastFy = sy / n
    }
}

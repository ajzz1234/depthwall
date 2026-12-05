package com.ajzz.depthwall

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewView
    private lateinit var backdrop: GradientBackdrop
    private lateinit var page: LinearLayout
    private lateinit var previewPane: LinearLayout
    private lateinit var scrollView: ScrollView
    private val partSliders = arrayOfNulls<Slider>(6)

    // Menu split into tabs: one pane per tab, only the chosen one is shown
    private val tabNames = listOf("Video", "Clock", "Colors", "Letters", "Glow & blur", "Position", "Text", "Motion")
    private val tabPanes = ArrayList<LinearLayout>()
    private val tabChips = ArrayList<TextView>()
    private val tabScroll = IntArray(8)
    private var tabIdx = 0
    private lateinit var cardParent: LinearLayout
    private var pendingFontKey = "font"
    private var notifStatus: TextView? = null
    private lateinit var txtSizeSlider: Slider
    private lateinit var txtXSlider: Slider
    private lateinit var txtYSlider: Slider
    private val liquids = ArrayList<LiquidDrawable>()
    private lateinit var col: LinearLayout          // the card currently being filled
    private lateinit var titleTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var analyzeBtn: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var maskSwitch: MaterialSwitch
    private lateinit var moveSwitch: MaterialSwitch
    private lateinit var ySlider: Slider
    private lateinit var sizeSlider: Slider
    private lateinit var resultBox: LinearLayout
    private lateinit var thumbBg: ImageView
    private lateinit var thumbSub: ImageView

    private val colorPainters = ArrayList<() -> Unit>()
    private val accentButtons = ArrayList<MaterialButton>()
    private val toggleButtons = ArrayList<MaterialButton>()
    private val sliders = ArrayList<Slider>()

    private var palette = Palette.DEFAULT.copyOf()
    private var srcFile: File? = null
    private var wideLayout = false

    private val prefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> preview.renderer.reload() }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) onVideoPicked(uri)
        }

    private val pickFont =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onFontPicked(uri)
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs.get(this)
        palette = Palette.load(prefs)
        window.setBackgroundDrawable(ColorDrawable(0xFF000000.toInt()))

        backdrop = GradientBackdrop(this)
        preview = PreviewView(this)

        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(40))
        }
        val scroll = ScrollView(this).apply {
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            // Stops the list jumping to a control that grabs focus when the menu changes
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            addView(page)
        }
        scrollView = scroll
        // The preview stays put; only the menu scrolls. On a wide screen (unfolded) it sits on the left.
        val dm0 = resources.displayMetrics
        val wide = dm0.widthPixels / dm0.density >= 600f
        wideLayout = wide
        previewPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        val main = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        // The menu column: a row of tabs that stays put, and the settings of the chosen tab under it
        val menuCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        menuCol.addView(buildTabBar(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        menuCol.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (wide) {
            main.addView(previewPane, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            main.addView(menuCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            main.addView(previewPane, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            main.addView(menuCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val root = FrameLayout(this)
        root.addView(backdrop, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(main, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(main) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, b.top, 0, b.bottom)
            insets
        }

        cardParent = page
        tabIdx = savedInstanceState?.getInt("tab", prefs.getInt("tab", 0)) ?: prefs.getInt("tab", 0)
        buildPreviewSection()
        buildMenu()
        showTab(tabIdx, false)

        savedInstanceState?.getInt("scrollY", 0)?.takeIf { it > 0 }?.let { restoreScroll(it) }

        preview.onClockMoved = { nx, ny ->
            prefs.edit()
                .putInt("posx", (nx * 1000).toInt())
                .putInt("posy", (ny * 1000).toInt())
                .apply()
            ySlider.value = (ny * 100).toInt().coerceIn(2, 90).toFloat()
        }

        preview.onClockScaled = { pct ->
            val v = pct.coerceIn(30, 200)
            prefs.edit().putInt("size", v).apply()
            sizeSlider.value = v.toFloat()
        }

        preview.onPartMoved = { part, dx, dy ->
            val pre = when (part) { 1 -> "h"; 2 -> "m"; else -> "d" }
            prefs.edit().putInt(pre + "dx", dx.toInt()).putInt(pre + "dy", dy.toInt()).apply()
            val i = (part - 1) * 2
            partSliders[i]?.value = (dx / 10f).coerceIn(-60f, 60f).toInt().toFloat()
            partSliders[i + 1]?.value = (dy / 10f).coerceIn(-60f, 60f).toInt().toFloat()
        }
        preview.onTextMoved = { nx, ny ->
            prefs.edit().putInt("txtx", (nx * 1000).toInt()).putInt("txty", (ny * 1000).toInt()).apply()
            txtXSlider.value = (nx * 100f).coerceIn(0f, 100f).toInt().toFloat()
            txtYSlider.value = (ny * 100f).coerceIn(0f, 95f).toInt().toFloat()
        }
        preview.onTextScaled = { pct ->
            val v = pct.coerceIn(20, 300)
            prefs.edit().putInt("txtsize", v).apply()
            txtSizeSlider.value = v.toFloat()
        }

        showResultThumbs()
        applyPalette(false)
    }

    override fun onResume() {
        super.onResume()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        AnalyzeService.listener = { syncAnalysis() }
        showResultThumbs()
        refreshNotifStatus()
        syncAnalysis()
        preview.renderer.reload()
        preview.resume()
        backdrop.resume()
    }

    override fun onPause() {
        super.onPause()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        AnalyzeService.listener = null
        preview.pause()
        backdrop.pause()
    }

    override fun onDestroy() {
        preview.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- sections

    private fun buildMenu() {
        tabPanes.clear()
        fun tab(build: () -> Unit) {
            val pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            page.addView(pane, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            tabPanes.add(pane)
            cardParent = pane
            build()
        }
        tab { buildVideoSection(); buildPlaybackSection() }
        tab { buildClockSection() }
        tab { buildColorSection() }
        tab { buildLetterSection() }
        tab { buildGlowSection() }
        tab { buildPositionSection() }
        tab { buildTextSection() }
        tab { buildMotionSection(); buildNotificationSection() }
        cardParent = page
        for (i in tabPanes.indices) tabPanes[i].visibility = if (i == tabIdx) View.VISIBLE else View.GONE
    }

    private fun buildTabBar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        tabChips.clear()
        tabNames.forEachIndexed { i, name ->
            val chip = TextView(this).apply {
                text = name
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = glass(dp(20).toFloat())
                setOnClickListener { showTab(i, true) }
            }
            tabChips.add(chip)
            row.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) })
        }
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    /** Shows one tab of the menu. Each tab remembers how far down it was scrolled. */
    private fun showTab(i: Int, keepScroll: Boolean) {
        if (keepScroll && i != tabIdx) tabScroll[tabIdx] = scrollView.scrollY
        tabIdx = i.coerceIn(0, tabNames.lastIndex)
        prefs.edit().putInt("tab", tabIdx).apply()
        for (k in tabPanes.indices) tabPanes[k].visibility = if (k == tabIdx) View.VISIBLE else View.GONE
        tabChips.forEachIndexed { k, chip ->
            val on = k == tabIdx
            chip.alpha = if (on) 1f else 0.55f
            chip.typeface = Typeface.create(if (on) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        }
        if (keepScroll) restoreScroll(tabScroll[tabIdx])
    }

    /** Puts the menu back at [y] once it has been laid out again. */
    private fun restoreScroll(y: Int) {
        val vto = scrollView.viewTreeObserver
        vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                scrollView.viewTreeObserver.removeOnPreDrawListener(this)
                scrollView.scrollTo(0, y)
                return true
            }
        })
    }

    /** Rebuilds the menu so its controls show the new settings, without losing the scroll position. */
    private fun rebuildMenu() {
        val y = scrollView.scrollY
        page.removeAllViews()
        colorPainters.clear()
        // Keep the controls next to the preview; they are not rebuilt
        accentButtons.retainAll { inPreview(it) }
        toggleButtons.retainAll { inPreview(it) }
        sliders.clear()
        buildMenu()
        applyPalette(false)
        showResultThumbs()
        restoreScroll(y)
    }

    private fun inPreview(v: View): Boolean {
        var p = v.parent
        while (p != null) {
            if (p === previewPane) return true
            p = p.parent
        }
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tabIdx)
        outState.putInt("scrollY", scrollView.scrollY)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val dm = resources.displayMetrics
        val nowWide = dm.widthPixels / dm.density >= 600f
        if (nowWide != wideLayout) recreate()
    }

    private fun buildTitle() {
        titleTv = TextView(this).apply {
            text = "DepthWall"
            textSize = 32f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.02f
            setPadding(dp(4), dp(8), 0, 0)
        }
        titleTv.textSize = 22f
        titleTv.setPadding(dp(4), 0, 0, dp(6))
        previewPane.addView(titleTv)
    }

    private fun buildPreviewSection() {
        buildTitle()
        col = newCard(previewPane, 0)
        col.setPadding(dp(12), dp(12), dp(12), dp(12))

        val dm = resources.displayMetrics
        val ratio = (dm.heightPixels.toFloat() / dm.widthPixels).coerceIn(1.2f, 2.3f)
        val ph = (dm.heightPixels * (if (wideLayout) 0.58f else 0.40f)).toInt()
        val pw = (ph / ratio).toInt()

        val options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        options.addView(toggle(listOf("Lock", "Home"), 0) {
            preview.screenKind = if (it == 0) 1 else 2
        })
        maskSwitch = plainSwitch("Show subject mask") { preview.renderer.debugMask = it }
        options.addView(maskSwitch)
        moveSwitch = plainSwitch("Move and resize: drag, pinch") { preview.moveMode = it }
        options.addView(moveSwitch)
        options.addView(text("Drag moves:", 12f, muted = true))
        options.addView(toggle(listOf("All", "Hrs", "Min", "Date"), 0) { preview.dragPart = it })
        options.addView(accentButton("Set as wallpaper") { setWallpaper() })

        if (wideLayout) {
            col.addView(preview, LinearLayout.LayoutParams(pw, ph).apply { gravity = Gravity.CENTER_HORIZONTAL })
            col.addView(options, LinearLayout.LayoutParams(pw, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(preview, LinearLayout.LayoutParams(pw, ph))
            row.addView(options, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(12)
                gravity = Gravity.CENTER_VERTICAL
            })
            col.addView(row)
        }
    }

    private fun buildVideoSection() {
        col = newCard()
        col.addView(header("Video"))

        col.addView(accentButton("Import video from gallery") {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        })

        statusTv = text("No video imported yet. A clear person in frame works best.", 14f, muted = true)
        col.addView(statusTv)

        col.addView(label("What to pull out of the video"))
        col.addView(toggle(listOf("People", "Any object", "AI tracker"), prefs.getInt("kind", 0).coerceIn(0, 2)) {
            prefs.edit().putInt("kind", it).apply()
        })
        col.addView(
            text(
                "People and Any object use Google ML Kit on every frame. Any object also finds pets, cars, bikes, food and " +
                    "other things, and needs a one-time download from Google. " +
                    "AI tracker (Meta's SAM 2, as EdgeTAM) is the more accurate choice when those don't cut out cleanly: " +
                    "after the frames are ready, you tap your subject once (or paint it) and it is followed through the whole video. " +
                    "It needs a one-time download of about 60 MB and takes longer.",
                12f, muted = true
            )
        )
        col.addView(label("Detection strength (use Strict if too much is picked up; People only)"))
        col.addView(toggle(listOf("Auto", "Strict", "Very strict"), prefs.getInt("sens", 0)) {
            prefs.edit().putInt("sens", it).apply()
        })

        col.addView(label("Picture quality"))
        col.addView(toggle(listOf("Fast", "Balanced", "High"), prefs.getInt("quality", 1)) {
            prefs.edit().putInt("quality", it).apply()
        })
        col.addView(slider("Seconds of video to use", 3, 12, prefs.getInt("secs", 8), " s") {
            prefs.edit().putInt("secs", it).apply()
        })

        analyzeBtn = accentButton("Analyze subject") { startOrCancelAnalysis() }
        col.addView(analyzeBtn)
        progress = LinearProgressIndicator(this).apply {
            max = 100
            trackCornerRadius = dp(4)
        }
        col.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        resultBox.addView(label("What the analysis found"))
        val thumbRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        thumbBg = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        thumbSub = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFFB0306A.toInt())
        }
        thumbRow.addView(thumbBg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8)
        })
        thumbRow.addView(thumbSub, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        resultBox.addView(thumbRow)
        resultBox.addView(text("Left: background with the person removed. Right: the person cut out. Pink means transparent.", 12f, muted = true))
        col.addView(resultBox)

        card(
            "Fix the subject",
            "Tap select finds the object or area you tap, and adds it to the subject or erases it, " +
                "following it through the whole video. Then touch up with the brush. " +
                "The fill behind the subject is rebuilt from your edits."
        )
        col.addView(accentButton("Edit subject (brush and tap)") {
            if (AnalyzeService.running) {
                toast("Wait for the analysis to finish.")
            } else if (!File(FrameStore.dir(this), "meta.txt").exists()) {
                toast("Analyze a video first.")
            } else {
                startActivity(Intent(this, MaskEditorActivity::class.java))
            }
        })
    }

    private fun card(title: String, note: String? = null): LinearLayout {
        col = newCard()
        col.addView(header(title))
        if (note != null) col.addView(text(note, 12f, muted = true))
        return col
    }

    private fun full() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(8) }

    private fun layerToggle(title: String, key: String) {
        val legacy = prefs.getBoolean("above", false)
        col.addView(label(title))
        col.addView(toggle(listOf("Behind subject", "In front of subject"), if (prefs.getBoolean(key, legacy)) 1 else 0) {
            prefs.edit().putBoolean(key, it == 1).apply()
        })
    }

    // ---------------- Video tab (playback part)
    private fun buildPlaybackSection() {
        card("Playback")
        col.addView(label("Frame rate"))
        col.addView(toggle(listOf("24", "30", "60", "120"), prefs.getInt("fpsidx", 2)) {
            prefs.edit().putInt("fpsidx", it).apply()
        })
        col.addView(text("Missing frames are blended in. 60 and 120 only help on a screen that runs that fast.", 12f, muted = true))
        col.addView(switchRow("Play forward then backward (no jump at the loop)", "pingpong", true))
    }

    // ---------------- Clock tab
    private fun buildClockSection() {
        card("Quick looks", "One tap sets a full look. Fine-tune it in the other tabs.")
        col.addView(presetRow())

        card("Layout")
        col.addView(label("Style"))
        col.addView(toggle(listOf("OxygenOS", "HyperOS", "Day & date"), prefs.getInt("style", 0)) {
            prefs.edit().putInt("style", it).apply()
        })
        col.addView(label("Line up on"))
        col.addView(toggle(listOf("Left", "Center", "Right"), prefs.getInt("align", 1)) {
            // Choosing a side puts the clock back at that side's edge
            prefs.edit().putInt("align", it).putInt("posx", -1).apply()
        })
        col.addView(switchRow("Show date", "date", true))
        col.addView(switchRow("Show the colon (one-line style)", "colon", true))

        card("Font")
        col.addView(fontChoice("Clock font", "font", allowSame = false))
        col.addView(text("Imported fonts (.ttf, .otf) are added to every font list in the app.", 12f, muted = true))

        card("Size and place", "Pinch or drag the clock in the preview, or use these.")
        val sizeBox = slider("Size", 30, 200, prefs.getInt("size", 100), "%") {
            prefs.edit().putInt("size", it).apply()
        }
        sizeSlider = (sizeBox as LinearLayout).getChildAt(1) as Slider
        col.addView(sizeBox)
        val yBox = slider("Height on screen", 2, 90, prefs.getInt("posy", 120) / 10, "%") {
            prefs.edit().putInt("posy", it * 10).apply()
        }
        ySlider = (yBox as LinearLayout).getChildAt(1) as Slider
        col.addView(yBox)
        col.addView(glassButton("Auto-place clock where the subject isn't") { autoPlaceClock() }, full())

        card("Depth layers", "Choose what sits behind the subject and what sits in front of it.")
        layerToggle("Hours", "hourabove")
        layerToggle("Minutes", "minabove")
        layerToggle("Date", "dateabove")

        card("Show on")
        col.addView(switchRow("Lock screen", "lockclock", true))
        col.addView(switchRow("Home screen", "homeclock", true))
    }

    // ---------------- Colors tab
    private fun buildColorSection() {
        card("Clock and date")
        col.addView(label("Clock"))
        col.addView(colorRow(false))
        col.addView(label("Date"))
        col.addView(colorRow(true))
        col.addView(slider("Opacity", 10, 100, prefs.getInt("opacity", 100), "%") {
            prefs.edit().putInt("opacity", it).apply()
        })

        card("Hours and minutes", "Same follows the clock colour. In Day & date, hours colour the day and minutes the date.")
        col.addView(label("Hours"))
        col.addView(colorRow(false, "hourcolor", true))
        col.addView(label("Minutes"))
        col.addView(colorRow(false, "mincolor", true))
    }

    // ---------------- Letters tab
    private fun buildLetterSection() {
        card("Letter style")
        col.addView(toggle(listOf("Solid", "Outline", "Soft", "Glass", "Video"), currentFill()) {
            prefs.edit().putInt("fill", it).apply()
        })
        col.addView(slider("Thickness", 0, 100, prefs.getInt("weight", 0), "%") {
            prefs.edit().putInt("weight", it).apply()
        })
        col.addView(slider("Height stretch", 80, 320, prefs.getInt("tall", 100), "%") {
            prefs.edit().putInt("tall", it).apply()
        })
        col.addView(slider("Width stretch", 50, 250, prefs.getInt("wide", 100), "%") {
            prefs.edit().putInt("wide", it).apply()
        })

        val partStyles = listOf("Same", "Solid", "Outline", "Soft", "Glass", "Video")
        card("Hours", "Its own letter style and font. Same follows the settings above.")
        col.addView(toggle(partStyles, prefs.getInt("hfill", -1) + 1) { prefs.edit().putInt("hfill", it - 1).apply() })
        col.addView(fontChoice("Hours font", "hfont"))
        card("Minutes")
        col.addView(toggle(partStyles, prefs.getInt("mfill", -1) + 1) { prefs.edit().putInt("mfill", it - 1).apply() })
        col.addView(fontChoice("Minutes font", "mfont"))

        val dirs = listOf("Top", "Bottom", "Left", "Right")
        card("Fade", "The far half fades out gradually; the other half stays bold.")
        col.addView(label("Hours fade toward"))
        col.addView(toggle(dirs, prefs.getInt("hfadedir", 0)) { prefs.edit().putInt("hfadedir", it).apply() })
        col.addView(slider("Hours fade", 0, 100, prefs.getInt("hfade", 0), "%") {
            prefs.edit().putInt("hfade", it).apply()
        })
        col.addView(label("Minutes fade toward"))
        col.addView(toggle(dirs, prefs.getInt("mfadedir", 1)) { prefs.edit().putInt("mfadedir", it).apply() })
        col.addView(slider("Minutes fade", 0, 100, prefs.getInt("mfade", 0), "%") {
            prefs.edit().putInt("mfade", it).apply()
        })
        col.addView(label("Date and text fade toward"))
        col.addView(toggle(dirs, prefs.getInt("fadedir", 0)) { prefs.edit().putInt("fadedir", it).apply() })
        col.addView(slider("Date and text fade", 0, 100, prefs.getInt("fade", 0), "%") {
            prefs.edit().putInt("fade", it).apply()
        })
    }

    // ---------------- Glow & blur tab
    private fun buildGlowSection() {
        card("Shared", "Used by the date and the text, and by hours or minutes you haven't set below. A side or corner makes the effect grow from nothing at the opposite side.")
        col.addView(slider("Glow", 0, 100, prefs.getInt("glow", 0), "%") {
            prefs.edit().putInt("glow", it).apply()
        })
        col.addView(label("Glow color"))
        col.addView(colorRow(false, "glowcolor", true))
        col.addView(choiceRow("Glow is strongest at", Dirs, "glowdir", 0))
        col.addView(slider("Letter blur", 0, 100, prefs.getInt("blur", 0), "%") {
            prefs.edit().putInt("blur", it).apply()
        })
        col.addView(choiceRow("Blur is strongest at", Dirs, "blurdir", 0))

        partGlowBlur("Hours", "h")
        partGlowBlur("Minutes", "m")
    }

    // ---------------- Position tab
    private fun buildPositionSection() {
        card(
            "Move parts separately",
            "Turn on Move and resize next to the preview, pick Hrs, Min or Date, then drag anywhere on the preview. Or use the sliders."
        )
        val names = listOf(
            "Hours: left / right", "Hours: up / down",
            "Minutes: left / right", "Minutes: up / down",
            "Date: left / right", "Date: up / down"
        )
        val keys = listOf("hdx", "hdy", "mdx", "mdy", "ddx", "ddy")
        for (i in 0 until 6) {
            if (i % 2 == 0) col.addView(label(listOf("Hours", "Minutes", "Date")[i / 2]))
            val box = slider(names[i].substringAfter(": "), -60, 60, prefs.getInt(keys[i], 0) / 10, "%") {
                prefs.edit().putInt(keys[i], it * 10).apply()
            }
            partSliders[i] = (box as LinearLayout).getChildAt(1) as Slider
            col.addView(box)
        }
        col.addView(glassButton("Put hours, minutes and date back") {
            prefs.edit().remove("hdx").remove("hdy").remove("mdx").remove("mdy").remove("ddx").remove("ddy").apply()
            rebuildMenu()
        }, full())
    }

    // ---------------- Motion tab
    private fun buildMotionSection() {
        card("Tilt", "Turning the sensor off keeps the picture still, apart from a small shift when you swipe home pages.")
        col.addView(switchRow("Picture moves with the motion sensor", "gyro", true))
        col.addView(slider("Depth strength", 0, 100, prefs.getInt("depth", 70), "%") {
            prefs.edit().putInt("depth", it).apply()
        })
        col.addView(switchRow("Clock and date move with the sensor", "clockgyro", false))
        col.addView(slider("Clock tilt distance", 0, 100, prefs.getInt("clocktilt", 50), "%") {
            prefs.edit().putInt("clocktilt", it).apply()
        })
        col.addView(switchRow("Invert tilt direction", "invert", false))

        card(
            "Behind the subject",
            "When the picture tilts, the original subject in the video can show behind the cut-out copy. " +
                "Blurred paints it out with the colours around it."
        )
        col.addView(toggle(listOf("Normal", "Blurred"), if (prefs.getBoolean("blurunder", false)) 1 else 0) {
            prefs.edit().putBoolean("blurunder", it == 1).apply()
        })
        col.addView(slider("Edge softness (Blurred)", 0, 100, prefs.getInt("fillsoft", 30), "%") {
            prefs.edit().putInt("fillsoft", it).apply()
        })
        col.addView(text("Low keeps the painted area tight around the subject. High blends it over a wider edge.", 12f, muted = true))

        card("Touch", "Works in the preview and on the home screen with most launchers. Many phones don't send touches to the lock screen.")
        col.addView(switchRow("Clock pops when touched", "touchpop", true))
        col.addView(switchRow("Ripple spreads from the touch", "touchripple", true))
    }

    // ---------------------------------------------------------------- actions

    private fun setWallpaper() {
        val component = ComponentName(this, DepthWallpaperService::class.java)
        try {
            startActivity(
                Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                    .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (e2: Exception) {
                toast("Open your wallpaper settings and pick DepthWall under Live wallpapers.")
            }
        }
    }

    private fun onVideoPicked(uri: Uri) {
        setStatus("Reading video…")
        Thread {
            try {
                val f = File(cacheDir, "source_video")
                contentResolver.openInputStream(uri)!!.use { input ->
                    f.outputStream().use { out -> input.copyTo(out) }
                }
                val mmr = MediaMetadataRetriever()
                mmr.setDataSource(f.absolutePath)
                val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                var w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                var h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                mmr.release()
                if (rot == 90 || rot == 270) {
                    val t = w; w = h; h = t
                }

                // Small moving preview of the raw video, so something shows right away
                val frames = ArrayList<Bitmap>()
                try {
                    val m2 = MediaMetadataRetriever()
                    m2.setDataSource(f.absolutePath)
                    val sc = 640f / max(max(w, h), 1)
                    val pw = max(2, (w * sc).toInt())
                    val ph = max(2, (h * sc).toInt())
                    val span = min(dur, 5000L)
                    val n = 20
                    for (k in 0 until n) {
                        val bmp = m2.getScaledFrameAtTime(
                            span * k / n * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, pw, ph
                        )
                        if (bmp != null) frames.add(bmp)
                    }
                    m2.release()
                } catch (e: Exception) {
                    // No preview frames. Analysis can still work.
                }

                runOnUiThread {
                    if (frames.isNotEmpty()) {
                        preview.renderer.sourceFrames = frames
                        preview.renderer.hint = "Original video. Tap Analyze subject for depth."
                        // Colour the app from the video
                        palette = Palette.fromBitmap(frames[frames.size / 2])
                        Palette.save(prefs, palette)
                        applyPalette(true)
                    }
                    srcFile = f
                    setStatus(
                        String.format(
                            Locale.US,
                            "Video ready: %.1f s, %d x %d. Tap Analyze subject.",
                            dur / 1000f, w, h
                        )
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("Couldn't read that video. Try another one.") }
            }
        }.start()
    }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startAnalysisNow() }

    private fun startOrCancelAnalysis() {
        if (AnalyzeService.running) {
            AnalyzeService.cancel(this)
            return
        }
        val f = srcFile
        if (f == null || !f.exists()) {
            toast("Import a video first.")
            return
        }
        // Android 13 and later ask before notifications are allowed. Analysis runs either way.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("askednotif", false)
        ) {
            prefs.edit().putBoolean("askednotif", true).apply()
            askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startAnalysisNow()
    }

    private fun startAnalysisNow() {
        val f = srcFile
        if (f == null || !f.exists() || AnalyzeService.running) return
        val maxDim = when (prefs.getInt("quality", 1)) {
            0 -> 720
            2 -> 1280
            else -> 960
        }
        val targetFps = Config.FPS[prefs.getInt("fpsidx", 2).coerceIn(0, Config.FPS.lastIndex)]
        AnalyzeService.start(
            this, f.absolutePath, targetFps, maxDim, prefs.getInt("secs", 8),
            prefs.getInt("sens", 0), prefs.getInt("kind", 0)
        )
        analyzeBtn.text = "Cancel"
        setStatus("Analysing in the background. You can leave the app. A notification will tell you when it is done.")
    }

    /** Shows what the background analysis is doing, or its result if it finished while we were away. */
    private fun syncAnalysis() {
        if (AnalyzeService.running) {
            analyzeBtn.text = "Cancel"
            progress.progress = (AnalyzeService.progress * 100).toInt()
            setStatus(AnalyzeService.message)
            return
        }
        analyzeBtn.text = "Analyze subject"
        val out = AnalyzeService.last
        if (AnalyzeService.pendingResult && out != null) {
            AnalyzeService.pendingResult = false
            onAnalysisFinished(out, AnalyzeService.lastTargetFps)
        }
    }

    private fun onAnalysisFinished(out: Analyzer.Outcome, targetFps: Int) {
        if (out.error == null && AnalyzeService.lastKind == 2) {
            // AI tracker: the frames are ready; now the subject is marked and followed in the editor
            progress.progress = 100
            preview.renderer.sourceFrames = null
            preview.renderer.hint = null
            preview.renderer.reload()
            showResultThumbs()
            setStatus(
                "Frames ready (${out.frames}). Now tap your subject in the editor, check the yellow outline, " +
                    "press Add to subject, then Apply."
            )
            startActivity(Intent(this, MaskEditorActivity::class.java).putExtra("start_ai", true))
            return
        }
        if (out.error == null) {
            progress.progress = 100
            preview.renderer.sourceFrames = null
            preview.renderer.hint = null
            preview.renderer.reload()
            showResultThumbs()
            var msg = "Done: ${out.frames} frames. Subject found in ${out.subjectPct}% of them, " +
                "covering about ${out.coveragePct}% of the picture. " +
                "Frames taken at ${out.fps} per second, played at $targetFps."
            if (out.failedPct > 20) {
                msg += " In ${out.failedPct}% of frames the detector marked the whole picture as the subject, " +
                    "so those frames have no depth. Set Detection strength to Strict or Very strict and analyze again."
            } else if (out.subjectPct < 30) {
                msg += " That's low. This works best with a clear subject in frame."
            } else if (out.coveragePct > 60) {
                msg += " The subject fills most of the frame, so a clock behind it would be hidden. " +
                    "Set the clock parts to Above subject."
            }
            setStatus(msg)
            autoPlaceClock()
        } else {
            progress.progress = 0
            setStatus(out.error)
        }
    }

    /** Moves the clock to the screen height where the person covers the least. */
    private fun autoPlaceClock() {
        val f = File(FrameStore.dir(this), "rows.txt")
        if (!f.exists()) {
            toast("Analyze a video first.")
            return
        }
        val rows = try {
            f.readText().trim().split(" ").map { it.toFloat() }
        } catch (e: Exception) {
            null
        }
        if (rows == null || rows.size < 100) {
            toast("Analyze the video again.")
            return
        }
        val block = when (prefs.getInt("style", 0)) { 1 -> 24; 2 -> 42; else -> 14 }
        var best = 4
        var bestScore = Float.MAX_VALUE
        var y = 4
        while (y <= 60 && y + block <= 96) {
            var s = 0f
            for (r in y until y + block) {
                // The video is zoomed 10% to leave room for the depth shift
                val fr = (50f + (r - 50f) / 1.10f).toInt().coerceIn(0, 99)
                s += rows[fr]
            }
            val score = s / block
            if (score < bestScore - 0.005f) {
                bestScore = score
                best = y
            }
            y++
        }
        prefs.edit().putInt("posy", best * 10).apply()
        ySlider.value = best.toFloat()
        val pct = (bestScore * 100).toInt()
        toast(
            if (pct > 40) "The person covers most of the screen. Set the clock parts to Above subject so they stay visible."
            else "Clock moved to the clearest spot. The person covers about $pct% there."
        )
    }

    private fun showResultThumbs() {
        val dir = FrameStore.dir(this)
        val bgF = File(dir, "bg_0000.jpg")
        val fgF = File(dir, "fg_0000.png")
        if (!bgF.exists() || !fgF.exists()) {
            resultBox.visibility = View.GONE
            return
        }
        val o = BitmapFactory.Options().apply { inSampleSize = 4 }
        thumbBg.setImageBitmap(BitmapFactory.decodeFile(bgF.path, o))
        thumbSub.setImageBitmap(BitmapFactory.decodeFile(fgF.path, o))
        resultBox.visibility = View.VISIBLE
    }

    private fun fontDir() = File(filesDir, "fonts").apply { mkdirs() }

    /** Adds the picked font to the app's font library and uses it for the list it was picked from. */
    private fun onFontPicked(uri: Uri) {
        try {
            var name = "font.ttf"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0) ?: name
            }
            val safe = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(60).ifBlank { "font.ttf" }
            val dst = File(fontDir(), safe)
            contentResolver.openInputStream(uri)!!.use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            }
            if (Typeface.Builder(dst).build() == null) {
                dst.delete()
                toast("Couldn't read that font. Use a .ttf or .otf file.")
                return
            }
            prefs.edit().putString(pendingFontKey, "file:$safe").apply()
            rebuildMenu()
        } catch (e: Exception) {
            toast("Couldn't read that font.")
        }
    }

    // ---------------------------------------------------------------- look

    private fun alphaOf(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun checkedList(checked: Int, normal: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(checked, normal)
    )

    /** Paints the video's colours onto the backdrop, buttons, sliders and title. */
    private fun applyPalette(animate: Boolean) {
        backdrop.setColors(palette, animate)
        liquids.forEach { it.setColors(palette[0], palette[1]) }
        val acc = palette[0]
        accentButtons.forEach { it.backgroundTintList = ColorStateList.valueOf(acc) }
        toggleButtons.forEach { it.backgroundTintList = checkedList(alphaOf(acc, 0xAA), Color.TRANSPARENT) }
        sliders.forEach {
            it.thumbTintList = ColorStateList.valueOf(Color.WHITE)
            it.trackActiveTintList = ColorStateList.valueOf(acc)
            it.trackInactiveTintList = ColorStateList.valueOf(0x33FFFFFF)
        }
        progress.setIndicatorColor(acc)
        progress.trackColor = 0x22FFFFFF
        val light = IntArray(3) { ColorUtils.blendARGB(palette[it], Color.WHITE, 0.35f) }
        titleTv.paint.shader = LinearGradient(
            0f, 0f, dp(230).toFloat(), 0f, light, null, Shader.TileMode.CLAMP
        )
        titleTv.invalidate()
    }

    /** Black liquid glass whose edge and reflection take the video's colours. */
    private fun glass(radius: Float): Drawable {
        val d = LiquidDrawable(radius, resources.displayMetrics.density * 1.5f, palette[0], palette[1])
        liquids.add(d)
        return d
    }

    private fun newCard(parent: LinearLayout = cardParent, top: Int = 14): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = glass(dp(28).toFloat())
        }
        parent.addView(c, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) })
        return c
    }

    // ---------------------------------------------------------------- view helpers

    private fun setStatus(s: String) {
        statusTv.text = s
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, size: Float, bold: Boolean = false, muted: Boolean = false) =
        TextView(this).apply {
            text = s
            textSize = size
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            if (muted) alpha = 0.72f
            setPadding(0, dp(4), 0, dp(4))
        }

    private fun header(s: String) = text(s, 20f, bold = true).apply {
        setPadding(0, 0, 0, dp(8))
    }

    private fun label(s: String) = text(s, 13f, muted = true).apply {
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun accentButton(label: String, onClick: () -> Unit): MaterialButton {
        val b = MaterialButton(this).apply {
            text = label
            isAllCaps = false
            cornerRadius = dp(22)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { onClick() }
        }
        accentButtons.add(b)
        return b
    }

    private fun glassButton(label: String, onClick: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            isAllCaps = false
            cornerRadius = dp(22)
            setTextColor(Color.WHITE)
            strokeColor = ColorStateList.valueOf(0x55FFFFFF)
            setOnClickListener { onClick() }
        }

    private fun toggle(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): MaterialButtonToggleGroup {
        val group = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val ids = ArrayList<Int>()
        labels.forEach { l ->
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            b.id = View.generateViewId()
            b.text = l
            b.isAllCaps = false
            b.setTextColor(Color.WHITE)
            b.strokeColor = ColorStateList.valueOf(0x55FFFFFF)
            // Let labels fit in narrow buttons (4 to 6 choices in a row), instead of being cut off
            b.minWidth = 0
            b.minimumWidth = 0
            b.maxLines = 1
            b.setPadding(dp(2), b.paddingTop, dp(2), b.paddingBottom)
            b.textSize = when {
                labels.size >= 6 -> 11f
                labels.size >= 4 -> 12f
                else -> 14f
            }
            b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            group.addView(b)
            ids.add(b.id)
            toggleButtons.add(b)
        }
        group.check(ids[selected.coerceIn(0, ids.size - 1)])
        group.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) onSelect(ids.indexOf(checkedId))
        }
        return group
    }

    /** A slider with its name and value on one line. [onUser] runs only when the person moves it. */
    private fun slider(
        title: String, from: Int, to: Int, start: Int, suffix: String, onUser: (Int) -> Unit
    ): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val name = text(title, 14f).apply { setPadding(0, dp(12), 0, 0) }
        val valueTv = text("", 14f).apply { setPadding(0, dp(12), 0, 0) }
        row.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valueTv)
        val begin = start.coerceIn(from, to)
        valueTv.text = "$begin$suffix"
        val s = Slider(this).apply {
            valueFrom = from.toFloat()
            valueTo = to.toFloat()
            stepSize = 1f
            this.value = begin.toFloat()
            addOnChangeListener { _, v, fromUser ->
                valueTv.text = "${v.toInt()}$suffix"
                if (fromUser) onUser(v.toInt())
            }
        }
        sliders.add(s)
        box.addView(row)
        box.addView(s)
        return box
    }

    private fun plainSwitch(title: String, onChange: (Boolean) -> Unit) = MaterialSwitch(this).apply {
        text = title
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    private fun switchRow(title: String, key: String, def: Boolean) = MaterialSwitch(this).apply {
        text = title
        isChecked = prefs.getBoolean(key, def)
        setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply() }
    }

    private fun currentFill(): Int =
        if (prefs.contains("fill")) prefs.getInt("fill", 0).coerceIn(0, 4)
        else if (prefs.getBoolean("glass", false)) 3 else 0

    private class Look(
        val name: String, val style: Int, val font: String, val fill: Int, val tall: Int,
        val weight: Int, val size: Int, val colon: Boolean, val color: Int, val align: Int
    )

    private fun presetRow(): View {
        val auto = Config.AUTO
        val looks = listOf(
            Look("Video-tint stack", 1, "condensed-bold", 4, 190, 55, 125, true, auto, 1),
            Look("Huge outline stack", 1, "condensed-bold", 1, 190, 40, 125, true, 0xFFF2E3C2.toInt(), 1),
            Look("Soft blur stack", 1, "condensed-bold", 2, 180, 55, 125, true, auto, 1),
            Look("Glass tall line", 0, "condensed-bold", 3, 230, 45, 100, false, 0xFFFFFFFF.toInt(), 1),
            Look("Bold warm line", 0, "condensed-bold", 0, 160, 50, 100, false, 0xFFFF8A3D.toInt(), 0),
            Look("Day & date block", 2, "condensed-bold", 0, 150, 55, 100, true, 0xFFFF8A3D.toInt(), 0),
            Look("Serif italic", 0, "serif-italic", 0, 100, 0, 55, true, 0xFFFFFFFF.toInt(), 1)
        )
        val scroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        looks.forEach { l ->
            row.addView(
                glassButton(l.name) {
                    prefs.edit()
                        .putInt("style", l.style).putString("font", l.font).putInt("fill", l.fill)
                        .putInt("tall", l.tall).putInt("weight", l.weight).putInt("wide", 100).putInt("glow", 0).putInt("fade", 0).putInt("hfade", 0).putInt("mfade", 0).remove("glowcolor").putInt("blur", 0).putInt("glowdir", 0).putInt("blurdir", 0).remove("hdx").remove("hdy").remove("mdx").remove("mdy").remove("ddx").remove("ddy").remove("hourcolor").remove("mincolor").remove("hglow").remove("mglow").remove("hblur").remove("mblur").remove("hglowcolor").remove("mglowcolor").remove("hglowdir").remove("mglowdir").remove("hblurdir").remove("mblurdir").remove("hfont").remove("mfont").remove("hfill").remove("mfill").putInt("size", l.size).putBoolean("colon", l.colon)
                        .putInt("clockcolor", l.color).remove("datecolor")
                        .putInt("align", l.align).putInt("posx", -1)
                        .apply()
                    // The controls were built from the old settings, so rebuild them and stay where we are
                    rebuildMenu()
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
            )
        }
        scroll.addView(row)
        return scroll
    }

    /** Extra words placed behind or in front of the subject, drawn in the clock's look. */
    private fun buildTextSection() {
        card(
            "Text on the wallpaper",
            "Any words, like SMILE behind the person, up to four lines. Turn on Move and resize next to the preview to drag or pinch it."
        )
        val input = android.widget.EditText(this).apply {
            hint = "Type text (empty = off)"
            setText(prefs.getString("txt", "") ?: "")
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            background = glass(dp(16).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minLines = 1
            maxLines = 4
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    prefs.edit().putString("txt", e?.toString() ?: "").apply()
                }
            })
        }
        col.addView(input, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        col.addView(fontChoice("Text font", "tfont"))
        col.addView(text("Uses the clock's letter style, glow and opacity.", 12f, muted = true))
        col.addView(label("Layer"))
        col.addView(toggle(listOf("Behind subject", "In front of subject"), if (prefs.getBoolean("txtabove", false)) 1 else 0) {
            prefs.edit().putBoolean("txtabove", it == 1).apply()
        })
        val b1 = slider("Text size (or pinch it in the preview)", 20, 300, prefs.getInt("txtsize", 100), "%") {
            prefs.edit().putInt("txtsize", it).apply()
        }
        txtSizeSlider = (b1 as LinearLayout).getChildAt(1) as Slider
        col.addView(label("Text color"))
        col.addView(colorRow(false, "txtcolor", true))
        card("Text size and place")
        col.addView(b1.also { (it.parent as? ViewGroup)?.removeView(it) })
        val b2 = slider("Left to right (or drag it)", 0, 100, prefs.getInt("txtx", 500) / 10, "%") {
            prefs.edit().putInt("txtx", it * 10).apply()
        }
        txtXSlider = (b2 as LinearLayout).getChildAt(1) as Slider
        col.addView(b2)
        val b3 = slider("Top to bottom", 0, 95, prefs.getInt("txty", 700) / 10, "%") {
            prefs.edit().putInt("txty", it * 10).apply()
        }
        txtYSlider = (b3 as LinearLayout).getChildAt(1) as Slider
        col.addView(b3)
    }

    private fun notifAccessOn(): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun refreshNotifStatus() {
        notifStatus?.text = if (notifAccessOn())
            "Notification access is on. The clock will rise when notifications arrive on the lock screen."
        else
            "Notification access is off. Allow it so the app can count your notifications."
    }

    private fun buildNotificationSection() {
        card("Lock screen notifications")
        col.addView(
            text(
                "Android draws the notifications itself, over the wallpaper, so the wallpaper can't see them or their " +
                    "scrolling. It can count them: with Notification access allowed, the clock moves up and shrinks " +
                    "a little as more pile up, then settles back when they are cleared. Only the number is used, " +
                    "never what the notifications say.",
                12f, muted = true
            )
        )
        col.addView(switchRow("Move the clock up for notifications", "notifmove", true))
        col.addView(slider("Move up by (at most)", 5, 45, prefs.getInt("notiflift", 22), "%") {
            prefs.edit().putInt("notiflift", it).apply()
        })
        col.addView(slider("Shrink by (at most)", 0, 40, prefs.getInt("notifshrink", 15), "%") {
            prefs.edit().putInt("notifshrink", it).apply()
        })
        col.addView(slider("Try it in the preview: pretend notifications", 0, 8, prefs.getInt("notiftest", 0), "") {
            prefs.edit().putInt("notiftest", it).apply()
        })
        col.addView(text("Show the preview on Lock to see it.", 12f, muted = true))
        notifStatus = text("", 13f)
        col.addView(notifStatus)
        refreshNotifStatus()
        col.addView(
            glassButton("Allow notification access") {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )
    }

    /** Glow and blur controls for just the hours ("h") or just the minutes ("m"). */
    private fun partGlowBlur(title: String, k: String) {
        fun gi(key: String, def: Int) = prefs.getInt(k + key, prefs.getInt(key, def))
        card(title, "Starts from the shared settings until you change it here.")
        col.addView(slider("Glow", 0, 100, gi("glow", 0), "%") { prefs.edit().putInt(k + "glow", it).apply() })
        col.addView(label("Glow color"))
        col.addView(colorRow(false, k + "glowcolor", true))
        col.addView(choiceRow("Glow is strongest at", Dirs, k + "glowdir", prefs.getInt("glowdir", 0)))
        col.addView(slider("Letter blur", 0, 100, gi("blur", 0), "%") { prefs.edit().putInt(k + "blur", it).apply() })
        col.addView(choiceRow("Blur is strongest at", Dirs, k + "blurdir", prefs.getInt("blurdir", 0)))
        col.addView(
            glassButton("Use the shared settings") {
                prefs.edit().remove(k + "glow").remove(k + "glowcolor").remove(k + "glowdir")
                    .remove(k + "blur").remove(k + "blurdir").apply()
                rebuildMenu()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )
    }

    private val Dirs = listOf(
        "Everywhere", "Top", "Bottom", "Left", "Right",
        "Top left corner", "Top right corner", "Bottom left corner", "Bottom right corner"
    )

    /** A button that shows the current choice and opens a list to change it. */
    private fun choiceRow(title: String, options: List<String>, key: String, def: Int): View {
        fun shown() = "$title: ${options[prefs.getInt(key, def).coerceIn(0, options.lastIndex)]}"
        val b = glassButton(shown()) {}
        b.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(
                    options.toTypedArray(), prefs.getInt(key, def).coerceIn(0, options.lastIndex)
                ) { d, i ->
                    prefs.edit().putInt(key, i).apply()
                    b.text = shown()
                    d.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        b.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        return b
    }

    /**
     * A button showing the chosen font; it opens the list of built-in and imported fonts, with an
     * entry to import a new one. With [allowSame], "Same as clock" follows the main clock font.
     */
    private fun fontChoice(title: String, key: String, allowSame: Boolean = true): View {
        val names = ArrayList<String>()
        val values = ArrayList<String?>()
        if (allowSame) {
            names.add("Same as clock")
            values.add(null)
        }
        Config.FONTS.forEachIndexed { i, f ->
            names.add(Config.FONT_LABELS[i])
            values.add(f)
        }
        if (File(filesDir, "clock_font.bin").exists()) {
            names.add("Imported: " + (prefs.getString("fontname", "font") ?: "font"))
            values.add("custom")
        }
        fontDir().listFiles()?.sortedBy { it.name.lowercase() }?.forEach {
            names.add("Imported: " + it.nameWithoutExtension)
            values.add("file:" + it.name)
        }
        names.add("+ Import a font (.ttf or .otf)…")
        fun indexNow(): Int {
            val cur = prefs.getString(key, null)
            if (cur.isNullOrBlank()) return if (allowSame) 0 else values.indexOf("sans-serif-medium").coerceAtLeast(0)
            return values.indexOf(cur).coerceAtLeast(0)
        }
        fun shown() = "$title: ${names[indexNow()]}"
        val b = glassButton(shown()) {}
        b.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(names.toTypedArray(), indexNow()) { d, i ->
                    d.dismiss()
                    if (i == names.lastIndex) {
                        pendingFontKey = key
                        pickFont.launch(arrayOf("*/*"))
                        return@setSingleChoiceItems
                    }
                    val v = values[i]
                    if (v == null) prefs.edit().remove(key).apply() else prefs.edit().putString(key, v).apply()
                    b.text = shown()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        b.layoutParams = full()
        return b
    }

    private fun hexOf(c: Int) = String.format(Locale.US, "#%06X", c and 0xFFFFFF)

    private fun paintAllColors() = colorPainters.forEach { it() }

    /** Preset colours, a colour wheel for any other colour and, for the date, "Same" as the clock. */
    private fun colorRow(isDate: Boolean, keyOverride: String? = null, followsClock: Boolean = isDate): View {
        val key = keyOverride ?: if (isDate) "datecolor" else "clockcolor"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        fun current(): Int {
            val c = Config.load(prefs)
            return if (prefs.contains(key)) prefs.getInt(key, c.clockColor) else c.clockColor
        }

        var same: TextView? = null
        if (followsClock) {
            same = TextView(this).apply {
                text = "Same"
                textSize = 13f
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = glass(dp(18).toFloat())
                setOnClickListener {
                    prefs.edit().remove(key).apply()
                    paintAllColors()
                }
            }
            row.addView(same, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(12) })
        }

        val presets = ArrayList<View>()
        Config.COLORS.forEach { c ->
            val v = View(this)
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
            }
            v.setOnClickListener {
                prefs.edit().putInt(key, c).apply()
                paintAllColors()
            }
            presets.add(v)
            row.addView(v, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
        }

        fun chip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = glass(dp(18).toFloat())
            setOnClickListener { onClick() }
        }
        val autoChip = chip("Auto") {
            prefs.edit().putInt(key, Config.AUTO).apply()
            paintAllColors()
        }
        row.addView(autoChip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(12) })
        val pickChip = chip("From video") {
            pickFromVideo { c ->
                prefs.edit().putInt(key, c).apply()
                paintAllColors()
            }
        }
        row.addView(pickChip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(12) })

        val wheel = View(this)
        wheel.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.SWEEP_GRADIENT
            colors = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) }
        }
        wheel.setOnClickListener {
            pickColor(if (current() == Config.AUTO) Color.WHITE else current()) { c ->
                prefs.edit().putInt(key, c).apply()
                paintAllColors()
            }
        }
        row.addView(wheel, LinearLayout.LayoutParams(dp(40), dp(40)))

        colorPainters.add {
            val following = followsClock && !prefs.contains(key)
            val cur = current()
            var matched = false
            presets.forEachIndexed { i, v ->
                val sel = !following && cur == Config.COLORS[i] && cur != Config.AUTO
                if (sel) matched = true
                (v.background as GradientDrawable).setStroke(
                    if (sel) dp(3) else dp(1), if (sel) Color.WHITE else 0x66FFFFFF
                )
            }
            val isAuto = !following && cur == Config.AUTO
            autoChip.alpha = if (isAuto) 1f else 0.6f
            val wheelSel = !following && !matched && !isAuto
            (wheel.background as GradientDrawable).setStroke(
                if (wheelSel) dp(3) else dp(1), if (wheelSel) Color.WHITE else 0x66FFFFFF
            )
            same?.alpha = if (following) 1f else 0.6f
        }
        paintAllColors()
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    /** Shows the current video frame. Touch it to pick the colour under your finger. */
    private fun pickFromVideo(onPick: (Int) -> Unit) {
        val bmp = preview.renderer.lastBg
        if (bmp == null) {
            toast("Import a video first.")
            return
        }
        var picked = Color.WHITE
        val chip = View(this)
        chip.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(picked)
            setStroke(dp(2), Color.WHITE)
        }
        val hex = TextView(this).apply {
            textSize = 15f
            text = "Touch the picture"
        }
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
            setOnTouchListener { v, e ->
                val s = min(v.width / bmp.width.toFloat(), v.height / bmp.height.toFloat())
                val ox = (v.width - bmp.width * s) / 2f
                val oy = (v.height - bmp.height * s) / 2f
                val bx = ((e.x - ox) / s).toInt()
                val by = ((e.y - oy) / s).toInt()
                if (bx in 0 until bmp.width && by in 0 until bmp.height) {
                    // Average a small patch so one noisy pixel doesn't decide the colour
                    var r = 0
                    var g = 0
                    var b = 0
                    var n = 0
                    for (yy in max(0, by - 3)..min(bmp.height - 1, by + 3)) {
                        for (xx in max(0, bx - 3)..min(bmp.width - 1, bx + 3)) {
                            val p = bmp.getPixel(xx, yy)
                            r += (p shr 16) and 0xFF
                            g += (p shr 8) and 0xFF
                            b += p and 0xFF
                            n++
                        }
                    }
                    picked = Color.rgb(r / n, g / n, b / n)
                    (chip.background as GradientDrawable).setColor(picked)
                    hex.text = hexOf(picked)
                }
                true
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        box.addView(iv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380)))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(chip, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(12) })
        row.addView(hex)
        box.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        AlertDialog.Builder(this)
            .setTitle("Pick a colour from the video")
            .setView(box)
            .setPositiveButton("Use this colour") { _, _ -> onPick(picked) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Colour wheel dialog: pick hue and strength on the wheel, brightness on the slider. */
    private fun pickColor(initial: Int, onPick: (Int) -> Unit) {
        val wheel = ColorWheelView(this)
        wheel.setColor(initial)

        val chip = View(this)
        chip.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(initial)
            setStroke(dp(2), Color.WHITE)
        }
        val hex = TextView(this).apply {
            textSize = 15f
            text = hexOf(initial)
        }
        wheel.onChange = { c ->
            (chip.background as GradientDrawable).setColor(c)
            hex.text = hexOf(c)
        }

        val hsv = FloatArray(3)
        Color.colorToHSV(initial, hsv)
        val bright = Slider(this).apply {
            valueFrom = 0f
            valueTo = 100f
            stepSize = 1f
            value = (hsv[2] * 100f).toInt().coerceIn(0, 100).toFloat()
            addOnChangeListener { _, v, fromUser ->
                if (fromUser) wheel.setValue(v / 100f)
            }
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(wheel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)))
        box.addView(text("Brightness", 13f, muted = true))
        box.addView(bright)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(chip, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(12) })
        row.addView(hex)
        box.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        AlertDialog.Builder(this)
            .setTitle("Pick a color")
            .setView(box)
            .setPositiveButton("Apply") { _, _ -> onPick(wheel.color) }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("From video") { _, _ -> pickFromVideo(onPick) }
            .show()
    }
}

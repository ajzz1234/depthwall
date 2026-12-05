package com.ajzz.depthwall

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val NAME = "depthwall"
    fun get(c: Context): SharedPreferences = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}

/** Everything the wallpaper and the in-app preview need to draw one frame. */
data class Config(
    val style: Int,          // 0 = OxygenOS (one line), 1 = HyperOS (stacked)
    val align: Int,          // 0 = left, 1 = center, 2 = right (how the clock lines up on its anchor)
    val hourAbove: Boolean,  // hours (and the colon) above the subject
    val minAbove: Boolean,   // minutes above the subject
    val dateAbove: Boolean,  // date above the subject
    val sizePct: Int,
    val posX: Int,           // anchor, 0..1000 of screen width. -1 = use the side setting
    val posY: Int,           // top of the clock, 0..1000 of screen height
    val clockColor: Int,     // any colour, including the wheel
    val dateColor: Int,
    val opacity: Int,        // clock opacity, 10..100
    val glass: Boolean,      // frosted-glass clock (fill == 3)
    val fill: Int,           // 0 solid, 1 outline, 2 soft/blurred, 3 frosted glass, 4 video-tinted
    val weight: Int,         // extra letter thickness, 0..100
    val glow: Int,           // soft glow around the letters, 0..100
    val fade: Int,           // fade the letters out along their height, 0..100
    val fadeDir: Int,        // 0 = fade at the top, 1 = fade at the bottom
    val wide: Int,           // digit width stretch in percent, 100 = normal
    val clockGyro: Boolean,  // the clock and date move with the motion sensor
    val clockTilt: Int,      // how far, 0..100
    val touchPop: Boolean,   // the clock bounces when touched
    val touchRipple: Boolean, // rings spread from the touch
    val glowColor: Int,
    val glowDir: Int,        // 0 everywhere, 1..4 top/bottom/left/right, 5..8 corners: where the glow is strongest
    val blur: Int,           // blur on the letters, 0..100
    val blurDir: Int,        // same directions: where the blur is strongest, fading to sharp at the opposite side
    // Glow and blur for the hours and the minutes. They follow the shared settings until set.
    val hourGlow: Int, val hourGlowColor: Int, val hourGlowDir: Int, val hourBlur: Int, val hourBlurDir: Int,
    val minGlow: Int, val minGlowColor: Int, val minGlowDir: Int, val minBlur: Int, val minBlurDir: Int,
    val hourDx: Int, val hourDy: Int, val minDx: Int, val minDy: Int,  // shifts in 1/1000 of screen width and height
    val dateDx: Int, val dateDy: Int,
    val textFont: String,
    val fillSoft: Int,       // 0..100 width of the gradient edge of the background fill
    val notifMove: Boolean,  // lift the clock when notifications arrive on the lock screen
    val notifLift: Int,      // how far at most, percent of the screen height
    val notifShrink: Int,    // how much smaller at most, percent
    val notifTest: Int,      // preview only: pretend this many notifications
    val hourColor: Int,
    val minColor: Int,
    val hourFill: Int,       // letter style for the hours
    val minFill: Int,
    val hourFont: String,
    val minFont: String,
    val hourFade: Int,       // 0..100, fades the hours toward one end
    val hourFadeDir: Int,    // 0 top, 1 bottom, 2 left, 3 right
    val minFade: Int,
    val minFadeDir: Int,
    val tall: Int,           // digit height stretch in percent, 100 = normal
    val colon: Boolean,      // show the colon in the one-line style
    val text: String,        // extra text placed behind or above the subject, empty = off
    val textAbove: Boolean,
    val textSize: Int,
    val textX: Int,          // 0..1000 of screen width, centre of the text
    val textY: Int,          // 0..1000 of screen height, top of the text
    val textColor: Int,
    val fps: Int,            // playback rate: 24, 30, 60 or 120
    val font: String,        // a name from FONTS, or "custom"
    val depth: Int,
    val invert: Boolean,
    val gyro: Boolean,       // tilt the picture with the phone's motion sensor
    val blurUnder: Boolean,  // blur the original subject that sits under the cut-out copy
    val pingPong: Boolean,
    val showDate: Boolean,
    val clockOnLock: Boolean,
    val clockOnHome: Boolean,
    val frameVersion: Long
) {
    val touchFx: Boolean get() = touchPop || touchRipple

    companion object {
        /** Colour value meaning "pick it from the video". */
        const val AUTO = 0x00000001

        val COLORS = intArrayOf(
            0xFFFFFFFF.toInt(),
            0xFFF2CC8F.toInt(),
            0xFF7FE3FF.toInt(),
            0xFFFF8A65.toInt(),
            0xFF111111.toInt()
        )

        val FPS = intArrayOf(24, 30, 60, 120)

        val FONTS = listOf(
            "sans-serif", "sans-serif-light", "sans-serif-medium",
            "sans-serif-condensed", "sans-serif-black", "serif", "monospace", "cursive",
            "condensed-bold", "serif-italic", "sans-bold", "condensed-light"
        )
        val FONT_LABELS = listOf(
            "Sans", "Sans light", "Sans medium",
            "Condensed", "Black", "Serif", "Mono", "Script",
            "Tall bold (huge digits)", "Serif italic", "Sans bold", "Tall light"
        )

        private fun fillMode(p: SharedPreferences): Int =
            if (p.contains("fill")) p.getInt("fill", 0).coerceIn(0, 4)
            else if (p.getBoolean("glass", false)) 3 else 0

        fun load(p: SharedPreferences): Config {
            // Older versions had one "above" switch for the whole clock
            val legacy = p.getBoolean("above", false)
            val legacyColor = COLORS[p.getInt("color", 0).coerceIn(0, COLORS.lastIndex)]
            val clock = p.getInt("clockcolor", legacyColor)
            // No date colour chosen means it follows the clock colour
            val date = if (p.contains("datecolor")) p.getInt("datecolor", clock) else clock
            return Config(
                style = p.getInt("style", 0),
                align = p.getInt("align", 1),
                hourAbove = p.getBoolean("hourabove", legacy),
                minAbove = p.getBoolean("minabove", legacy),
                dateAbove = p.getBoolean("dateabove", legacy),
                sizePct = p.getInt("size", 100),
                posX = p.getInt("posx", -1),
                posY = p.getInt("posy", 120),
                clockColor = clock,
                dateColor = date,
                opacity = p.getInt("opacity", 100).coerceIn(10, 100),
                glass = fillMode(p) == 3,
                fill = fillMode(p),
                weight = p.getInt("weight", 0).coerceIn(0, 100),
                glow = p.getInt("glow", 0).coerceIn(0, 100),
                fade = p.getInt("fade", 0).coerceIn(0, 100),
                fadeDir = p.getInt("fadedir", 0),
                wide = p.getInt("wide", 100).coerceIn(50, 250),
                clockGyro = p.getBoolean("clockgyro", false),
                clockTilt = p.getInt("clocktilt", 50).coerceIn(0, 100),
                touchPop = p.getBoolean("touchpop", p.getBoolean("touchfx", true)),
                touchRipple = p.getBoolean("touchripple", p.getBoolean("touchfx", true)),
                glowColor = if (p.contains("glowcolor")) p.getInt("glowcolor", clock) else clock,
                glowDir = p.getInt("glowdir", 0).coerceIn(0, 8),
                blur = p.getInt("blur", 0).coerceIn(0, 100),
                blurDir = p.getInt("blurdir", 0).coerceIn(0, 8),
                hourGlow = p.getInt("hglow", p.getInt("glow", 0)).coerceIn(0, 100),
                hourGlowColor = if (p.contains("hglowcolor")) p.getInt("hglowcolor", clock)
                    else if (p.contains("glowcolor")) p.getInt("glowcolor", clock) else clock,
                hourGlowDir = p.getInt("hglowdir", p.getInt("glowdir", 0)).coerceIn(0, 8),
                hourBlur = p.getInt("hblur", p.getInt("blur", 0)).coerceIn(0, 100),
                hourBlurDir = p.getInt("hblurdir", p.getInt("blurdir", 0)).coerceIn(0, 8),
                minGlow = p.getInt("mglow", p.getInt("glow", 0)).coerceIn(0, 100),
                minGlowColor = if (p.contains("mglowcolor")) p.getInt("mglowcolor", clock)
                    else if (p.contains("glowcolor")) p.getInt("glowcolor", clock) else clock,
                minGlowDir = p.getInt("mglowdir", p.getInt("glowdir", 0)).coerceIn(0, 8),
                minBlur = p.getInt("mblur", p.getInt("blur", 0)).coerceIn(0, 100),
                minBlurDir = p.getInt("mblurdir", p.getInt("blurdir", 0)).coerceIn(0, 8),
                hourDx = p.getInt("hdx", 0).coerceIn(-600, 600),
                hourDy = p.getInt("hdy", 0).coerceIn(-600, 600),
                minDx = p.getInt("mdx", 0).coerceIn(-600, 600),
                minDy = p.getInt("mdy", 0).coerceIn(-600, 600),
                dateDx = p.getInt("ddx", 0).coerceIn(-600, 600),
                dateDy = p.getInt("ddy", 0).coerceIn(-600, 600),
                textFont = (p.getString("tfont", "") ?: "").ifBlank { p.getString("font", "sans-serif-medium") ?: "sans-serif-medium" },
                fillSoft = p.getInt("fillsoft", 30).coerceIn(0, 100),
                notifMove = p.getBoolean("notifmove", true),
                notifLift = p.getInt("notiflift", 22).coerceIn(5, 45),
                notifShrink = p.getInt("notifshrink", 15).coerceIn(0, 40),
                notifTest = p.getInt("notiftest", 0).coerceIn(0, 8),
                hourColor = if (p.contains("hourcolor")) p.getInt("hourcolor", clock) else clock,
                minColor = if (p.contains("mincolor")) p.getInt("mincolor", clock) else clock,
                hourFill = p.getInt("hfill", -1).let { if (it < 0) fillMode(p) else it.coerceIn(0, 4) },
                minFill = p.getInt("mfill", -1).let { if (it < 0) fillMode(p) else it.coerceIn(0, 4) },
                hourFont = (p.getString("hfont", "") ?: "").ifBlank { p.getString("font", "sans-serif-medium") ?: "sans-serif-medium" },
                minFont = (p.getString("mfont", "") ?: "").ifBlank { p.getString("font", "sans-serif-medium") ?: "sans-serif-medium" },
                hourFade = p.getInt("hfade", 0).coerceIn(0, 100),
                hourFadeDir = p.getInt("hfadedir", 0).coerceIn(0, 3),
                minFade = p.getInt("mfade", 0).coerceIn(0, 100),
                minFadeDir = p.getInt("mfadedir", 1).coerceIn(0, 3),
                tall = p.getInt("tall", 100).coerceIn(80, 320),
                colon = p.getBoolean("colon", true),
                text = p.getString("txt", "") ?: "",
                textAbove = p.getBoolean("txtabove", false),
                textSize = p.getInt("txtsize", 100).coerceIn(20, 300),
                textX = p.getInt("txtx", 500),
                textY = p.getInt("txty", 700),
                textColor = if (p.contains("txtcolor")) p.getInt("txtcolor", clock) else clock,
                fps = FPS[p.getInt("fpsidx", 2).coerceIn(0, FPS.lastIndex)],
                font = p.getString("font", "sans-serif-medium") ?: "sans-serif-medium",
                depth = p.getInt("depth", 70),
                invert = p.getBoolean("invert", false),
                gyro = p.getBoolean("gyro", true),
                blurUnder = p.getBoolean("blurunder", false),
                pingPong = p.getBoolean("pingpong", true),
                showDate = p.getBoolean("date", true),
                clockOnLock = p.getBoolean("lockclock", true),
                clockOnHome = p.getBoolean("homeclock", true),
                frameVersion = p.getLong("ver", 0L)
            )
        }
    }
}

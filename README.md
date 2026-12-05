# DepthWall

> Android live wallpaper with an OxygenOS / HyperOS style 3D depth effect.

## Download (Android)

Get the latest APK from the **[Releases page](https://github.com/ajzz1234/depthwall/releases/latest)**
(direct link: [DepthWall-30Nov.apk](https://github.com/ajzz1234/depthwall/releases/latest/download/DepthWall-30Nov.apk)).
Open the file on your phone and allow installing from your browser/files app when asked.
Requires Android 11+ (minSdk 30) with a gyroscope; this is a debug-signed build.

Video live wallpaper with a OxygenOS / HyperOS style 3D depth effect.
The clock stays still. The background and the person shift against each other as you tilt the phone.

## Build the APK

### Option A: Android Studio
1. Open this folder in Android Studio (File > Open).
2. Wait for Gradle sync. Android Studio creates `local.properties` for you.
3. Build > Build APK(s). The file is `app/build/outputs/apk/debug/app-debug.apk`.

### Option B: command line
Needs JDK 17 and the Android SDK (platform 35).

    echo "sdk.dir=/path/to/Android/Sdk" > local.properties
    ./gradlew assembleDebug

### Option C: GitHub (no SDK on your computer)
Push this folder to a GitHub repo. Actions > Build APK > Run workflow.
Download `DepthWall-apk` from the finished run.

## Install

    adb install -r app-debug.apk

## Use
1. Open DepthWall. Tap Import video from gallery.
2. Tap Analyze subject. Keep the app open until it finishes. Check the result with Show subject mask.
3. Pick clock style, font and color. Hours, minutes and the date can each sit below or above the subject. Turn on Move clock and drag it on the preview to place it anywhere.
4. Set as wallpaper, then choose Home and lock screen.

## Files
- `Analyzer.kt`: splits the video into background and subject frames (ML Kit selfie segmentation, on the phone)
- `FrameStore.kt`: reads those frames back, a few ahead of time
- `DepthRenderer.kt`: draws background, clock, subject in order; the clock never moves
- `DepthWallpaperService.kt`: the live wallpaper
- `PreviewView.kt`: in-app preview using the same renderer
- `MainActivity.kt`: settings screen (frosted-glass cards over a gradient taken from your video)
- `Palette.kt`, `GradientBackdrop.kt`: pick colours from the video and draw the moving gradient

## If the build fails
- `supportsMultipleDisplays` error in `res/xml/wallpaper.xml`: delete that one line.
- Anything else: send the error text.


## Latest additions
- Subject overlay: the original video is never edited. The subject is a separate cut-out layered on top, so the background has no blurred outline.
  On tilt a faint duplicate edge can show; lower "Depth strength" to reduce it.
- Colour wheel for clock and date colours (date can follow the clock).
- Opacity slider and a frosted glass clock (blurs and tints what is behind the digits).
- Frame rate 24 / 30 / 60 / 120. Extraction is capped at 30 fps; 60/120 blend in-between frames.
- Pinch the clock in the preview to resize; drag to move (turn on "Move clock").
- Clock looks: Solid / Outline / Soft blur / Glass letters, digit height stretch, tall condensed and serif italic fonts, quick looks, optional colon.
- Text on the wallpaper: any words behind or in front of the subject, in the clock's look.
- "Blurred" under-subject mode paints the subject out from surrounding colours with a gradient edge.
- Preview stays pinned while the menu scrolls (on the left when the screen is wide).
- Black liquid UI: card edges and reflections use the video's colours.
- Letters: Thickness slider, Video-tint fill, Auto colour and a colour picker that samples the video.
- Drag and pinch the extra text in the preview, same as the clock.
- Menu keeps its scroll position; Quick looks sits above Letter style.
- Letters: Glow, Fade (top or bottom), Digit width stretch.
- Subject analysis runs as a background service with progress and finished notifications.
- Wake fix: playback restarts cleanly when the screen turns on, with a fallback to plain canvas drawing.
- Clock gyro is separate from the picture gyro. Touch pop and ripple on the clock (on/off).
- Hours and minutes each fade toward a chosen end (top, bottom, left, right) with their own slider; the other half stays bold.
- Glow has its own colour and spreads smoothly. Touch pop and ripple each have a switch in the Clock card.
- Hours and minutes each have their own colour, letter style and font.
- New "Day & date" template: small clock above huge block day and date.
- Glow and blur can be strongest at any side or corner and fade smoothly to nothing at the opposite side.
- Glow and blur can be set separately for the hours and the minutes (they follow the shared settings until changed).
- Lock screen notifications: with Notification access allowed, the clock moves up and shrinks as notifications pile up (only the count is used).
- Hours and minutes can be moved separately (touch drag with Move all / Hours / Minutes, or sliders).
- Performance: cached lettering shapes, glow and blur baked once, tilt sensor on its own thread with lighter smoothing, drawing at full refresh while anything moves, two decode workers, background fill only built when used.
- Menu split into tabs: Video, Clock, Colors, Letters, Glow & blur, Position, Text, Motion. Set as wallpaper sits next to the preview.
- Date moves separately (drag "Date" or sliders). Text has its own font; imported fonts go into a library shared by every font list.
- Background fill under the subject is tighter, ignores faint mask pixels, and has an Edge softness slider.
- Edit subject (Video tab): paint in, erase, or tap an object to keep only it or remove it (tracked through the video). Brush works on the whole video or one frame. Apply rewrites the subject frames; the originals are kept as orig_NNNN.png so edits can be undone. The fill behind the subject is rebuilt from the edited frames.
- Tap select (subject editor): tap an object or area; Auto/Object (ML Kit multi-subject) or Similar colour; Selection range slider; Add to subject / Erase from subject; tracked through the whole video or this frame only. Selections are saved in frames/regions and applied in order with brush strokes.
- Brush strokes can follow the video ("Whole video, follow it", the default): the painted area is tracked frame to frame with a patch-matching grid (StrokeTrack.kt) and warped onto each frame. "Whole video, fixed" keeps the old behaviour.
- AI tracker (Tap select → AI tracker): Meta EdgeTAM (Apache-2.0), ONNX export from onnx-community/EdgeTAM-ONNX, run with ONNX Runtime Android. Downloaded once (~40 MB) inside the app. Each frame is prompted with the previous outline's box and an inner point, moved by the picture motion; the best-continuing of the three outlines is kept. The older Object / Colour methods stay available.
- Brush can follow the video with the AI tracker too: the painted area is used as a hint, EdgeTAM finds the outline of what was painted over and tracks it.
- Follow-it brushing collects strokes on one frame first; "Track through video" tracks them all together (picture motion or AI tracker).
- AI tracker is now EdgeTAM's real video tracker with memory (jax-image-tools/edgetam-video-onnx, 4 graphs, downloaded once). The seed is exactly the painted/selected mask; every frame is matched against the seed frame plus the last 6 frames (memory attention). Graph chaining follows jutsuhq/edgetam-onnx (MIT); assets/edgetam_constants.json comes from that project (derived from the Apache-2.0 EdgeTAM weights).
- Video tab: "AI tracker" as a third choice next to People / Any object. Frames are prepared without ML Kit, then the editor opens on Tap select with the AI tracker so the subject is marked once and followed by EdgeTAM.

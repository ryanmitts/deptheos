# ADR-172: Photos show in the screen's colors: iOS and Android tag each picture with its space, and the desktop window follows its screen

## Status

Accepted.

## Context

Every picture the engine handed an app was previously 8-bit sRGB, so wide-gamut screens showed photos clipped to sRGB. Apple's RAW decoder on iOS hands over Display P3 (ADR-132), so the most common iOS stack held colors its own screen could show and never did. Saturation and white balance are judged by eye in Adjust (ADR-137), and an export in Display P3, Adobe RGB or ProPhoto (ADR-133) held colors the screen had cut off.

Two rules bound the design. A screen that is sRGB must show exactly what it showed before, bit for bit. And a picture must never shift color as it settles: Adjust's preview, its settled picture, Before and the compare panes must stay in the same space.

The engine can draw a picture in Display P3 (ADR-135). How an app gets it onto the screen differs by platform: iOS and Android tag each image and let the compositor convert it per screen, while a GPUI window on macOS is one surface whose bytes are interpreted in the window's single color space.

## Decision

### iOS

- **The engine is told the window's screen** (`ScreenGamutReader`, `ios/DeptheosMobile/Views/ScreenGamut.swift`): Display P3 when the trait collection's display gamut is P3, else sRGB, read when the window appears and whenever its gamut changes (such as moving to an external display). It is a setting, not a request: pictures already shown keep their tags for the system to convert, and the next picture draws in the new space.
- **Every picture is tagged from its own space.** `DisplayImage` carries `space` across the bridge, and `ios/DeptheosMobile/Engine/EngineBridge.swift` tags every `CGImage` with it — settled pictures, in-place Adjust previews (ADR-139), Before, compare panes, tiles and Retouch's canvas. Thumbnails and the live map are sRGB and tagged as such.

### macOS

- **The window follows its screen** (`crates/deptheos_gpui/src/color.rs`): Display P3 when the main window's screen supports it (`canRepresentDisplayGamut:`), else sRGB, read as the window opens, moves, changes screen or comes to the front. That updates the engine's screen space and tags every window's Metal layer with the space, which macOS converts per screen.
- **Theme and brand colors are generated in both spaces** (`script/tokens.mjs`: `crates/deptheos_gpui/themes/deptheos-p3.json` and `DISPLAY_P3` in `crates/deptheos_gpui/src/brand.rs`, ADR-160), so chrome keeps its colors in a P3 window. A change of space reinstalls the theme.
- **Pictures are converted at hand-off, as each tile is painted** (`crates/deptheos_gpui/src/images.rs`): a tile in another space than the window's (such as a thumbnail, the depth map or a picture kept across a screen change) converts as it enters GPUI's atlas, so changing screens converts only what is visible. Conversion always starts from the picture's own pixels, so moving a P3 picture to an sRGB screen and back loses no color; converted copies live within the atlas budget (ADR-114), and matching spaces skip conversion. The rail legend, Adjust's flat preview and its histogram convert the same way.
- **Color Management off is unchanged:** windows stay untagged, the sRGB theme stays active, and the engine passes values through unconverted.
- **Windows and Linux stay sRGB.**

### Android

- **The window follows its display** (`android/app/src/main/kotlin/com/deptheos/app/ui/ScreenGamut.kt`): on a wide-gamut display the activity window uses `COLOR_MODE_WIDE_COLOR_GAMUT` and the engine draws Display P3; otherwise the window keeps its default mode and the engine draws sRGB. It updates when the window starts and whenever configuration or display changes. Pictures already shown keep their tags.
- **Every bitmap is tagged with its picture's space** (`android/app/src/main/kotlin/com/deptheos/app/engine/Pictures.kt`), and the system converts it to the window's space.

## Alternatives considered

### Draw in sRGB and let the system convert

Colors outside sRGB are already clipped before conversion runs.

### Always Display P3

On an sRGB screen every picture would quantize to 8-bit P3 and convert back. Measured over the sRGB cube, about half of all colors come back shifted by up to 8 codes in dark saturated regions, breaking the rule that an sRGB screen shows bit-for-bit identical output.

### Extended-range or 16-bit pictures

Half-float pictures hold any gamut for system conversion, but double the memory of every display, tile and preview against the budgets of ADR-114 and ADR-139.

## Consequences

- On an sRGB screen nothing changes: the engine draws sRGB, verified bit for bit by `just handoff-check`.
- A picture kept on screen while moving to a narrower-gamut display is converted by the system until redrawn.
- Moving a macOS window between a P3 screen and an sRGB screen converts visible tiles from the source pixels on the next paint, preserving full P3 color on return while disk caches stay sRGB.
- Simulator screenshots are always sRGB; the debug build's `-DumpShown` writes the displayed picture with its own color space.

## Code

- `ios/DeptheosMobile/Views/ScreenGamut.swift`, `ios/DeptheosMobile/Views/ContentView.swift`, `ios/DeptheosMobile/Engine/EngineBridge.swift`, `ios/DeptheosMobile/Views/Automation.swift`.
- `android/app/src/main/kotlin/com/deptheos/app/ui/ScreenGamut.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/Pictures.kt`.
- `crates/deptheos_ffi/src/images.rs`, `crates/deptheos_app/src/engine/present.rs`.
- `crates/deptheos_gpui/src/color.rs`, `crates/deptheos_gpui/src/images.rs`, `crates/deptheos_gpui/src/brand.rs`, `script/tokens.mjs`.

# ADR-136: The reframe is a window of stored pixels, flipped and turned, applied last

## Status

Accepted.

## Context

Adjust's Crop cuts a render to a rectangle and rotates or mirrors it. Every other feature of a render works in stored-pixel coordinates: Retouch paint, the frame map, the depth map, compares and multi-render alignment. A crop that resampled pixels or shifted those coordinates would force every tool to map through it and risk off-by-one rounding on strokes or lookups. Stacking already has its own geometry crop ("Crop to the area every frame covers", `--no-crop`), which decides what pixels the stack stores; this reframe only decides what is drawn.

## Decision

### The reframe model

- **A rectangle in whole stored pixels, then a horizontal mirror, then a clockwise quarter-turn.** Because the crop rectangle uses integer pixel coordinates, windowing is exact and involves no resampling. `crop: None` keeps the whole picture.
- **Canonical orientation:** Mirroring left-to-right before turning clockwise represents all eight dihedral orientations uniquely (a vertical flip is a mirror plus a 180° turn), mapping one-to-one to EXIF and DNG `Orientation` values. User-facing turns and flips act on the picture as currently shown while preserving the crop rectangle in stored pixels.
- **Applied last as an output window.** `Look` carries the reframe (ADR-135), and exports render the whole picture before copying out the flipped, turned window. A reframed 16-bit export equals that exact window of the uncropped render.
- **Vignette centers on the crop rectangle** (ADR-137): the render constants carry the rectangle (scaled for reduced preview draws, ADR-138), so the whole picture draws under the cropped vignette and any cropped window matches drawing the crop alone.
- **Pure coordinate mapping and strict bounds:** `deptheos_adjust` provides continuous `to_stored` and `to_output` transforms that agree pixel-for-pixel with windowing so pointers map cleanly back to stored coordinates. A rectangle extending outside the image is refused rather than silently clipped.
- **CLI and DNG export:** On `deptheos redraw` (ADR-103), the flags are `--reframe X,Y,W,H`, `--turn 90|180|270` and `--flip horizontal|vertical`, keeping them distinct from stacking's `--no-crop`; in the UI the tool is named Crop (ADR-161). DNG exports preserve every pixel and write the reframe as `DefaultUserCrop` and `Orientation` tags that raw editors can display and undo (ADR-133).
- **Shared crop interaction:** All apps share pure crop-frame logic in `deptheos_app` so dragging corners, edges or the interior behaves identically everywhere—keeping crops inside the image above a 16-pixel minimum, enforcing aspect ratios (Original, Free, 1:1, 4:5, 5:7, 4:3, 3:2, 16:10, 16:9 or a typed one), committing once on release or tool change, and excluding reframes from Paste Adjustments. A typed ratio is "W:H" in whole numbers or decimals, kept to thousandths; other text, sides that aren't above zero or are over 100,000, and shapes longer than 20:1 are refused.
- **Guides are the engine's lines:** `Guide` (thirds, grid, golden section, diagonal) returns the line segments for a crop area, and the apps only draw them. The guide last chosen is remembered (ADR-150).
- **Future straightening:** Arbitrary rotation angles require resampling and will be added as a separate field applied before the integer crop rectangle, leaving flip and quarter-turn unchanged.

### Shared slider definitions

`deptheos_adjust` also defines every adjustment slider's numeric bounds, step, default and track curve, along with the relative temperature scale for standard stacks (matching lightcraft's ranges, Kelvin track and mired scale). All apps and the CLI read this single definition, treating non-finite inputs as defaults. What a value does visually belongs to the process version (ADR-137, ADR-152), not these bounds.

`deptheos_app` defines the shared Adjust panel layout (White Balance, Tone, Presence, Sharpening and Vignette), value formatting/parsing, and localized labels (ADR-161). Grayscale stacks hide color sliders; camera RAW white balance rests at the render's as-shot value.

## Alternatives considered

- **Crop by resampling into a new image:** Forces paint, frame maps and compares to round through a crop transform on every lookup and stroke.
- **Crop stored pixels before rendering:** Breaks neighborhood-reading stages and vignettes at the cut edge; rendering whole and windowing afterward preserves full-frame context.
- **Allow turns and flips in any order, or two flips:** Represents each orientation multiple ways; one mirror before one quarter-turn gives each of the eight orientations a single canonical value matching EXIF `Orientation`.
- **Silently clip out-of-bounds rectangles:** Hides typos in CLI flags or invalid saved state instead of reporting an error.

## Consequences

- Exporting a reframed render draws the whole picture first and pays a copy for the output window.
- Because 8-bit exports are dithered by output pixel position (ADR-133), 8-bit reframed exports differ slightly from cropping a full 8-bit export.
- Thumbnails cut, flip and turn the reframed window on the CPU from a small draw (ADR-138), and viewer panes frame the result reframed while keeping auxiliary views (frame map, depth map, compares) flipped and turned but uncropped (ADR-149).

## Code

- `crates/deptheos_adjust/src/reframe.rs`
- `crates/deptheos_adjust/src/slider.rs`
- `crates/deptheos_adjust/src/temperature.rs`
- `crates/deptheos_app/src/adjust/crop.rs`
- `crates/deptheos_gpui/src/app/cropping.rs`
- `crates/deptheos_gpui/src/viewer/input.rs`
- `crates/deptheos_app/src/adjust/sliders.rs`
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`
- `crates/deptheos_app/src/engine/look.rs`
- `crates/deptheos_app/src/runs/session/stack.rs`
- `crates/deptheos_app/tests/integration/reframe.rs`
- `crates/deptheos_cli/src/redraw.rs`
- `crates/deptheos_dng/src/lib.rs`
- `crates/deptheos_dng/native/dng_io.cpp`

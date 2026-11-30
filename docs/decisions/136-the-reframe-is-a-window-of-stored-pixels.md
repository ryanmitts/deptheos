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
- **CLI and DNG export:** On `deptheos redraw` (ADR-103), the flags are `--reframe X,Y,W,H`, `--straighten DEGREES`, `--turn 90|180|270` and `--flip horizontal|vertical`, keeping them distinct from stacking's `--no-crop`; in the UI the tool is named Crop (ADR-161). DNG exports preserve every pixel and write the reframe as `DefaultUserCrop` and `Orientation` tags that raw editors can display and undo (ADR-133).
- **Shared crop interaction:** All apps share pure crop-frame logic in `deptheos_app` so dragging corners, edges or the interior behaves identically everywhere—keeping crops inside the image above a 16-pixel minimum, enforcing aspect ratios (Original, Free, 1:1, 4:5, 5:7, 4:3, 3:2, 16:10, 16:9 or a typed one), committing once on release or tool change, and excluding reframes from Paste Adjustments. A typed ratio is "W:H" in whole numbers or decimals, kept to thousandths; other text, sides that aren't above zero or are over 100,000, and shapes longer than 20:1 are refused. A shape chosen in a crop too small for it grows to the minimum side.
- **Guides are the engine's lines:** `Guide` (thirds, grid, golden section, diagonal) returns the line segments for a crop area, and the apps only draw them. The guide last chosen is remembered (ADR-150).
- **Straightening:** A reframe has an angle, -45° to 45°, applied first. The stored picture turns about its center on a canvas, the whole-pixel box around it, and the crop rectangle is measured on that canvas; at angle 0 the canvas is the picture and nothing is resampled. All four corners of a crop must be on the turned picture, so an export has no empty pixels. `crop: None` at an angle keeps the largest centered rectangle of the picture's shape. An angle is given as seen, positive clockwise, and a flip changes the stored angle's sign.
- **The crop follows the angle** (`CropFrame::straightened`): the stored point under its center stays there while it shrinks in its own shape until it fits, rounded inward to whole pixels. It moves only to keep the 16-pixel minimum side, and an angle with no room for that is refused. Each step of a gesture starts from the crop as the gesture began, so going back restores it. Dragged at an angle, a crop stops at the picture's tilted edges and slides along them; with its shape locked, a resize stops where it meets one. A drag outside the box turns the picture around the crop's center (`CropFrame::rotated`). Angles chosen in the apps are kept to a hundredth of a degree. The angle's slider (`adjust/angle.rs`) steps by a tenth and takes a typed hundredth; it is no `Slider`, so Paste Adjustments and Reset All leave it, and `AdjustSession::straighten` starts each step from the value last committed. Original is the picture's shape, not its canvas's.
- **One resample, a tile at a time:** A straightened export draws the part of the picture under each 1024-pixel tile, with its adjustments, and resamples it once with Lanczos-3 (`render_straightened`), so the GPU holds one drawn part, at most 1,458 pixels a side, and one tile instead of a second full-size picture. An unadjusted standard stack's 16-bit values are resampled as they are, in its own profile. The sampler is the stackers' `deptheos::warp` module, which `deptheos_render` imports as it does their `QUANTIZE_MODULE` (`WARP_MODULE`), with no new crate dependency. Positions are computed from the corner of a 1024-pixel cell of a grid fixed on the canvas and kept to 1/1024 of a pixel, so a canvas pixel is sampled alike bit for bit whatever the tile and the texture it is read from. Past the picture it is black with no alpha, which only the clipping test reads (ADR-177). The vignette's uniform holds the canvas mapping, so it turns with the crop.
- **The screen shows the same resample** (`engine/straightened.rs`): a straightened display is the whole canvas, black past the picture. The drawn picture is resampled by tiles, and each is read back and written turned and flipped into the display's levels, so there is no second full-size texture or picture. Its result window is the export, within one 8-bit code. When its levels don't fit in memory (`engine::memory::limit`), the full-size one is left out. A `PresentedImage` carries its canvas's angle. A straightened result is drawn again without its angle for a compare (`Engine::compared_result`).
- **A DNG is not straightened:** It can't hold an angle, so `DefaultUserCrop` is the smallest whole-pixel stored rectangle that holds the tilted crop. The Export sheets say so (`library::export::angle_note`).
- **Saved with the reframe:** The angle is in `adjustments.json`, from Library format 4 (ADR-152); a file without one is at 0. An angle out of range, or a crop that doesn't fit at its angle, reads as damaged, and writing an angle out of range is refused, since its crop without it is another part of the picture.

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
- Thumbnails cut, flip and turn the reframed window on the CPU from a small draw, straightened on the GPU at an angle (ADR-138), and viewer panes frame the result reframed while keeping auxiliary views (frame map, depth map, compares) flipped and turned but neither straightened nor cropped (ADR-149).

## Code

- `crates/deptheos_adjust/src/reframe.rs`
- `crates/deptheos_adjust/src/slider.rs`
- `crates/deptheos_adjust/src/temperature.rs`
- `crates/deptheos_app/src/adjust/angle.rs`
- `crates/deptheos_app/src/adjust/crop.rs`
- `crates/deptheos_gpui/src/app/cropping.rs`
- `crates/deptheos_gpui/src/viewer/input.rs`
- `crates/deptheos_app/src/adjust/sliders.rs`
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`
- `crates/deptheos_app/src/engine/look.rs`
- `crates/deptheos_app/src/engine/straightened.rs`
- `crates/deptheos_app/src/engine/straightened_tests.rs`
- `crates/deptheos_app/src/runs/session/stack.rs`
- `crates/deptheos_app/tests/integration/reframe.rs`
- `crates/deptheos_render/src/dng_render/straighten.rs`
- `crates/deptheos_render/src/dng_render/straighten.wgsl`
- `crates/deptheos_render/tests/integration/straighten.rs`
- `crates/deptheos_cli/src/redraw.rs`
- `crates/deptheos_dng/src/lib.rs`
- `crates/deptheos_dng/native/dng_io.cpp`

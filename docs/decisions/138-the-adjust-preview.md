# ADR-138: The drag preview is one flat picture a tick, from the reduced copy at fit and from the full-size source past half zoom, and it settles on screen before the whole picture redraws

## Status

Accepted.

## Context

While a user drags an Adjust slider, the display must follow within a frame or two. At 45 megapixels, a full redraw with every local-tone slider takes about 45 ms on the Mac the bench runs on, several drag ticks' worth; the local tone's planes are made again when the white changes (ADR-114, ADR-137), and rebuilding the viewer's tile pyramid costs more than the redraw. Dragging needs a dedicated screen-sized picture drawn from retained GPU copies that settles cleanly into the full picture without a jump.

Target budgets at 45 MP are 16 ms per drag tick at fit or 100% zoom (33 ms with Texture or Sharpening active) and 250 ms to settle on screen after a drag ends.

## Decision

### Two preview tiers

Every drag tick draws through Adjust's dedicated look (always taking the adjusted path so ticks match the settled render) into one of two tiers:

- **Fit tier (up to 50% zoom):** Draws the whole image at screen size (capped at 2048 px on the long side) from the retained reduced copy (ADR-114), resampled once per viewport size and rendered in one fused GPU pass.
- **Region tier (past 50% zoom):** Draws only the visible viewport at full resolution from the full-size source, with every slider active, as one flat picture. Because regions render bit-for-bit identically to the whole picture (ADR-135), settle is seamless.

When a mobile device runs hot—iOS's serious or critical thermal state or Android's `PowerManager.THERMAL_STATUS_SEVERE` and above (`setHot`)—the fit tier caps its long side at 1024 px (a quarter of the pixels) and stretches on screen; past 50% zoom and settled redraws stay unchanged.

Each tick reads back into a flat 8-bit picture in display channel order carrying its covered rectangle and color space. Buffers recycle through a pool of up to three (the one on screen, the one being drawn and the one it is turned into), returned once replaced on screen (read in place on iOS and copied once into a reused bitmap on Android, ADR-139), eliminating per-tick allocations in steady state.

### Matching settled brightness at fit

The viewer's mip levels average display-encoded values, whereas averaging linear light brightens fine dark detail. To avoid a brightness jump at settle, the reduced and fit copies average texels in display-like space and convert back to linear: standard stacks use the sRGB curve, while linear stacks use a gray ramp sampled through the stack's own render response when the copy is created.

### Local tone during drags

- **Full-size planes gathered onto a grid at fit:** Full-resolution local-tone values are gathered onto a fit-sized mean grid during full draws and resampled to viewport size for fit ticks, avoiding divergence from the export. Each strip's values are summed into the grid's cells on the GPU (`GridPlanes`), and the means are written to a texture once the strips are done.
- **No Texture or Sharpening at fit:** Fine pixel-scale filters misbehave when downsampled, so fit ticks omit them; they appear in the region tier and the settled full picture.
- **Cached regions and deferred white-balance rebuilds:** Past 50% zoom, region local-tone values stay cached across ticks. Drag ticks also reuse existing planes for the same active local sliders while white balance moves, deferring costly full-frame rebuilds until settle.

### Vignette, histogram and thumbnails

- **Vignette:** Fit-tier draws scale the reframe rectangle to the reduced copy; region-tier draws run in frame coordinates unchanged.
- **Straightening:** At an angle (ADR-136) both tiers draw the canvas. The fit tier straightens the fitted draw; the region tier resamples the part on screen by tiles, so it is that window of the settled picture bit for bit. The app says what it shows on the canvas of the picture it holds, with that canvas's angle. The session moves this onto the canvas of each value it draws (`Framing::over`), so a turning picture is never a tick behind. The local-tone values belong to stored pixels, so a region tick keeps those the view reads at every angle, within what a full redraw takes (ADR-114). When the view leaves them they move just far enough: the values they share are copied on the GPU, and only the new edge is made.
- **Histogram and clipping:** They are counted in sRGB on a Display P3 screen, else in the space shown. The counted constants are the shown ones taken into sRGB (`Constants::in_srgb`), not resolved again. The histogram renders a separate 512 px draw from the reduced copy under the crop in the engine for all apps, keeping it zoom-independent without forcing fit-tier resamples. The GPU counts it, rounding as the CPU does, and only the bins are read back (4 KB); their end bins are a tick's clipping. The draw and the count are submitted before the preview's, so they don't wait for its read-back. A settled histogram is kept with its constants and crop, so the full picture after a release reuses the settled view's; a tick's is never kept, since it can read another value's planes. Exact clipping flags are recounted on the GPU over every full-resolution pixel under the crop at settle, reading back only six counts. At an angle both count straightened pixels, clipping a tile at a time, and no empty corner is counted. The clipping overlay and the view of only what clips (ADR-177) use the same test, on the same sRGB draw.
- **Thumbnails:** Drawn from the reduced copy (without Texture and Sharpening) sized for the reframed window, then windowed, flipped and turned on the CPU in sRGB (falling back to full-size source for very small crops).

### Two-stage settle

Because a full 45 MP redraw and the viewer's levels rebuilt from it miss the 250 ms budget, drag end settles in two stages: first, the visible view renders and displays immediately; second, the full picture redraws in the background to refresh exact clipping counts and rebuild viewer levels for other zooms and pans. Starting a new drag or leaving Adjust cancels stale settle work so ticks never queue behind it. The machine no longer wants that full draw, so the session cancels its token. The draw looks at the token before each strip and its log brightness, and on every band and row presented, and keeps nothing of what it drew. With local tone its strips are 512 rows, and it waits for each strip's GPU work before submitting the next, so canceling stops the rest and the next draw waits for at most a strip. On Display P3 screens the clipping is that of the picture's sRGB values: each strip is drawn a second time through the sRGB constants while its local tone values are held, into one strip's texture, and its clipping added to a count on the GPU that is read once the strips are done (`GpuCopies::draw_full_counting`); with the clipping overlay on, the strip's marks are found there too. At an angle the clipping is the straightened canvas's, so it is counted over a second full draw in sRGB, made once the first is presented and let go. The picture is handed over with its clipping counted.

## Alternatives considered

- **Rebuild the viewer's tile pyramid every tick:** Slicing tiles and halving mips costs more than rendering.
- **Render every tick at full resolution and downsample:** Misses the 16 ms budget by an order of magnitude with local tone.
- **Average the reduced copy in linear light:** Disagrees with display-space mip levels and causes a brightness jump on fine detail at settle.
- **Compute local-tone planes from the reduced copy:** Cheaper, but produces different tone bases and Clarity halos than the export, causing a pop at drag end.
- **Draw only visible tiles at drag end without a full redraw:** Leaves other zooms and pans stale.

## Consequences

- Because a linear stack's reduced copy bakes its encoding response at creation time, a large exposure drag can end with a small brightness step at settle (bounded by integration tests).
- Dragging white balance with local tone active reuses the starting white's planes until settle.
- Past half zoom with local tone, turning a view far from the crop's center can make new values in a tick, which can miss the budget: even a narrow new column reads the log brightness as far around it as Texture's blur, Sharpening's and the base's median reach.
- Front ends must return replaced flat pictures to the slot or ticks resume allocating.
- Live drag histograms slightly narrow fine-detail distributions while preserving overall level; thumbnails omit Texture and Sharpening.

## Code

- `crates/deptheos_app/src/adjust/preview.rs`
- `crates/deptheos_app/src/adjust/copies.rs`
- `crates/deptheos_app/src/adjust/preview_tests.rs`
- `crates/deptheos_app/src/adjust/histogram.rs`
- `crates/deptheos_render/src/dng_render/clip.rs`
- `crates/deptheos_render/src/dng_render/clip.wgsl`
- `crates/deptheos_render/src/dng_render/histogram.rs`
- `crates/deptheos_render/src/dng_render/histogram.wgsl`
- `crates/deptheos_render/src/dng_render/reduce.rs`
- `crates/deptheos_render/src/dng_render/reduce.wgsl`
- `crates/deptheos_render/src/dng_render/draw.rs`
- `crates/deptheos_render/src/dng_render/values.rs`
- `crates/deptheos_render/src/dng_render/values_common.wgsl`
- `crates/deptheos_render/src/dng_render/values.wgsl`
- `crates/deptheos_render/src/dng_render/median.wgsl`
- `crates/deptheos_app/src/engine/look.rs`
- `android/app/src/main/kotlin/com/deptheos/app/model/AdjustModel.kt`

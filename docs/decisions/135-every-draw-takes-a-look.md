# ADR-135: Every draw of a stack takes a look, resolved once and drawn by one render function

## Status

Accepted.

## Context

A stack's stored pixels become colors on screen, in compares, in Retouch, in exports, in aligned frames and in sequences, and also determine which ICC profile an export carries. Previously each draw site picked its own path: GPU color rendering for linear stacks (ADR-130), CPU conversion for standard stacks, and direct pass-through for exports. Once non-destructive adjustments exist, every site must apply them identically so screen and export agree, and neighborhood-reading sliders must render any region identically to the whole picture so tiles and paint rectangles never show seams.

## Decision

### One value says how to draw

- **`Look` pairs a stack, its adjustments, a reframe and an output space.** Every function that turns stored pixels into color requires a `Look`, so an unrouted call site fails to compile. Its constructors express the caller's intent: showing a render on screen under adjustments (including Retouch's canvas and source panes, on the full uncropped canvas), showing stored unadjusted pixels (unadjusted source previews and the depth map), exporting to a file (with or without saved adjustments), redrawing through the adjusted path for the CLI (ADR-103), or driving Adjust's live preview and settle (ADR-138).
- **`Adjustments` lives in `deptheos_adjust`**, with no Deptheos dependencies, and carries its process version (ADR-152). Neutral adjustments draw bit-for-bit identically to none.
- **`OutputSpace` is `Srgb`, `StackProfile` or a camera RAW wide space** (Display P3, Adobe RGB or ProPhoto RGB). `StackProfile` passes an unadjusted standard stack's values through and embeds its profile. Camera RAW wide-space exports bake the chosen profile's matrix and transfer curve into the linear shader's final stage and embed the matching version 2 profile the engine ships (`crates/deptheos_core/src/io/profile.rs`), since Firefox ignores version 4 and `moxcms` writes its Display P3 with a `cicp` tag naming DCI-P3's primaries; ProPhoto requires 16 bits to avoid banding, and adjusted 8-bit standard stacks allow 16-bit export because adjustments introduce intermediate values.

### The screen's space

- **Each front end sets the screen space** (sRGB by default, Display P3 on wide-gamut displays; ADR-172). The screen space is simply the render's final stage: camera RAW uses the same constants as a P3 export, and standard stacks convert to P3 (on the CPU when unadjusted, in the shader when adjusted). Turning Color Management off shows stored values untouched regardless of the display.
- **Every display image carries its space**, preserved through turns, flips and Retouch's canvas, so front ends tag or convert explicitly and never guess.
- **Persisted and measured outputs stay sRGB.** Render thumbnails convert to sRGB, and Adjust's histogram and clipping counts measure an sRGB draw (on a P3 screen, settle runs a second sRGB pass for clipping after releasing the first picture to stay within memory budgets).

### Pure resolve step and separate render crate

- **`deptheos_render`** owns color rendering, adjustment resolution and the render pipeline. `deptheos_core` does not depend on it, keeping stackers independent of display and adjustment logic.
- **`resolve`** is a pure, GPU-free function mapping a stack's color science, adjustments and output space into GPU `Constants` (or a CPU conversion instruction for unadjusted standard stacks). All slider math lives here (ADR-137) so shaders contain no slider laws and table tests cover resolution without a GPU. Equal constants guarantee equal pixels, allowing Retouch rectangles to reuse prepared renders by comparing constants.

### Adjusted standard stacks on the GPU

Unadjusted standard stacks keep their CPU display and export pass-through. When adjusted, 16-bit stored values upload directly and `standard.wgsl` linearizes them via a per-code lookup table from the profile's curves (avoiding 16-bit float highlight loss and 32-bit float memory doubling), transforms to linear ProPhoto for the shared adjustment stages, and encodes to the output space. Table-based ICC profiles that lack invertible curves are linearized by `moxcms` on the CPU and drawn in sRGB.

### One render function

- **Tiled, region-capable draws:** `DngRenderPipeline::draw` takes a whole or partial source and a region in frame coordinates, dispatching 2048-pixel tiles individually so no single GPU submission trips an OS watchdog. All per-pixel stages fuse into one `f32` shader pass.
- **Neighborhood stages and banded draws:** Stages that read neighbors grow the per-pixel pass by their margin and sample whole-frame coordinates, guaranteeing bit-exact agreement between any region, tile, band and the full picture. Local-tone sliders read values made on the GPU for each strip of 512 rows from the whole frame's planes and the log brightness around the strip, every pass in frame coordinates (ADR-114, ADR-137, ADR-138), and exports with local tone render in 512-row bands so mobile devices stay within memory limits.

## Alternatives considered

- **Pass adjustments as an extra parameter alongside existing color arguments:** Each call site would recompute output-space logic, and forgetting the parameter would still compile.
- **Compute slider math at each call site or inside shaders:** Duplicates logic across front ends and forces tests to spin up a GPU instead of table-testing a pure resolver.
- **Draw the whole image in a single GPU dispatch:** Risks GPU watchdog timeouts on high-megapixel images and still requires region/margin plumbing for neighborhood stages.

## Consequences

- Unadjusted standard stacks retain their existing CPU display and pass-through export behavior.
- Render compares apply saved sliders without the reframe across every app (ADR-152).
- Any neighborhood stage must keep its sampling within its declared margin, and partial sources (such as Retouch rectangles) must cover that margin.

## Code

- `crates/deptheos_adjust/src/lib.rs`
- `crates/deptheos_render/src/resolve.rs`
- `crates/deptheos_render/src/local_tone.rs`
- `crates/deptheos_render/src/dng_render/mod.rs`
- `crates/deptheos_render/src/dng_render/draw.rs`
- `crates/deptheos_render/src/dng_render/values.rs`
- `crates/deptheos_render/src/dng_render/values_common.wgsl`
- `crates/deptheos_render/src/dng_render/values.wgsl`
- `crates/deptheos_render/src/dng_render/median.wgsl`
- `crates/deptheos_render/src/dng_render/reduce.rs`
- `crates/deptheos_render/src/dng_render/standard.rs`
- `crates/deptheos_render/src/dng_render/standard.wgsl`
- `crates/deptheos_app/src/engine/look.rs`
- `crates/deptheos_app/src/engine/present.rs`
- `crates/deptheos_app/src/engine.rs`
- `crates/deptheos_app/src/runs/session/stack.rs`
- `crates/deptheos_app/src/paint/render.rs`
- `crates/deptheos_render/tests/integration/regions.rs`
- `crates/deptheos_render/tests/integration/standard.rs`
- `crates/deptheos_render/src/dng_render/reference.rs`

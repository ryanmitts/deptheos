# ADR-137: The adjustment stages: one order on both kinds of stack, each slider's law in the resolve step

## Status

Accepted.

## Context

Adjust's sliders change how a render's stored pixels are drawn without modifying those pixels (ADR-135). Camera RAW stacks render through the DNG SDK's color stages on the GPU (ADR-130), while standard stacks render through their ICC profile's curves. Adjustment stages must sit between those input and output stages so RAW stacks still match the DNG SDK at rest, both stack kinds respond consistently where they share a stage, and the first step away from neutral never jumps.

## Decision

### The seven-stage order

Every adjusted draw runs in linear ProPhoto RGB between input linearization and output encoding:

1. **Input to linear ProPhoto.** RAW applies black level, white clip, camera matrix at the chosen white (clamped to [0, 1]) and hue-saturation map. Standard stacks undo profile curves, apply their matrix and fold in relative white balance.
2. **Exposure and local tone.** RAW runs the SDK's exposure ramp, a linear gain, the unified local-tone gain (Highlights, Shadows, Clarity, Texture, Sharpening) and the highlight shoulder. Standard stacks run the same without the SDK ramp.
3. **Profile look and tone (RAW only).** The camera profile's look table and tone curve.
4. **Tone curve.** Contrast, Whites and Blacks as one curve stage on linear ProPhoto.
5. **Color.** Vibrance and Saturation scaling OkLab chroma.
6. **Vignette.** Post-crop attenuation or lightening from the reframe rectangle's center (ADR-136).
7. **Output.** Conversion to the output space, per-channel clamping and transfer encoding.

Shared stages live in `adjust.wgsl`, imported by both RAW and standard shaders behind uniform flags. A neutral look bypasses the adjusted path (ADR-135) and draws bit-for-bit identically to an unadjusted render.

### Clamp policy

Only the exposure ramp's white clamp moves, and only while exposure or a local-tone slider is active. Values lifted past white roll smoothly back under white through the shoulder before the look table. The clamps after the camera matrix, before the profile tone curve and at the output stay fixed so saturated highlights clip as the SDK clips them. Every stage approaches the unadjusted picture smoothly as its slider nears neutral.

### Pure resolution and Rust-generated shader constants

`deptheos_render::resolve` translates sliders into the numeric parameters and lookup tables consumed by shaders. Shaders hold no slider math: all laws resolve on the CPU, verified by GPU-free table tests and an `f64` reference implementation. Shared constants are generated into a WGSL module (`deptheos::render_constants`) directly from Rust when pipelines compile so CPU and GPU cannot drift.

The resolved stages cover:

- **Exposure:** Computed on total stops (slider plus RAW baseline); the SDK ramp absorbs what it can while a linear gain handles the rest (allowing negative exposure to darken white, which the SDK does not), with a smooth highlight shoulder past white.
- **White balance:** Camera RAW queries the DNG SDK's color science before `resolve` runs, keeping `resolve` pure and writing `AsShotNeutral` on DNG export. Standard stacks apply relative Bradford adaptation around 6500 K on a mired scale, scaled so neutral white never clips.
- **Contrast, Whites and Blacks:** Resolved into one GPU lookup-table buffer. Standard stacks apply all three through a Rec. 2020 luminance tone map; camera RAW applies Whites there after the profile tone curve, followed by fitted Contrast and Blacks operators on sRGB-encoded ProPhoto.
- **Vibrance and Saturation:** Scale chroma in OkLab (with skin-hue protection for positive Vibrance and a white-aligned cone matrix so gray stays neutral). Colorless stacks omit color sliders.
- **Local tone (Highlights, Shadows, Clarity, Texture, Sharpening):** Combined into one gain in stops from precomputed whole-frame log-brightness planes (guided filters and blurs), evaluated per tile strip so regions, bands and whole frames agree bit for bit (ADR-135).
- **Vignette:** Post-crop radial falloff around the reframe rectangle's center, turned with it at an angle.

### Following lightcraft

Slider laws follow lightcraft (MIT OR Apache-2.0) at pinned revisions audited via `just upstream`; adopting visual changes bumps the process version (ADR-152). Intentional departures:

- Stages run in linear ProPhoto (matching the DNG SDK's look table and tone curve) rather than linear Rec. 2020, while keeping tone-map luminance and white checks in Rec. 2020.
- The exposure shoulder is a standalone stage after the linear and local-tone gains, fading in from a clamp as exposure rises.
- RAW local-tone log brightness is measured at the DNG's baseline exposure through the SDK ramp, shifted by the exposure slider.
- Only pixel-scale sharpening is used, not earlier texture-band sharpening.
- Vignette runs after Saturation in linear ProPhoto in stored pixels about the reframe rectangle, with fixed lightcraft defaults and no HDR lightening.
- Local-tone planes compute per tile region at full resolution without masks; fit-tier drag previews sample gathered full-size planes and omit Texture and Sharpening (ADR-138).

## Alternatives considered

- **Drive exposure through the DNG SDK ramp alone:** Negative SDK exposure pins white at white and cannot darken bright tones.
- **Hard-clamp after linear exposure gain:** Clips all highlights within the raise; the shoulder preserves highlight separation.
- **Hand-maintain shader constants in WGSL:** Duplicates values across Rust and WGSL and invites drift.

## Consequences

- Whenever exposure is adjusted, RAW highlights enter the shoulder rather than hard-clipping, intentionally differing from the SDK in bright highlights (matching the SDK with the shoulder disabled).
- Changing any slider law or shoulder reach requires a new process version so saved renders retain their appearance (ADR-152).

## Code

- `crates/deptheos_render/src/resolve.rs`
- `crates/deptheos_render/src/local_tone.rs`
- `crates/deptheos_render/src/vignette.rs`
- `crates/deptheos_render/src/white.rs`
- `crates/deptheos_render/src/curve.rs`
- `crates/deptheos_render/src/curve_fits.rs`
- `crates/deptheos_render/src/chroma.rs`
- `crates/deptheos_render/src/dng_render/curve.wgsl`
- `crates/deptheos_render/src/dng_render/stages.rs`
- `crates/deptheos_render/src/dng_render/adjust.wgsl`
- `crates/deptheos_render/src/dng_render/dng_render.wgsl`
- `crates/deptheos_render/src/dng_render/standard.wgsl`
- `crates/deptheos_render/src/dng_render/reference.rs`
- `crates/deptheos_render/tests/integration/adjust.rs`
- `crates/deptheos_render/tests/integration/local_tone.rs`
- `crates/deptheos_render/tests/integration/vignette.rs`
- `crates/deptheos_adjust/src/lib.rs`
- `crates/deptheos_app/src/engine/look.rs`
- `crates/deptheos_cli/src/redraw.rs`
- `crates/deptheos_dng/src/lib.rs`
- `docs/algorithms/adjust.md`

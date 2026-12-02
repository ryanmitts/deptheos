# Adjustments

The adjustment pipeline draws a render's stored pixels through seven stages in
linear ProPhoto RGB, without changing the stored pixels. Every slider's law
runs on the CPU in the resolve step (`resolve.rs`), turning `Adjustments` into
uniforms and lookup tables; the shaders (`adjust.wgsl`, `curve.wgsl`, imported
by `dng_render.wgsl` and `standard.wgsl`) hold no slider math. With every
stage off, an adjusted draw matches the unadjusted path bit for bit.

Code: `crates/deptheos_render/src/{resolve.rs,white.rs,local_tone.rs,curve.rs,curve_fits.rs,chroma.rs,vignette.rs}`,
`crates/deptheos_render/src/dng_render/{stages.rs,adjust.wgsl,curve.wgsl,dng_render.wgsl,standard.wgsl,reference.rs}`,
`crates/deptheos_render/src/dng_render/{values.rs,values_common.wgsl,values.wgsl,median.wgsl}`,
and `crates/deptheos_adjust/src/{lib.rs,slider.rs,temperature.rs}`.

## Inputs and outputs

In (`resolve::resolve`):

- `Color::Linear(&RenderParams)` for a camera RAW stack (linear camera RGB with
  the DNG SDK's color science at the chosen white point) or
  `Color::Standard(Option<&IccProfile>)` for a standard stack (stored pixels in
  the stack's profile, or sRGB when `None`).
- `Option<&Adjustments>` (`deptheos_adjust::Adjustments`, `ProcessVersion::V1`).
  Every slider is clamped to its `SliderSpec` (`deptheos_adjust::slider`), with
  non-finite values read as the default:

  | Slider | Spec | Range | Default | Step |
  |---|---|---|---|---|
  | Exposure | `EXPOSURE` | [−5, 5] stops | 0 | 0.01 |
  | Temperature (RAW) | `TEMPERATURE_KELVIN` | [2000, 50000] K | 6500 (as shot) | 50 |
  | Tint (RAW) | `TINT_RAW` | [−150, 150] | 0 | 1 |
  | Temperature (standard) | `TEMPERATURE_RELATIVE` | [−100, 100] | 0 | 1 |
  | Tint (standard) | `TINT_RELATIVE` | [−100, 100] | 0 | 1 |
  | Contrast, Highlights, Shadows, Whites, Blacks | `CONTRAST` … `BLACKS` | [−100, 100] | 0 | 1 |
  | Clarity, Texture, Vibrance, Saturation | `CLARITY` … `SATURATION` | [−100, 100] | 0 | 1 |
  | Vignette Amount / Midpoint | `VIGNETTE`, `VIGNETTE_MIDPOINT` | [−100, 100] / [0, 100] | 0 / 50 | 1 |
  | Sharpening Amount / Radius / Detail / Masking | `SHARPENING`, `SHARPEN_RADIUS`, `SHARPEN_DETAIL`, `SHARPEN_MASKING` | [0, 150] / [0.5, 3.0] px / [0, 100] / [0, 100] | 0 / 1.0 / 25 / 0 | 1 / 0.1 / 1 / 1 |

  Vignette's Midpoint changes nothing while Amount is 0; Sharpening's Radius,
  Detail and Masking change nothing while Amount is 0.
- `OutputSpace`: `Srgb`, `StackProfile`, `DisplayP3`, `AdobeRgb`, or `ProPhoto`
  (standard stacks draw `AdobeRgb` and `ProPhoto` in `Srgb`).

Out (`resolve::Draw`):

- `Draw::Stored` when a standard stack has no adjustments or neutral
  adjustments (converted on the CPU).
- `Draw::Rendered(Box<Constants>)` otherwise, carrying `Stages` (`stages.rs`)
  and the packed curve tables for the GPU draw.

## The algorithm

Every adjusted draw runs seven stages in order, working in linear ProPhoto RGB
between input and output. Notation: `rise(e0, e1, x)` (`adjust.wgsl`) is the
cubic Hermite smoothstep `t²·(3 − 2t)` with `t = clamp((x − e0) / (e1 − e0), 0, 1)`.

1. **Stored pixels to linear ProPhoto.**
   - **RAW** (`dng_render.wgsl`): applies the profile's black level, white clip,
     and camera matrix at the chosen white point (computed by the DNG SDK via
     `DngImage::render_params_at` before `resolve`), clamps to `[0, 1]`, and
     applies the profile's hue-saturation map.
   - **Standard** (`standard.wgsl`, `white.rs`): undoes the profile's transfer
     curves, multiplies by the profile-to-ProPhoto matrix, and multiplies by the
     relative white balance matrix (joined into the matrix since no clamp sits
     between). For relative temperature `T` and tint `τ`:
     ```
     kelvin = 1e6 / (1e6 / REFERENCE_KELVIN − T · MIREDS_PER_STEP)
     ```
     with `REFERENCE_KELVIN = 6500` and `MIREDS_PER_STEP = 0.8`
     (`temperature.rs`). `temp_tint_to_xy` (`white.rs`) evaluates the Planckian
     locus in CIE 1960 `(u, v)` (`kim_xy` over `[KIM_MIN, KIM_MAX]` =
     `[1667, 25000]` K, extended linearly in mireds over
     `[MIN_TEMPERATURE, MAX_TEMPERATURE]` = `[1000, 100000]` K) and steps
     `τ / TINT_SCALE` (`TINT_SCALE = 3000`) along the locus normal toward green
     (so positive tint corrects toward magenta). `bradford_checked` computes the
     Bradford adaptation (`BRADFORD`) from that white to `REFERENCE_KELVIN` at
     tint 0 in linear ProPhoto, falling back to `IDENTITY` if any cone response
     is not positive, then divides the matrix by the maximum channel of
     `M · [1, 1, 1]` so white keeps its tint without clipping.

2. **Exposure, local tone, and shoulder** (`resolve.rs`, `local_tone.rs`,
   `adjust.wgsl:exposure`, `adjust.wgsl:local_tone`, `adjust.wgsl:shoulder`).
   - **Exposure.** For RAW with slider `stops` and `baseline = params.baseline_exposure`
     (`linear_exposure`):
     ```
     total  = baseline + stops
     ramp   = max(total, min(baseline, 0))
     gain   = 2^(total − ramp)
     raised = max(ramp, 0) − max(baseline, 0)
     ```
     The DNG SDK's exposure ramp and darkening curve take `ramp` (without its
     white clamp while exposure or any local tone term is active), and `gain`
     scales the result linearly. For a standard stack (`standard_exposure`),
     there is no ramp: `gain = 2^stops`, `raised = stops`. If exposure is 0 and
     a local tone term is active, `ramp = baseline` (RAW) or `0` (standard),
     `gain = 1`, and `knee = 1`.
   - **Local tone.** Multiplies linear ProPhoto by `local = 2^stops_local`,
     where `stops_local` is the sum of the active terms at pixel coordinate
     `at = planes.x + ev` (`ev` is the Exposure slider in stops):
     - *Log brightness* (`log_brightness` entry in each shader): `log2(Y_2020 / GREY)`
       of the picture before exposure (for RAW, after the hue-saturation map and
       the ramp at `baseline`, unclipped), with `GREY = 0.18`.
     - *Highlights and Shadows* (`TONE_TERM`): `planes.x` is the edge-aware base.
       Log brightness is made detail-free by clamping each pixel between its
       separable median of radius `r = min(round(BASE_DETAIL · long), BASE_DETAIL_MAX)`
       (`BASE_DETAIL = 0.0015`, `BASE_DETAIL_MAX = 24`) and the coarse median:
       the median of radius `r` of the frame's means over cells of
       `BASE_COARSE_STEP = 3` px, enlarged bilinearly between cell centers.
       The base is a fast guided filter of that, with
       `σ = max(BASE_SIGMA · long, 1)` (`BASE_SIGMA = 0.015`) and
       `BASE_EPS = 0.35`: its coefficients `(a, b)` are made of the detail-free
       plane's means over cells of `guided_step(σ)` px (`floor(σ / 3)` clamped
       to `[1, 16]`, down to a power of two), and each pixel reads them
       bilinearly between cell centers as `a · free + b`. Without Highlights or
       Shadows, `planes.x` is the pixel's own log brightness.
       ```
       w_s = 1 − rise(SHADOW_LOW, SHADOW_HIGH, at)        (−4.8 to 0.3)
       w_h = rise(HIGHLIGHT_LOW, HIGHLIGHT_HIGH, at)      (−1.0 to 2.8)
       s   = a_s / (1 + SHADOWS_EASE · |a_s|)             (a_s = shadows / 100, SHADOWS_EASE = 1.33)
       h   = highlights / 100
       stops_local += STRENGTH · (s · w_s · √w_s + h · w_h)     (STRENGTH = 1.7)
       ```
     - *Clarity* (`CLARITY_TERM`): `planes.y` is log brightness minus its fast
       guided filter at `σ = max(CLARITY_SIGMA · long, 1)` (`CLARITY_SIGMA = 0.012`),
       `CLARITY_EPS = 0.8`, its coefficients made of log brightness's means
       over cells of `guided_step(σ)` px as the base's are. With
       `c = clarity / 100`:
       ```
       d = clamp(planes.y, −CLARITY_LIMIT, CLARITY_LIMIT)       (±2.5)
       m = exp(−(at / CLARITY_MIDTONES)²)                       (CLARITY_MIDTONES = 3.2)
       stops_local += c · CLARITY_STRENGTH · d · (CLARITY_FLOOR + (1 − CLARITY_FLOOR) · m)
       ```
       with `CLARITY_STRENGTH = 0.85` and `CLARITY_FLOOR = 0.35`.
     - *Texture* (`TEXTURE_TERM`): `planes.z` is log brightness minus its
       blur at `σ = max(TEXTURE_SIGMA · long, TEXTURE_SIGMA_MIN)`
       (`TEXTURE_SIGMA = 0.0018`, `TEXTURE_SIGMA_MIN = 0.6` px) (`texture_blur`):
       the means over cells of `s` px (`floor(σ / 2.5)` clamped to `[1, 8]`,
       down to a power of two), blurred with Gaussian taps of
       `√max(σ² − (s² − 1) / 12 − s² / 6, 0.25) / s` cells, the reach the
       cells' means and their enlargement leave, then enlarged bilinearly
       between cell centers. At `s = 1` it is Gaussian taps of `σ` over the
       pixels. With `t = texture / 100`, scaled by `NEGATIVE_TEXTURE = 0.67`
       when negative:
       ```
       tame = 1 − TEXTURE_TAME · rise(TEXTURE_TAME_LOW, TEXTURE_TAME_HIGH, |d|)
       stops_local += t · TEXTURE_STRENGTH · clamp(d, −TEXTURE_LIMIT, TEXTURE_LIMIT) · tame
       ```
       with `TEXTURE_STRENGTH = 1.1`, `TEXTURE_LIMIT = 1.0`, `TEXTURE_TAME = 0.6`,
       and `TEXTURE_TAME_EDGES = [0.4, 1.6]`.
     - *Sharpening* (`SHARPEN_TERM`): `planes.w` is log brightness minus its
       separable exact Gaussian blur (`gauss_taps`, radius `ceil(3·σ)`,
       clamped to `[SHARPEN_SIGMA_MIN, SHARPEN_SIGMA_MAX]` = `[0.5, 64.0]` px).
       With `k = masking / 100`, `l = 0.03 · 50^(detail / 100)`, and
       `strength = (amount / 150) · sharpen_gain(radius)` (where `sharpen_gain`
       is 1 for `radius ≥ 1` and below 1 blends toward the ratio matching a
       continuous Gaussian's Nyquist response):
       ```
       edges = 1                                                      if k = 0
       edges = rise(k · SHARPEN_MASK_SCALE, k · SHARPEN_MASK_SCALE + SHARPEN_MASK_WIDTH, |d|)
       stops_local += strength · (SHARPEN_GAIN · edges · d / (1 + |d| / l))
       ```
       with `SHARPEN_GAIN = 7.0`, `SHARPEN_MASK_SCALE = 0.1`, and
       `SHARPEN_MASK_WIDTH = 0.06`.
   - **Shoulder.** Applied per channel to `v = prophoto · gain · local`:
     ```
     knee(raised) = 2^(−SHOULDER_STOPS · (1 − 2^(−max(raised, 0))))     (SHOULDER_STOPS = 0.5)
     shoulder(v)  = v                                                    if v ≤ knee
     shoulder(v)  = 1 − (1 − knee)² / ((1 − knee) + v − knee)            if v > knee
     ```
     At `knee = 1` this is a clamp at white; for `v > knee` it joins at slope 1
     and approaches 1 asymptotically.

3. **RAW profile look table and tone curve** (`dng_render.wgsl`, RAW only).
   Applies the camera profile's 3D look table and baseline tone curve to the
   shoulder-bounded linear ProPhoto values.

4. **Contrast, Whites, and Blacks** (`curve.rs`, `curve_fits.rs`, `curve.wgsl`).
   Built once per draw into one `curve_luts` buffer and evaluated on linear
   ProPhoto:
   - **Display tone map** (`tone_display`, `curve_tone`): a `TONE_N = 4096`
     table spanning `[TONE_MIN_EV, TONE_MAX_EV]` = `[−14, 10]` stops around
     `GREY = 0.18`. For `y = GREY · 2^ev`, `p = y^(1/2.2)`, `m = GREY^(1/2.2)`,
     and normalized sliders `(c, w, b) = (contrast, whites, blacks) / 100`:
     ```
     if p ≤ 1:
       p += c · 0.35 · (p − m) · (1 − (2p − 1)²)
       p += w · 0.12 · rise(0.45, 1.0, p) · (1 − 0.5p)
       p += b · 0.07 · (1 − rise(0.0, 0.45, p)) · min(2p, 1)
     else:
       p += w · 0.12 · 0.5
     o = max(p, 0)^2.2
     if o > SHOULDER_START:                                 (SHOULDER_START = 0.95)
       d = min(o − SHOULDER_START, 0.1)
       o = SHOULDER_START + d − d² / 0.2
     ```
     clamped to `[0, 1]`, so an edited curve maps white to `0.9875`. Per pixel,
     `y = dot(p, TONE_Y)` (Rec. 2020 luminance `LUMA_2020 = [0.2627, 0.6780, 0.0593]`
     through `PRO_TO_2020`), `o = curve_tone_at(y)` (linear below `TONE_MIN_EV`),
     `d = p · (o / y)` for `y > 1e−9` else `0`. If `top = max(PRO_TO_2020 · d) > 1`,
     `d` is pulled toward `vec3(o)` by `t = clamp((top − 1) / max(top − o, 1e−6), 0, 1)`.
     Standard stacks run all three sliders here; RAW stacks run only Whites here.
   - **Fitted operators** (RAW Contrast and Blacks, `Operator::new`, `curve_op`):
     each active operator builds an `OP_N = 1024` table over sRGB-encoded
     `v ∈ [0, 1]` from the 12-knot piecewise-linear fit in `curve_fits.rs`
     (`CONTRAST`, `BLACKS`) and the amount law
     `((1 − exp(−t / τ)) / (1 − exp(−1 / τ)))^q` (`t = min(|amount| / 100, 1)`),
     takes the running maximum for monotonicity, and decodes back to linear.
     Per channel, values above 1 pass unchanged and values below 0 keep their
     offset below `lut[0]`. The per-channel result is blended in linear light
     with luminance scaling (`PRO_Y = [0.2880402, 0.7118741, 0.0000857]`) using
     `weight` (`1.0` for Contrast; sigmoid-fitted per sign for Blacks).

5. **Vibrance and Saturation** (`chroma.rs`, `adjust.wgsl:chroma`).
   Converts linear ProPhoto to OkLab via Bradford D50-to-D65 and Ottosson's
   `XYZ_TO_LMS` and `LMS_TO_LAB`, with `PRO_TO_LMS` row-normalized so
   `[1, 1, 1]` maps to equal cone responses (keeping neutral gray at zero
   chroma). With `c0 = √(a² + b²)`, `h = atan2(b, a)`, `vibrance = V / 100`,
   `saturation = S / 100`:
   ```
   low  = 1 − clamp(c0 / VIBRANCE_REACH, 0, 1)                   (VIBRANCE_REACH = 0.22)
   skin = 1 − SKIN_PROTECTION · exp(−(wrap(h − SKIN_HUE) / SKIN_WIDTH)²)   if vibrance > 0, else 1
   c    = c0 · max(1 + vibrance · low² · skin · VIBRANCE_GAIN, 0) · max(1 + saturation, 0)
   ```
   with `SKIN_PROTECTION = 0.6`, `SKIN_WIDTH = 0.35` rad, `VIBRANCE_GAIN = 1.2`,
   and `SKIN_HUE` the OkLCh hue of sRGB HSV 25° at full saturation. `(a, b)`
   scales by `c / c0` (`L` unchanged), then converts back to linear ProPhoto.

6. **Vignette** (`vignette.rs`, `adjust.wgsl:vignette`).
   Centered on the reframe rectangle `window = (vx, vy, vw, vh)` in stored pixel
   coordinates (or the whole frame when uncropped), with fixed `ROUNDNESS = 0`,
   `FEATHER = 50`, `POWER = 2.0`, `LIGHTEN = 0.85`, giving `aspect_mix = 0.5`,
   `start = 0.15 + 0.95 · (midpoint / 100)`, and `width = 0.05 + 1.1 · 0.5 = 0.6`:
   ```
   u  = (x − vx + 0.5) / vw · 2 − 1     vv = (y − vy + 0.5) / vh · 2 − 1
   sx = 1 + (vw/vh − 1) · 0.5           sy = 1 + (vh/vw − 1) · 0.5
   ax = |u · max(sx, 1) / max(sx, sy)|  ay = |vv · max(sy, 1) / max(sx, sy)|
   dist = (ax² + ay²)^(1/2)
   t    = rise(start, start + width, dist)
   ```
   With `a = amount / 100`: if `a < 0`, `prophoto · (1 + a · t)`; if `a > 0`,
   `prophoto + (1 − prophoto) · a · t · LIGHTEN`.

7. **Output space and encoding** (`dng_render.wgsl`, `standard.wgsl`).
   Converts linear ProPhoto to the target `OutputSpace` primaries, clamps each
   channel to `[0, 1]`, and applies the output space's transfer curve.

## Properties and limits

- **Neutral identity.** With every slider at its default (or only Vignette
  Midpoint or Sharpening Radius/Detail/Masking moved while their Amounts are 0),
  every stage flag is off and draws match the unadjusted path bit for bit.
- **Shared constants.** `stages.rs:constants_module` generates the WGSL module
  `deptheos::render_constants` directly from the Rust constants at pipeline
  creation so CPU and GPU definitions cannot drift.
- **Local tone on the GPU.** `LocalPlanes` (`dng_render/values.rs`) holds the
  whole frame's small planes, made once for a planes key: the coarse median
  and the guided filters' coefficients. Their cell means are made on the GPU.
  The coarse median is made of its cells there too, by the base's median
  passes, value for value what `local_tone::median` gives; the filters'
  cells are read back and the coefficients (`local_tone::guided_coeffs`)
  made of them on the CPU and uploaded. A rectangle's values are made from those planes and the log
  brightness around it, which stays on the GPU, by compute passes
  (`values.wgsl`, `median.wgsl`): Texture's blur, Sharpening's separable taps, the
  base's separable median (a sorting network of min and max written for its
  radius, `median_network`, one pass along the rows and one down the
  columns) clamped against the coarse median, and a last pass that reads the
  coefficients and writes the four values a pixel into an `Rgba32Float`
  texture the draw reads. A draw with local tone goes by strips of 512 rows
  (`FULL_STRIP`).
- **Region invariance of local tone.** Every pass reads frame coordinates, so
  a region, a band and the whole picture take the same inputs in the same
  order and agree bit for bit on one device
  (`tests/integration/local_tone.rs`).
- **Clamp placement.** Only the RAW exposure ramp's white clamp moves (when
  exposure or a local tone term is active), sending highlights to the shoulder
  before the look table. The clamps after the camera matrix, at the tone curve's
  input, and at the output stay in place.
- **Reference check.** The f64 CPU reference (`dng_render/reference.rs`) runs
  the same resolved numbers and checks the shaders within 1 code (sRGB) and
  2 codes (linear) across tested slider values.

## Related work

- The slider laws, ranges, tone map, fitted RAW operators, local tone planes,
  and post-crop vignette follow [lightcraft](https://github.com/lightcraft-rs/lightcraft)
  (commit `5bdb4e7a6`, MIT OR Apache-2.0) and its pinned `craft-libs`
  (`b2d2a1e94`, MIT OR Apache-2.0), adapted to run on linear ProPhoto with a
  dedicated exposure shoulder stage. The planes follow craft-libs' functions,
  made on the GPU with the departures ADR-137 lists.
- OkLab: B. Ottosson, "A perceptual color space for image processing", 2020.
- Chromatic adaptation: K. M. Lam, "Metamerism and Colour Constancy" (Bradford
  cone response matrix), PhD thesis, University of Bradford, 1985.
- Guided filtering: K. He, J. Sun, and X. Tang, "Guided Image Filtering", IEEE
  TPAMI, vol. 35, no. 6, pp. 1397–1409, 2013, and K. He and J. Sun, "Fast
  Guided Filter", arXiv:1505.00996, 2015.

## Decisions

- [ADR-130](../decisions/130-raw-stays-linear-and-renders-on-the-gpu.md): linear
  RAW rendering on the GPU through the DNG SDK's stages.
- [ADR-135](../decisions/135-every-draw-takes-a-look.md): non-destructive
  adjustments applied at draw time.
- [ADR-137](../decisions/137-the-adjustment-stages.md): the seven-stage order,
  clamp placement, resolve-step architecture, and departures from lightcraft.
- [ADR-138](../decisions/138-the-adjust-preview.md): interactive drag previews
  and local-tone plane handling.

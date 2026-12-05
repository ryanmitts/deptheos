// Depth focus stacking kernels.
//
// Pipeline: focus metric on the frame's own grid → WTA (warping the focus
// map as it reads it, `warped_focus`) → confidence → IIR smoothing →
// feathering → per-level pyramid blend.
//
// Scalar maps are f32: r32float textures, or row-major storage buffers
// where a pass updates in place. No read-write storage textures, which
// some Metal devices (the iOS Simulator's) lack.

#import deptheos::warp::{WarpParams, warp_src_pos, bilinear_sample, upsampled_sample, keys_sample, apply_exposure}
#import deptheos::resample::{GAUSS_HALF, DOWN_K, gauss2_up}
#import deptheos::focus
#import deptheos::accum::{FinishParams, finish_rgb}
#import deptheos::plane::plane_weight
#import deptheos::bands::{Band, band_texel}

// The rows a blend warp, downsample or level-0 blend covers. Its banded
// image is the one it warps into, or reads as the finer level.
@group(1) @binding(0) var<uniform> band: Band;

// =============================================================================
// FOCUS METRIC — the shared focus module's kernels, on the map grid.
// =============================================================================

@compute @workgroup_size(16, 16)
fn gray_downscale_h(@builtin(global_invocation_id) gid: vec3u) {
    focus::gray_downscale_h_kernel(gid);
}

@compute @workgroup_size(16, 16)
fn gray_downscale_v(@builtin(global_invocation_id) gid: vec3u) {
    focus::gray_downscale_v_kernel(gid);
}

@compute @workgroup_size(16, 16)
fn gaussian_blur_h(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_index) local_idx: u32,
) {
    focus::gaussian_blur_h_kernel(gid, local_idx);
}

@compute @workgroup_size(16, 16)
fn gaussian_blur_v(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_index) local_idx: u32,
) {
    focus::gaussian_blur_v_kernel(gid, local_idx);
}

@compute @workgroup_size(16, 16)
fn bandpass_diff(@builtin(global_invocation_id) gid: vec3u) {
    focus::bandpass_kernel(gid);
}

// =============================================================================
// BILINEAR UPSAMPLE — map-grid depth → full resolution (`upsampled_sample`),
// for the frame map. The blend reads the same values from the map grid.
// =============================================================================

@group(0) @binding(0) var us_src: texture_2d<f32>;
@group(0) @binding(1) var us_dst: texture_storage_2d<r32float, write>;

@compute @workgroup_size(16, 16)
fn upsample_bilinear(@builtin(global_invocation_id) gid: vec3u) {
    let dst_dims = textureDimensions(us_dst);
    if (gid.x >= dst_dims.x || gid.y >= dst_dims.y) {
        return;
    }
    let v = upsampled_sample(us_src, dst_dims, gid.xy).r;
    textureStore(us_dst, gid.xy, vec4f(v, 0.0, 0.0, 0.0));
}

// =============================================================================
// DEPTH WTA ACCUMULATION — best focus, depth index, opacity mean
// =============================================================================

// The frame's plane (`FramePlane`), recorded where the frame wins.
struct DepthWtaParams {
    plane: f32,
}

// The frame's finished focus map, on its own map grid.
@group(0) @binding(0) var wta_focus: texture_2d<f32>;
@group(0) @binding(1) var<storage, read_write> wta_best_focus: array<f32>;
@group(0) @binding(2) var wta_depth_index: texture_storage_2d<r32float, write>;
@group(0) @binding(3) var<storage, read_write> wta_opacity_map: array<f32>;
@group(0) @binding(4) var<uniform> wta_params: DepthWtaParams;
// Reference map grid → the frame's map grid; the identity for a frame
// without an alignment.
@group(0) @binding(5) var<uniform> wta_warp: WarpParams;
// How many frames have data at each pixel, the confidence's divisor.
@group(0) @binding(6) var<storage, read_write> wta_coverage: array<f32>;

// The frame's focus at reference map pixel `p`.
//
// Only the finished map is warped: warping the frame first would make the
// metric depend on subpixel phase, since bilinear interpolation low-passes
// more at a half-pixel than at an integer one.
//
// Bilinear, not Lanczos: ringing at edges would inflate focus and cause
// depth halos. At the identity it reproduces the map exactly.
//
// Outside [0, w−1] × [0, h−1] is zero, with no fade: a frame has no focus
// where it has no data. Clamping would smear a full-strength edge value
// across the margin into the WTA, histogram and sweeps, all before any
// crop. A fade like the pyramid's `footprint_weight` would zero every
// frame's outer pixels alike, the reference's included.
fn warped_focus(p: vec2u) -> f32 {
    let src_pos = warp_src_pos(wta_warp, p);
    if (!covers(src_pos)) {
        return 0.0;
    }
    return bilinear_sample(wta_focus, src_pos).r;
}

// Whether the frame has data at `src_pos` on its map grid.
fn covers(src_pos: vec2f) -> bool {
    let src_dims = vec2f(textureDimensions(wta_focus));
    return all(src_pos >= vec2f(0.0)) && all(src_pos <= src_dims - 1.0);
}

@compute @workgroup_size(16, 16)
fn depth_wta_accumulate(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(wta_focus);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }

    let i = gid.y * dims.x + gid.x;
    let new_focus = warped_focus(gid.xy);
    let max_focus = wta_best_focus[i];

    // A sum, made a mean over the covering frames at finalize.
    wta_opacity_map[i] = wta_opacity_map[i] + new_focus;
    if (covers(warp_src_pos(wta_warp, gid.xy))) {
        wta_coverage[i] = wta_coverage[i] + 1.0;
    }

    // Strict `>`: a tie (flat regions, all 0) keeps the earlier frame.
    if (new_focus > max_focus) {
        wta_best_focus[i] = new_focus;
        textureStore(wta_depth_index, gid.xy, vec4f(wta_params.plane, 0.0, 0.0, 0.0));
    }
}

// =============================================================================
// CONFIDENCE: opacity contrast, its histogram and percentiles, then the
// normalized map. The four passes share one uniform, at binding 2 of each.
// =============================================================================

struct ConfidenceParams {
    // The map grid's row length, for passes with no texture to measure.
    width: u32,
    total_pixels: u32,
    // `clamp(inv_range·(x − offset), 0, 1)^gamma` after the stretch.
    gamma: f32,
}

@group(0) @binding(2) var<uniform> confidence: ConfidenceParams;

// =============================================================================
// OPACITY DIFFERENCE (best-vs-average contrast)
// High = clear winner; low = ambiguous region. Runs BEFORE normalization.
// =============================================================================

// In place on the WTA's opacity sum, against its best focus.
@group(0) @binding(0) var<storage, read_write> od_opacity: array<f32>;
@group(0) @binding(1) var<storage, read> od_best_focus: array<f32>;
@group(0) @binding(3) var<storage, read> od_coverage: array<f32>;

@compute @workgroup_size(16, 16)
fn opacity_diff(@builtin(global_invocation_id) gid: vec3u) {
    let i = gid.y * confidence.width + gid.x;
    if (gid.x >= confidence.width || i >= arrayLength(&od_opacity)) {
        return;
    }
    let avg = od_opacity[i] / max(od_coverage[i], 1.0);
    let best = od_best_focus[i];
    od_opacity[i] = clamp(abs(avg - best), 0.0, 1.0);
}

// =============================================================================
// HISTOGRAM (1024 bins over [0,1])
// =============================================================================

@group(0) @binding(0) var<storage, read> hist_src: array<f32>;
@group(0) @binding(1) var<storage, read_write> hist_bins: array<atomic<u32>, 1024>;

@compute @workgroup_size(16, 16)
fn histogram_accumulate(@builtin(global_invocation_id) gid: vec3u) {
    let i = gid.y * confidence.width + gid.x;
    if (gid.x >= confidence.width || i >= arrayLength(&hist_src)) {
        return;
    }
    let val = clamp(hist_src[i], 0.0, 1.0);
    let bin = min(u32(val * 1024.0), 1023u);
    atomicAdd(&hist_bins[bin], 1u);
}

// =============================================================================
// HISTOGRAM PERCENTILE → normalization params (1st/99th, single thread).
// A bin's value is its lower edge as a u16 code (bin << 6).
// =============================================================================

struct NormOpacityParams {
    offset: f32,
    inv_range: f32,
}

@group(0) @binding(0) var<storage, read_write> hp_bins: array<atomic<u32>, 1024>;
@group(0) @binding(1) var<storage, read_write> hp_norm_out: NormOpacityParams;

@compute @workgroup_size(1)
fn histogram_percentile(@builtin(global_invocation_id) gid: vec3u) {
    // At least one pixel, or grids under 100 px would skip the stretch.
    let trim_target = max(u32(f32(confidence.total_pixels) * 0.01), 1u);

    var cumulative_low = 0u;
    var p01_bin = 0u;
    for (var i = 0u; i < 1024u; i++) {
        cumulative_low += atomicLoad(&hp_bins[i]);
        if (cumulative_low >= trim_target) {
            p01_bin = i;
            break;
        }
    }

    var cumulative_high = 0u;
    var p99_bin = 1023u;
    for (var i: i32 = 1023; i >= 0; i--) {
        cumulative_high += atomicLoad(&hp_bins[u32(i)]);
        if (cumulative_high >= trim_target) {
            p99_bin = u32(i);
            break;
        }
    }

    let p01_u16 = p01_bin << 6u;
    let p99_u16 = p99_bin << 6u;

    if (p99_bin <= p01_bin) {
        // No range to stretch: a unit range would be a hard threshold.
        hp_norm_out.offset = 0.0;
        hp_norm_out.inv_range = 1.0;
        return;
    }
    hp_norm_out.offset = f32(p01_u16) / 65535.0;
    hp_norm_out.inv_range = 65535.0 / f32(p99_u16 - p01_u16);
}

// =============================================================================
// NORMALIZE OPACITY MAP (percentile stretch), from the opacity buffer into
// the texture the smoothing reads as its guide.
// =============================================================================

@group(0) @binding(0) var<storage, read> norm_opacity: array<f32>;
@group(0) @binding(1) var<storage, read_write> norm_params: NormOpacityParams;
@group(0) @binding(3) var norm_out: texture_storage_2d<r32float, write>;

@compute @workgroup_size(16, 16)
fn normalize_opacity(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(norm_out);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let val = norm_opacity[gid.y * dims.x + gid.x];
    var result = clamp((val - norm_params.offset) * norm_params.inv_range, 0.0, 1.0);
    if (confidence.gamma != 1.0) {
        result = pow(result, confidence.gamma);
    }
    textureStore(norm_out, gid.xy, vec4f(result, 0.0, 0.0, 0.0));
}

// =============================================================================
// SMOOTHING SWEEPS
// One thread per line, serial along it. Each sweep is its own dispatch,
// reading the last one's output as a sampled texture: reading back a
// storage write is unordered on Metal without a fence, which naga does not
// emit. `MAX_MAP_SIDE` (`map_grid`) bounds a sweep's length to stay inside
// a driver's watchdog timeout.
// =============================================================================

// Texel `k` of line `line`'s sweep, from the far end when `reverse`.
fn sweep_texel(k: u32, n: u32, line: u32, horizontal: bool, reverse: bool) -> vec2u {
    let i = select(k, n - 1u - k, reverse);
    return select(vec2u(line, i), vec2u(i, line), horizontal);
}

// =============================================================================
// CONFIDENCE-MODULATED EXPONENTIAL IIR
//
// Per axis: r[n] = k1·r[n-1] + k2·(in[n-1] + in[n]),  k1 + 2·k2 = 1
// forward and backward on the same input, the two averaged (not cascaded).
// Confidence 1 → k1_weak (σ floor ≈ 0.71), confidence 0 → k1_strong.
// =============================================================================

struct IirParams {
    k1_weak: f32,
    k1_strong: f32,
    horizontal: u32,
    backward: u32,
}

fn iir_k1(confidence: f32, k1_weak: f32, k1_strong: f32) -> f32 {
    // k1 = 1 − 2·k2 is linear, so this equals interpolating k2.
    return mix(k1_strong, k1_weak, clamp(confidence, 0.0, 1.0));
}

@group(0) @binding(0) var iir_src: texture_2d<f32>;
@group(0) @binding(1) var iir_guide: texture_2d<f32>;
@group(0) @binding(2) var iir_out: texture_storage_2d<r32float, write>;
@group(0) @binding(3) var<uniform> iir_params: IirParams;
// The forward result, for the backward sweep; the forward one binds its input.
@group(0) @binding(4) var iir_fwd: texture_2d<f32>;

@compute @workgroup_size(64)
fn iir_sweep(@builtin(global_invocation_id) gid: vec3u) {
    let horizontal = iir_params.horizontal != 0u;
    let backward = iir_params.backward != 0u;
    let dims = textureDimensions(iir_src);
    let n = select(dims.y, dims.x, horizontal);
    let lines = select(dims.x, dims.y, horizontal);
    let line = gid.x;
    if (line >= lines) {
        return;
    }

    // Seeded with the input at its own end, so both ends behave alike.
    var acc = textureLoad(iir_src, sweep_texel(0u, n, line, horizontal, backward), 0).r;
    var prev = acc;
    for (var k: u32 = 0u; k < n; k++) {
        let p = sweep_texel(k, n, line, horizontal, backward);
        let cur = textureLoad(iir_src, p, 0).r;
        let k1 = iir_k1(textureLoad(iir_guide, p, 0).r, iir_params.k1_weak, iir_params.k1_strong);
        let k2 = (1.0 - k1) * 0.5;
        acc = k1 * acc + k2 * (prev + cur);
        prev = cur;
        var out = acc;
        if (backward) {
            out = 0.5 * (textureLoad(iir_fwd, p, 0).r + acc);
        }
        textureStore(iir_out, p, vec4f(out, 0.0, 0.0, 0.0));
    }
}

// =============================================================================
// DEPTH FEATHERING — power-curve snap toward the stacked frames' planes.
// power > 1 pulls values toward the nearer stacked frame, narrowing
// transitions.
// =============================================================================

struct DepthFeatherParams {
    step_size: f32,
    power: f32,
}

@group(0) @binding(0) var df_depth: texture_2d<f32>;
@group(0) @binding(1) var<uniform> df_params: DepthFeatherParams;
// Per step between frame i and i + 1, the stacked frames either side
// (`feather_spans`); equal ends leave the depth alone.
@group(0) @binding(2) var<storage, read> df_spans: array<vec2u>;
@group(0) @binding(3) var df_out: texture_storage_2d<r32float, write>;

@compute @workgroup_size(16, 16)
fn depth_feather(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(df_out);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let z = textureLoad(df_depth, gid.xy, 0).r;
    textureStore(df_out, gid.xy, vec4f(feather_depth(z), 0.0, 0.0, 0.0));
}

// The feathered value of depth `z`; `z` itself where there is nothing to
// pull toward.
fn feather_depth(z: f32) -> f32 {
    let step = df_params.step_size;
    if (step <= 0.0) {
        return z;
    }

    let x = z / step; // in frames
    let span = df_spans[u32(clamp(floor(x), 0.0, f32(arrayLength(&df_spans) - 1u)))];
    if (span.y <= span.x) {
        return z;
    }
    let half_width = f32(span.y - span.x) * 0.5;
    let nearest = f32(select(span.x, span.y, x - f32(span.x) >= half_width)) * step;
    let half_step = half_width * step;
    let dist = (z - nearest) / half_step; // normalized [-1, 1]
    let s = select(-1.0, 1.0, dist >= 0.0);
    let abs_dist = clamp(abs(dist), 0.0, 1.0);
    let feathered = pow(abs_dist, df_params.power);
    return clamp(nearest + s * half_step * feathered, 0.0, 1.0);
}

// =============================================================================
// PASS 2 — PYRAMID BLEND
//
// Per pixel the depth picks the two bracketing frames and their mix
// (`1 − |z − frame|/step`), applied at every Laplacian level against a
// confidence-weighted depth pyramid, so coarse content blends across depth
// edges, leaning to the surer side.
//
// The Gaussian σ = 0.666 2:1 resampler drops taps outside the image and
// renormalizes, unlike pyramid.wgsl, which clamps: on purpose (ADR-120).
// Accumulators are weighted sums, normalized as the collapse reads them.
// =============================================================================

// Warp the uploaded frame into reference geometry — the pyramid base.
// Keys bicubic (C = 0.6121): one under/overshoot per edge, not Lanczos-3's
// side lobes. Exact at integer positions, so the unaligned path uses the
// identity. No sRGB step: the composite keeps the source's encoding.
@group(0) @binding(0) var bw_src: texture_2d<f32>;
@group(0) @binding(1) var bw_dst: texture_storage_2d<rgba32float, write>;
@group(0) @binding(2) var<uniform> bw_params: WarpParams;

@compute @workgroup_size(16, 16)
fn blend_warp(@builtin(global_invocation_id) gid: vec3u) {
    let p = vec2u(gid.x, gid.y + band.first_row);
    if (p.x >= textureDimensions(bw_dst).x || p.y >= band.height) {
        return;
    }
    let color = keys_sample(
        bw_src,
        warp_src_pos(bw_params, p),
    );
    let corrected = vec4f(apply_exposure(color.rgb, bw_params.brightness), color.a);
    textureStore(bw_dst, band_texel(p, band), corrected);
}

// Frame pyramid: G[L+1] = the Gaussian σ = 0.666 2:1 downsample of G[L]
// (the shared resample module's taps), tiled.
//
// An 8×8 workgroup loads its 22×22 source region (7.7 KB, inside WebGPU's
// 16 KB) once: 484 reads for 64 outputs instead of 64 each. Out-of-image
// taps are dropped and renormalized per axis. Dispatched in groups of
// `G2_GROUP` (`dispatch_compute_with(.., 8)`).
@group(0) @binding(0) var g2_src: texture_2d<f32>;
@group(0) @binding(1) var g2_dst: texture_storage_2d<rgba32float, write>;

const G2_GROUP: u32 = 8u;
const G2_TILE: u32 = 22u; // 2 · G2_GROUP + 6
var<workgroup> g2_tile: array<vec4f, 484>; // G2_TILE²

@compute @workgroup_size(8, 8)
fn gauss_down2(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) li: u32,
) {
    let n = vec2i(i32(textureDimensions(g2_src).x), i32(band.height));
    let pixel = vec2u(gid.x, gid.y + band.first_row);
    // Source coordinate of tile[0]: the first tap of the group's first output.
    let origin = 2 * vec2i(wg.xy * G2_GROUP + vec2u(0u, band.first_row)) - 3;
    for (var k = li; k < G2_TILE * G2_TILE; k += G2_GROUP * G2_GROUP) {
        let p = origin + vec2i(i32(k % G2_TILE), i32(k / G2_TILE));
        var v = vec4f(0.0); // outside the image: never read (zero weight)
        if (all(p >= vec2i(0)) && all(p < n)) {
            v = textureLoad(g2_src, band_texel(vec2u(p), band), 0);
        }
        g2_tile[k] = v;
    }
    // Every thread, in range or not, must reach the barrier.
    workgroupBarrier();

    let dims = textureDimensions(g2_dst);
    if (pixel.x >= dims.x || pixel.y >= dims.y) {
        return;
    }
    let first = 2 * vec2i(pixel) - 3;
    var wx: array<f32, 8>;
    var wy: array<f32, 8>;
    var sx = 0.0;
    var sy = 0.0;
    for (var j: i32 = 0; j < 8; j++) {
        let g = GAUSS_HALF[DOWN_K[j]];
        let x = first.x + j;
        let y = first.y + j;
        wx[j] = select(0.0, g, x >= 0 && x < n.x);
        wy[j] = select(0.0, g, y >= 0 && y < n.y);
        sx += wx[j];
        sy += wy[j];
    }
    if (sx <= 0.0 || sy <= 0.0) {
        // No surviving tap (sub-2px image): nearest at floor(center).
        let p = clamp(2 * vec2i(pixel), vec2i(0), n - 1);
        textureStore(g2_dst, pixel, textureLoad(g2_src, band_texel(vec2u(p), band), 0));
        return;
    }

    let t = first - origin; // this output's first tap inside the tile
    var acc = vec4f(0.0);
    for (var j: i32 = 0; j < 8; j++) {
        if (wy[j] == 0.0) {
            continue;
        }
        let row = u32(t.y + j) * G2_TILE;
        for (var i: i32 = 0; i < 8; i++) {
            if (wx[i] == 0.0) {
                continue;
            }
            acc += g2_tile[row + u32(t.x + i)] * (wx[i] * wy[j]);
        }
    }
    textureStore(g2_dst, pixel, acc / (sx * sy));
}

// Depth pyramid, built once in begin_blend: D[L+1] is the mean of D[L] over
// 2×2, weighted by confidence^8 when `confidence_edges` is on, so an unsure
// side of a depth edge does not pull a coarse level's depth off the sure side. W[L+1] is the 2×2 mean of
// the weights. Level 0 is the map grid upsampled, never stored at full size.
// On an odd width the last column takes 2 values, on an odd height the last
// row is read twice.
@group(0) @binding(0) var cd_depth: texture_2d<f32>;
// The confidence guide (`conf_down2_map`) or W[L] (`conf_down2`).
@group(0) @binding(1) var cd_weight: texture_2d<f32>;
@group(0) @binding(2) var cd_dst: texture_storage_2d<r32float, write>;
@group(0) @binding(3) var cd_dst_weight: texture_storage_2d<r32float, write>;

// Keeps the weight above 0, so equal confidences, or none, give the mean.
const CONFIDENCE_WEIGHT_FLOOR: f32 = 1e-12;

// Write D and W at `p` from a sum of (w·z, w) over `count` values.
fn cd_store(p: vec2u, s: vec2f, count: f32) {
    textureStore(cd_dst, p, vec4f(s.x / s.y, 0.0, 0.0, 0.0));
    textureStore(cd_dst_weight, p, vec4f(s.y / count, 0.0, 0.0, 0.0));
}

// (w·z, w) of D[L] at `p`.
fn cd_level(p: vec2i) -> vec2f {
    let w = textureLoad(cd_weight, vec2u(p), 0).r;
    return vec2f(w * textureLoad(cd_depth, vec2u(p), 0).r, w);
}

@compute @workgroup_size(16, 16)
fn conf_down2(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(cd_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let n = vec2i(textureDimensions(cd_depth));
    let x0 = 2 * i32(gid.x);
    let y0 = 2 * i32(gid.y);
    let y1 = min(y0 + 1, n.y - 1);
    var s = cd_level(vec2i(x0, y0)) + cd_level(vec2i(x0, y1));
    if (x0 + 1 >= n.x) {
        cd_store(gid.xy, s, 2.0);
        return;
    }
    s += cd_level(vec2i(x0 + 1, y0)) + cd_level(vec2i(x0 + 1, y1));
    cd_store(gid.xy, s, 4.0);
}

// A full-size width and height (`collapse_base`).
struct BoxDownSize {
    width: u32,
    height: u32,
}

// `weighted` 0 gives every weight 1: the plain 2×2 mean.
struct DepthDownParams {
    width: u32,
    height: u32,
    weighted: u32,
}

@group(0) @binding(4) var<uniform> cd_params: DepthDownParams;

// (w·z, w) at full-size pixel `p`, depth and confidence upsampled from the
// map grid.
fn cd_upsampled(p: vec2i) -> vec2f {
    let size = vec2u(cd_params.width, cd_params.height);
    let z = upsampled_sample(cd_depth, size, vec2u(p)).r;
    if (cd_params.weighted == 0u) {
        return vec2f(z, 1.0);
    }
    let c = clamp(upsampled_sample(cd_weight, size, vec2u(p)).r, 0.0, 1.0);
    let c2 = c * c;
    let c4 = c2 * c2;
    let w = c4 * c4 + CONFIDENCE_WEIGHT_FLOOR;
    return vec2f(w * z, w);
}

// Level 1 from the map grid, each full-size value made as it is read.
@compute @workgroup_size(16, 16)
fn conf_down2_map(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(cd_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let n = vec2i(i32(cd_params.width), i32(cd_params.height));
    let x0 = 2 * i32(gid.x);
    let y0 = 2 * i32(gid.y);
    let y1 = min(y0 + 1, n.y - 1);
    var s = cd_upsampled(vec2i(x0, y0)) + cd_upsampled(vec2i(x0, y1));
    if (x0 + 1 >= n.x) {
        cd_store(gid.xy, s, 2.0);
        return;
    }
    s += cd_upsampled(vec2i(x0 + 1, y0)) + cd_upsampled(vec2i(x0 + 1, y1));
    cd_store(gid.xy, s, 4.0);
}

struct BlendParams {
    scaled_frame_idx: f32, // this frame's plane, frame_index / (N − 1)
    dist_below: f32,       // to the next stacked frame's plane below
    dist_above: f32,       // and above: 1 / (N − 1) unless a frame was left out
    _pad: f32,
}

// The frame's weight at depth `z` (`deptheos::plane`).
fn blend_weight(z: f32, params: BlendParams) -> f32 {
    return plane_weight(z, params.scaled_frame_idx, params.dist_below, params.dist_above);
}

// Laplacian level: acc[L] += (G[L] − up(G[L+1])) · w, alpha += w.
@group(0) @binding(0) var bl_fine: texture_2d<f32>;
@group(0) @binding(1) var bl_coarse: texture_2d<f32>;
@group(0) @binding(2) var bl_depth: texture_2d<f32>;
// The level's weighted sums (r, g, b) and weight (a), row-major at its
// size (`deptheos::accum`).
@group(0) @binding(3) var<storage, read_write> bl_acc: array<vec4f>;
@group(0) @binding(4) var<uniform> bl_params: BlendParams;

// Pixel `p`'s share at depth `z`; its fine texel is `texel`.
fn blend_level_add(p: vec2u, texel: vec2u, dims: vec2u, z: f32) {
    let w = blend_weight(z, bl_params);
    if (w <= 0.0) {
        return;
    }
    let lap = textureLoad(bl_fine, texel, 0).rgb - gauss2_up(bl_coarse, vec2i(p)).rgb;
    let i = p.y * dims.x + p.x;
    let cur = bl_acc[i];
    bl_acc[i] = vec4f(cur.rgb + lap * w, cur.a + w);
}

@compute @workgroup_size(16, 16)
fn blend_level(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(bl_fine);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    blend_level_add(gid.xy, gid.xy, dims, textureLoad(bl_depth, gid.xy, 0).r);
}

// Level 0, with `bl_depth` the map grid, upsampled as it is read.
@compute @workgroup_size(16, 16)
fn blend_level_map(@builtin(global_invocation_id) gid: vec3u) {
    let dims = vec2u(textureDimensions(bl_fine).x, band.height);
    let p = vec2u(gid.x, gid.y + band.first_row);
    if (p.x >= dims.x || p.y >= dims.y) {
        return;
    }
    blend_level_add(p, band_texel(p, band), dims, upsampled_sample(bl_depth, dims, p).r);
}

// Coarsest level: the Gaussian residual itself (no upsample).
@group(0) @binding(0) var bt_top: texture_2d<f32>;
@group(0) @binding(1) var bt_depth: texture_2d<f32>;
// As `bl_acc`, at the coarsest level's size.
@group(0) @binding(2) var<storage, read_write> bt_acc: array<vec4f>;
@group(0) @binding(3) var<uniform> bt_params: BlendParams;

// Pixel `p`'s share at depth `z`.
fn blend_top_add(p: vec2u, dims: vec2u, z: f32) {
    let w = blend_weight(z, bt_params);
    if (w <= 0.0) {
        return;
    }
    let src = textureLoad(bt_top, p, 0).rgb;
    let i = p.y * dims.x + p.x;
    let cur = bt_acc[i];
    bt_acc[i] = vec4f(cur.rgb + src * w, cur.a + w);
}

@compute @workgroup_size(16, 16)
fn blend_top(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(bt_top);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    blend_top_add(gid.xy, dims, textureLoad(bt_depth, gid.xy, 0).r);
}

// A one-level pyramid's top, level 0: `bt_depth` is the map grid.
@compute @workgroup_size(16, 16)
fn blend_top_map(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(bt_top);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    blend_top_add(gid.xy, dims, upsampled_sample(bt_depth, dims, gid.xy).r);
}

// An accumulator divided by its weight; a pixel no frame reached keeps its
// (zero) sum.
fn normalized(v: vec4f) -> vec3f {
    return select(v.rgb, v.rgb / v.a, v.a > 0.0);
}

// Collapse, coarse to fine: G[L] = acc[L] / weight (the normalized
// Laplacian) + up(G[L+1]).
@group(0) @binding(0) var cl_coarse: texture_2d<f32>;
@group(0) @binding(1) var cl_dst: texture_storage_2d<rgba32float, write>;
@group(0) @binding(2) var<storage, read> cl_lap: array<vec4f>;
// `finish_rgb`'s step, set on whichever pass writes level 0.
@group(0) @binding(3) var<uniform> cl_finish: FinishParams;

@compute @workgroup_size(16, 16)
fn collapse_level(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(cl_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let v = normalized(cl_lap[gid.y * dims.x + gid.x]) + gauss2_up(cl_coarse, vec2i(gid.xy)).rgb;
    textureStore(cl_dst, gid.xy, vec4f(finish_rgb(v, cl_finish), 1.0));
}

// Level 0 of the collapse in place: `collapse_level` written over the
// accumulator, each pixel reading and writing its own, so level 1 can be
// freed before the result is made (`store_base`).
@group(0) @binding(0) var cb_coarse: texture_2d<f32>;
@group(0) @binding(1) var<storage, read_write> cb_acc: array<vec4f>;
@group(0) @binding(2) var<uniform> cb_finish: FinishParams;
// The frame's size.
@group(0) @binding(3) var<uniform> cb_size: BoxDownSize;

@compute @workgroup_size(16, 16)
fn collapse_base(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= cb_size.width || gid.y >= cb_size.height) {
        return;
    }
    let i = gid.y * cb_size.width + gid.x;
    let v = normalized(cb_acc[i]) + gauss2_up(cb_coarse, vec2i(gid.xy)).rgb;
    cb_acc[i] = vec4f(finish_rgb(v, cb_finish), 1.0);
}

@group(0) @binding(0) var sb_dst: texture_storage_2d<rgba32float, write>;
@group(0) @binding(1) var<storage, read> sb_acc: array<vec4f>;

@compute @workgroup_size(16, 16)
fn store_base(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(sb_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    textureStore(sb_dst, gid.xy, sb_acc[gid.y * dims.x + gid.x]);
}

// =============================================================================
// BLEND RESOLVE TOP — the coarsest accumulator divided by its weight, into
// the frame pyramid's top level, where the collapse starts from
// =============================================================================

@group(0) @binding(0) var br_dst: texture_storage_2d<rgba32float, write>;
@group(0) @binding(1) var<storage, read> br_acc: array<vec4f>;
@group(0) @binding(2) var<uniform> br_finish: FinishParams;

@compute @workgroup_size(16, 16)
fn blend_resolve_top(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(br_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    // A pixel no frame reached is black; opaque, as the collapse reads rgb alone.
    let v = normalized(br_acc[gid.y * dims.x + gid.x]);
    textureStore(br_dst, gid.xy, vec4f(finish_rgb(v, br_finish), 1.0));
}

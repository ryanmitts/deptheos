// Pyramid focus stacking: Laplacian pyramid fusion (Burt & Adelson 1983)
// with soft winner-take-all and a margin mask.
//
// The soft-WTA accumulators (`deptheos::accum`) and running best keys
// (`ScalarMap`) are row-major storage buffers: no read-write storage
// texture, which some Metal devices lack.

#import deptheos::warp::{WarpParams, warp_lanczos, footprint_weight}
#import deptheos::color::linear_to_srgb3
#import deptheos::metric::{BlurParams, gaussian_weight}
#import deptheos::laplacian::{GAUSSIAN, gaussian_upsample, parity_weight, focus_metric}
#import deptheos::accum::{FinishParams, finish_rgb}
#import deptheos::bands::{Band, band_texel}

// The rows a warp, downsample or focus pass covers. Its banded image is the
// one it warps into, or reads as the finer level.
@group(1) @binding(0) var<uniform> band: Band;

// =============================================================================
// WARP INGEST — Lanczos affine warp of the source into the pyramid base.
// =============================================================================

@group(0) @binding(0) var warp_src: texture_2d<f32>;
@group(0) @binding(1) var warp_dst: texture_storage_2d<rgba32float, write>;
@group(0) @binding(2) var<uniform> warp_params: WarpParams;

@compute @workgroup_size(16, 16)
fn warp_rgba(@builtin(global_invocation_id) gid: vec3u) {
    let p = vec2u(gid.x, gid.y + band.first_row);
    if (p.x >= textureDimensions(warp_dst).x || p.y >= band.height) {
        return;
    }
    // Lanczos a=3, not bilinear: bilinear's blur varies with subpixel phase,
    // softening aligned frames and biasing the WTA toward integer shifts.
    // An identity transform reproduces the source exactly.
    var color = warp_lanczos(warp_src, warp_params, p);
    // A linear-space Laplacian over-weights highlights, so encode to sRGB.
    if (warp_params.apply_srgb != 0u) {
        color = vec4f(linear_to_srgb3(color.rgb), color.a);
    }
    textureStore(warp_dst, band_texel(p, band), color);
}

// =============================================================================
// DOWNSAMPLE — fused 5x5 Gaussian blur + 2x subsample, centered at gid*2.
// Clamps at the edges, unlike depth.wgsl's pyramid, which drops and renormalizes: on purpose (ADR-120).
//
// Tiled: an 8×8 workgroup loads its 19×19 source region (5.8 KB) once,
// clamped at load, so the result is bit-identical to an untiled kernel.
// Dispatched in `DS_GROUP` workgroups (`dispatch_compute_with(.., 8)`).
// =============================================================================

@group(0) @binding(0) var downsample_src: texture_2d<f32>;
@group(0) @binding(1) var downsample_dst: texture_storage_2d<rgba32float, write>;

const DS_GROUP: u32 = 8u;
const DS_TILE: u32 = 19u; // 2 · DS_GROUP + 3
var<workgroup> ds_tile: array<vec4f, 361>; // DS_TILE²
var<workgroup> ds_h: array<vec4f, 152>; // DS_TILE × DS_GROUP, blurred along x

@compute @workgroup_size(8, 8)
fn downsample(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_id) lid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) li: u32,
) {
    let src_max = vec2i(i32(textureDimensions(downsample_src).x), i32(band.height)) - 1;
    let pixel = vec2u(gid.x, gid.y + band.first_row);
    // Source coordinate of tile[0]: the first tap of the group's first output.
    let origin = 2 * vec2i(wg.xy * DS_GROUP + vec2u(0u, band.first_row)) - 2;
    for (var k = li; k < DS_TILE * DS_TILE; k += DS_GROUP * DS_GROUP) {
        let p = clamp(origin + vec2i(i32(k % DS_TILE), i32(k / DS_TILE)), vec2i(0), src_max);
        ds_tile[k] = textureLoad(downsample_src, band_texel(vec2u(p), band), 0);
    }
    // Every thread, in range or not, must reach the barriers.
    workgroupBarrier();

    // Separable horizontal 5-tap pass at the 8 output columns across all 19 rows.
    for (var k = li; k < DS_TILE * DS_GROUP; k += DS_GROUP * DS_GROUP) {
        let row = k / DS_GROUP;
        let ox = k % DS_GROUP;
        let base = row * DS_TILE + 2u * ox;
        ds_h[k] = ds_tile[base] * GAUSSIAN[0]
            + ds_tile[base + 1u] * GAUSSIAN[1]
            + ds_tile[base + 2u] * GAUSSIAN[2]
            + ds_tile[base + 3u] * GAUSSIAN[3]
            + ds_tile[base + 4u] * GAUSSIAN[4];
    }
    workgroupBarrier();

    let dst_dims = textureDimensions(downsample_dst);
    if (pixel.x >= dst_dims.x || pixel.y >= dst_dims.y) {
        return;
    }
    // Separable vertical 5-tap pass at this output's center row (2·lid.y + 2).
    let r0 = 2u * lid.y;
    let sum = ds_h[r0 * DS_GROUP + lid.x] * GAUSSIAN[0]
        + ds_h[(r0 + 1u) * DS_GROUP + lid.x] * GAUSSIAN[1]
        + ds_h[(r0 + 2u) * DS_GROUP + lid.x] * GAUSSIAN[2]
        + ds_h[(r0 + 3u) * DS_GROUP + lid.x] * GAUSSIAN[3]
        + ds_h[(r0 + 4u) * DS_GROUP + lid.x] * GAUSSIAN[4];

    textureStore(downsample_dst, pixel, sum);
}

// =============================================================================
// LAPLACIAN ADD: G[i] = L[i] + Upsample(G[i+1])  (reconstruction)
// =============================================================================

@group(0) @binding(0) var<storage, read> laplacian_in: array<vec4f>;
@group(0) @binding(1) var gauss_coarse_in: texture_2d<f32>;
@group(0) @binding(2) var gauss_fine_out: texture_storage_2d<rgba32float, write>;
// The collapse's finish step (`deptheos::accum::finish_rgb`).
@group(0) @binding(3) var<uniform> laplacian_finish: FinishParams;

@compute @workgroup_size(16, 16)
fn laplacian_add(@builtin(global_invocation_id) gid: vec3u) {
    let fine_dims = textureDimensions(gauss_fine_out);
    if (gid.x >= fine_dims.x || gid.y >= fine_dims.y) {
        return;
    }

    let upsampled = gaussian_upsample(gid.xy, gauss_coarse_in);
    let lap = laplacian_in[gid.y * fine_dims.x + gid.x];
    // Normalize by the total weight: the winner contributes 1, so max(1.0)
    // only guards an untouched pixel.
    let alpha = max(lap.a, 1.0);
    let normalized_lap = lap.rgb / alpha;

    let result = finish_rgb(normalized_lap + upsampled.rgb, laplacian_finish);
    textureStore(gauss_fine_out, gid.xy, vec4f(result, 1.0));
}

// =============================================================================
// LEVEL PARAMETERS AND MARGIN MASK — the margin mask is the frame's weight
// at a pyramid pixel: zero outside its footprint, one pixel of fade inside,
// so the warp's edge smear can't win pixels the frame has no data for.
// =============================================================================

struct LevelParams {
    // Soft-WTA exponent (unused by the coarsest level).
    exponent: f32,
    // 2^level: full-resolution pixels per pixel of this level.
    level_scale: f32,
    // Full-resolution frame size.
    src_w: f32,
    src_h: f32,
    // PRIOR_FROM_POOLED (the recording level, which computes the prior),
    // PRIOR_FROM_LEVEL (this level of the prior pyramid) or
    // PRIOR_FROM_UPSAMPLE (level 0).
    prior_source: u32,
    // Ratio below which a losing frame's weight pow(ratio, exponent) < 1e-8.
    min_ratio: f32,
}

const PRIOR_FROM_POOLED: u32 = 0u;
const PRIOR_FROM_LEVEL: u32 = 1u;
const PRIOR_FROM_UPSAMPLE: u32 = 2u;
// Keeps a frame with no fine detail at all from scoring exactly zero.
const PRIOR_EPSILON: f32 = 1e-6;
// The stacker's `PRIOR_EXPONENT`, evaluated by `prior_scale` as sqrt(p) * sqrt(sqrt(p)).
const PRIOR_EXPONENT: f32 = 0.75;

fn level_mask(gid: vec2u, warp: WarpParams, level: LevelParams) -> f32 {
    return footprint_weight(
        warp,
        vec2f(gid) * level.level_scale,
        vec2f(level.src_w, level.src_h),
        level.level_scale,
    );
}

// =============================================================================
// FOCUS + WTA — one pass per level: focus metric, its blur, and the soft
// winner-take-all accumulation of the Laplacian.
//
// Tiled: a 16×16 workgroup computes the Laplacian and metric for its 22×22
// region (outputs plus a FW_HALO halo) in workgroup memory, clamped into the
// level, so the blur matches a clamped H-then-V blur over a stored map and
// the expensive Laplacian is computed once per pixel.
//
// The blur (σ from the smoothness slider, `iir_blur_sigma` in focus.rs;
// half_width 0 is none) suppresses noise-driven winner flipping. The winner
// keeps full weight, the loser blends in at pow(ratio, exponent). The
// footprint mask applies after the blur, so its zero is hard at the boundary.
//
// The mask is a class, not just a scale: a frame with data always beats one
// without, and frames without data compete among themselves on raw focus,
// so where no frame has data the stack blends as an unmasked one would.
// Letting one frame own those pixels leaves a bright band along the crop
// once the coarse upsample spreads it.
//
// The focus prior: each level's focus is multiplied by prior^exponent, the
// frame's fine-scale sharpness around the pixel (the recording level's
// pooled metric, pyramided down and upsampled to level 0). It keeps coarse
// levels from picking a frame blurred at a bright edge, which leaves a glow.
// The recording level runs first in each frame, since it writes the prior.
//
// Stored key: focus × mask ≥ 0 for data frames; −1/(1 + focus) in [−1, 0)
// for masked ones (monotonic, below any data key). best_focus starts at −2
// (`FOCUS_SENTINEL`), so the first frame always wins.
// =============================================================================

// The focus a key encodes (the sentinel decodes negative; callers clamp).
fn key_focus(key: f32) -> f32 {
    return select(-1.0 / key - 1.0, key, key >= 0.0);
}

const FW_GROUP: u32 = 16u;
// Largest blur half-width the tile holds (asserted where the params are built).
const FW_HALO: u32 = 3u;
const FW_TILE: u32 = 22u; // FW_GROUP + 2 · FW_HALO
// Coarse region needed to upsample a 22×22 fine tile: at most 11 + 3 = 14 per axis.
const FW_COARSE_TILE: u32 = 14u;
// Prior region needed to upsample a 16×16 output tile at level 0: 8 + 3 = 11 per axis.
const FW_PRIOR_TILE: u32 = 11u;
var<workgroup> fw_coarse: array<vec4f, 196>; // FW_COARSE_TILE²
var<workgroup> fw_focus: array<f32, 484>; // FW_TILE², the unblurred metric
var<workgroup> fw_rows: array<f32, 352>; // FW_TILE rows × FW_GROUP columns, blurred along x
// Only referenced by `focus_wta_record`, so `focus_wta` does not allocate it.
var<workgroup> fw_pool_rows: array<f32, 352>; // the same, pooled for the winner record
// Only referenced by `focus_wta`, so `focus_wta_record` does not allocate it.
var<workgroup> fw_prior_tile: array<f32, 121>; // FW_PRIOR_TILE²
// The tap weights, taps −FW_HALO…FW_HALO: the focus blur's from FW_BLUR,
// the pooling's from FW_POOL, made once per group by `load_weights`.
var<workgroup> fw_weights: array<f32, 14>;
const FW_TAPS: u32 = 7u; // 2 · FW_HALO + 1
const FW_BLUR: u32 = 0u;
const FW_POOL: u32 = 7u;

// The winner record (`fw_winner`) names, per pixel of the recording level,
// the frame whose detail the result shows. It is decided at one level
// (`RECORD_LEVEL`) on the metric pooled over the halo, not by the WTA's own
// decision, which a sharp frame's Laplacian zero crossings would speckle.
// FW_POOL_SIGMA is that pooling's σ, over ±FW_HALO taps.
const FW_POOL_SIGMA: f32 = 1.5;

@group(0) @binding(0) var fw_gauss_fine: texture_2d<f32>;
@group(0) @binding(1) var fw_gauss_coarse: texture_2d<f32>;
// The soft-WTA sums (r, g, b) and weight (a).
@group(0) @binding(2) var<storage, read_write> fw_best_rgb: array<vec4f>;
// The running best key per pixel (`encode_key`).
@group(0) @binding(3) var<storage, read_write> fw_best_focus: array<f32>;
@group(0) @binding(4) var<uniform> fw_level: LevelParams;
@group(0) @binding(5) var<uniform> fw_warp: WarpParams;
@group(0) @binding(6) var<uniform> fw_blur: BlurParams;
// The frame's prior, read by non-recording levels (`focus_wta`).
@group(0) @binding(7) var fw_prior_in: texture_2d<f32>;
// The winner record, best pooled key, and prior output, used only by
// `focus_wta_record` (at the recording level).
@group(2) @binding(0) var fw_winner: texture_storage_2d<r32float, write>;
@group(2) @binding(1) var<storage, read_write> fw_winner_best: array<f32>;
@group(2) @binding(2) var fw_prior_out: texture_storage_2d<r32float, write>;

// The stored key for `focus` under mask `m`; `key_focus` decodes it.
fn encode_key(focus: f32, m: f32) -> f32 {
    return select(-1.0 / (1.0 + max(focus, 0.0)), focus * m, m > 0.0);
}

// Compute one tile pixel's Laplacian and store its focus metric in `fw_focus`.
fn compute_tile_pixel(tile: vec2i, origin: vec2i, level_max: vec2i, c_origin: vec2i) -> vec4f {
    let p = vec2u(clamp(origin + tile, vec2i(0), level_max));
    let c = vec2i(p / 2u) - c_origin;
    let odd = (p & vec2u(1u)) == vec2u(1u);
    var upsampled = vec4f(0.0);
    let j0 = select(0, 1, odd.y);
    let i0 = select(0, 1, odd.x);
    for (var jj: i32 = j0; jj < 3; jj++) {
        let row = u32(c.y - 1 + jj) * FW_COARSE_TILE;
        let wy = parity_weight(odd.y, jj);
        for (var ii: i32 = i0; ii < 3; ii++) {
            let wx = parity_weight(odd.x, ii);
            upsampled += fw_coarse[row + u32(c.x - 1 + ii)] * (wx * wy);
        }
    }
    upsampled *= 4.0;
    let lap_pixel = textureLoad(fw_gauss_fine, band_texel(p, band), 0) - upsampled;
    fw_focus[u32(tile.y) * FW_TILE + u32(tile.x)] = focus_metric(lap_pixel, upsampled);
    return lap_pixel;
}

// Map halo thread index `li` in 0..228 to its (x, y) in the 22×22 tile border.
fn halo_tile(li: u32) -> vec2i {
    const TOP_END: u32 = FW_HALO * FW_TILE; // 66
    const BOT_END: u32 = 2u * TOP_END; // 132
    const LEFT_END: u32 = BOT_END + FW_GROUP * FW_HALO; // 180
    if (li < TOP_END) {
        return vec2i(i32(li % FW_TILE), i32(li / FW_TILE));
    }
    if (li < BOT_END) {
        let h = li - TOP_END;
        return vec2i(i32(h % FW_TILE), i32(FW_HALO + FW_GROUP + h / FW_TILE));
    }
    if (li < LEFT_END) {
        let h = li - BOT_END;
        return vec2i(i32(h % FW_HALO), i32(FW_HALO + h / FW_HALO));
    }
    let h = li - LEFT_END;
    return vec2i(i32(FW_HALO + FW_GROUP + h % FW_HALO), i32(FW_HALO + h / FW_HALO));
}

// The metric over the tile into `fw_focus`, returning this thread's own output
// Laplacian in a register (no workgroup `fw_lap` array needed). The halo is
// skipped when neither the blur nor the winner record's pooling reads it.
fn load_tile(li: u32, lid: vec2u, origin: vec2i, level_max: vec2i, r: i32, record: bool) -> vec4f {
    let cmax = vec2i(textureDimensions(fw_gauss_coarse)) - 1;
    let p_min = clamp(origin, vec2i(0), level_max);
    let c_origin = vec2i(vec2u(p_min) / 2u) - 1;
    if (li < FW_COARSE_TILE * FW_COARSE_TILE) {
        let ct = vec2i(i32(li % FW_COARSE_TILE), i32(li / FW_COARSE_TILE));
        let cp = clamp(c_origin + ct, vec2i(0), cmax);
        fw_coarse[li] = textureLoad(fw_gauss_coarse, cp, 0);
    }
    workgroupBarrier();

    let inner_tile = vec2i(lid + vec2u(FW_HALO));
    let lap_pixel = compute_tile_pixel(inner_tile, origin, level_max, c_origin);

    const HALO_PIXELS: u32 = FW_TILE * FW_TILE - FW_GROUP * FW_GROUP; // 228
    if ((r > 0 || record) && li < HALO_PIXELS) {
        let _halo_lap = compute_tile_pixel(halo_tile(li), origin, level_max, c_origin);
    }
    return lap_pixel;
}

// The blur's and the pooling's tap weights into `fw_weights`, before the
// barrier after `load_tile`.
fn load_weights(li: u32) {
    if (li < 2u * FW_TAPS) {
        let pool = li >= FW_TAPS;
        let offset = f32(i32(li % FW_TAPS) - i32(FW_HALO));
        fw_weights[li] = gaussian_weight(offset, select(fw_blur.sigma, FW_POOL_SIGMA, pool));
    }
}

// Tap `i`'s weight in the `weights` half of `fw_weights` (FW_BLUR, FW_POOL).
fn tap_weight(weights: u32, i: i32) -> f32 {
    return fw_weights[weights + u32(i + i32(FW_HALO))];
}

// Where row-blur output `k` (tile row k / FW_GROUP, group column
// k % FW_GROUP) is centered in `fw_focus`.
fn row_center(k: u32) -> u32 {
    return (k / FW_GROUP) * FW_TILE + k % FW_GROUP + FW_HALO;
}

// Normalized Gaussian blur of `fw_focus` along x, taps −r…r.
fn row_blur(center: u32, r: i32, weights: u32) -> f32 {
    var sum = 0.0;
    var weight_sum = 0.0;
    for (var i: i32 = -r; i <= r; i++) {
        let wt = tap_weight(weights, i);
        sum += fw_focus[u32(i32(center) + i)] * wt;
        weight_sum += wt;
    }
    return sum / weight_sum;
}

// Where tap `j` of a column blur at group pixel `lid` reads a row-blurred
// array (`fw_rows`, `fw_pool_rows`).
fn column_tap(lid: vec2u, j: i32) -> u32 {
    return u32(i32(lid.y + FW_HALO) + j) * FW_GROUP + lid.x;
}

// Normalized Gaussian blurs along y, one per row-blurred array, since naga
// takes no pointer to workgroup memory as an argument.
fn column_blur_rows(lid: vec2u, r: i32) -> f32 {
    var sum = 0.0;
    var weight_sum = 0.0;
    for (var j: i32 = -r; j <= r; j++) {
        let wt = tap_weight(FW_BLUR, j);
        sum += fw_rows[column_tap(lid, j)] * wt;
        weight_sum += wt;
    }
    return sum / weight_sum;
}

fn column_blur_pool(lid: vec2u, r: i32) -> f32 {
    var sum = 0.0;
    var weight_sum = 0.0;
    for (var j: i32 = -r; j <= r; j++) {
        let wt = tap_weight(FW_POOL, j);
        sum += fw_pool_rows[column_tap(lid, j)] * wt;
        weight_sum += wt;
    }
    return sum / weight_sum;
}

// The winner record's WTA on the pooled metric, with its own running best.
fn record_winner(pixel: vec2u, width: u32, pooled: f32, m: f32) {
    let pooled_key = encode_key(pooled, m);
    let best_index = pixel.y * width + pixel.x;
    if (pooled_key > fw_winner_best[best_index]) {
        fw_winner_best[best_index] = pooled_key;
        textureStore(fw_winner, pixel, vec4f(fw_warp.plane, 0.0, 0.0, 0.0));
    }
}

// Add this frame's Laplacian to the pixel's running sum under `key`.
// On a losing frame, skips reading and writing `fw_best_rgb` when the frame
// is in a lower class or its weight `pow(ratio, exponent) < 1e-8`. On a new
// winner, only skips the read across classes where the prior weight is
// strictly zero (including frame 0), so large accumulators are never truncated.
fn accumulate_soft_wta(pixel: vec2u, width: u32, key: f32, lap_pixel: vec4f) {
    let acc_index = pixel.y * width + pixel.x;
    let best = fw_best_focus[acc_index];
    // Floor on the divisor of the soft-WTA ratio.
    let THRESHOLD = 1e-10;
    // Across classes the loser gets nothing.
    let same_class = (key >= 0.0) == (best >= 0.0);
    let f_new = max(key_focus(key), 0.0);
    let f_best = max(key_focus(best), 0.0);

    if (key > best) {
        if (!same_class) {
            fw_best_rgb[acc_index] = vec4f(lap_pixel.rgb, 1.0);
        } else {
            let acc = fw_best_rgb[acc_index];
            let ratio = clamp(f_best / max(f_new, THRESHOLD), 0.0, 1.0);
            let weight = pow(ratio, fw_level.exponent);
            fw_best_rgb[acc_index] = vec4f(
                acc.rgb * weight + lap_pixel.rgb,
                acc.a * weight + 1.0
            );
        }
        fw_best_focus[acc_index] = key;
    } else {
        if (!same_class) {
            return;
        }
        let ratio = clamp(f_new / max(f_best, THRESHOLD), 0.0, 1.0);
        if (ratio < fw_level.min_ratio) {
            return;
        }
        let acc = fw_best_rgb[acc_index];
        let weight = pow(ratio, fw_level.exponent);
        fw_best_rgb[acc_index] = vec4f(
            acc.rgb + lap_pixel.rgb * weight,
            acc.a + weight
        );
    }
}

// `prior^0.75 = sqrt(p) * sqrt(sqrt(p))` (PRIOR_EXPONENT = 0.75).
fn prior_scale(prior: f32) -> f32 {
    let p = max(prior, 0.0) + PRIOR_EPSILON;
    let s = sqrt(p);
    return s * sqrt(s);
}

@compute @workgroup_size(16, 16)
fn focus_wta(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_id) lid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) li: u32,
) {
    let dims = vec2u(textureDimensions(fw_gauss_fine).x, band.height);
    let pixel = vec2u(gid.x, gid.y + band.first_row);
    let r = i32(fw_blur.half_width);
    let wg_origin = wg.xy * FW_GROUP + vec2u(0u, band.first_row);

    let lap_pixel = load_tile(
        li,
        lid.xy,
        vec2i(wg_origin) - i32(FW_HALO),
        vec2i(dims) - 1,
        r,
        false,
    );
    if (li < FW_TAPS) {
        let offset = f32(i32(li) - i32(FW_HALO));
        fw_weights[li] = gaussian_weight(offset, fw_blur.sigma);
    }
    // Tile the level-0 prior upsample before the existing barrier.
    let p_origin = vec2i(wg_origin / 2u) - 1;
    if (fw_level.prior_source == PRIOR_FROM_UPSAMPLE && li < FW_PRIOR_TILE * FW_PRIOR_TILE) {
        let p_max = vec2i(textureDimensions(fw_prior_in)) - 1;
        let pt = vec2i(i32(li % FW_PRIOR_TILE), i32(li / FW_PRIOR_TILE));
        let pp = clamp(p_origin + pt, vec2i(0), p_max);
        fw_prior_tile[li] = textureLoad(fw_prior_in, vec2u(pp), 0).r;
    }
    workgroupBarrier();

    // Blur every tile row along x for the focus blur.
    if (r > 0) {
        for (var k = li; k < FW_TILE * FW_GROUP; k += FW_GROUP * FW_GROUP) {
            fw_rows[k] = row_blur(row_center(k), r, FW_BLUR);
        }
        workgroupBarrier();
    }

    if (pixel.x >= dims.x || pixel.y >= dims.y) {
        return;
    }

    var raw_focus: f32;
    if (r > 0) {
        raw_focus = column_blur_rows(lid.xy, r);
    } else {
        raw_focus = fw_focus[(lid.y + FW_HALO) * FW_TILE + lid.x + FW_HALO];
    }

    let m = level_mask(pixel, fw_warp, fw_level);

    var prior: f32;
    if (fw_level.prior_source == PRIOR_FROM_UPSAMPLE) {
        let pc = vec2i(pixel / 2u) - p_origin;
        let odd = (pixel & vec2u(1u)) == vec2u(1u);
        var up = 0.0;
        let j0 = select(0, 1, odd.y);
        let i0 = select(0, 1, odd.x);
        for (var jj: i32 = j0; jj < 3; jj++) {
            let row = u32(pc.y - 1 + jj) * FW_PRIOR_TILE;
            let wy = parity_weight(odd.y, jj);
            for (var ii: i32 = i0; ii < 3; ii++) {
                up += fw_prior_tile[row + u32(pc.x - 1 + ii)] * (parity_weight(odd.x, ii) * wy);
            }
        }
        prior = up * 4.0;
    } else {
        prior = textureLoad(fw_prior_in, pixel, 0).r;
    }
    let focus = max(raw_focus, 0.0) * prior_scale(prior);

    accumulate_soft_wta(pixel, dims.x, encode_key(focus, m), lap_pixel);
}

@compute @workgroup_size(16, 16)
fn focus_wta_record(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_id) lid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) li: u32,
) {
    let dims = vec2u(textureDimensions(fw_gauss_fine).x, band.height);
    let pixel = vec2u(gid.x, gid.y + band.first_row);
    let r = i32(fw_blur.half_width);
    let pool_r = i32(FW_HALO);

    let lap_pixel = load_tile(
        li,
        lid.xy,
        vec2i(wg.xy * FW_GROUP + vec2u(0u, band.first_row)) - i32(FW_HALO),
        vec2i(dims) - 1,
        r,
        true,
    );
    load_weights(li);
    workgroupBarrier();

    // Blur every tile row along x, for the focus blur and the record's pooling.
    for (var k = li; k < FW_TILE * FW_GROUP; k += FW_GROUP * FW_GROUP) {
        if (r > 0) {
            fw_rows[k] = row_blur(row_center(k), r, FW_BLUR);
        }
        fw_pool_rows[k] = row_blur(row_center(k), pool_r, FW_POOL);
    }
    workgroupBarrier();

    if (pixel.x >= dims.x || pixel.y >= dims.y) {
        return;
    }

    var raw_focus: f32;
    if (r > 0) {
        raw_focus = column_blur_rows(lid.xy, r);
    } else {
        raw_focus = fw_focus[(lid.y + FW_HALO) * FW_TILE + lid.x + FW_HALO];
    }

    let m = level_mask(pixel, fw_warp, fw_level);
    let pooled = column_blur_pool(lid.xy, pool_r);
    textureStore(fw_prior_out, pixel, vec4f(max(pooled, 0.0), 0.0, 0.0, 0.0));

    let focus = max(raw_focus, 0.0) * prior_scale(pooled);
    record_winner(pixel, dims.x, pooled, m);
    accumulate_soft_wta(pixel, dims.x, encode_key(focus, m), lap_pixel);
}

// =============================================================================
// ACCUMULATE SUM (coarsest level — mask-weighted average across frames)
// While no frame has had data at a pixel, alpha counts down and rgb holds
// the masked frames' plain sum; the first frame with data replaces it.
// =============================================================================

@group(0) @binding(0) var curr_rgb: texture_2d<f32>;
// As `fw_best_rgb`, at the coarsest level's size.
@group(0) @binding(1) var<storage, read_write> acc_rgb: array<vec4f>;
@group(0) @binding(2) var<uniform> acc_level: LevelParams;
@group(0) @binding(3) var<uniform> acc_warp: WarpParams;

@compute @workgroup_size(16, 16)
fn accumulate_sum(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(curr_rgb);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }

    let curr = textureLoad(curr_rgb, gid.xy, 0);
    let i = gid.y * dims.x + gid.x;
    let acc = acc_rgb[i];
    let m = level_mask(gid.xy, acc_warp, acc_level);
    if (m > 0.0) {
        if (acc.a > 0.0) {
            acc_rgb[i] = vec4f(acc.rgb + curr.rgb * m, acc.a + m);
        } else {
            acc_rgb[i] = vec4f(curr.rgb * m, m);
        }
    } else if (acc.a <= 0.0) {
        acc_rgb[i] = vec4f(acc.rgb + curr.rgb, acc.a - 1.0);
    }
}

// =============================================================================
// NORMALIZE COARSEST (divide by accumulated mask weight; a negative alpha is
// the masked-frame count of the fallback average)
// =============================================================================

@group(0) @binding(0) var<storage, read> normalize_in: array<vec4f>;
@group(0) @binding(1) var normalize_out: texture_storage_2d<rgba32float, write>;
@group(0) @binding(2) var<uniform> normalize_finish: FinishParams;

@compute @workgroup_size(16, 16)
fn normalize_coarsest(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(normalize_out);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let acc = normalize_in[gid.y * dims.x + gid.x];
    let rgb = select(acc.rgb, acc.rgb / abs(acc.a), acc.a != 0.0);
    textureStore(normalize_out, gid.xy, vec4f(finish_rgb(rgb, normalize_finish), 1.0));
}

// =============================================================================
// PRIOR DOWNSAMPLE — tiled separable 5+5 `downsample` for the one-channel prior.
// Dispatched in `DS_GROUP` workgroups (`dispatch_compute_with(.., 8)`).
// =============================================================================

@group(0) @binding(0) var prior_src: texture_2d<f32>;
@group(0) @binding(1) var prior_dst: texture_storage_2d<r32float, write>;

var<workgroup> pd_tile: array<f32, 361>; // DS_TILE²
var<workgroup> pd_h: array<f32, 152>; // DS_TILE × DS_GROUP

@compute @workgroup_size(8, 8)
fn prior_downsample(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(local_invocation_id) lid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) li: u32,
) {
    let src_max = vec2i(textureDimensions(prior_src)) - 1;
    let origin = 2 * vec2i(wg.xy * DS_GROUP) - 2;
    for (var k = li; k < DS_TILE * DS_TILE; k += DS_GROUP * DS_GROUP) {
        let p = clamp(origin + vec2i(i32(k % DS_TILE), i32(k / DS_TILE)), vec2i(0), src_max);
        pd_tile[k] = textureLoad(prior_src, vec2u(p), 0).r;
    }
    workgroupBarrier();

    for (var k = li; k < DS_TILE * DS_GROUP; k += DS_GROUP * DS_GROUP) {
        let row = k / DS_GROUP;
        let ox = k % DS_GROUP;
        let base = row * DS_TILE + 2u * ox;
        pd_h[k] = pd_tile[base] * GAUSSIAN[0]
            + pd_tile[base + 1u] * GAUSSIAN[1]
            + pd_tile[base + 2u] * GAUSSIAN[2]
            + pd_tile[base + 3u] * GAUSSIAN[3]
            + pd_tile[base + 4u] * GAUSSIAN[4];
    }
    workgroupBarrier();

    let dst_dims = textureDimensions(prior_dst);
    if (gid.x >= dst_dims.x || gid.y >= dst_dims.y) {
        return;
    }
    let r0 = 2u * lid.y;
    let sum = pd_h[r0 * DS_GROUP + lid.x] * GAUSSIAN[0]
        + pd_h[(r0 + 1u) * DS_GROUP + lid.x] * GAUSSIAN[1]
        + pd_h[(r0 + 2u) * DS_GROUP + lid.x] * GAUSSIAN[2]
        + pd_h[(r0 + 3u) * DS_GROUP + lid.x] * GAUSSIAN[3]
        + pd_h[(r0 + 4u) * DS_GROUP + lid.x] * GAUSSIAN[4];
    textureStore(prior_dst, gid.xy, vec4f(sum, 0.0, 0.0, 0.0));
}

// =============================================================================
// FRAME MAP — the winner record at full size: each pixel its recording-level
// pixel's frame, with that frame's plane in a stack of the planes given
// (`PyramidStacker::frame_map_from`).
// =============================================================================

struct FrameMapParams {
    // The recording level: full-size pixel p reads record pixel p >> shift.
    shift: u32,
    // The last plane's index in the stack the record was written for.
    last: f32,
}

@group(0) @binding(0) var frame_map_src: texture_2d<f32>;
@group(0) @binding(1) var frame_map_dst: texture_storage_2d<r32float, write>;
// The planes by frame index.
@group(0) @binding(2) var<storage, read> frame_map_planes: array<f32>;
@group(0) @binding(3) var<uniform> frame_map_params: FrameMapParams;

@compute @workgroup_size(16, 16)
fn frame_map(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(frame_map_dst);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    let plane = textureLoad(frame_map_src, gid.xy >> vec2u(frame_map_params.shift), 0).r;
    let index = min(
        u32(round(plane * frame_map_params.last)),
        arrayLength(&frame_map_planes) - 1u,
    );
    textureStore(frame_map_dst, gid.xy, vec4f(frame_map_planes[index], 0.0, 0.0, 0.0));
}

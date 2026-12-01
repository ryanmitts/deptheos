// The local tone's values of a rectangle of the frame, made on the GPU
// from its log brightness (`values.rs`): every pass reads frame
// coordinates, so a region's values are the whole frame's.

// One pass over a rectangle. `src` is the origin of the source texture in
// its space, `dst` the rectangle written (xy, then its size), `at` the
// output texel of its first value (xy) and the space's size (zw), `n` the
// pass's own numbers and `more` a second texture's origin (xy).
struct Pass {
    src: vec4u,
    dst: vec4u,
    at: vec4u,
    n: vec4u,
    more: vec4u,
}

@group(0) @binding(0) var<uniform> job: Pass;
@group(0) @binding(1) var src: texture_2d<f32>;
@group(0) @binding(2) var dst: texture_storage_2d<r32float, write>;
@group(0) @binding(3) var<storage, read> taps: array<f32>;
@group(0) @binding(4) var light: texture_2d<f32>;
@group(0) @binding(5) var coarse: texture_2d<f32>;

// `t`'s value at `p` of its space, the texture's texel (0, 0) at `origin`.
fn load(t: texture_2d<f32>, p: vec2i, origin: vec2u) -> f32 {
    let size = vec2i(textureDimensions(t));
    return textureLoad(t, clamp(p - vec2i(origin), vec2i(0), size - vec2i(1)), 0).r;
}

// `t`, a plane of cells of `stride` pixels whose first cell is `origin`, at
// frame pixel `p`: bilinear between cell centers, the edge cells of the
// `cells` in all held past their centers.
fn enlarged(t: texture_2d<f32>, p: vec2u, stride: u32, origin: vec2u, cells: vec2u) -> vec4f {
    let u = (vec2f(p) + 0.5) / f32(stride) - 0.5;
    let f = floor(u);
    let w = u - f;
    let last = vec2i(cells) - vec2i(1);
    let size = vec2i(textureDimensions(t)) - vec2i(1);
    let a = clamp(clamp(vec2i(f), vec2i(0), last) - vec2i(origin), vec2i(0), size);
    let b = clamp(clamp(vec2i(f) + vec2i(1), vec2i(0), last) - vec2i(origin), vec2i(0), size);
    let top = mix(textureLoad(t, vec2i(a.x, a.y), 0), textureLoad(t, vec2i(b.x, a.y), 0), w.x);
    let bottom = mix(textureLoad(t, vec2i(a.x, b.y), 0), textureLoad(t, vec2i(b.x, b.y), 0), w.x);
    return mix(top, bottom, w.y);
}

// Each cell of `n.x` pixels as the mean of the source's pixels in it, the
// frame (`at.zw`) cutting the last cells short.
@compute @workgroup_size(16, 16)
fn shrink(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let stride = job.n.x;
    let first = (job.dst.xy + gid.xy) * stride;
    let end = min(first + vec2u(stride), job.at.zw);
    var sum = 0.0;
    for (var y = first.y; y < end.y; y++) {
        for (var x = first.x; x < end.x; x++) {
            sum += load(src, vec2i(vec2u(x, y)), job.src.xy);
        }
    }
    let count = f32((end.x - first.x) * (end.y - first.y));
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(sum / count, 0.0, 0.0, 0.0));
}

// One direction (`n.z`: 0 across, 1 down) of a separable blur with the
// `2 * n.y + 1` taps from `n.x`, edges clamped to the space.
@compute @workgroup_size(16, 16)
fn blur(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let p = vec2i(job.dst.xy + gid.xy);
    let r = i32(job.n.y);
    let along = vec2i(i32(job.n.z == 0u), i32(job.n.z != 0u));
    let last = vec2i(job.at.zw) - vec2i(1);
    var sum = 0.0;
    for (var k = -r; k <= r; k++) {
        let q = clamp(p + along * k, vec2i(0), last);
        sum += load(src, q, job.src.xy) * taps[job.n.x + u32(k + r)];
    }
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(sum, 0.0, 0.0, 0.0));
}

// The largest median radius (`local_tone::BASE_DETAIL_MAX`).
const MEDIAN_REACH: u32 = 24u;

// The median of `v`'s first `n` values, `n` odd.
fn median(v: ptr<function, array<f32, 49>>, n: u32) -> f32 {
    let middle = n / 2u;
    for (var i = 0u; i < n; i++) {
        let a = (*v)[i];
        var below = 0u;
        for (var j = 0u; j < n; j++) {
            let b = (*v)[j];
            below += u32(b < a || (b == a && j < i));
        }
        if (below == middle) {
            return a;
        }
    }
    return (*v)[middle];
}

// The median along (`n.z`: 0 across, 1 down) of `2 * n.y + 1` values.
fn median_along(p: vec2i, across: bool) -> f32 {
    let r = i32(min(job.n.y, MEDIAN_REACH));
    let along = vec2i(i32(across), i32(!across));
    let last = vec2i(job.at.zw) - vec2i(1);
    var v: array<f32, 49>;
    for (var k = -r; k <= r; k++) {
        v[u32(k + r)] = load(src, clamp(p + along * k, vec2i(0), last), job.src.xy);
    }
    return median(&v, u32(2 * r + 1));
}

// The median along each row.
@compute @workgroup_size(16, 16)
fn median_rows(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let p = vec2i(job.dst.xy + gid.xy);
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(median_along(p, true), 0.0, 0.0, 0.0));
}

// The log brightness (`light`, its origin `more.xy`) without detail finer
// than the median: each value clamped between the median down the rows'
// medians and, with `n.z` set, the coarse median, whose cells are `n.x`
// pixels.
@compute @workgroup_size(16, 16)
fn detail_free(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let p = vec2i(job.dst.xy + gid.xy);
    let fine = median_along(p, false);
    var out = fine;
    if (job.n.z != 0u) {
        let wide = enlarged(coarse, vec2u(p), job.n.x, vec2u(0u), textureDimensions(coarse)).r;
        let l = load(light, p, job.more.xy);
        out = clamp(l, min(fine, wide), max(fine, wide));
    }
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(out, 0.0, 0.0, 0.0));
}

// The last job. `rect` is the rectangle written, `frame` the frame's
// size (xy) and the terms that run (z: 1 the base, 2 Clarity, 4 Texture,
// 8 Sharpening), `origins` the log brightness's origin (xy) and the
// blurred cells' (zw), `steps` the pixels a cell of the base's
// coefficients, Clarity's and Texture's blur each cover.
struct Finish {
    rect: vec4u,
    frame: vec4u,
    origins: vec4u,
    steps: vec4u,
}

@group(0) @binding(10) var<uniform> fin: Finish;
@group(0) @binding(11) var fin_light: texture_2d<f32>;
@group(0) @binding(12) var fin_free: texture_2d<f32>;
@group(0) @binding(13) var fin_base: texture_2d<f32>;
@group(0) @binding(14) var fin_clarity: texture_2d<f32>;
@group(0) @binding(15) var fin_texture: texture_2d<f32>;
@group(0) @binding(16) var fin_sharpen: texture_2d<f32>;
@group(0) @binding(17) var fin_out: texture_storage_2d<rgba32float, write>;

fn cells_of(frame: vec2u, stride: u32) -> vec2u {
    return (frame + vec2u(stride - 1u)) / stride;
}

// Each pixel's values: its base, or its log brightness without one; then
// its log brightness less Clarity's filter, less Texture's blur and less
// Sharpening's, each 0 without it.
@compute @workgroup_size(16, 16)
fn finish(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= fin.rect.z || gid.y >= fin.rect.w) {
        return;
    }
    let p = fin.rect.xy + gid.xy;
    let frame = fin.frame.xy;
    let l = load(fin_light, vec2i(p), fin.origins.xy);
    var out = vec4f(l, 0.0, 0.0, 0.0);
    if ((fin.frame.z & 1u) != 0u) {
        let ab = enlarged(fin_base, p, fin.steps.x, vec2u(0u), cells_of(frame, fin.steps.x));
        out.x = ab.x * textureLoad(fin_free, vec2i(gid.xy), 0).r + ab.y;
    }
    if ((fin.frame.z & 2u) != 0u) {
        let ab = enlarged(fin_clarity, p, fin.steps.y, vec2u(0u), cells_of(frame, fin.steps.y));
        out.y = l - (ab.x * l + ab.y);
    }
    if ((fin.frame.z & 4u) != 0u) {
        let cells = cells_of(frame, fin.steps.z);
        out.z = l - enlarged(fin_texture, p, fin.steps.z, fin.origins.zw, cells).r;
    }
    if ((fin.frame.z & 8u) != 0u) {
        out.w = l - textureLoad(fin_sharpen, vec2i(gid.xy), 0).r;
    }
    textureStore(fin_out, vec2i(gid.xy), out);
}

// A strip's values added to a grid's sums. `strip` is the values'
// rectangle of the frame, `cells` the grid cells it touches (xy, then how
// many), `grid` the grid's size, `pixels` the frame pixels per cell.
struct Gather {
    strip: vec4u,
    cells: vec4u,
    grid: vec4u,
    pixels: vec4f,
}

@group(0) @binding(20) var<uniform> gather: Gather;
@group(0) @binding(21) var gathered: texture_2d<f32>;
@group(0) @binding(22) var<storage, read_write> sums: array<vec4f>;
@group(0) @binding(23) var grid_out: texture_storage_2d<rgba32float, write>;

// Each cell's sum of the strip's values in it, edge pixels weighted by
// how much of them it covers.
@compute @workgroup_size(16, 16)
fn gather_strip(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= gather.cells.z || gid.y >= gather.cells.w) {
        return;
    }
    let cell = gather.cells.xy + gid.xy;
    let lo = vec2f(cell) * gather.pixels.xy;
    let hi = vec2f(cell + vec2u(1u)) * gather.pixels.xy;
    let strip_end = gather.strip.xy + gather.strip.zw;
    let first = max(vec2u(floor(lo)), gather.strip.xy);
    let end = min(vec2u(ceil(hi)), strip_end);
    var sum = vec4f(0.0);
    for (var y = first.y; y < end.y; y++) {
        let tall = min(f32(y) + 1.0, hi.y) - max(f32(y), lo.y);
        for (var x = first.x; x < end.x; x++) {
            let wide = min(f32(x) + 1.0, hi.x) - max(f32(x), lo.x);
            let v = textureLoad(gathered, vec2i(vec2u(x, y) - gather.strip.xy), 0);
            sum += v * max(wide, 0.0) * max(tall, 0.0);
        }
    }
    sums[cell.y * gather.grid.x + cell.x] += sum;
}

// The grid's means, from its sums.
@compute @workgroup_size(16, 16)
fn grid_means(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= gather.grid.x || gid.y >= gather.grid.y) {
        return;
    }
    let area = gather.pixels.x * gather.pixels.y;
    let sum = sums[gid.y * gather.grid.x + gid.x];
    textureStore(grid_out, vec2i(gid.xy), sum / area);
}

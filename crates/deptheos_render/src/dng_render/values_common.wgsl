// What the local tone's passes share (`values.rs`): the passes of
// `values.wgsl` and `median.wgsl` follow it in their modules.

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


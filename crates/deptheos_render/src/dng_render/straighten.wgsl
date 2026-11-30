// A drawn part of the picture resampled onto the canvas it is turned on:
// Lanczos-3, the stackers' sampler, in the drawn values.

#import deptheos::quantize::quantize_rgb_u16
#import deptheos::warp::lanczos_sample

@group(0) @binding(0) var in_tex: texture_2d<f32>;
#ifdef SOURCE_RGBA16UNORM
@group(0) @binding(1) var out_tex: texture_storage_2d<rgba16unorm, write>;
#else
@group(0) @binding(1) var out_tex: texture_storage_2d<rgba32float, write>;
#endif

struct StraightenParams {
    // The input texel (its center at its index) under the cell's first
    // pixel: zw whole texels, and xy from there.
    at: vec4f,
    // How far one pixel across (xy) and one down (zw) move it.
    steps: vec4f,
    // Where the picture's edges are in those texels, least (xy) and
    // greatest (zw): past them it is black, with no alpha.
    edges: vec4f,
    // xy = the size drawn, zw = its place in the output.
    size: vec4u,
    // xy = the first pixel drawn, from the cell's first.
    first: vec4u,
}
@group(0) @binding(2) var<uniform> params: StraightenParams;

// Positions are kept to this part of a texel, which f32 holds exactly
// anywhere in a texture: a canvas pixel samples alike from any input.
const PARTS: f32 = 1024.0;

@compute @workgroup_size(16, 16)
fn straighten(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= params.size.x || gid.y >= params.size.y) {
        return;
    }
    let to = params.size.zw + gid.xy;
    let p = vec2f(params.first.xy + gid.xy);
    let moved = params.at.xy + p.x * params.steps.xy + p.y * params.steps.zw;
    let pos = params.at.zw + floor(moved * PARTS + 0.5) / PARTS;
    if (any(pos < params.edges.xy) || any(pos > params.edges.zw)) {
        textureStore(out_tex, to, vec4f(0.0));
        return;
    }
    let rgb = lanczos_sample(in_tex, pos).rgb;
#ifdef SOURCE_RGBA16UNORM
    textureStore(out_tex, to, vec4f(quantize_rgb_u16(rgb), 1.0));
#else
    textureStore(out_tex, to, vec4f(rgb, 1.0));
#endif
}

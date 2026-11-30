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
    // xy = the input texel (its center at its index) under the first pixel
    // drawn.
    at: vec4f,
    // How far one pixel across (xy) and one down (zw) move it.
    steps: vec4f,
    // Where the picture's edges are in those texels, least (xy) and
    // greatest (zw): past them it is black.
    edges: vec4f,
    // xy = the size drawn, zw = its place in the output.
    size: vec4u,
}
@group(0) @binding(2) var<uniform> params: StraightenParams;

@compute @workgroup_size(16, 16)
fn straighten(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= params.size.x || gid.y >= params.size.y) {
        return;
    }
    let p = vec2f(gid.xy);
    let pos = params.at.xy + p.x * params.steps.xy + p.y * params.steps.zw;
    var rgb = vec3f(0.0);
    if (all(pos >= params.edges.xy) && all(pos <= params.edges.zw)) {
        rgb = lanczos_sample(in_tex, pos).rgb;
    }
    let to = params.size.zw + gid.xy;
#ifdef SOURCE_RGBA16UNORM
    textureStore(out_tex, to, vec4f(quantize_rgb_u16(rgb), 1.0));
#else
    textureStore(out_tex, to, vec4f(rgb, 1.0));
#endif
}

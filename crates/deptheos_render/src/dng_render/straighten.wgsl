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
    // xy = the input texel (its center at its index) under the output's
    // first pixel, zw = how far one pixel across moves it. One pixel down
    // moves it by (-w, z).
    place: vec4f,
    // xy = the output's size.
    size: vec4u,
}
@group(0) @binding(2) var<uniform> params: StraightenParams;

@compute @workgroup_size(16, 16)
fn straighten(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= params.size.x || gid.y >= params.size.y) {
        return;
    }
    let p = vec2f(gid.xy);
    let across = params.place.zw;
    let pos = params.place.xy + p.x * across + p.y * vec2f(-across.y, across.x);
    let rgb = lanczos_sample(in_tex, pos).rgb;
#ifdef SOURCE_RGBA16UNORM
    textureStore(out_tex, gid.xy, vec4f(quantize_rgb_u16(rgb), 1.0));
#else
    textureStore(out_tex, gid.xy, vec4f(rgb, 1.0));
#endif
}

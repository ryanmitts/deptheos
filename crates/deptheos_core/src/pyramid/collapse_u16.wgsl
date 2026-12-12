// Final level of Pyramid collapse fused with crop and exact u16 quantization
// into rgba16unorm, avoiding a full-size rgba32float temporary (720 MB at 45 MP).

#import deptheos::laplacian::gaussian_upsample
#import deptheos::accum::{FinishParams, finish_rgb}
#import deptheos::quantize::quantize_rgb_u16

struct CropParams {
    origin_x: u32,
    origin_y: u32,
    full_width: u32,
    _pad: u32,
}

@group(0) @binding(0) var<storage, read> laplacian_in: array<vec4f>;
@group(0) @binding(1) var gauss_coarse_in: texture_2d<f32>;
@group(0) @binding(2) var gauss_fine_out: texture_storage_2d<rgba16unorm, write>;
@group(0) @binding(3) var<uniform> laplacian_finish: FinishParams;
@group(0) @binding(4) var<uniform> crop: CropParams;

@compute @workgroup_size(16, 16)
fn laplacian_add_u16(@builtin(global_invocation_id) gid: vec3u) {
    let out_dims = textureDimensions(gauss_fine_out);
    if (gid.x >= out_dims.x || gid.y >= out_dims.y) {
        return;
    }
    let p = vec2u(gid.x + crop.origin_x, gid.y + crop.origin_y);
    let upsampled = gaussian_upsample(p, gauss_coarse_in);
    let lap = laplacian_in[p.y * crop.full_width + p.x];
    let alpha = max(lap.a, 1.0);
    let result = finish_rgb(lap.rgb / alpha + upsampled.rgb, laplacian_finish);
    textureStore(gauss_fine_out, gid.xy, vec4f(quantize_rgb_u16(result), 1.0));
}

// The histogram's counts (ADR-138): how many of a window's pixels show
// each 8-bit value, every pixel whatever its alpha, as the CPU would
// round them (`io::quantize_u16`, then `io::u16_to_u8`).

#import deptheos::quantize::quantize_rgb_u16

@group(0) @binding(0) var picture: texture_2d<f32>;
// Red's 256 bins, green's, blue's, then luma's.
@group(0) @binding(1) var<storage, read_write> bins: array<atomic<u32>, 1024>;
@group(0) @binding(2) var<uniform> window: vec4u;

@compute @workgroup_size(16, 16)
fn histogram(@builtin(global_invocation_id) id: vec3u) {
    if (id.x >= window.z || id.y >= window.w) {
        return;
    }
    let drawn = textureLoad(picture, vec2i(window.xy + id.xy), 0).rgb;
    // Each is a whole code over 65535, so this finds that code.
    let code = vec3u(quantize_rgb_u16(drawn) * 65535.0 + 0.5);
    let v = (code * 255u + 32767u) / 65535u;
    // Rec. 709 luma of the display values.
    let luma = (2126u * v.r + 7152u * v.g + 722u * v.b + 5000u) / 10000u;
    atomicAdd(&bins[v.r], 1u);
    atomicAdd(&bins[256u + v.g], 1u);
    atomicAdd(&bins[512u + v.b], 1u);
    atomicAdd(&bins[768u + luma], 1u);
}

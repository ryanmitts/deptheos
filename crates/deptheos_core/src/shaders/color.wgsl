// sRGB ↔ linear: the exact piecewise IEC 61966-2-1 curves.
//
// Focus metrics and the Laplacian pyramid run on sRGB-encoded values: in
// linear space highlights weigh too much and darken the result. The output
// stays linear for writing back to DNG.

#define_import_path deptheos::color

fn linear_to_srgb_channel(c: f32) -> f32 {
    if (c <= 0.0031308) {
        return c * 12.92;
    }
    return 1.055 * pow(c, 1.0 / 2.4) - 0.055;
}

fn srgb_to_linear_channel(c: f32) -> f32 {
    if (c <= 0.04045) {
        return c / 12.92;
    }
    return pow((c + 0.055) / 1.055, 2.4);
}

// The same curves on three channels at once, branch-free: each value as
// its channel's function gives it.
fn linear_to_srgb3(c: vec3f) -> vec3f {
    let low = c * 12.92;
    let high = 1.055 * pow(max(c, vec3f(0.0031308)), vec3f(1.0 / 2.4)) - 0.055;
    return select(high, low, c <= vec3f(0.0031308));
}

fn srgb_to_linear3(c: vec3f) -> vec3f {
    let low = c / 12.92;
    let high = pow((max(c, vec3f(0.04045)) + 0.055) / 1.055, vec3f(2.4));
    return select(high, low, c <= vec3f(0.04045));
}

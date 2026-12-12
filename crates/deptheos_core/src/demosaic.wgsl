// A Bayer mosaic finished as LibRaw's PPG decode finishes it (ADR-179):
// black and gain per pattern color, border_interpolate(3), PPG's three
// passes, then LibRaw's flip. The same per-pixel model as
// deptheos_raw's reference, which a test holds equal to LibRaw.

// Header words, then the mosaic's u16 values two to a word, row by row.
const HEADER: u32 = 16u;
@group(0) @binding(0) var<storage, read> data: array<u32>;

#ifdef SOURCE_RGBA16UNORM
@group(1) @binding(0) var rgba_out: texture_storage_2d<rgba16unorm, write>;
#else
@group(1) @binding(0) var rgba_out: texture_storage_2d<rgba32float, write>;
#endif

fn width() -> i32 { return i32(data[0]); }
fn height() -> i32 { return i32(data[1]); }

// The pattern color as copied, 0 to 3 (3 the second green).
fn color(y: i32, x: i32) -> u32 {
    return (data[2] >> ((((u32(y) << 1u) & 14u) | (u32(x) & 1u)) << 1u)) & 3u;
}

// The color PPG reads: the second green is green.
fn ppg(y: i32, x: i32) -> u32 {
    let c = color(y, x);
    return select(c, 1u, c == 3u);
}

// The raw value less its black, times its gain, truncated and clipped.
fn scaled(y: i32, x: i32) -> i32 {
    let i = u32(y * width() + x);
    let raw = (data[HEADER + (i >> 1u)] >> ((i & 1u) * 16u)) & 0xffffu;
    let c = color(y, x);
    let black = data[4u + c];
    let v = select(0u, raw - black, raw > black);
    let gain = bitcast<f32>(data[8u + c]);
    return clamp(i32(f32(v) * gain), 0, 65535);
}

fn native(y: i32, x: i32, c: u32) -> i32 {
    return select(0, scaled(y, x), ppg(y, x) == c);
}

// border_interpolate: the 3x3 mean of channel `c`'s own values.
fn border(y: i32, x: i32, c: u32) -> i32 {
    var sum = 0u;
    var n = 0u;
    for (var yy = y - 1; yy <= y + 1; yy++) {
        for (var xx = x - 1; xx <= x + 1; xx++) {
            if (yy >= 0 && yy < height() && xx >= 0 && xx < width() && ppg(yy, xx) == c) {
                sum += u32(scaled(yy, xx));
                n += 1u;
            }
        }
    }
    return select(0, i32(sum / max(n, 1u)), n > 0u);
}

// Green after PPG's first pass.
fn green(y: i32, x: i32) -> i32 {
    let c = ppg(y, x);
    if (c == 1u) {
        return scaled(y, x);
    }
    if (y < 3 || y >= height() - 3 || x < 3 || x >= width() - 3) {
        return border(y, x, 1u);
    }
    var guess: array<i32, 2>;
    var diff: array<i32, 2>;
    let dirs = array<vec2i, 2>(vec2i(0, 1), vec2i(1, 0));
    let own = scaled(y, x);
    for (var i = 0; i < 2; i++) {
        let d = dirs[i];
        let g_m1 = native(y - d.x, x - d.y, 1u);
        let g_p1 = native(y + d.x, x + d.y, 1u);
        let c_m2 = native(y - 2 * d.x, x - 2 * d.y, c);
        let c_p2 = native(y + 2 * d.x, x + 2 * d.y, c);
        let g_m3 = native(y - 3 * d.x, x - 3 * d.y, 1u);
        let g_p3 = native(y + 3 * d.x, x + 3 * d.y, 1u);
        guess[i] = (g_m1 + own + g_p1) * 2 - c_m2 - c_p2;
        diff[i] = (abs(c_m2 - own) + abs(c_p2 - own) + abs(g_m1 - g_p1)) * 3
            + (abs(g_p3 - g_p1) + abs(g_m3 - g_m1)) * 2;
    }
    let i = select(0, 1, diff[0] > diff[1]);
    let d = dirs[i];
    let a = native(y + d.x, x + d.y, 1u);
    let b = native(y - d.x, x - d.y, 1u);
    return clamp(guess[i] >> 2u, min(a, b), max(a, b));
}

// Channel `c` after all of PPG.
fn channel(y: i32, x: i32, c: u32) -> i32 {
    if (c == 1u) {
        return green(y, x);
    }
    let f = ppg(y, x);
    if (f == c) {
        return scaled(y, x);
    }
    if (y < 1 || y >= height() - 1 || x < 1 || x >= width() - 1) {
        return border(y, x, c);
    }
    if (f == 1u) {
        // Second pass: across to the neighbors holding `c`.
        let d = select(vec2i(1, 0), vec2i(0, 1), ppg(y, x + 1) == c);
        let v = native(y - d.x, x - d.y, c) + native(y + d.x, x + d.y, c) + 2 * green(y, x)
            - green(y - d.x, x - d.y) - green(y + d.x, x + d.y);
        return clamp(v >> 1u, 0, 65535);
    }
    // Third pass: the diagonals, the other chroma.
    let g = green(y, x);
    var guess: array<i32, 2>;
    var diff: array<i32, 2>;
    let dirs = array<vec2i, 2>(vec2i(1, 1), vec2i(1, -1));
    for (var i = 0; i < 2; i++) {
        let d = dirs[i];
        let a = native(y - d.x, x - d.y, c);
        let b = native(y + d.x, x + d.y, c);
        let ga = green(y - d.x, x - d.y);
        let gb = green(y + d.x, x + d.y);
        diff[i] = abs(a - b) + abs(ga - g) + abs(gb - g);
        guess[i] = a + b + 2 * g - ga - gb;
    }
    var v: i32;
    if (diff[0] != diff[1]) {
        v = guess[select(0, 1, diff[0] > diff[1])] >> 1u;
    } else {
        v = (guess[0] + guess[1]) >> 2u;
    }
    return clamp(v, 0, 65535);
}

@compute @workgroup_size(16, 16)
fn demosaic(@builtin(global_invocation_id) gid: vec3u) {
    let dims = textureDimensions(rgba_out);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }
    // LibRaw's flip_index: transpose, then mirror rows, then columns.
    let flip = data[3];
    var y = i32(gid.y);
    var x = i32(gid.x);
    if ((flip & 4u) != 0u) {
        let t = y;
        y = x;
        x = t;
    }
    if ((flip & 2u) != 0u) {
        y = height() - 1 - y;
    }
    if ((flip & 1u) != 0u) {
        x = width() - 1 - x;
    }
    let rgb = vec3f(f32(channel(y, x, 0u)), f32(channel(y, x, 1u)), f32(channel(y, x, 2u)));
    textureStore(rgba_out, gid.xy, vec4f(rgb / 65535.0, 1.0));
}

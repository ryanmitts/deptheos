// A Bayer mosaic finished as LibRaw's PPG decode finishes it (ADR-179):
// black and gain per pattern color, border_interpolate(3), PPG's three
// passes, then LibRaw's flip. The same per-pixel model as
// deptheos_raw's reference, which a test holds equal to LibRaw.
//
// Each 16×16 workgroup loads a 24×24 tile of scaled raw samples into
// workgroup memory (4-pixel halo: ±1 for chroma neighbors, ±3 for green),
// computes an 18×18 tile of PPG pass-1 green, then finishes each pixel's
// red and blue from the tiles.

// Header words, then the mosaic's u16 values two to a word, row by row.
const HEADER: u32 = 16u;
@group(0) @binding(0) var<storage, read> data: array<u32>;

#ifdef SOURCE_RGBA16UNORM
@group(1) @binding(0) var rgba_out: texture_storage_2d<rgba16unorm, write>;
#else
@group(1) @binding(0) var rgba_out: texture_storage_2d<rgba32float, write>;
#endif

const S_PAD: i32 = 4;
const S_SIZE: u32 = 24u; // 16 + 2 * 4
const G_PAD: i32 = 1;
const G_SIZE: u32 = 18u; // 16 + 2 * 1

var<workgroup> s_tile: array<i32, 576>; // 24 * 24 scaled mosaic
var<workgroup> g_tile: array<i32, 324>; // 18 * 18 pass-1 green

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
fn scaled_raw(y: i32, x: i32, w: i32) -> i32 {
    let i = u32(y * w + x);
    let raw = (data[HEADER + (i >> 1u)] >> ((i & 1u) * 16u)) & 0xffffu;
    let c = color(y, x);
    let black = data[4u + c];
    let v = select(0u, raw - black, raw > black);
    let gain = bitcast<f32>(data[8u + c]);
    return i32(clamp(f32(v) * gain, 0.0, 65535.0));
}

fn s_at(sy: i32, sx: i32) -> i32 {
    return s_tile[u32(sy) * S_SIZE + u32(sx)];
}

fn g_at(gy: i32, gx: i32) -> i32 {
    return g_tile[u32(gy) * G_SIZE + u32(gx)];
}

fn native_at(y: i32, x: i32, sy: i32, sx: i32, c: u32) -> i32 {
    return select(0, s_at(sy, sx), ppg(y, x) == c);
}

// border_interpolate: the 3x3 mean of channel `c`'s own values.
fn border(y: i32, x: i32, sy: i32, sx: i32, c: u32, w: i32, h: i32) -> i32 {
    var sum = 0u;
    var n = 0u;
    for (var dy = -1; dy <= 1; dy++) {
        let yy = y + dy;
        if (yy < 0 || yy >= h) {
            continue;
        }
        for (var dx = -1; dx <= 1; dx++) {
            let xx = x + dx;
            if (xx >= 0 && xx < w && ppg(yy, xx) == c) {
                sum += u32(s_at(sy + dy, sx + dx));
                n += 1u;
            }
        }
    }
    return select(0, i32(sum / max(n, 1u)), n > 0u);
}

// Green after PPG's first pass, reading scaled samples from `s_tile`.
fn compute_green(y: i32, x: i32, sy: i32, sx: i32, w: i32, h: i32) -> i32 {
    let c = ppg(y, x);
    if (c == 1u) {
        return s_at(sy, sx);
    }
    if (y < 3 || y >= h - 3 || x < 3 || x >= w - 3) {
        return border(y, x, sy, sx, 1u, w, h);
    }
    var guess: array<i32, 2>;
    var diff: array<i32, 2>;
    let dirs = array<vec2i, 2>(vec2i(0, 1), vec2i(1, 0));
    let own = s_at(sy, sx);
    for (var i = 0; i < 2; i++) {
        let d = dirs[i];
        let g_m1 = native_at(y - d.x, x - d.y, sy - d.x, sx - d.y, 1u);
        let g_p1 = native_at(y + d.x, x + d.y, sy + d.x, sx + d.y, 1u);
        let c_m2 = native_at(y - 2 * d.x, x - 2 * d.y, sy - 2 * d.x, sx - 2 * d.y, c);
        let c_p2 = native_at(y + 2 * d.x, x + 2 * d.y, sy + 2 * d.x, sx + 2 * d.y, c);
        let g_m3 = native_at(y - 3 * d.x, x - 3 * d.y, sy - 3 * d.x, sx - 3 * d.y, 1u);
        let g_p3 = native_at(y + 3 * d.x, x + 3 * d.y, sy + 3 * d.x, sx + 3 * d.y, 1u);
        guess[i] = (g_m1 + own + g_p1) * 2 - c_m2 - c_p2;
        diff[i] = (abs(c_m2 - own) + abs(c_p2 - own) + abs(g_m1 - g_p1)) * 3
            + (abs(g_p3 - g_p1) + abs(g_m3 - g_m1)) * 2;
    }
    let i = select(0, 1, diff[0] > diff[1]);
    let d = dirs[i];
    let a = native_at(y + d.x, x + d.y, sy + d.x, sx + d.y, 1u);
    let b = native_at(y - d.x, x - d.y, sy - d.x, sx - d.y, 1u);
    return clamp(guess[i] >> 2u, min(a, b), max(a, b));
}

// Red (`c == 0`) or blue (`c == 2`) after PPG's second and third passes.
fn compute_chroma(
    y: i32,
    x: i32,
    sy: i32,
    sx: i32,
    gy: i32,
    gx: i32,
    c: u32,
    g: i32,
    w: i32,
    h: i32,
) -> i32 {
    let f = ppg(y, x);
    if (f == c) {
        return s_at(sy, sx);
    }
    if (y < 1 || y >= h - 1 || x < 1 || x >= w - 1) {
        return border(y, x, sy, sx, c, w, h);
    }
    if (f == 1u) {
        // Second pass: across to the neighbors holding `c`.
        let d = select(vec2i(1, 0), vec2i(0, 1), ppg(y, x + 1) == c);
        let v = native_at(y - d.x, x - d.y, sy - d.x, sx - d.y, c)
            + native_at(y + d.x, x + d.y, sy + d.x, sx + d.y, c)
            + 2 * g
            - g_at(gy - d.x, gx - d.y)
            - g_at(gy + d.x, gx + d.y);
        return clamp(v >> 1u, 0, 65535);
    }
    // Third pass: the diagonals, the other chroma.
    var guess: array<i32, 2>;
    var diff: array<i32, 2>;
    let dirs = array<vec2i, 2>(vec2i(1, 1), vec2i(1, -1));
    for (var i = 0; i < 2; i++) {
        let d = dirs[i];
        let a = native_at(y - d.x, x - d.y, sy - d.x, sx - d.y, c);
        let b = native_at(y + d.x, x + d.y, sy + d.x, sx + d.y, c);
        let ga = g_at(gy - d.x, gx - d.y);
        let gb = g_at(gy + d.x, gx + d.y);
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
fn demosaic(
    @builtin(global_invocation_id) gid: vec3u,
    @builtin(workgroup_id) wg: vec3u,
    @builtin(local_invocation_index) local_idx: u32,
) {
    let w = i32(data[0]);
    let h = i32(data[1]);
    let flip = data[3];

    // Origin of this workgroup's 16×16 block in mosaic coordinates.
    let transposed = (flip & 4u) != 0u;
    let base_y = i32(select(wg.y, wg.x, transposed) * 16u);
    let base_x = i32(select(wg.x, wg.y, transposed) * 16u);
    let y0 = select(base_y, h - 16 - base_y, (flip & 2u) != 0u);
    let x0 = select(base_x, w - 16 - base_x, (flip & 1u) != 0u);

    // Stage 1: load 24×24 scaled mosaic tile.
    for (var k = local_idx; k < 576u; k += 256u) {
        let sy = i32(k / S_SIZE);
        let sx = i32(k % S_SIZE);
        let my = y0 + sy - S_PAD;
        let mx = x0 + sx - S_PAD;
        if (my >= 0 && my < h && mx >= 0 && mx < w) {
            s_tile[k] = scaled_raw(my, mx, w);
        } else {
            s_tile[k] = 0;
        }
    }
    workgroupBarrier();

    // Stage 2: compute 18×18 pass-1 green tile.
    for (var k = local_idx; k < 324u; k += 256u) {
        let gy = i32(k / G_SIZE);
        let gx = i32(k % G_SIZE);
        let my = y0 + gy - G_PAD;
        let mx = x0 + gx - G_PAD;
        if (my >= 0 && my < h && mx >= 0 && mx < w) {
            g_tile[k] = compute_green(my, mx, gy + 3, gx + 3, w, h);
        } else {
            g_tile[k] = 0;
        }
    }
    workgroupBarrier();

    let dims = textureDimensions(rgba_out);
    if (gid.x >= dims.x || gid.y >= dims.y) {
        return;
    }

    // LibRaw's flip_index: transpose, then mirror rows, then columns.
    var y = i32(gid.y);
    var x = i32(gid.x);
    if (transposed) {
        let t = y;
        y = x;
        x = t;
    }
    if ((flip & 2u) != 0u) {
        y = h - 1 - y;
    }
    if ((flip & 1u) != 0u) {
        x = w - 1 - x;
    }

    let sy = y - y0 + S_PAD;
    let sx = x - x0 + S_PAD;
    let gy = y - y0 + G_PAD;
    let gx = x - x0 + G_PAD;
    let g = g_at(gy, gx);
    let r = compute_chroma(y, x, sy, sx, gy, gx, 0u, g, w, h);
    let b = compute_chroma(y, x, sy, sx, gy, gx, 2u, g, w, h);
    textureStore(rgba_out, gid.xy, vec4f(vec3f(f32(r), f32(g), f32(b)) / 65535.0, 1.0));
}

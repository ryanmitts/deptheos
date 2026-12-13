//! A Bayer frame left as its mosaic, for the GPU to finish as LibRaw's PPG
//! decode would (ADR-179).

/// What `dt_raw_decode_bayer` hands back besides the pixels.
#[repr(C)]
#[derive(Default)]
pub(crate) struct DtRawBayer {
    pub is_bayer: i32,
    pub width: i32,
    pub height: i32,
    pub filters: u32,
    pub filters_ppg: u32,
    pub black: [u16; 4],
    pub scale: [f32; 4],
    pub flip: i32,
}

/// A Bayer frame's visible mosaic as stored, and what turns it into the
/// pixels [`crate::read`] gives: per pattern color the black subtracted and
/// the gain, then PPG and LibRaw's orientation.
#[derive(Clone, Debug)]
pub struct Mosaic {
    /// `width * height` raw values, row by row, before the flip.
    pub pixels: Vec<u16>,
    pub width: u32,
    pub height: u32,
    /// LibRaw's pattern as the values are read: colors 0–3, 3 the second
    /// green, which is scaled as itself and then read as green.
    pub filters: u32,
    pub black: [u16; 4],
    pub scale: [f32; 4],
    /// 1 mirrors columns, 2 rows, 4 transposes first (LibRaw's flip).
    pub flip: u32,
}

impl Mosaic {
    /// The upright size.
    pub fn upright(&self) -> (u32, u32) {
        if self.flip & 4 != 0 { (self.height, self.width) } else { (self.width, self.height) }
    }

    /// The pattern color at `row`, `col`, 0–3.
    pub fn color(&self, row: u32, col: u32) -> usize {
        (self.filters >> ((((row << 1) & 14) | (col & 1)) << 1) & 3) as usize
    }

    /// The value at `row`, `col` with its black subtracted and its gain
    /// applied, as LibRaw's copy and scale leave it.
    pub fn scaled(&self, row: u32, col: u32) -> u16 {
        let c = self.color(row, col);
        let raw = self.pixels[row as usize * self.width as usize + col as usize];
        let v = raw.saturating_sub(self.black[c]);
        ((f32::from(v) * self.scale[c]) as i32).clamp(0, 65535) as u16
    }

    /// Half-size upright RGB, one pixel per 2×2 block (its red, the mean
    /// of its greens, its blue, each as [`Self::scaled`]), for aligning a
    /// frame without demosaicing it on the CPU (ADR-179). The width and
    /// height, then the interleaved values.
    pub fn superpixels(&self) -> (u32, u32, Vec<u16>) {
        let (hw, hh) = (self.width / 2, self.height / 2);
        let (w, h) = if self.flip & 4 != 0 { (hh, hw) } else { (hw, hh) };
        let mut out = vec![0u16; w as usize * h as usize * 3];
        for row in 0..h {
            for col in 0..w {
                let (mut y, mut x) = if self.flip & 4 != 0 { (col, row) } else { (row, col) };
                if self.flip & 2 != 0 {
                    y = hh - 1 - y;
                }
                if self.flip & 1 != 0 {
                    x = hw - 1 - x;
                }
                let mut sum = [0u32; 3];
                for (dy, dx) in [(0, 0), (0, 1), (1, 0), (1, 1)] {
                    let (r, c) = (2 * y + dy, 2 * x + dx);
                    let channel = match self.color(r, c) {
                        3 => 1,
                        c => c,
                    };
                    sum[channel] += u32::from(self.scaled(r, c));
                }
                let i = (row as usize * w as usize + col as usize) * 3;
                out[i] = sum[0] as u16;
                out[i + 1] = (sum[1] / 2) as u16;
                out[i + 2] = sum[2] as u16;
            }
        }
        (w, h, out)
    }

    /// Half-size upright luma in `[0, 1]`, one sample per 2×2 block weighted
    /// by `weights` (`[R, G, B]`, each green taking half of `weights[1]`),
    /// for aligning a frame without building an RGB16 buffer (ADR-179).
    pub fn superpixel_luma(&self, weights: [f32; 3]) -> (u32, u32, Vec<f32>) {
        let (hw, hh) = ((self.width / 2) as usize, (self.height / 2) as usize);
        let (w, h) = if self.flip & 4 != 0 { (hh, hw) } else { (hw, hh) };
        let mut out = vec![0.0f32; w * h];
        if hw == 0 || hh == 0 {
            return (w as u32, h as u32, out);
        }
        // The 2×2 Bayer pattern is constant across every block: hoist its
        // four blacks, gains and luma weights out of the pixel loop.
        let mut black = [0u16; 4];
        let mut scale = [0.0f32; 4];
        let mut kw = [0.0f32; 4];
        for (i, (dy, dx)) in [(0, 0), (0, 1), (1, 0), (1, 1)].into_iter().enumerate() {
            let c = self.color(dy, dx);
            black[i] = self.black[c];
            scale[i] = self.scale[c];
            kw[i] = match c {
                0 => weights[0],
                1 | 3 => weights[1] * 0.5,
                _ => weights[2],
            } / 65535.0;
        }
        let sample = |raw: u16, i: usize| -> f32 {
            (f32::from(raw.saturating_sub(black[i])) * scale[i]).clamp(0.0, 65535.0) * kw[i]
        };
        let stride = self.width as usize;
        let flip = self.flip;
        if flip & 4 == 0 {
            for y in 0..hh {
                let row0 = &self.pixels[(2 * y) * stride..(2 * y) * stride + hw * 2];
                let row1 = &self.pixels[(2 * y + 1) * stride..(2 * y + 1) * stride + hw * 2];
                let dst_y = if flip & 2 != 0 { hh - 1 - y } else { y };
                let dst = &mut out[dst_y * hw..(dst_y + 1) * hw];
                if flip & 1 == 0 {
                    for (x, d) in dst.iter_mut().enumerate() {
                        let x2 = 2 * x;
                        *d = sample(row0[x2], 0)
                            + sample(row0[x2 + 1], 1)
                            + sample(row1[x2], 2)
                            + sample(row1[x2 + 1], 3);
                    }
                } else {
                    for x in 0..hw {
                        let x2 = 2 * x;
                        dst[hw - 1 - x] = sample(row0[x2], 0)
                            + sample(row0[x2 + 1], 1)
                            + sample(row1[x2], 2)
                            + sample(row1[x2 + 1], 3);
                    }
                }
            }
        } else {
            for y in 0..hh {
                let row0 = &self.pixels[(2 * y) * stride..(2 * y) * stride + hw * 2];
                let row1 = &self.pixels[(2 * y + 1) * stride..(2 * y + 1) * stride + hw * 2];
                let dst_x = if flip & 2 != 0 { hh - 1 - y } else { y };
                for x in 0..hw {
                    let x2 = 2 * x;
                    let dst_y = if flip & 1 != 0 { hw - 1 - x } else { x };
                    out[dst_y * w + dst_x] = sample(row0[x2], 0)
                        + sample(row0[x2 + 1], 1)
                        + sample(row1[x2], 2)
                        + sample(row1[x2 + 1], 3);
                }
            }
        }
        (w as u32, h as u32, out)
    }

    /// The source pixel of upright `row`, `col` (LibRaw's flip_index).
    pub fn source(&self, row: u32, col: u32) -> (u32, u32) {
        let (mut r, mut c) = if self.flip & 4 != 0 { (col, row) } else { (row, col) };
        if self.flip & 2 != 0 {
            r = self.height - 1 - r;
        }
        if self.flip & 1 != 0 {
            c = self.width - 1 - c;
        }
        (r, c)
    }
}

/// PPG over a [`Mosaic`] on the CPU, pixel by pixel as the GPU runs it,
/// for tests against LibRaw's own decode.
#[cfg(any(test, feature = "test-support"))]
pub mod reference {
    use super::Mosaic;

    /// The PPG color: the second green read as green.
    fn ppg(m: &Mosaic, y: i64, x: i64) -> usize {
        match m.color(y as u32, x as u32) {
            3 => 1,
            c => c,
        }
    }

    fn value(m: &Mosaic, y: i64, x: i64) -> i32 {
        i32::from(m.scaled(y as u32, x as u32))
    }

    /// Native value of channel `c` at a pixel: its own, or 0.
    fn native(m: &Mosaic, y: i64, x: i64, c: usize) -> i32 {
        if ppg(m, y, x) == c { value(m, y, x) } else { 0 }
    }

    /// LibRaw's border_interpolate(3): the 3×3 mean of channel `c`'s natives.
    fn border(m: &Mosaic, y: i64, x: i64, c: usize) -> i32 {
        let (h, w) = (i64::from(m.height), i64::from(m.width));
        let (mut sum, mut n) = (0u32, 0u32);
        for yy in y - 1..=y + 1 {
            for xx in x - 1..=x + 1 {
                if (0..h).contains(&yy) && (0..w).contains(&xx) && ppg(m, yy, xx) == c {
                    sum += value(m, yy, xx) as u32;
                    n += 1;
                }
            }
        }
        sum.checked_div(n).map_or(0, |v| v as i32)
    }

    /// Green at a pixel after PPG's first pass.
    fn green(m: &Mosaic, y: i64, x: i64) -> i32 {
        let (h, w) = (i64::from(m.height), i64::from(m.width));
        let c = ppg(m, y, x);
        if c == 1 {
            return value(m, y, x);
        }
        if !(3..h - 3).contains(&y) || !(3..w - 3).contains(&x) {
            return border(m, y, x, 1);
        }
        let at = |dy: i64, dx: i64, ch: usize| native(m, y + dy, x + dx, ch);
        let mut guess = [0i32; 2];
        let mut diff = [0i32; 2];
        for (i, (dy, dx)) in [(0, 1), (1, 0)].into_iter().enumerate() {
            guess[i] = (at(-dy, -dx, 1) + at(0, 0, c) + at(dy, dx, 1)) * 2
                - at(-2 * dy, -2 * dx, c)
                - at(2 * dy, 2 * dx, c);
            diff[i] = ((at(-2 * dy, -2 * dx, c) - at(0, 0, c)).abs()
                + (at(2 * dy, 2 * dx, c) - at(0, 0, c)).abs()
                + (at(-dy, -dx, 1) - at(dy, dx, 1)).abs())
                * 3
                + ((at(3 * dy, 3 * dx, 1) - at(dy, dx, 1)).abs()
                    + (at(-3 * dy, -3 * dx, 1) - at(-dy, -dx, 1)).abs())
                    * 2;
        }
        let i = usize::from(diff[0] > diff[1]);
        let (dy, dx) = [(0, 1), (1, 0)][i];
        let (a, b) = (at(dy, dx, 1), at(-dy, -dx, 1));
        let (lo, hi) = if a < b { (a, b) } else { (b, a) };
        (guess[i] >> 2).clamp(lo, hi)
    }

    /// Channel `c` at a pixel after all of PPG.
    fn channel(m: &Mosaic, y: i64, x: i64, c: usize) -> i32 {
        let (h, w) = (i64::from(m.height), i64::from(m.width));
        let f = ppg(m, y, x);
        if c == 1 {
            return green(m, y, x);
        }
        if f == c {
            return value(m, y, x);
        }
        if !(1..h - 1).contains(&y) || !(1..w - 1).contains(&x) {
            return border(m, y, x, c);
        }
        if f == 1 {
            // Second pass: across to the neighbors holding `c`.
            let (dy, dx) = if ppg(m, y, x + 1) == c { (0, 1) } else { (1, 0) };
            let v =
                native(m, y - dy, x - dx, c) + native(m, y + dy, x + dx, c) + 2 * green(m, y, x)
                    - green(m, y - dy, x - dx)
                    - green(m, y + dy, x + dx);
            return (v >> 1).clamp(0, 65535);
        }
        // Third pass: the diagonals, the other chroma.
        let g = green(m, y, x);
        let mut guess = [0i32; 2];
        let mut diff = [0i32; 2];
        for (i, (dy, dx)) in [(1, 1), (1, -1)].into_iter().enumerate() {
            let (a, b) = (native(m, y - dy, x - dx, c), native(m, y + dy, x + dx, c));
            let (ga, gb) = (green(m, y - dy, x - dx), green(m, y + dy, x + dx));
            diff[i] = (a - b).abs() + (ga - g).abs() + (gb - g).abs();
            guess[i] = a + b + 2 * g - ga - gb;
        }
        let v = if diff[0] != diff[1] {
            guess[usize::from(diff[0] > diff[1])] >> 1
        } else {
            (guess[0] + guess[1]) >> 2
        };
        v.clamp(0, 65535)
    }

    /// The upright interleaved RGB [`crate::read`] gives for `m`.
    pub fn demosaic(m: &Mosaic) -> Vec<u16> {
        let (w, h) = m.upright();
        let mut out = vec![0u16; w as usize * h as usize * 3];
        for row in 0..h {
            for col in 0..w {
                let (y, x) = m.source(row, col);
                let i = (row as usize * w as usize + col as usize) * 3;
                for c in 0..3 {
                    out[i + c] = channel(m, i64::from(y), i64::from(x), c) as u16;
                }
            }
        }
        out
    }
}

//! The local tone: the sliders that read neighbors, each a gain in stops
//! read from planes of the picture's log brightness. Highlights and
//! Shadows read a base, an edge-aware filter of it; Clarity its own guided
//! filter; Texture and Sharpening a blur each. The laws are lightcraft's
//! (MIT OR Apache-2.0): lightcraft 5bdb4e7a6
//! `crates/pipeline/src/finish.rs` (`local_tone_delta`, `tone_slider`,
//! `texture_slider`) and, for Sharpening's detail term, craft-libs
//! b2d2a1e94 `crates/develop/src/finish.rs` (`sharpen_term`,
//! `sharpen_limit`). The planes follow craft-libs b2d2a1e94
//! `crates/develop/src/local.rs` (`tone_base`, `detail_free`, `median_hv`,
//! `guided_fast`), made on the GPU (`dng_render/values.rs`).
//!
//! Here are the laws' numbers and the small whole-frame planes' CPU steps:
//! the guided filters' coefficients, and the median the GPU's is tested
//! against.

use rayon::prelude::*;

/// The base's reach, as a fraction of the long edge (at least 1 px).
pub const BASE_SIGMA: f32 = 0.015;
/// The radius of the median the base is taken of, as a fraction of the
/// long edge.
pub const BASE_DETAIL: f64 = 0.0015;
/// The largest median radius, in pixels.
pub const BASE_DETAIL_MAX: usize = 24;
/// The guided filter's epsilon, in stops squared.
pub const BASE_EPS: f32 = 0.35;
/// The coarse median's downscale.
pub const BASE_COARSE_STEP: usize = 3;
/// How much a full Shadows eases off: it acts at `1 / (1 + SHADOWS_EASE)`.
pub const SHADOWS_EASE: f64 = 1.33;
/// Clarity's reach, as a fraction of the long edge (at least 1 px), and
/// its guided filter's epsilon, in stops squared.
pub const CLARITY_SIGMA: f32 = 0.012;
pub const CLARITY_EPS: f32 = 0.8;
/// Clarity's law: its gain in stops per stop of detail, the detail's
/// limit, and the width (stops from middle gray) of the midtones where it
/// acts fully; outside them it keeps `CLARITY_FLOOR` of its strength.
pub const CLARITY_STRENGTH: f32 = 0.85;
pub const CLARITY_LIMIT: f32 = 2.5;
pub const CLARITY_MIDTONES: f32 = 3.2;
pub const CLARITY_FLOOR: f32 = 0.35;
/// Texture's reach, as a fraction of the long edge, and its least, in
/// pixels.
pub const TEXTURE_SIGMA: f32 = 0.0018;
pub const TEXTURE_SIGMA_MIN: f32 = 0.6;
/// How much of its strength a negative Texture keeps.
pub const NEGATIVE_TEXTURE: f64 = 0.67;
/// Texture's law: its gain in stops per stop of detail, the detail's
/// limit, and how far it is tamed between the edges (stops of detail).
pub const TEXTURE_STRENGTH: f32 = 1.1;
pub const TEXTURE_LIMIT: f32 = 1.0;
pub const TEXTURE_TAME: f32 = 0.6;
pub const TEXTURE_TAME_EDGES: [f32; 2] = [0.4, 1.6];
/// Sharpening's blur: the smallest and largest reach, in pixels.
pub const SHARPEN_SIGMA_MIN: f32 = 0.5;
pub const SHARPEN_SIGMA_MAX: f32 = 64.0;
/// Sharpening's law: its gain in stops per stop of detail at full
/// strength, and where Masking's edge weight rises (stops of detail, per
/// unit of Masking over 100, and its width).
pub const SHARPEN_GAIN: f32 = 7.0;
pub const SHARPEN_MASK_SCALE: f32 = 0.1;
pub const SHARPEN_MASK_WIDTH: f32 = 0.06;
/// The law's numbers: each slider's gain in stops at full weight, and
/// where Shadows' and Highlights' weights rise over the base (stops from
/// middle gray). The shaders take them from here.
pub const STRENGTH: f32 = 1.7;
pub const SHADOW_EDGES: [f32; 2] = [-4.8, 0.3];
pub const HIGHLIGHT_EDGES: [f32; 2] = [-1.0, 2.8];

/// Shadows (-100 to 100) as the strength the law takes: eased as the amount
/// grows, `a / (1 + 1.33·|a|)` for `a` the slider over 100.
pub fn shadows_strength(value: f64) -> f32 {
    let a = (value / 100.0).clamp(-1.0, 1.0);
    if !a.is_finite() {
        return 0.0;
    }
    (a / (1.0 + SHADOWS_EASE * a.abs())) as f32
}

/// Highlights (-100 to 100) as the strength the law takes: linear.
pub fn highlights_strength(value: f64) -> f32 {
    (value / 100.0) as f32
}

/// The base's reach and median radius on a picture whose long edge is
/// `long` pixels.
pub fn base_sizes(long: usize) -> (f32, usize) {
    let sigma = (BASE_SIGMA * long as f32).max(1.0);
    let detail = ((BASE_DETAIL * long as f64).round().max(0.0) as usize).min(BASE_DETAIL_MAX);
    (sigma, detail)
}

/// Clarity's reach on a picture whose long edge is `long` pixels.
pub fn clarity_sigma(long: usize) -> f32 {
    (CLARITY_SIGMA * long as f32).max(1.0)
}

/// Clarity (-100 to 100) as the strength the law takes: linear.
pub fn clarity_strength(value: f64) -> f32 {
    (value / 100.0) as f32
}

/// Texture's reach on a picture whose long edge is `long` pixels.
pub fn texture_sigma(long: usize) -> f32 {
    (TEXTURE_SIGMA * long as f32).max(TEXTURE_SIGMA_MIN)
}

/// Texture (-100 to 100) as the strength the law takes: linear, a negative
/// amount at [`NEGATIVE_TEXTURE`] of it.
pub fn texture_strength(value: f64) -> f32 {
    let t = value / 100.0;
    if t < 0.0 { (t * NEGATIVE_TEXTURE) as f32 } else { t as f32 }
}

/// Sharpening's numbers for the law: its strength (Amount over 150, times
/// the response's gain), the detail term's limit in stops and Masking over
/// 100; and its blur's reach. `None` when it changes nothing.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Sharpen {
    pub strength: f32,
    pub limit: f32,
    pub masking: f32,
    pub sigma: f32,
}

impl Sharpen {
    /// Amount (0 to 150), Radius (0.5 to 3, in the picture's pixels),
    /// Detail and Masking (0 to 100), drawn at full size: one drawn pixel
    /// per pixel of the picture.
    pub fn new(amount: f64, radius: f64, detail: f64, masking: f64) -> Option<Self> {
        let raw = sharpen_sigma_raw(radius, 1.0, 1.0);
        let gain = sharpen_gain(raw);
        (amount != 0.0 && gain > 0.0).then(|| Self {
            strength: (amount / 150.0) as f32 * gain,
            limit: sharpen_limit(detail),
            masking: (masking / 100.0) as f32,
            sigma: sharpen_sigma(raw),
        })
    }
}

/// The blur's reach before it is clamped: Radius in the picture's pixels,
/// times the drawn pixels per pixel of the picture.
fn sharpen_sigma_raw(radius: f64, px_per_long: f64, native_long: f64) -> f32 {
    let radius = if radius.is_finite() { radius.clamp(0.1, 10.0) } else { 1.0 };
    (radius * px_per_long / native_long.max(1.0)) as f32
}

fn sharpen_sigma(raw: f32) -> f32 {
    raw.clamp(SHARPEN_SIGMA_MIN, SHARPEN_SIGMA_MAX)
}

/// Below one pixel, the gain that matches the continuous Gaussian's
/// response at Nyquist through the taps the blur can make, blended out
/// between half a pixel and one.
fn sharpen_gain(raw: f32) -> f32 {
    if !raw.is_finite() || raw <= 0.0 {
        return 0.0;
    }
    if raw >= 1.0 {
        return 1.0;
    }
    let taps = gauss_taps(sharpen_sigma(raw));
    let radius = taps.len() / 2;
    let response = taps
        .iter()
        .enumerate()
        .map(|(i, &t)| if (i + radius).is_multiple_of(2) { t } else { -t })
        .sum::<f32>();
    let desired = -(-0.5 * std::f32::consts::PI.powi(2) * raw * raw).exp_m1();
    let ratio = desired / (1.0 - response).max(1e-6);
    let blend = ((1.0 - raw) / 0.5).clamp(0.0, 1.0);
    1.0 + (ratio - 1.0) * blend
}

/// The detail term's soft limit, in stops, for Detail 0 to 100: 0.03
/// stops, which flattens large edges so halos stay small, up to 1.5.
fn sharpen_limit(detail: f64) -> f32 {
    let d = (detail / 100.0).clamp(0.0, 1.0) as f32;
    0.03 * 50f32.powf(d)
}

/// Normalized Gaussian taps for `sigma`, out to `ceil(3·sigma)`.
pub fn gauss_taps(sigma: f32) -> Vec<f32> {
    let sigma = if sigma.is_nan() { 0.05 } else { sigma.clamp(0.05, SHARPEN_SIGMA_MAX) };
    let r = (3.0 * sigma).ceil() as i32;
    let k = -0.5 / (sigma * sigma);
    let mut t: Vec<f32> = (-r..=r).map(|i| ((i * i) as f32 * k).exp()).collect();
    let sum: f32 = t.iter().sum();
    t.iter_mut().for_each(|v| *v /= sum);
    t
}

/// Texture's blur on a picture whose long edge is `long` pixels: the
/// pixels a cell covers, and Gaussian taps over cells. The cells' means,
/// blurred with the taps and enlarged, are blurred by [`texture_sigma`].
pub fn texture_blur(long: usize) -> (usize, Vec<f32>) {
    let sigma = texture_sigma(long);
    let step = power_of_two((sigma / 2.5).floor().clamp(1.0, 8.0));
    if step == 1 {
        return (1, gauss_taps(sigma));
    }
    // A cell's mean and the enlargement between cell centers blur too.
    let s = step as f32;
    let left = sigma * sigma - (s * s - 1.0) / 12.0 - s * s / 6.0;
    (step, gauss_taps(left.max(0.25).sqrt() / s))
}

/// The pixels a cell of a guided filter's coefficients covers at reach
/// `sigma`: a power of two up to 16 (1: none).
pub fn guided_step(sigma: f32) -> usize {
    power_of_two((sigma / 3.0).floor().clamp(1.0, 16.0))
}

/// The largest power of two up to `v`, which is at least 1.
fn power_of_two(v: f32) -> usize {
    1 << (v as usize).max(1).ilog2()
}

/// Which planes a draw's local tone reads: Highlights and Shadows' base,
/// Clarity's guided filter, Texture's blur, Sharpening's blur at its reach.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Needs {
    pub base: bool,
    pub clarity: bool,
    pub texture: bool,
    pub sharpen: Option<f32>,
}

/// A plane of f32 values, row by row.
#[derive(Clone, Debug, PartialEq)]
pub struct Plane {
    pub width: usize,
    pub height: usize,
    pub data: Vec<f32>,
}

impl Plane {
    pub fn new(width: usize, height: usize) -> Self {
        Self { width, height, data: vec![0.0; width * height] }
    }

    fn row(&self, y: usize) -> &[f32] {
        &self.data[y * self.width..(y + 1) * self.width]
    }
}

/// `v`'s bits as an `i32` that orders as [`f32::total_cmp`] does.
#[cfg(test)]
fn total_key(v: f32) -> i32 {
    let b = v.to_bits() as i32;
    b ^ (((b >> 31) as u32) >> 1) as i32
}

#[cfg(test)]
fn total_key_inv(k: i32) -> f32 {
    f32::from_bits((k ^ (((k >> 31) as u32) >> 1) as i32) as u32)
}

/// `out[j]` the median of `src[j..=j + 2r]`: a sorted window that drops the
/// leaving value and inserts the entering one.
#[cfg(test)]
fn running_median(src: &[f32], r: usize, out: &mut [f32]) {
    let n = 2 * r + 1;
    debug_assert_eq!(src.len(), out.len() + 2 * r);
    let mut win: Vec<i32> = src[..n].iter().map(|&v| total_key(v)).collect();
    win.sort_unstable();
    for (j, o) in out.iter_mut().enumerate() {
        *o = total_key_inv(win[r]);
        let Some(&entering) = src.get(j + n) else { break };
        let (old, new) = (total_key(src[j]), total_key(entering));
        if old != new {
            let (mut i, mut k) = (0u32, 0u32);
            for &v in &win {
                i += u32::from(v < old);
                k += u32::from(v < new);
            }
            let (i, k) = (i as usize, k as usize);
            if k > i {
                win.copy_within(i + 1..k, i);
                win[k - 1] = new;
            } else {
                win.copy_within(k..i, k + 1);
                win[k] = new;
            }
        }
    }
}

/// The separable median of `p` (`2r + 1` along each row, then each
/// column, edges clamped): what the GPU's median is tested against.
#[cfg(test)]
pub fn median(p: &Plane, r: usize) -> Plane {
    let (w, h) = (p.width, p.height);
    if r == 0 || w == 0 || h == 0 {
        return p.clone();
    }
    let mut across = Plane::new(w, h);
    across.data.par_chunks_mut(w).enumerate().for_each(|(y, out)| {
        let row = p.row(y);
        let src: Vec<f32> = (0..w + 2 * r).map(|i| row[i.saturating_sub(r).min(w - 1)]).collect();
        running_median(&src, r, out);
    });
    let columns: Vec<Vec<f32>> = (0..w)
        .into_par_iter()
        .map(|x| {
            let at = |i: usize| across.data[i.saturating_sub(r).min(h - 1) * w + x];
            let src: Vec<f32> = (0..h + 2 * r).map(at).collect();
            let mut out = vec![0.0; h];
            running_median(&src, r, &mut out);
            out
        })
        .collect();
    let mut out = Plane::new(w, h);
    out.data.par_chunks_mut(w).enumerate().for_each(|(y, row)| {
        for (o, column) in row.iter_mut().zip(&columns) {
            *o = column[y];
        }
    });
    out
}

/// Box radii approximating a Gaussian of `sigma` in three passes.
fn box_radii(sigma: f32) -> [usize; 3] {
    const MAX_SIGMA: f32 = 65_536.0;
    let sigma = if sigma.is_nan() { 0.0 } else { sigma.clamp(0.0, MAX_SIGMA) };
    let n = 3.0f32;
    let w_ideal = (12.0 * sigma * sigma / n + 1.0).sqrt();
    let mut wl = w_ideal.floor() as i32;
    if wl % 2 == 0 {
        wl -= 1;
    }
    let wu = wl + 2;
    let m_ideal = (12.0 * sigma * sigma
        - n * (i64::from(wl) * i64::from(wl)) as f32
        - 4.0 * n * wl as f32
        - 3.0 * n)
        / (-4.0 * wl as f32 - 4.0);
    let m = m_ideal.round() as i32;
    std::array::from_fn(|i| (((if (i as i32) < m { wl } else { wu }) - 1) / 2).max(0) as usize)
}

/// One box pass along `row`, edges clamped.
fn box_row(row: &mut [f32], tmp: &mut Vec<f32>, r: usize) {
    let w = row.len();
    if r == 0 || w == 0 {
        return;
    }
    tmp.clear();
    tmp.extend_from_slice(row);
    let s = &tmp[..];
    let last = w - 1;
    let inv = 1.0 / (2 * r + 1) as f32;
    let mut acc = 0.0f32;
    acc += s[0] * r as f32;
    for v in &s[..=r.min(last)] {
        acc += *v;
    }
    if r > last {
        acc += s[last] * (r - last) as f32;
    }
    for x in 0..w {
        row[x] = 0.0 + acc * inv;
        acc = acc + s[(x + r + 1).min(last)] - s[x.saturating_sub(r)];
    }
}

/// Rows per band of the vertical box pass, each band starting its running
/// sums afresh.
const BOX_BAND: usize = 32;

/// One box pass down the columns of `src` into `dst`, edges clamped.
fn box_v(src: &Plane, dst: &mut Plane, r: usize) {
    let (w, h) = (src.width, src.height);
    let inv = 1.0 / (2 * r + 1) as f32;
    let last = h - 1;
    dst.data.par_chunks_mut(w * BOX_BAND).enumerate().for_each(|(band, out)| {
        let y0 = band * BOX_BAND;
        let mut acc = vec![0.0f32; w];
        for i in 0..=2 * r {
            let yy = (y0 + i).saturating_sub(r).min(last);
            for (a, v) in acc.iter_mut().zip(src.row(yy)) {
                *a += *v * 1.0;
            }
        }
        for (k, o) in out.chunks_mut(w).enumerate() {
            let y = y0 + k;
            for (d, a) in o.iter_mut().zip(&acc) {
                *d = 0.0 + *a * inv;
            }
            let (add, sub) = (src.row((y + r + 1).min(last)), src.row(y.saturating_sub(r)));
            for ((a, p), m) in acc.iter_mut().zip(add).zip(sub) {
                *a = *a + *p * 1.0 + *m * -1.0;
            }
        }
    });
}

/// A Gaussian-like blur of `sigma` px by three box passes, rows then
/// columns.
fn gaussian(p: &Plane, sigma: f32) -> Plane {
    if sigma.is_nan() || sigma <= 0.3 || p.width == 0 || p.height == 0 {
        return p.clone();
    }
    let cap = (p.width.max(p.height) as f32 * 2.0).max(1.0);
    let radii = box_radii(sigma.min(cap));
    let mut a = p.clone();
    a.data.par_chunks_mut(p.width).for_each(|row| {
        let mut tmp = Vec::with_capacity(row.len());
        for r in radii {
            box_row(row, &mut tmp, r);
        }
    });
    let mut b = Plane::new(p.width, p.height);
    for r in radii {
        if r == 0 {
            continue;
        }
        box_v(&a, &mut b, r);
        std::mem::swap(&mut a, &mut b);
    }
    a
}

fn map(p: &Plane, f: impl Fn(f32) -> f32) -> Plane {
    Plane { width: p.width, height: p.height, data: p.data.iter().map(|&v| f(v)).collect() }
}

fn zip_map(a: &Plane, b: &Plane, f: impl Fn(f32, f32) -> f32) -> Plane {
    let data = a.data.iter().zip(&b.data).map(|(&a, &b)| f(a, b)).collect();
    Plane { width: a.width, height: a.height, data }
}

/// The guided filter's blurred coefficients (mean a, mean b) of `p` at
/// reach `sigma` and `eps`, as craft-libs' `guided_fast` makes them of its
/// reduced plane.
pub fn guided_coeffs(p: &Plane, sigma: f32, eps: f32) -> (Plane, Plane) {
    let mean = gaussian(p, sigma);
    let corr = gaussian(&map(p, |v| v * v), sigma);
    let a = zip_map(&corr, &mean, |c, m| {
        let var = (c - m * m).max(0.0);
        var / (var + eps)
    });
    let b = zip_map(&mean, &a, |m, a| m - a * m);
    (gaussian(&a, sigma), gaussian(&b, sigma))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_running_median_is_the_windows_median() {
        let src: Vec<f32> = (0..50).map(|i| ((i * 37) % 23) as f32 - 7.5).collect();
        let r = 4;
        let mut out = vec![0.0; src.len() - 2 * r];
        running_median(&src, r, &mut out);
        for (j, o) in out.iter().enumerate() {
            let mut w = src[j..=j + 2 * r].to_vec();
            w.sort_by(f32::total_cmp);
            assert_eq!(*o, w[r]);
        }
    }

    #[test]
    fn a_median_of_a_flat_plane_is_the_plane() {
        let mut p = Plane::new(40, 30);
        p.data.fill(1.5);
        assert_eq!(median(&p, 4), p);
        // One outlier goes.
        p.data[15 * 40 + 20] = 9.0;
        assert!(median(&p, 4).data.iter().all(|&v| v == 1.5));
    }

    #[test]
    fn cells_are_powers_of_two() {
        assert_eq!(guided_step(2.0), 1);
        assert_eq!(guided_step(21.0), 4);
        assert_eq!(guided_step(118.0), 16);
        // 7853 px: a reach of 14 px in cells of 4.
        let (step, taps) = texture_blur(7853);
        assert_eq!(step, 4);
        assert_eq!(taps.len(), 2 * 11 + 1);
        assert_eq!(texture_blur(1000).0, 1);
    }

    #[test]
    fn shadows_ease_off() {
        assert_eq!(shadows_strength(0.0), 0.0);
        assert!((shadows_strength(100.0) - 1.0 / 2.33).abs() < 1e-6);
        assert!((shadows_strength(-100.0) + 1.0 / 2.33).abs() < 1e-6);
        assert_eq!(shadows_strength(f64::NAN), 0.0);
        assert_eq!(highlights_strength(-50.0), -0.5);
    }
}

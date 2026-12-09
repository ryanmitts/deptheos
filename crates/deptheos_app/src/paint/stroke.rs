//! One stroke: dabs composited onto the canvas from the stroke's start
//! state through a wash-style coverage mask, so overlapping dabs never
//! build up past the opacity and every pixel is rounded once.

use std::collections::BTreeSet;
use std::sync::Arc;

use rayon::prelude::*;

use super::brush::{Brush, Dab, tolerance};
use super::canvas::Canvas;
use super::tile::{ORIGINAL, TILE, TILE_PIXELS, TileData, TileId};
use crate::engine::present::PixelRect;

/// Dabs covering more pixels than this split across threads.
const PARALLEL_PIXELS: u32 = 1 << 16;

/// Match Tone's low-frequency blur sigma bounds, in image pixels.
const MATCH_TONE_SIGMA_MIN: f32 = 8.0;
const MATCH_TONE_SIGMA_MAX: f32 = 48.0;
/// Number of separable box passes approximating the Match Tone Gaussian.
const MATCH_TONE_BOX_PASSES: usize = 3;

/// Per-pass box radius for a 3-pass separable box blur matching `brush.radius`.
fn match_tone_box_radius(brush_radius: f32) -> u32 {
    let sigma = (brush_radius * 0.5).clamp(MATCH_TONE_SIGMA_MIN, MATCH_TONE_SIGMA_MAX);
    // 3 symmetric box passes of radius r have variance r*(r+1) ≈ (r + 0.5)^2.
    (sigma - 0.5).round().max(1.0) as u32
}

#[inline]
fn linear_to_srgb(c: f32) -> f32 {
    if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 }
}

#[inline]
fn srgb_to_linear(c: f32) -> f32 {
    if c <= 0.04045 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) }
}

#[inline]
fn u16_to_work(v: u16, is_linear: bool) -> f32 {
    let x = f32::from(v) / 65535.0;
    if is_linear { linear_to_srgb(x) } else { x }
}

#[inline]
fn work_to_u16(x: f32, is_linear: bool) -> u16 {
    let x = x.clamp(0.0, 1.0);
    let v = if is_linear { srgb_to_linear(x) } else { x };
    (v * 65535.0 + 0.5) as u16
}

/// 1-D sliding-window box blur of radius `r` with edge replication, on
/// interleaved 3-channel data of length `len` pixels (`3 * len` floats).
fn box_blur_1d_rgb(src: &[f32], dst: &mut [f32], len: usize, r: usize) {
    debug_assert!(len > 0);
    let inv = 1.0 / (2 * r + 1) as f32;
    let mut sum = [0.0f32; 3];
    // Window centered at 0: indices [-r..=r] clamped to [0..len - 1].
    for d in -(r as isize)..=(r as isize) {
        let idx = d.clamp(0, len as isize - 1) as usize * 3;
        sum[0] += src[idx];
        sum[1] += src[idx + 1];
        sum[2] += src[idx + 2];
    }
    for x in 0..len {
        let out = x * 3;
        dst[out] = sum[0] * inv;
        dst[out + 1] = sum[1] * inv;
        dst[out + 2] = sum[2] * inv;
        let rem = x.saturating_sub(r) * 3;
        let add = (x + r + 1).min(len - 1) * 3;
        sum[0] += src[add] - src[rem];
        sum[1] += src[add + 1] - src[rem + 1];
        sum[2] += src[add + 2] - src[rem + 2];
    }
}

/// Where a stroke takes its pixels from.
#[derive(Clone)]
pub enum StrokeSource {
    /// The original result: the eraser.
    Original,
    /// Interleaved RGB in the canvas's space; `id` is its source table
    /// index.
    Image { id: u8, pixels: Arc<Vec<u16>> },
}

/// Coverage scratch buffers, reused from stroke to stroke.
#[derive(Default)]
pub struct CoveragePool(Vec<Box<[f32]>>);

impl CoveragePool {
    fn take(&mut self) -> Box<[f32]> {
        match self.0.pop() {
            Some(mut c) => {
                c.fill(0.0);
                c
            }
            None => vec![0.0; TILE_PIXELS].into_boxed_slice(),
        }
    }
}

/// A touched tile's state for the stroke.
struct Touched {
    /// The tile as found (`None`: the original): every dab's base, and the
    /// undo snapshot.
    before: Option<Arc<TileData>>,
    /// The stroke's coverage so far.
    c: Box<[f32]>,
    /// Precomputed low-frequency `blur(dst - src)` in perceptual work space
    /// for this tile (`3 * TILE_PIXELS`) when `brush.match_tone` is enabled.
    tone_delta: Option<Box<[f32]>>,
}

/// A stroke in progress.
pub struct Stroke {
    brush: Brush,
    source: StrokeSource,
    /// Coverage each dab adds below flow 1 ([`Brush::flow_per_dab`]).
    phi: f32,
    /// Grid columns, to index `touched`.
    cols: u32,
    /// Per canvas tile, in grid order.
    touched: Vec<Option<Touched>>,
    /// The touched tiles, in the order they were first touched.
    order: Vec<TileId>,
    /// Tiles changed since the last [`Self::take_dirty`].
    dirty: BTreeSet<TileId>,
    pool: CoveragePool,
}

/// What a finished stroke changed.
pub struct FinishedStroke {
    /// Each changed tile as it was: the undo entry.
    pub before: Vec<(TileId, Option<Arc<TileData>>)>,
    /// The scratch buffers, for the next stroke.
    pub pool: CoveragePool,
}

impl Stroke {
    pub fn new(canvas: &Canvas, brush: Brush, source: StrokeSource, pool: CoveragePool) -> Self {
        let [cols, rows] = canvas.grid();
        let mut touched = Vec::new();
        touched.resize_with((cols * rows) as usize, || None);
        let phi = brush.flow_per_dab();
        Self { brush, source, phi, cols, touched, order: Vec::new(), dirty: BTreeSet::new(), pool }
    }

    /// The tiles changed since the last call.
    pub(crate) fn take_dirty(&mut self) -> BTreeSet<TileId> {
        std::mem::take(&mut self.dirty)
    }

    /// Stamp one dab.
    pub fn dab(&mut self, canvas: &mut Canvas, dab: Dab) {
        let r = self.brush.radius;
        let clamp = |v: f32, max: u32| (v.max(0.0) as u32).min(max);
        let (x0, x1) =
            (clamp((dab.x - r).floor(), canvas.width()), clamp((dab.x + r).ceil(), canvas.width()));
        let (y0, y1) = (
            clamp((dab.y - r).floor(), canvas.height()),
            clamp((dab.y + r).ceil(), canvas.height()),
        );
        if x0 == x1 || y0 == y1 {
            return;
        }
        let rect = PixelRect { x: x0, y: y0, width: x1 - x0, height: y1 - y0 };
        let mut newly_touched = Vec::new();
        for id in canvas.tiles_in(rect) {
            if self.touch(canvas, id) {
                newly_touched.push(id);
            }
            self.dirty.insert(id);
        }
        if self.brush.match_tone
            && !newly_touched.is_empty()
            && let StrokeSource::Image { pixels, .. } = &self.source
        {
            let r = match_tone_box_radius(self.brush.radius);
            let is_linear = canvas.stack().is_linear();
            let compute =
                |id: TileId| (id, self.compute_tile_tone_delta(canvas, pixels, id, r, is_linear));
            let deltas: Vec<(TileId, Box<[f32]>)> = if newly_touched.len() > 1 {
                newly_touched.into_par_iter().map(compute).collect()
            } else {
                newly_touched.into_iter().map(compute).collect()
            };
            for (id, delta) in deltas {
                let i = (id.y * self.cols + id.x) as usize;
                self.touched[i].as_mut().expect("touched above").tone_delta = Some(delta);
            }
        }

        let stack = canvas.stack().clone();
        let is_linear = stack.is_linear();
        let (width, cols) = (stack.width as usize, canvas.grid()[0] as usize);
        let (tile_cols, tile_rows) = Canvas::tile_span(rect);
        let (tx0, tx1) = (*tile_cols.start(), *tile_cols.end());
        let touched = self.touched.chunks_mut(cols).skip(*tile_rows.start() as usize);
        let mut jobs = Vec::new();
        for ((ty, tiles), touched) in canvas.rows_mut(tile_rows, tile_cols).zip(touched) {
            let touched = &mut touched[tx0 as usize..=tx1 as usize];
            for (tx, (tile, t)) in (tx0..).zip(tiles.iter_mut().zip(touched)) {
                let tile = Arc::make_mut(tile.as_mut().expect("a touched tile is painted"));
                jobs.push((TileId { x: tx, y: ty }, tile, t.as_mut().expect("touched above")));
            }
        }
        let paint = Paint {
            brush: &self.brush,
            phi: self.phi,
            is_linear,
            base: &stack.pixels,
            width,
            source: match &self.source {
                StrokeSource::Original => None,
                StrokeSource::Image { id, pixels } => Some((*id, pixels.as_slice())),
            },
            dab,
            rect,
        };
        if rect.width * rect.height > PARALLEL_PIXELS {
            jobs.into_par_iter().for_each(|(id, tile, t)| paint.tile(id, tile, t));
        } else {
            jobs.into_iter().for_each(|(id, tile, t)| paint.tile(id, tile, t));
        }
    }

    /// End the stroke. Tiles equal to the original go back to `None`;
    /// unchanged tiles get their old `Arc` back and stay out of the undo
    /// entry.
    pub fn finish(mut self, canvas: &mut Canvas) -> FinishedStroke {
        let cols = canvas.grid()[0];
        let mut before = Vec::with_capacity(self.order.len());
        for id in self.order {
            let t = self.touched[(id.y * cols + id.x) as usize].take().expect("touched");
            self.pool.0.push(t.c);
            let tile = canvas.tile(id).expect("a touched tile is painted");
            if let Some(old) = t.before.as_ref().filter(|old| ***old == **tile) {
                // The same `Arc`, so the store sees it as already saved.
                canvas.replace(id, Some(old.clone()));
                continue;
            }
            if canvas.is_original(id, tile) {
                canvas.replace(id, None);
                // Original before and after: nothing to undo.
                if t.before.is_none() {
                    continue;
                }
            }
            before.push((id, t.before));
        }
        FinishedStroke { before, pool: self.pool }
    }

    /// The undo entry of a stroke cut short by a panic, tiles left as they
    /// are.
    pub(crate) fn abandon(mut self) -> FinishedStroke {
        let cols = self.cols;
        let before = self
            .order
            .iter()
            .filter_map(|id| {
                let t = self.touched.get_mut((id.y * cols + id.x) as usize)?.take()?;
                Some((*id, t.before))
            })
            .collect();
        FinishedStroke { before, pool: CoveragePool::default() }
    }

    /// Snapshot tile `id` and give the canvas its own copy to paint.
    /// Returns `true` when this tile was touched for the first time in the
    /// stroke.
    fn touch(&mut self, canvas: &mut Canvas, id: TileId) -> bool {
        let i = (id.y * canvas.grid()[0] + id.x) as usize;
        if self.touched[i].is_some() {
            return false;
        }
        let before = canvas.tile(id).cloned();
        let tile = match &before {
            Some(tile) => TileData::clone(tile),
            None => canvas.base_tile(id),
        };
        canvas.replace(id, Some(Arc::new(tile)));
        self.touched[i] = Some(Touched { before, c: self.pool.take(), tone_delta: None });
        self.order.push(id);
        true
    }

    /// Stroke-start pixel `(gx, gy)` of `canvas`, ignoring edits made by
    /// earlier dabs of this stroke so adjacent tiles blur an immutable base.
    #[inline]
    fn before_rgb(&self, canvas: &Canvas, gx: u32, gy: u32) -> [u16; 3] {
        let id = TileId { x: gx / TILE, y: gy / TILE };
        let ti = (id.y * self.cols + id.x) as usize;
        let tile = match &self.touched[ti] {
            Some(t) => t.before.as_ref(),
            None => canvas.tile(id),
        };
        match tile {
            Some(t) => {
                let at = 3 * ((gy % TILE) * TILE + (gx % TILE)) as usize;
                [t.rgb[at], t.rgb[at + 1], t.rgb[at + 2]]
            }
            None => {
                let at = 3 * (gy as usize * canvas.width() as usize + gx as usize);
                let base = canvas.base();
                [base[at], base[at + 1], base[at + 2]]
            }
        }
    }

    /// Low-frequency `blur(dst - src)` in work space for tile `id`, padded
    /// by `3 * r` so adjacent tiles agree bit-for-bit at tile boundaries.
    fn compute_tile_tone_delta(
        &self,
        canvas: &Canvas,
        source: &[u16],
        id: TileId,
        r: u32,
        is_linear: bool,
    ) -> Box<[f32]> {
        let (img_w, img_h) = (canvas.width(), canvas.height());
        let (ox, oy) = (id.x * TILE, id.y * TILE);
        let tw = TILE.min(img_w - ox) as usize;
        let th = TILE.min(img_h - oy) as usize;
        let pad = MATCH_TONE_BOX_PASSES * r as usize;
        let pw = tw + 2 * pad;
        let ph = th + 2 * pad;

        // 1. Sample `(dst_work - src_work)` on the padded window and blur
        // horizontally 3 times, keeping only the interior `tw` columns.
        let mut row_a = vec![0.0f32; pw * 3];
        let mut row_b = vec![0.0f32; pw * 3];
        // Column-major layout `[x][y][c]` for cache-friendly vertical blur.
        let mut cols = vec![0.0f32; tw * ph * 3];
        let max_x = img_w as isize - 1;
        let max_y = img_h as isize - 1;
        let width_usize = img_w as usize;

        for py in 0..ph {
            let gy = (oy as isize - pad as isize + py as isize).clamp(0, max_y) as u32;
            let row_base = gy as usize * width_usize;
            for px in 0..pw {
                let gx = (ox as isize - pad as isize + px as isize).clamp(0, max_x) as u32;
                let dst = self.before_rgb(canvas, gx, gy);
                let sat = 3 * (row_base + gx as usize);
                let o = px * 3;
                row_a[o] = u16_to_work(dst[0], is_linear) - u16_to_work(source[sat], is_linear);
                row_a[o + 1] =
                    u16_to_work(dst[1], is_linear) - u16_to_work(source[sat + 1], is_linear);
                row_a[o + 2] =
                    u16_to_work(dst[2], is_linear) - u16_to_work(source[sat + 2], is_linear);
            }
            for _ in 0..MATCH_TONE_BOX_PASSES {
                box_blur_1d_rgb(&row_a, &mut row_b, pw, r as usize);
                std::mem::swap(&mut row_a, &mut row_b);
            }
            for x in 0..tw {
                let src_at = (pad + x) * 3;
                let dst_at = (x * ph + py) * 3;
                cols[dst_at..dst_at + 3].copy_from_slice(&row_a[src_at..src_at + 3]);
            }
        }

        // 2. Blur each interior column vertically 3 times and write into
        // tile layout (`3 * TILE_PIXELS`).
        let mut delta = vec![0.0f32; 3 * TILE_PIXELS].into_boxed_slice();
        let mut col_a = vec![0.0f32; ph * 3];
        let mut col_b = vec![0.0f32; ph * 3];
        for x in 0..tw {
            let start = x * ph * 3;
            col_a.copy_from_slice(&cols[start..start + ph * 3]);
            for _ in 0..MATCH_TONE_BOX_PASSES {
                box_blur_1d_rgb(&col_a, &mut col_b, ph, r as usize);
                std::mem::swap(&mut col_a, &mut col_b);
            }
            for y in 0..th {
                let src_at = (pad + y) * 3;
                let dst_at = 3 * (y * TILE as usize + x);
                delta[dst_at..dst_at + 3].copy_from_slice(&col_a[src_at..src_at + 3]);
            }
        }
        delta
    }
}

/// One dab's inputs, shared by the tiles it paints.
struct Paint<'a> {
    brush: &'a Brush,
    phi: f32,
    is_linear: bool,
    /// The original result, as interleaved RGB.
    base: &'a [u16],
    /// The image width, in pixels.
    width: usize,
    source: Option<(u8, &'a [u16])>,
    dab: Dab,
    /// The pixels the dab can reach, in image pixels.
    rect: PixelRect,
}

impl Paint<'_> {
    /// `gx`, `gy` are image pixels; `i` indexes the pixel in the tile.
    fn tile(&self, id: TileId, tile: &mut TileData, t: &mut Touched) {
        let (ox, oy) = (id.x * TILE, id.y * TILE);
        let (xa, xb) = (self.rect.x.max(ox), self.rect.right().min(ox + TILE));
        let (ya, yb) = (self.rect.y.max(oy), self.rect.bottom().min(oy + TILE));
        let brush = self.brush;
        for gy in ya..yb {
            let dy = gy as f32 + 0.5 - self.dab.y;
            for gx in xa..xb {
                let dx = gx as f32 + 0.5 - self.dab.x;
                let f = brush.falloff(dx.hypot(dy));
                if f == 0.0 {
                    continue;
                }
                let i = ((gy - oy) * TILE + (gx - ox)) as usize;
                let fp = f * self.dab.pressure;
                // At flow 1 a pixel keeps the strongest dab's profile, so
                // the hardness survives overlapping dabs; below it, each
                // dab adds `phi` of what is left.
                let c = &mut t.c[i];
                *c = if brush.flow == 1.0 { c.max(fp) } else { *c + (1.0 - *c) * fp * self.phi };

                let at = 3 * (gy as usize * self.width + gx as usize);
                let original: [u16; 3] = self.base[at..at + 3].try_into().unwrap();
                let (sid, raw_src) = match self.source {
                    Some((sid, pixels)) => (sid, pixels[at..at + 3].try_into().unwrap()),
                    None => (ORIGINAL, original),
                };
                let tol = brush.tolerance.map_or(1.0, |tol| tolerance(tol, raw_src, original));
                let alpha = brush.opacity * *c * tol;
                let src = match &t.tone_delta {
                    Some(delta) => {
                        let d = &delta[3 * i..3 * i + 3];
                        [
                            work_to_u16(
                                u16_to_work(raw_src[0], self.is_linear) + d[0],
                                self.is_linear,
                            ),
                            work_to_u16(
                                u16_to_work(raw_src[1], self.is_linear) + d[1],
                                self.is_linear,
                            ),
                            work_to_u16(
                                u16_to_work(raw_src[2], self.is_linear) + d[2],
                                self.is_linear,
                            ),
                        ]
                    }
                    None => raw_src,
                };

                let (before, cov_before, sid_before) = match &t.before {
                    Some(b) => {
                        (b.rgb[3 * i..3 * i + 3].try_into().unwrap(), b.coverage[i], b.source[i])
                    }
                    None => (original, 0, ORIGINAL),
                };
                for ch in 0..3 {
                    let (b, s) = (f32::from(before[ch]), f32::from(src[ch]));
                    tile.rgb[3 * i + ch] = ((b + (s - b) * alpha).clamp(0.0, 65535.0) + 0.5) as u16;
                }
                let cov_before = f32::from(cov_before) / 255.0;
                let cov = match self.source {
                    Some(_) => 1.0 - (1.0 - cov_before) * (1.0 - alpha),
                    None => cov_before * (1.0 - alpha),
                };
                tile.coverage[i] = (cov * 255.0 + 0.5) as u8;
                // The source switches once the stroke is the larger share.
                tile.source[i] = if alpha >= 0.5 { sid } else { sid_before };
            }
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::CompletedStack;
    use crate::paint::brush::Spacer;

    pub(crate) fn canvas(width: u32, height: u32, value: u16) -> Canvas {
        Canvas::new(stack(width, height, value))
    }

    /// An sRGB stack of `value` plus a little texture.
    pub(crate) fn stack(width: u32, height: u32, value: u16) -> Arc<CompletedStack> {
        let pixels = (0..3 * width * height).map(|i| value.wrapping_add((i % 7) as u16)).collect();
        Arc::new(CompletedStack::srgb(width, height, pixels, Vec::new()))
    }

    fn flat(canvas: &Canvas, value: u16) -> StrokeSource {
        StrokeSource::Image { id: 1, pixels: Arc::new(vec![value; canvas.base().len()]) }
    }

    /// Stroke `path` from a flat `source` value, or erase when it is `None`.
    pub(crate) fn stroke(
        canvas: &mut Canvas,
        brush: Brush,
        source: Option<u16>,
        path: &[[f32; 2]],
    ) -> FinishedStroke {
        let source = source.map_or(StrokeSource::Original, |v| flat(canvas, v));
        let mut stroke = Stroke::new(canvas, brush, source, CoveragePool::default());
        let mut spacer = Spacer::new(&brush);
        let mut dabs = Vec::new();
        for &[x, y] in path {
            spacer.to(Dab { x, y, pressure: 1.0 }, &mut dabs);
        }
        for dab in dabs {
            stroke.dab(canvas, dab);
        }
        stroke.finish(canvas)
    }

    fn red(canvas: &Canvas, x: u32, y: u32) -> u16 {
        canvas.read(PixelRect { x, y, width: 1, height: 1 })[0]
    }

    #[test]
    fn an_empty_canvas_flattens_to_the_base() {
        let canvas = canvas(300, 200, 1000);
        assert_eq!(canvas.flatten(), canvas.base());
        assert_eq!(canvas.painted().count(), 0);
    }

    #[test]
    fn a_rect_reads_like_that_rect_of_the_flattened_canvas() {
        let mut canvas = canvas(300, 200, 1000);
        let brush = Brush { radius: 40.0, ..Brush::default() };
        stroke(&mut canvas, brush, Some(50000), &[[100.0, 100.0], [290.0, 190.0]]);
        let full = canvas.flatten();
        let rect = PixelRect { x: 77, y: 51, width: 223, height: 149 };
        let crop: Vec<u16> = (rect.y..rect.bottom())
            .flat_map(|y| &full[3 * (y * 300 + rect.x) as usize..][..3 * rect.width as usize])
            .copied()
            .collect();
        assert_eq!(canvas.read(rect), crop);
    }

    #[test]
    fn hardness_survives_at_flow_1() {
        // Along a straight stroke, a pixel a distance d from the line gets
        // the profile of the nearest dab, not the build-up of the ~8 dabs
        // that cover it (source-over would take 0.32 to ~0.9 here).
        let mut canvas = canvas(512, 96, 0);
        let brush = Brush { radius: 20.0, hardness: 0.5, ..Brush::default() };
        stroke(&mut canvas, brush, Some(65535), &[[40.0, 48.0], [470.0, 48.0]]);
        let d = 16.5; // row 64's centers
        let half = brush.spacing() / 2.0;
        let (most, least) = (brush.falloff(d), brush.falloff(d.hypot(half)));
        for x in (100..400).step_by(7) {
            let v = f32::from(red(&canvas, x, 64)) / 65535.0;
            assert!(v >= least - 1e-3 && v <= most + 1e-3, "x {x}: {v} not in {least}..{most}");
        }
        assert!(most < 0.35);
    }

    #[test]
    fn opacity_caps_the_stroke() {
        for (flow, hardness) in [(1.0, 1.0), (0.2, 0.5)] {
            let mut canvas = canvas(256, 256, 0);
            let brush = Brush { radius: 30.0, hardness, opacity: 0.5, flow, ..Brush::default() };
            let mut stroke =
                Stroke::new(&canvas, brush, flat(&canvas, 65535), CoveragePool::default());
            for _ in 0..200 {
                stroke.dab(&mut canvas, Dab { x: 128.0, y: 128.0, pressure: 1.0 });
            }
            stroke.finish(&mut canvas);
            let half = |b: u16| ((f32::from(b) + (65535.0 - f32::from(b)) * 0.5) + 0.5) as u16;
            let pixels = canvas.flatten();
            assert!(
                pixels.iter().zip(canvas.base()).all(|(&v, &b)| v <= half(b)),
                "flow {flow} went past the opacity"
            );
            let center = half(canvas.base()[3 * (128 * 256 + 128)]);
            assert!(red(&canvas, 128, 128) >= center - 100, "flow {flow} never reached it");
        }
    }

    #[test]
    fn tolerance_is_tested_against_the_original() {
        let mut canvas = canvas(256, 256, 30000);
        let hard = Brush { radius: 50.0, hardness: 1.0, ..Brush::default() };
        let path = [[128.0, 128.0]];
        stroke(&mut canvas, hard, Some(50000), &path);
        assert_eq!(red(&canvas, 128, 128), 50000);
        let tolerant = Brush { tolerance: Some(0.1), ..hard };
        // Near the painted pixels but far from the original: not painted.
        stroke(&mut canvas, tolerant, Some(49000), &path);
        assert_eq!(red(&canvas, 128, 128), 50000);
        // Far from the painted pixels but near the original: painted.
        stroke(&mut canvas, tolerant, Some(31000), &path);
        assert_eq!(red(&canvas, 128, 128), 31000);
    }

    /// A stroke that changes nothing has no undo entry and keeps the very
    /// tiles.
    #[test]
    fn a_stroke_that_changes_nothing_records_nothing() {
        let mut canvas = canvas(300, 200, 30000);
        let hard = Brush { radius: 40.0, hardness: 1.0, ..Brush::default() };
        let path = [[60.0, 60.0], [240.0, 140.0]];
        let first = stroke(&mut canvas, hard, Some(50000), &path);
        assert!(!first.before.is_empty());
        let tiles: Vec<_> = canvas.painted().map(|(id, t)| (id, Arc::as_ptr(t))).collect();
        let again = stroke(&mut canvas, hard, Some(50000), &path);
        assert!(again.before.is_empty(), "{} tiles recorded", again.before.len());
        let tolerant = Brush { tolerance: Some(0.1), ..hard };
        let refused = stroke(&mut canvas, tolerant, Some(49000), &path);
        assert!(refused.before.is_empty());
        let after: Vec<_> = canvas.painted().map(|(id, t)| (id, Arc::as_ptr(t))).collect();
        assert_eq!(after, tiles, "the same tiles, not copies");
    }

    #[test]
    fn erasing_collapses_tiles() {
        let mut canvas = canvas(300, 200, 1000);
        let brush = Brush { radius: 40.0, hardness: 0.3, flow: 0.4, ..Brush::default() };
        let path = [[0.0, 0.0], [150.0, 100.0], [300.0, 200.0]];
        let first = stroke(&mut canvas, brush, Some(50000), &path);
        let painted = canvas.painted().count();
        assert!(painted > 1);
        assert_eq!(first.before.len(), painted);
        assert!(first.before.iter().all(|(_, b)| b.is_none()), "first paint snapshots nothing");
        let tile = canvas.painted().next().unwrap().1.clone();
        assert!(tile.coverage.iter().any(|&c| c > 0) && tile.source.contains(&1));

        let eraser = Brush { radius: 80.0, hardness: 1.0, ..Brush::default() };
        let erased = stroke(&mut canvas, eraser, None, &path);
        assert_eq!(canvas.painted().count(), 0);
        assert_eq!(canvas.flatten(), canvas.base());
        assert_eq!(erased.before.len(), painted);
        assert!(erased.before.iter().all(|(_, b)| b.is_some()));
    }

    #[test]
    fn an_abandoned_stroke_still_has_its_undo_snapshots() {
        let mut canvas = canvas(300, 200, 1000);
        let brush = Brush { radius: 25.0, ..Brush::default() };
        stroke(&mut canvas, brush, Some(50000), &[[20.0, 20.0], [280.0, 40.0]]);
        let before = canvas.flatten();
        let mut cut = Stroke::new(&canvas, brush, flat(&canvas, 9000), CoveragePool::default());
        cut.dab(&mut canvas, Dab { x: 150.0, y: 100.0, pressure: 1.0 });
        cut.dab(&mut canvas, Dab { x: 250.0, y: 30.0, pressure: 1.0 });
        let abandoned = cut.abandon();
        assert!(!abandoned.before.is_empty());
        assert_ne!(canvas.flatten(), before);
        for (id, tile) in abandoned.before {
            canvas.replace(id, tile);
        }
        assert_eq!(canvas.flatten(), before);
    }

    #[test]
    fn undoing_a_stroke_is_swapping_its_snapshots_back() {
        let mut canvas = canvas(300, 200, 1000);
        let brush = Brush { radius: 25.0, flow: 0.5, ..Brush::default() };
        stroke(&mut canvas, brush, Some(50000), &[[20.0, 20.0], [280.0, 40.0]]);
        let after_first = canvas.flatten();
        let second = stroke(&mut canvas, brush, Some(9000), &[[150.0, 0.0], [150.0, 200.0]]);
        assert_ne!(canvas.flatten(), after_first);
        for (id, before) in second.before {
            canvas.replace(id, before);
        }
        assert_eq!(canvas.flatten(), after_first);
    }

    #[test]
    fn match_tone_transfers_high_frequency_detail_at_canvas_tone() {
        let (w, h) = (300u32, 200u32);
        // Flat destination at mid-gray 20000.
        let mut canvas = Canvas::new(Arc::new(CompletedStack::srgb(
            w,
            h,
            vec![20000; (3 * w * h) as usize],
            Vec::new(),
        )));
        // Source is brighter (40000) with a sharp checkerboard detail (±4000) and a color cast.
        let mut src = vec![0u16; (3 * w * h) as usize];
        for y in 0..h {
            for x in 0..w {
                let hi: i32 = if (x + y) % 2 == 0 { 4000 } else { -4000 };
                let at = 3 * (y * w + x) as usize;
                src[at] = (40000 + hi) as u16;
                src[at + 1] = (35000 + hi) as u16;
                src[at + 2] = (30000 + hi) as u16;
            }
        }
        let brush = Brush { radius: 40.0, hardness: 1.0, match_tone: true, ..Brush::default() };
        let source = StrokeSource::Image { id: 1, pixels: Arc::new(src) };
        let mut s = Stroke::new(&canvas, brush, source, CoveragePool::default());
        // Cross a 128-px tile boundary so both tiles are exercised.
        s.dab(&mut canvas, Dab { x: 120.0, y: 100.0, pressure: 1.0 });
        s.dab(&mut canvas, Dab { x: 136.0, y: 100.0, pressure: 1.0 });
        s.finish(&mut canvas);

        // At both sides of the tile boundary (x=127 and x=128), even/odd pixels
        // keep the ±4000 high-frequency detail centered on destination's 20000!
        let left_even = canvas.read(PixelRect { x: 126, y: 100, width: 1, height: 1 });
        let left_odd = canvas.read(PixelRect { x: 127, y: 100, width: 1, height: 1 });
        let right_even = canvas.read(PixelRect { x: 128, y: 100, width: 1, height: 1 });
        for c in 0..3 {
            assert!(left_even[c].abs_diff(24000) <= 50, "c={c}: {}", left_even[c]);
            assert!(left_odd[c].abs_diff(16000) <= 50, "c={c}: {}", left_odd[c]);
            // Zero seam across the 128 px tile boundary.
            assert_eq!(left_even[c], right_even[c], "tile seam at c={c}");
        }
    }

    #[test]
    fn match_tone_is_ignored_by_the_eraser() {
        let mut canvas = canvas(256, 256, 10000);
        let paint = Brush { radius: 40.0, hardness: 1.0, ..Brush::default() };
        stroke(&mut canvas, paint, Some(50000), &[[128.0, 128.0]]);
        assert!(canvas.painted().count() > 0);
        let eraser = Brush { radius: 60.0, hardness: 1.0, match_tone: true, ..Brush::default() };
        stroke(&mut canvas, eraser, None, &[[128.0, 128.0]]);
        assert_eq!(canvas.painted().count(), 0);
        assert_eq!(canvas.flatten(), canvas.base());
    }
}

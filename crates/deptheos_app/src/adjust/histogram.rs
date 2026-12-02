//! The live histogram (ADR-138): counted on the GPU from a small draw of
//! the whole picture under the crop, from the reduced copy, so it is the
//! same at any zoom or pan ([`super::GpuCopies::histogram`]). Its clipping
//! counts the pixels at 8-bit 0 or 255 per channel; when a drag ends they
//! are counted again on the GPU over the full redraw ([`clipping`]), so a
//! highlight a pixel wide, which the reduced copy averages away, counts.

use deptheos_render::dng_render::{
    Bins, ClipBits, ClipCounts, ClipMarks, ClipTest, Clipped, Region,
};
use deptheos_render::reframe::{Rect, Tilt};

use crate::engine::Engine;
use crate::{Error, Result};

/// Bins per channel: one per 8-bit display value.
pub const BINS: usize = 256;

/// The long side of the small draw the histogram is counted from.
pub const SMALL_LONG: u32 = 512;

/// The picture under the crop, by display value.
#[derive(Clone, Debug, PartialEq)]
pub struct Histogram {
    /// Pixels at each 8-bit value: red, green, blue.
    pub channels: [[u32; BINS]; 3],
    /// Pixels at each value of Rec. 709 luma of the display values.
    pub luminance: [u32; BINS],
    /// Pixels counted.
    pub pixels: u64,
    pub clipping: Clipping,
}

/// Pixels showing a channel at 8-bit 0 (`shadows`) or 255
/// (`highlights`), red first.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Clipping {
    pub shadows: [u64; 3],
    pub highlights: [u64; 3],
    pub counted: Counted,
}

/// What a [`Clipping`] was counted over.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Counted {
    /// The histogram's small draw: a tick's.
    Small,
    /// Every pixel of the settled full picture.
    Full,
}

impl Clipping {
    /// Whether any channel of any pixel shows at black.
    pub fn shadows_clipped(&self) -> bool {
        self.shadows.iter().any(|&n| n > 0)
    }

    /// Whether any channel of any pixel shows at white.
    pub fn highlights_clipped(&self) -> bool {
        self.highlights.iter().any(|&n| n > 0)
    }
}

impl Histogram {
    /// The small draw's `bins`: every pixel is in one of luma's, and the
    /// channels' end bins are its clipping.
    pub(crate) fn of(Bins { channels, luminance }: Bins) -> Self {
        let clipping = Clipping {
            shadows: channels.map(|c| u64::from(c[0])),
            highlights: channels.map(|c| u64::from(c[BINS - 1])),
            counted: Counted::Small,
        };
        let pixels = luminance.iter().map(|&n| u64::from(n)).sum();
        Self { channels, luminance, pixels, clipping }
    }

    /// Counted on the CPU from `rows` of 8-bit RGB, which the GPU's counts
    /// must equal.
    #[cfg(test)]
    pub(crate) fn count<'a>(rows: impl IntoIterator<Item = &'a [u8]>) -> Self {
        let mut histogram = Self {
            channels: [[0; BINS]; 3],
            luminance: [0; BINS],
            pixels: 0,
            clipping: Clipping { shadows: [0; 3], highlights: [0; 3], counted: Counted::Small },
        };
        for row in rows {
            for &[r, g, b] in row.as_chunks::<3>().0 {
                let rgb = [r, g, b];
                for (c, &v) in rgb.iter().enumerate() {
                    histogram.channels[c][usize::from(v)] += 1;
                    histogram.clipping.shadows[c] += u64::from(v == 0);
                    histogram.clipping.highlights[c] += u64::from(v == 255);
                }
                let luma = (2126 * u32::from(r) + 7152 * u32::from(g) + 722 * u32::from(b) + 5000)
                    / 10_000;
                histogram.luminance[luma as usize] += 1;
                histogram.pixels += 1;
            }
        }
        histogram
    }

    /// The curves as every front end draws them, luma then red, green and
    /// blue: each bin's height from 0 to 1, the square root of its count
    /// over the largest count of any curve, the end bins aside so a
    /// clipped end doesn't flatten the rest.
    pub fn heights(&self) -> [[f32; BINS]; 4] {
        let curves = [&self.luminance, &self.channels[0], &self.channels[1], &self.channels[2]];
        let inner = curves.iter().flat_map(|c| c[1..BINS - 1].iter()).max();
        let top = inner.map_or(1, |m| (*m).max(1)) as f32;
        curves.map(|c| std::array::from_fn(|i| (c[i] as f32 / top).sqrt().min(1.0)))
    }

    /// This histogram with `clipping` counted over the full picture.
    pub fn with_clipping(self, clipping: Clipping) -> Self {
        Self { clipping, ..self }
    }
}

/// The clipping of `full`, a settled full redraw of the picture in
/// display values, under `crop`: every pixel, counted on the GPU. With a
/// `tilt` they are the straightened picture's, the crop on its canvas
/// (none: the largest of the picture's shape); else no crop is the whole
/// picture.
pub fn clipping(
    engine: &Engine,
    full: &wgpu::Texture,
    tilt: Option<&Tilt>,
    crop: Option<Rect>,
) -> Result<Clipping> {
    if let Some(tilt) = tilt {
        return straightened_clipping(engine, full, tilt, crop.unwrap_or_else(|| tilt.largest()));
    }
    let window = match crop {
        Some(c) => Region { x: c.x, y: c.y, width: c.width, height: c.height },
        None => Region::whole(full.width(), full.height()),
    };
    let fits = window.width > 0
        && window.height > 0
        && window.x + window.width <= full.width()
        && window.y + window.height <= full.height();
    if !fits {
        return Err(Error::InvalidState(format!("crop {window:?} outside the picture")));
    }
    let Clipped { shadows, highlights } =
        engine.color().clipped(engine.gpu(), full, window).map_err(|e| Error::Core(e.into()))?;
    Ok(Clipping {
        shadows: shadows.map(u64::from),
        highlights: highlights.map(u64::from),
        counted: Counted::Full,
    })
}

/// [`clipping`] and, with `marks`, the clipped pixels of all of `full`
/// ([`super::GpuCopies::find_marks`]): at an angle both from one resample
/// of the canvas.
pub fn clipping_and_marks(
    engine: &Engine,
    full: &wgpu::Texture,
    tilt: Option<&Tilt>,
    crop: Option<Rect>,
    marks: bool,
) -> Result<(Clipping, Option<ClipBits>)> {
    match (tilt, marks) {
        (_, false) => Ok((clipping(engine, full, tilt, crop)?, None)),
        (Some(tilt), true) => {
            straightened(engine, full, tilt, crop.unwrap_or_else(|| tilt.largest()), true)
        }
        (None, true) => {
            let bits = super::GpuCopies::find_marks(engine, full, None)?;
            Ok((clipping(engine, full, None, crop)?, Some(bits)))
        }
    }
}

/// [`clipping`] of `window` of the canvas `tilt` turns `full` on.
fn straightened_clipping(
    engine: &Engine,
    full: &wgpu::Texture,
    tilt: &Tilt,
    window: Rect,
) -> Result<Clipping> {
    straightened(engine, full, tilt, window, false).map(|(clipping, _)| clipping)
}

/// The clipping of `window` of the canvas `tilt` turns `full` on and, with
/// `marks`, the canvas's clipped pixels: resampled a tile at a time, the
/// window alone without marks. The count is read back once, the marks a
/// row of tiles at a time.
pub(crate) fn straightened(
    engine: &Engine,
    full: &wgpu::Texture,
    tilt: &Tilt,
    window: Rect,
    marks: bool,
) -> Result<(Clipping, Option<ClipBits>)> {
    if !tilt.holds_crop(window) {
        return Err(Error::InvalidState(format!("crop {window:?} outside the turned picture")));
    }
    let (color, ctx) = (engine.color(), engine.gpu());
    let canvas = tilt.canvas();
    let over = match marks {
        true => Rect { x: 0, y: 0, width: canvas.width, height: canvas.height },
        false => window,
    };
    let counted = Region { x: window.x, y: window.y, width: window.width, height: window.height };
    let counts = ClipCounts::new(ctx);
    let mut bits = marks.then(|| Ok(ClipBits::none(canvas.width, canvas.height)));
    // The row of tiles being marked, from its top, read when the next starts.
    let mut row: Option<(u32, ClipMarks)> = None;
    let keep = |bits: &mut deptheos_gpu::Result<ClipBits>, (top, found): (u32, ClipMarks)| {
        let read = found.read(ctx);
        match (bits.as_mut(), read) {
            (Ok(bits), Ok(part)) => bits.put([0, top], &part),
            (Ok(_), Err(e)) => *bits = Err(e),
            (Err(_), _) => {}
        }
    };
    color.render_straightened(ctx, full, None, tilt, over, |place, drawn| {
        let tile = Region { x: over.x + place.x, y: over.y + place.y, ..place };
        if let Some(part) = tile.overlap(counted) {
            let part = Region { x: part.x - tile.x, y: part.y - tile.y, ..part };
            color.clip_into(ctx, drawn, part, &counts);
        }
        let Some(bits) = &mut bits else { return };
        if row.as_ref().is_some_and(|(top, _)| *top != tile.y)
            && let Some(done) = row.take()
        {
            keep(bits, done);
        }
        let (_, found) =
            row.get_or_insert_with(|| (tile.y, ClipMarks::new(ctx, canvas.width, tile.height)));
        let all = Region::whole(tile.width, tile.height);
        color.mark_into(ctx, drawn, all, ClipTest::Either, found, [tile.x, 0]);
    });
    if let (Some(bits), Some(done)) = (&mut bits, row.take()) {
        keep(bits, done);
    }
    let Clipped { shadows, highlights } = counts.read(ctx).map_err(|e| Error::Core(e.into()))?;
    let bits = bits.transpose().map_err(|e| Error::Core(e.into()))?;
    let clipping = Clipping {
        shadows: shadows.map(u64::from),
        highlights: highlights.map(u64::from),
        counted: Counted::Full,
    };
    Ok((clipping, bits))
}

/// `crop` (stored pixels of a `frame`-sized picture) in the pixels of a
/// `size` draw of it: the pixels whose centers it holds, at least one.
pub(crate) fn scaled_window(crop: Option<Rect>, frame: [u32; 2], size: [u32; 2]) -> Region {
    let Some(c) = crop else { return Region::whole(size[0], size[1]) };
    let axis = |at: u32, len: u32, from: u32, to: u32| {
        let s = f64::from(to) / f64::from(from);
        let start = ((f64::from(at) * s).round() as u32).min(to - 1);
        let end = ((f64::from(at + len) * s).round() as u32).clamp(start + 1, to);
        (start, end - start)
    };
    let (x, width) = axis(c.x, c.width, frame[0], size[0]);
    let (y, height) = axis(c.y, c.height, frame[1], size[1]);
    Region { x, y, width, height }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_pixel_lands_in_one_bin_of_each_channel() {
        let row: Vec<u8> = [[0, 128, 255], [10, 10, 10], [255, 255, 255]].concat();
        let h = Histogram::count([&row[..], &row[..]]);
        assert_eq!(h.pixels, 6);
        assert_eq!((h.channels[0][0], h.channels[1][128], h.channels[2][255]), (2, 2, 4));
        assert_eq!((h.luminance[10], h.luminance[255]), (2, 2));
        assert_eq!(h.clipping.shadows, [2, 0, 0]);
        assert_eq!(h.clipping.highlights, [2, 2, 4]);
        assert!(h.clipping.shadows_clipped() && h.clipping.highlights_clipped());
        // Heights: against the largest count of any curve but the end
        // bins, by square root, the ends held to 1.
        let heights = h.heights();
        assert_eq!((heights[0][10], heights[2][128]), (1.0, 1.0));
        assert_eq!((heights[3][255], heights[1][1]), (1.0, 0.0));
        let mut quarter = h.clone();
        quarter.channels[0][50] = 8;
        assert_eq!(quarter.heights()[0][10], 0.5);
        let none = Histogram::count([&[10u8, 20, 30][..]]);
        assert!(!none.clipping.shadows_clipped() && !none.clipping.highlights_clipped());
    }

    #[test]
    fn a_crop_scales_to_the_small_draw() {
        assert_eq!(scaled_window(None, [900, 600], [450, 300]), Region::whole(450, 300));
        let crop = Rect { x: 100, y: 50, width: 400, height: 300 };
        let r = scaled_window(Some(crop), [900, 600], [450, 300]);
        assert_eq!(r, Region { x: 50, y: 25, width: 200, height: 150 });
        let tiny = Rect { x: 899, y: 599, width: 1, height: 1 };
        let r = scaled_window(Some(tiny), [900, 600], [90, 60]);
        assert_eq!((r.width, r.height), (1, 1));
        assert!(r.x < 90 && r.y < 60);
    }
}

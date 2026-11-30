//! Clipping shown on the photo in Adjust (ADR-177): which way
//! ([`ClipView`]), and the pictures drawn of it. A pixel is clipped as the
//! histogram counts it, in the sRGB draw ([`ClipBits`], ADR-138). Adjust's
//! flat pictures, which no app keeps, are painted with the marks; over the
//! settled picture, which apps keep, they are a layer of their own.

use deptheos_render::OutputSpace;
use deptheos_render::dng_render::{ClipBits, ClipTest, Region};
use rayon::prelude::*;

use super::preview::{FlatPicture, FlatSlot, Shown, Tier, fit_size};
use crate::engine::orient::Orient;
use crate::engine::present::{DISPLAY_FORMAT, display_pixel};

/// An end of the tones.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum End {
    Shadows,
    Highlights,
}

/// What the photo shows when a clip-only view ends.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Resting {
    #[default]
    Off,
    Overlay,
}

/// How Adjust shows clipping on the photo.
///
/// Lifecycle: off, overlay, only; held by [`super::Machine`] for the
/// launch, across renders, and never saved.
///
/// ```text
/// Off ◀──toggle──▶ Overlay
/// Off, Overlay ──a drag's clip-only view──▶ Only (what it rests on kept)
/// Only ──toggle──▶ Only (the other to rest on)
/// Only ──the view let go, the change ended, or Adjust not ready──▶ Off, Overlay
/// ```
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ClipView {
    #[default]
    Off,
    /// Clipped highlights red and clipped shadows blue, over the photo.
    Overlay,
    /// Only what clips at `end`, in place of the photo, during a drag.
    Only { end: End, then: Resting },
}

impl ClipView {
    /// What it rests on once no clip-only view is held.
    pub fn resting(self) -> Resting {
        match self {
            Self::Off => Resting::Off,
            Self::Overlay => Resting::Overlay,
            Self::Only { then, .. } => then,
        }
    }

    /// The overlay turned on or off.
    pub fn toggled(self) -> Self {
        let then = match self.resting() {
            Resting::Off => Resting::Overlay,
            Resting::Overlay => Resting::Off,
        };
        match self {
            Self::Only { end, .. } => Self::Only { end, then },
            Self::Off | Self::Overlay => then.into(),
        }
    }

    /// Only what clips at `end`, or with `None` what it rests on.
    pub fn only(self, end: Option<End>) -> Self {
        let then = self.resting();
        match end {
            Some(end) => Self::Only { end, then },
            None => then.into(),
        }
    }

    /// The end shown alone.
    pub fn end(self) -> Option<End> {
        match self {
            Self::Only { end, .. } => Some(end),
            Self::Off | Self::Overlay => None,
        }
    }
}

impl From<Resting> for ClipView {
    fn from(resting: Resting) -> Self {
        match resting {
            Resting::Off => Self::Off,
            Resting::Overlay => Self::Overlay,
        }
    }
}

impl End {
    pub(crate) fn test(self) -> ClipTest {
        match self {
            Self::Shadows => ClipTest::Shadows,
            Self::Highlights => ClipTest::Highlights,
        }
    }
}

/// The settled picture's marks, from which the layer of any view is made.
pub(crate) struct Marks {
    /// The whole stored picture's, or at an angle its canvas's, as
    /// [`ClipTest::Either`] says.
    pub bits: ClipBits,
    /// The space of the picture they are over.
    pub space: OutputSpace,
    /// How that picture is turned and flipped.
    pub orient: Orient,
}

impl Marks {
    /// Where `shown`'s layer goes ([`placed`]).
    pub fn placed(&self, shown: Shown) -> (Region, [u32; 2]) {
        placed(shown, [self.bits.width(), self.bits.height()])
    }

    /// The layer at `placed`, turned and flipped, in a buffer from `slot`.
    pub fn layer(&self, (covers, size): (Region, [u32; 2]), slot: &FlatSlot) -> FlatPicture {
        overlay(&self.bits, covers, size, covers, self.space, slot).oriented(&self.orient, slot)
    }
}

/// `bits` painted into `picture`, of the same size.
pub(crate) fn paint(bits: &ClipBits, picture: &mut FlatPicture) {
    let (width, row) = (picture.width, picture.width as usize * 4);
    picture.pixels.par_chunks_mut(row).enumerate().for_each(|(y, out)| {
        let out = out.as_chunks_mut::<4>().0;
        bits.marked(y as u32, 0, width, |x, b| out[x as usize] = overlay_pixel(b));
    });
}

/// The overlay's pixel for [`ClipTest::Either`] bits: opaque red where a
/// channel is clipped at white, else blue where one is at black, else
/// clear. A pixel clipped at both ends is red.
fn overlay_pixel(bits: u8) -> [u8; 4] {
    if bits & ClipBits::HIGHLIGHT != 0 {
        display_pixel([255, 0, 0])
    } else if bits & ClipBits::SHADOW != 0 {
        display_pixel([0, 0, 255])
    } else {
        [0; 4]
    }
}

/// The clip-only view's pixel for the bits of `end`, one a channel, red
/// lowest: highlights are black but for each clipped channel, shadows
/// white less each clipped channel.
fn only_pixel(end: End, bits: u8) -> [u8; 4] {
    let (clipped, not) = match end {
        End::Highlights => (255, 0),
        End::Shadows => (0, 255),
    };
    display_pixel([0, 1, 2].map(|c| if bits >> c & 1 == 1 { clipped } else { not }))
}

/// The part of a `frame`-sized stored picture the settled marks cover for
/// `shown`, and their size: the whole picture at fit and the part on
/// screen past half zoom, as a preview covers, at most the size shown.
pub(crate) fn placed(shown: Shown, frame: [u32; 2]) -> (Region, [u32; 2]) {
    let [w, h] = frame;
    match Tier::of(shown.zoom) {
        Tier::Fit => (Region::whole(w, h), fit_size(w, h, shown.zoom, frame)),
        Tier::Region => {
            let r = super::copies::within(shown.visible, frame);
            (r, shrunk([r.width, r.height], shown.zoom))
        }
    }
}

/// `size` at `zoom`, never larger.
pub(crate) fn shrunk([w, h]: [u32; 2], zoom: f32) -> [u32; 2] {
    let side = |v: u32| ((v as f32 * zoom.min(1.0)).ceil() as u32).clamp(1, v);
    [side(w), side(h)]
}

/// `window` of `bits` as the overlay at `size` (no larger than the
/// window), covering `covers` of the stored picture. A pixel is marked
/// when any it covers is clipped, so one a pixel wide shows at any zoom.
pub(crate) fn overlay(
    bits: &ClipBits,
    window: Region,
    size: [u32; 2],
    covers: Region,
    space: OutputSpace,
    slot: &FlatSlot,
) -> FlatPicture {
    let [w, h] = size;
    let row = w as usize * 4;
    let mut pixels = slot.take(row * h as usize);
    let (from_w, from_h) = (u64::from(window.width), u64::from(window.height));
    let (to_w, to_h) = (u64::from(w), u64::from(h));
    pixels.par_chunks_mut(row).enumerate().for_each_init(
        || vec![0u8; w as usize],
        |any, (y, out)| {
            any.fill(0);
            let y = y as u64;
            let rows = y * from_h / to_h..((y + 1) * from_h).div_ceil(to_h);
            for sy in rows {
                bits.marked(window.y + sy as u32, window.x, window.width, |x, b| {
                    let x = u64::from(x);
                    let first = (x * to_w / from_w) as usize;
                    let last = (((x + 1) * to_w - 1) / from_w) as usize;
                    for a in &mut any[first..=last] {
                        *a |= b;
                    }
                });
            }
            for (p, b) in out.as_chunks_mut::<4>().0.iter_mut().zip(&*any) {
                *p = overlay_pixel(*b);
            }
        },
    );
    flat(size, covers, space, pixels)
}

/// `bits` of `end` as the clip-only picture covering `covers`, in `space`.
pub(crate) fn only(
    end: End,
    bits: &ClipBits,
    covers: Region,
    space: OutputSpace,
    slot: &FlatSlot,
) -> FlatPicture {
    let size = [bits.width(), bits.height()];
    let row = size[0] as usize * 4;
    let mut pixels = slot.take(row * size[1] as usize);
    pixels.par_chunks_mut(row).enumerate().for_each(|(y, out)| {
        for (x, p) in out.as_chunks_mut::<4>().0.iter_mut().enumerate() {
            *p = only_pixel(end, bits.at(x as u32, y as u32));
        }
    });
    flat(size, covers, space, pixels)
}

fn flat(
    [width, height]: [u32; 2],
    covers: Region,
    space: OutputSpace,
    pixels: Vec<u8>,
) -> FlatPicture {
    FlatPicture { width, height, covers, angle: 0.0, space, format: DISPLAY_FORMAT, pixels }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_clip_view_toggles_and_goes_back_to_what_it_rested_on() {
        use ClipView::*;
        let only = |end, then| Only { end, then };
        let (low, high) = (End::Shadows, End::Highlights);
        let cases = [
            (Off.toggled(), Overlay),
            (Overlay.toggled(), Off),
            (Off.only(Some(high)), only(high, Resting::Off)),
            (Overlay.only(Some(low)), only(low, Resting::Overlay)),
            (only(low, Resting::Overlay).only(Some(high)), only(high, Resting::Overlay)),
            (only(low, Resting::Off).toggled(), only(low, Resting::Overlay)),
            (only(low, Resting::Overlay).only(None), Overlay),
            (only(high, Resting::Off).only(None), Off),
            (Overlay.only(None), Overlay),
        ];
        for (i, (got, want)) in cases.into_iter().enumerate() {
            assert_eq!(got, want, "case {i}");
        }
    }

    #[test]
    fn each_view_has_its_colors() {
        let both = ClipBits::HIGHLIGHT | ClipBits::SHADOW;
        assert_eq!(overlay_pixel(0), [0; 4]);
        assert_eq!(overlay_pixel(ClipBits::HIGHLIGHT), display_pixel([255, 0, 0]));
        assert_eq!(overlay_pixel(ClipBits::SHADOW), display_pixel([0, 0, 255]));
        assert_eq!(overlay_pixel(both), display_pixel([255, 0, 0]));
        let cases = [
            (End::Highlights, 0b000, [0, 0, 0]),
            (End::Highlights, 0b001, [255, 0, 0]),
            (End::Highlights, 0b110, [0, 255, 255]),
            (End::Shadows, 0b000, [255, 255, 255]),
            (End::Shadows, 0b100, [255, 255, 0]),
            (End::Shadows, 0b111, [0, 0, 0]),
        ];
        for (end, bits, rgb) in cases {
            assert_eq!(only_pixel(end, bits), display_pixel(rgb), "{end:?} {bits:03b}");
        }
    }

    #[test]
    fn a_pixel_wide_mark_shows_at_any_size() {
        let (w, h) = (101u32, 37u32);
        let whole = Region::whole(w, h);
        for (x, y) in [(0, 0), (8, 5), (50, 20), (100, 36)] {
            let bits =
                ClipBits::from_fn(
                    w,
                    h,
                    |px, py| {
                        if (px, py) == (x, y) { ClipBits::HIGHLIGHT } else { 0 }
                    },
                );
            for size in [[101, 37], [50, 18], [7, 3], [1, 1]] {
                let slot = FlatSlot::default();
                let layer = overlay(&bits, whole, size, whole, OutputSpace::Srgb, &slot);
                let marked = layer.pixels.as_chunks::<4>().0.iter().filter(|p| p[3] != 0).count();
                assert!(marked >= 1, "({x}, {y}) at {size:?}");
                assert!(marked <= 4, "({x}, {y}) at {size:?}: {marked}");
            }
        }
        // A window shows only its own pixels.
        let bits = ClipBits::from_fn(w, h, |x, y| u8::from((x, y) == (50, 20)));
        let count = |window: Region| {
            let size = [window.width, window.height];
            let slot = FlatSlot::default();
            let layer = overlay(&bits, window, size, window, OutputSpace::Srgb, &slot);
            layer.pixels.as_chunks::<4>().0.iter().filter(|p| p[3] != 0).count()
        };
        assert_eq!(count(Region { x: 43, y: 18, width: 20, height: 9 }), 1);
        assert_eq!(count(Region { x: 51, y: 18, width: 20, height: 9 }), 0);
    }

    #[test]
    fn the_marks_cover_what_a_preview_does_at_most_at_the_size_shown() {
        let frame = [8000, 6000];
        let visible = Region { x: 1000, y: 500, width: 4000, height: 2000 };
        let cases = [
            (0.1, Region::whole(8000, 6000), [800, 600]),
            (0.5, Region::whole(8000, 6000), [2048, 1536]),
            (0.6, visible, [2400, 1200]),
            (1.0, visible, [4000, 2000]),
            (3.0, visible, [4000, 2000]),
        ];
        for (zoom, covers, size) in cases {
            assert_eq!(placed(Shown { zoom, visible }, frame), (covers, size), "{zoom}");
        }
    }
}

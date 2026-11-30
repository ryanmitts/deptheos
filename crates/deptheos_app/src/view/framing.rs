//! How a pane shows the stored picture under a render's reframe (ADR-149):
//! the result reframed, the crop tool the whole canvas it is turned on,
//! every other view turned and flipped as the result is but neither
//! straightened nor cropped, the crop marked where it applies. Pointers
//! map back to stored pixels through it, so Sharpest Frame, paint and the
//! frame map stay in stored coordinates, and switching panes keeps the
//! stored point under the pointer.

use deptheos_render::Reframe;
use deptheos_render::dng_render::Region;
use deptheos_render::reframe::{Drawn, Rect, Size};

use crate::adjust::crop::Area;
use crate::runs::session::CompletedStack;

/// What a pane shows of a render.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Pane {
    /// The result in the viewer or Adjust: adjusted and reframed.
    Result,
    /// The result in Adjust's crop tool: adjusted, straightened and
    /// uncropped, so at an angle its corners are empty.
    Crop,
    /// Either side of a compare: adjusted, neither straightened nor
    /// cropped, the crop marked.
    Uncropped,
    /// Retouch's canvas: the stored picture with paint, no adjustments,
    /// neither straightened nor cropped, the crop marked.
    Retouch,
    /// A source frame or the depth map: the stored picture, neither
    /// straightened nor cropped.
    Stored,
}

impl Pane {
    /// Whether it draws the render's adjustments.
    pub fn adjusted(self) -> bool {
        matches!(self, Self::Result | Self::Crop | Self::Uncropped)
    }

    /// Whether its picture is straightened.
    pub fn straightened(self) -> bool {
        matches!(self, Self::Result | Self::Crop)
    }

    /// Whether the crop is marked over it.
    fn marks_crop(self) -> bool {
        matches!(self, Self::Uncropped | Self::Retouch)
    }
}

/// A pane's picture: the stored picture (`picture` pixels) through the
/// part of `reframe` the pane draws.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Framing {
    picture: Size,
    /// The render's reframe, a crop outside the picture dropped with its
    /// angle.
    reframe: Reframe,
    /// Whose crop's center stays in place as the angle moves.
    pin: Reframe,
    pane: Pane,
}

impl Framing {
    pub fn of(picture: Size, reframe: Reframe, pane: Pane) -> Self {
        let reframe = match reframe.window(picture) {
            Ok(_) => reframe,
            Err(outside) => {
                tracing::warn!("crop {:?} outside {:?}: shown uncropped", outside.crop, picture);
                reframe.oriented()
            }
        };
        Self { picture, reframe, pin: reframe, pane }
    }

    /// Placed on pictures of other angles by the center of `pin`'s crop
    /// ([`crate::adjust::machine::Status::pin`]), so its own crop can move
    /// with the picture still; as it is if `pin` doesn't fit the picture.
    pub fn pinned(self, pin: Reframe) -> Self {
        let pin = if pin.window(self.picture).is_ok() { pin } else { self.pin };
        Self { pin, ..self }
    }

    pub fn pane(&self) -> Pane {
        self.pane
    }

    /// The stored picture's size.
    pub fn picture(&self) -> Size {
        self.picture
    }

    /// The reframe shown: none of its crop and angle if they don't fit the
    /// picture.
    pub fn reframe(&self) -> Reframe {
        self.reframe
    }

    /// The picture handed over that the pane draws from: the canvas for
    /// the result and the crop tool, else the stored picture, turned and
    /// flipped. The apps show the result as a window on it.
    pub fn held(&self) -> Drawn {
        let reframe = if self.pane.straightened() { self.reframe } else { self.reframe.oriented() };
        reframe.drawn_canvas(self.picture)
    }

    /// What the pane shows: the crop alone for the result, else all of
    /// [`Self::held`].
    pub fn drawn(&self) -> Drawn {
        match self.reframe.drawn(self.picture) {
            Ok(drawn) if self.pane == Pane::Result => drawn,
            _ => self.held(),
        }
    }

    /// The size shown.
    pub fn size(&self) -> Size {
        self.drawn().size()
    }

    /// The stored point under shown point `p` (continuous coordinates).
    pub fn to_stored(&self, p: (f64, f64)) -> (f64, f64) {
        self.drawn().to_stored(p)
    }

    /// The shown point over stored point `p`.
    pub fn to_shown(&self, p: (f64, f64)) -> (f64, f64) {
        self.drawn().to_drawn(p)
    }

    /// The crop's corners on the canvas, with no crop the whole of what is
    /// kept; `None` when that is the whole picture.
    fn crop(&self) -> Option<Rect> {
        let kept = self.reframe.window(self.picture).ok()?;
        (self.reframe.crop.is_some() || self.reframe.angle != 0.0).then_some(kept)
    }

    /// The crop in [`Self::held`]'s pixels, in the result and the crop
    /// tool; `None` when it is all of it.
    pub fn window(&self) -> Option<Rect> {
        let crop = self.crop().filter(|_| self.pane.straightened())?;
        let [a, _, b, _] = corners(crop).map(|p| self.held().of_canvas(p));
        let (x, y) = (a.0.min(b.0) as u32, a.1.min(b.1) as u32);
        let (width, height) = ((a.0 - b.0).abs() as u32, (a.1 - b.1).abs() as u32);
        Some(Rect { x, y, width, height })
    }

    /// Where this canvas's top left lies on a picture held from when the
    /// angle was `held`, with the stored point under the crop's center in
    /// the same place on both: as the angle moves, the picture turns
    /// around the crop's center and the view stays. Zero at the same angle.
    pub fn offset_on(&self, held: f64) -> (f64, f64) {
        self.offset_of(self.reframe.angle, held)
    }

    /// [`Self::offset_on`] for a picture drawn at `angle`, whatever the
    /// angle now: where its canvas's top left lies on the canvas at `held`.
    pub fn offset_of(&self, angle: f64, held: f64) -> (f64, f64) {
        let Some(pivot) = self.pivot().filter(|_| held != angle) else {
            return (0.0, 0.0);
        };
        let on = self.canvas_at(held).to_drawn(pivot);
        let at = self.canvas_at(angle).to_drawn(pivot);
        (on.0 - at.0, on.1 - at.1)
    }

    /// What the pane shows of a held picture drawn at `angle`, in its
    /// pixels, past its edges where the two angles' canvases differ: the
    /// result's crop, the crop tool's whole canvas at angle `canvas`, else
    /// the whole picture.
    pub fn part_of(&self, angle: f64, canvas: f64) -> Area {
        let (at, (x, y), size) = match self.pane {
            Pane::Result => match self.window() {
                Some(w) => {
                    let size = Size { width: w.width, height: w.height };
                    (self.offset_on(angle), (f64::from(w.x), f64::from(w.y)), size)
                }
                None => (self.offset_on(angle), (0.0, 0.0), self.held().size()),
            },
            _ => (self.offset_of(canvas, angle), (0.0, 0.0), self.held_at(canvas).size()),
        };
        let (left, top) = (at.0 + x, at.1 + y);
        let (right, bottom) = (left + f64::from(size.width), top + f64::from(size.height));
        Area { left, top, right, bottom }
    }

    /// The point of a picture held at angle `to` that shows what point `p`
    /// of one held at angle `from` does. A frame, the depth map or a
    /// compare is at 0.
    pub fn same_point(&self, from: f64, to: f64, p: (f64, f64)) -> (f64, f64) {
        self.held_at(to).to_drawn(self.held_at(from).to_stored(p))
    }

    /// The stored point under the pin's crop's center, which stays in place
    /// as the angle moves; `None` where the picture isn't straightened.
    fn pivot(&self) -> Option<(f64, f64)> {
        let kept = self.pin.window(self.picture).ok().filter(|_| self.pane.straightened())?;
        let center = (
            f64::from(kept.x) + f64::from(kept.width) / 2.0,
            f64::from(kept.y) + f64::from(kept.height) / 2.0,
        );
        Some(self.pin.tilt(self.picture).to_stored(center))
    }

    /// The picture held from when the angle was `angle`: its whole canvas
    /// where the pane straightens, else [`Self::held`].
    pub fn held_at(&self, angle: f64) -> Drawn {
        if self.pane.straightened() { self.canvas_at(angle) } else { self.held() }
    }

    /// The whole canvas at `angle`, turned and flipped as this one is.
    fn canvas_at(&self, angle: f64) -> Drawn {
        Reframe { angle, ..self.reframe }.drawn_canvas(self.picture)
    }

    /// The part of a held picture shown through the rectangle from `from`
    /// to `to` of it, in its canvas's pixels, neither turned nor flipped:
    /// what the app tells Adjust's session with `held`, the angle it was
    /// drawn at. `None` when none of it is shown.
    pub fn visible_on(&self, held: f64, from: (f64, f64), to: (f64, f64)) -> Option<Region> {
        let canvas = self.held_at(held);
        span(canvas.rect(), canvas.to_canvas(from), canvas.to_canvas(to))
    }

    /// The part of this canvas that lies over `part` of the canvas at
    /// angle `held` ([`Self::offset_on`]), neither turned nor flipped: what
    /// the preview draws. `None` when none does.
    pub fn over(&self, held: f64, part: Region) -> Option<Region> {
        let Some(pivot) = self.pivot().filter(|_| held != self.reframe.angle) else {
            return Some(part);
        };
        let (at, on) = (
            self.reframe.tilt(self.picture).to_canvas(pivot),
            Reframe { angle: held, ..self.reframe }.tilt(self.picture).to_canvas(pivot),
        );
        let (x, y) = (f64::from(part.x) + at.0 - on.0, f64::from(part.y) + at.1 - on.1);
        let to = (x + f64::from(part.width), y + f64::from(part.height));
        span(self.held().rect(), (x, y), to)
    }

    /// The stored pixel under shown point `p`, if `p` is on the picture.
    pub fn stored_pixel(&self, p: (f64, f64)) -> Option<(u32, u32)> {
        self.pixel_of(self.drawn(), p)
    }

    /// The stored pixel seen at point `p` of a picture held from when the
    /// angle was `held`, its whole canvas: what a pointer is over, even
    /// when the angle has moved on. `None` off the picture.
    pub fn stored_pixel_on(&self, held: f64, p: (f64, f64)) -> Option<(u32, u32)> {
        self.pixel_of(self.held_at(held), p)
    }

    fn pixel_of(&self, drawn: Drawn, p: (f64, f64)) -> Option<(u32, u32)> {
        let size = drawn.size();
        let on = (0.0..f64::from(size.width)).contains(&p.0)
            && (0.0..f64::from(size.height)).contains(&p.1);
        if !on {
            return None;
        }
        let (x, y) = drawn.to_stored(p);
        let (x, y) = (x.floor(), y.floor());
        let inside = x >= 0.0
            && y >= 0.0
            && x < f64::from(self.picture.width)
            && y < f64::from(self.picture.height);
        inside.then_some((x as u32, y as u32))
    }

    /// The crop marked over the picture: its corners in shown coordinates,
    /// in order around it, tilted at an angle. `None` where it isn't
    /// marked or is the whole picture.
    pub fn crop_mark(&self) -> Option<[(f64, f64); 4]> {
        let crop = self.crop().filter(|_| self.pane.marks_crop())?;
        let tilt = self.reframe.tilt(self.picture);
        Some(corners(crop).map(|p| self.to_shown(tilt.to_stored(p))))
    }

    /// The frame with the largest share of the stored pixel under shown
    /// point `p` (Sharpest Frame), an index into `stack.paths`.
    pub fn frame_at(&self, stack: &CompletedStack, p: (f64, f64)) -> Option<usize> {
        let (x, y) = self.stored_pixel(p)?;
        stack.frame_at(x, y)
    }
}

/// The whole pixels of `canvas` between two of its points, if any.
fn span(canvas: Rect, a: (f64, f64), b: (f64, f64)) -> Option<Region> {
    let axis = |a: f64, b: f64, side: u32| {
        let lo = a.min(b).floor().clamp(0.0, f64::from(side));
        let hi = a.max(b).ceil().clamp(0.0, f64::from(side));
        (hi > lo).then_some((lo as u32, (hi - lo) as u32))
    };
    let (x, width) = axis(a.0, b.0, canvas.width)?;
    let (y, height) = axis(a.1, b.1, canvas.height)?;
    Some(Region { x, y, width, height })
}

/// `r`'s corners, clockwise from its top left.
fn corners(r: Rect) -> [(f64, f64); 4] {
    let (x0, y0) = (f64::from(r.x), f64::from(r.y));
    let (x1, y1) = (x0 + f64::from(r.width), y0 + f64::from(r.height));
    [(x0, y0), (x1, y0), (x1, y1), (x0, y1)]
}

/// Where a pane's picture sits on screen: screen pixels per shown pixel,
/// and the screen point of the picture's top left.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Placement {
    pub zoom: f64,
    pub origin: (f64, f64),
}

impl Placement {
    /// The shown point under screen point `s`.
    pub fn shown_at(&self, s: (f64, f64)) -> (f64, f64) {
        ((s.0 - self.origin.0) / self.zoom, (s.1 - self.origin.1) / self.zoom)
    }

    /// The placement of `to` at the same zoom that keeps the stored point
    /// under screen point `s` where `from` (this placement) had it: the
    /// switch between the reframed and the uncropped view.
    pub fn keeping(&self, from: &Framing, to: &Framing, s: (f64, f64)) -> Self {
        let stored = from.to_stored(self.shown_at(s));
        let (x, y) = to.to_shown(stored);
        Self { zoom: self.zoom, origin: (s.0 - x * self.zoom, s.1 - y * self.zoom) }
    }
}

#[cfg(test)]
mod tests {
    use deptheos_render::reframe::{Flip, Turn};

    use super::*;

    const PICTURE: Size = Size { width: 40, height: 30 };
    const CROP: Rect = Rect { x: 10, y: 5, width: 20, height: 12 };
    const TURNED: Reframe =
        Reframe { angle: 0.0, crop: Some(CROP), flip: Flip::Horizontal, turn: Turn::Quarter };

    #[test]
    fn each_pane_draws_its_part_of_the_reframe() {
        let rows = [
            // pane, adjusted, size, crop marked, crop a window
            (Pane::Result, true, (12, 20), false, true),
            (Pane::Crop, true, (30, 40), false, true),
            (Pane::Uncropped, true, (30, 40), true, false),
            (Pane::Retouch, false, (30, 40), true, false),
            (Pane::Stored, false, (30, 40), false, false),
        ];
        for (pane, adjusted, (w, h), marked, window) in rows {
            let f = Framing::of(PICTURE, TURNED, pane);
            assert_eq!(pane.adjusted(), adjusted, "{pane:?}");
            assert_eq!(f.size(), Size { width: w, height: h }, "{pane:?}");
            assert_eq!(f.held().size(), Size { width: 30, height: 40 }, "{pane:?}");
            assert_eq!(f.crop_mark().is_some(), marked, "{pane:?}");
            assert_eq!(f.window().is_some(), window, "{pane:?}");
        }
        let window = Framing::of(PICTURE, TURNED, Pane::Result).window().unwrap();
        assert_eq!((window.width, window.height), (12, 20), "turned a quarter");
        let whole = Framing::of(PICTURE, TURNED.oriented(), Pane::Crop);
        assert_eq!((whole.window(), whole.crop_mark()), (None, None));
    }

    /// Whatever angle a picture was drawn at, the pane shows the same size
    /// of it, with the stored point under the crop's center in one place.
    #[test]
    fn a_pane_shows_a_part_of_a_picture_of_any_angle() {
        let picture = Size { width: 400, height: 300 };
        let crop = Rect { x: 120, y: 100, width: 160, height: 100 };
        for (flip, turn) in [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)] {
            let level = Reframe { angle: 0.0, crop: Some(crop), flip, turn };
            let frame = crate::adjust::crop::CropFrame::of(picture, level);
            let now = frame.straightened(8.0).unwrap();
            for pane in [Pane::Result, Pane::Crop] {
                let f = Framing::of(picture, now, pane).pinned(now);
                let pivot = f.pivot().unwrap();
                let place = |angle: f64, canvas: f64| {
                    let part = f.part_of(angle, canvas);
                    let on = f.held_at(angle).to_drawn(pivot);
                    let size = (part.right - part.left, part.bottom - part.top);
                    [on.0 - part.left, on.1 - part.top, size.0, size.1]
                };
                for canvas in [0.0, 3.0] {
                    let here = place(now.angle, canvas);
                    for angle in [0.0, 3.0, -20.0] {
                        let there = place(angle, canvas);
                        let off = here.iter().zip(there).map(|(a, b)| (a - b).abs());
                        assert!(off.fold(0.0, f64::max) < 1e-9, "{pane:?}: {here:?}, {there:?}");
                    }
                }
            }
            for pane in [Pane::Result, Pane::Crop, Pane::Uncropped, Pane::Stored] {
                let f = Framing::of(picture, level, pane);
                let part = f.part_of(0.0, 0.0);
                let whole = f.held().size();
                let want = f.window().filter(|_| pane == Pane::Result).unwrap_or(Rect {
                    x: 0,
                    y: 0,
                    width: whole.width,
                    height: whole.height,
                });
                assert_eq!((part.left, part.top), (want.x.into(), want.y.into()), "{pane:?}");
                let size = (part.right - part.left, part.bottom - part.top);
                assert_eq!(size, (want.width.into(), want.height.into()), "{pane:?}");
            }
        }
    }

    #[test]
    fn a_point_is_the_same_on_pictures_of_two_angles() {
        let reframe = Reframe { angle: 12.0, ..TURNED.oriented() };
        let f = Framing::of(PICTURE, reframe, Pane::Result);
        let level = Framing::of(PICTURE, TURNED.oriented(), Pane::Uncropped);
        for p in [(3.0, 4.0), (15.5, 20.25)] {
            let on = f.same_point(0.0, 12.0, p);
            assert_eq!(f.same_point(0.0, 0.0, p), p);
            for (a, b) in
                [(f.same_point(12.0, 0.0, on), p), (f.held().to_stored(on), level.to_stored(p))]
            {
                assert!((a.0 - b.0).abs().max((a.1 - b.1).abs()) < 1e-9, "{a:?}, not {b:?}");
            }
        }
    }

    #[test]
    fn the_crop_mark_covers_the_crop_turned() {
        for angle in [0.0, 10.0] {
            let crop = Rect { x: 18, y: 14, width: 8, height: 6 };
            let reframe = Reframe { angle, crop: Some(crop), ..TURNED };
            for pane in [Pane::Uncropped, Pane::Retouch] {
                let f = Framing::of(PICTURE, reframe, pane);
                let mark = f.crop_mark().unwrap();
                for (at, corner) in mark.into_iter().zip(corners(crop)) {
                    let back = reframe.tilt(PICTURE).to_canvas(f.to_stored(at));
                    let off = (back.0 - corner.0).abs().max((back.1 - corner.1).abs());
                    assert!(off < 1e-9, "{pane:?} {angle}: {back:?}, not {corner:?}");
                }
            }
        }
        // At an angle with no crop, what is kept is marked.
        let tilted = Reframe { angle: 10.0, ..Reframe::NONE };
        assert!(Framing::of(PICTURE, tilted, Pane::Retouch).crop_mark().is_some());
    }

    const EVERY: [Pane; 5] =
        [Pane::Result, Pane::Crop, Pane::Uncropped, Pane::Retouch, Pane::Stored];

    /// Every flip and turn of `reframe`.
    fn oriented(reframe: Reframe) -> impl Iterator<Item = Reframe> {
        [Turn::None, Turn::Quarter, Turn::Half, Turn::ThreeQuarters].into_iter().flat_map(
            move |turn| {
                [Flip::None, Flip::Horizontal].map(|flip| Reframe { flip, turn, ..reframe })
            },
        )
    }

    const LARGE: Size = Size { width: 400, height: 300 };

    /// At an angle, every stored pixel shown on a pane maps back to itself
    /// from where it is shown, only the two straightened panes being
    /// tilted, the crop tool's corners empty.
    #[test]
    fn a_pointer_maps_back_at_an_angle_on_every_pane() {
        let crop = Some(Rect { x: 130, y: 140, width: 150, height: 90 });
        for (angle, crop) in [(-31.5, None), (7.25, None), (7.25, crop), (-31.5, crop)] {
            for reframe in oriented(Reframe { angle, crop, ..Reframe::NONE }) {
                reframe.window(LARGE).expect("on the picture");
                for pane in EVERY {
                    let f = Framing::of(LARGE, reframe, pane);
                    let size = f.size();
                    for (x, y) in [(0.02, 0.5), (0.5, 0.5), (0.3, 0.8), (0.97, 0.45)] {
                        let p = (
                            (f64::from(size.width) * x).floor() + 0.5,
                            (f64::from(size.height) * y).floor() + 0.5,
                        );
                        let stored = f.to_stored(p);
                        let back = f.to_shown(stored);
                        let off = (back.0 - p.0).abs().max((back.1 - p.1).abs());
                        assert!(off < 1e-9, "{pane:?} {reframe:?} {p:?}: {back:?}");
                        match f.stored_pixel(p) {
                            Some(pixel) => {
                                let floor = (stored.0.floor() as u32, stored.1.floor() as u32);
                                assert_eq!(pixel, floor, "{pane:?} {reframe:?}");
                            }
                            None => assert_eq!(pane, Pane::Crop, "{reframe:?} {p:?}"),
                        }
                    }
                    let corner = f.stored_pixel((0.5, 0.5));
                    assert_eq!(corner.is_none(), pane == Pane::Crop, "{pane:?} {reframe:?}");
                    let flat = Framing::of(LARGE, reframe.oriented(), pane);
                    if !pane.straightened() {
                        assert_eq!((f.size(), f.drawn()), (flat.size(), flat.drawn()));
                    }
                }
            }
        }
    }

    /// The result is its window on the canvas the crop tool shows whole.
    #[test]
    fn the_result_is_its_window_on_the_canvas() {
        for angle in [0.0, 12.0] {
            let crop = Some(Rect { x: 130, y: 120, width: 150, height: 90 });
            for reframe in oriented(Reframe { angle, crop, ..Reframe::NONE }) {
                let result = Framing::of(LARGE, reframe, Pane::Result);
                let tool = Framing::of(LARGE, reframe, Pane::Crop);
                let w = result.window().unwrap();
                assert_eq!(Some(w), tool.window());
                assert_eq!(result.held(), tool.held());
                assert_eq!(result.size(), Size { width: w.width, height: w.height });
                let p = (31.5, 17.25);
                let (a, b) = (
                    result.to_stored(p),
                    tool.to_stored((p.0 + f64::from(w.x), p.1 + f64::from(w.y))),
                );
                assert!((a.0 - b.0).abs().max((a.1 - b.1).abs()) < 1e-9, "{reframe:?}");
            }
        }
    }

    /// On a picture held from another angle, the stored point under the
    /// crop's center stays where it was, and what shows there maps onto
    /// the canvas.
    #[test]
    fn a_canvas_lies_on_one_held_from_another_angle_around_the_crop() {
        let crop = Rect { x: 170, y: 150, width: 100, height: 60 };
        for reframe in oriented(Reframe { angle: 9.0, crop: Some(crop), ..Reframe::NONE }) {
            let f = Framing::of(LARGE, reframe, Pane::Crop);
            assert_eq!(f.offset_on(9.0), (0.0, 0.0));
            let canvas = f.held().rect();
            let size = f.size();
            let all = (f64::from(size.width), f64::from(size.height));
            let whole = Region::whole(canvas.width, canvas.height);
            assert_eq!(f.visible_on(9.0, (-5.0, -5.0), (all.0 + 5.0, all.1)), Some(whole));
            assert_eq!(f.visible_on(9.0, (-5.0, 0.0), (-1.0, 4.0)), None);
            for held in [0.0, 4.0, -20.0] {
                let (dx, dy) = f.offset_on(held);
                let pivot = reframe.tilt(LARGE).to_stored((220.0, 180.0));
                let old =
                    Framing::of(LARGE, Reframe { angle: held, crop: None, ..reframe }, Pane::Crop);
                let (at, was) = (f.to_shown(pivot), old.to_shown(pivot));
                let off = (at.0 + dx - was.0).abs().max((at.1 + dy - was.1).abs());
                assert!(off < 1e-9, "{reframe:?} from {held}");
                // So does one drawn at neither angle.
                let (ax, ay) = f.offset_of(-13.0, held);
                let other = Reframe { angle: -13.0, crop: None, ..reframe };
                let other = Framing::of(LARGE, other, Pane::Crop).to_shown(pivot);
                let off = (other.0 + ax - was.0).abs().max((other.1 + ay - was.1).abs());
                assert!(off < 1e-9, "{reframe:?} at -13 from {held}");
                // A pointer is over what the held picture shows there.
                let seen = old.to_shown((200.5, 150.5));
                assert_eq!(f.stored_pixel_on(held, seen), Some((200, 150)), "{reframe:?} {held}");
                assert_eq!(f.stored_pixel_on(held, (0.5, -0.5)), None);
                // What a part of the screen shows of the held canvas is, on
                // this one, what lies over it.
                let (from, to) = ((120.0, 130.0), (240.0, 230.0));
                let part = old.visible_on(held, from, to).unwrap();
                assert_eq!(f.visible_on(held, from, to), Some(part), "the held canvas's");
                let over = f.over(held, part).unwrap();
                let shown = [from, to].map(|p| f.held().to_canvas((p.0 - dx, p.1 - dy)));
                let least = (shown[0].0.min(shown[1].0), shown[0].1.min(shown[1].1));
                let off = (f64::from(over.x) - least.0).abs();
                assert!(off.max((f64::from(over.y) - least.1).abs()) <= 2.0, "{over:?}");
                assert!(over.width.abs_diff(part.width) <= 1, "{over:?} {part:?}");
            }
            let part = Region { x: 3, y: 4, width: 50, height: 60 };
            assert_eq!(f.over(9.0, part), Some(part), "the same angle");
        }
        let stored = Framing::of(LARGE, Reframe { angle: 9.0, ..Reframe::NONE }, Pane::Stored);
        assert_eq!(stored.offset_on(0.0), (0.0, 0.0), "not straightened");
        // Pinned, the canvas stays still as the crop moves on it.
        let at = |x| Reframe {
            angle: 9.0,
            crop: Some(Rect { x, y: 150, width: 100, height: 60 }),
            ..Reframe::NONE
        };
        let framing = |x| Framing::of(LARGE, at(x), Pane::Crop);
        assert_ne!(framing(170).offset_on(0.0), framing(200).offset_on(0.0));
        let pinned = framing(200).pinned(at(170));
        assert_eq!(pinned.offset_on(0.0), framing(170).offset_on(0.0));
        let part = Region { x: 100, y: 100, width: 60, height: 60 };
        assert_eq!(pinned.over(0.0, part), framing(170).over(0.0, part));
        assert_eq!(framing(200).pinned(at(100_000)), framing(200), "not on the picture");
    }

    #[test]
    fn a_pointer_maps_back_to_its_stored_pixel() {
        for pane in EVERY {
            let f = Framing::of(PICTURE, TURNED, pane);
            let size = f.size();
            for y in 0..size.height {
                for x in 0..size.width {
                    let p = (f64::from(x) + 0.5, f64::from(y) + 0.5);
                    let (sx, sy) = f.stored_pixel(p).unwrap();
                    let back = f.to_shown((f64::from(sx) + 0.5, f64::from(sy) + 0.5));
                    assert_eq!(back, p, "{pane:?} at {p:?}");
                }
            }
            assert_eq!(f.stored_pixel((-0.5, 0.0)), None);
            assert_eq!(f.stored_pixel((f64::from(size.width), 0.0)), None);
        }
        // Turned a quarter clockwise, the result's top left is the flipped
        // crop's bottom left: the crop's bottom right.
        let f = Framing::of(PICTURE, TURNED, Pane::Result);
        assert_eq!(f.stored_pixel((0.5, 0.5)), Some((29, 16)));
    }

    #[test]
    fn sharpest_frame_picks_the_frame_under_a_turned_flipped_pointer() {
        // A 4 × 2 map: frame 0 on the left column, frame 1 elsewhere.
        let mut stack = CompletedStack::srgb(
            4,
            2,
            vec![0; 4 * 2 * 3],
            ["a.png", "b.png"].map(std::path::PathBuf::from).to_vec(),
        );
        let map = vec![0, 65535, 65535, 65535, 0, 65535, 65535, 65535];
        stack.frame_map = Some(crate::Gray16Image::from_raw(4, 2, map).unwrap());
        let picture = Size { width: 4, height: 2 };
        let reframe =
            Reframe { angle: 0.0, crop: None, flip: Flip::Horizontal, turn: Turn::Quarter };
        let f = Framing::of(picture, reframe, Pane::Result);
        assert_eq!(f.size(), Size { width: 2, height: 4 });
        // Flipped, the left column is on the right; turned a quarter
        // clockwise, the right column is the bottom row.
        for x in 0..2 {
            let bottom = (f64::from(x) + 0.5, 3.5);
            assert_eq!(f.frame_at(&stack, bottom), Some(0), "bottom row, x {x}");
            let top = (f64::from(x) + 0.5, 0.5);
            assert_eq!(f.frame_at(&stack, top), Some(1), "top row, x {x}");
        }
        assert_eq!(f.frame_at(&stack, (2.5, 0.5)), None, "off the picture");
    }

    #[test]
    fn switching_views_keeps_the_stored_point_under_the_pointer() {
        let reframed = Framing::of(PICTURE, TURNED, Pane::Result);
        let uncropped = Framing::of(PICTURE, TURNED, Pane::Uncropped);
        let start = Placement { zoom: 3.0, origin: (100.0, 50.0) };
        for s in [(100.0, 50.0), (130.5, 91.25), (160.0, 110.0)] {
            let stored = reframed.to_stored(start.shown_at(s));
            let there = start.keeping(&reframed, &uncropped, s);
            assert_eq!(there.zoom, 3.0);
            let after = uncropped.to_stored(there.shown_at(s));
            assert!((after.0 - stored.0).abs() < 1e-9 && (after.1 - stored.1).abs() < 1e-9);
            // And back again lands where it started.
            let back = there.keeping(&uncropped, &reframed, s);
            assert!((back.origin.0 - start.origin.0).abs() < 1e-9);
            assert!((back.origin.1 - start.origin.1).abs() < 1e-9);
        }
    }

    #[test]
    fn a_crop_outside_the_picture_shows_uncropped() {
        let outside = Reframe { crop: Some(Rect { x: 30, y: 0, width: 20, height: 10 }), ..TURNED };
        let f = Framing::of(PICTURE, outside, Pane::Result);
        assert_eq!(f.size(), Size { width: 30, height: 40 });
        assert_eq!(f.crop_mark(), None);
    }
}

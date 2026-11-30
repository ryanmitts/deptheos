//! The render's reframe in the viewer (ADR-149): every picture comes
//! turned and flipped from the engine, and straightened by the angle it
//! says, which places it; the result's crop is a window over its canvas,
//! the crop is marked where the pane marks it, and pointers map back to
//! stored pixels through `Framing`.

use deptheos_app::adjust::preview::Region;
use deptheos_app::engine::orient::Orient;
use deptheos_app::reframe::{Reframe, Size};
use deptheos_app::view::Pane;
use deptheos_app::view::framing::{Framing, Placement};
use gpui::{Bounds, Context, Pixels, Point, point, px};

use super::{Level, MapPicture, Shown, Viewer};
use crate::adjust::FlatShows;

/// How the pictures held are framed, as last laid out. Each is placed by
/// the angle it was drawn at, whatever the reframe's is now.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub(super) struct Framed {
    /// The main picture's size: the canvas of its angle, turned.
    pub(super) shown: (u32, u32),
    /// The angle the main picture was drawn at.
    pub(super) angle: f64,
    /// The pane's framing under the reframe now, while the main picture is
    /// of the render's stored picture turned as it says.
    pub(super) framing: Option<Framing>,
    /// What the view lays out: the framing, but in the crop tool a whole
    /// canvas, which stays as it is through a drag.
    view: Option<Framing>,
    /// Where the main picture lies on what the view lays out; `None` when
    /// it is all of it.
    pub(super) window: Option<Window>,
}

/// The main picture on the image the view lays out, in its pixels.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct Window {
    /// The image's size.
    pub(super) size: (u32, u32),
    /// Where the main picture's top left lies on it.
    pub(super) at: (f64, f64),
    /// Nothing is drawn outside the image: it is the result's crop.
    pub(super) clips: bool,
}

impl Framed {
    /// Where the canvas of a picture drawn at `angle` lies on the main
    /// picture.
    pub(super) fn offset_of(&self, angle: f64) -> (f64, f64) {
        self.framing.map_or((0.0, 0.0), |f| f.offset_of(angle, self.angle))
    }
}

impl Viewer {
    /// The render shown is `picture` stored pixels under `reframe`; the
    /// pictures handed after are turned and flipped as it says.
    pub fn set_reframe(&mut self, picture: Option<Size>, reframe: Reframe, cx: &mut Context<Self>) {
        self.set_pinned(picture, reframe, reframe, cx);
    }

    fn set_pinned(
        &mut self,
        picture: Option<Size>,
        reframe: Reframe,
        pin: Reframe,
        cx: &mut Context<Self>,
    ) {
        let (reframe, pin) = picture.map_or((Reframe::NONE, Reframe::NONE), |_| (reframe, pin));
        if (self.picture, self.reframe, self.pin) != (picture, reframe, pin) {
            tracing::debug!("viewer reframe: {reframe:?} of {picture:?}");
            let size = picture.unwrap_or(Size { width: 1, height: 1 });
            let turned = Orient::of(self.reframe, size) != Orient::of(reframe, size);
            (self.picture, self.reframe, self.pin) = (picture, reframe, pin);
            if turned {
                self.end_crop_drag(cx);
                self.turned(cx);
            }
            cx.notify();
        }
    }

    /// The render shown, now under `reframe` (Adjust's value), its canvas
    /// kept in place by `pin` (`Status::pin`).
    pub fn reframe_shown(&mut self, reframe: Reframe, pin: Reframe, cx: &mut Context<Self>) {
        self.set_pinned(self.picture, reframe, pin, cx);
    }

    /// The render shown as `pane` shows it, if it is known.
    pub(super) fn framing_in(&self, pane: Pane) -> Option<Framing> {
        Some(Framing::of(self.picture?, self.reframe, pane).pinned(self.pin))
    }

    /// Whether a picture `shown` large, drawn at `angle`, is one `f`'s pane
    /// draws from.
    pub(super) fn holds(f: &Framing, shown: (u32, u32), angle: f64) -> bool {
        let s = f.held_at(angle).size();
        (s.width, s.height) == shown
    }

    /// The stored size of the render shown.
    pub fn picture(&self) -> Option<Size> {
        self.picture
    }

    /// How loads turn and flip what they make, as the render shown is.
    pub(super) fn orient(&self) -> Orient {
        match self.picture {
            Some(picture) => Orient::of(self.reframe, picture),
            None => Orient::of(Reframe::NONE, Size { width: 1, height: 1 }),
        }
    }

    /// Frame the main picture, `shown` large and drawn at `angle`, and
    /// return the size of the image the view lays out: the view keeps the
    /// stored point at its center when only the framing changed, and stays
    /// when the crop tool's canvas is of another angle.
    pub(super) fn frame(&mut self, shown: (u32, u32), angle: f64) -> (u32, u32) {
        let pane = match self.state.pane() {
            // The result straightened, until what the pane shows is made.
            pane if angle != 0.0 && !pane.straightened() => Pane::Result,
            pane => pane,
        };
        let framing = self.framing_in(pane).filter(|f| Self::holds(f, shown, angle));
        let from = self.framed;
        let view = framing.map(|f| match f.pane() {
            Pane::Crop => {
                // A picture landing in a drag doesn't move what is under it.
                let kept = from.view.filter(|v| v.pane() == Pane::Crop && self.gesture.crops());
                let angle = kept.map_or(angle, |v| v.reframe().angle);
                let whole = Reframe { angle, crop: None, ..f.reframe() };
                Framing::of(f.picture(), whole, Pane::Crop)
            }
            pane => Framing::of(f.picture(), f.reframe(), pane),
        });
        let window = framing.zip(view).and_then(|(f, view)| match f.pane() {
            Pane::Result => {
                let on = f.offset_of(angle, f.reframe().angle);
                let size = f.size();
                let crop = f.window().map_or((0.0, 0.0), |w| (f64::from(w.x), f64::from(w.y)));
                let moved = f.window().is_some() || f.reframe().angle != angle;
                let at = (on.0 - crop.0, on.1 - crop.1);
                moved.then_some(Window { size: (size.width, size.height), at, clips: true })
            }
            Pane::Crop if view.reframe().angle != angle => {
                let size = view.size();
                let at = f.offset_of(angle, view.reframe().angle);
                Some(Window { size: (size.width, size.height), at, clips: false })
            }
            _ => None,
        });
        let to = window.map_or(shown, |w| w.size);
        self.framed = Framed { shown, angle, framing, view, window };
        let place = &mut self.view;
        if from.view == view && (place.image_w, place.image_h) == to {
            return to;
        }
        match (from.view, view) {
            (Some(a), Some(b)) if a.picture() == b.picture() && !place.is_fitted() => {
                let turned = |f: &Framing| (f.reframe().flip, f.reframe().turn);
                let both = a.pane() == Pane::Crop && b.pane() == Pane::Crop;
                let (x, y) = match framing {
                    Some(f) if both && turned(&a) == turned(&b) => {
                        let on = f.offset_of(b.reframe().angle, a.reframe().angle);
                        let (x, y) = (place.transform.x as f64, place.transform.y as f64);
                        (x - on.0, y - on.1)
                    }
                    _ => {
                        let s = place.transform.scale as f64;
                        let c = place.pane_center();
                        let at = Placement {
                            zoom: s,
                            origin: (-place.transform.x as f64 * s, -place.transform.y as f64 * s),
                        };
                        let kept = at.keeping(&a, &b, (c.0 as f64, c.1 as f64));
                        (-kept.origin.0 / s, -kept.origin.1 / s)
                    }
                };
                place.place(to.0, to.1, x as f32, y as f32);
            }
            _ => place.set_image_size(to.0, to.1),
        }
        to
    }

    /// The corners of the crop marked over a pane whose whole picture lies
    /// at `rect`.
    pub(super) fn crop_mark(&self, rect: Bounds<Pixels>) -> Option<[Point<Pixels>; 4]> {
        let mark = self.framed.framing?.crop_mark()?;
        let per = self.per_pixel(rect);
        Some(mark.map(|(x, y)| {
            point(rect.origin.x + px(x as f32 * per), rect.origin.y + px(y as f32 * per))
        }))
    }

    /// Logical pixels per shown pixel of a whole picture at `rect`.
    pub(super) fn per_pixel(&self, rect: Bounds<Pixels>) -> f32 {
        f32::from(rect.size.width) / self.framed.shown.0.max(1) as f32
    }

    /// The picture seen at point `p` of the main picture, Adjust's preview
    /// where it covers it: its angle, and the point on its canvas.
    fn seen_at(&self, p: (f32, f32)) -> (f64, (f64, f64)) {
        let p = (f64::from(p.0), f64::from(p.1));
        if let Some(flat) = self.flat().filter(|f| f.shows == FlatShows::Preview) {
            let on = self.framed.offset_of(flat.angle);
            let (x, y) = (p.0 - on.0, p.1 - on.1);
            let Region { x: left, y: top, width, height } = flat.covers;
            let within = |v: f64, from: u32, side: u32| {
                (f64::from(from)..f64::from(from) + f64::from(side)).contains(&v)
            };
            if within(x, left, width) && within(y, top, height) {
                return (flat.angle, (x, y));
            }
        }
        (self.framed.angle, p)
    }

    /// The stored point under point `p` of the main picture.
    pub(super) fn to_stored(&self, p: (f32, f32)) -> (f32, f32) {
        match self.framed.framing {
            Some(f) => {
                let (angle, at) = self.seen_at(p);
                let (x, y) = f.held_at(angle).to_stored(at);
                (x as f32, y as f32)
            }
            None => p,
        }
    }

    /// The stored pixel under point `p` of the main picture, if on it.
    pub(super) fn stored_pixel(&self, p: (f32, f32)) -> Option<(u32, u32)> {
        match self.framed.framing {
            Some(f) => {
                let (angle, at) = self.seen_at(p);
                f.stored_pixel_on(angle, at)
            }
            None => {
                let (w, h) = self.framed.shown;
                ((0.0..w as f32).contains(&p.0) && (0.0..h as f32).contains(&p.1))
                    .then_some((p.0 as u32, p.1 as u32))
            }
        }
    }

    /// The turn or flip changed: what was turned the old way goes, made
    /// again the new way (the result comes from the app).
    fn turned(&mut self, cx: &mut Context<Self>) {
        self.atlas.replace(&mut self.lit_map, None);
        self.set_level(Level::Off);
        self.sync_level(cx);
        if let MapPicture::Held(_, Some(stack)) = &self.map {
            let stack = stack.clone();
            self.set_map(MapPicture::Off(stack));
        }
        self.make_map(cx);
        match self.shown.clone() {
            Some(Shown { file, name, source, labels }) => {
                self.load(file, &name, source, labels, cx)
            }
            None => self.drop_compare(),
        }
    }

    /// Region `r` of the main picture on its canvas, neither turned nor
    /// flipped.
    pub(super) fn canvas_region(&self, r: Region) -> Option<Region> {
        let from = (f64::from(r.x), f64::from(r.y));
        let to = (from.0 + f64::from(r.width), from.1 + f64::from(r.height));
        self.framed.framing?.visible_on(self.framed.angle, from, to)
    }

    /// The reframe of the render shown.
    #[cfg(test)]
    pub fn reframe_of_shown(&self) -> Reframe {
        self.reframe
    }

    /// The size of the pictures held, as last laid out.
    #[cfg(test)]
    pub fn image_shown(&self) -> (u32, u32) {
        self.framed.shown
    }

    /// The angles the main picture, as last laid out, and the preview over
    /// it were drawn at.
    #[cfg(test)]
    pub fn drawn_at(&self) -> (f64, Option<f64>) {
        let preview = self.flat().filter(|f| f.shows == FlatShows::Preview);
        (self.framed.angle, preview.map(|f| f.angle))
    }

    /// The stored pixel under window point `p`.
    #[cfg(test)]
    pub fn pixel_under(&self, p: Point<Pixels>) -> Option<(u32, u32)> {
        self.stored_pixel(self.image_point(p)?)
    }

    /// Whether the crop is marked, as last laid out.
    #[cfg(test)]
    pub fn crop_marked(&self) -> bool {
        self.framed.framing.and_then(|f| f.crop_mark()).is_some()
    }

    /// The result's crop drawn as a window, as last laid out.
    #[cfg(test)]
    pub fn crop_window(&self) -> Option<deptheos_app::reframe::Rect> {
        let Window { size: (width, height), at, .. } = self.framed.window.filter(|w| w.clips)?;
        let (x, y) = (-at.0 as u32, -at.1 as u32);
        Some(deptheos_app::reframe::Rect { x, y, width, height })
    }

    /// What the view's pane shows of the render.
    #[cfg(test)]
    pub fn pane(&self) -> deptheos_app::view::Pane {
        self.state.pane()
    }
}

//! The crop tool's geometry for the app (`deptheos_app::adjust::crop`,
//! ADR-136): the crop over the uncropped picture as shown, its handles, a
//! drag under an aspect, and the reframe stored from it, plus the turns
//! and flips as shown. The app only draws what these say.

use std::sync::Arc;

use deptheos_app::adjust::crop::{self, Area, Guide};
use deptheos_render::Reframe;
use deptheos_render::reframe::Size;

use crate::PicturePoint;

/// The crop's shape (`deptheos_app::adjust::crop::Aspect`).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CropAspect {
    Free,
    /// The picture's own, as shown.
    Original,
    /// `width`:`height`, as shown.
    Ratio {
        width: u32,
        height: u32,
    },
    /// A typed ratio as shown ([`crop_aspect_parse`]), its sides in
    /// thousandths.
    Custom {
        width: u32,
        height: u32,
    },
}

/// A ratio's sides as text: "2.39" and "1".
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CropAspectSides {
    pub width: String,
    pub height: String,
}

/// The lines drawn over the crop (`deptheos_app::adjust::crop::Guide`).
#[uniffi::remote(Enum)]
pub enum Guide {
    Thirds,
    Grid,
    Golden,
    Diagonal,
}

/// One straight line of a guide, in shown pixels.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct CropLine {
    pub x0: f64,
    pub y0: f64,
    pub x1: f64,
    pub y1: f64,
}

impl From<CropAspect> for crop::Aspect {
    fn from(a: CropAspect) -> Self {
        match a {
            CropAspect::Free => Self::Free,
            CropAspect::Original => Self::Original,
            CropAspect::Ratio { width, height } => Self::Ratio(width, height),
            CropAspect::Custom { width, height } => Self::Custom(width, height),
        }
    }
}

impl From<crop::Aspect> for CropAspect {
    fn from(a: crop::Aspect) -> Self {
        match a {
            crop::Aspect::Free => Self::Free,
            crop::Aspect::Original => Self::Original,
            crop::Aspect::Ratio(width, height) => Self::Ratio { width, height },
            crop::Aspect::Custom(width, height) => Self::Custom { width, height },
        }
    }
}

/// What a press on the crop holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CropHandle {
    TopLeft,
    Top,
    TopRight,
    Right,
    BottomRight,
    Bottom,
    BottomLeft,
    Left,
    /// Inside: the crop moves.
    Inside,
}

impl From<crop::Handle> for CropHandle {
    fn from(h: crop::Handle) -> Self {
        match h {
            crop::Handle::TopLeft => Self::TopLeft,
            crop::Handle::Top => Self::Top,
            crop::Handle::TopRight => Self::TopRight,
            crop::Handle::Right => Self::Right,
            crop::Handle::BottomRight => Self::BottomRight,
            crop::Handle::Bottom => Self::Bottom,
            crop::Handle::BottomLeft => Self::BottomLeft,
            crop::Handle::Left => Self::Left,
            crop::Handle::Inside => Self::Inside,
        }
    }
}

impl From<CropHandle> for crop::Handle {
    fn from(h: CropHandle) -> Self {
        match h {
            CropHandle::TopLeft => Self::TopLeft,
            CropHandle::Top => Self::Top,
            CropHandle::TopRight => Self::TopRight,
            CropHandle::Right => Self::Right,
            CropHandle::BottomRight => Self::BottomRight,
            CropHandle::Bottom => Self::Bottom,
            CropHandle::BottomLeft => Self::BottomLeft,
            CropHandle::Left => Self::Left,
            CropHandle::Inside => Self::Inside,
        }
    }
}

/// A rectangle on the canvas as shown, in its pixels.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct CropArea {
    pub left: f64,
    pub top: f64,
    pub right: f64,
    pub bottom: f64,
}

impl From<Area> for CropArea {
    fn from(a: Area) -> Self {
        Self { left: a.left, top: a.top, right: a.right, bottom: a.bottom }
    }
}

impl From<CropArea> for Area {
    fn from(a: CropArea) -> Self {
        Self { left: a.left, top: a.top, right: a.right, bottom: a.bottom }
    }
}

/// The crop tool's picture: the canvas of a stored picture under a
/// reframe, turned and flipped, uncropped (`deptheos_app::adjust::crop::CropFrame`).
#[derive(uniffi::Object)]
pub struct CropFrame {
    frame: crop::CropFrame,
}

#[uniffi::export]
impl CropFrame {
    /// A `width` × `height` stored picture under `reframe`.
    #[uniffi::constructor]
    pub fn new(width: u32, height: u32, reframe: Reframe) -> Arc<Self> {
        Arc::new(Self { frame: crop::CropFrame::of(Size { width, height }, reframe) })
    }

    /// The crop as drawn: the whole picture when there is none.
    pub fn area(&self) -> CropArea {
        self.frame.area().into()
    }

    /// The picture's four corners as shown, in order around it: past
    /// them, at an angle, the canvas is empty.
    pub fn picture_corners(&self) -> Vec<PicturePoint> {
        self.frame.picture_corners().map(|(x, y)| PicturePoint { x, y }).to_vec()
    }

    /// The handle under `x`, `y` within `reach` shown pixels, if any.
    pub fn handle_at(&self, area: CropArea, x: f64, y: f64, reach: f64) -> Option<CropHandle> {
        self.frame.handle_at(area.into(), (x, y), reach).map(Into::into)
    }

    /// `from` with `handle` moved by `dx`, `dy` shown pixels under `aspect`.
    pub fn drag(
        &self,
        from: CropArea,
        handle: CropHandle,
        dx: f64,
        dy: f64,
        aspect: CropAspect,
    ) -> CropArea {
        self.frame.drag(from.into(), handle.into(), (dx, dy), aspect.into()).into()
    }

    /// The largest of `aspect`'s shape inside `area`, centered.
    pub fn shaped(&self, area: CropArea, aspect: CropAspect) -> CropArea {
        self.frame.shaped(area.into(), aspect.into()).into()
    }

    /// The frame's reframe, as a change of angle began, at `angle` degrees
    /// as shown, its crop kept on the picture; `None` when none fits.
    pub fn straightened(&self, angle: f64) -> Option<Reframe> {
        self.frame.straightened(angle)
    }

    /// [`Self::straightened`] by a drag outside the crop, as the pointer
    /// goes around its center: `from` and `to` are how far it was and is
    /// from the center of the crop drawn then, in shown pixels.
    pub fn rotated(&self, from: PicturePoint, to: PicturePoint) -> Option<Reframe> {
        let area = self.frame.area();
        let (x, y) = ((area.left + area.right) / 2.0, (area.top + area.bottom) / 2.0);
        self.frame.rotated((x + from.x, y + from.y), (x + to.x, y + to.y))
    }

    /// The reframe that keeps `area`.
    pub fn reframed(&self, area: CropArea) -> Reframe {
        self.frame.reframed(area.into())
    }
}

/// The aspects Crop offers, in order.
#[uniffi::export]
pub fn crop_aspects() -> Vec<CropAspect> {
    crop::Aspect::CHOICES.iter().map(|&a| a.into()).collect()
}

/// The same shape turned: 4:5 is 5:4.
#[uniffi::export]
pub fn crop_aspect_turned(aspect: CropAspect) -> CropAspect {
    crop::Aspect::from(aspect).turned().into()
}

/// The aspect Crop opens on: free over a crop already made, the picture's
/// own over none.
#[uniffi::export]
pub fn crop_aspect_opening(reframe: Reframe) -> CropAspect {
    if reframe.crop.is_some() { CropAspect::Free } else { CropAspect::Original }
}

/// Whether swapping width and height changes `aspect`: a ratio not square.
#[uniffi::export]
pub fn crop_aspect_swaps(aspect: CropAspect) -> bool {
    crop::Aspect::from(aspect).swaps()
}

/// The ratio typed as "W:H"; `None` for one Crop can't take.
#[uniffi::export]
pub fn crop_aspect_parse(text: String) -> Option<CropAspect> {
    crop::Aspect::parse(&text).map(Into::into)
}

/// A ratio's sides as text; `None` for Free and Original.
#[uniffi::export]
pub fn crop_aspect_sides(aspect: CropAspect) -> Option<CropAspectSides> {
    let (width, height) = crop::Aspect::from(aspect).sides()?;
    Some(CropAspectSides { width, height })
}

/// The guides Crop offers, in order.
#[uniffi::export]
pub fn crop_guides() -> Vec<Guide> {
    Guide::ALL.to_vec()
}

/// What the app stores `guide` as, the desktop's key: never changes.
#[uniffi::export]
pub fn crop_guide_key(guide: Guide) -> String {
    guide.key().into()
}

/// The guide stored as `key`, if there is one.
#[uniffi::export]
pub fn crop_guide_from_key(key: String) -> Option<Guide> {
    Guide::from_key(&key)
}

/// `guide`'s lines over `area`.
#[uniffi::export]
pub fn crop_guide_lines(guide: Guide, area: CropArea) -> Vec<CropLine> {
    let line = |l: crop::Line| CropLine { x0: l.from.0, y0: l.from.1, x1: l.to.0, y1: l.to.1 };
    guide.lines(area.into()).into_iter().map(line).collect()
}

/// `reframe` turned a quarter as shown, right (clockwise) or left.
#[uniffi::export]
pub fn reframe_turned(reframe: Reframe, right: bool) -> Reframe {
    if right { reframe.turned_right() } else { reframe.turned_left() }
}

/// `reframe` mirrored as shown, top to bottom or left to right.
#[uniffi::export]
pub fn reframe_flipped(reframe: Reframe, vertical: bool) -> Reframe {
    if vertical { reframe.flipped_vertically() } else { reframe.flipped_horizontally() }
}

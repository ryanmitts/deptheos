//! The reframe: the stored picture turned by an angle onto a canvas that
//! holds it ([`Tilt`]), a rectangle of that canvas, then a flip and a
//! quarter-turn (on screen it is Crop). At angle 0 the canvas is the
//! stored picture and nothing is resampled. Paint, the frame map and
//! compares stay in stored coordinates; this maps between the two.

/// A picture's size in pixels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Size {
    pub width: u32,
    pub height: u32,
}

/// A rectangle of the canvas (at angle 0 the stored picture), in pixels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Rect {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

/// Quarter-turns clockwise, after the flip.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Turn {
    #[default]
    None,
    Quarter,
    Half,
    ThreeQuarters,
}

/// A mirror left to right, before the turn. A flip top to bottom is this
/// and a half turn.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Flip {
    #[default]
    None,
    Horizontal,
}

/// The largest angle either way, in degrees.
pub const MAX_ANGLE: f64 = 45.0;

/// A render's reframe.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Reframe {
    /// Degrees the stored picture is turned clockwise, before the flip:
    /// -[`MAX_ANGLE`] to [`MAX_ANGLE`].
    pub angle: f64,
    /// The rectangle of the canvas kept; `None` keeps the whole picture,
    /// or at an angle [`Tilt::largest`].
    pub crop: Option<Rect>,
    pub flip: Flip,
    pub turn: Turn,
}

/// A crop that isn't inside the picture at its angle, or an angle out of
/// range.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct OutsidePicture {
    pub crop: Rect,
    pub picture: Size,
    pub angle: f64,
}

/// How far outside the picture a crop's corner may come out, in pixels:
/// the mapping's rounding.
const SLACK: f64 = 1e-6;

/// A stored picture turned clockwise about its center, onto the smallest
/// whole-pixel canvas that holds it, the two centers together.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Tilt {
    picture: Size,
    angle: f64,
    sin: f64,
    cos: f64,
}

impl Tilt {
    /// `picture` turned `angle` degrees.
    pub fn of(picture: Size, angle: f64) -> Self {
        let (sin, cos) = if angle == 0.0 { (0.0, 1.0) } else { angle.to_radians().sin_cos() };
        Self { picture, angle, sin, cos }
    }

    /// The stored picture's size.
    pub fn picture(&self) -> Size {
        self.picture
    }

    /// The sides of the box around a `w`×`h` rectangle turned: the same
    /// turned either way, so also of a canvas rectangle on the picture.
    pub fn extent(&self, w: f64, h: f64) -> (f64, f64) {
        let (s, c) = (self.sin.abs(), self.cos);
        (w * c + h * s, w * s + h * c)
    }

    /// The canvas's size: the picture's own at angle 0.
    pub fn canvas(&self) -> Size {
        let (w, h) = self.extent(f64::from(self.picture.width), f64::from(self.picture.height));
        let whole = |v: f64| (v - SLACK).ceil() as u32;
        Size { width: whole(w), height: whole(h) }
    }

    fn centers(&self) -> ((f64, f64), (f64, f64)) {
        let half = |s: Size| (f64::from(s.width) / 2.0, f64::from(s.height) / 2.0);
        (half(self.picture), half(self.canvas()))
    }

    /// The stored point under canvas point `p`, both continuous.
    pub fn to_stored(&self, p: (f64, f64)) -> (f64, f64) {
        if self.angle == 0.0 {
            return p;
        }
        let (stored, canvas) = self.centers();
        let (x, y) = (p.0 - canvas.0, p.1 - canvas.1);
        (stored.0 + x * self.cos + y * self.sin, stored.1 - x * self.sin + y * self.cos)
    }

    /// The canvas point over stored point `p`: the inverse of
    /// [`Self::to_stored`].
    pub fn to_canvas(&self, p: (f64, f64)) -> (f64, f64) {
        if self.angle == 0.0 {
            return p;
        }
        let (stored, canvas) = self.centers();
        let (x, y) = (p.0 - stored.0, p.1 - stored.1);
        (canvas.0 + x * self.cos - y * self.sin, canvas.1 + x * self.sin + y * self.cos)
    }

    /// Whether all four corners of the canvas rectangle from `(x0, y0)` to
    /// `(x1, y1)` are on the picture.
    pub fn holds(&self, (x0, y0): (f64, f64), (x1, y1): (f64, f64)) -> bool {
        let (w, h) = (f64::from(self.picture.width), f64::from(self.picture.height));
        [(x0, y0), (x1, y0), (x1, y1), (x0, y1)].into_iter().all(|corner| {
            let (x, y) = self.to_stored(corner);
            (-SLACK..=w + SLACK).contains(&x) && (-SLACK..=h + SLACK).contains(&y)
        })
    }

    /// Whether `crop` has pixels, all of them on the picture.
    pub fn holds_crop(&self, crop: Rect) -> bool {
        let (x, y) = (f64::from(crop.x), f64::from(crop.y));
        crop.width > 0
            && crop.height > 0
            && self.holds((x, y), (x + f64::from(crop.width), y + f64::from(crop.height)))
    }

    /// The largest rectangle of the picture's own shape centered on the
    /// canvas and on the picture: the whole picture at angle 0.
    pub fn largest(&self) -> Rect {
        let canvas = self.canvas();
        let (w, h) = (f64::from(self.picture.width), f64::from(self.picture.height));
        let (ew, eh) = self.extent(w, h);
        let scale = (w / ew).min(h / eh);
        // Whole pixels inward, by an even number from the canvas's so that
        // it stays centered.
        let side = |v: f64, canvas: u32| {
            let side = ((v * scale + SLACK).floor() as u32).min(canvas);
            side - (canvas - side) % 2 * u32::from(side > 0)
        };
        let (width, height) = (side(w, canvas.width), side(h, canvas.height));
        Rect { x: (canvas.width - width) / 2, y: (canvas.height - height) / 2, width, height }
    }

    /// The smallest whole-pixel rectangle of the stored picture that holds
    /// `crop`.
    pub fn stored_bounds(&self, crop: Rect) -> Rect {
        let (x0, y0) = (f64::from(crop.x), f64::from(crop.y));
        let (x1, y1) = (x0 + f64::from(crop.width), y0 + f64::from(crop.height));
        let corners = [(x0, y0), (x1, y0), (x1, y1), (x0, y1)].map(|p| self.to_stored(p));
        let span = |of: fn((f64, f64)) -> f64, side: u32| {
            let lo = corners.iter().map(|&p| of(p)).fold(f64::INFINITY, f64::min);
            let hi = corners.iter().map(|&p| of(p)).fold(f64::NEG_INFINITY, f64::max);
            let side = f64::from(side);
            let lo = (lo + SLACK).floor().clamp(0.0, side);
            (lo as u32, ((hi - SLACK).ceil().clamp(lo, side) - lo) as u32)
        };
        let (x, width) = span(|p| p.0, self.picture.width);
        let (y, height) = span(|p| p.1, self.picture.height);
        Rect { x, y, width, height }
    }
}

impl Turn {
    fn quarters(self) -> u32 {
        match self {
            Self::None => 0,
            Self::Quarter => 1,
            Self::Half => 2,
            Self::ThreeQuarters => 3,
        }
    }

    fn of_quarters(n: u32) -> Self {
        match n % 4 {
            0 => Self::None,
            1 => Self::Quarter,
            2 => Self::Half,
            _ => Self::ThreeQuarters,
        }
    }

    /// This turn followed by `other`.
    pub fn then(self, other: Self) -> Self {
        Self::of_quarters(self.quarters() + other.quarters())
    }
}

impl Reframe {
    pub const NONE: Self = Self { angle: 0.0, crop: None, flip: Flip::None, turn: Turn::None };

    pub fn is_none(&self) -> bool {
        *self == Self::NONE
    }

    /// Its flip and turn alone.
    pub fn oriented(self) -> Self {
        Self { angle: 0.0, crop: None, ..self }
    }

    /// Its angle alone.
    pub fn angled(self) -> Self {
        Self { angle: self.angle, ..Self::NONE }
    }

    /// The angle as the person sees it, positive turning the shown picture
    /// clockwise: a flip after the angle turns it the other way.
    pub fn shown_angle(&self) -> f64 {
        match self.flip {
            Flip::None => self.angle,
            // Not -0.0.
            Flip::Horizontal => 0.0 - self.angle,
        }
    }

    /// The stored angle that shows as `shown`.
    pub fn stored_angle(&self, shown: f64) -> f64 {
        Self { angle: shown, ..*self }.shown_angle()
    }

    /// Turned a quarter clockwise as shown; the crop is kept.
    pub fn turned_right(self) -> Self {
        Self { turn: self.turn.then(Turn::Quarter), ..self }
    }

    /// Turned a quarter counterclockwise as shown; the crop is kept.
    pub fn turned_left(self) -> Self {
        Self { turn: self.turn.then(Turn::ThreeQuarters), ..self }
    }

    /// Mirrored left to right as shown: a mirror after a turn is the
    /// mirror before the opposite turn.
    pub fn flipped_horizontally(self) -> Self {
        let flip = match self.flip {
            Flip::None => Flip::Horizontal,
            Flip::Horizontal => Flip::None,
        };
        Self { flip, turn: Turn::of_quarters(4 - self.turn.quarters()), ..self }
    }

    /// Mirrored top to bottom as shown: left to right, then a half turn.
    pub fn flipped_vertically(self) -> Self {
        let mirrored = self.flipped_horizontally();
        Self { turn: mirrored.turn.then(Turn::Half), ..mirrored }
    }

    /// A `picture`-sized stored picture turned by the angle.
    pub fn tilt(&self, picture: Size) -> Tilt {
        Tilt::of(picture, self.angle)
    }

    /// The rectangle kept of a `picture`-sized stored picture's canvas. An
    /// angle that leaves no whole pixel of the picture is refused.
    pub fn window(&self, picture: Size) -> Result<Rect, OutsidePicture> {
        let angle = self.angle;
        let whole = Rect { x: 0, y: 0, width: picture.width, height: picture.height };
        // False for NaN too.
        let in_range = angle.abs() <= MAX_ANGLE;
        let crop = match self.crop {
            None if angle == 0.0 => return Ok(whole),
            None if in_range => self.tilt(picture).largest(),
            crop => crop.unwrap_or(whole),
        };
        if in_range && self.tilt(picture).holds_crop(crop) {
            Ok(crop)
        } else {
            Err(OutsidePicture { crop, picture, angle })
        }
    }

    /// The window of a `picture`-sized stored picture as drawn.
    pub fn drawn(&self, picture: Size) -> Result<Drawn, OutsidePicture> {
        Ok(self.drawn_rect(picture, self.window(picture)?))
    }

    /// The whole canvas of a `picture`-sized stored picture as drawn, its
    /// corners empty at an angle.
    pub fn drawn_canvas(&self, picture: Size) -> Drawn {
        let Size { width, height } = self.tilt(picture).canvas();
        self.drawn_rect(picture, Rect { x: 0, y: 0, width, height })
    }

    fn drawn_rect(&self, picture: Size, rect: Rect) -> Drawn {
        Drawn { tilt: self.tilt(picture), rect, flip: self.flip, turn: self.turn }
    }

    /// The size drawn from a `picture`-sized stored picture.
    pub fn output_size(&self, picture: Size) -> Result<Size, OutsidePicture> {
        Ok(self.drawn(picture)?.size())
    }

    /// The stored point under output point `p`, both continuous (a pixel's
    /// center is at its index plus a half).
    pub fn to_stored(&self, picture: Size, p: (f64, f64)) -> Result<(f64, f64), OutsidePicture> {
        Ok(self.drawn(picture)?.to_stored(p))
    }

    /// The output point over point `stored`: the inverse of
    /// [`Self::to_stored`].
    pub fn to_output(
        &self,
        picture: Size,
        stored: (f64, f64),
    ) -> Result<(f64, f64), OutsidePicture> {
        Ok(self.drawn(picture)?.to_drawn(stored))
    }

    /// The whole-pixel copy that draws a `picture`-sized stored picture;
    /// `None` at an angle, where the window is resampled first and then
    /// [`Self::turning`] draws it.
    pub fn cut(&self, picture: Size) -> Result<Option<Cut>, OutsidePicture> {
        let rect = self.window(picture)?;
        let cut = Cut { picture, rect, flip: self.flip, turn: self.turn };
        Ok((self.angle == 0.0).then_some(cut))
    }

    /// The flip and turn of the whole of a `picture`-sized picture.
    pub fn turning(&self, picture: Size) -> Cut {
        let rect = Rect { x: 0, y: 0, width: picture.width, height: picture.height };
        Cut { picture, rect, flip: self.flip, turn: self.turn }
    }

    /// The EXIF and DNG Orientation that shows the window as drawn.
    pub fn orientation(&self) -> u16 {
        match (self.flip, self.turn) {
            (Flip::None, Turn::None) => 1,
            (Flip::Horizontal, Turn::None) => 2,
            (Flip::None, Turn::Half) => 3,
            (Flip::Horizontal, Turn::Half) => 4,
            (Flip::Horizontal, Turn::ThreeQuarters) => 5,
            (Flip::None, Turn::Quarter) => 6,
            (Flip::Horizontal, Turn::Quarter) => 7,
            (Flip::None, Turn::ThreeQuarters) => 8,
        }
    }
}

/// A rectangle of the canvas as drawn: flipped, then turned. Points are
/// continuous, a pixel's center at its index plus a half.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Drawn {
    tilt: Tilt,
    rect: Rect,
    flip: Flip,
    turn: Turn,
}

impl Drawn {
    /// The rectangle of the canvas.
    pub fn rect(&self) -> Rect {
        self.rect
    }

    /// The size drawn.
    pub fn size(&self) -> Size {
        let Rect { width, height, .. } = self.rect;
        match self.turn {
            Turn::None | Turn::Half => Size { width, height },
            Turn::Quarter | Turn::ThreeQuarters => Size { width: height, height: width },
        }
    }

    /// The canvas point under drawn point `(x, y)`.
    pub fn to_canvas(&self, (x, y): (f64, f64)) -> (f64, f64) {
        let w = self.rect;
        let (cw, ch) = (f64::from(w.width), f64::from(w.height));
        // Undo the turn, into the flipped window.
        let (fx, fy) = match self.turn {
            Turn::None => (x, y),
            Turn::Quarter => (y, ch - x),
            Turn::Half => (cw - x, ch - y),
            Turn::ThreeQuarters => (cw - y, x),
        };
        let wx = match self.flip {
            Flip::None => fx,
            Flip::Horizontal => cw - fx,
        };
        (wx + f64::from(w.x), fy + f64::from(w.y))
    }

    /// The drawn point over canvas point `(x, y)`: the inverse of
    /// [`Self::to_canvas`].
    pub fn of_canvas(&self, (x, y): (f64, f64)) -> (f64, f64) {
        let w = self.rect;
        let (cw, ch) = (f64::from(w.width), f64::from(w.height));
        let (wx, wy) = (x - f64::from(w.x), y - f64::from(w.y));
        let fx = match self.flip {
            Flip::None => wx,
            Flip::Horizontal => cw - wx,
        };
        match self.turn {
            Turn::None => (fx, wy),
            Turn::Quarter => (ch - wy, fx),
            Turn::Half => (cw - fx, ch - wy),
            Turn::ThreeQuarters => (wy, cw - fx),
        }
    }

    /// The stored point under drawn point `p`.
    pub fn to_stored(&self, p: (f64, f64)) -> (f64, f64) {
        self.tilt.to_stored(self.to_canvas(p))
    }

    /// The drawn point over point `stored`.
    pub fn to_drawn(&self, stored: (f64, f64)) -> (f64, f64) {
        self.of_canvas(self.tilt.to_canvas(stored))
    }
}

/// A copy of whole pixels: a rectangle inside a picture, flipped and
/// turned. It has no angle; [`Reframe::cut`] and [`Reframe::turning`] make
/// it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cut {
    picture: Size,
    rect: Rect,
    flip: Flip,
    turn: Turn,
}

impl Cut {
    /// Whether it copies the whole picture as it is.
    pub fn is_whole(&self) -> bool {
        let Self { picture, rect, flip, turn } = *self;
        let size = Size { width: rect.width, height: rect.height };
        size == picture && flip == Flip::None && turn == Turn::None
    }

    /// The size it draws.
    pub fn size(&self) -> Size {
        let Rect { width, height, .. } = self.rect;
        match self.turn {
            Turn::None | Turn::Half => Size { width, height },
            Turn::Quarter | Turn::ThreeQuarters => Size { width: height, height: width },
        }
    }

    /// The picture's pixel drawn at output pixel `(x, y)`.
    fn pixel(&self, (x, y): (u32, u32)) -> (u32, u32) {
        let w = self.rect;
        let (fx, fy) = match self.turn {
            Turn::None => (x, y),
            Turn::Quarter => (y, w.height - 1 - x),
            Turn::Half => (w.width - 1 - x, w.height - 1 - y),
            Turn::ThreeQuarters => (w.width - 1 - y, x),
        };
        let wx = match self.flip {
            Flip::None => fx,
            Flip::Horizontal => w.width - 1 - fx,
        };
        (wx + w.x, fy + w.y)
    }

    /// Its copy of `pixels`, the whole picture's, `channels` values a
    /// pixel, rows top first.
    pub fn of<T: Copy>(&self, pixels: &[T], channels: usize) -> Vec<T> {
        let size = self.size();
        let stride = self.picture.width as usize * channels;
        let mut out = Vec::with_capacity(size.width as usize * size.height as usize * channels);
        for y in 0..size.height {
            for x in 0..size.width {
                let (sx, sy) = self.pixel((x, y));
                let at = sy as usize * stride + sx as usize * channels;
                out.extend_from_slice(&pixels[at..at + channels]);
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `pixels` as `reframe`, which has no angle, draws them.
    fn drawn<T: Copy>(
        reframe: Reframe,
        pixels: &[T],
        picture: Size,
        channels: usize,
    ) -> (Vec<T>, Size) {
        let cut = reframe.cut(picture).unwrap().expect("no angle");
        (cut.of(pixels, channels), cut.size())
    }

    /// Each turn and flip is the picture shown turned or mirrored, from
    /// every reframe, the crop kept.
    #[test]
    fn turns_and_flips_act_on_the_picture_as_shown() {
        let picture = Size { width: 3, height: 2 };
        let pixels: Vec<u8> = (0..6).collect();
        let shown = |r: Reframe| drawn(r, &pixels, picture, 1);
        // The shown picture, turned or mirrored directly.
        let turn_right = |(p, s): (Vec<u8>, Size)| {
            let (w, h) = (s.width as usize, s.height as usize);
            let out = (0..w * h).map(|i| (i / h, i % h)).map(|(y, x)| p[(h - 1 - x) * w + y]);
            (out.collect::<Vec<_>>(), Size { width: s.height, height: s.width })
        };
        let mirror = |(p, s): (Vec<u8>, Size)| {
            let w = s.width as usize;
            let out = (0..p.len()).map(|i| p[(i / w) * w + (w - 1 - i % w)]);
            (out.collect::<Vec<_>>(), s)
        };
        let upside_down = |(p, s): (Vec<u8>, Size)| {
            let (w, h) = (s.width as usize, s.height as usize);
            let out = (0..p.len()).map(|i| p[(h - 1 - i / w) * w + i % w]);
            (out.collect::<Vec<_>>(), s)
        };
        for turn in [Turn::None, Turn::Quarter, Turn::Half, Turn::ThreeQuarters] {
            for flip in [Flip::None, Flip::Horizontal] {
                let r = Reframe { flip, turn, ..Reframe::NONE };
                assert_eq!(shown(r.turned_right()), turn_right(shown(r)), "{r:?} right");
                let left = turn_right(turn_right(turn_right(shown(r))));
                assert_eq!(shown(r.turned_left()), left, "{r:?} left");
                assert_eq!(shown(r.flipped_horizontally()), mirror(shown(r)), "{r:?} mirror");
                assert_eq!(
                    shown(r.flipped_vertically()),
                    upside_down(shown(r)),
                    "{r:?} upside down"
                );
                let crop = Some(Rect { x: 1, y: 0, width: 2, height: 1 });
                assert_eq!(Reframe { crop, ..r }.turned_left().crop, crop, "the crop kept");
            }
        }
    }

    const PICTURE: Size = Size { width: 7, height: 5 };

    fn every() -> Vec<Reframe> {
        let crops = [None, Some(Rect { x: 2, y: 1, width: 4, height: 3 })];
        let turns = [Turn::None, Turn::Quarter, Turn::Half, Turn::ThreeQuarters];
        let mut all = Vec::new();
        for crop in crops {
            for flip in [Flip::None, Flip::Horizontal] {
                for turn in turns {
                    all.push(Reframe { crop, flip, turn, ..Reframe::NONE });
                }
            }
        }
        all
    }

    /// Each pixel holds its own stored index.
    fn indexed() -> Vec<u32> {
        (0..PICTURE.width * PICTURE.height).collect()
    }

    #[test]
    fn none_draws_the_picture_as_it_is() {
        assert_eq!(drawn(Reframe::NONE, &indexed(), PICTURE, 1), (indexed(), PICTURE));
        assert!(Reframe::default().is_none());
        assert!(Reframe::NONE.turning(PICTURE).is_whole());
    }

    /// At an angle there is no whole-pixel copy, only its flip and turn
    /// once resampled, whatever its crop.
    #[test]
    fn an_angle_has_no_cut() {
        let turned = Reframe { angle: 5.0, turn: Turn::Quarter, ..Reframe::NONE };
        assert_eq!(turned.cut(Size { width: 400, height: 300 }), Ok(None));
        let cut = turned.turning(PICTURE);
        assert_eq!(cut.size(), Size { width: 5, height: 7 });
        let flat = Reframe { angle: 0.0, ..turned };
        assert_eq!(cut.of(&indexed(), 1), drawn(flat, &indexed(), PICTURE, 1).0);
        assert!(Reframe { angle: f64::NAN, ..turned }.cut(PICTURE).is_err());
    }

    /// The pixel drawn at each output position is the stored pixel whose
    /// center the point mapping sends there, both ways.
    #[test]
    fn the_point_mapping_and_the_window_agree() {
        for reframe in every() {
            let (out, size) = drawn(reframe, &indexed(), PICTURE, 1);
            assert_eq!(out.len(), (size.width * size.height) as usize);
            for y in 0..size.height {
                for x in 0..size.width {
                    let center = (f64::from(x) + 0.5, f64::from(y) + 0.5);
                    let (sx, sy) = reframe.to_stored(PICTURE, center).unwrap();
                    let stored = (sy.floor() as u32) * PICTURE.width + sx.floor() as u32;
                    assert_eq!(
                        out[(y * size.width + x) as usize],
                        stored,
                        "{reframe:?} ({x}, {y})"
                    );
                    let back = reframe.to_output(PICTURE, (sx, sy)).unwrap();
                    assert!((back.0 - center.0).abs() < 1e-12 && (back.1 - center.1).abs() < 1e-12);
                }
            }
        }
    }

    #[test]
    fn a_turn_swaps_the_sides_and_a_flip_mirrors() {
        let turned = Reframe { turn: Turn::Quarter, ..Reframe::NONE };
        let (out, size) = drawn(turned, &indexed(), PICTURE, 1);
        assert_eq!(size, Size { width: 5, height: 7 });
        // Clockwise: the stored bottom-left corner lands at the top left.
        assert_eq!(out[0], 4 * 7);
        let flipped = Reframe { flip: Flip::Horizontal, ..Reframe::NONE };
        assert_eq!(drawn(flipped, &indexed(), PICTURE, 1).0[0], 6);
        // A pixel's channels move together.
        let rgb: Vec<u16> = (0..7 * 5 * 3).collect();
        let (out, _) = drawn(turned, &rgb, PICTURE, 3);
        assert_eq!(&out[..3], &[84, 85, 86]);
    }

    #[test]
    fn a_crop_outside_the_picture_is_refused() {
        for crop in [
            Rect { x: 0, y: 0, width: 8, height: 5 },
            Rect { x: 4, y: 0, width: 4, height: 1 },
            Rect { x: 0, y: 0, width: 0, height: 5 },
            Rect { x: u32::MAX, y: 0, width: 2, height: 2 },
        ] {
            let reframe = Reframe { crop: Some(crop), ..Reframe::NONE };
            let outside = OutsidePicture { crop, picture: PICTURE, angle: 0.0 };
            assert_eq!(reframe.window(PICTURE), Err(outside));
        }
    }

    const ANGLES: [f64; 11] = [-45.0, -30.0, -7.3, -0.01, 0.0, 0.01, 1.0, 5.5, 22.5, 44.99, 45.0];
    const SIZES: [(u32, u32); 6] =
        [(400, 300), (301, 400), (500, 500), (2000, 100), (99, 1501), (8256, 5504)];

    fn tilts() -> impl Iterator<Item = (Size, f64)> {
        SIZES.into_iter().flat_map(|(width, height)| {
            ANGLES.into_iter().map(move |angle| (Size { width, height }, angle))
        })
    }

    /// The canvas holds the picture's corners, and no side of it has a
    /// pixel to spare.
    #[test]
    fn the_canvas_is_the_box_around_the_turned_picture() {
        for (picture, angle) in tilts() {
            let tilt = Tilt::of(picture, angle);
            let canvas = tilt.canvas();
            let (w, h) = (f64::from(picture.width), f64::from(picture.height));
            let corners = [(0.0, 0.0), (w, 0.0), (w, h), (0.0, h)].map(|p| tilt.to_canvas(p));
            let (cw, ch) = (f64::from(canvas.width), f64::from(canvas.height));
            for (x, y) in corners {
                assert!((-1e-5..=cw + 1e-5).contains(&x), "{picture:?} {angle}");
                assert!((-1e-5..=ch + 1e-5).contains(&y), "{picture:?} {angle}");
            }
            let right = corners.iter().map(|p| p.0).fold(0.0, f64::max);
            let bottom = corners.iter().map(|p| p.1).fold(0.0, f64::max);
            assert!(cw - right <= 0.5 && ch - bottom <= 0.5, "{picture:?} {angle}");
            if angle == 0.0 {
                assert_eq!(canvas, picture);
            }
        }
    }

    /// With no crop, the whole picture at angle 0; else a centered
    /// rectangle of its shape on the picture that can't grow.
    #[test]
    fn the_largest_crop_is_centered_and_on_the_picture() {
        for (picture, angle) in tilts() {
            let tilt = Tilt::of(picture, angle);
            let (canvas, r) = (tilt.canvas(), tilt.largest());
            let what = format!("{picture:?} {angle}: {r:?}");
            assert!(tilt.holds_crop(r), "{what}");
            assert_eq!((2 * r.x + r.width, 2 * r.y + r.height), (canvas.width, canvas.height));
            assert_eq!(Reframe { angle, ..Reframe::NONE }.window(picture), Ok(r), "{what}");
            if angle == 0.0 {
                assert_eq!((r.width, r.height), (picture.width, picture.height));
            }
            // Its shape, to the pixels given up for centering and whole sides.
            let ratio = f64::from(picture.width) / f64::from(picture.height);
            let off = f64::from(r.width) - f64::from(r.height) * ratio;
            assert!(off.abs() <= 2.0 * ratio.max(1.0), "{what}");
            // Two pixels more each way, and it leaves the picture.
            if angle != 0.0 && r.x >= 2 && r.y >= 2 {
                let (width, height) = (r.width + 4, r.height + 4);
                assert!(!tilt.holds_crop(Rect { x: r.x - 2, y: r.y - 2, width, height }), "{what}");
            }
        }
    }

    /// Points go to the stored picture and back at every angle, flip and
    /// turn.
    #[test]
    fn points_round_trip_at_an_angle() {
        for (picture, angle) in tilts() {
            for of in every().into_iter().filter(|r| r.crop.is_none()) {
                let reframe = Reframe { angle, ..of };
                let size = reframe.output_size(picture).unwrap();
                let (w, h) = (f64::from(size.width), f64::from(size.height));
                for p in [(0.0, 0.0), (w, h), (w / 3.0, h / 7.0)] {
                    let stored = reframe.to_stored(picture, p).unwrap();
                    let back = reframe.to_output(picture, stored).unwrap();
                    let near = (back.0 - p.0).abs() < 1e-6 && (back.1 - p.1).abs() < 1e-6;
                    assert!(near, "{reframe:?} {p:?}: {back:?}");
                }
            }
        }
    }

    /// A positive shown angle turns the shown picture clockwise under
    /// every flip and turn.
    #[test]
    fn the_shown_angle_is_clockwise_on_screen() {
        let picture = Size { width: 400, height: 300 };
        for of in every().into_iter().filter(|r| r.crop.is_none()) {
            let flat = of;
            let tilted = Reframe { angle: of.stored_angle(10.0), ..of };
            assert_eq!(tilted.shown_angle(), 10.0);
            // The way a stored step points on screen, by each.
            let way = |r: Reframe| {
                let at = |p| r.to_output(picture, p).unwrap();
                let (a, b) = (at((200.0, 150.0)), at((201.0, 150.0)));
                (b.1 - a.1).atan2(b.0 - a.0).to_degrees()
            };
            let by = (way(tilted) - way(flat)).rem_euclid(360.0);
            assert!((by - 10.0).abs() < 1e-6, "{of:?}: {by}");
            assert_eq!(tilted.flipped_horizontally().shown_angle(), -10.0);
            assert_eq!(tilted.turned_right().shown_angle(), 10.0);
        }
    }

    #[test]
    fn an_angle_out_of_range_and_a_crop_off_the_turned_picture_are_refused() {
        let picture = Size { width: 400, height: 300 };
        for angle in [45.01, -90.0, f64::NAN, f64::INFINITY] {
            assert!(Reframe { angle, ..Reframe::NONE }.window(picture).is_err(), "{angle}");
            let crop = Some(Rect { x: 150, y: 100, width: 50, height: 50 });
            assert!(Reframe { angle, crop, ..Reframe::NONE }.window(picture).is_err(), "{angle}");
        }
        // The canvas's corner is empty.
        let corner = Some(Rect { x: 0, y: 0, width: 100, height: 100 });
        assert!(Reframe { angle: 10.0, crop: corner, ..Reframe::NONE }.window(picture).is_err());
    }

    /// The stored rectangle around a tilted crop holds it, and stays on
    /// the picture.
    #[test]
    fn the_stored_bounds_hold_a_tilted_crop() {
        for (picture, angle) in tilts() {
            let tilt = Tilt::of(picture, angle);
            let crop = tilt.largest();
            let b = tilt.stored_bounds(crop);
            assert!(b.x + b.width <= picture.width && b.y + b.height <= picture.height);
            let (x, y) = (f64::from(crop.x), f64::from(crop.y));
            let (r, d) = (x + f64::from(crop.width), y + f64::from(crop.height));
            for corner in [(x, y), (r, y), (r, d), (x, d)] {
                let (sx, sy) = tilt.to_stored(corner);
                let within = |v: f64, at: u32, len: u32| {
                    v >= f64::from(at) - 1e-5 && v <= f64::from(at + len) + 1e-5
                };
                assert!(within(sx, b.x, b.width) && within(sy, b.y, b.height), "{angle}");
            }
            if angle == 0.0 {
                assert_eq!(b, crop);
            }
        }
    }

    #[test]
    fn every_flip_and_turn_has_its_own_orientation() {
        let mut seen: Vec<u16> = every().iter().take(8).map(Reframe::orientation).collect();
        seen.sort();
        assert_eq!(seen, (1..=8).collect::<Vec<_>>());
        assert_eq!(Turn::ThreeQuarters.then(Turn::Half), Turn::Quarter);
    }
}

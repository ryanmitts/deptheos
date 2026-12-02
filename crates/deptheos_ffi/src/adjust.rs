//! Adjust for the phone apps, over the shared session
//! (`deptheos_app::adjust::AdjustSession`) as the desktop drives it
//! (ADR-153): the sliders and the reframe of one render at a time, its drag
//! preview, histogram and settled picture, undo, paste and the
//! eyedropper, with the panel's sliders worded by the engine so the app
//! needs no code per slider.
//!
//! Every call only queues work, so is safe on the main thread. The
//! observer is called in order on whichever thread the session reports
//! from.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use deptheos_app::Engine as AppEngine;
use deptheos_app::adjust::angle;
use deptheos_app::adjust::preview::{FlatPicture, Shown};
use deptheos_app::adjust::{Clipping, Counted, Group, Histogram, Panel, Resting, Slider, Update};
use deptheos_app::engine::work::Lane;
use deptheos_app::library::adjustments::RenderAdjustments;
use deptheos_app::library::adjustments::rules::StackKind;
use deptheos_app::library::history::RenderId;
use deptheos_app::library::thumbnails::rewrite::Rewrote;
use deptheos_app::view::{self, Framing, Pane, Placement};
use deptheos_render::dng_render::Region;
use deptheos_render::reframe::{Flip, Rect, Size, Turn};
use deptheos_render::{Reframe, slider::Track};

use crate::{DisplayImage, Engine, Picture, Result, ScreenSpace, StackResult, Told, level_image};

/// An adjustment slider (`deptheos_app::adjust::Slider`).
#[uniffi::remote(Enum)]
pub enum Slider {
    Temperature,
    Tint,
    Exposure,
    Contrast,
    Highlights,
    Shadows,
    Whites,
    Blacks,
    Clarity,
    Texture,
    Vibrance,
    Saturation,
    Sharpening,
    SharpenRadius,
    SharpenDetail,
    SharpenMasking,
    Vignette,
    VignetteMidpoint,
}

/// A heading of the panel (`deptheos_app::adjust::Group`).
#[uniffi::remote(Enum)]
pub enum Group {
    WhiteBalance,
    Tone,
    Presence,
    Sharpening,
    Vignette,
}

/// Quarter-turns clockwise, after the flip (`deptheos_adjust::Turn`).
#[uniffi::remote(Enum)]
pub enum Turn {
    None,
    Quarter,
    Half,
    ThreeQuarters,
}

/// A mirror left to right, before the turn (`deptheos_adjust::Flip`).
#[uniffi::remote(Enum)]
pub enum Flip {
    None,
    Horizontal,
}

/// A rectangle of the canvas the stored picture is turned on (at angle 0
/// the stored picture), in its pixels.
#[uniffi::remote(Record)]
pub struct Rect {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

/// A render's reframe: the angle the stored picture is turned by, the
/// rectangle kept of its canvas (`None`: the most of the picture), then
/// the flip and the turn.
#[uniffi::remote(Record)]
pub struct Reframe {
    pub angle: f64,
    pub crop: Option<Rect>,
    pub flip: Flip,
    pub turn: Turn,
}

/// What a pane shows of a render (`deptheos_app::view::Pane`).
#[uniffi::remote(Enum)]
pub enum Pane {
    Result,
    Crop,
    Uncropped,
    Retouch,
    Stored,
}

/// Adjust's tool on the photo (`deptheos_app::view::Tool`): the sliders,
/// the white balance eyedropper, or the crop tool with its shape and the
/// reframe it opened on, which canceling puts back.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Enum)]
pub enum Tool {
    Sliders,
    Eyedropper,
    Crop { aspect: crate::crop::CropAspect, opened: Reframe },
}

impl From<Tool> for view::Tool {
    fn from(tool: Tool) -> Self {
        match tool {
            Tool::Sliders => Self::Sliders,
            Tool::Eyedropper => Self::Eyedropper,
            Tool::Crop { aspect, opened } => Self::Crop { aspect: aspect.into(), opened },
        }
    }
}

impl From<view::Tool> for Tool {
    fn from(tool: view::Tool) -> Self {
        match tool {
            view::Tool::Sliders => Self::Sliders,
            view::Tool::Eyedropper => Self::Eyedropper,
            view::Tool::Crop { aspect, opened } => Self::Crop { aspect: aspect.into(), opened },
        }
    }
}

/// One slider as the panel draws it: its words and numbers. `kelvin`: the
/// track is even to 7000 K and logarithmic above
/// ([`AdjustValue::position`]).
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AdjustSliderInfo {
    pub slider: Slider,
    pub label: String,
    pub help: String,
    pub min: f64,
    pub max: f64,
    pub step: f64,
    pub default_value: f64,
    pub kelvin: bool,
}

/// The crop tool's angle slider (`deptheos_app::adjust::angle`), its track
/// even from end to end.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AdjustAngleInfo {
    pub label: String,
    pub help: String,
    pub min: f64,
    pub max: f64,
    pub step: f64,
}

/// A typed angle, in its range; `None` if it isn't a number.
#[uniffi::export]
pub fn adjust_angle_parse(text: String) -> Option<f64> {
    angle::parse(&text).map(|v| angle::SPEC.clamp(v))
}

/// The track position (0 to 1) of angle `value`.
#[uniffi::export]
pub fn adjust_angle_position(value: f64) -> f64 {
    angle::SPEC.position(value)
}

/// The angle at track position `p` (0 to 1), on a step.
#[uniffi::export]
pub fn adjust_angle_at(p: f64) -> f64 {
    angle::SPEC.snap(angle::SPEC.value_at(p))
}

/// A heading and its sliders, in order.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AdjustGroupInfo {
    pub group: Group,
    pub label: String,
    pub sliders: Vec<AdjustSliderInfo>,
}

/// The panel of a render: its headings in order, those its stack shows (no
/// color sliders on a monochrome one), and whether its white balance is in
/// kelvins.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AdjustPanel {
    pub groups: Vec<AdjustGroupInfo>,
    /// Shown in the crop tool.
    pub angle: AdjustAngleInfo,
    pub camera_raw: bool,
}

fn panel_info(panel: &Panel, engine: &AppEngine) -> AdjustPanel {
    let words = engine.words();
    let groups = panel
        .groups()
        .into_iter()
        .map(|(group, sliders)| AdjustGroupInfo {
            group,
            label: group.label(words),
            sliders: sliders
                .into_iter()
                .map(|slider| {
                    let spec = slider.spec(panel);
                    AdjustSliderInfo {
                        slider,
                        label: slider.label(words),
                        help: slider.help(words),
                        min: spec.min,
                        max: spec.max,
                        step: spec.step,
                        default_value: slider.neutral(panel),
                        kelvin: spec.track == Track::Kelvin,
                    }
                })
                .collect(),
        })
        .collect();
    let angle = AdjustAngleInfo {
        label: angle::label(words),
        help: angle::help(words),
        min: angle::SPEC.min,
        max: angle::SPEC.max,
        step: angle::SPEC.step,
    };
    AdjustPanel { groups, angle, camera_raw: panel.kind == StackKind::CameraRaw }
}

/// A render's adjustments: what Copy Adjustments holds and the status
/// shows, read slider by slider against the render's panel.
#[derive(uniffi::Object)]
pub struct AdjustValue {
    engine: Arc<AppEngine>,
    pub(crate) value: RenderAdjustments,
    panel: Panel,
}

impl AdjustValue {
    fn of(engine: &Arc<AppEngine>, value: RenderAdjustments, panel: Panel) -> Arc<Self> {
        Arc::new(Self { engine: engine.clone(), value, panel })
    }
}

#[uniffi::export]
impl AdjustValue {
    /// `slider`'s value; a camera RAW stack's as-shot white reads as its
    /// kelvins and tint.
    pub fn get(&self, slider: Slider) -> f64 {
        slider.get(&self.value.adjustments, &self.panel)
    }

    /// `slider`'s value as the panel writes it: "+0.35 EV", "5200 K".
    pub fn text(&self, slider: Slider) -> String {
        slider.value_text(self.get(slider), &self.panel, self.engine.words())
    }

    /// `value` of `slider` as the panel writes it.
    pub fn text_of(&self, slider: Slider, value: f64) -> String {
        slider.value_text(value, &self.panel, self.engine.words())
    }

    /// A typed value of `slider`, on its range and step; `None` if it
    /// isn't a number.
    pub fn parse(&self, slider: Slider, text: String) -> Option<f64> {
        Some(slider.spec(&self.panel).snap(slider.parse(&text)?))
    }

    /// Where `value` sits on `slider`'s track, 0 to 1.
    pub fn position(&self, slider: Slider, value: f64) -> f64 {
        slider.spec(&self.panel).position(value)
    }

    /// The value at track position `p` (0 to 1), on a step.
    pub fn value_at(&self, slider: Slider, p: f64) -> f64 {
        let spec = slider.spec(&self.panel);
        spec.snap(spec.value_at(p))
    }

    /// Whether `slider` is at its default: its reset does nothing.
    pub fn is_default(&self, slider: Slider) -> bool {
        slider.is_neutral(&self.value.adjustments, &self.panel)
    }

    /// Whether moving `slider` changes nothing now (its Amount is 0): the
    /// app dims it.
    pub fn is_inert(&self, slider: Slider) -> bool {
        slider.is_inert(&self.value.adjustments, &self.panel)
    }

    /// Whether every slider is at its default.
    pub fn is_neutral(&self) -> bool {
        self.value.adjustments.is_neutral()
    }

    pub fn reframe(&self) -> Reframe {
        self.value.reframe
    }

    /// The reframe's angle as the person sees it, clockwise
    /// ([`AdjustSession::straighten`]).
    pub fn angle(&self) -> f64 {
        self.value.reframe.shown_angle()
    }

    /// `value` as the crop tool writes an angle: "+1.25°".
    pub fn angle_text(&self, value: f64) -> String {
        angle::value_text(value, self.engine.words())
    }

    /// The process version the values are read in.
    pub fn process_version(&self) -> u32 {
        self.value.adjustments.process().number()
    }
}

/// Where Adjust stands (`deptheos_app::adjust::machine::Phase`).
#[derive(Clone, Debug, PartialEq, uniffi::Enum)]
pub enum AdjustPhase {
    /// The GPU copies being made: the sliders set, nothing drawn yet.
    Opening,
    Ready,
    /// In the background or under memory pressure, the GPU copies freed.
    Away,
    /// [`AdjustSession::retry`] opens it again.
    Failed {
        message: String,
    },
}

/// Adjust on one render, as the app shows it.
#[derive(uniffi::Record)]
pub struct AdjustStatus {
    pub render_id: String,
    pub phase: AdjustPhase,
    /// The value shown, a change in progress included.
    pub value: Arc<AdjustValue>,
    /// Its reframe as its angle, flip or turn last changed: where its
    /// canvas lies over a picture of another angle
    /// ([`PaneFraming::pinned`]), however the crop has moved since.
    pub pin: Reframe,
    pub undo: u32,
    pub redo: u32,
    /// The clipping overlay is on ([`AdjustSession::toggle_clipping`]).
    pub clipping_shown: bool,
}

/// A histogram of the picture under its crop, the same at any zoom
/// (`deptheos_app::adjust::Histogram`): each curve's 256 bins of 8-bit
/// display values as heights to draw, 0 to 1 (`Histogram::heights`), and
/// the pixels at 0 and 255 per channel (red, green, blue).
/// `counted_full`: the clipping was counted over every pixel of the
/// settled picture, not the small draw.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AdjustHistogram {
    pub red: Vec<f32>,
    pub green: Vec<f32>,
    pub blue: Vec<f32>,
    pub luminance: Vec<f32>,
    pub pixels: u64,
    pub shadows: Vec<u64>,
    pub highlights: Vec<u64>,
    pub shadows_clipped: bool,
    pub highlights_clipped: bool,
    pub counted_full: bool,
}

impl From<&Histogram> for AdjustHistogram {
    fn from(h: &Histogram) -> Self {
        let Clipping { shadows, highlights, counted } = h.clipping;
        let [luminance, red, green, blue] = h.heights().map(|c| c.to_vec());
        Self {
            red,
            green,
            blue,
            luminance,
            pixels: h.pixels,
            shadows: shadows.to_vec(),
            highlights: highlights.to_vec(),
            shadows_clipped: h.clipping.shadows_clipped(),
            highlights_clipped: h.clipping.highlights_clipped(),
            counted_full: counted == Counted::Full,
        }
    }
}

/// A rectangle of the stored picture.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PictureRegion {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

impl From<Region> for PictureRegion {
    fn from(r: Region) -> Self {
        Self { x: r.x, y: r.y, width: r.width, height: r.height }
    }
}

/// One flat picture of the drag preview, or of the view on screen as it
/// settles: `width` × `height` 8-bit display pixels (BGRA on iOS, RGBA on
/// Android), covering `covers` of the stored
/// picture turned and flipped as the render's reframe says (the crop left
/// to the app). The app reads its pixels where they are
/// ([`Self::pixels_address`], ADR-139) for as long as it holds it; its buffer
/// then goes back to the session for the next tick, so let go of each once
/// it is replaced on screen.
///
/// The overlay's marks ([`AdjustObserver::marked`]) are one too, opaque
/// where the picture clips and clear elsewhere (alpha 255 or 0, the clear
/// pixels all zero).
#[derive(uniffi::Object)]
pub struct AdjustPreview {
    session: Arc<deptheos_app::adjust::AdjustSession>,
    picture: Mutex<Option<FlatPicture>>,
    pub(crate) width: u32,
    pub(crate) height: u32,
    covers: Region,
    angle: f64,
    space: ScreenSpace,
}

impl AdjustPreview {
    fn of(session: &Arc<deptheos_app::adjust::AdjustSession>, picture: FlatPicture) -> Arc<Self> {
        let (width, height, covers) = (picture.width, picture.height, picture.covers);
        let (angle, space) = (picture.angle, picture.space.into());
        Arc::new(Self {
            session: session.clone(),
            picture: Mutex::new(Some(picture)),
            width,
            height,
            covers,
            angle,
            space,
        })
    }
}

impl Drop for AdjustPreview {
    fn drop(&mut self) {
        if let Some(picture) = crate::lock(&self.picture).take() {
            self.session.give_back(picture);
        }
    }
}

#[uniffi::export]
impl AdjustPreview {
    pub fn width(&self) -> u32 {
        self.width
    }

    pub fn height(&self) -> u32 {
        self.height
    }

    /// The pixels it shows of its canvas, turned and flipped: all of them
    /// at fit.
    pub fn covers(&self) -> PictureRegion {
        self.covers.into()
    }

    /// The angle of its canvas, which lies on the picture held at
    /// [`PaneFraming::offset_on`].
    pub fn angle(&self) -> f64 {
        self.angle
    }

    pub fn space(&self) -> ScreenSpace {
        self.space
    }

    /// Where its pixels are: `width` × `height` × 4 bytes, rows tightly
    /// packed, in the display's order. They stay there, unchanged, until this preview is let
    /// go of, so the app reads them in place while it holds it (a
    /// `CGDataProvider` whose release lets go). Nothing writes them while
    /// it lives: the buffer goes back to the session only on its drop.
    pub fn pixels_address(&self) -> u64 {
        crate::lock(&self.picture).as_ref().map_or(0, |p| p.pixels.as_ptr() as u64)
    }

    /// The bytes at [`Self::pixels_address`].
    pub fn byte_count(&self) -> u64 {
        crate::lock(&self.picture).as_ref().map_or(0, |p| p.pixels.len() as u64)
    }
}

/// The app's view of Adjust, called in order on whichever thread the
/// session reports from.
#[uniffi::export(foreign)]
pub trait AdjustObserver: Send + Sync {
    /// Adjust's state changed: [`AdjustSession::status`] says how.
    fn state_changed(&self);
    /// A tick of the drag preview: shown over the settled picture until
    /// the next.
    fn previewed(&self, preview: Arc<AdjustPreview>, histogram: AdjustHistogram);
    /// The settled picture of the view on screen, ahead of the whole: in
    /// place of the preview.
    fn on_screen(&self, preview: Arc<AdjustPreview>, histogram: AdjustHistogram);
    /// The whole picture of `render_id` under its value, as `image` at
    /// most the display side and `picture` at every size, the clipping
    /// counted over every pixel: in place of the display and every preview,
    /// with `marks` over it as [`Self::marked`] says.
    fn settled(
        &self,
        render_id: String,
        image: DisplayImage,
        picture: Arc<Picture>,
        histogram: AdjustHistogram,
        marks: Option<Arc<AdjustPreview>>,
    );
    /// The clipping overlay's marks over the settled picture, in place of
    /// those before; `None` takes them off, as a preview does. Never shown
    /// over Before, nor kept past Adjust.
    fn marked(&self, marks: Option<Arc<AdjustPreview>>);
    /// The preview or marks on screen show clipping that no longer counts,
    /// as when Adjust is no longer ready: they go, a preview too, and the
    /// settled picture shows ([`crate::ViewEvent::Settled`]).
    fn drop_marked(&self);
    /// The histogram of `render_id` as opened, its whole picture already
    /// on screen; clipping counted on the small draw.
    fn counted(&self, render_id: String, histogram: AdjustHistogram);
    /// Adjust left `render_id`, its last write in. `redraw`: the screen
    /// doesn't show its saved value, so the viewer loads it again.
    fn closed(&self, render_id: String, redraw: bool);
    /// `render_id`'s thumbnail was drawn again: read it again
    /// ([`crate::ThumbnailPolicy::rewritten`]).
    fn rewritten(&self, render_id: String);
    /// Something to say briefly over the photo.
    fn notice(&self, message: String);
}

/// The session's updates to the observer.
struct Forward {
    observer: Arc<dyn AdjustObserver>,
    session: Mutex<std::sync::Weak<deptheos_app::adjust::AdjustSession>>,
    side: u32,
}

impl deptheos_app::adjust::Observer for Forward {
    fn update(&self, update: Update) {
        let session = crate::lock(&self.session).upgrade();
        match update {
            Update::Status(_) => self.observer.state_changed(),
            Update::Preview { picture, histogram } => {
                if let Some(s) = session {
                    self.observer.previewed(AdjustPreview::of(&s, picture), (&histogram).into());
                }
            }
            Update::OnScreen { picture, histogram } => {
                if let Some(s) = session {
                    self.observer.on_screen(AdjustPreview::of(&s, picture), (&histogram).into());
                }
            }
            Update::Settled { key, picture, histogram, marks } => {
                let marks = session.zip(marks).map(|(s, marks)| AdjustPreview::of(&s, marks));
                if let Some(image) = level_image(&picture, self.side) {
                    let id = key.as_str().to_string();
                    let picture = Picture::of(picture);
                    self.observer.settled(id, image, picture, (&histogram).into(), marks);
                }
            }
            Update::Marks(marks) => {
                let marks = session.zip(marks).map(|(s, marks)| AdjustPreview::of(&s, marks));
                self.observer.marked(marks);
            }
            Update::DropMarked => self.observer.drop_marked(),
            Update::Histogram { key, histogram } => {
                self.observer.counted(key.as_str().to_string(), (&histogram).into())
            }
            Update::Closed { key, redraw } => {
                self.observer.closed(key.as_str().to_string(), redraw)
            }
            Update::Rewritten(key) => self.observer.rewritten(key.as_str().to_string()),
            Update::Notice(text) => self.observer.notice(text),
        }
    }
}

/// Adjust, one render at a time. One per app, from
/// [`Engine::adjust_session`].
#[derive(uniffi::Object)]
pub struct AdjustSession {
    engine: Arc<AppEngine>,
    session: Arc<deptheos_app::adjust::AdjustSession>,
}

#[uniffi::export]
impl Engine {
    /// Adjust's session; `display_side` is the longest side
    /// [`AdjustObserver::settled`] sends as an image.
    pub fn adjust_session(
        &self,
        observer: Arc<dyn AdjustObserver>,
        display_side: u32,
    ) -> Arc<AdjustSession> {
        let forward = Arc::new(Forward {
            observer,
            session: Mutex::new(std::sync::Weak::new()),
            side: display_side,
        });
        let session = Arc::new(deptheos_app::adjust::AdjustSession::new(
            self.engine.clone(),
            self.history.clone(),
            forward.clone(),
        ));
        *crate::lock(&forward.session) = Arc::downgrade(&session);
        Arc::new(AdjustSession { engine: self.engine.clone(), session })
    }
}

impl AdjustSession {
    fn id(&self, render_id: &str) -> Result<RenderId> {
        crate::render_id(render_id).told(self.engine.words())
    }
}

#[uniffi::export]
impl AdjustSession {
    /// `None` while off. What [`AdjustObserver::state_changed`] said last,
    /// or newer.
    pub fn status(&self) -> Option<AdjustStatus> {
        let status = self.session.status()?;
        let panel = self.session.panel()?;
        let phase = match status.phase {
            deptheos_app::adjust::machine::Phase::Opening => AdjustPhase::Opening,
            deptheos_app::adjust::machine::Phase::Ready => AdjustPhase::Ready,
            deptheos_app::adjust::machine::Phase::Away => AdjustPhase::Away,
            deptheos_app::adjust::machine::Phase::Failed(message) => {
                AdjustPhase::Failed { message }
            }
        };
        Some(AdjustStatus {
            render_id: status.key.as_str().to_string(),
            phase,
            value: AdjustValue::of(&self.engine, status.value, panel),
            pin: status.pin,
            undo: status.undo as u32,
            redo: status.redo as u32,
            clipping_shown: status.clips.resting() == Resting::Overlay,
        })
    }

    /// The panel of the render adjusted.
    pub fn panel(&self) -> Option<AdjustPanel> {
        Some(panel_info(&self.session.panel()?, &self.engine))
    }

    /// The render adjusted, while Adjust is on.
    pub fn adjusting(&self) -> Option<String> {
        self.session.adjusting().map(|k| k.as_str().to_string())
    }

    /// Adjust `result`, saved as render `render_id`, its adjustments read
    /// first. Another render open is left. The status follows, opening,
    /// then ready or failed.
    pub fn open(&self, result: Arc<StackResult>, render_id: String) -> Result<()> {
        let key = self.id(&render_id)?;
        self.session.open(key, result.stack.clone());
        Ok(())
    }

    /// What the viewer shows: `zoom` screen pixels per stored pixel, over
    /// `visible` of the canvas of `angle`, which the picture it holds was
    /// drawn at ([`PaneFraming::visible_on`]). Said as it changes, for the
    /// next preview and the overlay's marks.
    pub fn view(&self, zoom: f32, visible: PictureRegion, angle: f64) {
        let PictureRegion { x, y, width, height } = visible;
        self.session.view(Shown { zoom, visible: Region { x, y, width, height } }, angle);
    }

    /// `slider` moves to `value`; a change goes on until [`Self::commit`].
    pub fn set_slider(&self, slider: Slider, value: f64) {
        self.session.set_slider(slider, value);
    }

    /// The reframe moves: a crop handle dragged, a turn or flip, until
    /// [`Self::commit`].
    pub fn set_reframe(&self, reframe: Reframe) {
        self.session.set_reframe(reframe);
    }

    /// The reframe turns to `angle` as the person sees it, its crop kept on
    /// the picture from how it was when the change began, until
    /// [`Self::commit`].
    pub fn straighten(&self, angle: f64) {
        self.session.straighten(angle);
    }

    /// The change ends: written and undoable if the value moved. After a
    /// drag, a typed value, an arrow key, a crop.
    pub fn commit(&self) {
        self.session.commit();
    }

    pub fn undo(&self) {
        self.session.undo();
    }

    pub fn redo(&self) {
        self.session.redo();
    }

    /// The clipping overlay on or off, for the launch: never saved
    /// ([`AdjustStatus::clipping_shown`]).
    pub fn toggle_clipping(&self) {
        self.session.toggle_clipping();
    }

    /// Every slider to neutral, the reframe kept: one change.
    pub fn reset_all(&self) {
        self.session.reset_all();
    }

    /// `slider` to its default: one change.
    pub fn reset(&self, slider: Slider) {
        self.session.reset(slider);
    }

    /// `copied`'s sliders onto the render adjusted, its reframe and process
    /// version kept: one change.
    pub fn paste(&self, copied: Arc<AdjustValue>) {
        self.session.paste(copied.value.adjustments.clone());
    }

    /// Set the white balance from the stored pixels around stored point
    /// `x`, `y` (a pixel's center at its index plus a half): one change,
    /// or a notice of why not.
    pub fn eyedrop(&self, x: f64, y: f64) {
        self.session.eyedrop((x, y));
    }

    /// Before: render `render_id` of `result` as stored, with its paint
    /// and none of its adjustments, turned and flipped as `reframe` is,
    /// its base at most `base_side`. Drawn on the pool for `request`.
    pub async fn before(
        self: Arc<Self>,
        request: Arc<crate::Request>,
        result: Arc<StackResult>,
        render_id: String,
        reframe: Reframe,
        base_side: u32,
    ) -> Result<crate::Pictured> {
        let key = self.id(&render_id)?;
        let this = self.clone();
        let draw = move || {
            let image =
                this.session.before(&key, &result.stack, reframe).told(this.engine.words())?;
            Ok(crate::Pictured::of(Picture::of(image), base_side))
        };
        let ask = crate::request::Ask::Own("adjust-before");
        crate::request::on_pool(self.engine.words(), &request, Lane::Interactive, ask, draw).await
    }

    /// Open the render again after its open or a draw failed.
    pub fn retry(&self) {
        self.session.retry();
    }

    /// Leave Adjust, a change in progress committed;
    /// [`AdjustObserver::closed`] follows once its write is in.
    pub fn leave(&self) {
        self.session.leave();
    }

    /// The app goes to the background: the GPU copies are freed, the
    /// values kept (ADR-164, ADR-165).
    pub fn away(&self) {
        self.session.away();
    }

    /// The app is back, or memory is no longer short: the GPU copies are
    /// made again.
    pub fn back(&self) {
        self.session.back();
    }

    /// Memory is short: a moderate shed frees the preview's copies, a
    /// critical one all of them, as [`Self::away`] (ADR-114).
    pub fn shed(&self, level: crate::MemoryShed) {
        self.session.shed(level.into());
    }

    /// The device's thermal state is serious or critical (`hot`), or no
    /// longer: a drag's ticks at fit are drawn smaller while it is.
    pub fn set_hot(&self, hot: bool) {
        self.session.set_hot(hot);
    }

    /// The stored picture's paint changed (Retouch on the render): its
    /// copies are made again.
    pub fn stored_changed(&self) {
        self.session.stored_changed();
    }
}

// ---- outside Adjust: copy, paste, thumbnails

#[uniffi::export]
impl Engine {
    /// Render `render_id`'s adjustments, after every write queued before:
    /// what Copy Adjustments holds. A damaged file fails.
    pub async fn render_adjustments(
        self: Arc<Self>,
        render_id: String,
    ) -> Result<Arc<AdjustValue>> {
        let id = self.told(crate::render_id(&render_id))?;
        let copy = crate::request::Ask::Own("adjust-copy");
        self.pool(&crate::Request::lasting(), Lane::Interactive, copy, move |e| {
            let value = e.told(e.history.adjustments_to_export(&id))?;
            let stack = e.told(e.history.load_render(&id))?;
            Ok(AdjustValue::of(&e.engine, value, Panel::of(&stack)))
        })
        .await
    }

    /// Paste `copied`'s sliders onto render `render_id` (not the one
    /// adjusted: [`AdjustSession::paste`] is), its reframe and process
    /// version kept, written as one change, then its thumbnail drawn again
    /// ([`AdjustObserver`] isn't told: the app reads it again). Never
    /// canceled.
    pub async fn paste_adjustments(
        self: Arc<Self>,
        render_id: String,
        copied: Arc<AdjustValue>,
    ) -> Result<()> {
        let id = self.told(crate::render_id(&render_id))?;
        let copied = copied.value.adjustments.clone();
        let this = self.clone();
        let lasting = crate::Request::lasting();
        let paste = crate::request::Ask::Own("adjust-paste");
        let pasted = self
            .pool(&lasting, Lane::Background, paste, move |e| {
                e.told(e.history.paste_adjustments(&id, &copied)).map(|_| id)
            })
            .await?;
        this.rewrite(pasted).await.map(|_| ())
    }

    /// Draw render `render_id`'s thumbnail again under its adjustments and
    /// paint, after Retouch or Adjust left it changed: whether it was
    /// written (a later one may overtake it). The app then drops the one it
    /// holds ([`crate::ThumbnailPolicy::rewritten`]).
    pub async fn rewrite_thumbnail(self: Arc<Self>, render_id: String) -> Result<bool> {
        let id = self.told(crate::render_id(&render_id))?;
        self.rewrite(id).await
    }
}

impl Engine {
    async fn rewrite(self: &Arc<Self>, id: RenderId) -> Result<bool> {
        let history = self.history.clone();
        let engine = self.engine.clone();
        let load = crate::request::Ask::Own("thumbnail-rewrite");
        let loaded = id.clone();
        let stack = self
            .pool(&crate::Request::lasting(), Lane::Background, load, move |e| {
                e.told(e.history.load_render(&loaded)).map(Arc::new)
            })
            .await?;
        let rewrote = self.told(history.rewrite_thumbnail_painted(engine, id, stack).await)?;
        Ok(matches!(rewrote, Rewrote::Written))
    }
}

// ---- the panes and the pointer

/// A point, in continuous coordinates (pixel centers at half-integers).
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct PicturePoint {
    pub x: f64,
    pub y: f64,
}

/// A stored pixel.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PicturePixel {
    pub x: u32,
    pub y: u32,
}

/// Where a pane's picture sits on screen: screen points per shown pixel
/// and the screen point of its top left (`deptheos_app::view::Placement`).
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct PicturePlacement {
    pub zoom: f64,
    pub origin: PicturePoint,
}

impl From<PicturePlacement> for Placement {
    fn from(p: PicturePlacement) -> Self {
        Self { zoom: p.zoom, origin: (p.origin.x, p.origin.y) }
    }
}

impl From<Placement> for PicturePlacement {
    fn from(p: Placement) -> Self {
        Self { zoom: p.zoom, origin: PicturePoint { x: p.origin.0, y: p.origin.1 } }
    }
}

/// How a pane shows a render's stored picture under its reframe
/// (`deptheos_app::view::Framing`): the result reframed, the crop tool its
/// whole canvas, every other view turned and flipped alone, the crop
/// marked where it applies. Pointers map back to stored pixels through it.
#[derive(uniffi::Object)]
pub struct PaneFraming {
    framing: Framing,
}

#[uniffi::export]
impl PaneFraming {
    /// A `width` × `height` stored picture under `reframe`, as `pane`
    /// shows it.
    #[uniffi::constructor]
    pub fn new(width: u32, height: u32, reframe: Reframe, pane: Pane) -> Arc<Self> {
        Arc::new(Self { framing: Framing::of(Size { width, height }, reframe, pane) })
    }

    /// Placed on pictures of other angles by `pin` ([`AdjustStatus::pin`]).
    pub fn pinned(&self, pin: Reframe) -> Arc<Self> {
        Arc::new(Self { framing: self.framing.pinned(pin) })
    }

    /// The size of the picture handed over that the pane draws from: the
    /// canvas's for the result and the crop tool.
    pub fn held(&self) -> PicturePixel {
        let Size { width, height } = self.framing.held().size();
        PicturePixel { x: width, y: height }
    }

    /// The crop in the result's and the crop tool's held picture, in its
    /// pixels; `None` when it is all of it.
    pub fn window(&self) -> Option<Rect> {
        self.framing.window()
    }

    /// Where this canvas's top left lies on a picture held from when the
    /// angle was `angle`, the crop's center in the same place.
    pub fn offset_on(&self, angle: f64) -> PicturePoint {
        let (x, y) = self.framing.offset_on(angle);
        PicturePoint { x, y }
    }

    /// [`Self::offset_on`] for a picture drawn at `angle`, whatever the
    /// angle now: where it lies on the canvas at angle `held`.
    pub fn offset_of(&self, angle: f64, held: f64) -> PicturePoint {
        let (x, y) = self.framing.offset_of(angle, held);
        PicturePoint { x, y }
    }

    /// The size of a picture held from when the angle was `angle`.
    pub fn held_at(&self, angle: f64) -> PicturePixel {
        let Size { width, height } = self.framing.held_at(angle).size();
        PicturePixel { x: width, y: height }
    }

    /// What the pane shows of a picture drawn at `angle`, in its pixels,
    /// past its edges where the two angles' canvases differ: the result's
    /// crop, the crop tool's whole canvas at angle `canvas`, else the
    /// whole picture.
    pub fn part_of(&self, angle: f64, canvas: f64) -> crate::crop::CropArea {
        self.framing.part_of(angle, canvas).into()
    }

    /// The point of a picture held at angle `to` that shows what point `p`
    /// of one held at angle `from` does. A frame, the depth map or a
    /// compare is at 0.
    pub fn same_point(&self, from: f64, to: f64, p: PicturePoint) -> PicturePoint {
        let (x, y) = self.framing.same_point(from, to, (p.x, p.y));
        PicturePoint { x, y }
    }

    /// What [`crate::AdjustSession::view`] is told of the part from `from`
    /// to `to` of a picture held from when the angle was `angle`; `None`
    /// when it shows none of the canvas.
    pub fn visible_on(
        &self,
        angle: f64,
        from: PicturePoint,
        to: PicturePoint,
    ) -> Option<PictureRegion> {
        self.framing.visible_on(angle, (from.x, from.y), (to.x, to.y)).map(Into::into)
    }

    /// The size shown.
    pub fn size(&self) -> PicturePixel {
        let Size { width, height } = self.framing.size();
        PicturePixel { x: width, y: height }
    }

    /// The stored point under shown point `p`.
    pub fn to_stored(&self, p: PicturePoint) -> PicturePoint {
        let (x, y) = self.framing.to_stored((p.x, p.y));
        PicturePoint { x, y }
    }

    /// The shown point over stored point `p`.
    pub fn to_shown(&self, p: PicturePoint) -> PicturePoint {
        let (x, y) = self.framing.to_shown((p.x, p.y));
        PicturePoint { x, y }
    }

    /// The stored pixel under shown point `p`, if it is on the picture.
    pub fn stored_pixel(&self, p: PicturePoint) -> Option<PicturePixel> {
        let (x, y) = self.framing.stored_pixel((p.x, p.y))?;
        Some(PicturePixel { x, y })
    }

    /// The stored pixel seen at point `p` of a picture held from when the
    /// angle was `angle`, its whole canvas, if it is on the picture.
    pub fn stored_pixel_on(&self, angle: f64, p: PicturePoint) -> Option<PicturePixel> {
        let (x, y) = self.framing.stored_pixel_on(angle, (p.x, p.y))?;
        Some(PicturePixel { x, y })
    }

    /// The marked crop's four corners, in shown pixels and in order around
    /// it; `None` where it isn't marked.
    pub fn crop_mark(&self) -> Option<Vec<PicturePoint>> {
        let mark = self.framing.crop_mark()?;
        Some(mark.map(|(x, y)| PicturePoint { x, y }).to_vec())
    }

    /// The frame sharpest under shown point `p` of `result` (Sharpest
    /// Frame), by path; `None` off the picture or with no map.
    pub fn frame_at(&self, result: Arc<StackResult>, p: PicturePoint) -> Option<PathBuf> {
        let i = self.framing.frame_at(&result.stack, (p.x, p.y))?;
        result.stack.paths.get(i).cloned()
    }

    /// The placement of `to` at `placement`'s zoom that keeps the stored
    /// point under screen point `screen` where this pane had it: switching
    /// between the reframed and the uncropped view.
    pub fn keeping(
        &self,
        placement: PicturePlacement,
        to: Arc<PaneFraming>,
        screen: PicturePoint,
    ) -> PicturePlacement {
        Placement::from(placement).keeping(&self.framing, &to.framing, (screen.x, screen.y)).into()
    }
}

#[cfg(test)]
#[path = "adjust_tests.rs"]
mod tests;

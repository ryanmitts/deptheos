//! Adjust on the desktop: the window's `deptheos_app::adjust::AdjustSession`
//! (ADR-153), what it last said (status, panel, histogram), the slider
//! panel's controls and the pictures it hands the viewer. Whether Adjust is
//! open is `AppView`'s `Mode` (`app/mode.rs`); the panel is drawn by
//! `app/adjusting.rs`.

use std::sync::Arc;

use deptheos_app::adjust::crop::Aspect;
use deptheos_app::adjust::histogram::Histogram;
use deptheos_app::adjust::machine::{Phase, Status};
use deptheos_app::adjust::preview::{FlatPicture, Region, Shown};
use deptheos_app::adjust::scrub::{self, Scrub};
use deptheos_app::adjust::{AdjustSession, Group, Observer, Panel, Resting, Slider, Update, angle};
use deptheos_app::engine::orient::Orient;
use deptheos_app::library::adjustments::RenderAdjustments;
use deptheos_app::library::history::History;
use deptheos_app::paint::{Flattened, wait_painted};
use deptheos_app::slider::SliderSpec;
use deptheos_app::{
    Adjustments, CompletedStack, Engine, Look, PresentedImage, RenderId, Words, reframe,
};
use futures::StreamExt as _;
use futures::channel::mpsc;
use gpui::{
    App, AppContext as _, Context, Entity, EventEmitter, FocusHandle, Focusable as _, Global,
    RenderImage, Subscription, Task, Window,
};
use gpui_kit::component::input::{InputEvent, InputState};
use gpui_kit::component::slider::{SliderEvent, SliderState};
use image::{Frame, RgbaImage};

use crate::images::TiledImage;
use crate::viewer::Viewer;
use crate::words::say;

/// A slider's track runs 0 to 1, the engine's track position
/// (`SliderSpec::position`), so the Kelvin track is the engine's.
const TRACK_STEP: f32 = 0.0005;

/// What the app hears from Adjust, besides what goes to the viewer.
pub enum AdjustEvent {
    /// Adjust left render `key`, its last write in; `redraw`: the viewer
    /// doesn't show its saved value.
    Closed {
        key: RenderId,
        redraw: bool,
    },
    /// Render `key` drawn under its saved value as Adjust left it: the
    /// result shown, if it still is `key`'s.
    Drawn {
        key: RenderId,
        /// Taken by the one that shows it.
        picture: std::cell::Cell<Option<PresentedImage>>,
    },
    /// Render `key`'s thumbnail was drawn again: the strip reads it again.
    Rewritten(RenderId),
    /// A ratio typed for the crop.
    Ratio(Aspect),
    Notice(String),
}

/// One flat picture as GPUI draws it, covering `covers` of the canvas at
/// `angle`, turned and flipped, in `space`.
#[derive(Clone)]
pub struct Flat {
    pub image: Arc<RenderImage>,
    pub covers: Region,
    pub angle: f64,
    pub space: deptheos_app::ScreenSpace,
    pub shows: FlatShows,
}

/// What a [`Flat`] is, over the settled picture's tiles.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FlatShows {
    /// A drag's preview, or the view on screen as it settles: in the
    /// tiles' place.
    Preview,
    /// The clipping overlay's marks, clear but where the picture clips.
    Marks,
}

/// The session's updates, a flat picture's pixels copied for GPUI on the
/// session's thread so the UI thread allocates nothing per tick.
enum Heard {
    Update(Update),
    Flat {
        flat: Flat,
        picture: FlatPicture,
        histogram: Histogram,
    },
    Settled {
        key: RenderId,
        picture: PresentedImage,
        histogram: Histogram,
        marks: Option<(Flat, FlatPicture)>,
    },
    Marks(Option<(Flat, FlatPicture)>),
}

struct ToUi(mpsc::UnboundedSender<Heard>);

impl Observer for ToUi {
    fn update(&self, update: Update) {
        let heard = match update {
            Update::Preview { picture, histogram } | Update::OnScreen { picture, histogram } => {
                Heard::Flat { flat: flat(&picture, FlatShows::Preview), picture, histogram }
            }
            Update::Settled { key, picture, histogram, marks } => {
                Heard::Settled { key, picture, histogram, marks: marks.map(marks_flat) }
            }
            Update::Marks(marks) => Heard::Marks(marks.map(marks_flat)),
            update => Heard::Update(update),
        };
        let _ = self.0.unbounded_send(heard);
    }
}

/// `picture` as a GPUI image in the window's space; its buffer goes back
/// to the session from the UI thread.
fn flat(picture: &FlatPicture, shows: FlatShows) -> Flat {
    let mut pixels = picture.pixels.clone();
    let space = crate::color::shown();
    let drawn = deptheos_app::ScreenSpace::of(picture.space);
    deptheos_app::engine::present::convert_display(&mut pixels, drawn, space);
    let buffer = RgbaImage::from_raw(picture.width, picture.height, pixels)
        .unwrap_or_else(|| RgbaImage::new(picture.width.max(1), picture.height.max(1)));
    let image = Arc::new(RenderImage::new(vec![Frame::new(buffer)]));
    Flat { image, covers: picture.covers, angle: picture.angle, space, shows }
}

fn marks_flat(marks: FlatPicture) -> (Flat, FlatPicture) {
    (flat(&marks, FlatShows::Marks), marks)
}

/// Copy Adjustments' sliders, for Paste Adjustments in any window.
#[derive(Default)]
struct Copied(Option<Adjustments>);

impl Global for Copied {}

/// What a slider row moves.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Control {
    Slider(Slider),
    /// The crop tool's angle, part of the reframe: no adjustment.
    Angle,
}

impl From<Slider> for Control {
    fn from(slider: Slider) -> Self {
        Self::Slider(slider)
    }
}

impl Control {
    pub fn slider(self) -> Option<Slider> {
        match self {
            Self::Slider(slider) => Some(slider),
            Self::Angle => None,
        }
    }

    /// Its row's id.
    pub fn id(self) -> String {
        match self {
            Self::Slider(slider) => format!("adjust-{slider:?}").to_lowercase(),
            Self::Angle => "adjust-angle".to_string(),
        }
    }

    pub fn spec(self, panel: &Panel) -> SliderSpec {
        match self {
            Self::Slider(slider) => slider.spec(panel),
            Self::Angle => angle::SPEC,
        }
    }

    pub fn neutral(self, panel: &Panel) -> f64 {
        match self {
            Self::Slider(slider) => slider.neutral(panel),
            Self::Angle => 0.0,
        }
    }

    /// Its value in `value`.
    pub fn get(self, value: &RenderAdjustments, panel: &Panel) -> f64 {
        match self {
            Self::Slider(slider) => slider.get(&value.adjustments, panel),
            Self::Angle => value.reframe.shown_angle(),
        }
    }

    pub fn value_text(self, v: f64, panel: &Panel, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.value_text(v, panel, words),
            Self::Angle => angle::value_text(v, words),
        }
    }

    /// A value typed, on its step; an angle keeps its hundredths.
    fn parse(self, text: &str, panel: &Panel) -> Option<f64> {
        match self {
            Self::Slider(slider) => Some(slider.spec(panel).snap(slider.parse(text)?)),
            Self::Angle => angle::parse(text),
        }
    }

    pub fn label(self, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.label(words),
            Self::Angle => angle::label(words),
        }
    }

    pub fn help(self, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.help(words),
            Self::Angle => angle::help(words),
        }
    }
}

/// The sliders of the render open, each a track from 0 to 1.
struct Controls {
    panel: Panel,
    tracks: Vec<(Control, Entity<SliderState>)>,
    drag: Drag,
    _subscriptions: Vec<Subscription>,
}

/// The pointer's drag of a slider, by its track or its number.
///
/// Lifecycle: idle, track, pressed or scrubbing, held by [`Controls`] and
/// changed only by [`Controls::set_drag`]; it goes with Adjust, which
/// commits its change.
///
/// Idle ──the track moved──▶ Track
/// Idle ──a press on the number──▶ Pressed
/// Pressed ──moved past the threshold──▶ Scrubbing
/// Pressed ──let go──▶ Idle (the number is typed)
/// Track, Scrubbing ──let go, or the window's focus lost──▶ Idle (the change committed)
/// Pressed ──the focus lost──▶ Idle
/// any, of the angle ──the crop tool left──▶ Idle (its change committed)
///
/// With the focus lost the tracks are made again, so none starts a drag
/// from a press before it.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Drag {
    Idle,
    /// Its thumb is under the pointer, so no status moves it.
    Track(Control),
    /// Its number was pressed at window x `x`.
    Pressed {
        control: Control,
        x: f32,
    },
    /// Its number is dragged sideways.
    Scrubbing {
        control: Control,
        scrub: Scrub,
    },
}

impl Drag {
    fn control(self) -> Option<Control> {
        match self {
            Self::Idle => None,
            Self::Track(control)
            | Self::Pressed { control, .. }
            | Self::Scrubbing { control, .. } => Some(control),
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Track(_) => "track",
            Self::Pressed { .. } => "pressed",
            Self::Scrubbing { .. } => "scrubbing",
        }
    }
}

impl Controls {
    fn set_drag(&mut self, to: Drag) {
        if self.drag.name() != to.name() {
            tracing::debug!(from = self.drag.name(), to = to.name(), "adjust: slider drag");
        }
        self.drag = to;
    }
}

/// A value being typed into a slider's field.
struct Typing {
    control: Control,
    input: Entity<InputState>,
    /// The value's text as shown: left as it is, it sets nothing.
    shown: String,
    _events: Subscription,
}

/// A ratio being typed for the crop.
struct TypingRatio {
    input: Entity<InputState>,
    _events: Subscription,
}

/// The stored picture with its paint, unadjusted, for Before.
///
/// Lifecycle: making, then made; held by [`Opened`] and changed only by
/// [`Adjust::open`] (making) and the task it starts (made). Made, it is
/// turned as the value shown is ([`Adjust::turn_before`]).
enum Before {
    Making {
        _task: Task<()>,
    },
    Made {
        image: Arc<PresentedImage>,
        /// The turn and flip it was last handed to the viewer with.
        shown: Option<Orient>,
        /// Turns it when the value's turn or flip changes.
        turning: Option<Task<()>>,
    },
}

/// Adjust open on render `key`: what the session last said of it and the
/// panel's state.
struct Opened {
    key: RenderId,
    status: Option<Status>,
    histogram: Option<Histogram>,
    controls: Controls,
    /// The slider the arrow keys move: the last one touched (the angle's
    /// only while the crop tool is open).
    selected: Option<Control>,
    typing: Option<Typing>,
    typing_ratio: Option<TypingRatio>,
    before: Before,
}

/// The default disclosure state for each Adjust group (`Group::ALL` order):
/// White Balance, Tone and Presence open; Sharpening and Vignette shut.
const DEFAULT_GROUPS_OPEN: [bool; 5] = [true, true, true, false, false];

fn group_index(group: Group) -> usize {
    match group {
        Group::WhiteBalance => 0,
        Group::Tone => 1,
        Group::Presence => 2,
        Group::Sharpening => 3,
        Group::Vignette => 4,
    }
}

fn slider_group(slider: Slider) -> Group {
    Group::ALL.into_iter().find(|g| g.sliders().contains(&slider)).unwrap_or(Group::Tone)
}

pub struct Adjust {
    session: AdjustSession,
    engine: Arc<Engine>,
    viewer: Entity<Viewer>,
    /// The window's keys, back in charge after a typed value.
    home: FocusHandle,
    /// `None` while Adjust is closed: changed only by [`Self::open`] and
    /// [`Self::leave`].
    open: Option<Opened>,
    /// Option (Alt on Windows and Linux) is down.
    alt: bool,
    /// Which Adjust slider groups are expanded in the inspector.
    groups_open: [bool; 5],
    /// Whether the inline Adjust keyboard shortcut legend is expanded.
    shortcuts_open: bool,
    _updates: Task<()>,
}

impl EventEmitter<AdjustEvent> for Adjust {}

impl Adjust {
    pub fn new(
        engine: Arc<Engine>,
        history: Arc<History>,
        viewer: Entity<Viewer>,
        home: FocusHandle,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) -> Self {
        let (tx, mut rx) = mpsc::unbounded();
        let session = AdjustSession::new(engine.clone(), history, Arc::new(ToUi(tx)));
        let _updates = cx.spawn_in(window, async move |this, cx| {
            while let Some(heard) = rx.next().await {
                let heard = this.update_in(cx, |this, window, cx| this.on_heard(heard, window, cx));
                if heard.is_err() {
                    return;
                }
            }
        });
        Self {
            session,
            engine,
            viewer,
            home,
            open: None,
            alt: false,
            groups_open: DEFAULT_GROUPS_OPEN,
            shortcuts_open: false,
            _updates,
        }
    }

    #[cfg(test)]
    pub fn session(&self) -> &AdjustSession {
        &self.session
    }

    /// Where Adjust stands, as the session last said.
    pub fn status(&self) -> Option<&Status> {
        self.open.as_ref()?.status.as_ref()
    }

    /// Whether the session is ready for slider edits.
    pub fn is_ready(&self) -> bool {
        self.status().is_some_and(|s| s.phase == Phase::Ready)
    }

    /// Whether `group`'s sliders are expanded in the inspector.
    pub fn group_open(&self, group: Group) -> bool {
        self.groups_open[group_index(group)]
    }

    /// Expand or collapse `group` in the inspector.
    pub fn toggle_group(&mut self, group: Group, cx: &mut Context<Self>) {
        let slot = &mut self.groups_open[group_index(group)];
        *slot = !*slot;
        cx.notify();
    }

    /// Whether the Adjust shortcuts legend is expanded.
    pub fn shortcuts_open(&self) -> bool {
        self.shortcuts_open
    }

    /// Expand or collapse the Adjust shortcuts legend.
    pub fn toggle_shortcuts(&mut self, cx: &mut Context<Self>) {
        self.shortcuts_open = !self.shortcuts_open;
        cx.notify();
    }

    /// Whether any shown slider in `group` differs from its neutral value.
    pub fn group_edited(&self, group: Group) -> bool {
        let (Some(status), Some(panel)) = (self.status(), self.panel()) else { return false };
        group
            .sliders()
            .iter()
            .copied()
            .filter(|s| panel.shows(*s))
            .any(|s| !s.is_neutral(&status.value.adjustments, &panel))
    }

    /// Reset every shown slider in `group` to neutral as one undoable step.
    pub fn reset_group(&mut self, group: Group, cx: &mut Context<Self>) {
        if !self.is_ready() {
            return;
        }
        let (Some(status), Some(panel)) = (self.status().cloned(), self.panel()) else { return };
        let mut adjustments = status.value.adjustments.clone();
        let mut changed = false;
        for &slider in group.sliders() {
            if panel.shows(slider) && !slider.is_neutral(&adjustments, &panel) {
                adjustments = slider.reset(&adjustments, &panel);
                changed = true;
            }
        }
        if !changed {
            return;
        }
        self.session.set(RenderAdjustments { adjustments, ..status.value });
        self.session.commit();
        cx.notify();
    }

    pub fn histogram(&self) -> Option<&Histogram> {
        self.open.as_ref()?.histogram.as_ref()
    }

    fn controls(&self) -> Option<&Controls> {
        self.open.as_ref().map(|o| &o.controls)
    }

    fn controls_mut(&mut self) -> Option<&mut Controls> {
        self.open.as_mut().map(|o| &mut o.controls)
    }

    /// Whether the clipping overlay is on.
    pub fn clipping_shown(&self) -> bool {
        self.status().is_some_and(|s| s.clips.resting() == Resting::Overlay)
    }

    /// The clipping overlay on or off.
    pub fn toggle_clipping(&mut self) {
        self.session.toggle_clipping();
    }

    /// Option went down or up: what a drag of Whites, Blacks or Exposure
    /// shows follows it.
    pub fn set_alt(&mut self, alt: bool) {
        self.alt = alt;
        self.sync_clip_only();
    }

    /// Only what clips while Option is down in a drag of a slider that has
    /// that view; else the photo.
    fn sync_clip_only(&self) {
        let slider = self.dragging().filter(|_| self.alt);
        self.session.clip_only(slider.and_then(Slider::clip_end));
    }

    /// The adjustment's slider dragged, by its track or its number.
    pub fn dragging(&self) -> Option<Slider> {
        self.dragged()?.slider()
    }

    /// What is dragged, by its track or its number.
    pub fn dragged(&self) -> Option<Control> {
        match self.controls()?.drag {
            Drag::Track(control) | Drag::Scrubbing { control, .. } => Some(control),
            Drag::Idle | Drag::Pressed { .. } => None,
        }
    }

    /// The window lost focus, so a release may never be heard: the drag
    /// ends. The kit and GPUI still hold a track's press or drag and would
    /// move it with the next pointer move, so the tracks are made again,
    /// which neither holds.
    pub fn lose_focus(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let tracked = matches!(self.controls(), Some(Controls { drag: Drag::Track(_), .. }));
        self.end_drag();
        let Some(panel) = self.panel() else { return };
        if tracked {
            cx.stop_active_drag(window);
        }
        let made = controls(panel, cx);
        let Some(open) = &mut self.open else { return };
        open.controls = made;
        if let Some(status) = open.status.clone() {
            self.sync_tracks(&status, window, cx);
        }
        cx.notify();
    }

    /// End a drag whose release went elsewhere.
    fn end_drag(&mut self) {
        self.alt = false;
        let dragged = self.dragged().is_some();
        if let Some(controls) = self.controls_mut() {
            controls.set_drag(Drag::Idle);
        }
        if dragged {
            self.commit();
        }
    }

    /// `control`'s number pressed at window x `x`: a click types it, a drag
    /// scrubs it.
    pub fn press_number(&mut self, control: Control, x: f32) {
        if !self.is_ready() {
            return;
        }
        if let Some(controls) = self.controls_mut() {
            controls.set_drag(Drag::Pressed { control, x });
        }
    }

    /// The pointer moved to window x `x`, with ⇧ down or not (`tenfold`)
    /// and its button still `held`: a number pressed follows it.
    pub fn move_number(
        &mut self,
        x: f32,
        tenfold: bool,
        held: bool,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) {
        let Some(drag) = self.controls().map(|c| c.drag) else { return };
        let (control, scrub) = match drag {
            Drag::Idle | Drag::Track(_) => return,
            // Let go where no release was heard.
            _ if !held => return self.end_drag(),
            Drag::Pressed { x: pressed, .. } if !scrub::starts(pressed, x) => return,
            Drag::Pressed { control, .. } => {
                // Another's typed value is kept first, as a click keeps it.
                self.finish_typing(true, window, cx);
                let Some(value) = self.value(control) else { return };
                (control, Scrub::new(value, x, tenfold))
            }
            Drag::Scrubbing { control, scrub } => (control, scrub),
        };
        let Some(controls) = self.controls_mut() else { return };
        let (scrub, value) = scrub.moved(x, tenfold, &control.spec(&controls.panel));
        controls.set_drag(Drag::Scrubbing { control, scrub });
        self.set(control, value, cx);
        self.sync_clip_only();
    }

    /// The button let go: a number pressed is typed, one scrubbed is one
    /// change.
    pub fn release_number(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let Some(controls) = self.controls_mut() else { return };
        match controls.drag {
            Drag::Idle | Drag::Track(_) => {}
            Drag::Pressed { control, .. } => {
                controls.set_drag(Drag::Idle);
                self.start_typing(control, window, cx);
            }
            Drag::Scrubbing { .. } => {
                controls.set_drag(Drag::Idle);
                self.commit();
            }
        }
    }

    pub fn panel(&self) -> Option<Panel> {
        self.controls().map(|c| c.panel)
    }

    pub fn selected(&self) -> Option<Control> {
        self.open.as_ref()?.selected
    }

    /// The slider the arrow keys move, while Adjust is open.
    fn set_selected(&mut self, control: Option<Control>) {
        if let Some(open) = &mut self.open {
            open.selected = control;
        }
    }

    /// The track of `control`, while its panel is shown.
    pub fn track(&self, control: impl Into<Control>) -> Option<&Entity<SliderState>> {
        let (control, controls) = (control.into(), self.controls()?);
        controls.tracks.iter().find(|(c, _)| *c == control).map(|(_, state)| state)
    }

    /// The field `control`'s value is being typed into.
    pub fn typing(&self, control: impl Into<Control>) -> Option<&Entity<InputState>> {
        let control = control.into();
        let typing = self.open.as_ref()?.typing.as_ref();
        typing.filter(|t| t.control == control).map(|t| &t.input)
    }

    /// `control`'s value in the render's value now.
    pub fn value(&self, control: impl Into<Control>) -> Option<f64> {
        let (status, panel) = (self.status()?, self.panel()?);
        Some(control.into().get(&status.value, &panel))
    }

    /// The reframe now, each change made so far in it, which the status
    /// heard can be behind.
    pub fn reframe(&self) -> Option<reframe::Reframe> {
        let heard = self.status()?;
        let status = self.session.status().filter(|s| s.key == heard.key)?;
        Some(status.value.reframe)
    }

    /// Whether moving `control` changes nothing now (`Slider::is_inert`).
    pub fn is_inert(&self, control: Control) -> bool {
        let (Some(status), Some(panel)) = (self.status(), self.panel()) else {
            return false;
        };
        control.slider().is_some_and(|s| s.is_inert(&status.value.adjustments, &panel))
    }

    /// Open Adjust on render `key`, `flattened` its paint for Before.
    pub fn open(
        &mut self,
        key: RenderId,
        stack: Arc<CompletedStack>,
        flattened: std::sync::mpsc::Receiver<Flattened>,
        cx: &mut Context<Self>,
    ) {
        let engine = self.engine.clone();
        if self.cropping(cx) {
            self.leave_crop_tool(cx);
        }
        let controls = controls(Panel::of(&stack), cx);
        self.viewer.update(cx, |v, cx| v.show_before(None, cx));
        self.session.open(key.clone(), stack.clone());
        let making = cx.spawn(async move |this, cx| {
            let made = crate::work::interactive("adjust-before", move || {
                let pixels = wait_painted(Some(flattened)).unwrap_or_else(|e| {
                    tracing::warn!("adjust: Before drawn without its paint: {e}");
                    None
                });
                let pixels = pixels.as_deref().unwrap_or(&stack.pixels);
                engine.present_pixels(Look::stored(&stack), pixels)
            })
            .await;
            let image = match made {
                Ok(Ok(before)) => Arc::new(before),
                Ok(Err(e)) => return tracing::warn!("adjust: the picture before not drawn: {e}"),
                Err(e) => return tracing::warn!("adjust: the picture before not drawn: {e}"),
            };
            this.update(cx, |this, cx| {
                let Some(open) = &mut this.open else { return };
                tracing::debug!("adjust: the picture before made");
                open.before = Before::Made { image, shown: None, turning: None };
                this.turn_before(cx);
            })
            .ok();
        });
        self.open = Some(Opened {
            key,
            status: None,
            histogram: None,
            controls,
            selected: None,
            typing: None,
            typing_ratio: None,
            before: Before::Making { _task: making },
        });
        self.sync_view(cx);
        cx.notify();
    }

    /// Before, turned and flipped as the value shown is, to the viewer
    /// (off the UI thread) when it isn't already.
    fn turn_before(&mut self, cx: &mut Context<Self>) {
        let Some(picture) = self.viewer.read(cx).picture() else { return };
        let Some(open) = &mut self.open else { return };
        let reframe = open.status.as_ref().map_or(reframe::Reframe::NONE, |s| s.value.reframe);
        let Before::Made { image, shown, turning } = &mut open.before else { return };
        let orient = Orient::of(reframe, picture);
        if *shown == Some(orient) {
            return;
        }
        *shown = Some(orient);
        let before = image.clone();
        if orient.is_none() {
            // As stored: the viewer shares it, with no second copy.
            *turning = None;
            let before = TiledImage::from_presented(before);
            return self.viewer.update(cx, |v, cx| v.show_before(Some(before), cx));
        }
        *turning = Some(cx.spawn(async move |this, cx| {
            let turned = crate::work::interactive("adjust-before-turn", move || {
                orient.presented_from(&before)
            })
            .await;
            let Ok(turned) = turned else { return };
            let before = TiledImage::from_presented(turned);
            this.update(cx, |this, cx| {
                this.viewer.update(cx, |v, cx| v.show_before(Some(before), cx))
            })
            .ok();
        }));
    }

    /// Leave Adjust, a change in progress committed.
    pub fn leave(&mut self, cx: &mut Context<Self>) {
        self.session.leave();
        self.open = None;
        self.viewer.update(cx, |v, cx| {
            v.clear_flat(cx);
            v.show_before(None, cx);
        });
        cx.notify();
    }

    /// What the viewer shows changed, on the canvas of a picture drawn at
    /// `angle`: the session draws for it next.
    pub fn viewed(&self, shown: Shown, angle: f64) {
        self.session.view(shown, angle);
    }

    /// Tell the session what the viewer shows, for the next preview.
    fn sync_view(&self, cx: &App) {
        if let Some((shown, angle)) = self.viewer.read(cx).shown_view() {
            self.session.view(shown, angle);
        }
    }

    /// `control` moves to `value` (a change goes on until [`Self::commit`]),
    /// the angle only in the crop tool.
    pub fn set(&mut self, control: impl Into<Control>, value: f64, cx: &mut Context<Self>) {
        let control = control.into();
        match control {
            Control::Slider(slider) => self.session.set_slider(slider, value),
            Control::Angle if !self.cropping(cx) => return,
            Control::Angle => self.session.straighten(value),
        }
        self.set_selected(Some(control));
        cx.notify();
    }

    fn cropping(&self, cx: &App) -> bool {
        self.viewer.read(cx).crop_aspect().is_some()
    }

    pub fn commit(&self) {
        self.session.commit();
    }

    /// The reframe moves (a crop drag, a turn); a change until [`Self::commit`].
    pub fn set_reframe(&self, reframe: reframe::Reframe) {
        self.session.set_reframe(reframe);
    }

    /// The selected slider `steps` steps along: one change.
    pub fn nudge(&mut self, steps: f64, cx: &mut Context<Self>) {
        let (Some(control), Some(panel)) = (self.selected(), self.panel()) else { return };
        let Some(now) = self.value(control) else { return };
        let spec = control.spec(&panel);
        let to = now + steps * spec.step;
        // A typed angle keeps its hundredths.
        self.set(control, if control == Control::Angle { to } else { spec.snap(to) }, cx);
        self.commit();
    }

    /// The slider before or after the selected one, in panel order.
    pub fn select_next(&mut self, forward: bool, cx: &mut Context<Self>) {
        let Some(panel) = self.panel() else { return };
        let angle = self.cropping(cx).then_some(Control::Angle);
        let sliders = panel.groups().into_iter().flat_map(|(_, s)| s).map(Control::from);
        let order: Vec<Control> = angle.into_iter().chain(sliders).collect();
        let at = self.selected().and_then(|s| order.iter().position(|o| *o == s));
        let next = match (at, forward) {
            (None, _) => order.first(),
            (Some(i), true) => order.get(i + 1).or(order.last()),
            (Some(i), false) => order.get(i.saturating_sub(1)),
        };
        if let Some(Control::Slider(slider)) = next.copied() {
            self.groups_open[group_index(slider_group(slider))] = true;
        }
        self.set_selected(next.copied());
        cx.notify();
    }

    pub fn select(&mut self, control: impl Into<Control>, cx: &mut Context<Self>) {
        self.set_selected(Some(control.into()));
        cx.notify();
    }

    pub fn reset(&mut self, control: Control, cx: &mut Context<Self>) {
        if !self.is_ready() {
            return;
        }
        match control {
            Control::Slider(slider) => {
                self.session.reset(slider);
                self.select(slider, cx);
            }
            Control::Angle => {
                self.set(Control::Angle, 0.0, cx);
                self.commit();
            }
        }
    }

    pub fn reset_all(&mut self) {
        self.session.reset_all();
    }

    pub fn undo(&mut self) {
        self.session.undo();
    }

    pub fn redo(&mut self) {
        self.session.redo();
    }

    pub fn retry(&mut self) {
        self.session.retry();
    }

    /// Steps to undo and redo.
    pub fn steps(&self) -> [usize; 2] {
        self.status().map_or([0, 0], |s| [s.undo, s.redo])
    }

    /// Copy Adjustments: the sliders of the render adjusted.
    pub fn copy(&self, cx: &mut App) {
        if let Some(status) = self.status() {
            copy(status.value.adjustments.clone(), cx);
        }
    }

    /// Paste Adjustments onto the render adjusted: one change.
    pub fn paste(&mut self, cx: &mut Context<Self>) {
        let Some(copied) = copied(cx) else { return };
        self.session.paste(copied);
    }

    /// The crop tool is about to close: the angle's row goes with it, a
    /// drag of it ends, and an angle being typed is kept.
    pub fn leave_crop_tool(&mut self, cx: &mut Context<Self>) {
        if let Some(open) = &mut self.open {
            open.typing_ratio = None;
        }
        if self.controls().and_then(|c| c.drag.control()) == Some(Control::Angle) {
            self.end_drag();
        }
        self.leave_angle(true, cx);
        self.set_selected(self.selected().filter(|&c| c != Control::Angle));
        cx.notify();
    }

    /// Done typing an angle, if one is being typed: kept or not.
    pub fn leave_angle(&mut self, keep: bool, cx: &mut Context<Self>) {
        if self.typing(Control::Angle).is_some() {
            self.take_typed(keep, cx);
        }
    }

    /// The field a ratio is being typed into.
    pub fn typing_ratio(&self) -> Option<&Entity<InputState>> {
        self.open.as_ref()?.typing_ratio.as_ref().map(|t| &t.input)
    }

    /// Start typing a ratio for the crop, from the one now, if it is one.
    pub fn start_typing_ratio(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let Some(aspect) = self.viewer.read(cx).crop_aspect() else { return };
        self.finish_typing(true, window, cx);
        let example = say!(cx, "adjust-aspect-custom-placeholder");
        let input = cx.new(|cx| InputState::new(window, cx).placeholder(example));
        if let Some((w, h)) = aspect.sides() {
            input.update(cx, |input, cx| {
                input.set_value(format!("{w}:{h}"), window, cx);
                input.select_all(window, cx);
            });
        }
        let _events = cx.subscribe_in(&input, window, |this, _, event, window, cx| match event {
            InputEvent::PressEnter { .. } => this.take_ratio(window, cx),
            InputEvent::Blur => {
                if let Some(open) = &mut this.open {
                    open.typing_ratio = None;
                }
            }
            _ => {}
        });
        let Some(open) = &mut self.open else { return };
        window.focus(&input.read(cx).focus_handle(cx), cx);
        open.typing_ratio = Some(TypingRatio { input, _events });
        cx.notify();
    }

    /// Return: the ratio typed taken, or left to be typed again with a
    /// notice when Crop can't take it.
    fn take_ratio(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let Some(typing) = self.open.as_ref().and_then(|o| o.typing_ratio.as_ref()) else {
            return;
        };
        match Aspect::parse(&typing.input.read(cx).value()) {
            Some(aspect) => {
                self.drop_ratio(window, cx);
                cx.emit(AdjustEvent::Ratio(aspect));
            }
            None => cx.emit(AdjustEvent::Notice(say!(cx, "adjust-aspect-custom-refused"))),
        }
    }

    /// Done typing a ratio, the window's keys back in charge.
    pub fn drop_ratio(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        if let Some(open) = &mut self.open {
            open.typing_ratio = None;
        }
        window.focus(&self.home, cx);
        cx.notify();
    }

    /// A click with the eyedropper at stored point `at`: the white balance
    /// from there.
    pub fn eyedrop(&self, at: (f64, f64)) {
        self.session.eyedrop(at);
    }

    /// Start typing `control`'s value, keeping any value being typed.
    pub fn start_typing(
        &mut self,
        control: impl Into<Control>,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) {
        if !self.is_ready() {
            return;
        }
        let control = control.into();
        self.finish_typing(true, window, cx);
        let (Some(panel), Some(value)) = (self.panel(), self.value(control)) else { return };
        let text = control.value_text(value, &panel, crate::words::of(cx));
        let input = cx.new(|cx| InputState::new(window, cx));
        input.update(cx, |input, cx| {
            input.set_value(text.clone(), window, cx);
            input.select_all(window, cx);
        });
        let _events =
            cx.subscribe_in(&input, window, move |this, _, event, window, cx| match event {
                // Esc drops the text (`app/adjusting.rs`); leaving keeps it.
                InputEvent::PressEnter { .. } | InputEvent::Blur => {
                    this.finish_typing(true, window, cx)
                }
                _ => {}
            });
        let Some(open) = &mut self.open else { return };
        window.focus(&input.read(cx).focus_handle(cx), cx);
        open.selected = Some(control);
        open.typing = Some(Typing { control, input, shown: text, _events });
        cx.notify();
    }

    /// Done typing: the value read and set (`keep`), or dropped.
    pub fn finish_typing(&mut self, keep: bool, window: &mut Window, cx: &mut Context<Self>) {
        if self.open.as_ref().is_some_and(|o| o.typing.is_some()) {
            self.take_typed(keep, cx);
            // Back to the window's keys.
            window.focus(&self.home, cx);
        }
    }

    fn take_typed(&mut self, keep: bool, cx: &mut Context<Self>) {
        let typing = self.open.as_mut().and_then(|o| o.typing.take());
        let Some(Typing { control, input, shown, .. }) = typing else { return };
        cx.notify();
        let text = input.read(cx).value().to_string();
        if keep
            && text != shown
            && let Some(v) = self.panel().and_then(|panel| control.parse(&text, &panel))
        {
            self.set(control, v, cx);
            self.commit();
        }
    }

    fn on_heard(&mut self, heard: Heard, window: &mut Window, cx: &mut Context<Self>) {
        match heard {
            Heard::Flat { flat, picture, histogram } => {
                self.session.give_back(picture);
                let ready =
                    |o: &&mut Opened| o.status.as_ref().is_some_and(|s| s.phase == Phase::Ready);
                if let Some(open) = self.open.as_mut().filter(ready) {
                    open.histogram = Some(histogram);
                    self.viewer.update(cx, |v, cx| v.show_flat(flat, cx));
                }
                cx.notify();
            }
            Heard::Settled { key, picture, histogram, marks } => {
                let marks = marks.map(|m| self.taken(m));
                match &mut self.open {
                    // Drawn as Adjust left: the result under its saved value.
                    None => cx.emit(AdjustEvent::Drawn { key, picture: Some(picture).into() }),
                    Some(open) if open.key == key => {
                        open.histogram = Some(histogram);
                        self.viewer.update(cx, |v, cx| v.settle(picture, marks, cx));
                    }
                    Some(_) => {}
                }
                cx.notify();
            }
            Heard::Marks(marks) => {
                let marks = marks.map(|m| self.taken(m));
                if self.open.is_some() {
                    self.viewer.update(cx, |v, cx| v.show_marks(marks, cx));
                }
            }
            Heard::Update(update) => self.on_update(update, window, cx),
        }
    }

    /// The marks to show, the session's buffer handed back.
    fn taken(&self, (flat, picture): (Flat, FlatPicture)) -> Flat {
        self.session.give_back(picture);
        flat
    }

    fn on_update(&mut self, update: Update, window: &mut Window, cx: &mut Context<Self>) {
        match update {
            Update::Status(status) => {
                // One of a render left before this one opened goes.
                if self.open.as_ref().is_none_or(|o| o.key != status.key) {
                    return;
                }
                self.sync_tracks(&status, window, cx);
                let (reframe, pin) = (status.value.reframe, status.pin);
                self.viewer.update(cx, |v, cx| v.reframe_shown(reframe, pin, cx));
                if let Some(open) = &mut self.open {
                    open.status = Some(status);
                }
                self.turn_before(cx);
                cx.notify();
            }
            Update::DropMarked => self.viewer.update(cx, |v, cx| v.drop_flat(cx)),
            Update::Histogram { key, histogram } => {
                if let Some(open) = self.open.as_mut().filter(|o| o.key == key) {
                    open.histogram = Some(histogram);
                    cx.notify();
                }
            }
            Update::Closed { key, redraw } => cx.emit(AdjustEvent::Closed { key, redraw }),
            Update::Rewritten(key) => cx.emit(AdjustEvent::Rewritten(key)),
            Update::Notice(text) => cx.emit(AdjustEvent::Notice(text)),
            // Each its own `Heard`, made on the session's thread.
            Update::Preview { .. }
            | Update::OnScreen { .. }
            | Update::Settled { .. }
            | Update::Marks(_) => {}
        }
    }

    /// Each track where `status`'s value puts it, but the one dragged.
    fn sync_tracks(&mut self, status: &Status, window: &mut Window, cx: &mut Context<Self>) {
        let Some(controls) = self.controls() else { return };
        let panel = controls.panel;
        for (control, state) in &controls.tracks {
            if controls.drag == Drag::Track(*control) {
                continue;
            }
            let value = control.get(&status.value, &panel);
            let at = control.spec(&panel).position(value) as f32;
            if (state.read(cx).value().start() - at).abs() > TRACK_STEP / 2.0 {
                state.update(cx, |s, cx| s.set_value(at, window, cx));
            }
        }
    }

    fn on_slider(&mut self, control: Control, event: &SliderEvent, cx: &mut Context<Self>) {
        if !self.is_ready() || (control == Control::Angle && !self.cropping(cx)) {
            return;
        }
        let Some(controls) = self.controls_mut() else { return };
        let panel = controls.panel;
        let spec = control.spec(&panel);

        match event {
            SliderEvent::Change(at) => {
                controls.set_drag(Drag::Track(control));
                let value = spec.snap(spec.value_at(f64::from(at.start())));
                self.set(control, value, cx);
                self.sync_clip_only();
            }
            SliderEvent::Release(_) => {
                controls.set_drag(Drag::Idle);
                self.commit();
            }
        }
    }
}

/// The tracks of `panel`'s sliders and the angle, each heard by the panel.
fn controls(panel: Panel, cx: &mut Context<Adjust>) -> Controls {
    let mut tracks = Vec::new();
    let mut subscriptions = Vec::new();
    let sliders = panel.groups().into_iter().flat_map(|(_, s)| s).map(Control::from);
    for control in sliders.chain([Control::Angle]) {
        let at = control.spec(&panel).position(control.neutral(&panel)) as f32;
        let state =
            cx.new(|_| SliderState::new().min(0.0).max(1.0).step(TRACK_STEP).default_value(at));
        subscriptions.push(cx.subscribe(&state, move |this, _, event: &SliderEvent, cx| {
            this.on_slider(control, event, cx)
        }));
        tracks.push((control, state));
    }
    Controls { panel, tracks, drag: Drag::Idle, _subscriptions: subscriptions }
}

/// Copy Adjustments: `adjustments`' sliders, for any window's Paste.
pub fn copy(adjustments: Adjustments, cx: &mut App) {
    tracing::debug!("adjust: adjustments copied");
    cx.set_global(Copied(Some(adjustments)));
}

/// What Copy Adjustments copied, if anything.
pub fn copied(cx: &App) -> Option<Adjustments> {
    cx.try_global::<Copied>().and_then(|c| c.0.clone())
}

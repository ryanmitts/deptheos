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
use deptheos_app::adjust::{AdjustSession, Observer, Panel, Resting, Slider, Update};
use deptheos_app::engine::orient::Orient;
use deptheos_app::library::history::History;
use deptheos_app::paint::Flattened;
use deptheos_app::view::Pane;
use deptheos_app::view::framing::Framing;
use deptheos_app::{Adjustments, CompletedStack, Engine, Look, PresentedImage, RenderId, reframe};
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

/// One flat picture as GPUI draws it, covering `covers` of the stored
/// picture, in `space`.
#[derive(Clone)]
pub struct Flat {
    pub image: Arc<RenderImage>,
    pub covers: Region,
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
    Flat { image, covers: picture.covers, space, shows }
}

fn marks_flat(marks: FlatPicture) -> (Flat, FlatPicture) {
    (flat(&marks, FlatShows::Marks), marks)
}

/// Which tool a click on the photo is, in Adjust.
///
/// Lifecycle: `Sliders`, `Eyedropper` or `Crop`, held by [`Adjust`] and
/// changed only by [`Adjust::set_tool`]: `Sliders` → `Eyedropper` by W or
/// its button; back by W, the button, Esc, a click on the photo, or Adjust
/// opening or leaving. `Sliders` → `Crop` by C or the Crop button, holding
/// the reframe it opened on; back by C, Done or Return (the crop kept), Esc
/// (the reframe it opened on put back), or Adjust leaving. `Crop` → `Crop`
/// when its aspect changes.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum AdjustTool {
    /// Clicks and drags pan.
    Sliders,
    /// A click sets the white balance from the spot.
    Eyedropper,
    /// The picture uncropped, the crop's handles dragged.
    Crop { opened: reframe::Reframe, aspect: Aspect },
}

/// Copy Adjustments' sliders, for Paste Adjustments in any window.
#[derive(Default)]
struct Copied(Option<Adjustments>);

impl Global for Copied {}

/// The sliders of the render open, each a track from 0 to 1.
struct Controls {
    panel: Panel,
    sliders: Vec<(Slider, Entity<SliderState>)>,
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
///
/// With the focus lost the tracks are made again, so none starts a drag
/// from a press before it.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Drag {
    Idle,
    /// Its thumb is under the pointer, so no status moves it.
    Track(Slider),
    /// Its number was pressed at window x `x`.
    Pressed {
        slider: Slider,
        x: f32,
    },
    /// Its number is dragged sideways.
    Scrubbing {
        slider: Slider,
        scrub: Scrub,
    },
}

impl Drag {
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
    slider: Slider,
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

pub struct Adjust {
    session: AdjustSession,
    engine: Arc<Engine>,
    viewer: Entity<Viewer>,
    /// The window's keys, back in charge after a typed value.
    home: FocusHandle,
    status: Option<Status>,
    histogram: Option<Histogram>,
    controls: Option<Controls>,
    /// Option (Alt on Windows and Linux) is down.
    alt: bool,
    /// The slider the arrow keys move: the last one touched.
    selected: Option<Slider>,
    typing: Option<Typing>,
    typing_ratio: Option<TypingRatio>,
    tool: AdjustTool,
    /// The stored picture with its paint, unadjusted, for Before; made as
    /// Adjust opens, then turned as the value shown is.
    _before: Option<Task<()>>,
    before: Option<Arc<PresentedImage>>,
    /// The turn and flip Before was last handed to the viewer with.
    before_orient: Option<Orient>,
    /// Turns Before when the value's turn or flip changes.
    _turning: Option<Task<()>>,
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
            status: None,
            histogram: None,
            controls: None,
            alt: false,
            selected: None,
            typing: None,
            typing_ratio: None,
            tool: AdjustTool::Sliders,
            _before: None,
            before: None,
            before_orient: None,
            _turning: None,
            _updates,
        }
    }

    #[cfg(test)]
    pub fn session(&self) -> &AdjustSession {
        &self.session
    }

    /// Where Adjust stands, as the session last said.
    pub fn status(&self) -> Option<&Status> {
        self.status.as_ref()
    }

    pub fn histogram(&self) -> Option<&Histogram> {
        self.histogram.as_ref()
    }

    /// Whether the clipping overlay is on.
    pub fn clipping_shown(&self) -> bool {
        self.status.as_ref().is_some_and(|s| s.clips.resting() == Resting::Overlay)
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

    /// The slider dragged, by its track or its number.
    pub fn dragging(&self) -> Option<Slider> {
        match self.controls.as_ref()?.drag {
            Drag::Track(slider) | Drag::Scrubbing { slider, .. } => Some(slider),
            Drag::Idle | Drag::Pressed { .. } => None,
        }
    }

    /// The window lost focus, so a release may never be heard: the drag
    /// ends. The kit and GPUI still hold a track's press or drag and would
    /// move it with the next pointer move, so the tracks are made again,
    /// which neither holds.
    pub fn lose_focus(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let tracked = matches!(self.controls, Some(Controls { drag: Drag::Track(_), .. }));
        self.end_drag();
        let Some(panel) = self.panel() else { return };
        if tracked {
            cx.stop_active_drag(window);
        }
        self.controls = Some(controls(panel, cx));
        if let Some(status) = self.status.clone() {
            self.sync_tracks(&status, window, cx);
        }
        cx.notify();
    }

    /// End a drag whose release went elsewhere.
    fn end_drag(&mut self) {
        self.alt = false;
        let dragged = self.dragging().is_some();
        if let Some(controls) = &mut self.controls {
            controls.set_drag(Drag::Idle);
        }
        if dragged {
            self.commit();
        }
    }

    /// `slider`'s number pressed at window x `x`: a click types it, a drag
    /// scrubs it.
    pub fn press_number(&mut self, slider: Slider, x: f32) {
        if let Some(controls) = &mut self.controls {
            controls.set_drag(Drag::Pressed { slider, x });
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
        let drag = match &self.controls {
            Some(controls) => controls.drag,
            None => return,
        };
        let (slider, scrub) = match drag {
            Drag::Idle | Drag::Track(_) => return,
            // Let go where no release was heard.
            _ if !held => return self.end_drag(),
            Drag::Pressed { x: pressed, .. } if !scrub::starts(pressed, x) => return,
            Drag::Pressed { slider, .. } => {
                // Another's typed value is kept first, as a click keeps it.
                self.finish_typing(true, window, cx);
                let Some(value) = self.value(slider) else { return };
                (slider, Scrub::new(value, x, tenfold))
            }
            Drag::Scrubbing { slider, scrub } => (slider, scrub),
        };
        let Some(controls) = &mut self.controls else { return };
        let (scrub, value) = scrub.moved(x, tenfold, &slider.spec(&controls.panel));
        controls.set_drag(Drag::Scrubbing { slider, scrub });
        self.set(slider, value, cx);
        self.sync_clip_only();
    }

    /// The button let go: a number pressed is typed, one scrubbed is one
    /// change.
    pub fn release_number(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let Some(controls) = &mut self.controls else { return };
        match controls.drag {
            Drag::Idle | Drag::Track(_) => {}
            Drag::Pressed { slider, .. } => {
                controls.set_drag(Drag::Idle);
                self.start_typing(slider, window, cx);
            }
            Drag::Scrubbing { .. } => {
                controls.set_drag(Drag::Idle);
                self.commit();
            }
        }
    }

    pub fn panel(&self) -> Option<Panel> {
        self.controls.as_ref().map(|c| c.panel)
    }

    pub fn tool(&self) -> AdjustTool {
        self.tool
    }

    pub fn selected(&self) -> Option<Slider> {
        self.selected
    }

    /// The track of `slider`, while its panel is shown.
    pub fn track(&self, slider: Slider) -> Option<&Entity<SliderState>> {
        let controls = self.controls.as_ref()?;
        controls.sliders.iter().find(|(s, _)| *s == slider).map(|(_, state)| state)
    }

    /// The field `slider`'s value is being typed into.
    pub fn typing(&self, slider: Slider) -> Option<&Entity<InputState>> {
        self.typing.as_ref().filter(|t| t.slider == slider).map(|t| &t.input)
    }

    /// `slider`'s value in the render's value now.
    pub fn value(&self, slider: Slider) -> Option<f64> {
        let (status, panel) = (self.status.as_ref()?, self.panel()?);
        Some(slider.get(&status.value.adjustments, &panel))
    }

    /// Whether moving `slider` changes nothing now (`Slider::is_inert`).
    pub fn is_inert(&self, slider: Slider) -> bool {
        let (Some(status), Some(panel)) = (self.status.as_ref(), self.panel()) else {
            return false;
        };
        slider.is_inert(&status.value.adjustments, &panel)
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
        self.status = None;
        self.histogram = None;
        self.typing = None;
        self.set_tool(AdjustTool::Sliders, cx);
        self.controls = Some(controls(Panel::of(&stack), cx));
        self.viewer.update(cx, |v, cx| v.show_before(None, cx));
        (self.before, self.before_orient, self._turning) = (None, None, None);
        self.session.open(key, stack.clone());
        self.sync_view(cx);
        self._before = Some(cx.spawn(async move |this, cx| {
            let made = crate::work::interactive("adjust-before", move || {
                let pixels = match flattened.recv() {
                    Ok(Ok(Some(pixels))) => Some(pixels),
                    _ => None,
                };
                let pixels = pixels.as_deref().unwrap_or(&stack.pixels);
                engine.present_pixels(Look::stored(&stack), pixels)
            })
            .await;
            let before = match made {
                Ok(Ok(before)) => Arc::new(before),
                Ok(Err(e)) => return tracing::warn!("adjust: the picture before not drawn: {e}"),
                Err(e) => return tracing::warn!("adjust: the picture before not drawn: {e}"),
            };
            this.update(cx, |this, cx| {
                this.before = Some(before);
                this.turn_before(cx);
            })
            .ok();
        }));
        cx.notify();
    }

    /// Before, turned and flipped as the value shown is, to the viewer
    /// (off the UI thread) when it isn't already.
    fn turn_before(&mut self, cx: &mut Context<Self>) {
        let (Some(before), Some(picture)) = (self.before.clone(), self.viewer.read(cx).picture())
        else {
            return;
        };
        let reframe = self.status.as_ref().map_or(reframe::Reframe::NONE, |s| s.value.reframe);
        let orient = Orient::of(reframe, picture);
        if self.before_orient == Some(orient) {
            return;
        }
        self.before_orient = Some(orient);
        self._turning = Some(cx.spawn(async move |this, cx| {
            let turned = crate::work::interactive("adjust-before-turn", move || {
                orient.presented((*before).clone())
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
        self.typing = None;
        self.controls = None;
        self.set_tool(AdjustTool::Sliders, cx);
        (self._before, self.before, self.before_orient, self._turning) = (None, None, None, None);
        self.viewer.update(cx, |v, cx| {
            v.clear_flat(cx);
            v.show_before(None, cx);
        });
        cx.notify();
    }

    /// What the viewer shows changed: the session draws for it next.
    pub fn viewed(&self, shown: Shown) {
        self.session.view(shown, 0.0);
    }

    /// Tell the session what the viewer shows, for the next preview.
    fn sync_view(&self, cx: &App) {
        if let Some(shown) = self.viewer.read(cx).shown_view() {
            self.session.view(shown, 0.0);
        }
    }

    /// `slider` moves to `value` (a change goes on until [`Self::commit`]).
    pub fn set(&mut self, slider: Slider, value: f64, cx: &mut Context<Self>) {
        self.selected = Some(slider);
        self.session.set_slider(slider, value);
        cx.notify();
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
        let (Some(slider), Some(panel)) = (self.selected, self.panel()) else { return };
        let Some(now) = self.value(slider) else { return };
        let spec = slider.spec(&panel);
        self.set(slider, spec.snap(now + steps * spec.step), cx);
        self.commit();
    }

    /// The slider before or after the selected one, in panel order.
    pub fn select_next(&mut self, forward: bool, cx: &mut Context<Self>) {
        let Some(panel) = self.panel() else { return };
        let order: Vec<Slider> = panel.groups().into_iter().flat_map(|(_, s)| s).collect();
        let at = self.selected.and_then(|s| order.iter().position(|o| *o == s));
        let next = match (at, forward) {
            (None, _) => order.first(),
            (Some(i), true) => order.get(i + 1).or(order.last()),
            (Some(i), false) => order.get(i.saturating_sub(1)),
        };
        self.selected = next.copied();
        cx.notify();
    }

    pub fn select(&mut self, slider: Slider, cx: &mut Context<Self>) {
        self.selected = Some(slider);
        cx.notify();
    }

    pub fn reset(&mut self, slider: Slider, cx: &mut Context<Self>) {
        self.selected = Some(slider);
        self.session.reset(slider);
        cx.notify();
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
        self.status.as_ref().map_or([0, 0], |s| [s.undo, s.redo])
    }

    /// Copy Adjustments: the sliders of the render adjusted.
    pub fn copy(&self, cx: &mut App) {
        if let Some(status) = &self.status {
            copy(status.value.adjustments.clone(), cx);
        }
    }

    /// Paste Adjustments onto the render adjusted: one change.
    pub fn paste(&mut self, cx: &mut Context<Self>) {
        let Some(copied) = copied(cx) else { return };
        self.session.paste(copied);
    }

    /// The eyedropper on (or off).
    pub fn set_tool(&mut self, tool: AdjustTool, cx: &mut Context<Self>) {
        if self.tool != tool {
            tracing::debug!(from = ?self.tool, to = ?tool, "adjust: tool");
            self.tool = tool;
            if !matches!(tool, AdjustTool::Crop { .. }) {
                self.typing_ratio = None;
            }
            cx.notify();
        }
    }

    /// The field a ratio is being typed into.
    pub fn typing_ratio(&self) -> Option<&Entity<InputState>> {
        self.typing_ratio.as_ref().map(|t| &t.input)
    }

    /// Start typing a ratio for the crop, from the one now, if it is one.
    pub fn start_typing_ratio(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let AdjustTool::Crop { aspect, .. } = self.tool else { return };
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
            InputEvent::Blur => this.typing_ratio = None,
            _ => {}
        });
        window.focus(&input.read(cx).focus_handle(cx), cx);
        self.typing_ratio = Some(TypingRatio { input, _events });
        cx.notify();
    }

    /// Return: the ratio typed taken, or left to be typed again with a
    /// notice when Crop can't take it.
    fn take_ratio(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let Some(typing) = &self.typing_ratio else { return };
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
        self.typing_ratio = None;
        window.focus(&self.home, cx);
        cx.notify();
    }

    /// A click with the eyedropper at stored pixel `at`: the white balance
    /// from there, mapped to the picture as shown under its reframe.
    pub fn eyedrop(&mut self, at: (f64, f64), cx: &mut Context<Self>) {
        let Some(status) = &self.status else { return };
        let Some(picture) = self.viewer.read(cx).picture() else { return };
        let framing = Framing::of(picture, status.value.reframe, Pane::Result);
        let shown = framing.to_shown(at);
        self.session.eyedrop(shown);
    }

    /// Start typing `slider`'s value, keeping any value being typed.
    pub fn start_typing(&mut self, slider: Slider, window: &mut Window, cx: &mut Context<Self>) {
        self.finish_typing(true, window, cx);
        let (Some(panel), Some(value)) = (self.panel(), self.value(slider)) else { return };
        let text = slider.value_text(value, &panel, crate::words::of(cx));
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
        window.focus(&input.read(cx).focus_handle(cx), cx);
        self.selected = Some(slider);
        self.typing = Some(Typing { slider, input, shown: text, _events });
        cx.notify();
    }

    /// Done typing: the value read and set (`keep`), or dropped.
    pub fn finish_typing(&mut self, keep: bool, window: &mut Window, cx: &mut Context<Self>) {
        let Some(Typing { slider, input, shown, .. }) = self.typing.take() else { return };
        cx.notify();
        let text = input.read(cx).value().to_string();
        if keep
            && text != shown
            && let (Some(v), Some(panel)) = (slider.parse(&text), self.panel())
        {
            self.set(slider, slider.spec(&panel).snap(v), cx);
            self.commit();
        }
        // Back to the window's keys.
        window.focus(&self.home, cx);
    }

    fn on_heard(&mut self, heard: Heard, window: &mut Window, cx: &mut Context<Self>) {
        match heard {
            Heard::Flat { flat, picture, histogram } => {
                self.session.give_back(picture);
                if self.status.as_ref().is_some_and(|s| s.phase == Phase::Ready) {
                    self.histogram = Some(histogram);
                    self.viewer.update(cx, |v, cx| v.show_flat(flat, cx));
                }
                cx.notify();
            }
            Heard::Settled { key, picture, histogram, marks } => {
                let marks = marks.map(|m| self.taken(m));
                if self.controls.is_none() {
                    // Drawn as Adjust left: the result under its saved value.
                    cx.emit(AdjustEvent::Drawn { key, picture: Some(picture).into() });
                } else if self.status.as_ref().is_some_and(|s| s.key == key) {
                    self.histogram = Some(histogram);
                    self.viewer.update(cx, |v, cx| v.settle(picture, marks, cx));
                }
                cx.notify();
            }
            Heard::Marks(marks) => {
                let marks = marks.map(|m| self.taken(m));
                if self.controls.is_some() {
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
                self.sync_tracks(&status, window, cx);
                let reframe = status.value.reframe;
                self.viewer.update(cx, |v, cx| v.reframe_shown(reframe, cx));
                self.status = Some(status);
                self.turn_before(cx);
                cx.notify();
            }
            Update::DropMarked => self.viewer.update(cx, |v, cx| v.drop_flat(cx)),
            Update::Histogram { key, histogram } => {
                if self.status.as_ref().is_some_and(|s| s.key == key) {
                    self.histogram = Some(histogram);
                    cx.notify();
                }
            }
            Update::Closed { key, redraw } => {
                if self.status.as_ref().is_some_and(|s| s.key == key) {
                    self.status = None;
                }
                cx.emit(AdjustEvent::Closed { key, redraw });
            }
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
        let Some(controls) = &self.controls else { return };
        let panel = controls.panel;
        for (slider, state) in &controls.sliders {
            if controls.drag == Drag::Track(*slider) {
                continue;
            }
            let value = slider.get(&status.value.adjustments, &panel);
            let at = slider.spec(&panel).position(value) as f32;
            if (state.read(cx).value().start() - at).abs() > TRACK_STEP / 2.0 {
                state.update(cx, |s, cx| s.set_value(at, window, cx));
            }
        }
    }

    fn on_slider(&mut self, slider: Slider, event: &SliderEvent, cx: &mut Context<Self>) {
        let Some(controls) = &mut self.controls else { return };
        let panel = controls.panel;
        let spec = slider.spec(&panel);
        match event {
            SliderEvent::Change(at) => {
                controls.set_drag(Drag::Track(slider));
                let value = spec.snap(spec.value_at(f64::from(at.start())));
                self.set(slider, value, cx);
                self.sync_clip_only();
            }
            SliderEvent::Release(_) => {
                controls.set_drag(Drag::Idle);
                self.commit();
            }
        }
    }
}

/// The tracks of `panel`'s sliders, each heard by the panel.
fn controls(panel: Panel, cx: &mut Context<Adjust>) -> Controls {
    let mut sliders = Vec::new();
    let mut subscriptions = Vec::new();
    for slider in panel.groups().into_iter().flat_map(|(_, s)| s) {
        let at = slider.spec(&panel).position(slider.neutral(&panel)) as f32;
        let state =
            cx.new(|_| SliderState::new().min(0.0).max(1.0).step(TRACK_STEP).default_value(at));
        subscriptions.push(cx.subscribe(&state, move |this, _, event: &SliderEvent, cx| {
            this.on_slider(slider, event, cx)
        }));
        sliders.push((slider, state));
    }
    Controls { panel, sliders, drag: Drag::Idle, _subscriptions: subscriptions }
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

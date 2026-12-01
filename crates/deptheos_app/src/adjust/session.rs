//! Adjust for both apps behind one object: the [`Machine`] and what it asks
//! for, as `PaintSession` wraps paint's (ADR-153).
//!
//! Every call and result goes through [`Machine::on`] under one lock, and
//! its updates are queued in order and delivered after the lock is
//! released, one at a time, so an observer that calls back in can't
//! deadlock. The observer is called on the app's, the pool's or the store's
//! thread.
//!
//! The machine's requests run here: the GPU copies are made and drawn on
//! the pool's interactive lane, each write and the open's read on the store
//! thread, in order with the Library's other writes. A result counts only
//! while its request is current: the machine drops a stale one, and a
//! stale upload's copies are freed.

use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Condvar, Mutex, Weak};
use std::time::{Duration, Instant};

use deptheos_core::cancel::Cancel;
use deptheos_render::reframe::{Size, Tilt};
use deptheos_render::{Adjustments, Reframe};

use super::copies::{GpuCopies, RenderMemory};
use super::crop::CropFrame;
use super::eyedropper::eyedrop;
use super::histogram::{self, Histogram};
use super::machine::{Action, AdjustClosed, Event, Machine, Phase, Report, RequestId, Status};
use super::marks::{ClipView, End, Marks};
use super::preview::{Draft, FlatPicture, FlatSlot, Region, Shown, Tier};
use super::sliders::{Panel, Slider};
use super::timing::{FullDraw, Timing, ViewDraw};
use crate::engine::orient::Orient;
use crate::engine::present::ToDisplay;
use crate::engine::store::store;
use crate::engine::straightened;
use crate::engine::work::{self, Key, Lane};
use crate::library::adjustments::rules::{pasted, reset_all};
use crate::library::adjustments::{RenderAdjustments, Unread, Writes};
use crate::library::history::History;
use crate::paint::Flattened;
use crate::view::{Framing, Pane};
use crate::words::say;
use crate::{CompletedStack, Engine, Look, PresentedImage, RenderId};

/// Hears the session's updates, in order, each once.
pub trait Observer: Send + Sync {
    fn update(&self, update: Update);

    /// Hears what the session measured, for the replay; apps don't. Called
    /// under the session's locks: it must not call back in.
    fn timed(&self, _timing: Timing<'_>) {}
}

/// What the app hears.
pub enum Update {
    /// Where Adjust stands; once per change.
    Status(Status),
    /// A tick of the drag preview: shown over the settled picture until
    /// the next, its clipping shown as [`Status::clips`] says. Its pixels
    /// go back with [`AdjustSession::give_back`].
    Preview { picture: FlatPicture, histogram: Histogram },
    /// The settled picture of the view on screen, ahead of the full one:
    /// shown in place of the preview. At fit it is drawn from the reduced
    /// copy without Texture and Sharpening; past 50% it is that window of
    /// the full picture. Its pixels go back with
    /// [`AdjustSession::give_back`].
    OnScreen { picture: FlatPicture, histogram: Histogram },
    /// The full picture of render `key` under its value: in place of the
    /// viewer's display and every preview. Its histogram's clipping is
    /// counted over every pixel ([`super::Counted::Full`]), or on the small draw
    /// until [`Update::Histogram`] has it ([`super::Counted::Small`]). At an angle
    /// it is the whole canvas. `marks` are the overlay's, over it as
    /// [`Update::Marks`] are.
    Settled {
        key: RenderId,
        picture: PresentedImage,
        histogram: Histogram,
        marks: Option<FlatPicture>,
    },
    /// The overlay's marks over the settled picture, in place of those
    /// before; `None` takes them off. Clear but where the picture clips:
    /// drawn over it only while no preview is, and never over Before. A
    /// preview takes them off too. Their pixels go back with
    /// [`AdjustSession::give_back`].
    Marks(Option<FlatPicture>),
    /// The preview or marks on screen show clipping that no longer counts,
    /// as when Adjust is no longer ready: they go, a preview too, and the
    /// settled picture shows as it is, even one of an older value.
    DropMarked,
    /// The histogram of render `key`, its full picture already on screen:
    /// as opened, clipping counted on the small draw; after
    /// [`Update::Settled`], over every pixel.
    Histogram { key: RenderId, histogram: Histogram },
    /// Adjust left render `key`, its last write in. `redraw`: the screen
    /// doesn't show its saved value, so the viewer draws it again.
    Closed { key: RenderId, redraw: bool },
    /// Render `key`'s thumbnail was drawn again under its adjustments: the
    /// app reads it again.
    Rewritten(RenderId),
    /// Something to tell the user: a refused eyedropper, a damaged file,
    /// a failed write.
    Notice(String),
}

impl Update {
    /// Its name in a log line.
    fn name(&self) -> &'static str {
        match self {
            Self::Status(_) => "status",
            Self::Preview { .. } => "preview",
            Self::OnScreen { .. } => "on screen",
            Self::Settled { .. } => "settled",
            Self::Marks(_) => "marks",
            Self::DropMarked => "drop marked",
            Self::Histogram { .. } => "histogram",
            Self::Closed { .. } => "closed",
            Self::Rewritten(_) => "rewritten",
            Self::Notice(_) => "notice",
        }
    }
}

/// A drawing waiting for the machine's [`Action::Show`].
enum Drawn {
    Preview { picture: FlatPicture, histogram: Histogram },
    OnScreen { picture: FlatPicture, histogram: Histogram },
    Settled { key: RenderId, picture: PresentedImage, histogram: Histogram, laid: Option<Laid> },
    Histogram { key: RenderId, histogram: Histogram },
    Marks(Laid),
}

/// Where a layer of marks goes: the stored pixels it covers and its size.
type Placed = (Region, [u32; 2]);

/// The settled picture's marks, kept while they are over it, its framing,
/// and where the layer last asked for goes.
struct Kept {
    marks: Arc<Marks>,
    framing: Framing,
    placed: Placed,
}

/// Marks found, and their layer for the view.
struct Laid {
    kept: Kept,
    layer: FlatPicture,
}

/// What a value of a render draws with: `shown` on screen, in the
/// screen's space, and `counted`, the same in sRGB, which the histogram
/// counts whatever the screen (the same as `shown` but on Display P3).
struct Drawing {
    shown: deptheos_render::dng_render::Constants,
    counted: deptheos_render::dng_render::Constants,
}

/// The GPU copies, of render `key`, made by the upload of `epoch`.
struct Held {
    epoch: u64,
    key: RenderId,
    copies: GpuCopies,
}

/// The GPU copies held, and the latest epoch freed: an upload of that
/// epoch or older that lands after its free is dropped.
#[derive(Default)]
struct Gpu {
    held: Option<Held>,
    freed: u64,
}

/// An open whose adjustments are being read, before the machine hears it.
struct Reading {
    token: u64,
    key: RenderId,
    stack: Arc<CompletedStack>,
}

/// The render open and what the session keeps of it.
#[derive(Clone)]
struct Opened {
    key: RenderId,
    stack: Arc<CompletedStack>,
    panel: Panel,
}

/// What the app shows of the picture it holds, on that picture's canvas.
#[derive(Clone, Copy)]
struct Viewed {
    shown: Shown,
    angle: f64,
}

impl Viewed {
    /// The same part of the screen on `framing`'s canvas.
    fn on(&self, framing: &Framing) -> Shown {
        let Self { shown, angle } = *self;
        Shown { visible: framing.over(angle, shown.visible).unwrap_or(shown.visible), ..shown }
    }
}

struct Core {
    machine: Machine,
    reading: Option<Reading>,
    reads: u64,
    /// The render whose requests the machine's actions are, the one left
    /// until an open's upload names the next.
    current: Option<Opened>,
    /// An open the machine has heard, until its first upload.
    next: Option<Opened>,
    /// Every render opened since its close, for the close's thumbnail.
    stacks: HashMap<RenderId, Arc<CompletedStack>>,
    /// Renders written since they opened: their thumbnails are drawn again
    /// on close.
    changed: HashSet<RenderId>,
    shown: Option<Viewed>,
    /// Let go before any draw of a picture.
    kept: Option<Kept>,
    /// The latest layer of `kept` asked for; a change drops it.
    layers: u64,
    /// The latest upload and its copies' epoch, until freed.
    upload: Option<(RequestId, u64)>,
    epoch: u64,
    /// The last full draw asked for, the full picture's or its marks':
    /// canceled once the machine no longer wants it, so a tick doesn't
    /// wait for the copies until it ends.
    full: Option<(RequestId, Cancel)>,
    drawn: HashMap<RequestId, Drawn>,
    writes: HashMap<RenderId, Writes>,
    eyedrops: u64,
}

impl Core {
    /// What the viewer shows, on the canvas of `value` of `open`: all of
    /// it until the viewer says.
    fn shown_on(&self, open: &Opened, value: &RenderAdjustments) -> Shown {
        match self.shown {
            Some(viewed) => viewed.on(&self.framing(open, value)),
            None => whole(&open.stack, value.reframe),
        }
    }

    /// The canvas the pictures of `value` of `open` are drawn on.
    fn framing(&self, open: &Opened, value: &RenderAdjustments) -> Framing {
        let framing = Framing::of(size_of(&open.stack), value.reframe, Pane::Crop);
        let pin = self.machine.pin().filter(|_| self.machine.is_on(&open.key));
        pin.map_or(framing, |pin| framing.pinned(pin))
    }

    /// The token of full draw `id`, which the machine asks for now.
    fn begin_full(&mut self, id: RequestId) -> Cancel {
        let cancel = work::root().child();
        if let Some((_, last)) = self.full.replace((id, cancel.clone())) {
            last.cancel();
        }
        cancel
    }

    /// Cancel the last full draw once it isn't wanted.
    fn drop_unwanted(&mut self) {
        let machine = &self.machine;
        let unwanted = |id: RequestId| !machine.wants_full(id) && !machine.is_marking(id);
        if let Some((id, cancel)) = self.full.take_if(|(id, _)| unwanted(*id)) {
            tracing::debug!("adjust: full draw {id:?} over or canceled");
            cancel.cancel();
        }
    }

    /// Let go of the marks kept; a layer of them being made is stale.
    fn let_go_of_marks(&mut self) {
        self.kept = None;
        self.layers += 1;
    }
}

#[derive(Default)]
struct Outbox {
    queue: VecDeque<Update>,
    delivering: bool,
}

struct Inner {
    engine: Arc<Engine>,
    history: Arc<History>,
    observer: Arc<dyn Observer>,
    core: Mutex<Core>,
    /// Woken after every event, for [`close`].
    changed: Condvar,
    copies: Mutex<Gpu>,
    outbox: Mutex<Outbox>,
    slot: FlatSlot,
    /// The device runs hot: ticks at fit are drawn smaller (ADR-138).
    hot: AtomicBool,
    me: Weak<Inner>,
}

/// Adjust, one render at a time: create one per app.
pub struct AdjustSession {
    inner: Arc<Inner>,
}

/// How long [`close`] waits for a session to leave and its
/// writes to land.
const CLOSE_WAIT: Duration = Duration::from_secs(10);

impl AdjustSession {
    pub fn new(engine: Arc<Engine>, history: Arc<History>, observer: Arc<dyn Observer>) -> Self {
        let library = history.root().to_path_buf();
        let inner = Arc::new_cyclic(|me: &Weak<Inner>| Inner {
            engine,
            history,
            observer,
            core: Mutex::new(Core {
                machine: Machine::new(),
                reading: None,
                reads: 0,
                current: None,
                next: None,
                stacks: HashMap::new(),
                changed: HashSet::new(),
                shown: None,
                kept: None,
                layers: 0,
                upload: None,
                epoch: 0,
                full: None,
                drawn: HashMap::new(),
                writes: HashMap::new(),
                eyedrops: 0,
            }),
            changed: Condvar::new(),
            copies: Mutex::default(),
            outbox: Mutex::default(),
            slot: FlatSlot::default(),
            hot: AtomicBool::new(false),
            me: me.clone(),
        });
        let mut sessions = crate::lock(&SESSIONS);
        sessions.retain(|(_, s)| s.strong_count() > 0);
        sessions.push((library, Arc::downgrade(&inner)));
        drop(sessions);
        Self { inner }
    }

    /// `None` while Adjust is off; the last [`Update::Status`] or newer.
    pub fn status(&self) -> Option<Status> {
        crate::lock(&self.inner.core).machine.status()
    }

    /// The render adjusted, while Adjust is on.
    pub fn adjusting(&self) -> Option<RenderId> {
        crate::lock(&self.inner.core).machine.adjusting().cloned()
    }

    /// The panel of the render adjusted.
    pub fn panel(&self) -> Option<Panel> {
        crate::lock(&self.inner.core).current.as_ref().map(|o| o.panel)
    }

    /// Adjust render `key` of `stack`, its adjustments read first, after
    /// every write queued before. Another render open is left.
    pub fn open(&self, key: RenderId, stack: Arc<CompletedStack>) {
        let token = {
            let mut core = crate::lock(&self.inner.core);
            core.reads += 1;
            let token = core.reads;
            core.reading = Some(Reading { token, key: key.clone(), stack });
            token
        };
        let (history, me) = (self.inner.history.clone(), self.inner.me.clone());
        let _read = store().write(move || {
            let read = history
                .render(&key)
                .map_err(|e| {
                    tracing::warn!("adjust: render {} not read: {e}", key.as_str());
                    Unread::Unreachable
                })
                .and_then(|render| history.adjustments(&render));
            if let Some(inner) = me.upgrade() {
                inner.opened(token, read);
            }
        });
    }

    /// What the viewer shows, for the next preview and the overlay's
    /// marks, on the canvas of `angle`, which the picture it holds was
    /// drawn at (0 until one settles at another). Each draw moves it to
    /// its own value's canvas.
    pub fn view(&self, shown: Shown, angle: f64) {
        let mut core = crate::lock(&self.inner.core);
        core.shown = Some(Viewed { shown, angle });
        self.inner.lay(&mut core);
    }

    /// The clipping overlay on or off ([`Status::clips`]).
    pub fn toggle_clipping(&self) {
        self.inner.on(Event::ToggleClipping);
    }

    /// Show only what clips at `end`, during a drag, until `None` or the
    /// change ends.
    pub fn clip_only(&self, end: Option<End>) {
        self.inner.on(Event::ClipOnly(end));
    }

    /// The value shown moves; a change goes on until [`Self::commit`].
    pub fn set(&self, value: RenderAdjustments) {
        self.inner.on(Event::Set(value));
    }

    /// `slider` moves to `value`, clamped to its range.
    pub fn set_slider(&self, slider: Slider, value: f64) {
        self.inner.change(false, |current, panel| RenderAdjustments {
            adjustments: slider.set(&current.adjustments, panel, value),
            ..current.clone()
        });
    }

    /// The reframe moves (a crop handle, a turn, a flip); a change goes on
    /// until [`Self::commit`].
    pub fn set_reframe(&self, reframe: Reframe) {
        self.inner.change(false, |current, _| RenderAdjustments { reframe, ..current.clone() });
    }

    /// The reframe turns to `angle` as the person sees it, its crop kept on
    /// the picture from how it was when the change began
    /// ([`CropFrame::straightened`]), so going back restores it; unmoved by
    /// an angle no crop fits at. A change goes on until [`Self::commit`].
    pub fn straighten(&self, angle: f64) {
        self.inner.straighten(angle);
    }

    /// The change ends: written and undoable if the value moved.
    pub fn commit(&self) {
        self.inner.on(Event::Commit);
    }

    pub fn undo(&self) {
        self.inner.on(Event::Undo);
    }

    pub fn redo(&self) {
        self.inner.on(Event::Redo);
    }

    /// Every slider to neutral in the latest process, the reframe kept: one
    /// change.
    pub fn reset_all(&self) {
        self.inner.change(true, |current, _| reset_all(current));
    }

    /// `slider` to its default: one change.
    pub fn reset(&self, slider: Slider) {
        self.inner.change(true, |current, panel| RenderAdjustments {
            adjustments: slider.reset(&current.adjustments, panel),
            ..current.clone()
        });
    }

    /// `copied`'s sliders onto the render adjusted (ADR-144): one change.
    pub fn paste(&self, copied: Adjustments) {
        self.inner.change(true, |current, panel| pasted(&copied, current, panel.kind));
    }

    /// Set the white balance from the stored pixels under `at`, a point on
    /// the picture as shown under its reframe: one change, or a notice of
    /// why not.
    pub fn eyedrop(&self, at: (f64, f64)) {
        self.inner.eyedrop(at);
    }

    /// Open the render again after its open or a draw failed.
    pub fn retry(&self) {
        self.inner.on(Event::Retry);
    }

    /// Leave Adjust, a change in progress committed, and drop an open
    /// still being read.
    pub fn leave(&self) {
        self.inner.on_after(Event::Leave, |core| core.reading = None);
    }

    /// The app went to the background, or memory ran low: the GPU copies
    /// are freed, the values kept.
    pub fn away(&self) {
        self.inner.on(Event::Away);
    }

    /// The app came back, or memory is no longer short: the GPU copies
    /// are made again.
    pub fn back(&self) {
        self.inner.on(Event::Back);
    }

    /// Before: `key` as stored, with its paint and none of its
    /// adjustments, turned and flipped as `reframe` is (its crop is the
    /// app's). Paint that can't be read leaves it unpainted. Blocks: call
    /// it off the UI thread.
    pub fn before(
        &self,
        key: &RenderId,
        stack: &Arc<CompletedStack>,
        reframe: Reframe,
    ) -> crate::Result<PresentedImage> {
        let painted = match self.inner.painted(key, stack).map(|rx| rx.recv()) {
            Some(Ok(Ok(Some(pixels)))) => Some(pixels),
            Some(Ok(Err(e))) => {
                tracing::warn!("adjust: Before drawn without its paint: {e}");
                None
            }
            _ => None,
        };
        let pixels = painted.as_deref().unwrap_or(&stack.pixels);
        let image = self.inner.engine.present_pixels(Look::stored(stack), pixels)?;
        let picture = Size { width: stack.width, height: stack.height };
        Ok(Orient::of(reframe, picture).presented(image))
    }

    /// Whether the device runs hot (a serious or critical thermal state):
    /// a drag's ticks at fit are then drawn smaller.
    pub fn set_hot(&self, hot: bool) {
        if self.inner.hot.swap(hot, Ordering::Relaxed) != hot {
            tracing::debug!("adjust: ticks at fit drawn {}", if hot { "smaller" } else { "full" });
        }
    }

    /// Memory runs short: the preview's copies go at a moderate shed, all
    /// of them at a critical one (ADR-114).
    pub fn shed(&self, level: crate::engine::memory::Shed) {
        self.inner.on(Event::Shed(level));
    }

    /// The stored picture with its paint changed (Retouch's generation
    /// moved): its copies are made again.
    pub fn stored_changed(&self) {
        self.inner.on(Event::StoredChanged);
    }

    /// A preview's or the marks' pixels, replaced on screen, for the next tick.
    pub fn give_back(&self, picture: FlatPicture) {
        self.inner.slot.give_back(picture);
    }

    /// Proof that none of `ids` is adjusted or has a write pending, now.
    pub fn closed(&self, ids: &[RenderId]) -> Option<AdjustClosed> {
        crate::lock(&self.inner.core).machine.closed(ids)
    }
}

/// Every session made, held weakly, by its Library's root, for [`close`].
static SESSIONS: Mutex<Vec<(PathBuf, Weak<Inner>)>> = Mutex::new(Vec::new());

/// Renders `ids` of `library` are about to be deleted: each session leaves
/// any it adjusts, and their writes land, waiting up to [`CLOSE_WAIT`]
/// ([`History::close_paint`]). Never on the store thread, which the writes
/// need: there it is logged and skipped.
pub(crate) fn close(library: &Path, ids: &[RenderId]) -> AdjustClosed {
    let sessions: Vec<Arc<Inner>> = {
        let mut sessions = crate::lock(&SESSIONS);
        sessions.retain(|(_, s)| s.strong_count() > 0);
        sessions.iter().filter(|(l, _)| l == library).filter_map(|(_, s)| s.upgrade()).collect()
    };
    if !sessions.is_empty() && store().is_current() {
        tracing::error!(
            "adjust asked to close {} renders from the store thread: skipped",
            ids.len()
        );
        debug_assert!(false, "adjust closed on the store thread");
    } else {
        for session in sessions {
            session.close(ids);
        }
    }
    AdjustClosed::none_open()
}

impl Inner {
    /// Leave Adjust if it is on one of `ids`, or drop an open of one
    /// being read, then wait for their writes.
    fn close(&self, ids: &[RenderId]) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            if core.reading.as_ref().is_some_and(|r| ids.contains(&r.key)) {
                core.reading = None;
            }
            if ids.iter().any(|id| core.machine.is_on(id)) {
                self.feed(&mut core, Event::Leave, &mut updates);
                crate::lock(&self.outbox).queue.extend(updates);
            }
        }
        self.changed.notify_all();
        self.deliver();
        let until = Instant::now() + CLOSE_WAIT;
        let mut core = crate::lock(&self.core);
        while core.machine.closed(ids).is_none() {
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                tracing::error!("adjust: renders still open or writing after {CLOSE_WAIT:?}");
                return;
            }
            core = match self.changed.wait_timeout(core, left) {
                Ok((core, _)) => core,
                Err(e) => e.into_inner().0,
            };
        }
    }

    /// `key`'s pixels with paint, from the Library's paint worker; `None`
    /// when nothing is painted or no worker runs.
    fn painted(&self, key: &RenderId, stack: &Arc<CompletedStack>) -> Option<Receiver<Flattened>> {
        crate::paint::worker::flatten(self.history.root(), key.clone(), stack.clone())
    }

    fn on(&self, event: Event) {
        self.on_after(event, |_| {});
    }

    /// `event` to the machine after `before`, under the same lock.
    fn on_after(&self, event: Event, before: impl FnOnce(&mut Core)) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            before(&mut core);
            self.feed(&mut core, event, &mut updates);
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
    }

    /// `event` to the machine, its actions carried out, under the lock.
    fn feed(&self, core: &mut Core, event: Event, updates: &mut Vec<Update>) {
        let actions = core.machine.on(event);
        // Before a free, so a draw it ends sees its token canceled.
        core.drop_unwanted();
        for action in actions {
            self.act(core, action, updates);
        }
    }

    /// A change of the value shown made by `to` from it and the panel,
    /// committed if `commit`.
    fn change(
        &self,
        commit: bool,
        to: impl FnOnce(&RenderAdjustments, &Panel) -> RenderAdjustments,
    ) {
        self.change_if(|_| true, commit, to);
    }

    /// [`Self::change`], if `current` holds under the same lock.
    fn change_if(
        &self,
        current: impl FnOnce(&Core) -> bool,
        commit: bool,
        to: impl FnOnce(&RenderAdjustments, &Panel) -> RenderAdjustments,
    ) {
        self.change_from(commit, |core, value, open| current(core).then(|| to(value, &open.panel)));
    }

    /// [`AdjustSession::straighten`].
    fn straighten(&self, angle: f64) {
        self.change_from(false, |core, value, open| {
            let began = core.machine.committed()?.reframe;
            let reframe = CropFrame::of(size_of(&open.stack), began).straightened(angle)?;
            Some(RenderAdjustments { reframe, ..value.clone() })
        });
    }

    /// A change of the value shown to what `to` makes of it, if anything,
    /// under one lock, committed if `commit`.
    fn change_from(
        &self,
        commit: bool,
        to: impl FnOnce(&Core, &RenderAdjustments, &Opened) -> Option<RenderAdjustments>,
    ) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            let (Some(status), Some(open)) = (core.machine.status(), core.current.clone()) else {
                return;
            };
            if status.key != open.key {
                return;
            }
            let Some(value) = to(&core, &status.value, &open) else { return };
            self.feed(&mut core, Event::Set(value), &mut updates);
            if commit {
                self.feed(&mut core, Event::Commit, &mut updates);
            }
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
    }

    fn act(&self, core: &mut Core, action: Action, updates: &mut Vec<Update>) {
        match action {
            Action::UploadReduced(id) => {
                if let Some(next) = core.next.take() {
                    core.current = Some(next);
                }
                let Some(open) = core.current.clone() else { return };
                core.epoch += 1;
                core.upload = Some((id, core.epoch));
                self.upload(id, core.epoch, open);
            }
            Action::FreeGpu => {
                core.let_go_of_marks();
                core.upload = None;
                self.free(core.epoch);
            }
            Action::TrimPreview => self.trim(),
            Action::DrawPreview { id, value, clips } => {
                core.let_go_of_marks();
                let Some(open) = core.current.clone() else { return };
                let shown = core.shown_on(&open, &value);
                self.draw(id, open, value, shown, clips);
            }
            Action::DrawFull { id, value, marks } => {
                core.let_go_of_marks();
                let Some(open) = core.current.clone() else { return };
                // Leaving, the view on screen is not shown.
                let shown = core.shown.filter(|_| core.machine.is_settling(id));
                let shown = shown.map(|viewed| viewed.on(&core.framing(&open, &value)));
                let cancel = core.begin_full(id);
                self.settle(id, open, value, shown, marks, cancel);
            }
            Action::DrawMarks { id, value } => {
                core.let_go_of_marks();
                let Some(open) = core.current.clone() else { return };
                let cancel = core.begin_full(id);
                self.mark(id, open, value, cancel);
            }
            Action::ClearMarks => {
                core.let_go_of_marks();
                updates.push(Update::Marks(None));
            }
            Action::DropMarked => {
                core.let_go_of_marks();
                updates.push(Update::DropMarked);
            }
            Action::CountHistogram { id, value } => {
                let Some(open) = core.current.clone() else { return };
                self.count(id, open, value);
            }
            Action::CountClipping { id, value } => {
                let Some(open) = core.current.clone() else { return };
                let cancel = core.begin_full(id);
                self.clip(id, open, value, cancel);
            }
            Action::Show(id) => match core.drawn.remove(&id) {
                Some(Drawn::Preview { picture, histogram }) => {
                    updates.push(Update::Preview { picture, histogram })
                }
                Some(Drawn::OnScreen { picture, histogram }) => {
                    updates.push(Update::OnScreen { picture, histogram })
                }
                Some(Drawn::Settled { key, picture, histogram, laid }) => {
                    let marks = laid.and_then(|laid| self.keep(core, laid));
                    updates.push(Update::Settled { key, picture, histogram, marks })
                }
                Some(Drawn::Marks(laid)) => {
                    if let Some(layer) = self.keep(core, laid) {
                        updates.push(Update::Marks(Some(layer)));
                    }
                }
                Some(Drawn::Histogram { key, histogram }) => {
                    updates.push(Update::Histogram { key, histogram })
                }
                None => tracing::error!("adjust: nothing drawn to show for {id:?}"),
            },
            Action::Write { key, id, value } => {
                core.changed.insert(key.clone());
                let writes = core
                    .writes
                    .entry(key.clone())
                    .or_insert_with(|| self.history.adjustment_writes(&key));
                let write = writes.send(value);
                let (me, words) = (self.me.clone(), self.engine.words().clone());
                let _written = store().write(move || {
                    let event = match write.save() {
                        Ok(_) => Event::Written { key, id },
                        Err(e) => {
                            tracing::warn!("adjust: render {} not written: {e}", key.as_str());
                            Event::WriteFailed { key, id, why: say!(&words, "adjust-write-failed") }
                        }
                    };
                    if let Some(inner) = me.upgrade() {
                        inner.on(event);
                    }
                });
            }
            Action::Report(Report::Status(status)) => updates.push(Update::Status(*status)),
            Action::Report(Report::WriteFailed { why, .. }) => updates.push(Update::Notice(why)),
            Action::Report(Report::Closed { key, redraw }) => {
                core.writes.remove(&key);
                let stack = core.stacks.remove(&key);
                if core.current.as_ref().is_some_and(|o| o.key == key) {
                    core.current = None;
                }
                if let (true, Some(stack)) = (core.changed.remove(&key), stack) {
                    self.rewrite(key.clone(), stack);
                }
                updates.push(Update::Closed { key, redraw });
                // An open dropped while waiting on this close leaves its own.
                if core.machine.is_closed() {
                    core.next = None;
                    core.stacks.clear();
                }
            }
        }
    }

    /// The open's read is in: the machine hears it, if it is still the
    /// open asked for.
    fn opened(&self, token: u64, read: Result<RenderAdjustments, Unread>) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            if core.reading.as_ref().is_none_or(|r| r.token != token) {
                return;
            }
            let Reading { key, stack, .. } = core.reading.take().expect("matched above");
            let words = self.engine.words();
            let value = match read {
                Ok(value) => value,
                Err(Unread::Damaged) => {
                    updates.push(Update::Notice(say!(words, "adjust-unread-damaged")));
                    RenderAdjustments::NONE
                }
                Err(Unread::Unreachable) => {
                    updates.push(Update::Notice(say!(words, "adjust-unread-unreachable")));
                    crate::lock(&self.outbox).queue.extend(updates);
                    drop(core);
                    self.deliver();
                    return;
                }
            };
            let panel = Panel::of(&stack);
            core.stacks.insert(key.clone(), stack.clone());
            core.next = Some(Opened { key: key.clone(), stack, panel });
            core.shown = None;
            self.feed(&mut core, Event::Open { key, value }, &mut updates);
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
    }

    /// Make `open`'s GPU copies on the pool, from its stored pixels with
    /// paint, unless what iOS has left can't hold them.
    fn upload(&self, id: RequestId, epoch: u64, open: Opened) {
        let me = self.me.clone();
        let key = Key::of("adjust-upload", (open.key.as_str().to_string(), epoch));
        work::pool()
            .run(Lane::Interactive, key, work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let event = match inner.make(&open) {
                    Ok(copies) => {
                        inner.install(id, Held { epoch, key: open.key, copies });
                        Event::ReducedReady(id)
                    }
                    Err(why) => Event::ReducedFailed { id, why },
                };
                inner.on(event);
            })
            .detach();
    }

    /// Hold upload `id`'s copies, unless it is stale or freed, or a newer
    /// upload's are held.
    fn install(&self, id: RequestId, held: Held) {
        let current = crate::lock(&self.core).upload == Some((id, held.epoch));
        let mut gpu = crate::lock(&self.copies);
        let newer = gpu.held.as_ref().is_none_or(|h| h.epoch < held.epoch);
        if current && held.epoch > gpu.freed && newer {
            gpu.held = Some(held);
        }
    }

    fn make(&self, open: &Opened) -> Result<GpuCopies, String> {
        let (engine, words) = (&self.engine, self.engine.words());
        let stack = &open.stack;
        let texel = if stack.is_linear() { 8 } else { 16 };
        let need = RenderMemory::of(stack.width, stack.height, texel);
        if let Some(limit) = crate::engine::memory::limit()
            && need.added() > limit
        {
            tracing::info!("adjust: {need} won't fit in {} MB", limit >> 20);
            return Err(say!(words, "adjust-no-memory"));
        }
        let painted = match self.painted(&open.key, stack).map(|rx| rx.recv()) {
            None | Some(Ok(Ok(None))) => None,
            Some(Ok(Ok(Some(pixels)))) => Some(pixels),
            Some(Ok(Err(e))) => {
                tracing::warn!("adjust: render {}'s paint not read: {e}", open.key.as_str());
                return Err(crate::words::explain::Explain::explain(&e, words).text(words));
            }
            Some(Err(_)) => {
                tracing::warn!("adjust: the paint worker stopped before flattening");
                return Err(say!(words, "adjust-open-failed"));
            }
        };
        let pixels = painted.as_deref().unwrap_or(&stack.pixels);
        let generation = engine.generations().of(&open.key);
        GpuCopies::make(engine, stack, pixels, generation).map_err(|e| {
            tracing::warn!("adjust: render {}'s copies not made: {e}", open.key.as_str());
            say!(words, "adjust-open-failed")
        })
    }

    /// Free the copies of uploads up to `epoch` and the preview's buffers,
    /// on the pool, after any draw from them.
    fn free(&self, epoch: u64) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-free", epoch), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let mut gpu = crate::lock(&inner.copies);
                gpu.freed = gpu.freed.max(epoch);
                let held = gpu.held.take_if(|h| h.epoch <= epoch);
                drop(gpu);
                inner.slot.clear();
                if held.is_some() {
                    drop(held);
                    deptheos_gpu::trim_pools(0);
                    tracing::debug!("adjust: GPU copies freed");
                }
            })
            .detach();
    }

    /// Let go of the preview's copies on the pool, after the draw in
    /// flight.
    fn trim(&self) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-trim", 0), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                if let Some(held) = crate::lock(&inner.copies).held.as_mut() {
                    held.copies.trim_preview();
                }
                inner.slot.clear();
                deptheos_gpu::trim_pools(0);
                tracing::debug!("adjust: the preview's copies freed");
            })
            .detach();
    }

    /// Keep `laid`'s marks, for the next views' layers, and return its
    /// layer to show; neither if the overlay is off by now.
    fn keep(&self, core: &mut Core, Laid { kept, layer }: Laid) -> Option<FlatPicture> {
        if core.machine.clips() != ClipView::Overlay {
            self.slot.give_back(layer);
            return None;
        }
        core.let_go_of_marks();
        core.kept = Some(kept);
        // The view may have moved since.
        self.lay(core);
        Some(layer)
    }

    /// Let go of drawing `id` if it wasn't shown: it is stale.
    fn discard(&self, core: &mut Core, id: RequestId) {
        match core.drawn.remove(&id) {
            Some(Drawn::Preview { picture, .. } | Drawn::OnScreen { picture, .. }) => {
                self.slot.give_back(picture)
            }
            Some(Drawn::Settled { laid: Some(laid), .. } | Drawn::Marks(laid)) => {
                self.slot.give_back(laid.layer)
            }
            _ => {}
        }
    }

    /// Make the kept marks' layer for the view on the pool, unless it goes
    /// where the last one does. It shows if it is still the latest.
    fn lay(&self, core: &mut Core) {
        let (Some(kept), Some(viewed)) = (core.kept.as_mut(), core.shown) else { return };
        let placed = kept.marks.placed(viewed.on(&kept.framing));
        if placed == kept.placed {
            return;
        }
        kept.placed = placed;
        let marks = Arc::downgrade(&kept.marks);
        core.layers += 1;
        let (token, me) = (core.layers, self.me.clone());
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-layer", token), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                if crate::lock(&inner.core).layers != token {
                    return;
                }
                let Some(marks) = marks.upgrade() else { return };
                let layer = marks.layer(placed, &inner.slot);
                drop(marks);
                inner.show_layer(layer, |core| core.layers == token);
            })
            .detach();
    }

    /// Show `layer` if `current`, queued under the lock so no newer update
    /// goes before it.
    fn show_layer(&self, layer: FlatPicture, current: impl FnOnce(&Core) -> bool) {
        let core = crate::lock(&self.core);
        if current(&core) {
            crate::lock(&self.outbox).queue.push_back(Update::Marks(Some(layer)));
            drop(core);
            self.deliver();
        } else {
            drop(core);
            tracing::debug!("adjust: a stale layer of marks dropped");
            self.slot.give_back(layer);
        }
    }

    /// `marks` of `value` of `open`, with their layer for the view as it
    /// is now.
    fn laid(&self, open: &Opened, value: &RenderAdjustments, marks: Marks) -> Laid {
        let (shown, framing) = {
            let core = crate::lock(&self.core);
            (core.shown_on(open, value), core.framing(open, value))
        };
        let placed = marks.placed(shown);
        let layer = marks.layer(placed, &self.slot);
        Laid { kept: Kept { marks: Arc::new(marks), framing, placed }, layer }
    }

    /// Find marks `id` over the full picture of `value` of `open` on the
    /// pool, those of the view first, from its own draw.
    fn mark(&self, id: RequestId, open: Opened, value: RenderAdjustments, cancel: Cancel) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-marks", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let found = match inner.marks(id, &open, &value, &cancel) {
                    Err(_) if cancel.is_canceled() => {
                        return tracing::debug!("adjust: marks canceled");
                    }
                    Ok(None) => return tracing::debug!("adjust: stale marks not found"),
                    Ok(Some(laid)) => Ok(laid),
                    Err(e) => Err(e),
                };
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let event = match found {
                        Ok(laid) => {
                            core.drawn.insert(id, Drawn::Marks(laid));
                            Event::Marked(id)
                        }
                        Err(e) => {
                            tracing::warn!("adjust: {}'s marks not found: {e}", open.key.as_str());
                            Event::MarkFailed(id)
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    inner.discard(&mut core, id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
            })
            .detach();
    }

    /// Marks `id`, the view's own shown on the way; `None` once the machine
    /// no longer wants them.
    fn marks(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        cancel: &Cancel,
    ) -> crate::Result<Option<Laid>> {
        let engine = &self.engine;
        let orient = Self::orient(open, value);
        let shown = {
            let core = crate::lock(&self.core);
            if !core.machine.is_marking(id) {
                return Ok(None);
            }
            core.shown_on(open, value)
        };
        let quick = {
            let mut gpu = crate::lock(&self.copies);
            let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
            let space = drawing.shown.output();
            copies.quick_layer(engine, &drawing.counted, shown, space, &self.slot)?
        };
        let quick = quick.oriented(&orient, &self.slot);
        self.show_layer(quick, |core| core.machine.is_marking(id));
        if !crate::lock(&self.core).machine.is_marking(id) {
            return Ok(None);
        }
        let marks = {
            let mut gpu = crate::lock(&self.copies);
            let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
            let full = copies.draw_full_until(engine, &drawing.counted, cancel)?;
            let bits = GpuCopies::find_marks(engine, &full, drawing.counted.tilt())?;
            Marks { bits, space: drawing.shown.output(), orient }
        };
        Ok(Some(self.laid(open, value, marks)))
    }

    /// Draw a preview tick of `value` of `open` at `shown` on the pool, its
    /// clipping shown as `clips` says.
    fn draw(
        &self,
        id: RequestId,
        open: Opened,
        value: RenderAdjustments,
        shown: Shown,
        clips: ClipView,
    ) {
        let me = self.me.clone();
        let mut laps = Laps::start();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-draw", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let queued = laps.lap();
                let shown = match inner.hot.load(Ordering::Relaxed) {
                    true => shown.hot(open.stack.width, open.stack.height),
                    false => shown,
                };
                let drawn = inner.drawing_shown(&open, &value, shown, Draft::Tick, clips);
                let drew = laps.lap();
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let ok = drawn.is_ok();
                    let event = match drawn {
                        Ok((picture, histogram)) => {
                            core.drawn.insert(id, Drawn::Preview { picture, histogram });
                            Event::PreviewDrawn(id)
                        }
                        Err(e) => {
                            tracing::warn!("adjust: a draw of {} failed: {e}", open.key.as_str());
                            let why = say!(inner.engine.words(), "adjust-draw-failed");
                            Event::DrawFailed { id, why }
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    let shown = ok && !core.drawn.contains_key(&id);
                    inner.observer.timed(Timing::Tick { value: &value, queued, drew, shown });
                    inner.discard(&mut core, id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
                tracing::debug!(queued, drew, delivered = laps.lap(), "adjust: a tick, ms");
            })
            .detach();
    }

    /// Draw full picture `id` on the pool, the view on screen first
    /// ([`Update::OnScreen`], while `id` is still the one settled on), so
    /// the screen settles within its budget though the whole takes longer
    /// (ADR-138). With `marks`, both have the overlay's.
    fn settle(
        &self,
        id: RequestId,
        open: Opened,
        value: RenderAdjustments,
        shown: Option<Shown>,
        marks: bool,
        cancel: Cancel,
    ) {
        let me = self.me.clone();
        let mut laps = Laps::start();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-settle", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let queued = laps.lap();
                if let Some(shown) = shown {
                    inner.on_screen(id, &open, &value, shown, marks);
                }
                let on_screen = laps.lap();
                let drawn = match inner.drawing(id, &open, &value, marks, &cancel) {
                    Err(_) if cancel.is_canceled() => {
                        inner.observer.timed(Timing::FullDropped);
                        return tracing::debug!("adjust: a full picture or its clipping canceled");
                    }
                    Ok(None) => return inner.observer.timed(Timing::FullDropped),
                    Ok(Some(drawn)) => Ok(drawn),
                    Err(e) => Err(e),
                };
                let full = laps.lap();
                match drawn {
                    Ok(drawn @ Drawn::Histogram { .. }) => {
                        inner.land(id, Some(drawn), Event::Clipped(id));
                    }
                    Ok(drawn) => inner.land(id, Some(drawn), Event::FullDrawn(id)),
                    Err(e) => {
                        tracing::warn!("adjust: a draw of {} failed: {e}", open.key.as_str());
                        let why = say!(inner.engine.words(), "adjust-draw-failed");
                        inner.land(id, None, Event::DrawFailed { id, why });
                    }
                }
                let delivered = laps.lap();
                tracing::debug!(queued, on_screen, full, delivered, "adjust: a settle, ms");
            })
            .detach();
    }

    /// Count the histogram of `value` of `open` on the pool, from the
    /// reduced copy.
    fn count(&self, id: RequestId, open: Opened, value: RenderAdjustments) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-count", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let counted = {
                    let mut gpu = crate::lock(&inner.copies);
                    Self::copies_for(&mut gpu, &open, &value).and_then(|(copies, drawing)| {
                        copies.histogram(
                            &inner.engine,
                            &drawing.counted,
                            value.reframe.crop,
                            Draft::Settled,
                        )
                    })
                };
                let mut updates = Vec::new();
                {
                    let mut core = crate::lock(&inner.core);
                    let event = match counted {
                        Ok(histogram) => {
                            core.drawn
                                .insert(id, Drawn::Histogram { key: open.key.clone(), histogram });
                            Event::Counted(id)
                        }
                        Err(e) => {
                            tracing::warn!(
                                "adjust: {}'s histogram not counted: {e}",
                                open.key.as_str()
                            );
                            Event::CountFailed(id)
                        }
                    };
                    inner.feed(&mut core, event, &mut updates);
                    core.drawn.remove(&id);
                    crate::lock(&inner.outbox).queue.extend(updates);
                }
                inner.changed.notify_all();
                inner.deliver();
            })
            .detach();
    }

    /// Count the clipping of `value` of `open` on the pool, over every pixel
    /// of a full draw in sRGB, the full picture on screen already showing
    /// it; then its histogram, from the reduced copy.
    fn clip(&self, id: RequestId, open: Opened, value: RenderAdjustments, cancel: Cancel) {
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-clip", id), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                if !crate::lock(&inner.core).machine.wants_full(id) {
                    return tracing::debug!("adjust: a stale clipping not counted");
                }
                let engine = &inner.engine;
                let crop = value.reframe.crop;
                let counted = {
                    let mut gpu = crate::lock(&inner.copies);
                    Self::copies_for(&mut gpu, &open, &value).and_then(|(copies, drawing)| {
                        let full = copies.draw_full_until(engine, &drawing.counted, &cancel)?;
                        let tilt = drawing.counted.tilt();
                        let clipping = histogram::clipping(engine, &full, tilt, crop)?;
                        let histogram =
                            copies.histogram(engine, &drawing.counted, crop, Draft::Settled)?;
                        Ok(histogram.with_clipping(clipping))
                    })
                };
                match counted {
                    Err(_) if cancel.is_canceled() => {
                        tracing::debug!("adjust: a clipping count canceled")
                    }
                    Ok(histogram) => {
                        let drawn = Drawn::Histogram { key: open.key.clone(), histogram };
                        inner.land(id, Some(drawn), Event::Clipped(id));
                    }
                    Err(e) => {
                        tracing::warn!("adjust: {}'s clipping not counted: {e}", open.key.as_str());
                        let why = say!(inner.engine.words(), "adjust-draw-failed");
                        inner.land(id, None, Event::DrawFailed { id, why });
                    }
                }
            })
            .detach();
    }

    /// The settled picture of `shown`, handed over at once if full picture
    /// `id` is still the one settled on; a failure waits for the full draw.
    fn on_screen(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        shown: Shown,
        marks: bool,
    ) {
        if !crate::lock(&self.core).machine.is_settling(id) {
            return;
        }
        let clips = if marks { ClipView::Overlay } else { ClipView::Off };
        let drawn = self.drawing_shown(open, value, shown, Draft::Settled, clips);
        self.drawn_on_screen(id, drawn);
    }

    /// The view on screen of full picture `id`, drawn or failed, to the
    /// machine.
    fn drawn_on_screen(&self, id: RequestId, drawn: crate::Result<(FlatPicture, Histogram)>) {
        match drawn {
            Ok((picture, histogram)) => {
                let drawn = Drawn::OnScreen { picture, histogram };
                self.land(id, Some(drawn), Event::OnScreenDrawn(id));
            }
            Err(e) => {
                tracing::warn!("adjust: a view on screen not drawn: {e}");
                self.land(id, None, Event::OnScreenFailed(id));
            }
        }
    }

    /// Hand the machine `event` of full picture `id`, with what was drawn
    /// for it to show, and deliver what follows.
    fn land(&self, id: RequestId, drawn: Option<Drawn>, event: Event) {
        let mut updates = Vec::new();
        {
            let mut core = crate::lock(&self.core);
            if let Some(drawn) = drawn {
                core.drawn.insert(id, drawn);
            }
            self.feed(&mut core, event, &mut updates);
            self.discard(&mut core, id);
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
    }

    /// Full picture `id` of `value` of `open`, its clipping counted over
    /// every pixel; `None` once the machine no longer wants it. On a
    /// Display P3 screen the clipping is counted over a second full draw,
    /// in sRGB: the picture is handed over before it, with the histogram
    /// of its value as the small draw has it, and this returns the one
    /// counted. The copies' lock is let go between the two, so a preview
    /// tick can draw. With `marks`, the overlay's are found in the draw
    /// the clipping is counted over, and the picture waits for them.
    fn drawing(
        &self,
        id: RequestId,
        open: &Opened,
        value: &RenderAdjustments,
        marks: bool,
        cancel: &Cancel,
    ) -> crate::Result<Option<Drawn>> {
        let engine = &self.engine;
        let crop = value.reframe.crop;
        let wanted = || crate::lock(&self.core).machine.wants_full(id);
        if !wanted() {
            tracing::debug!("adjust: a stale full picture not drawn");
            return Ok(None);
        }
        let count = |full: &wgpu::Texture, tilt: Option<&Tilt>| -> crate::Result<_> {
            let clipping = histogram::clipping(engine, full, tilt, crop)?;
            let bits = match marks {
                true => Some(GpuCopies::find_marks(engine, full, tilt)?),
                false => None,
            };
            Ok((clipping, bits))
        };
        let mut laps = Laps::start();
        let (waited, drew, presented, clipped);
        let (picture, counted, small) = {
            let mut gpu = crate::lock(&self.copies);
            waited = laps.lap();
            self.observer.timed(Timing::FullBegan);
            let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
            let full = copies.draw_full_until(engine, &drawing.shown, cancel)?;
            drew = laps.lap();
            let to = ToDisplay::drawn(drawing.shown.output());
            let picture = match drawing.shown.tilt() {
                None => engine.present_until(&full, &to, cancel)?,
                Some(_) => {
                    let window = straightened::canvas(value.reframe, size_of(&open.stack));
                    let limit = crate::engine::memory::limit();
                    straightened::present(engine, &full, &to, value.reframe, window, limit)?
                }
            };
            presented = laps.lap();
            let counted = match drawing.counted == drawing.shown {
                true => Some(count(&full, drawing.shown.tilt())?),
                false => None,
            };
            clipped = laps.lap();
            let small = match counted.is_none() && !marks {
                true => Some(copies.histogram(engine, &drawing.counted, crop, Draft::Settled)?),
                false => None,
            };
            ((picture, drawing.shown.tilt().is_some()), counted, small)
        };
        if counted.is_none() && !wanted() {
            tracing::debug!("adjust: a full picture drawn but no longer wanted");
            return Ok(None);
        }
        let orient = Self::orient(open, value);
        // At an angle it was turned and flipped as it was straightened.
        let picture = match picture {
            (picture, false) => orient.presented(picture),
            (picture, true) => picture,
        };
        let key = open.key.clone();
        let waiting = match small {
            Some(histogram) => {
                let drawn = Drawn::Settled { key: key.clone(), picture, histogram, laid: None };
                self.land(id, Some(drawn), Event::PictureDrawn(id));
                if !wanted() {
                    tracing::debug!("adjust: a full picture shown, its clipping no longer wanted");
                    return Ok(None);
                }
                None
            }
            None => Some(picture),
        };
        let draws = if counted.is_none() { 2 } else { 1 };
        laps.lap();
        let mut gpu = crate::lock(&self.copies);
        let waited_again = laps.lap();
        let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
        let (clipping, bits) = match counted {
            Some(counted) => counted,
            None => {
                let full = copies.draw_full_until(engine, &drawing.counted, cancel)?;
                count(&full, drawing.counted.tilt())?
            }
        };
        let again = laps.lap();
        let histogram = copies
            .histogram(engine, &drawing.counted, crop, Draft::Settled)?
            .with_clipping(clipping);
        let histogram_ms = laps.lap();
        tracing::debug!(
            width = open.stack.width,
            height = open.stack.height,
            draws,
            waited,
            drew,
            presented,
            clipped,
            waited_again,
            again,
            histogram = histogram_ms,
            "adjust: the full picture drawn, ms"
        );
        self.observer.timed(Timing::Full(FullDraw {
            waited,
            drew,
            presented,
            clipped,
            waited_again,
            again,
            histogram: histogram_ms,
        }));
        let space = drawing.shown.output();
        drop(gpu);
        let Some(picture) = waiting else {
            return Ok(Some(Drawn::Histogram { key, histogram }));
        };
        let laid = bits.map(|bits| self.laid(open, value, Marks { bits, space, orient }));
        Ok(Some(Drawn::Settled { key, picture, histogram, laid }))
    }

    /// `value` of `open` drawn for `shown` as one flat picture, with the
    /// small draw's histogram, its clipping shown as `clips` says.
    fn drawing_shown(
        &self,
        open: &Opened,
        value: &RenderAdjustments,
        shown: Shown,
        draft: Draft,
        clips: ClipView,
    ) -> crate::Result<(FlatPicture, Histogram)> {
        let engine = &self.engine;
        let sent = deptheos_gpu::Traffic::now();
        let mut laps = Laps::start();
        let mut gpu = crate::lock(&self.copies);
        let waited = laps.lap();
        let (copies, drawing) = Self::copies_for(&mut gpu, open, value)?;
        let resolved = laps.lap();
        let Drawing { shown: constants, counted } = &drawing;
        // Submitted first, so it is counted by the time the picture is read.
        let counting = copies.start_histogram(engine, counted, value.reframe.crop, draft);
        let submitted = laps.lap();
        let picture =
            copies.draw_clipped(engine, constants, counted, shown, draft, clips, &self.slot)?;
        let drew = laps.lap();
        let picture = picture.oriented(&Self::orient(open, value), &self.slot);
        let turned = laps.lap();
        let histogram = copies.finish_histogram(engine, counting)?;
        let counted = laps.lap();
        let sent = sent.since();
        tracing::debug!(
            ?draft,
            tier = ?Tier::of(shown.zoom),
            ?clips,
            width = picture.width,
            height = picture.height,
            waited,
            resolved,
            submitted,
            drew,
            turned,
            histogram = counted,
            uploaded_bytes = sent.uploaded,
            read_back_bytes = sent.read_back,
            "adjust: a view drawn, ms"
        );
        self.observer.timed(Timing::View(ViewDraw {
            draft,
            waited,
            resolved,
            drew,
            histogram: counted,
            uploaded: sent.uploaded,
            read_back: sent.read_back,
        }));
        Ok((picture, histogram))
    }

    /// How `value` turns and flips `open`'s pictures at the hand-off.
    fn orient(open: &Opened, value: &RenderAdjustments) -> Orient {
        Orient::canvas(value.reframe, size_of(&open.stack))
    }

    /// The copies of `open` and the constants of `value` on them.
    fn copies_for<'a>(
        gpu: &'a mut Gpu,
        open: &Opened,
        value: &RenderAdjustments,
    ) -> crate::Result<(&'a mut GpuCopies, Drawing)> {
        let copies = match gpu.held.as_mut() {
            Some(held) if held.key == open.key => &mut held.copies,
            _ => return Err(crate::Error::InvalidState("no GPU copies to draw from".into())),
        };
        let look = Look::adjusting(&open.stack, &value.adjustments, value.reframe);
        let Some(shown) = look.constants() else {
            return Err(crate::Error::InvalidState("Adjust draws on the GPU".into()));
        };
        let counted = match shown.output() {
            deptheos_render::OutputSpace::DisplayP3 => shown.clone().in_srgb(),
            _ => shown.clone(),
        };
        Ok((copies, Drawing { shown, counted }))
    }

    fn eyedrop(&self, at: (f64, f64)) {
        let (token, open, value) = {
            let mut core = crate::lock(&self.core);
            let (Some(status), Some(open)) = (core.machine.status(), core.current.clone()) else {
                return;
            };
            if status.key != open.key || status.phase != Phase::Ready {
                return;
            }
            core.eyedrops += 1;
            (core.eyedrops, open, status.value)
        };
        let me = self.me.clone();
        work::pool()
            .run(Lane::Interactive, Key::of("adjust-eyedrop", token), work::root(), move || {
                let Some(inner) = me.upgrade() else { return };
                let painted = inner
                    .painted(&open.key, &open.stack)
                    .and_then(|rx| rx.recv().ok())
                    .and_then(|flat| flat.ok().flatten());
                let pixels = painted.as_deref().unwrap_or(&open.stack.pixels);
                let white = eyedrop(&open.stack, pixels, value.reframe, at);
                inner.eyedropped(token, &open.key, white);
            })
            .detach();
    }

    /// The eyedropper's white is in: set and committed, if it is still the
    /// latest asked on the render adjusted.
    fn eyedropped(
        &self,
        token: u64,
        key: &RenderId,
        white: Result<deptheos_render::WhiteBalance, super::eyedropper::Refused>,
    ) {
        let current = |core: &Core| core.eyedrops == token && core.machine.adjusting() == Some(key);
        match white {
            Ok(white_balance) => self.change_if(current, true, |current, _| RenderAdjustments {
                adjustments: Adjustments { white_balance, ..current.adjustments.clone() },
                ..current.clone()
            }),
            Err(refused) => {
                let core = crate::lock(&self.core);
                if !current(&core) {
                    return;
                }
                let text = refused.say(self.engine.words());
                crate::lock(&self.outbox).queue.push_back(Update::Notice(text));
                drop(core);
                self.deliver();
            }
        }
    }

    /// Draw `key`'s thumbnail again under what it was left with.
    fn rewrite(&self, key: RenderId, stack: Arc<CompletedStack>) {
        let painted = self.painted(&key, &stack);
        let me = self.me.clone();
        let done = key.clone();
        self.history.rewrite_thumbnail_then(
            self.engine.clone(),
            key,
            stack,
            painted,
            move |rewrote| match rewrote {
                Ok(crate::library::thumbnails::rewrite::Rewrote::Written) => {
                    if let Some(inner) = me.upgrade() {
                        crate::lock(&inner.outbox).queue.push_back(Update::Rewritten(done));
                        inner.deliver();
                    }
                }
                Ok(_) => {}
                Err(e) => tracing::warn!("adjust: render {}'s thumbnail: {e}", done.as_str()),
            },
        );
    }

    /// Deliver queued updates outside every lock, unless another thread
    /// already is.
    fn deliver(&self) {
        {
            let mut outbox = crate::lock(&self.outbox);
            if outbox.delivering {
                return;
            }
            outbox.delivering = true;
        }
        let _unwinding = Unwinding(&self.outbox);
        loop {
            let next = {
                let mut outbox = crate::lock(&self.outbox);
                match outbox.queue.pop_front() {
                    Some(update) => update,
                    None => {
                        outbox.delivering = false;
                        return;
                    }
                }
            };
            let (what, mut laps) = (next.name(), Laps::start());
            self.observer.update(next);
            tracing::debug!(what, ms = laps.lap(), "adjust: an update delivered");
        }
    }
}

/// The whole of `stack` at fit, before the viewer says what it shows.
fn whole(stack: &CompletedStack, reframe: Reframe) -> Shown {
    let picture = size_of(stack);
    let long = picture.width.max(picture.height).max(1);
    let Size { width, height } = straightened::shown(reframe, picture).tilt(picture).canvas();
    Shown {
        zoom: (super::preview::FIT_LONG as f32 / long as f32).min(1.0),
        visible: deptheos_render::dng_render::Region::whole(width, height),
    }
}

fn size_of(stack: &CompletedStack) -> Size {
    Size { width: stack.width, height: stack.height }
}

/// Times a draw's steps for its log line.
struct Laps(Instant);

impl Laps {
    fn start() -> Self {
        Self(Instant::now())
    }

    /// Milliseconds since the last lap, or the start.
    fn lap(&mut self) -> f64 {
        let now = Instant::now();
        let ms = (now.duration_since(self.0).as_secs_f64() * 1e4).round() / 10.0;
        self.0 = now;
        ms
    }
}

/// Frees the outbox if its deliverer unwinds.
struct Unwinding<'a>(&'a Mutex<Outbox>);

impl Drop for Unwinding<'_> {
    fn drop(&mut self) {
        if std::thread::panicking() {
            crate::lock(self.0).delivering = false;
        }
    }
}

#[cfg(test)]
#[path = "session_tests.rs"]
mod tests;

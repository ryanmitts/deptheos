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
//! stale upload's copies are dropped. Each action names its render, as the
//! machine may have moved on by the time it runs.

mod copies;
mod draw;

use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Condvar, Mutex, Weak};
use std::time::{Duration, Instant};

use deptheos_core::cancel::Cancel;
use deptheos_render::reframe::Size;
use deptheos_render::{Adjustments, Reframe};

use super::copies::GpuCopies;
use super::crop::CropFrame;
use super::eyedropper;
use super::histogram::Histogram;
use super::machine::{Action, AdjustClosed, Event, Machine, Report, RequestId, Status};
use super::marks::{End, Marks};
use super::preview::{FlatPicture, FlatSlot, Region, Shown};
use super::sliders::{Panel, Slider};
use super::timing::Timing;
use crate::engine::orient::Orient;
use crate::engine::store::store;
use crate::engine::straightened;
use crate::engine::work;
use crate::library::adjustments::rules::{pasted, reset_all};
use crate::library::adjustments::{RenderAdjustments, Unread, Writes};
use crate::library::history::History;
use crate::library::thumbnails::rewrite::Sent;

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
    /// The full picture of render `key` under its value, with the
    /// histogram's clipping counted over every pixel: in place of the
    /// viewer's display and every preview. At an angle it is the whole
    /// canvas. `marks` are the overlay's, over it as [`Update::Marks`] are.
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
    /// The histogram of render `key` as opened, its full picture already
    /// on screen; clipping counted on the small draw.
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

/// The GPU copies of render `key`, made by the upload of token `upload`:
/// canceled once a newer upload is asked for or they are freed.
struct Held {
    upload: Cancel,
    key: RenderId,
    copies: GpuCopies,
}

/// A render left at `value`, off neutral: its thumbnail, rewrite `sent`
/// (the session's `ask`), drawn from the copies before they are freed.
struct Thumbnail {
    key: RenderId,
    stack: Arc<CompletedStack>,
    value: RenderAdjustments,
    sent: Sent,
    ask: u64,
}

/// A thumbnail rewrite the session asked for, until it is written.
///
/// Lifecycle: `Asked` as a render left changed is drawn again, or as
/// [`AdjustSession::back`] asks again; `Asked` → `Refused` when that ask
/// isn't written (refused in the background, or its copies didn't fit);
/// `Refused` → `Asked` by `back`; gone once written. `back` asks only the
/// refused, so one in flight is never asked twice.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Rewrite {
    Asked(u64),
    Refused,
}

/// An open whose adjustments are being read, before the machine hears it.
struct Reading {
    token: u64,
    key: RenderId,
    stack: Arc<CompletedStack>,
}

/// A render the machine holds and what the session keeps of it.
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
    /// `shown` at `angle` is this view: the same part, at a zoom no more
    /// than a thousandth apart.
    fn same(&self, shown: Shown, angle: f64) -> bool {
        self.angle == angle
            && self.shown.visible == shown.visible
            && (self.shown.zoom - shown.zoom).abs() < 0.001
    }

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
    /// Each render the machine holds (open, being left, or waiting to
    /// open), for the actions that name it.
    opened: HashMap<RenderId, Opened>,
    /// Renders written since they opened: their thumbnails are drawn again
    /// on close.
    changed: HashSet<RenderId>,
    /// Thumbnail rewrites asked for and not yet written.
    rewrites: HashMap<RenderId, Rewrite>,
    /// Numbers each rewrite asked for.
    asks: u64,
    shown: Option<Viewed>,
    /// Let go before any draw of a picture.
    kept: Option<Kept>,
    /// The latest layer of `kept` asked for; a change drops it.
    layers: u64,
    /// The latest upload's token, until its copies are freed.
    upload: Option<Cancel>,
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

    /// Render `key` as the machine holds it, for an action that names it.
    fn open_of(&self, key: &RenderId) -> Option<Opened> {
        let open = self.opened.get(key).cloned();
        if open.is_none() {
            tracing::error!("adjust: render {} isn't held", key.as_str());
        }
        open
    }

    /// A rewrite of `key`'s thumbnail asked for now: its number.
    fn ask_rewrite(&mut self, key: &RenderId) -> u64 {
        self.asks += 1;
        let ask = self.asks;
        let before = self.rewrites.insert(key.clone(), Rewrite::Asked(ask));
        tracing::debug!("adjust: render {} rewrite {before:?} -> asked {ask}", key.as_str());
        ask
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
    copies: Mutex<Option<Held>>,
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
                opened: HashMap::new(),
                changed: HashSet::new(),
                rewrites: HashMap::new(),
                asks: 0,
                shown: None,
                kept: None,
                layers: 0,
                upload: None,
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
        let core = crate::lock(&self.inner.core);
        core.opened.get(core.machine.adjusting()?).map(|o| o.panel)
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
    /// The same view told again is ignored.
    pub fn view(&self, shown: Shown, angle: f64) {
        let mut core = crate::lock(&self.inner.core);
        if core.shown.is_some_and(|told| told.same(shown, angle)) {
            return;
        }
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

    /// Set the white balance from the stored pixels around `at`, a stored
    /// point (a pixel's center at its index plus a half): one change, or a
    /// notice of why not.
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
    /// are made again, and thumbnails whose rewrite was refused are asked
    /// again.
    pub fn back(&self) {
        self.inner.on(Event::Back);
        self.inner.rewrite_refused();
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
        let painted =
            crate::paint::wait_painted(self.inner.painted(key, stack)).unwrap_or_else(|e| {
                tracing::warn!("adjust: Before drawn without its paint: {e}");
                None
            });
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
}

/// Every session made, held weakly, by its Library's root, for [`close`].
static SESSIONS: Mutex<Vec<(PathBuf, Weak<Inner>)>> = Mutex::new(Vec::new());

/// Renders `ids` of `library` are about to be deleted: each session leaves
/// any it adjusts, and their writes land, waiting up to [`CLOSE_WAIT`]
/// ([`History::close_paint`]). Refused when the wait runs out, and on the
/// store thread, which the writes need.
pub(crate) fn close(library: &Path, ids: &[RenderId]) -> Result<AdjustClosed, crate::StoreError> {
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
        return Err(crate::StoreError::Invalid("adjust closed on the store thread".into()));
    }
    let mut open = 0;
    for session in sessions {
        open += session.close(ids);
    }
    if open > 0 {
        return Err(crate::StoreError::StillAdjusting { count: open });
    }
    Ok(AdjustClosed::none_open())
}

impl Inner {
    /// Leave Adjust if it is on one of `ids`, or drop an open of one
    /// being read, then wait for their writes: how many are still open or
    /// writing when the wait ran out.
    fn close(&self, ids: &[RenderId]) -> usize {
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
                let open = |id: &&RenderId| core.machine.closed(std::slice::from_ref(id)).is_none();
                return ids.iter().filter(open).count();
            }
            core = match self.changed.wait_timeout(core, left) {
                Ok((core, _)) => core,
                Err(e) => e.into_inner().0,
            };
        }
        0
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
        let Core { machine, opened, .. } = core;
        opened.retain(|key, _| machine.holds(key));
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
            let Some(status) = core.machine.status() else { return };
            let Some(open) = core.opened.get(&status.key).cloned() else { return };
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
            Action::UploadReduced { id, key } => {
                let Some(open) = core.open_of(&key) else { return };
                let upload = work::root().child();
                if let Some(last) = core.upload.replace(upload.clone()) {
                    last.cancel();
                }
                self.upload(id, open, upload);
            }
            Action::FreeGpu { left } => {
                core.let_go_of_marks();
                if let Some(upload) = core.upload.take() {
                    upload.cancel();
                }
                // Off neutral, its thumbnail is drawn from the copies first.
                let thumbnail = left.and_then(|(key, value)| {
                    let stack = core.opened.get(&key)?.stack.clone();
                    let drawn = !value.adjustments.is_neutral() && core.changed.remove(&key);
                    let sent = drawn.then(|| self.history.send_rewrite(&key))?;
                    let ask = core.ask_rewrite(&key);
                    Some(Thumbnail { key, stack, value, sent, ask })
                });
                self.free(thumbnail);
            }
            Action::TrimPreview => self.trim(),
            Action::DrawPreview { id, key, value, clips } => {
                core.let_go_of_marks();
                let Some(open) = core.open_of(&key) else { return };
                let shown = core.shown_on(&open, &value);
                self.draw(id, open, value, shown, clips);
            }
            Action::DrawFull { id, key, value, marks } => {
                core.let_go_of_marks();
                let Some(open) = core.open_of(&key) else { return };
                // Leaving, the view on screen is not shown.
                let shown = core.shown.filter(|_| core.machine.is_settling(id));
                let shown = shown.map(|viewed| viewed.on(&core.framing(&open, &value)));
                let cancel = core.begin_full(id);
                self.settle(id, open, value, shown, marks, cancel);
            }
            Action::DrawMarks { id, key, value } => {
                core.let_go_of_marks();
                let Some(open) = core.open_of(&key) else { return };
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
            Action::CountHistogram { id, key, value } => {
                let Some(open) = core.open_of(&key) else { return };
                self.count(id, open, value);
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
                let stack = core.opened.get(&key).map(|o| o.stack.clone());
                if let (true, Some(stack)) = (core.changed.remove(&key), stack) {
                    let ask = core.ask_rewrite(&key);
                    self.rewrite(key.clone(), stack, ask);
                }
                updates.push(Update::Closed { key, redraw });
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
            core.opened.insert(key.clone(), Opened { key: key.clone(), stack, panel });
            core.shown = None;
            self.feed(&mut core, Event::Open { key, value }, &mut updates);
            crate::lock(&self.outbox).queue.extend(updates);
        }
        self.changed.notify_all();
        self.deliver();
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
mod tests;

//! Adjust as one state machine, shared by both apps (ADR-153).
//!
//! The session feeds each [`Event`] to [`Machine::on`] and carries out the
//! [`Action`]s back, in order. No I/O and no clock. Every request it asks
//! for (the reduced copy, a preview tick, the full picture, a write) has a
//! [`RequestId`], and its result counts only while the state still holds
//! that id: a stale result is dropped and counted.
//!
//! ```text
//!          open             its reduced copy in
//!   Closed ──────▶ Opening ─────────────────────▶ Ready (its Pace)
//!     ▲             ▲  ▲ │ the upload failed       │  │ a draw failed
//!     │       Retry │  │ ▼                         │  ▼
//!     │             │  Failed ◀──────────────────────┘
//!     │             │      away (any open state)   │
//!     │             └── back ── Away ◀─────────────┘
//!     │
//!     └── Leaving, its write and last full picture in ◀── leave (any open state)
//!            (then Opening, when an open waits on it)
//! ```
//!
//! What it settles, the same way on both apps:
//!
//! - **A change is a set, then a commit.** [`Event::Set`] moves the value
//!   shown (a drag tick, an arrow key, a typed value, the eyedropper, a
//!   crop, a paste, a reset); [`Event::Commit`] ends the change: one store
//!   write and one undo step if the value moved, never one per tick. So a
//!   typed value or an arrow key writes and undoes as a drag does.
//! - **One preview tick in flight** (`Pace`): a set while one draws waits,
//!   the newest only, and is drawn when it lands. A commit draws the full
//!   picture once the tick in flight lands, so a held arrow key keeps
//!   showing previews.
//! - **Undo and redo** step through whole values, one per committed
//!   change, kept per render for the launch, across leaving the mode, as
//!   Retouch's are (ADR-148). Each writes.
//! - **How clipping shows** ([`ClipView`], ADR-177) is one value for the
//!   launch. A change of it draws again what shows it: a preview while one
//!   is on screen, else the marks over the full picture. A clip-only view
//!   ends with its change.
//! - **Nothing marked stays on screen once Adjust isn't ready**: whatever
//!   ends Ready with clipping shown on the photo sends
//!   [`Action::DropMarked`] first, so the settled picture shows, even one
//!   of an older value.
//! - **Writes outlive the session.** Leaving waits for the render's last
//!   write; a delete takes [`AdjustClosed`], given only when none of its
//!   renders is open or has a write pending.

use std::collections::HashMap;
use std::fmt;

use deptheos_render::Reframe;

use super::marks::{ClipView, End};
use crate::RenderId;
use crate::engine::memory::Shed;
use crate::library::adjustments::RenderAdjustments;

/// The most undo steps a render keeps; the oldest go first.
pub const KEPT_STEPS: usize = 500;

/// A request's name: its result counts only while the state still holds it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct RequestId(u64);

/// What the session saw: a call from the app, a result of a request.
#[derive(Clone, Debug, PartialEq)]
pub enum Event {
    /// Adjust on render `key`, whose adjustments read `value`, as the
    /// viewer shows it now. Another render open is left first.
    Open {
        key: RenderId,
        value: RenderAdjustments,
    },
    /// The value shown moves; a change goes on until [`Event::Commit`].
    Set(RenderAdjustments),
    /// The change ends: written and undoable if the value moved.
    Commit,
    Undo,
    Redo,
    /// The open failed: upload the reduced copy again.
    Retry,
    /// The clipping overlay on or off.
    ToggleClipping,
    /// Show only what clips at an end, until `None` or the change ends.
    ClipOnly(Option<End>),
    /// Leave Adjust.
    Leave,
    /// The app went to the background: free the GPU copies, keep the
    /// values.
    Away,
    /// The app came back, or memory is no longer short: make the reduced
    /// copy again.
    Back,
    /// Memory runs short: at [`Shed::Moderate`] the preview's own copies go
    /// (remade by the next tick), at [`Shed::Critical`] all of them, as
    /// [`Event::Away`].
    Shed(Shed),
    /// The stored picture with its paint changed (its generation number
    /// moved): the reduced copy and the settled picture are stale.
    StoredChanged,
    ReducedReady(RequestId),
    ReducedFailed {
        id: RequestId,
        why: String,
    },
    PreviewDrawn(RequestId),
    /// The view on screen of full picture `id` drawn, ahead of the whole;
    /// [`Event::OnScreenFailed`] if not, which waits for the whole.
    OnScreenDrawn(RequestId),
    OnScreenFailed(RequestId),
    FullDrawn(RequestId),
    /// Full picture `id` drawn, its clipping still to be counted over every
    /// pixel; then [`Event::Clipped`].
    PictureDrawn(RequestId),
    /// The clipping of full picture `id`, on screen, counted.
    Clipped(RequestId),
    /// The histogram of `id` counted; [`Event::CountFailed`] if not.
    Counted(RequestId),
    CountFailed(RequestId),
    /// The marks of `id` found; [`Event::MarkFailed`] if not.
    Marked(RequestId),
    MarkFailed(RequestId),
    DrawFailed {
        id: RequestId,
        why: String,
    },
    Written {
        key: RenderId,
        id: RequestId,
    },
    WriteFailed {
        key: RenderId,
        id: RequestId,
        why: String,
    },
}

/// What the session is to do, in the order given.
#[derive(Clone, Debug, PartialEq)]
pub enum Action {
    /// Make the open render's reduced copy on the GPU.
    UploadReduced(RequestId),
    /// Free the open render's GPU copies.
    FreeGpu,
    /// Free the preview's copies at the size shown, keeping the source and
    /// the reduced copy.
    TrimPreview,
    /// Draw `value` from the reduced copy, at the view shown, its clipping
    /// shown as `clips` says.
    DrawPreview {
        id: RequestId,
        value: RenderAdjustments,
        clips: ClipView,
    },
    /// Draw `value` in full, from the stored pixels, and with `marks` find
    /// the overlay's marks over it.
    DrawFull {
        id: RequestId,
        value: RenderAdjustments,
        marks: bool,
    },
    /// Find the overlay's marks over the full picture on screen, of
    /// `value`.
    DrawMarks {
        id: RequestId,
        value: RenderAdjustments,
    },
    /// Take the overlay's marks off the full picture.
    ClearMarks,
    /// Take the preview or marks on screen off: they show clipping that no
    /// longer counts. The full picture under them shows, whatever its
    /// value.
    DropMarked,
    /// Count `value`'s histogram from the reduced copy, the full picture
    /// on screen already showing it.
    CountHistogram {
        id: RequestId,
        value: RenderAdjustments,
    },
    /// Count the clipping of `value` over every pixel of a full draw in
    /// sRGB, then its histogram: the full picture on screen, drawn on a
    /// Display P3 screen, already shows it.
    CountClipping {
        id: RequestId,
        value: RenderAdjustments,
    },
    /// Show the picture, view on screen, histogram or marks drawn for
    /// `id`: it is current.
    Show(RequestId),
    /// Write render `key`'s adjustments, through the store thread.
    Write {
        key: RenderId,
        id: RequestId,
        value: RenderAdjustments,
    },
    Report(Report),
}

/// Where the open render stands, as the app shows it.
#[derive(Clone, Debug, PartialEq)]
pub enum Phase {
    /// The reduced copy uploading: sliders set, nothing drawn yet.
    Opening,
    Ready,
    /// In the background or under memory pressure, GPU copies freed.
    Away,
    /// Retry opens it again.
    Failed(String),
}

/// Adjust on one render, as the app shows it.
#[derive(Clone, Debug, PartialEq)]
pub struct Status {
    pub key: RenderId,
    pub phase: Phase,
    /// The value shown, a change in progress included.
    pub value: RenderAdjustments,
    /// Its reframe as its angle, flip or turn last changed: what keeps its
    /// canvas in place over the picture held ([`Framing::pinned`]), however
    /// the crop has moved since.
    ///
    /// [`Framing::pinned`]: crate::view::Framing::pinned
    pub pin: Reframe,
    pub undo: usize,
    pub redo: usize,
    /// How clipping shows on the photo.
    pub clips: ClipView,
}

/// What the app hears, in order.
#[derive(Clone, Debug, PartialEq)]
pub enum Report {
    Status(Box<Status>),
    /// Adjust left render `key`, its last write in. `redraw`: the picture
    /// on screen isn't drawn under its saved value, so the viewer draws it
    /// again.
    Closed {
        key: RenderId,
        redraw: bool,
    },
    /// A write of render `key` failed: what to say.
    WriteFailed {
        key: RenderId,
        why: String,
    },
}

/// Proof that the renders about to be deleted have no Adjust session open
/// and no write pending ([`Machine::closed`]).
#[must_use = "a delete takes it"]
#[derive(Debug)]
pub struct AdjustClosed(());

impl AdjustClosed {
    /// For a Library with no session adjusting or writing the renders
    /// ([`super::session::close`]).
    pub(crate) fn none_open() -> Self {
        Self(())
    }
}

/// One render's undo: whole values, one per committed change.
#[derive(Clone, Debug, Default, PartialEq)]
struct Steps {
    /// Values before each change, the latest last.
    done: Vec<RenderAdjustments>,
    /// Values undone, the latest undone last.
    undone: Vec<RenderAdjustments>,
}

impl Steps {
    fn push(&mut self, before: RenderAdjustments) {
        self.done.push(before);
        if self.done.len() > KEPT_STEPS {
            self.done.remove(0);
        }
        self.undone.clear();
    }
}

/// The render adjusted.
#[derive(Debug)]
struct Open {
    key: RenderId,
    /// What is shown and drawn, a change in progress included.
    value: RenderAdjustments,
    /// [`Status::pin`].
    pin: Reframe,
    /// What the last commit wrote (or the value as opened).
    committed: RenderAdjustments,
    settled: Settled,
    steps: Steps,
}

/// The full picture on screen.
///
/// Lifecycle: stale, shown, unclipped; changed only by [`Machine::on`].
///
/// - opened ──▶ Shown (the value as opened).
/// - any ──a full picture lands──▶ Shown, or Unclipped while its clipping
///   is still to count (on a Display P3 screen).
/// - Unclipped ──its clipping lands──▶ Shown.
/// - any ──a preview was over it, or the stored picture changed──▶ Stale.
#[derive(Clone, Debug, PartialEq)]
enum Settled {
    /// Stale whatever the value.
    Stale,
    /// Of this value, its histogram's clipping as counted.
    Shown(RenderAdjustments),
    /// Of this value, its clipping over every pixel still to count: once
    /// the copies are made again, it is.
    Unclipped(RenderAdjustments),
}

impl Settled {
    fn value(&self) -> Option<&RenderAdjustments> {
        match self {
            Self::Stale => None,
            Self::Shown(value) | Self::Unclipped(value) => Some(value),
        }
    }

    fn name(&self) -> &'static str {
        match self {
            Self::Stale => "stale",
            Self::Shown(_) => "shown",
            Self::Unclipped(_) => "unclipped",
        }
    }
}

impl Open {
    fn is_settled(&self) -> bool {
        self.settled.value() == Some(&self.value)
    }

    fn settle_on(&mut self, to: Settled) {
        if self.settled.name() != to.name() {
            tracing::debug!(from = self.settled.name(), to = to.name(), "adjust: on screen");
        }
        self.settled = to;
    }

    fn show(&mut self, value: RenderAdjustments) {
        let turned = |r: Reframe| (r.angle, r.flip, r.turn);
        if turned(value.reframe) != turned(self.value.reframe) {
            self.pin = value.reframe;
        }
        self.value = value;
    }
}

/// The open render's draws.
///
/// Lifecycle: idle, counting, marking, scrubbing, scrubbed, settling,
/// clipping; changed only by [`Machine::on`].
///
/// ```text
/// (opened, the full picture on screen showing the value) ──▶ Counting
/// Counting ──its histogram lands or fails──▶ Idle, or Marking with the overlay on
/// Idle ──the overlay turned on──▶ Marking
/// Marking ──its marks land or fail, or the overlay turned off──▶ Idle
/// any but Scrubbing ──set, a clip-only view starts or ends──▶ Scrubbing (a tick sent)
/// Scrubbed ──the overlay turned on or off──▶ Scrubbing
/// Settling ──the overlay turned on or off──▶ Scrubbing (next: Settle)
/// Scrubbing ──set──▶ Scrubbing (next: Preview)   ──commit──▶ Scrubbing (next: Settle)
/// Scrubbing ──the clip view changes──▶ Scrubbing (next: Preview, unless Settle)
/// Scrubbing ──its tick lands──▶ next None: Scrubbed; Preview: Scrubbing; Settle: Settling
/// Idle, Counting, Marking, Scrubbed ──commit, undo, redo──▶ Settling (the full picture sent)
/// Settling ──undo, redo──▶ Settling (the full picture of the new value sent)
/// Settling ──it lands──▶ Idle, or Marking with the overlay on and no marks found
/// Settling ──its picture lands, its clipping to count──▶ Clipping
/// (opened, the full picture on screen showing the value, its clipping not counted) ──▶ Clipping
/// Clipping ──its clipping lands──▶ Idle, or Marking with the overlay on
/// Clipping ──undo, redo──▶ Settling   ──the overlay turned on or off──▶ Scrubbing (next: Settle)
/// ```
///
/// Opened is the reduced copy in: after an open, back from away, or a
/// retry. Leaving Ready during Clipping keeps its clipping owed
/// ([`Settled::Unclipped`]), so it is counted once opened again.
#[derive(Clone, Debug, PartialEq)]
enum Pace {
    /// The full picture on screen shows the value.
    Idle,
    /// The full picture on screen shows the value; its histogram, `id`,
    /// counting.
    Counting(RequestId),
    /// The full picture on screen shows the value; the overlay's marks
    /// over it, `id`, being found.
    Marking(RequestId),
    /// Preview `tick` drawing, its clipping shown as `clips` says; `next`
    /// is what follows it.
    Scrubbing { tick: RequestId, clips: ClipView, next: Next },
    /// A preview shows the value, the full picture not drawn: a drag held
    /// still.
    Scrubbed,
    /// Full picture `full` of `value` drawing, and with `marks` the
    /// overlay's marks being found over it.
    Settling { full: RequestId, value: RenderAdjustments, marks: bool },
    /// Full picture `id` on screen shows the value; its clipping being
    /// counted over every pixel.
    Clipping(RequestId),
}

/// What follows the preview tick in flight.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Next {
    Nothing,
    /// A preview of the value as it is then.
    Preview,
    /// The full picture of the value as it is then.
    Settle,
}

impl Pace {
    /// Whether the full picture on screen shows the value, with no preview
    /// over it.
    fn shows_value(&self) -> bool {
        match self {
            Self::Idle | Self::Counting(_) | Self::Marking(_) | Self::Clipping(_) => true,
            Self::Scrubbing { .. } | Self::Scrubbed | Self::Settling { .. } => false,
        }
    }

    fn name(&self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Counting(_) => "counting",
            Self::Marking(_) => "marking",
            Self::Scrubbing { .. } => "scrubbing",
            Self::Scrubbed => "scrubbed",
            Self::Settling { .. } => "settling",
            Self::Clipping(_) => "clipping",
        }
    }
}

/// Lifecycle: closed, opening, ready (with its `Pace`), away, failed,
/// leaving; changed only by [`Machine::on`], as the module's diagram shows.
///
/// - Closed → Opening: [`Event::Open`].
/// - Opening → Ready: its reduced copy in; → Failed: its upload failed.
/// - Ready → Failed: a draw failed; Failed → Opening: [`Event::Retry`].
/// - Opening, Ready, Failed → Away: [`Event::Away`], or a critical
///   [`Event::Shed`]; Away → Opening: [`Event::Back`]. A moderate shed
///   while ready trims the preview's copies and stays.
/// - Ready, Opening → Opening: [`Event::StoredChanged`].
/// - any open state → Leaving: [`Event::Leave`] or another render opened;
///   Leaving → Closed: its write and last full draw in, then → Opening
///   when an open waits on it ([`Event::Open`] while leaving, which drops
///   the full draw; [`Event::Leave`] drops the open waiting).
#[derive(Debug)]
enum State {
    Closed,
    /// The reduced copy uploading, request `upload`.
    Opening {
        open: Box<Open>,
        upload: RequestId,
    },
    Ready {
        open: Box<Open>,
        pace: Pace,
        /// How clipping shows on what is on screen, or may with marks being
        /// found; [`ClipView::Off`] when nothing marked is.
        marked: ClipView,
    },
    /// GPU copies freed; the values are kept and still written.
    Away(Box<Open>),
    Failed {
        open: Box<Open>,
        why: String,
    },
    /// Left render `key`, its full picture `full` still drawing; `then`,
    /// the open that follows its close.
    Leaving {
        key: RenderId,
        full: Option<RequestId>,
        redraw: bool,
        then: Option<Box<Open>>,
    },
}

impl State {
    fn name(&self) -> &'static str {
        match self {
            Self::Closed => "closed",
            Self::Opening { .. } => "opening",
            Self::Ready { .. } => "ready",
            Self::Away(_) => "away",
            Self::Failed { .. } => "failed",
            Self::Leaving { .. } => "leaving",
        }
    }

    fn open(&self) -> Option<&Open> {
        match self {
            Self::Opening { open, .. }
            | Self::Ready { open, .. }
            | Self::Away(open)
            | Self::Failed { open, .. } => Some(open),
            Self::Closed | Self::Leaving { .. } => None,
        }
    }

    fn open_mut(&mut self) -> Option<&mut Open> {
        match self {
            Self::Opening { open, .. }
            | Self::Ready { open, .. }
            | Self::Away(open)
            | Self::Failed { open, .. } => Some(open),
            Self::Closed | Self::Leaving { .. } => None,
        }
    }

    /// The render this state is about, leaving included.
    fn key(&self) -> Option<&RenderId> {
        match self {
            Self::Leaving { key, .. } => Some(key),
            _ => self.open().map(|open| &open.key),
        }
    }
}

/// Adjust's state, one per app.
///
/// Lifecycle: the render adjusted (`State`: closed, opening, ready, away,
/// failed, leaving), the full picture on its screen (`Settled`: stale,
/// shown, unclipped) and, while ready, its draws (`Pace`: idle, counting,
/// marking, scrubbing, scrubbed, settling, clipping); changed only by
/// [`Machine::on`]. The module's diagram, `State`'s, `Settled`'s and
/// `Pace`'s show the transitions.
pub struct Machine {
    state: State,
    /// Each render's undo for the launch, while its session is closed.
    steps: HashMap<RenderId, Steps>,
    /// Each render's latest write not yet in.
    writes: HashMap<RenderId, RequestId>,
    requests: u64,
    /// Results dropped because their request was no longer current.
    stale: u64,
    reported: Option<Status>,
    /// How clipping shows, across renders.
    clips: ClipView,
}

impl fmt::Debug for Machine {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Machine({}, {} writes pending)", self.state.name(), self.writes.len())
    }
}

/// What one event does, gathered.
#[derive(Default)]
struct Out(Vec<Action>);

impl Out {
    fn push(&mut self, action: Action) {
        self.0.push(action);
    }
}

impl Default for Machine {
    fn default() -> Self {
        Self::new()
    }
}

impl Machine {
    pub fn new() -> Self {
        Self {
            state: State::Closed,
            steps: HashMap::new(),
            writes: HashMap::new(),
            requests: 0,
            stale: 0,
            reported: None,
            clips: ClipView::Off,
        }
    }

    /// `None` while Adjust is off.
    pub fn status(&self) -> Option<Status> {
        let open = self.state.open()?;
        let phase = match &self.state {
            State::Opening { .. } => Phase::Opening,
            State::Ready { .. } => Phase::Ready,
            State::Away(_) => Phase::Away,
            State::Failed { why, .. } => Phase::Failed(why.clone()),
            State::Closed | State::Leaving { .. } => return None,
        };
        Some(Status {
            key: open.key.clone(),
            phase,
            value: open.value.clone(),
            pin: open.pin,
            undo: open.steps.done.len() + usize::from(open.value != open.committed),
            redo: open.steps.undone.len(),
            clips: self.clips,
        })
    }

    /// The value as the change going on began.
    pub fn committed(&self) -> Option<&RenderAdjustments> {
        self.state.open().map(|open| &open.committed)
    }

    /// [`Status::pin`].
    pub fn pin(&self) -> Option<Reframe> {
        self.state.open().map(|open| open.pin)
    }

    /// How clipping shows on the photo.
    pub fn clips(&self) -> ClipView {
        self.clips
    }

    /// Whether marks `id` are still wanted.
    pub fn is_marking(&self, id: RequestId) -> bool {
        matches!(&self.state, State::Ready { pace: Pace::Marking(m), .. } if *m == id)
    }

    /// The render adjusted, while Adjust is on.
    pub fn adjusting(&self) -> Option<&RenderId> {
        self.state.open().map(|open| &open.key)
    }

    /// Whether render `key` has a write not yet in: an export of it waits.
    pub fn is_writing(&self, key: &RenderId) -> bool {
        self.writes.contains_key(key)
    }

    /// Whether Adjust is closed, nothing left or waiting to open.
    pub fn is_closed(&self) -> bool {
        matches!(self.state, State::Closed)
    }

    /// Whether render `key` is adjusted, or waits to open while the one
    /// before it is left.
    pub fn is_on(&self, key: &RenderId) -> bool {
        match &self.state {
            State::Leaving { then, .. } => then.as_ref().is_some_and(|open| open.key == *key),
            _ => self.adjusting() == Some(key),
        }
    }

    /// Whether full picture `id` is the one the render settles on now:
    /// the session shows its view on screen first while it is.
    pub fn is_settling(&self, id: RequestId) -> bool {
        matches!(&self.state, State::Ready { pace: Pace::Settling { full, .. }, .. } if *full == id)
    }

    /// Whether full picture `id` is still wanted: settled on, its clipping
    /// being counted, or the last of a render being left.
    pub fn wants_full(&self, id: RequestId) -> bool {
        match &self.state {
            State::Leaving { full, .. } => *full == Some(id),
            State::Ready { pace: Pace::Clipping(full), .. } => *full == id,
            _ => self.is_settling(id),
        }
    }

    /// Results dropped as stale so far.
    pub fn stale(&self) -> u64 {
        self.stale
    }

    /// Proof for deleting `ids`: none of them is adjusted, being left, or
    /// has a write pending.
    pub fn closed(&self, ids: &[RenderId]) -> Option<AdjustClosed> {
        let busy = |id: &RenderId| {
            self.state.key() == Some(id) || self.is_on(id) || self.writes.contains_key(id)
        };
        (!ids.iter().any(busy)).then_some(AdjustClosed(()))
    }

    pub fn on(&mut self, event: Event) -> Vec<Action> {
        let mut out = Out::default();
        let marked = self.marked_on_screen() != ClipView::Off;
        self.handle(event, &mut out);
        if marked && !matches!(self.state, State::Ready { .. }) {
            out.0.insert(0, Action::DropMarked);
        }
        if let Some(status) = self.status()
            && self.reported.as_ref() != Some(&status)
        {
            self.reported = Some(status.clone());
            out.push(Action::Report(Report::Status(Box::new(status))));
        }
        out.0
    }

    fn set_state(&mut self, state: State) {
        let pace = match &state {
            State::Ready { pace, .. } => pace.name(),
            _ => "",
        };
        tracing::debug!(from = self.state.name(), to = state.name(), pace, "adjust session");
        if !matches!(state, State::Ready { .. }) {
            self.set_clips(self.clips.only(None));
        }
        self.state = state;
    }

    fn set_clips(&mut self, to: ClipView) {
        if self.clips != to {
            tracing::debug!(from = ?self.clips, ?to, "adjust clip view");
            self.clips = to;
        }
    }

    fn toggle_clipping(&mut self, out: &mut Out) {
        if self.state.open().is_none() {
            return;
        }
        let from = self.clips;
        self.set_clips(from.toggled());
        // Only what a clip-only view goes back to changed.
        if from.end().is_some() {
            return;
        }
        if from == ClipView::Overlay {
            self.clear_marks(out);
        }
        let State::Ready { pace, .. } = &self.state else { return };
        match pace {
            Pace::Idle | Pace::Marking(_) => self.rest(out),
            Pace::Counting(_) => {}
            Pace::Scrubbing { .. } | Pace::Scrubbed => self.redraw(out),
            Pace::Settling { .. } | Pace::Clipping(_) => {
                self.redraw(out);
                self.settle(out);
            }
        }
    }

    /// Show only what clips at `end`, while ready, or end that.
    fn clip_only(&mut self, end: Option<End>, out: &mut Out) {
        let to = self.clips.only(end);
        if to == self.clips || !matches!(self.state, State::Ready { .. }) {
            return;
        }
        if self.clips == ClipView::Overlay {
            self.clear_marks(out);
        }
        self.set_clips(to);
        self.redraw(out);
    }

    /// Take the marks off the full picture; a preview over it stays, as it
    /// is marked.
    fn clear_marks(&mut self, out: &mut Out) {
        out.push(Action::ClearMarks);
        if let State::Ready { pace, .. } = &self.state
            && pace.shows_value()
        {
            self.set_marked(ClipView::Off);
        }
    }

    /// What is on screen shows clipping as `to` says.
    fn set_marked(&mut self, to: ClipView) {
        if let State::Ready { marked, .. } = &mut self.state
            && *marked != to
        {
            tracing::debug!(from = ?*marked, ?to, "adjust: clipping on screen");
            *marked = to;
        }
    }

    /// How clipping shows on what is on screen.
    fn marked_on_screen(&self) -> ClipView {
        match &self.state {
            State::Ready { marked, .. } => *marked,
            _ => ClipView::Off,
        }
    }

    /// Draw a preview of the value as the clip view is now, once the tick
    /// in flight lands if there is one.
    fn redraw(&mut self, out: &mut Out) {
        let State::Ready { pace, .. } = &self.state else { return };
        match *pace {
            Pace::Scrubbing { next: Next::Preview | Next::Settle, .. } => {}
            Pace::Scrubbing { tick, clips, next: Next::Nothing } => {
                self.set_pace(Pace::Scrubbing { tick, clips, next: Next::Preview })
            }
            Pace::Idle
            | Pace::Counting(_)
            | Pace::Marking(_)
            | Pace::Scrubbed
            | Pace::Settling { .. }
            | Pace::Clipping(_) => self.tick(out),
        }
    }

    /// The full picture on screen shows the value: find its marks with the
    /// overlay on.
    fn rest(&mut self, out: &mut Out) {
        let Some(open) = self.state.open() else { return };
        if self.clips != ClipView::Overlay {
            return self.set_pace(Pace::Idle);
        }
        let value = open.value.clone();
        let id = self.request();
        out.push(Action::DrawMarks { id, value });
        self.set_pace(Pace::Marking(id));
        // The view's own marks show before the rest are found.
        self.set_marked(ClipView::Overlay);
    }

    fn marked(&mut self, id: RequestId, ok: bool, out: &mut Out) {
        if !self.is_marking(id) {
            return self.drop_stale("marks");
        }
        if ok {
            out.push(Action::Show(id));
        }
        self.set_pace(Pace::Idle);
    }

    fn request(&mut self) -> RequestId {
        self.requests += 1;
        RequestId(self.requests)
    }

    fn drop_stale(&mut self, what: &str) {
        self.stale += 1;
        tracing::debug!(stale = self.stale, "adjust: a stale {what} dropped");
    }

    /// The state taken out, closed in its place.
    fn take(&mut self) -> State {
        std::mem::replace(&mut self.state, State::Closed)
    }

    fn handle(&mut self, event: Event, out: &mut Out) {
        match event {
            Event::Open { key, value } => self.open(key, value, out),
            Event::Set(value) => self.set(value, out),
            Event::Commit => {
                if self.commit(out) {
                    self.settle(out);
                }
            }
            Event::Undo => self.step(true, out),
            Event::Redo => self.step(false, out),
            Event::ToggleClipping => self.toggle_clipping(out),
            Event::ClipOnly(end) => self.clip_only(end, out),
            Event::Retry => {
                if let State::Failed { .. } = self.state
                    && let State::Failed { open, .. } = self.take()
                {
                    self.upload(open, out);
                }
            }
            Event::Leave => self.leave(true, out),
            Event::Shed(Shed::Moderate) => {
                if let State::Ready { .. } = self.state {
                    out.push(Action::TrimPreview);
                }
            }
            Event::Shed(Shed::Critical) | Event::Away => match self.take() {
                State::Opening { open, .. } => {
                    out.push(Action::FreeGpu);
                    self.set_state(State::Away(open));
                }
                State::Ready { open, pace, .. } => {
                    out.push(Action::FreeGpu);
                    self.set_state(State::Away(on_screen(open, pace)));
                }
                State::Failed { open, .. } => self.set_state(State::Away(open)),
                other => self.state = other,
            },
            Event::Back => match self.take() {
                State::Away(open) => self.upload(open, out),
                other => self.state = other,
            },
            Event::StoredChanged => match self.take() {
                State::Opening { mut open, .. } | State::Ready { mut open, .. } => {
                    open.settle_on(Settled::Stale);
                    self.upload(open, out);
                }
                mut other => {
                    if let Some(open) = other.open_mut() {
                        open.settle_on(Settled::Stale);
                    }
                    self.state = other;
                }
            },
            Event::ReducedReady(id) => match self.take() {
                State::Opening { open, upload } if upload == id => {
                    let next: fn(&mut Self, &mut Out) = match &open.settled {
                        _ if !open.is_settled() => Self::settle,
                        Settled::Shown(_) => Self::count,
                        Settled::Unclipped(_) => Self::count_clipping,
                        Settled::Stale => Self::settle,
                    };
                    let (pace, marked) = (Pace::Idle, ClipView::Off);
                    self.set_state(State::Ready { open, pace, marked });
                    next(self, out);
                }
                other => {
                    self.state = other;
                    self.drop_stale("reduced copy");
                }
            },
            Event::ReducedFailed { id, why } => match self.take() {
                State::Opening { open, upload } if upload == id => {
                    tracing::debug!("adjust: the reduced copy failed: {why}");
                    self.set_state(State::Failed { open, why });
                }
                other => {
                    self.state = other;
                    self.drop_stale("reduced copy failure");
                }
            },
            Event::PreviewDrawn(id) => self.preview_drawn(id, out),
            Event::OnScreenDrawn(id) => self.on_screen_drawn(id, true, out),
            Event::OnScreenFailed(id) => self.on_screen_drawn(id, false, out),
            Event::FullDrawn(id) => self.full_drawn(id, false, out),
            Event::PictureDrawn(id) => self.full_drawn(id, true, out),
            Event::Clipped(id) => self.clipped(id, out),
            Event::Counted(id) => self.counted(id, true, out),
            Event::CountFailed(id) => self.counted(id, false, out),
            Event::Marked(id) => self.marked(id, true, out),
            Event::MarkFailed(id) => self.marked(id, false, out),
            Event::DrawFailed { id, why } => self.draw_failed(id, why, out),
            Event::Written { key, id } => self.written(&key, id, out),
            Event::WriteFailed { key, id, why } => {
                tracing::debug!(key = key.as_str(), "adjust: a write failed: {why}");
                out.push(Action::Report(Report::WriteFailed { key: key.clone(), why }));
                self.written(&key, id, out);
            }
        }
    }

    fn open(&mut self, key: RenderId, value: RenderAdjustments, out: &mut Out) {
        if self.state.open().is_some_and(|open| open.key == key) {
            return;
        }
        self.leave(false, out);
        let steps = self.steps.remove(&key).unwrap_or_default();
        let open = Box::new(Open {
            key,
            value: value.clone(),
            pin: value.reframe,
            committed: value.clone(),
            settled: Settled::Shown(value),
            steps,
        });
        match &mut self.state {
            // Opened once the one left closes; its full picture won't show.
            State::Leaving { full, redraw, then, .. } => {
                if full.take().is_some() {
                    *redraw = true;
                }
                *then = Some(open);
                self.close_if_done(out);
            }
            _ => self.upload(open, out),
        }
    }

    /// Ask for `open`'s reduced copy.
    fn upload(&mut self, open: Box<Open>, out: &mut Out) {
        let upload = self.request();
        out.push(Action::UploadReduced(upload));
        self.set_state(State::Opening { open, upload });
    }

    fn set(&mut self, value: RenderAdjustments, out: &mut Out) {
        let Some(open) = self.state.open_mut() else { return };
        if open.value == value {
            return;
        }
        open.show(value);
        let State::Ready { pace, .. } = &self.state else { return };
        match *pace {
            Pace::Scrubbing { tick, clips, .. } => {
                self.set_pace(Pace::Scrubbing { tick, clips, next: Next::Preview })
            }
            Pace::Idle
            | Pace::Counting(_)
            | Pace::Marking(_)
            | Pace::Scrubbed
            | Pace::Settling { .. }
            | Pace::Clipping(_) => self.tick(out),
        }
    }

    /// Count the histogram of the value, the full picture on screen.
    fn count(&mut self, out: &mut Out) {
        let Some(open) = self.state.open() else { return };
        let value = open.value.clone();
        let id = self.request();
        out.push(Action::CountHistogram { id, value });
        self.set_pace(Pace::Counting(id));
    }

    /// Count the clipping of the value over every pixel, the full picture
    /// on screen showing it.
    fn count_clipping(&mut self, out: &mut Out) {
        let Some(open) = self.state.open() else { return };
        let value = open.value.clone();
        let id = self.request();
        out.push(Action::CountClipping { id, value });
        self.set_pace(Pace::Clipping(id));
    }

    fn counted(&mut self, id: RequestId, ok: bool, out: &mut Out) {
        if !matches!(self.state, State::Ready { pace: Pace::Counting(c), .. } if c == id) {
            return self.drop_stale("histogram");
        }
        if ok {
            out.push(Action::Show(id));
        }
        self.rest(out);
    }

    /// Send a preview tick of the value.
    fn tick(&mut self, out: &mut Out) {
        let Some(open) = self.state.open() else { return };
        let value = open.value.clone();
        let (tick, clips) = (self.request(), self.clips);
        out.push(Action::DrawPreview { id: tick, value, clips });
        self.set_pace(Pace::Scrubbing { tick, clips, next: Next::Nothing });
    }

    fn set_pace(&mut self, to: Pace) {
        if let State::Ready { pace, .. } = &mut self.state {
            if pace.name() != to.name() {
                tracing::debug!(from = pace.name(), to = to.name(), "adjust pace");
            }
            *pace = to;
        }
    }

    /// End the change and its clip-only view: write the value and keep an
    /// undo step if it moved. Whether a session is open.
    fn commit(&mut self, out: &mut Out) -> bool {
        self.set_clips(self.clips.only(None));
        let Some(open) = self.state.open_mut() else { return false };
        if open.value != open.committed {
            let before = std::mem::replace(&mut open.committed, open.value.clone());
            open.steps.push(before);
            self.write(out);
        }
        true
    }

    /// Write the open render's committed value.
    fn write(&mut self, out: &mut Out) {
        let id = self.request();
        let Some(open) = self.state.open() else { return };
        let (key, value) = (open.key.clone(), open.committed.clone());
        self.writes.insert(key.clone(), id);
        out.push(Action::Write { key, id, value });
    }

    /// Draw the full picture of the value, now or once the tick in flight
    /// lands, unless it is on screen or drawing.
    fn settle(&mut self, out: &mut Out) {
        let State::Ready { open, pace, .. } = &self.state else { return };
        match pace {
            pace if pace.shows_value() && open.is_settled() => {}
            Pace::Settling { value, .. } if *value == open.value => {}
            Pace::Scrubbing { tick, clips, .. } => {
                let (tick, clips) = (*tick, *clips);
                self.set_pace(Pace::Scrubbing { tick, clips, next: Next::Settle });
            }
            Pace::Idle
            | Pace::Counting(_)
            | Pace::Marking(_)
            | Pace::Scrubbed
            | Pace::Settling { .. }
            | Pace::Clipping(_) => self.full(out),
        }
    }

    /// Send the full picture of the value.
    fn full(&mut self, out: &mut Out) {
        let Some(open) = self.state.open() else { return };
        let value = open.value.clone();
        let full = self.request();
        let marks = self.clips == ClipView::Overlay;
        out.push(Action::DrawFull { id: full, value: value.clone(), marks });
        self.set_pace(Pace::Settling { full, value, marks });
    }

    /// Undo (`back`) or redo one committed change, a change in progress
    /// committed first.
    fn step(&mut self, back: bool, out: &mut Out) {
        self.clip_only(None, out);
        if !self.commit(out) {
            return;
        }
        let Some(open) = self.state.open_mut() else { return };
        let (from, to) = if back {
            (&mut open.steps.done, &mut open.steps.undone)
        } else {
            (&mut open.steps.undone, &mut open.steps.done)
        };
        let Some(value) = from.pop() else { return };
        to.push(std::mem::replace(&mut open.committed, value.clone()));
        open.show(value);
        self.write(out);
        self.settle(out);
    }

    fn preview_drawn(&mut self, id: RequestId, out: &mut Out) {
        let State::Ready { pace: Pace::Scrubbing { tick, clips, next }, .. } = self.state else {
            return self.drop_stale("preview");
        };
        if tick != id {
            return self.drop_stale("preview");
        }
        // Not if a clip-only view started or ended since: the draw that
        // follows shows the view there is now.
        if clips.end() == self.clips.end() {
            out.push(Action::Show(id));
            self.set_marked(clips);
        }
        match next {
            Next::Nothing => self.set_pace(Pace::Scrubbed),
            Next::Preview => self.tick(out),
            Next::Settle => self.full(out),
        }
    }

    /// The view on screen of full picture `id` drawn, or not (`ok`): then
    /// what it was to replace goes if it shows clipping as no longer asked,
    /// rather than wait for the whole.
    fn on_screen_drawn(&mut self, id: RequestId, ok: bool, out: &mut Out) {
        let State::Ready { pace: Pace::Settling { full, marks, .. }, marked, .. } = &self.state
        else {
            return self.drop_stale("view on screen");
        };
        if *full != id {
            return self.drop_stale("view on screen");
        }
        let drawn_as = if *marks { ClipView::Overlay } else { ClipView::Off };
        if ok {
            out.push(Action::Show(id));
            self.set_marked(drawn_as);
        } else if *marked != ClipView::Off && *marked != drawn_as {
            out.push(Action::DropMarked);
            self.set_marked(ClipView::Off);
        }
    }

    /// Full picture `id` drawn, its clipping still to count if `counting`.
    fn full_drawn(&mut self, id: RequestId, counting: bool, out: &mut Out) {
        match &mut self.state {
            State::Ready { open, pace: Pace::Settling { full, value, marks }, marked }
                if *full == id =>
            {
                let marks = *marks;
                *marked = if marks { ClipView::Overlay } else { ClipView::Off };
                let value = std::mem::take(value);
                open.settle_on(match counting {
                    true => Settled::Unclipped(value),
                    false => Settled::Shown(value),
                });
                out.push(Action::Show(id));
                match (counting, marks) {
                    (true, _) => self.set_pace(Pace::Clipping(id)),
                    (false, true) => self.set_pace(Pace::Idle),
                    (false, false) => self.rest(out),
                }
            }
            State::Leaving { full, redraw, .. } if *full == Some(id) => {
                out.push(Action::Show(id));
                *full = None;
                *redraw = false;
                self.close_if_done(out);
            }
            _ => self.drop_stale("full picture"),
        }
    }

    fn clipped(&mut self, id: RequestId, out: &mut Out) {
        let State::Ready { open, pace: Pace::Clipping(c), .. } = &mut self.state else {
            return self.drop_stale("clipping");
        };
        if *c != id {
            return self.drop_stale("clipping");
        }
        if let Settled::Unclipped(value) = &open.settled {
            open.settle_on(Settled::Shown(value.clone()));
        }
        out.push(Action::Show(id));
        self.rest(out);
    }

    fn draw_failed(&mut self, id: RequestId, why: String, out: &mut Out) {
        let current = match &self.state {
            State::Ready { pace: Pace::Scrubbing { tick, .. }, .. } => *tick == id,
            State::Ready { pace: Pace::Settling { full, .. } | Pace::Clipping(full), .. } => {
                *full == id
            }
            State::Leaving { full, .. } => *full == Some(id),
            _ => false,
        };
        if !current {
            return self.drop_stale("draw failure");
        }
        tracing::debug!("adjust: a draw failed: {why}");
        match self.take() {
            State::Ready { open, pace, .. } => {
                out.push(Action::FreeGpu);
                self.set_state(State::Failed { open: on_screen(open, pace), why });
            }
            State::Leaving { key, then, .. } => {
                self.state = State::Leaving { key, full: None, redraw: true, then };
                self.close_if_done(out);
            }
            other => self.state = other,
        }
    }

    fn written(&mut self, key: &RenderId, id: RequestId, out: &mut Out) {
        if self.writes.get(key) != Some(&id) {
            // A later write of the render is still to come.
            return;
        }
        self.writes.remove(key);
        self.close_if_done(out);
    }

    /// Leave the open render, a change in progress committed: Leaving
    /// until its write and, if `draw`, its last full draw are in. An open
    /// waiting on an earlier leave is dropped.
    fn leave(&mut self, draw: bool, out: &mut Out) {
        if let State::Leaving { then, .. } = &mut self.state
            && let Some(open) = then.take()
        {
            self.steps.insert(open.key, open.steps);
        }
        if !self.commit(out) {
            return;
        }
        let (open, ready) = match self.take() {
            State::Ready { open, pace, .. } => (on_screen(open, pace), true),
            State::Opening { open, .. } | State::Away(open) | State::Failed { open, .. } => {
                (open, false)
            }
            other @ (State::Closed | State::Leaving { .. }) => {
                self.state = other;
                return;
            }
        };
        let Open { key, committed, settled, steps, .. } = *open;
        self.steps.insert(key.clone(), steps);
        let shown = settled.value() == Some(&committed);
        // Drawn only where the GPU copies still are; else the viewer draws it.
        let full = (!shown && ready && draw).then(|| {
            let id = self.request();
            out.push(Action::DrawFull { id, value: committed, marks: false });
            id
        });
        self.reported = None;
        let redraw = !shown && full.is_none();
        self.set_state(State::Leaving { key, full, redraw, then: None });
        self.close_if_done(out);
    }

    /// Closed, once leaving's write and full draw are in, then the open
    /// waiting on it. The same render opened again isn't reported closed:
    /// it draws its full picture itself if the screen doesn't show it.
    fn close_if_done(&mut self, out: &mut Out) {
        let State::Leaving { key, full: None, redraw, then } = &mut self.state else { return };
        if self.writes.contains_key(key) {
            return;
        }
        let (key, redraw, mut then) = (key.clone(), *redraw, then.take());
        out.push(Action::FreeGpu);
        match then.as_mut() {
            Some(open) if open.key == key => {
                if redraw {
                    open.settle_on(Settled::Stale);
                }
            }
            _ => out.push(Action::Report(Report::Closed { key, redraw })),
        }
        self.set_state(State::Closed);
        if let Some(open) = then {
            self.upload(open, out);
        }
    }
}

/// `open` as the screen has it under `pace`: with a preview over the full
/// picture, what the full picture shows no longer counts.
/// Its clipping, while being counted, stays owed ([`Settled::Unclipped`]).
fn on_screen(mut open: Box<Open>, pace: Pace) -> Box<Open> {
    if !pace.shows_value() {
        open.settle_on(Settled::Stale);
    }
    open
}

#[cfg(test)]
#[path = "machine_tests.rs"]
mod tests;

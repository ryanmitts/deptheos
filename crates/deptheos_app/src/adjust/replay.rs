//! Replays fixed Adjust sessions through the real [`AdjustSession`], its
//! pool and its locks, on a synthetic stack in a Library of its own. A
//! script's changes and what the session says go in one timed log, which
//! [`Replayed::of`] reads. The `adjust_replay` example runs it.

use std::path::Path;
use std::sync::{Arc, Condvar, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};

use deptheos_render::{Adjustments, Reframe, Sharpening};
use image::RgbImage;
use rayon::prelude::*;
use serde_json::{Value, json};

use super::histogram::Counted;
use super::machine::Phase;
use super::preview::{Draft, FlatPicture, Region, Shown};
use super::session::{AdjustSession, Observer, Update};
use super::timing::{FullDraw, Timing, ViewDraw};
use crate::engine::present::{ScreenSpace, set_screen};
use crate::library::adjustments::RenderAdjustments;
use crate::library::history::{History, Made};
use crate::library::ids::StackId;
use crate::{CompletedStack, Engine, Error, RenderId, Result};

/// The longest wait for one thing of the session.
const WAIT: Duration = Duration::from_secs(120);

/// A step of a script. A label names what a change or release measures;
/// [`SETUP`]'s are left out of the results.
#[derive(Clone, Debug)]
pub enum Step {
    Set(Adjustments, &'static str),
    Commit(&'static str),
    Pause(Duration),
    /// Wait this share of the last finished full picture's time.
    PauseOfFull(f64),
    Away,
    Back,
    /// Wait for what follows the script's last step but waits.
    Wait(Awaited),
}

pub const SETUP: &str = "setup";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Awaited {
    Preview,
    /// The full picture in, its clipping counted over every pixel.
    Counted,
    /// The full picture's draw holds the copies.
    FullBegan,
    Away,
    /// Open again, its picture or histogram in.
    Opened,
    /// Closed, its thumbnail drawn again.
    Left,
}

/// One fixed session.
pub struct Case {
    pub name: String,
    pub screen: ScreenSpace,
    pub shown: Shown,
    pub base: Adjustments,
    pub steps: Vec<Step>,
}

/// What the log holds.
#[derive(Clone, Debug)]
enum Entry {
    Set(Adjustments, &'static str),
    Commit(&'static str),
    Away,
    Back,
    View(ViewDraw),
    Tick {
        value: Adjustments,
        queued: f64,
        drew: f64,
        shown: bool,
    },
    FullBegan,
    Full(FullDraw),
    FullDropped,
    Preview,
    OnScreen,
    Settled,
    /// A histogram in, its clipping counted over this.
    Histogram(Counted),
    IsAway,
    Rewritten,
    Failed,
}

impl Entry {
    fn is(&self, awaited: Awaited) -> bool {
        match awaited {
            Awaited::Preview => matches!(self, Self::Preview),
            Awaited::Counted => matches!(self, Self::Histogram(Counted::Full)),
            Awaited::FullBegan => matches!(self, Self::FullBegan),
            Awaited::Away => matches!(self, Self::IsAway),
            Awaited::Opened => matches!(self, Self::Histogram(_)),
            Awaited::Left => matches!(self, Self::Rewritten),
        }
    }
}

type Log = Vec<(Instant, Entry)>;

#[derive(Default)]
struct Recorder {
    log: Mutex<Log>,
    changed: Condvar,
    session: OnceLock<Weak<AdjustSession>>,
    /// The preview on screen, given back as the next replaces it.
    on_screen: Mutex<Option<FlatPicture>>,
}

impl Recorder {
    /// Adds `entry`; where the log then ends.
    fn add(&self, entry: Entry) -> usize {
        let mut log = crate::lock(&self.log);
        log.push((Instant::now(), entry));
        self.changed.notify_all();
        log.len()
    }

    fn show(&self, picture: Option<FlatPicture>) {
        let last = std::mem::replace(&mut *crate::lock(&self.on_screen), picture);
        let session = self.session.get().and_then(Weak::upgrade);
        if let (Some(last), Some(session)) = (last, session) {
            session.give_back(last);
        }
    }

    fn wait(&self, from: usize, awaited: Awaited) -> Result<()> {
        let log = crate::lock(&self.log);
        let waiting = |log: &mut Log| {
            !log[from..].iter().any(|(_, e)| e.is(awaited) || matches!(e, Entry::Failed))
        };
        let (log, _) =
            self.changed.wait_timeout_while(log, WAIT, waiting).unwrap_or_else(|e| e.into_inner());
        match log[from..].iter().any(|(_, e)| e.is(awaited)) {
            true => Ok(()),
            false => Err(Error::InvalidState(format!("the replay waited for {awaited:?}"))),
        }
    }

    /// How long the last finished full picture took.
    fn last_full(&self) -> Duration {
        let log = crate::lock(&self.log);
        let full = log.iter().rev().find_map(|(_, e)| match e {
            Entry::Full(f) => Some(f.drew + f.presented + f.clipped + f.again + f.histogram),
            _ => None,
        });
        Duration::from_secs_f64(full.unwrap_or(0.0) / 1e3)
    }
}

impl Observer for Recorder {
    fn update(&self, update: Update) {
        match update {
            Update::Preview { picture, .. } => {
                self.add(Entry::Preview);
                self.show(Some(picture));
            }
            Update::OnScreen { picture, .. } => {
                self.add(Entry::OnScreen);
                self.show(Some(picture));
            }
            Update::Settled { histogram, .. } => {
                self.add(Entry::Settled);
                self.show(None);
                self.add(Entry::Histogram(histogram.clipping.counted));
            }
            Update::Histogram { histogram, .. } => {
                self.add(Entry::Histogram(histogram.clipping.counted));
            }
            Update::Rewritten(_) => {
                self.add(Entry::Rewritten);
            }
            Update::Status(status) => match status.phase {
                Phase::Away => drop(self.add(Entry::IsAway)),
                Phase::Failed(_) => drop(self.add(Entry::Failed)),
                _ => {}
            },
            _ => {}
        }
    }

    fn timed(&self, timing: Timing<'_>) {
        self.add(match timing {
            Timing::View(view) => Entry::View(view),
            Timing::Tick { value, queued, drew, shown } => {
                Entry::Tick { value: value.adjustments.clone(), queued, drew, shown }
            }
            Timing::FullBegan => Entry::FullBegan,
            Timing::Full(full) => Entry::Full(full),
            Timing::FullDropped => Entry::FullDropped,
        });
    }
}

/// A stack open in Adjust, in the Library at a folder of its own.
pub struct Replay {
    session: Arc<AdjustSession>,
    heard: Arc<Recorder>,
    key: RenderId,
    stack: Arc<CompletedStack>,
}

impl Replay {
    /// A synthetic `size` stack saved in a new Library at `folder`.
    pub fn new(engine: Arc<Engine>, folder: &Path, size: [u32; 2]) -> Result<Self> {
        let frames = ["a.png", "b.png"].map(|n| folder.join(n)).to_vec();
        for frame in &frames {
            std::fs::write(frame, b"frame")
                .map_err(|e| Error::InvalidState(format!("a frame not written: {e}")))?;
        }
        let history = Arc::new(History::open(folder)?);
        let stack = CompletedStack::srgb(size[0], size[1], scene(size), frames.clone());
        let thumbnail = RgbImage::new(3, 2);
        let made = Made::Stacked { base: None };
        let render = history.save_render(&frames, &stack, &thumbnail, &StackId::new(), &made)?;
        let heard = Arc::new(Recorder::default());
        let session = Arc::new(AdjustSession::new(engine, history, heard.clone()));
        let _ = heard.session.set(Arc::downgrade(&session));
        Ok(Self { session, heard, key: render.id, stack: Arc::new(stack) })
    }

    /// Opens the stack, runs `case` from its base settled, and leaves.
    pub fn run(&self, case: &Case) -> Result<Replayed> {
        set_screen(case.screen);
        crate::lock(&self.heard.log).clear();
        self.session.open(self.key.clone(), self.stack.clone());
        self.heard.wait(0, Awaited::Opened)?;
        self.session.view(case.shown, 0.0);
        let setup = [
            Step::Set(case.base.clone(), SETUP),
            Step::Wait(Awaited::Preview),
            Step::Commit(SETUP),
            Step::Wait(Awaited::Counted),
        ];
        let ran = setup.iter().chain(&case.steps).try_fold(0, |from, step| self.step(step, from));
        let ran = ran.and_then(|_| {
            let from = crate::lock(&self.heard.log).len();
            self.session.leave();
            self.heard.wait(from, Awaited::Left)
        });
        self.heard.show(None);
        ran?;
        Ok(Replayed::of(&crate::lock(&self.heard.log)))
    }

    /// Carries out `step`; what it waits for next comes after the log's
    /// entry returned, `from` unless it adds one.
    fn step(&self, step: &Step, from: usize) -> Result<usize> {
        let session = &self.session;
        Ok(match step {
            Step::Set(value, label) => {
                let at = self.heard.add(Entry::Set(value.clone(), label));
                let (adjustments, reframe) = (value.clone(), Reframe::NONE);
                session.set(RenderAdjustments { adjustments, reframe });
                at
            }
            Step::Commit(label) => {
                let at = self.heard.add(Entry::Commit(label));
                session.commit();
                at
            }
            Step::Away => {
                let at = self.heard.add(Entry::Away);
                session.away();
                at
            }
            Step::Back => {
                let at = self.heard.add(Entry::Back);
                session.back();
                at
            }
            Step::Pause(pause) => {
                std::thread::sleep(*pause);
                from
            }
            Step::PauseOfFull(share) => {
                std::thread::sleep(self.heard.last_full().mul_f64(*share));
                from
            }
            Step::Wait(awaited) => {
                self.heard.wait(from, *awaited)?;
                from
            }
        })
    }
}

/// A change whose preview was shown.
#[derive(Clone, Debug, PartialEq)]
pub struct Change {
    pub label: &'static str,
    /// From before the slider's call to the preview's delivery.
    pub latency: f64,
    /// Waiting for a thread of the pool.
    pub queued: f64,
    /// The tick's draw, its wait for the copies included.
    pub drew: f64,
    pub view: ViewDraw,
    /// Set while a full picture was being drawn.
    pub during_full: bool,
}

/// A release: to the view on screen, to the full picture and to its
/// clipping counted over every pixel, if each came before the next change
/// or release.
#[derive(Clone, Debug, PartialEq)]
pub struct Release {
    pub label: &'static str,
    pub on_screen: Option<f64>,
    pub settled: Option<f64>,
    pub counted: Option<f64>,
}

/// What a case measured, in milliseconds.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Replayed {
    pub changes: Vec<Change>,
    /// Changes no preview showed, by label: a newer one was drawn instead.
    pub skipped: Vec<&'static str>,
    pub releases: Vec<Release>,
    pub fulls: Vec<FullDraw>,
    /// Full pictures not wanted by the time they were drawn.
    pub dropped: usize,
    /// Ticks drawn and not shown.
    pub stale: usize,
}

impl Replayed {
    /// Reads `log`. A tick names its value, and the ticks shown are in the
    /// order of the previews; a preview is the latest change to its tick's
    /// value.
    fn of(log: &[(Instant, Entry)]) -> Self {
        let ms = |from: Instant, to: Instant| to.duration_since(from).as_secs_f64() * 1e3;
        let mut out = Self::default();
        // Each change, whether one full picture was being drawn, and its
        // preview's result.
        let mut sets: Vec<(Instant, &Adjustments, &'static str, bool, bool)> = Vec::new();
        let mut shown = std::collections::VecDeque::new();
        let mut view = None;
        let mut full = false;
        let mut release: Option<(Instant, Release)> = None;
        for (at, entry) in log {
            match entry {
                Entry::Set(value, label) => {
                    out.releases.extend(release.take().map(|(_, r)| r));
                    sets.push((*at, value, label, full, false));
                }
                Entry::Commit(label) => {
                    out.releases.extend(release.take().map(|(_, r)| r));
                    release = Some((
                        *at,
                        Release { label, on_screen: None, settled: None, counted: None },
                    ));
                }
                Entry::View(v) if v.draft == Draft::Tick => view = Some(*v),
                Entry::Tick { value, queued, drew, shown: true } => {
                    shown.push_back((value, *queued, *drew, view.take()));
                }
                Entry::Tick { shown: false, .. } => out.stale += 1,
                Entry::Preview => {
                    let Some((value, queued, drew, Some(view))) = shown.pop_front() else {
                        continue;
                    };
                    // A change drawn again, as when the overlay turns on, is
                    // matched once.
                    let of = sets.iter_mut().rev().find(|(_, v, ..)| *v == value);
                    if let Some((set, _, label, during_full, matched @ false)) = of {
                        *matched = true;
                        let (latency, during_full) = (ms(*set, *at), *during_full);
                        out.changes.push(Change {
                            label,
                            latency,
                            queued,
                            drew,
                            view,
                            during_full,
                        });
                    }
                }
                Entry::OnScreen => {
                    if let Some((from, r)) = &mut release {
                        r.on_screen.get_or_insert(ms(*from, *at));
                    }
                }
                Entry::Settled => {
                    if let Some((from, r)) = &mut release {
                        r.settled.get_or_insert(ms(*from, *at));
                    }
                }
                Entry::Histogram(Counted::Full) => {
                    if let Some((from, r)) = &mut release {
                        r.counted.get_or_insert(ms(*from, *at));
                    }
                }
                Entry::FullBegan => full = true,
                Entry::Full(drawn) => {
                    full = false;
                    out.fulls.push(*drawn);
                }
                Entry::FullDropped => {
                    full = false;
                    out.dropped += 1;
                }
                Entry::Away
                | Entry::Back
                | Entry::View(_)
                | Entry::Histogram(Counted::Small)
                | Entry::IsAway
                | Entry::Rewritten
                | Entry::Failed => {}
            }
        }
        out.releases.extend(release.map(|(_, r)| r));
        out.skipped = sets.iter().filter(|s| !s.4).map(|s| s.2).collect();
        out.changes.retain(|c| c.label != SETUP);
        out.releases.retain(|r| r.label != SETUP);
        out.skipped.retain(|label| *label != SETUP);
        out
    }

    /// Every sample, as JSON.
    pub fn json(&self) -> Value {
        let change = |c: &Change| {
            json!({
                "label": c.label, "latency": c.latency, "queued": c.queued, "drew": c.drew,
                "during_full": c.during_full, "waited": c.view.waited,
                "resolved": c.view.resolved, "view_drew": c.view.drew,
                "histogram": c.view.histogram, "uploaded_bytes": c.view.uploaded,
                "read_back_bytes": c.view.read_back,
            })
        };
        let release = |r: &Release| json!({"label": r.label, "on_screen": r.on_screen, "settled": r.settled, "counted": r.counted});
        let full = |f: &FullDraw| {
            json!({
                "waited": f.waited, "drew": f.drew, "presented": f.presented,
                "clipped": f.clipped, "waited_again": f.waited_again, "again": f.again,
                "histogram": f.histogram,
            })
        };
        json!({
            "changes": self.changes.iter().map(change).collect::<Vec<_>>(),
            "skipped": self.skipped,
            "releases": self.releases.iter().map(release).collect::<Vec<_>>(),
            "fulls": self.fulls.iter().map(full).collect::<Vec<_>>(),
            "fulls_dropped": self.dropped,
            "ticks_stale": self.stale,
        })
    }
}

/// A scene of soft shapes, hard edges, fine lines and grain, the same each
/// time.
fn scene([w, h]: [u32; 2]) -> Vec<u16> {
    let mut pixels = vec![0u16; w as usize * h as usize * 3];
    pixels.par_chunks_mut(w as usize * 3).enumerate().for_each(|(y, row)| {
        for (x, rgb) in row.as_chunks_mut::<3>().0.iter_mut().enumerate() {
            let soft = (x as f32 / 310.0).sin() * (y as f32 / 270.0).cos();
            let block = if (x / 600 + y / 500) % 2 == 0 { 0.12 } else { 0.5 };
            let line = if x % 7 == 0 || y % 11 == 0 { 0.4 } else { 1.0 };
            let grain = ((x + y * w as usize).wrapping_mul(2_654_435_761) >> 20) % 4096;
            let v = (block + 0.1 * soft + grain as f32 / 40_960.0) * line;
            *rgb = [1.0, 0.9, 0.8].map(|c| (v * c * 65_535.0) as u16);
        }
    });
    pixels
}

/// `n` values near `base`, each a little more exposure, none the same.
struct Nudges(Adjustments, u32);

impl Nudges {
    fn next(&mut self) -> Adjustments {
        self.1 += 1;
        Adjustments { exposure: self.0.exposure + 0.0005 * f64::from(self.1), ..self.0.clone() }
    }
}

/// The fixed sessions on a `size` picture.
pub fn cases(size: [u32; 2]) -> Vec<Case> {
    let [w, h] = size;
    let fit = Shown { zoom: 1600.0 / w.max(h) as f32, visible: Region::whole(w, h) };
    // As large as a phone's, a size its log has.
    let [vw, vh] = [1336.min(w), 1732.min(h)];
    let visible = Region { x: (w - vw) / 2, y: (h - vh) / 2, width: vw, height: vh };
    let full = Shown { zoom: 1.0, visible };
    let plain = Adjustments { contrast: 10.0, ..Adjustments::NEUTRAL };
    let local = Adjustments { highlights: -30.0, shadows: 40.0, clarity: 25.0, ..plain.clone() };
    let texture = Adjustments { texture: 30.0, ..local.clone() };
    let every = Adjustments {
        whites: 10.0,
        blacks: -10.0,
        vibrance: 10.0,
        saturation: 10.0,
        white_balance: deptheos_render::WhiteBalance::Relative { temperature: 10.0, tint: 5.0 },
        sharpening: Sharpening { amount: 50.0, ..Sharpening::NONE },
        vignette: deptheos_render::Vignette { amount: -20.0, ..deptheos_render::Vignette::NONE },
        ..texture.clone()
    };
    use ScreenSpace::{DisplayP3 as P3, Srgb};
    let mut cases = Vec::new();
    let mut case = |name: &str, screen, shown, base: &Adjustments, steps: Vec<Step>| {
        let name = name.to_string();
        cases.push(Case { name, screen, shown, base: base.clone(), steps });
    };
    case("warmup", P3, full, &every, ticks(&every, 20));
    case("exposure, fit, sRGB", Srgb, fit, &plain, ticks(&plain, 120));
    case("exposure, fit, P3", P3, fit, &plain, ticks(&plain, 120));
    case("exposure, 100%, P3", P3, full, &plain, ticks(&plain, 120));
    case("local tone, fit, P3", P3, fit, &local, ticks(&local, 120));
    case("local tone, 100%, P3", P3, full, &local, ticks(&local, 120));
    case("Texture, 100%, P3", P3, full, &texture, ticks(&texture, 120));
    case("every slider, 100%, P3", P3, full, &every, ticks(&every, 120));
    case("first use, 100%, P3", P3, full, &plain, first_use(&plain, &local, 6));
    case("after a full draw, local tone, P3", P3, full, &local, after_full(&local, 12));
    case("after a full draw, Texture, P3", P3, full, &texture, after_full(&texture, 12));
    for pause in [200, 400, 800] {
        let name = format!("quick releases, {pause} ms, Texture, P3");
        case(&name, P3, full, &texture, releases(&texture, pause, 8));
    }
    case("during a full draw, plain, P3", P3, full, &plain, during(&plain, 100));
    case("during a full draw, local tone, sRGB", Srgb, full, &local, during(&local, 100));
    case("during a full draw, Texture, sRGB", Srgb, full, &texture, during(&texture, 100));
    case("during a full draw, Texture, P3", P3, full, &texture, during(&texture, 100));
    case("long drag, 120 a second, Texture, P3", P3, full, &texture, drag(&texture, 600));
    cases
}

/// Changes each made once the last is shown.
fn ticks(base: &Adjustments, n: usize) -> Vec<Step> {
    let mut next = Nudges(base.clone(), 0);
    (0..n)
        .flat_map(|_| [Step::Set(next.next(), "tick"), Step::Wait(Awaited::Preview)])
        .chain([Step::Commit("release"), Step::Wait(Awaited::Counted)])
        .collect()
}

/// The local tone turned on over copies with none of its values.
fn first_use(plain: &Adjustments, local: &Adjustments, n: usize) -> Vec<Step> {
    let (mut off, mut on) = (Nudges(plain.clone(), 0), Nudges(local.clone(), 1000));
    (0..n)
        .flat_map(|_| {
            [
                Step::Set(off.next(), SETUP),
                Step::Wait(Awaited::Preview),
                Step::Commit(SETUP),
                Step::Wait(Awaited::Counted),
                Step::Away,
                Step::Wait(Awaited::Away),
                Step::Back,
                Step::Wait(Awaited::Opened),
                Step::Set(on.next(), "first use"),
                Step::Wait(Awaited::Preview),
                Step::Commit("first use"),
                Step::Wait(Awaited::Counted),
            ]
        })
        .collect()
}

/// The first tick once a full picture is in, then another.
fn after_full(base: &Adjustments, n: usize) -> Vec<Step> {
    let mut next = Nudges(base.clone(), 0);
    (0..n)
        .flat_map(|_| {
            [
                Step::Set(next.next(), "first after a full draw"),
                Step::Wait(Awaited::Preview),
                Step::Set(next.next(), "normal"),
                Step::Wait(Awaited::Preview),
                Step::Commit("release"),
                Step::Wait(Awaited::Counted),
            ]
        })
        .collect()
}

/// Short drags at 60 changes a second, `pause` ms after each release.
fn releases(base: &Adjustments, pause: u64, n: usize) -> Vec<Step> {
    let mut next = Nudges(base.clone(), 0);
    let mut steps = Vec::new();
    for _ in 0..n {
        for _ in 0..10 {
            steps.push(Step::Set(next.next(), "drag"));
            steps.push(Step::Pause(Duration::from_micros(16_667)));
        }
        steps.push(Step::Commit("release"));
        steps.push(Step::Pause(Duration::from_millis(pause)));
    }
    steps.push(Step::Wait(Awaited::Counted));
    steps
}

/// A change made while the full picture is being drawn, spread over how
/// long one takes: from as its draw begins to 95% of the way through.
fn during(base: &Adjustments, n: usize) -> Vec<Step> {
    let mut next = Nudges(base.clone(), 0);
    (0..n)
        .flat_map(|i| {
            [
                Step::Set(next.next(), SETUP),
                Step::Wait(Awaited::Preview),
                Step::Commit("interrupted"),
                Step::Wait(Awaited::FullBegan),
                Step::PauseOfFull(0.05 * (i % 20) as f64),
                Step::Set(next.next(), "during a full draw"),
                Step::Wait(Awaited::Preview),
                Step::Commit("release"),
                Step::Wait(Awaited::Counted),
            ]
        })
        .collect()
}

/// `n` changes, 120 a second, then a release.
fn drag(base: &Adjustments, n: usize) -> Vec<Step> {
    let mut next = Nudges(base.clone(), 0);
    let change = |_| [Step::Set(next.next(), "drag"), Step::Pause(Duration::from_micros(8_333))];
    (0..n).flat_map(change).chain([Step::Commit("release"), Step::Wait(Awaited::Counted)]).collect()
}

#[cfg(test)]
#[path = "replay_tests.rs"]
mod tests;

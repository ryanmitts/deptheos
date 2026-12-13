//! The session on a real Library and the GPU: an open, a drag and its
//! commit written, undo, the eyedropper, leaving with its thumbnail drawn
//! again, a damaged file, and the delete's proof.

use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use image::RgbImage;

use deptheos_render::WhiteBalance;

use super::*;
use crate::library::history::Made;
use crate::library::ids::StackId;
use crate::library::thumbnails::rewrite::draw_from;

const W: u32 = 96;
const H: u32 = 64;
const WAIT: Duration = Duration::from_secs(30);

/// What the app heard, as text, and the last on-screen and settled
/// pictures' pixels.
#[derive(Default)]
struct Heard {
    log: Mutex<Vec<String>>,
    changed: Condvar,
    on_screen: Mutex<Option<(deptheos_render::dng_render::Region, u32, Vec<u8>)>>,
    settled: Mutex<Option<crate::engine::present::CpuImage>>,
    /// The angle the last settled picture was drawn at.
    settled_angle: Mutex<f64>,
    histogram: Mutex<Option<Histogram>>,
    marks: Mutex<Option<FlatPicture>>,
    /// Run as what is marked is dropped, once.
    on_drop: Mutex<Option<Box<dyn FnOnce() + Send>>>,
}

impl Observer for Heard {
    fn update(&self, update: Update) {
        let line = match update {
            Update::Status(status) => format!("status {:?} undo {}", status.phase, status.undo),
            Update::Preview { picture, .. } => {
                format!("preview {}x{}", picture.width, picture.height)
            }
            Update::OnScreen { picture, .. } => {
                let line = format!("on screen {}x{}", picture.width, picture.height);
                *crate::lock(&self.on_screen) =
                    Some((picture.covers, picture.width, picture.pixels));
                line
            }
            Update::Marks(marks) => {
                let line = match &marks {
                    Some(m) => format!("marks {}x{} at {:?}", m.width, m.height, m.covers),
                    None => "marks off".into(),
                };
                *crate::lock(&self.marks) = marks;
                line
            }
            Update::Settled { picture, histogram, marks, .. } => {
                let line = format!(
                    "settled {}x{} {}",
                    picture.width(),
                    picture.height(),
                    histogram.pixels
                );
                *crate::lock(&self.histogram) = Some(histogram);
                *crate::lock(&self.marks) = marks;
                *crate::lock(&self.settled_angle) = picture.angle();
                if picture.first_level == 0 {
                    *crate::lock(&self.settled) = Some(picture.levels[0].assemble());
                }
                line
            }
            Update::DropMarked => {
                let on_drop = crate::lock(&self.on_drop).take();
                if let Some(on_drop) = on_drop {
                    on_drop();
                }
                "drop marked".into()
            }
            Update::Histogram { histogram, .. } => format!("histogram {}", histogram.pixels),
            Update::Closed { redraw, .. } => format!("closed {redraw}"),
            Update::Rewritten(_) => "rewritten".into(),
            Update::Notice(text) => format!("notice {text}"),
        };
        crate::lock(&self.log).push(line);
        self.changed.notify_all();
    }
}

impl Heard {
    /// Wait until a line heard after the first `from` starts with `start`;
    /// the count heard then.
    fn wait_for(&self, from: usize, start: &str) -> usize {
        let mut log = crate::lock(&self.log);
        loop {
            if let Some(i) = log.iter().skip(from).position(|l| l.starts_with(start)) {
                return from + i + 1;
            }
            let (next, timeout) = self.changed.wait_timeout(log, WAIT).unwrap();
            log = next;
            assert!(!timeout.timed_out(), "no {start:?} after {from}: {:?}", *log);
        }
    }
}

struct Library {
    _dir: tempfile::TempDir,
    history: Arc<History>,
    key: RenderId,
    stack: Arc<CompletedStack>,
}

/// A Library with one render of a gray `spot` on a mid gray.
fn made(spot: [u16; 3]) -> Library {
    let dir = tempfile::tempdir().unwrap();
    let history = Arc::new(History::open(dir.path()).unwrap());
    let frames: Vec<PathBuf> = ["a.png", "b.png"].map(|n| dir.path().join(n)).to_vec();
    for frame in &frames {
        std::fs::write(frame, b"frame").unwrap();
    }
    let mut pixels = Vec::new();
    for y in 0..H {
        for x in 0..W {
            let near = x.abs_diff(70) <= 4 && y.abs_diff(20) <= 4;
            pixels.extend(if near { spot } else { [24000; 3] });
        }
    }
    let stack = CompletedStack::srgb(W, H, pixels, frames.clone());
    let render = history
        .save_render(
            &frames,
            &stack,
            &RgbImage::new(W, H),
            &StackId::new(),
            &Made::Stacked { base: None },
        )
        .unwrap();
    let stack = Arc::new(history.load_render(&render.id).unwrap());
    Library { _dir: dir, history, key: render.id, stack }
}

fn start(engine: Arc<Engine>, library: &Library) -> (AdjustSession, Arc<Heard>) {
    let heard = Arc::new(Heard::default());
    (AdjustSession::new(engine, library.history.clone(), heard.clone()), heard)
}

/// `library`'s adjustments as last saved. While the store thread is
/// replacing the file Windows refuses a read, so one that fails is tried
/// again for a few seconds.
fn saved(library: &Library) -> RenderAdjustments {
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let result =
            library.history.render(&library.key).map_err(|e| format!("{e:?}")).and_then(|render| {
                library.history.adjustments(&render).map_err(|e| format!("{e:?}"))
            });
        match result {
            Ok(saved) => return saved,
            Err(e) if Instant::now() >= deadline => panic!("saved adjustments: {e}"),
            Err(_) => std::thread::sleep(Duration::from_millis(5)),
        }
    }
}

#[test]
fn a_drag_previews_then_its_commit_settles_writes_and_undoes() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "status Ready");
    // Already on screen as opened: only its histogram is counted.
    let at = heard.wait_for(at, "histogram");

    for v in [0.3, 0.6, 1.0] {
        session.set_slider(Slider::Exposure, v);
    }
    let at = heard.wait_for(at, "preview");
    session.commit();
    let at = heard.wait_for(at, "settled 96x64");
    // Written once, after the change, not per tick.
    wait_until(|| saved(&library).adjustments.exposure == 1.0);

    session.undo();
    let at = heard.wait_for(at, "settled");
    wait_until(|| saved(&library).adjustments.exposure == 0.0);
    assert_eq!(session.status().map(|s| (s.undo, s.redo)), Some((0, 1)));

    session.leave();
    let at = heard.wait_for(at, "closed");
    heard.wait_for(at, "rewritten");
    assert!(
        crate::lock(&session.inner.core)
            .machine
            .closed(std::slice::from_ref(&library.key))
            .is_some()
    );
}

/// Leaving a render off neutral draws its thumbnail from the copies held,
/// after a drag and its settle, the same bytes as copies made again from
/// the stored pixels draw.
#[test]
fn leaving_draws_the_thumbnail_from_the_copies_held_as_from_new_ones() {
    use crate::library::render_file::{THUMBNAIL_FILE, encode_thumbnail};
    use deptheos_render::reframe::{Rect, Turn};
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine.clone(), &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "histogram");
    let crop = Rect { x: 10, y: 4, width: 80, height: 50 };
    session.set_reframe(Reframe { crop: Some(crop), turn: Turn::Quarter, ..Reframe::NONE });
    session.set_slider(Slider::Exposure, 0.6);
    session.set_slider(Slider::Clarity, 40.0);
    let at = heard.wait_for(at, "preview");
    session.commit();
    let at = heard.wait_for(at, "settled");
    let value = session.status().unwrap().value;
    let generation = engine.generations().of(&library.key);
    let stack = &library.stack;
    let drawn = crate::library::thumbnails::rewrite::draw;
    let fresh = drawn(&engine, stack, &stack.pixels, &value, generation).unwrap().unwrap();
    let held = {
        let mut gpu = crate::lock(&session.inner.copies);
        draw_from(&engine, stack, &mut gpu.as_mut().unwrap().copies, &value).unwrap()
    };
    assert!(held == fresh, "drawn from the copies held");

    session.leave();
    let at = heard.wait_for(at, "closed");
    heard.wait_for(at, "rewritten");
    let file = std::fs::read(library.history.render_path(&library.key).join(THUMBNAIL_FILE));
    assert!(file.unwrap() == encode_thumbnail(&fresh).unwrap(), "the thumbnail written");
}

/// Past 50% the settle hands over the view on screen first, that window of
/// the full picture it then settles on (ADR-138).
#[test]
fn a_settle_shows_the_view_on_screen_before_the_whole() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "status Ready");
    let visible = deptheos_render::dng_render::Region { x: 40, y: 8, width: 48, height: 32 };
    session.view(Shown { zoom: 2.0, visible }, 0.0);
    session.set_slider(Slider::Exposure, 0.5);
    session.set_slider(Slider::Clarity, 40.0);
    let at = heard.wait_for(at, "preview");
    session.commit();
    let on_screen = heard.wait_for(at, "on screen 48x32");
    let settled = heard.wait_for(at, "settled 96x64");
    assert!(on_screen < settled, "{:?}", crate::lock(&heard.log));

    let (covers, width, pixels) = crate::lock(&heard.on_screen).take().unwrap();
    assert_eq!((covers, width), (visible, 48));
    let whole = crate::lock(&heard.settled).take().unwrap();
    let texel = pixels.len() / (48 * 32);
    let row = whole.width as usize * texel;
    for y in 0..32 {
        let at = (y + 8) * row + 40 * texel;
        let want = &whole.pixels[at..at + 48 * texel];
        assert_eq!(&pixels[y * 48 * texel..(y + 1) * 48 * texel], want, "row {y}");
    }
}

/// A change made while the full picture is drawn cancels that draw, so its
/// tick doesn't wait for it; a release while it is wanted doesn't.
#[test]
fn a_change_cancels_the_full_draw_it_makes_stale() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "histogram");
    session.set_slider(Slider::Clarity, 40.0);
    let at = heard.wait_for(at, "preview");
    // No draw gets the copies until let go.
    let gpu = crate::lock(&session.inner.copies);
    session.commit();
    let full = || crate::lock(&session.inner.core).full.clone();
    let (_, cancel) = full().expect("a full draw");
    session.commit();
    assert!(!cancel.is_canceled(), "still wanted");
    session.set_slider(Slider::Clarity, 60.0);
    assert!(cancel.is_canceled() && full().is_none());
    drop(gpu);
    let at = heard.wait_for(at, "preview");
    session.commit();
    heard.wait_for(at, "settled 96x64");
    wait_until(|| full().is_none());
}

#[test]
fn the_eyedropper_sets_the_spot_gray_and_refuses_a_clipped_one() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine.clone(), &library);
    session.open(library.key.clone(), library.stack.clone());
    heard.wait_for(0, "status Ready");
    // The point is stored, whatever the reframe.
    let turned = deptheos_render::reframe::Turn::Quarter;
    let flip = deptheos_render::reframe::Flip::Horizontal;
    session.set_reframe(Reframe { turn: turned, flip, ..Reframe::NONE });
    session.commit();
    session.eyedrop((70.5, 20.5));
    let white = || session.status().unwrap().value.adjustments.white_balance;
    wait_until(|| !white().is_as_shot());
    let set = white();
    let WhiteBalance::Relative { temperature, .. } = set else { panic!("{set:?}") };
    // A warm spot is corrected cooler.
    assert!(temperature < 0.0, "{set:?}");
    wait_until(|| saved(&library).adjustments.white_balance == set);

    let clipped = made([65535, 30000, 30000]);
    let (session, heard) = start(engine, &clipped);
    session.open(clipped.key.clone(), clipped.stack.clone());
    let at = heard.wait_for(0, "status Ready");
    session.eyedrop((70.5, 20.5));
    heard.wait_for(at, "notice That spot is too bright");
    assert!(session.status().unwrap().value.adjustments.white_balance.is_as_shot());
}

/// On a painted render the eyedropper reads the patch with its paint: a
/// warm spot painted over a gray one is corrected cooler.
#[test]
fn the_eyedropper_reads_the_patch_with_its_paint() {
    use crate::paint::{Brush, Command, Dab, Output, PaintWorker, SourceKind, SourceLoader};
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let (undo, steps) = std::sync::mpsc::channel();
    let worker = PaintWorker::spawn(engine.clone(), library.history.clone(), move |o| {
        if let Output::State(Some(state)) = o {
            let _ = undo.send(state.doc.undo);
        }
    });
    let stack = library.stack.clone();
    worker.send(Command::Open { key: library.key.clone(), stack: stack.clone() });
    let warm: Vec<u16> = (0..W * H).flat_map(|_| [30000, 24000, 18000]).collect();
    let shown = engine.clone();
    let load: SourceLoader = Arc::new(move |with_pixels, saved| {
        let display = shown.present_pixels(Look::shown_saved(&stack, saved), &warm);
        Ok((with_pixels.then(|| warm.clone()), display.map_err(|e| e.to_string())?))
    });
    let path = library.stack.paths[0].clone();
    worker.send(Command::SetSource {
        kind: SourceKind::Frame { path },
        load,
        scrub: false,
        pick: 0,
    });
    let brush = Brush { radius: 12.0, hardness: 1.0, flow: 1.0, ..Brush::default() };
    worker.send(Command::BeginStroke { brush });
    let dab = |x| Dab { x, y: 20.5, pressure: 1.0 };
    worker.send(Command::Dabs(vec![dab(64.5), dab(70.5), dab(76.5)]));
    worker.send(Command::EndStroke);
    while steps.recv_timeout(WAIT).unwrap() != 1 {}
    worker.send(Command::Close);

    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "status Ready");
    session.eyedrop((70.5, 20.5));
    heard.wait_for(at, "settled");
    let set = session.status().unwrap().value.adjustments.white_balance;
    let WhiteBalance::Relative { temperature, .. } = set else { panic!("{set:?}") };
    assert!(temperature < 0.0, "{set:?}");
}

#[test]
fn a_damaged_file_opens_neutral_and_says_so() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let path = library
        .history
        .render_path(&library.key)
        .join(crate::library::adjustments::ADJUSTMENTS_FILE);
    std::fs::write(path, b"{ not json").unwrap();
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "notice This render's adjustments were damaged");
    heard.wait_for(at, "status Ready");
    assert_eq!(session.status().unwrap().value, RenderAdjustments::NONE);
}

/// A delete's close leaves the render and waits for its last write.
#[test]
fn closing_for_a_delete_leaves_and_waits_for_the_write() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    heard.wait_for(0, "status Ready");
    session.set_slider(Slider::Contrast, 40.0);
    let ids = std::slice::from_ref(&library.key);
    assert!(crate::lock(&session.inner.core).machine.closed(ids).is_none());
    let _closed = library.history.close_paint(ids).unwrap();
    assert_eq!(session.adjusting(), None);
    assert!(crate::lock(&session.inner.core).machine.closed(ids).is_some());
    assert_eq!(saved(&library).adjustments.contrast, 40.0);
    library.history.delete_renders(ids, _closed).all().unwrap();
}

/// A thumbnail rewrite refused (as in the background) is asked again by
/// `back`; a second `back` before it is written doesn't ask it again.
#[test]
fn back_twice_quickly_rewrites_the_render_once() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([30000, 24000, 18000]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "histogram");
    session.set_slider(Slider::Exposure, 0.6);
    session.commit();
    let at = heard.wait_for(at, "settled");
    session.leave();
    let at = heard.wait_for(at, "rewritten");
    assert!(crate::lock(&session.inner.core).rewrites.is_empty(), "written");

    crate::lock(&session.inner.core).rewrites.insert(library.key.clone(), Rewrite::Refused);
    let sent = library.history.rewrites.sent(&library.key);
    session.back();
    session.back();
    heard.wait_for(at, "rewritten");
    assert_eq!(library.history.rewrites.sent(&library.key), sent + 1, "asked once");
    assert!(crate::lock(&session.inner.core).rewrites.is_empty());
}

/// The same view told again tells nothing new.
#[test]
fn the_same_view_is_told_once() {
    let viewed = Viewed {
        shown: Shown { zoom: 0.5, visible: Region { x: 0, y: 0, width: 10, height: 10 } },
        angle: 2.0,
    };
    let moved = |zoom, x, angle| {
        viewed.same(Shown { zoom, visible: Region { x, ..viewed.shown.visible } }, angle)
    };
    assert!(moved(0.5005, 0, 2.0));
    assert!(!moved(0.502, 0, 2.0));
    assert!(!moved(0.5, 1, 2.0));
    assert!(!moved(0.5, 0, 2.5));
}

fn wait_until(done: impl Fn() -> bool) {
    let until = std::time::Instant::now() + WAIT;
    while !done() {
        assert!(std::time::Instant::now() < until, "not in time");
        std::thread::sleep(Duration::from_millis(5));
    }
}

/// An export reads the render's adjustments after its pending writes, and
/// a damaged file fails it.
#[test]
fn an_export_reads_the_written_value_and_fails_on_a_damaged_file() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    heard.wait_for(0, "status Ready");
    session.set_slider(Slider::Exposure, 0.7);
    session.commit();
    let read = library.history.adjustments_to_export(&library.key).unwrap();
    assert_eq!(read.adjustments.exposure, 0.7);

    session.leave();
    let _closed = library.history.close_paint(std::slice::from_ref(&library.key)).unwrap();
    let path = library
        .history
        .render_path(&library.key)
        .join(crate::library::adjustments::ADJUSTMENTS_FILE);
    std::fs::write(path, b"{ not json").unwrap();
    let failed = library.history.adjustments_to_export(&library.key).unwrap_err();
    assert!(matches!(failed, crate::Error::AdjustmentsUnread(Unread::Damaged)), "{failed:?}");
}

/// An upload that lands after its copies were freed (a critical shed while
/// it was being made) isn't held, and a free that lands after a newer
/// upload's copies are held leaves them.
#[test]
fn an_upload_freed_while_made_isnt_held() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "status Ready");
    let inner = &session.inner;
    let (Some(upload), Some(open)) = ({
        let core = crate::lock(&inner.core);
        (core.upload.clone(), core.opened.get(&library.key).cloned())
    }) else {
        panic!("no upload")
    };
    let copies = inner.make(&open).unwrap();
    session.away();
    wait_until(|| crate::lock(&inner.copies).is_none());
    inner.install(Held { upload, key: open.key, copies });
    assert!(crate::lock(&inner.copies).is_none());

    session.back();
    heard.wait_for(at, "status Ready");
    inner.release(None);
    assert!(crate::lock(&inner.copies).is_some(), "a stale free");
}

/// An open still being read when the app leaves, or when its render is
/// closed for a delete, never opens.
#[test]
fn an_open_left_or_closed_while_read_doesnt_open() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([24000; 3]);
    let (session, heard) = start(engine, &library);
    let ids = std::slice::from_ref(&library.key);
    for close in [false, true] {
        let (go, held) = std::sync::mpsc::channel::<()>();
        let _held = store().write(move || held.recv());
        session.open(library.key.clone(), library.stack.clone());
        match close {
            false => session.leave(),
            true => assert_eq!(session.inner.close(ids), 0),
        }
        go.send(()).unwrap();
        store().write(|| ()).wait();
        assert_eq!(session.adjusting(), None, "close {close}");
        assert!(crate::lock(&heard.log).is_empty(), "{:?}", crate::lock(&heard.log));
    }
}

/// The overlay's layer over the settled picture: found when it is turned
/// on at rest, made again as the view moves, turned as the picture is, and
/// taken off. The settled picture, its histogram, what is saved, the
/// thumbnail and an export are the same with it on.
#[test]
fn the_overlay_is_only_a_layer_over_the_settled_picture() {
    let Some(engine) = crate::test_support::engine() else { return };
    let turned = Reframe { turn: deptheos_render::reframe::Turn::Quarter, ..Reframe::NONE };
    let run = |overlay: bool| {
        let library = made([65535, 65535, 65535]);
        let (session, heard) = start(engine.clone(), &library);
        session.open(library.key.clone(), library.stack.clone());
        let at = heard.wait_for(0, "histogram");
        let visible = Region { x: 40, y: 8, width: 48, height: 32 };
        session.view(Shown { zoom: 2.0, visible }, 0.0);
        let mut at = at;
        if overlay {
            session.toggle_clipping();
            at = heard.wait_for(at, "marks 48x32");
            wait_until(|| crate::lock(&session.inner.core).kept.is_some());
            let visible = Region { x: 50, y: 4, width: 40, height: 30 };
            session.view(Shown { zoom: 2.0, visible }, 0.0);
            at = heard.wait_for(at, "marks 40x30");
        }
        session.set_reframe(turned);
        session.set_slider(Slider::Whites, 50.0);
        session.commit();
        let at = heard.wait_for(at, "settled 64x96");
        let marks = crate::lock(&heard.marks).take();
        assert_eq!(marks.is_some(), overlay);
        let clipping = crate::lock(&heard.histogram).as_ref().unwrap().clipping;
        assert!(clipping.highlights_clipped() && !clipping.shadows_clipped());
        if let Some(marks) = marks {
            // The spot is at (70, 20) stored: at (43, 70) once turned.
            assert_eq!((marks.width, marks.height), (marks.covers.width, marks.covers.height));
            let mark = |x: u32, y: u32| {
                let (x, y) = (x - marks.covers.x, y - marks.covers.y);
                let i = ((y * marks.width + x) * 4) as usize;
                [0, 1, 2, 3].map(|c| marks.pixels[i + c])
            };
            assert_eq!(mark(43, 70), crate::engine::present::display_pixel([255, 0, 0]));
            assert_eq!(mark(marks.covers.x, marks.covers.y), [0; 4], "clear");
            session.toggle_clipping();
            heard.wait_for(at, "marks off");
            assert!(crate::lock(&session.inner.core).kept.is_none());
            session.toggle_clipping();
        }
        wait_until(|| saved(&library).reframe == turned);
        let saved = saved(&library);
        let export = Look::saved(&library.stack, &saved).constants();
        let picture = crate::lock(&heard.settled).take().unwrap().pixels;
        let histogram = crate::lock(&heard.histogram).take().unwrap();
        session.leave();
        let at = heard.wait_for(at, "closed");
        heard.wait_for(at, "rewritten");
        let folder = library.history.render_path(&library.key);
        let mut files: Vec<(String, Vec<u8>)> = std::fs::read_dir(folder)
            .unwrap()
            .map(|f| f.unwrap().path())
            .filter(|f| f.extension().is_some_and(|e| e == "jpg" || e == "png" || e == "webp"))
            .map(|f| {
                let name = f.file_name().unwrap().to_string_lossy().into_owned();
                (name, std::fs::read(f).unwrap())
            })
            .collect();
        files.sort();
        assert!(!files.is_empty(), "a thumbnail");
        (picture, histogram, saved, export, files)
    };
    let (off, on) = (run(false), run(true));
    assert!(off.0 == on.0, "the settled picture");
    assert!(off.1 == on.1, "the histogram and its clipping");
    assert!(off.2 == on.2 && off.3 == on.3, "what is saved, and what an export draws with");
    assert!(off.4 == on.4, "the thumbnail");
}

/// A session on a clipped spot at 200%, a preview on screen showing only
/// its highlights; with it, the count heard.
fn only_previewed(engine: &Arc<Engine>, library: &Library) -> (AdjustSession, Arc<Heard>, usize) {
    let (session, heard) = start(engine.clone(), library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "histogram");
    let visible = Region { x: 40, y: 8, width: 48, height: 32 };
    session.view(Shown { zoom: 2.0, visible }, 0.0);
    session.set_slider(Slider::Whites, 20.0);
    let at = heard.wait_for(at, "preview");
    session.clip_only(Some(End::Highlights));
    let at = heard.wait_for(at, "preview");
    (session, heard, at)
}

/// A clip-only preview goes before the app hears Adjust isn't ready: away,
/// short of memory, its stored picture changed, left, or its next draw
/// failed.
#[test]
fn a_clip_only_preview_is_dropped_once_adjust_isnt_ready() {
    let Some(engine) = crate::test_support::engine() else { return };
    type End = fn(&AdjustSession);
    let fail: End = |session| {
        *crate::lock(&session.inner.copies) = None;
        session.set_slider(Slider::Whites, 40.0);
    };
    let ends: [(&str, End); 5] = [
        ("status Away", |session| session.away()),
        ("status Away", |session| session.shed(crate::engine::memory::Shed::Critical)),
        ("status Opening", |session| session.stored_changed()),
        ("closed", |session| session.leave()),
        ("status Failed", fail),
    ];
    for (i, (then, end)) in ends.into_iter().enumerate() {
        let library = made([65535; 3]);
        let (session, heard, at) = only_previewed(&engine, &library);
        end(&session);
        let dropped = heard.wait_for(at, "drop marked");
        let ended = heard.wait_for(at, then);
        assert!(dropped < ended, "case {i}: {:?}", crate::lock(&heard.log));
    }
}

/// The overlay's layer over the settled picture goes as the stored picture
/// changes, its marks let go of, so a moved view lays none of them.
#[test]
fn the_overlays_layer_is_dropped_as_the_stored_picture_changes() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([65535; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    let at = heard.wait_for(0, "histogram");
    session.toggle_clipping();
    let at = heard.wait_for(at, "marks 96x64");
    wait_until(|| crate::lock(&session.inner.core).kept.is_some());
    // The copies can't be made again until let go.
    let gpu = crate::lock(&session.inner.copies);
    session.stored_changed();
    let at = heard.wait_for(at, "drop marked");
    let visible = Region { x: 40, y: 8, width: 48, height: 32 };
    session.view(Shown { zoom: 2.0, visible }, 0.0);
    assert!(crate::lock(&session.inner.core).kept.is_none());
    drop(gpu);
    // Marked again with the picture drawn again.
    heard.wait_for(at, "settled 96x64");
    assert!(crate::lock(&heard.marks).is_some());
}

/// Straightened, then away in the middle of another turn: the marked
/// preview goes, and the full picture left on screen is of the angle
/// before. It says so, and a pointer placed by that angle is on the pixel
/// it shows. Back, the picture of the angle now comes, as it is saved.
#[test]
fn a_picture_of_the_angle_before_is_placed_by_its_own_angle() {
    use deptheos_render::reframe::{Flip, Turn};
    let Some(engine) = crate::test_support::engine() else { return };
    let turns = [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)];
    for (flip, turn) in turns {
        let library = made([65535; 3]);
        let (session, heard) = start(engine.clone(), &library);
        session.open(library.key.clone(), library.stack.clone());
        let at = heard.wait_for(0, "histogram");
        session.toggle_clipping();
        let at = heard.wait_for(at, "marks");
        wait_until(|| crate::lock(&session.inner.core).kept.is_some());
        let before = Reframe { angle: -8.0, crop: None, flip, turn };
        session.set_reframe(before);
        session.set_slider(Slider::Whites, 50.0);
        session.commit();
        let at = heard.wait_for(at, "settled");
        assert_eq!(*crate::lock(&heard.settled_angle), before.angle);
        let picture = size_of(&library.stack);
        let spot = Framing::of(picture, before, Pane::Crop).to_shown((70.5, 20.5));
        // The layer is the straightened picture's, at its angle.
        let marks = crate::lock(&heard.marks).take().unwrap();
        assert_eq!(marks.angle, before.angle);
        let (x, y) = (spot.0 as u32 - marks.covers.x, spot.1 as u32 - marks.covers.y);
        let i = ((y * marks.width + x) * 4) as usize;
        let red = crate::engine::present::display_pixel([255, 0, 0]);
        assert_eq!(marks.pixels[i..i + 4], red, "{flip:?} {turn:?}");
        wait_until(|| saved(&library).reframe == before);

        let after = Reframe { angle: 21.0, ..before };
        session.set_reframe(after);
        let at = heard.wait_for(at, "preview");
        session.away();
        let dropped = heard.wait_for(at, "drop marked");
        let away = heard.wait_for(at, "status Away");
        assert!(dropped < away, "{:?}", crate::lock(&heard.log));
        assert!(!crate::lock(&heard.log)[at..].iter().any(|l| l.starts_with("settled")));
        let value = session.status().unwrap().value.reframe;
        assert_eq!(value, after);
        let held = *crate::lock(&heard.settled_angle);
        assert_eq!(held, before.angle, "the picture left on screen");
        let shown = crate::lock(&heard.settled).take().unwrap();
        let i = ((spot.1 as u32 * shown.width + spot.0 as u32) * 4) as usize;
        let rgb = crate::engine::present::rgb_of_display([0, 1, 2, 3].map(|c| shown.pixels[i + c]));
        assert_eq!(rgb, [255; 3], "the spot is there");
        let framing = Framing::of(picture, value, Pane::Crop);
        assert_eq!(framing.stored_pixel_on(held, spot), Some((70, 20)), "{flip:?} {turn:?}");
        assert_ne!(framing.stored_pixel(spot), Some((70, 20)), "not by the angle now");

        session.back();
        heard.wait_for(away, "settled");
        assert_eq!(*crate::lock(&heard.settled_angle), after.angle);
        // The turn goes on until it is committed, as one step.
        assert_eq!(saved(&library).reframe, before);
        session.commit();
        wait_until(|| saved(&library).reframe == after);
        assert_eq!(session.status().map(|s| (s.undo, s.redo)), Some((2, 0)));
    }
}

/// Each step of one change of angle starts from the crop as the change
/// began, so going back restores it, and the change is one step. An angle
/// that isn't a number moves nothing.
#[test]
fn an_angle_moves_from_the_crop_as_its_change_began() {
    use deptheos_render::reframe::{Flip, Rect};
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([65535; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    heard.wait_for(0, "histogram");
    let Size { width, height } = size_of(&library.stack);
    let crop = Rect { x: 0, y: 0, width: width - 2, height: height - 2 };
    let began = Reframe { crop: Some(crop), flip: Flip::Horizontal, ..Reframe::NONE };
    session.set_reframe(began);
    session.commit();
    let now = || session.status().unwrap().value.reframe;
    session.straighten(30.0);
    let far = now();
    assert_eq!(far.shown_angle(), 30.0, "as the person sees it, under a flip");
    assert!(far.crop.is_some_and(|c| c.width < crop.width), "{far:?}");
    session.straighten(f64::NAN);
    assert_eq!(now(), far);
    session.straighten(2.0);
    let near = now();
    assert!(near.crop.unwrap().width > far.crop.unwrap().width);
    // The canvas is pinned by the crop the angle moved with.
    let pin = || session.status().unwrap().pin;
    assert_eq!(pin(), near);
    let kept = near.crop.unwrap();
    let moved = Some(Rect { width: kept.width - 4, ..kept });
    session.set_reframe(Reframe { crop: moved, ..near });
    assert_eq!(pin(), near, "not by a crop moved at that angle");
    session.straighten(0.0);
    assert_eq!(now(), began, "restored");
    session.straighten(2.0);
    assert_eq!(now(), near, "wherever it has been");
    session.commit();
    assert_eq!(session.status().map(|s| (s.undo, s.redo)), Some((2, 0)));
    session.straighten(0.0);
    assert_ne!(now(), began, "another change, from the smaller crop");
    session.undo();
    session.undo();
    assert_eq!(now(), began);
}

/// The angle set as a control and reset: the reset is one change.
#[test]
fn the_angle_resets_as_one_change() {
    use crate::adjust::Control;
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([65535; 3]);
    let (session, heard) = start(engine, &library);
    session.open(library.key.clone(), library.stack.clone());
    heard.wait_for(0, "histogram");
    let angle = || session.status().unwrap().value.reframe.shown_angle();
    session.set_control(Control::Angle, 3.0);
    session.commit();
    session.reset(Control::Angle);
    assert_eq!(angle(), 0.0);
    assert_eq!(session.status().map(|s| (s.undo, s.redo)), Some((2, 0)));
    session.undo();
    assert_eq!(angle(), 3.0);
}

/// Committed at once on a clip-only preview, the view on screen fails: the
/// preview goes without waiting for the full picture, which still comes.
#[test]
fn a_view_on_screen_that_fails_drops_the_clip_only_preview() {
    let Some(engine) = crate::test_support::engine() else { return };
    let library = made([65535; 3]);
    let (session, heard, at) = only_previewed(&engine, &library);
    let mut gpu = crate::lock(&session.inner.copies);
    session.commit();
    wait_until(|| saved(&library).adjustments.whites == 20.0);
    // Put back as the drop is heard, on the thread that then draws the
    // full picture.
    let held = gpu.take();
    assert!(held.is_some());
    let inner = session.inner.clone();
    *crate::lock(&heard.on_drop) = Some(Box::new(move || *crate::lock(&inner.copies) = held));

    drop(gpu);
    let dropped = heard.wait_for(at, "drop marked");
    heard.wait_for(dropped, "settled 96x64");
    let log = crate::lock(&heard.log);
    assert!(!log[at..].iter().any(|l| l.starts_with("on screen")), "{log:?}");
    assert!(!log[at..].iter().any(|l| l.starts_with("status Failed")), "{log:?}");
}

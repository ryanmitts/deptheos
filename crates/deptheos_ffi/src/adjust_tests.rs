//! Adjust through the bindings, as the iOS app makes the calls: a render
//! opened, dragged, committed and undone, pasted onto, its eyedropper,
//! its export and thumbnail under its adjustments, its delete, and the
//! panes' pointer mapping.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use deptheos_app::adjust::crop::Handle;
use deptheos_app::{CompletedStack, SessionOptions, StackColor};

use super::*;
use crate::tests::now;
use crate::{Engine, RenderInfo, StackResult, ViewControl, ViewEvent};

const W: u32 = 96;
const H: u32 = 64;
const WAIT: Duration = Duration::from_secs(30);

/// What the app heard, as text.
#[derive(Default)]
struct Heard {
    log: Mutex<Vec<String>>,
    changed: Condvar,
}

impl Heard {
    fn push(&self, line: String) {
        crate::lock(&self.log).push(line);
        self.changed.notify_all();
    }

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

impl AdjustObserver for Heard {
    fn state_changed(&self) {
        self.push("state".into());
    }
    fn previewed(&self, preview: Arc<AdjustPreview>, histogram: AdjustHistogram) {
        assert_eq!(preview.byte_count(), u64::from(preview.width() * preview.height() * 4));
        assert_ne!(preview.pixels_address(), 0);
        assert_eq!(preview.space(), ScreenSpace::Srgb);
        self.push(format!("preview {}x{} {}", preview.width(), preview.height(), histogram.pixels));
    }
    fn on_screen(&self, preview: Arc<AdjustPreview>, _: AdjustHistogram) {
        self.push(format!("on screen {}x{}", preview.width(), preview.height()));
    }
    fn settled(
        &self,
        _: String,
        image: DisplayImage,
        _: Arc<Picture>,
        h: AdjustHistogram,
        marks: Option<Arc<AdjustPreview>>,
    ) {
        let (w, h, full) = (image.width, image.height, h.counted_full);
        self.push(format!("settled {w}x{h} full {full} marks {}", marks.is_some()));
    }
    fn marked(&self, marks: Option<Arc<AdjustPreview>>) {
        self.push(match marks {
            Some(m) => format!("marks {}x{}", m.width(), m.height()),
            None => "marks off".into(),
        });
    }
    fn drop_marked(&self) {
        self.push("drop marked".into());
    }
    fn counted(&self, _: String, h: AdjustHistogram) {
        self.push(format!("counted {}", h.pixels));
    }
    fn closed(&self, _: String, redraw: bool) {
        self.push(format!("closed {redraw}"));
    }
    fn rewritten(&self, _: String) {
        self.push("rewritten".into());
    }
    fn notice(&self, message: String) {
        self.push(format!("notice {message}"));
    }
}

fn engine(dir: &Path) -> Option<Arc<Engine>> {
    let history = dir.join("history");
    let engine = now(Engine::start(
        Arc::new(crate::paint::tests::ImageCrate),
        PathBuf::from(&history),
        None,
        "en".into(),
    ));
    if let Err(e) = &engine {
        deptheos_app::GpuContext::skip_test(&format!("no GPU engine ({e})"));
    }
    engine.ok()
}

/// A render of a gray with a warm spot, saved as iOS saves one.
fn saved(engine: &Arc<Engine>, dir: &Path, stack_id: &str) -> (Arc<StackResult>, RenderInfo) {
    saved_with(engine, dir, stack_id, [30000, 24000, 18000])
}

/// [`saved`] with a spot of that color.
fn saved_with(
    engine: &Arc<Engine>,
    dir: &Path,
    stack_id: &str,
    spot: [u16; 3],
) -> (Arc<StackResult>, RenderInfo) {
    let frames: Vec<PathBuf> = ["a.png", "b.png"].map(|n| dir.join(n)).to_vec();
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
    let stack = CompletedStack {
        color: StackColor::Srgb { sixteen_bit: true, profile: None },
        options: SessionOptions::default(),
        ..CompletedStack::srgb(W, H, pixels, frames.clone())
    };
    let presented =
        engine.engine.present_stack(stack, &deptheos_app::Adjustments::NEUTRAL).unwrap();
    let result = StackResult::new(engine.engine.clone(), presented);
    let made = crate::RenderMade::Stacked { base: None };
    let render =
        now(engine.clone().save_render(frames, result.clone(), stack_id.to_string(), made))
            .unwrap();
    (result, render)
}

fn mean_of(path: &Path) -> f64 {
    let image = image::open(path).unwrap().into_rgb8();
    image.pixels().map(|p| f64::from(p[1])).sum::<f64>() / f64::from(W * H)
}

#[test]
fn a_render_adjusted_through_the_bindings() {
    let dir = tempfile::tempdir().unwrap();
    let Some(engine) = engine(dir.path()) else { return };
    let (result, render) = saved(&engine, dir.path(), &crate::new_stack_id());
    let heard = Arc::new(Heard::default());
    let session = engine.adjust_session(heard.clone(), 64);
    session.open(result.clone(), render.id.clone()).unwrap();
    let at = heard.wait_for(0, "state");
    heard.wait_for(at, "state");
    while session.status().is_none_or(|s| s.phase != AdjustPhase::Ready) {
        std::thread::sleep(Duration::from_millis(5));
    }

    // The panel is the engine's, worded: a standard stack's relative white.
    let panel = session.panel().unwrap();
    assert!(!panel.camera_raw);
    let tone = panel.groups.iter().find(|g| g.group == Group::Tone).unwrap();
    let exposure = tone.sliders.iter().find(|s| s.control == Slider::Exposure.into()).unwrap();
    assert_eq!((exposure.label.as_str(), exposure.min, exposure.max), ("Exposure", -5.0, 5.0));

    // A drag previews, its commit settles with the clipping counted whole.
    for v in [0.3, 0.6, 1.0] {
        session.set(Slider::Exposure.into(), v);
    }
    let at = heard.wait_for(at, "preview");
    session.commit();
    let at = heard.wait_for(at, "settled 64x");
    let value = session.status().unwrap().value;
    assert_eq!(
        (value.get(Slider::Exposure.into()), value.text(Slider::Exposure.into())),
        (1.0, "+1.00 EV".into())
    );
    let typed = value.parse(Slider::Exposure.into(), "0.333".into()).unwrap();
    assert!((typed - 0.33).abs() < 1e-9, "{typed}");
    assert_eq!(value.parse(Slider::Exposure.into(), "\u{2212}0,5".into()), Some(-0.5));
    assert_eq!(value.parse(Slider::Exposure.into(), "9".into()), Some(5.0), "within the range");
    for text in ["", "EV", "1,234.5"] {
        assert_eq!(value.parse(Slider::Exposure.into(), text.into()), None, "{text:?}");
    }
    assert!(
        !value.is_default(Slider::Exposure.into()) && value.is_default(Slider::Contrast.into())
    );
    // The angle, as the crop tool writes and reads it.
    let angle = AdjustControl::Angle;
    assert_eq!((panel.angle.control, panel.angle.default_value), (angle, 0.0));
    assert_eq!((value.get(angle), value.text(angle)), (0.0, "0.00°".into()));
    assert!(value.is_default(angle) && !value.is_inert(angle));
    assert_eq!(value.parse(angle, "1,25°".into()), Some(1.25));

    // Undo, then redo, each a whole value.
    session.undo();
    let at = heard.wait_for(at, "settled");
    assert_eq!(session.status().unwrap().value.get(Slider::Exposure.into()), 0.0);
    session.redo();
    let at = heard.wait_for(at, "settled");

    // The eyedropper sets the warm spot neutral: cooler.
    session.eyedrop(70.5, 20.5);
    let at = heard.wait_for(at, "settled");
    assert!(session.status().unwrap().value.get(Slider::Temperature.into()) < 0.0);

    // A crop, committed.
    let crop = Rect { x: 8, y: 4, width: 64, height: 40 };
    session.set_reframe(Reframe { crop: Some(crop), turn: Turn::Quarter, ..Reframe::NONE });
    session.commit();
    let at = heard.wait_for(at, "settled");

    // The eyedropper takes a stored point under the crop and turn.
    session.reset(Slider::Temperature.into());
    let at = heard.wait_for(at, "settled");
    assert_eq!(session.status().unwrap().value.get(Slider::Temperature.into()), 0.0);
    session.eyedrop(70.5, 20.5);
    let at = heard.wait_for(at, "settled");
    assert!(session.status().unwrap().value.get(Slider::Temperature.into()) < 0.0);

    session.leave();
    let at = heard.wait_for(at, "closed");
    heard.wait_for(at, "rewritten");

    // Copied, it reads back what was written; its export is drawn under it.
    let copied = now(engine.clone().render_adjustments(render.id.clone())).unwrap();
    assert_eq!(copied.get(Slider::Exposure.into()), 1.0);
    assert_eq!(copied.reframe().crop, Some(crop));
    let loaded = now(engine.clone().load_render(crate::tests::req(), render.id.clone())).unwrap();
    let export = |result: Arc<StackResult>, name: &str| {
        let preferences = crate::default_preferences().export;
        let out = dir.path().to_path_buf();
        let tiff = deptheos_app::library::export::ExportFormat::Tiff;
        now(result.export(crate::tests::req(), out, name.into(), tiff, preferences)).unwrap()
    };
    let adjusted = export(loaded, "adjusted");
    // Cropped and turned a quarter.
    let size = image::image_dimensions(&adjusted).unwrap();
    assert_eq!(size, (40, 64));
    // The size an export writes, once its adjustments are read: for the
    // result opened before the crop, and for one loaded without them.
    let pixels =
        now(engine.clone().load_render_pixels(crate::tests::req(), render.id.clone())).unwrap();
    for result in [result.clone(), pixels] {
        assert!(now(result.clone().export_adjusted(crate::tests::req())).unwrap());
        let written = result.output_size();
        assert_eq!((written.width, written.height), (40, 64));
    }

    // Pasted onto another render: the sliders, not its crop.
    let (other_result, other) = saved(&engine, dir.path(), &crate::new_stack_id());
    let plain = export(other_result.clone(), "plain");
    now(engine.clone().paste_adjustments(other.id.clone(), copied)).unwrap();
    let pasted = now(engine.clone().render_adjustments(other.id.clone())).unwrap();
    assert_eq!((pasted.get(Slider::Exposure.into()), pasted.reframe().crop), (1.0, None));
    let brighter = export(other_result, "pasted");
    let (b, p) = (mean_of(&brighter), mean_of(&plain));
    assert!(b > p + 10.0, "{b} {p}");
    assert!(now(engine.clone().rewrite_thumbnail(other.id.clone())).unwrap());

    // A delete while Adjust is open leaves it, its write in first.
    session.open(result, render.id.clone()).unwrap();
    while session.adjusting().is_none() {
        std::thread::sleep(Duration::from_millis(5));
    }
    session.set(Slider::Contrast.into(), 30.0);
    now(engine.clone().delete_renders(vec![render.id.clone()], None)).unwrap();
    assert_eq!(session.adjusting(), None);
}

/// A typed value, set then committed as the phones do, is one undo step;
/// the value there already is none.
#[test]
fn a_typed_value_is_one_undo_step() {
    let dir = tempfile::tempdir().unwrap();
    let Some(engine) = engine(dir.path()) else { return };
    let (result, render) = saved(&engine, dir.path(), &crate::new_stack_id());
    let heard = Arc::new(Heard::default());
    let session = engine.adjust_session(heard, 64);
    session.open(result, render.id.clone()).unwrap();
    while session.status().is_none_or(|s| s.phase != AdjustPhase::Ready) {
        std::thread::sleep(Duration::from_millis(5));
    }
    for _ in 0..2 {
        let value = session.status().unwrap().value;
        let typed = value.parse(Slider::Exposure.into(), "0,5".into()).unwrap();
        session.set(Slider::Exposure.into(), typed);
        session.commit();
        let status = session.status().unwrap();
        assert_eq!((status.value.get(Slider::Exposure.into()), status.undo), (0.5, 1));
    }
    session.undo();
    let status = session.status().unwrap();
    assert_eq!((status.value.get(Slider::Exposure.into()), status.undo), (0.0, 0));
    session.leave();
}

/// The clipping overlay is on in the status and over the settled picture,
/// and changes nothing written: the value, the undo steps or the export.
#[test]
fn the_clipping_overlay_is_in_no_export() {
    let dir = tempfile::tempdir().unwrap();
    let Some(engine) = engine(dir.path()) else { return };
    let mut exports = Vec::new();
    for overlay in [false, true] {
        let id = crate::new_stack_id();
        let (result, render) = saved_with(&engine, dir.path(), &id, [65535; 3]);
        let heard = Arc::new(Heard::default());
        let session = engine.adjust_session(heard.clone(), 64);
        session.open(result, render.id.clone()).unwrap();
        while session.status().is_none_or(|s| s.phase != AdjustPhase::Ready) {
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(!session.status().unwrap().clipping_shown, "off at launch");
        if overlay {
            session.toggle_clipping();
            heard.wait_for(0, "marks ");
            assert!(session.status().unwrap().clipping_shown);
            assert_eq!(session.status().unwrap().undo, 0);
        }
        let at = crate::lock(&heard.log).len();
        session.set(Slider::Whites.into(), 100.0);
        session.commit();
        let want = format!("settled 64x43 full true marks {overlay}");
        let at = heard.wait_for(at, &want);
        assert_eq!(session.status().unwrap().undo, 1);
        session.leave();
        heard.wait_for(at, "closed");
        let loaded =
            now(engine.clone().load_render(crate::tests::req(), render.id.clone())).unwrap();
        let preferences = crate::default_preferences().export;
        let tiff = deptheos_app::library::export::ExportFormat::Tiff;
        let name = format!("overlay-{overlay}");
        let out = dir.path().to_path_buf();
        let path = now(loaded.export(crate::tests::req(), out, name, tiff, preferences)).unwrap();
        exports.push(image::open(path).unwrap().into_rgb16().into_raw());
    }
    assert!(exports[0].contains(&u16::MAX), "a spot clips");
    assert!(exports[0] == exports[1], "the same pixels with the overlay on");
}

/// The view's Adjust states and each pane's pointer mapping.
#[test]
fn adjust_views_and_panes_through_the_bindings() {
    let view = ViewControl::new();
    view.on(ViewEvent::Shown {
        result: Some(deptheos_app::view::Facts { map: false, lights: false }),
        keep: false,
        supplied: false,
    });
    let answer = view.on(ViewEvent::Adjust { on: true });
    let adjust = answer.adjust.unwrap();
    assert_eq!((adjust.tool, adjust.preview, adjust.before), (Tool::Sliders, false, false));
    assert_eq!(answer.pane, Pane::Result);
    assert!(view.on(ViewEvent::Previewed).adjust.unwrap().preview);
    assert_eq!(view.on(ViewEvent::HoldBefore { held: true }).pane, Pane::Stored);
    view.on(ViewEvent::HoldBefore { held: false });
    let crop = Tool::Crop { aspect: crate::crop::CropAspect::Free, opened: Reframe::NONE };
    assert_eq!(view.on(ViewEvent::Tool { tool: crop }).pane, Pane::Crop);
    let square = crate::crop::CropAspect::Ratio { width: 1, height: 1 };
    let shaped = view.on(ViewEvent::Aspect { aspect: square }).adjust.unwrap().tool;
    assert_eq!(shaped, Tool::Crop { aspect: square, opened: Reframe::NONE });
    assert!(view.on(ViewEvent::Adjust { on: false }).adjust.is_none());

    let reframe = Reframe {
        angle: 0.0,
        crop: Some(Rect { x: 10, y: 5, width: 20, height: 12 }),
        flip: Flip::Horizontal,
        turn: Turn::Quarter,
    };
    let result = PaneFraming::new(40, 30, reframe, Pane::Result);
    let uncropped = PaneFraming::new(40, 30, reframe, Pane::Uncropped);
    assert_eq!(result.size(), PicturePixel { x: 12, y: 20 });
    assert_eq!(uncropped.size(), PicturePixel { x: 30, y: 40 });
    let tool = PaneFraming::new(40, 30, reframe, Pane::Crop);
    assert_eq!((tool.held(), result.held()), (uncropped.size(), uncropped.size()));
    assert!(tool.window().is_some() && tool.window() == result.window());
    let zero = PicturePoint { x: 0.0, y: 0.0 };
    let seen = tool.visible_on(0.0, zero, PicturePoint { x: 30.0, y: 10.0 });
    assert_eq!(seen.map(|r| (r.x, r.y, r.width, r.height)), Some((30, 0, 10, 30)));
    let p = PicturePoint { x: 3.5, y: 7.5 };
    // Switching to the uncropped view keeps the stored point under the
    // pointer.
    let at = PicturePlacement { zoom: 2.0, origin: PicturePoint { x: 100.0, y: 50.0 } };
    let screen = PicturePoint { x: 107.0, y: 65.0 };
    let kept = result.keeping(at, uncropped.clone(), screen);
    let shown = PicturePoint {
        x: (screen.x - kept.origin.x) / kept.zoom,
        y: (screen.y - kept.origin.y) / kept.zoom,
    };
    // On the result, `p` is in its window of the whole canvas.
    let w = result.window().unwrap();
    let on_canvas = PicturePoint { x: p.x + f64::from(w.x), y: p.y + f64::from(w.y) };
    let (a, b) = (result.stored_pixel_on(0.0, on_canvas), uncropped.stored_pixel_on(0.0, shown));
    assert!(a.is_some() && a == b, "{a:?} {b:?}");
}

#[test]
fn a_shed_frees_the_preview_or_every_copy_and_back_makes_them_again() {
    let dir = tempfile::tempdir().unwrap();
    let Some(engine) = engine(dir.path()) else { return };
    let (result, render) = saved(&engine, dir.path(), &crate::new_stack_id());
    let heard = Arc::new(Heard::default());
    let session = engine.adjust_session(heard.clone(), 64);
    let ready = |phase: AdjustPhase| {
        while session.status().is_none_or(|s| s.phase != phase) {
            std::thread::sleep(Duration::from_millis(5));
        }
    };
    session.open(result, render.id).unwrap();
    ready(AdjustPhase::Ready);

    // A moderate shed keeps Adjust drawing; a hot device too.
    session.shed(deptheos_app::engine::memory::Shed::Moderate);
    session.set_hot(true);
    let at = heard.log.lock().unwrap().len();
    session.set(Slider::Exposure.into(), 0.5);
    let at = heard.wait_for(at, "preview");
    session.commit();
    let at = heard.wait_for(at, "settled");

    // A critical one goes away, the value kept; back draws it again.
    session.shed(deptheos_app::engine::memory::Shed::Critical);
    ready(AdjustPhase::Away);
    session.set(Slider::Exposure.into(), 0.8);
    session.commit();
    session.back();
    ready(AdjustPhase::Ready);
    heard.wait_for(at, "settled");
    assert_eq!(session.status().unwrap().value.get(Slider::Exposure.into()), 0.8);
    session.leave();
}

#[test]
fn a_display_made_again_after_the_background_keeps_the_adjustments() {
    let dir = tempfile::tempdir().unwrap();
    let Some(engine) = engine(dir.path()) else { return };
    let (result, render) = saved(&engine, dir.path(), &crate::new_stack_id());
    let heard = Arc::new(Heard::default());
    let session = engine.adjust_session(heard.clone(), 64);
    session.open(result.clone(), render.id.clone()).unwrap();
    while session.status().is_none_or(|s| s.phase != AdjustPhase::Ready) {
        std::thread::sleep(Duration::from_millis(5));
    }
    let plain = result.picture_of(&crate::PictureOf::Display).unwrap().unwrap();
    session.set(Slider::Exposure.into(), 1.0);
    session.set_reframe(Reframe { turn: Turn::Quarter, ..Reframe::NONE });
    session.commit();
    session.leave();
    heard.wait_for(0, "closed");

    // Let go of in the background, then asked for again.
    result.release_displays();
    let made = result.picture_of(&crate::PictureOf::Display).unwrap().unwrap();
    let size = made.size();
    assert_eq!((size.width, size.height), (H, W), "turned a quarter");
    let mean = |p: &Picture| {
        let base = p.base(128).unwrap();
        base.pixels.iter().skip(1).step_by(4).map(|&g| f64::from(g)).sum::<f64>()
            / f64::from(base.width * base.height)
    };
    assert!(mean(&made) > mean(&plain) + 20.0, "{} {}", mean(&made), mean(&plain));
}

#[test]
fn the_crop_tools_turns_flips_and_drags_are_the_engines() {
    use crate::crop::{
        CropAspect, CropFrame, crop_aspect_opening, crop_aspect_swaps, crop_aspect_turned,
        reframe_flipped, reframe_turned,
    };
    let none = Reframe::NONE;
    assert_eq!(reframe_turned(none, true).turn, Turn::Quarter);
    assert_eq!(reframe_turned(none, false).turn, Turn::ThreeQuarters);
    assert_eq!(reframe_flipped(none, false).flip, Flip::Horizontal);
    assert_eq!(
        crop_aspect_turned(CropAspect::Ratio { width: 4, height: 5 }),
        CropAspect::Ratio { width: 5, height: 4 }
    );
    assert!(crop_aspect_swaps(CropAspect::Ratio { width: 4, height: 5 }));
    assert!(!crop_aspect_swaps(CropAspect::Ratio { width: 1, height: 1 }));
    assert!(!crop_aspect_swaps(CropAspect::Free));
    assert_eq!(crop_aspect_opening(none), CropAspect::Original);
    let cropped = Reframe { crop: Some(Rect { x: 0, y: 0, width: 10, height: 10 }), ..none };
    assert_eq!(crop_aspect_opening(cropped), CropAspect::Free);
    let frame = CropFrame::new(400, 300, reframe_turned(none, true));
    let whole = frame.area();
    assert_eq!((whole.right, whole.bottom), (300.0, 400.0), "turned: shown 300 wide");
    assert_eq!(frame.handle_at(whole, 0.0, 0.0, 10.0), Some(Handle::TopLeft));
    let dragged = frame.drag(whole, Handle::TopLeft, 50.0, 50.0, CropAspect::Free);
    assert_eq!((dragged.left, dragged.top), (50.0, 50.0));
    assert!(frame.reframed(dragged).crop.is_some());
}

#[test]
fn the_crop_tools_typed_ratios_and_guides_are_the_engines() {
    use crate::crop::{
        CropAspect, crop_aspect_parse, crop_aspect_sides, crop_aspect_swaps, crop_aspect_turned,
        crop_guide_from_key, crop_guide_key, crop_guide_lines, crop_guides,
    };
    let wide = crop_aspect_parse("2.39:1".into()).unwrap();
    assert_eq!(wide, CropAspect::Custom { width: 2390, height: 1000 });
    assert!(crop_aspect_swaps(wide));
    let sides = crop_aspect_sides(crop_aspect_turned(wide)).unwrap();
    assert_eq!((sides.width.as_str(), sides.height.as_str()), ("1", "2.39"));
    assert_eq!(crop_aspect_parse("0:1".into()), None);
    assert_eq!(crop_aspect_sides(CropAspect::Free), None);
    let area = Area { left: 0.0, top: 0.0, right: 30.0, bottom: 60.0 };
    for guide in crop_guides() {
        assert_eq!(crop_guide_from_key(crop_guide_key(guide)), Some(guide));
        assert!(!crop_guide_lines(guide, area).is_empty());
    }
}

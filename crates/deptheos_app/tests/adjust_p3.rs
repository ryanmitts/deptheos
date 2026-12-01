//! On a Display P3 screen a settled picture shows before its clipping is
//! counted (ADR-138); its own binary, since the screen's space is
//! process-wide.

use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use deptheos_app::CompletedStack;
use deptheos_app::adjust::preview::{Region, Shown};
use deptheos_app::adjust::{AdjustSession, Counted, Histogram, Observer, Slider, Update};
use deptheos_app::engine::present::{ScreenSpace, set_screen};
use deptheos_app::library::history::{History, Made, StackId};
use image::RgbImage;

const W: u32 = 1200;
const H: u32 = 800;

enum Said {
    Histogram,
    Preview,
    Settled(Vec<u8>),
    Counted(Box<Histogram>),
}

#[derive(Default)]
struct Heard {
    said: Mutex<Vec<Said>>,
    changed: Condvar,
}

impl Observer for Heard {
    fn update(&self, update: Update) {
        let mut said = self.said.lock().unwrap();
        match update {
            Update::Preview { .. } => said.push(Said::Preview),
            Update::Settled { picture, histogram, .. } => {
                said.push(Said::Settled(picture.levels[0].assemble().pixels.to_vec()));
                said.push(Said::Counted(Box::new(histogram)));
            }
            Update::Histogram { histogram, .. } => {
                let opened = !said.iter().any(|s| matches!(s, Said::Settled(_)));
                said.push(if opened {
                    Said::Histogram
                } else {
                    Said::Counted(Box::new(histogram))
                });
            }
            _ => return,
        }
        self.changed.notify_all();
    }
}

impl Heard {
    fn wait_for(&self, done: impl Fn(&Said) -> bool) {
        let waiting = |said: &mut Vec<Said>| !said.iter().any(&done);
        let wait = Duration::from_secs(60);
        let said = self.said.lock().unwrap();
        let (_said, timeout) = self.changed.wait_timeout_while(said, wait, waiting).unwrap();
        assert!(!timeout.timed_out());
    }
}

fn scene() -> Vec<u16> {
    let mut pixels = Vec::new();
    for y in 0..H {
        for x in 0..W {
            let ramp = |n: u32, of: u32| (n * 65535 / of) as u16;
            // A few pixels clip too small to show in the small draw.
            let bright = x % 97 == 0 && y % 89 == 0;
            let color = [ramp(x, W), ramp(y, H), ramp(W - x, W)];
            pixels.extend(if bright { [65535; 3] } else { color });
        }
    }
    pixels
}

/// The settled picture and the histograms that came with and after it,
/// with the overlay on or not.
fn settled(overlay: bool) -> Option<(Vec<u8>, Vec<Histogram>)> {
    let engine = deptheos_app::test_support::engine()?;
    let dir = tempfile::tempdir().unwrap();
    let history = Arc::new(History::open(dir.path()).unwrap());
    let frames = ["a.png", "b.png"].map(|n| dir.path().join(n)).to_vec();
    for frame in &frames {
        std::fs::write(frame, b"frame").unwrap();
    }
    let stack = CompletedStack::srgb(W, H, scene(), frames.clone());
    let made = Made::Stacked { base: None };
    let render =
        history.save_render(&frames, &stack, &RgbImage::new(3, 2), &StackId::new(), &made).unwrap();
    let heard = Arc::new(Heard::default());
    let session = AdjustSession::new(engine, history, heard.clone());
    session.open(render.id, Arc::new(stack));
    heard.wait_for(|s| matches!(s, Said::Histogram));
    session.view(Shown { zoom: 0.5, visible: Region::whole(W, H) }, 0.0);
    if overlay {
        session.toggle_clipping();
    }
    session.set_slider(Slider::Exposure, 0.5);
    session.set_slider(Slider::Texture, 40.0);
    heard.wait_for(|s| matches!(s, Said::Preview));
    session.commit();
    heard.wait_for(|s| matches!(s, Said::Counted(h) if h.clipping.counted == Counted::Full));
    let said = std::mem::take(&mut *heard.said.lock().unwrap());
    let mut picture = None;
    let mut histograms = Vec::new();
    for s in said {
        match s {
            Said::Settled(pixels) => assert!(picture.replace(pixels).is_none(), "settled once"),
            Said::Counted(histogram) => histograms.push(*histogram),
            Said::Histogram | Said::Preview => {}
        }
    }
    Some((picture.unwrap(), histograms))
}

/// With the overlay on the picture waits for its marks, found in the draw
/// the clipping is counted over: the same picture and counts, at once.
#[test]
fn a_picture_shows_before_its_clipping_is_counted_the_same() {
    set_screen(ScreenSpace::DisplayP3);
    let Some((picture, histograms)) = settled(false) else { return };
    let (whole, at_once) = settled(true).unwrap();
    let counted = |h: &[Histogram]| h.iter().map(|h| h.clipping.counted).collect::<Vec<_>>();
    assert_eq!(counted(&histograms), [Counted::Small, Counted::Full]);
    assert_eq!(counted(&at_once), [Counted::Full]);
    assert!(picture == whole, "the pictures differ");
    assert_eq!(histograms[1], at_once[0]);
    // Both are the same value's: only the clipping is counted again.
    let first = histograms[0].clone().with_clipping(histograms[1].clipping);
    assert_eq!(first, histograms[1]);
    assert!(histograms[1].clipping.highlights_clipped());
    // The small draw misses pixels that clip: the count delivered last is
    // the one over every pixel.
    let ends = |h: &Histogram| (h.clipping.shadows, h.clipping.highlights);
    assert_ne!(ends(&histograms[0]), ends(&histograms[1]));
}

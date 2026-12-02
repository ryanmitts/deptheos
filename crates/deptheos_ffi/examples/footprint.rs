//! The process's memory through what a person does after opening the app,
//! each step through the bridge as the phones call it: stack a folder's
//! frames, show the result, save it, adjust it, retouch it. Each step
//! prints the footprint before it, at its peak (sampled every
//! millisecond) and after, what the system says the app has left, and on
//! Apple platforms the heap in use: the footprint above it is memory
//! already freed that the allocator hasn't returned yet.
//!
//! `cargo run --release -p deptheos_ffi --features examples --example footprint -- FOLDER`
//!
//! `FOOTPRINT_AGAIN` stacks the frames once more at the end, `FOOTPRINT_SETTLE`
//! waits and sheds after the stack, and `FOOTPRINT_VM` takes each allocation
//! of a megabyte or more from the kernel (`mapped` is what it holds). iOS ends
//! a launch that takes over 20 s.
//! `FOOTPRINT_FRAMES` takes that many frames (3), `FOOTPRINT_STEPS` the
//! steps after the stack, comma-separated (`adjust,retouch`), and
//! `FOOTPRINT_SIDE` the display's long side (2752). The `image` crate
//! stands in for the app's decoder; camera RAW goes through LibRaw.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use deptheos_app::adjust::Slider;
use deptheos_app::engine::memory;
use deptheos_app::paint::{Brush, SourceKind};
use deptheos_app::{AlignMode, FrameOrder, RawBackend};
use deptheos_ffi::*;
use futures::executor::block_on;

/// With `FOOTPRINT_VM` set, an allocation of a megabyte or more comes
/// straight from the kernel and goes back to it when freed.
#[cfg(target_vendor = "apple")]
mod vm {
    use std::alloc::{GlobalAlloc, Layout, System};
    use std::sync::atomic::{AtomicU8, Ordering};

    unsafe extern "C" {
        fn mmap(addr: *mut u8, len: usize, prot: i32, flags: i32, fd: i32, off: i64) -> *mut u8;
        fn munmap(addr: *mut u8, len: usize) -> i32;
        fn getenv(name: *const u8) -> *const u8;
    }

    const LARGE: usize = 1 << 20;
    static ON: AtomicU8 = AtomicU8::new(0);
    /// The bytes of large blocks now mapped.
    pub static LIVE: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

    fn on() -> bool {
        match ON.load(Ordering::Relaxed) {
            0 => {
                // SAFETY: a NUL-terminated name; the result is only compared with null.
                let set = !unsafe { getenv(c"FOOTPRINT_VM".as_ptr().cast()) }.is_null();
                ON.store(if set { 1 } else { 2 }, Ordering::Relaxed);
                set
            }
            state => state == 1,
        }
    }

    pub struct Large;

    // SAFETY: a large block is a private anonymous mapping of its own,
    // page-aligned and zeroed, unmapped whole; the rest is the system's.
    unsafe impl GlobalAlloc for Large {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            if layout.size() >= LARGE && layout.align() <= 4096 && on() {
                let p = unsafe { mmap(std::ptr::null_mut(), layout.size(), 3, 0x1002, -1, 0) };
                if p as isize == -1 {
                    std::ptr::null_mut()
                } else {
                    LIVE.fetch_add(layout.size(), Ordering::Relaxed);
                    p
                }
            } else {
                unsafe { System.alloc(layout) }
            }
        }

        unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
            if layout.size() >= LARGE && layout.align() <= 4096 && on() {
                unsafe { self.alloc(layout) }
            } else {
                unsafe { System.alloc_zeroed(layout) }
            }
        }

        unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
            if layout.size() >= LARGE && layout.align() <= 4096 && on() {
                LIVE.fetch_sub(layout.size(), Ordering::Relaxed);
                unsafe { munmap(ptr, layout.size()) };
            } else {
                unsafe { System.dealloc(ptr, layout) }
            }
        }
    }
}

#[cfg(target_vendor = "apple")]
#[global_allocator]
static LARGE: vm::Large = vm::Large;

struct ImageCrateDecoder;

impl FrameDecoder for ImageCrateDecoder {
    fn open_frame(&self, path: PathBuf) -> Result<Arc<dyn OpenedFrame>, EngineError> {
        let image = image::open(&path)
            .map_err(|e| EngineError::Failed { message: e.to_string() })?
            .into_rgba8();
        Ok(Arc::new(Rgba8(image)))
    }
}

/// A frame the `image` crate read, as RGBA at 8 bits.
struct Rgba8(image::RgbaImage);

impl OpenedFrame for Rgba8 {
    fn header(&self) -> FrameHeader {
        FrameHeader {
            width: self.0.width(),
            height: self.0.height(),
            depth: SampleDepth::Eight,
            layout: FrameLayout::Rgbx,
            color: FrameColor::Untagged,
            orientation: 1,
        }
    }

    fn decode_into(&self, destination: u64, length: u64) -> Result<(), EngineError> {
        let bytes = self.0.as_raw();
        assert_eq!(bytes.len() as u64, length);
        // SAFETY: the engine passes a live buffer of `length` bytes.
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), destination as *mut u8, bytes.len())
        };
        Ok(())
    }
}

struct Quiet;

impl StackObserver for Quiet {
    fn progress(&self, _: StackProgress) {}
    fn live_map(&self, _: DisplayImage) {}
}

/// What the app holds of what the sessions sent: the last settled picture,
/// as a screen keeps it, and a count of what came.
#[derive(Default)]
struct Held {
    settled: AtomicUsize,
    opened: AtomicUsize,
    tiles: AtomicUsize,
    failed: Mutex<Option<String>>,
    pictures: Mutex<Vec<Arc<Picture>>>,
    images: Mutex<Vec<DisplayImage>>,
}

impl AdjustObserver for Held {
    fn state_changed(&self) {}
    fn previewed(&self, _: Arc<AdjustPreview>, _: AdjustHistogram) {}
    fn on_screen(&self, _: Arc<AdjustPreview>, _: AdjustHistogram) {}
    fn settled(
        &self,
        _: String,
        image: DisplayImage,
        picture: Arc<Picture>,
        _: AdjustHistogram,
        _: Option<Arc<AdjustPreview>>,
    ) {
        *self.images.lock().unwrap() = vec![image];
        *self.pictures.lock().unwrap() = vec![picture];
        self.settled.fetch_add(1, Ordering::SeqCst);
    }
    fn marked(&self, _: Option<Arc<AdjustPreview>>) {}
    fn drop_marked(&self) {}
    fn counted(&self, _: String, _: AdjustHistogram) {}
    fn closed(&self, _: String, _: bool) {}
    fn rewritten(&self, _: String) {}
    fn notice(&self, _: String) {}
}

impl PaintObserver for Held {
    fn opened(&self, _: String, _: Vec<PaintLevel>) {
        self.opened.fetch_add(1, Ordering::SeqCst);
    }
    fn tiles_changed(&self, _: String, tiles: Vec<PaintTile>) {
        self.tiles.fetch_add(tiles.len(), Ordering::SeqCst);
    }
    fn state_changed(&self) {}
    fn closed(&self, _: String) {}
    fn presented(&self, _: String, _: Option<PaintedDisplay>) {}
    fn source_shown(&self, _: String, _: SourceKind, image: DisplayImage, picture: Arc<Picture>) {
        *self.images.lock().unwrap() = vec![image];
        *self.pictures.lock().unwrap() = vec![picture];
    }
    fn failed(&self, _: Option<String>, message: String) {
        *self.failed.lock().unwrap() = Some(message);
    }
    fn notice(&self, _: String, _: String) {}
}

/// Bytes allocated and not freed, in every malloc zone; Apple platforms.
fn heap() -> Option<u64> {
    #[cfg(target_vendor = "apple")]
    {
        // `malloc_statistics_t`.
        #[repr(C)]
        #[derive(Default)]
        struct Statistics {
            blocks_in_use: u32,
            size_in_use: usize,
            max_size_in_use: usize,
            size_allocated: usize,
        }
        unsafe extern "C" {
            fn malloc_zone_statistics(zone: *mut std::ffi::c_void, stats: *mut Statistics);
        }
        let mut stats = Statistics::default();
        // SAFETY: a null zone sums every zone into `stats`.
        unsafe { malloc_zone_statistics(std::ptr::null_mut(), &raw mut stats) };
        Some(stats.size_in_use as u64)
    }
    #[cfg(not(target_vendor = "apple"))]
    None
}

/// The large blocks `FOOTPRINT_VM` has mapped, in MB.
fn mapped() -> u64 {
    #[cfg(target_vendor = "apple")]
    return mb(vm::LIVE.load(Ordering::Relaxed) as u64);
    #[cfg(not(target_vendor = "apple"))]
    0
}

fn mb(bytes: u64) -> u64 {
    bytes / 1_000_000
}

/// Run `step`, printing the footprint before it, at its peak and after.
fn step<T>(what: &str, step: impl FnOnce() -> T) -> T {
    let before = memory::footprint().unwrap_or(0);
    let (stop, peak) = (AtomicBool::new(false), AtomicU64::new(before));
    let started = Instant::now();
    let out = std::thread::scope(|s| {
        s.spawn(|| {
            while !stop.load(Ordering::Relaxed) {
                peak.fetch_max(memory::footprint().unwrap_or(0), Ordering::Relaxed);
                std::thread::sleep(Duration::from_millis(1));
            }
        });
        let out = step();
        stop.store(true, Ordering::Relaxed);
        out
    });
    let after = memory::footprint().unwrap_or(0);
    println!(
        "STEP {what:<22} {:>6.1} s  footprint {:>5} -> peak {:>5} -> {:>5} MB  left {:?} MB  heap {:?} MB  mapped {} MB",
        started.elapsed().as_secs_f64(),
        mb(before),
        mb(peak.into_inner()),
        mb(after),
        memory::left().map(mb),
        heap().map(mb),
        mapped()
    );
    out
}

/// Wait until `done`, or fail after `seconds`.
fn wait(what: &str, seconds: u64, done: impl Fn() -> bool) {
    let end = Instant::now() + Duration::from_secs(seconds);
    while !done() {
        assert!(Instant::now() < end, "{what}: not done in {seconds} s");
        std::thread::sleep(Duration::from_millis(5));
    }
}

/// After leaving a session and waiting for its workers, let go of one
/// thing at a time, a moment after each: what `held` keeps for the screen, the `session`,
/// then what the engine sheds when memory is short.
fn release<S>(held: &Held, session: S) {
    let settle = || std::thread::sleep(Duration::from_millis(300));
    step("  wait 2 s", || std::thread::sleep(Duration::from_secs(2)));
    step("  drop its pictures", || {
        held.pictures.lock().unwrap().clear();
        held.images.lock().unwrap().clear();
        settle();
    });
    step("  drop the session", || {
        drop(session);
        settle();
    });
    step("  shed", || {
        shed_memory(MemoryShed::Critical);
        settle();
    });
}

fn frames(folder: &Path, count: usize) -> Vec<PathBuf> {
    let mut frames: Vec<PathBuf> = std::fs::read_dir(folder)
        .unwrap()
        .map(|e| e.unwrap().path())
        .filter(|p| {
            p.extension().is_some_and(|e| {
                ["cr3", "orf", "dng", "jpg", "jpeg", "png", "tif"]
                    .contains(&e.to_ascii_lowercase().to_str().unwrap())
            })
        })
        .collect();
    frames.sort();
    frames.truncate(count);
    frames
}

fn main() {
    let folder = std::env::args().nth(1).expect("FOLDER");
    let env = |key: &str| std::env::var(key).ok();
    let count = env("FOOTPRINT_FRAMES").and_then(|s| s.parse().ok()).unwrap_or(3);
    let steps = env("FOOTPRINT_STEPS").unwrap_or_else(|| "adjust,retouch".into());
    let side = env("FOOTPRINT_SIDE").and_then(|s| s.parse().ok()).unwrap_or(2752);
    // A relative folder is beside the executable, as in an app's bundle.
    let exe = std::env::current_exe().unwrap();
    let folder = exe.parent().unwrap().join(&folder);
    let frames = frames(&folder, count);
    println!("{} frames from {}; then {steps}", frames.len(), folder.display());

    let store = tempfile::tempdir().unwrap();
    let engine = step("engine", || {
        block_on(Engine::start(Arc::new(ImageCrateDecoder), store.path().into(), None, "en".into()))
            .unwrap()
    });
    let preferences = default_preferences();
    let settings = StackSettings {
        algorithm: Algorithm::Pyramid { smoothness: 4.0 },
        align: true,
        align_method: AlignMode::Ecc,
        crop: true,
        raw_decoder: RawBackend::LibRaw,
    };
    let result = step("stack", || {
        let stacking = engine.stack(
            frames.clone(),
            FrameOrder::Name,
            settings,
            preferences.alignment,
            preferences.stacking,
            1024,
            Request::new(),
            Arc::new(Quiet),
        );
        block_on(stacking).unwrap()
    });
    println!("  {}x{}", result.width(), result.height());
    if env("FOOTPRINT_SETTLE").is_some() {
        step("  wait 2 s", || std::thread::sleep(Duration::from_secs(2)));
        step("  shed", || shed_memory(MemoryShed::Critical));
        step("  wait 2 s", || std::thread::sleep(Duration::from_secs(2)));
    }
    // Held as the viewer holds it; the save lets go of the result's own.
    let _display = step("show", || {
        block_on(result.clone().picture(Request::new(), PictureOf::Display, side)).unwrap()
    });
    let render = step("save", || {
        let saving = engine.clone().save_render(
            frames.clone(),
            result.clone(),
            new_stack_id(),
            RenderMade::Stacked { base: None },
        );
        block_on(saving).unwrap()
    });

    for (round, which) in steps.split(',').filter(|s| !s.is_empty()).enumerate() {
        match which {
            "adjust" => {
                let held = Arc::new(Held::default());
                let adjust = engine.adjust_session(held.clone(), side);
                step("adjust open", || {
                    adjust.open(result.clone(), render.id.clone()).unwrap();
                    wait("Adjust opening", 60, || {
                        matches!(adjust.status().map(|s| s.phase), Some(AdjustPhase::Ready))
                    });
                });
                // Values of their own each round, so each one changes the picture.
                let nth = round as f64 + 1.0;
                for (slider, value) in
                    [(Slider::Exposure, 0.1 * nth), (Slider::Clarity, 10.0 * nth)]
                {
                    step(&format!("adjust {slider:?}"), || {
                        let settled = held.settled.load(Ordering::SeqCst);
                        adjust.set_slider(slider, value);
                        adjust.commit();
                        wait("a settle", 60, || held.settled.load(Ordering::SeqCst) > settled);
                    });
                }
                step("adjust leave", || {
                    adjust.leave();
                    wait("Adjust leaving", 60, || adjust.adjusting().is_none());
                });
                release(&held, adjust);
            }
            "retouch" => {
                let held = Arc::new(Held::default());
                let paint = engine.paint_session(held.clone(), side);
                let opened = held.opened.load(Ordering::SeqCst);
                step("retouch canvas", || {
                    paint.open(result.clone(), render.id.clone(), None).unwrap();
                    wait("Retouch's canvas", 60, || held.opened.load(Ordering::SeqCst) > opened);
                });
                step("retouch source", || {
                    wait("Retouch opening", 60, || {
                        let failed = held.failed.lock().unwrap().clone();
                        assert!(failed.is_none(), "Retouch failed: {failed:?}");
                        paint.status().is_some_and(|s| s.canvas == PaintCanvas::Ready && s.ready)
                    });
                });
                // The neighbor frame is fetched ahead once the source is in.
                step("retouch prefetch", || std::thread::sleep(Duration::from_millis(1500)));
                step("retouch stroke", || {
                    let (w, h) = (result.width() as f32, result.height() as f32);
                    let brush = Brush {
                        radius: 300.0,
                        hardness: 0.5,
                        opacity: 1.0,
                        flow: 1.0,
                        tolerance: None,
                    };
                    let at =
                        |t: f32| PaintSample { x: w * t, y: h * (0.3 + 0.4 * t), pressure: 1.0 };
                    let tiles = held.tiles.load(Ordering::SeqCst);
                    paint.begin_stroke(brush, at(0.1));
                    paint.add_samples((1..=80).map(|i| at(0.1 + 0.8 * i as f32 / 80.0)).collect());
                    paint.end_stroke();
                    wait("the stroke's tiles", 60, || held.tiles.load(Ordering::SeqCst) > tiles);
                    std::thread::sleep(Duration::from_millis(500));
                });
                step("retouch close", || paint.close());
                release(&held, paint);
            }
            other => panic!("no step {other}"),
        }
    }
    // The same frames stacked again, the first result let go of first.
    if env("FOOTPRINT_AGAIN").is_some() {
        step("let go of the result", || {
            drop(_display);
            drop(result);
            shed_memory(MemoryShed::Critical);
            std::thread::sleep(Duration::from_millis(300));
        });
        let again = step("stack again", || {
            let stacking = engine.stack(
                frames.clone(),
                FrameOrder::Name,
                settings,
                preferences.alignment,
                preferences.stacking,
                1024,
                Request::new(),
                Arc::new(Quiet),
            );
            block_on(stacking).unwrap()
        });
        println!("  {}x{}", again.width(), again.height());
    }
    println!("ok");
}

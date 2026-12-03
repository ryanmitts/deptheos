//! What the engine's own decoders hold at their peak, measured against
//! `io::decode_bytes`, the figure a phone's stack is planned with
//! (ADR-111): its own test binary, since the counting allocator is the
//! process's.

use std::alloc::{GlobalAlloc, Layout, System};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};

use deptheos_core::io::{self, CameraRaw, FileCache, StackSpace, Target};
use image::{ExtendedColorType, ImageEncoder};

/// The system's allocator, counting the bytes held and their peak.
struct Counting;

static HELD: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);

fn took(bytes: usize) {
    let held = HELD.fetch_add(bytes, Ordering::Relaxed) + bytes;
    PEAK.fetch_max(held, Ordering::Relaxed);
}

// SAFETY: every call goes to `System`; the counters only watch.
unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        took(layout.size());
        unsafe { System.alloc(layout) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        took(layout.size());
        unsafe { System.alloc_zeroed(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        HELD.fetch_sub(layout.size(), Ordering::Relaxed);
        unsafe { System.dealloc(ptr, layout) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        if new_size > layout.size() {
            took(new_size - layout.size());
        } else {
            HELD.fetch_sub(layout.size() - new_size, Ordering::Relaxed);
        }
        unsafe { System.realloc(ptr, layout, new_size) }
    }
}

#[global_allocator]
static ALLOCATOR: Counting = Counting;

const SIZE: (u32, u32) = (3000, 2000);

/// Samples that don't compress to nothing.
fn samples<T>(channels: u32, of: impl Fn(u32) -> T) -> Vec<T> {
    let (w, h) = SIZE;
    (0..w * h * channels)
        .map(|i| {
            let (x, y) = ((i / channels) % w, (i / channels) / w);
            of((x * 7 + y * 13 + (x * y) % 251 + i % channels * 40) % 65536)
        })
        .collect()
}

fn bytes_of(samples: &[u16]) -> Vec<u8> {
    samples.iter().flat_map(|v| v.to_ne_bytes()).collect()
}

/// The most held while `path` loads into `space`, its frame included,
/// beside what `decode_bytes` plans for it at the depth its header plans.
fn peak_and_plan(path: &Path, space: &StackSpace) -> (u64, u64) {
    let raw = CameraRaw::LibRaw;
    let header = io::standard_header(path, raw).unwrap().expect("a standard image");
    let depth = io::input_header(path, &header, Target::Stack(space)).unwrap().depth;
    let before = HELD.load(Ordering::Relaxed);
    PEAK.store(before, Ordering::Relaxed);
    let frame = io::load_frame(path, FileCache::Use, raw, Target::Stack(space)).unwrap();
    let peak = PEAK.load(Ordering::Relaxed) - before;
    let pixels = u64::from(frame.image.width()) * u64::from(frame.image.height());
    (peak as u64, io::decode_bytes(path, raw, depth, pixels))
}

/// One decode of each kind of JPEG, PNG and TIFF holds no more than the
/// stack's plan counts for it, nor under two fifths of it: plain 8- and 16-bit frames,
/// a turned one, a progressive one, gray, alpha kept, flattened and as a
/// border, and one converted into the stack's color space at 16 bits.
#[test]
fn a_decode_holds_no_more_than_its_plan() {
    let dir = tempfile::tempdir().unwrap();
    let (w, h) = SIZE;
    let rgb8 = samples(3, |v| v as u8);
    // Opaque, soft all over (composited over white), and a clear border.
    let with_alpha = |alpha: fn(u32, u32) -> u8| {
        let mut rgba = samples(4, |v| v as u8);
        for (i, pixel) in rgba.chunks_mut(4).enumerate() {
            pixel[3] = alpha(i as u32 % w, i as u32 / w);
        }
        rgba
    };
    let opaque = with_alpha(|_, _| 255);
    let soft = with_alpha(|x, _| 128 + (x % 128) as u8);
    let bordered = with_alpha(|x, y| if x < 40 || y < 40 { 0 } else { 255 });
    let rgb16 = bytes_of(&samples(3, |v| v as u16));
    let write = |name: &str, bytes: Vec<u8>| -> PathBuf {
        let path = dir.path().join(name);
        std::fs::write(&path, bytes).unwrap();
        path
    };
    // Little-endian TIFF: IFD0 with one SHORT entry, Orientation = 6.
    let mut turned = b"II*\0\x08\0\0\0\x01\0".to_vec();
    turned.extend_from_slice(&[0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0]);
    let jpeg = |icc: Option<Vec<u8>>, exif: Option<Vec<u8>>| {
        let mut out = Vec::new();
        let mut encoder = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 90);
        if let Some(icc) = icc {
            encoder.set_icc_profile(icc).unwrap();
        }
        if let Some(exif) = exif {
            encoder.set_exif_metadata(exif).unwrap();
        }
        encoder.write_image(&rgb8, w, h, ExtendedColorType::Rgb8).unwrap();
        out
    };
    let png = |bytes: &[u8], color| {
        let mut out = Vec::new();
        image::codecs::png::PngEncoder::new(&mut out).write_image(bytes, w, h, color).unwrap();
        out
    };
    let tiff = |bytes: &[u8], color| {
        let mut out = std::io::Cursor::new(Vec::new());
        image::codecs::tiff::TiffEncoder::new(&mut out).write_image(bytes, w, h, color).unwrap();
        out.into_inner()
    };
    let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures");
    let p3 = {
        use image::ImageDecoder;
        let file = std::fs::File::open(fixtures.join("chart-p3.jpg")).unwrap();
        let file = std::io::BufReader::new(file);
        image::codecs::jpeg::JpegDecoder::new(file).unwrap().icc_profile().unwrap()
    };
    assert!(p3.is_some(), "the fixture carries Display P3");

    let gray8 = samples(1, |v| v as u8);
    let frames = [
        write("rgb8.jpg", jpeg(None, None)),
        write("turned.jpg", jpeg(None, Some(turned))),
        write("p3.jpg", jpeg(p3, None)),
        // Full chroma, 2400×1600.
        fixtures.join("progressive-444.jpg"),
        write("gray8.png", png(&gray8, ExtendedColorType::L8)),
        write("rgb8.png", png(&rgb8, ExtendedColorType::Rgb8)),
        write("opaque.png", png(&opaque, ExtendedColorType::Rgba8)),
        write("soft.png", png(&soft, ExtendedColorType::Rgba8)),
        write("bordered.png", png(&bordered, ExtendedColorType::Rgba8)),
        write("rgb16.png", png(&rgb16, ExtendedColorType::Rgb16)),
        write("rgb8.tif", tiff(&rgb8, ExtendedColorType::Rgb8)),
        write("rgb16.tif", tiff(&rgb16, ExtendedColorType::Rgb16)),
    ];
    let srgb = StackSpace::default();
    let mut over = Vec::new();
    for path in &frames {
        let (peak, plan) = peak_and_plan(path, &srgb);
        let name = path.file_name().unwrap().to_string_lossy().into_owned();
        eprintln!(
            "{name}: peak {} MB, planned {} MB ({:.2})",
            peak >> 20,
            plan >> 20,
            peak as f64 / plan as f64
        );
        // A 16-bit frame kept as stored is counted twice, with the
        // conversion's chunks: it may be converted.
        if peak > plan || plan > 5 * peak / 2 {
            over.push(name);
        }
    }
    assert!(over.is_empty(), "held more than planned, or under two fifths of it: {over:?}");
}

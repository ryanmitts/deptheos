//! The stackers' GPU memory estimates (`gpu_bytes`) against what Metal
//! reports allocated at the stack's peak, and what completing the stack
//! holds at its peak, which must fit under them; elsewhere the test skips.
//!
//! A binary of its own, with one test: every wgpu device on a Mac shares one
//! Metal device, so a test beside it would count too.

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use deptheos_core::depth::{DepthConfig, DepthStacker};
use deptheos_core::pack::U16Packer;
use deptheos_core::pyramid::{PyramidConfig, PyramidStacker};
use deptheos_core::upload::StagedUpload;
use deptheos_core::wavelet::{WaveletConfig, WaveletStacker};
use deptheos_core::{FrameDepth, StackInfo};
use deptheos_gpu::gpu_utils::download_texture_rows;
use deptheos_gpu::{GpuContext, StagedFrames};
use image::math::Rect;
use image::{DynamicImage, RgbImage};

const WIDTH: u32 = 3000;
const HEIGHT: u32 = 2000;
const FRAMES: u32 = 3;

/// Frame `i` at `depth`: 8-bit RGB, or the same values widened to 16.
fn frame(i: u32, depth: FrameDepth) -> DynamicImage {
    let rgb8 = DynamicImage::ImageRgb8(RgbImage::from_fn(WIDTH, HEIGHT, |x, y| {
        let v = ((x / (8 + i) + y / 8) % 2 * 200) as u8;
        image::Rgb([v, v / 2, 255 - v])
    }));
    match depth {
        FrameDepth::Eight => rgb8,
        FrameDepth::Sixteen => DynamicImage::ImageRgb16(rgb8.to_rgb16()),
    }
}

/// `image` staged as the prefetch threads stage it: the buffer is the
/// session's to count, not the stacker's.
fn staged(ctx: &GpuContext, image: &DynamicImage) -> StagedUpload {
    StagedUpload::with_pool(ctx, image, None).unwrap()
}

/// The stacker's own upload buffer, which `gpu_bytes` leaves to the
/// caller: none where staged frames are read in place.
fn upload_buffer(ctx: &GpuContext, depth: FrameDepth) -> u64 {
    match ctx.staged_frames() {
        StagedFrames::Copied => depth.rgb_bytes(u64::from(WIDTH) * u64::from(HEIGHT)),
        StagedFrames::InPlace => 0,
    }
}

/// Bytes allocated now, once the device has freed what was dropped.
fn allocated(ctx: &GpuContext) -> u64 {
    let _ = ctx.device.poll(wgpu::PollType::wait_indefinitely());
    ctx.allocated_bytes().expect("Metal reports its allocations")
}

/// `estimate` covers `measured`, padding and all, and is not far above it,
/// so a stack that would fit is not refused.
fn assert_covers(what: &str, estimate: u64, measured: u64) {
    let ratio = estimate as f64 / measured as f64;
    eprintln!(
        "{what}: estimate {} MB, measured {} MB ({ratio:.3})",
        estimate >> 20,
        measured >> 20
    );
    assert!((1.0..1.15).contains(&ratio), "{what}: estimate/measured = {ratio:.3}");
}

/// The most allocated while `run` runs and the device then finishes its
/// work, sampled every 0.1 ms from another thread.
fn peak_during(ctx: &GpuContext, run: impl FnOnce()) -> u64 {
    let (stop, peak) = (AtomicBool::new(false), AtomicU64::new(0));
    std::thread::scope(|scope| {
        scope.spawn(|| {
            while !stop.load(Ordering::Relaxed) {
                peak.fetch_max(ctx.allocated_bytes().unwrap(), Ordering::Relaxed);
                std::thread::sleep(Duration::from_micros(100));
            }
        });
        run();
        ctx.wait_all().unwrap();
        stop.store(true, Ordering::Relaxed);
    });
    peak.into_inner()
}

/// Read `texture` back whole, as the session's downloads do.
fn read_back(ctx: &GpuContext, texture: &wgpu::Texture) {
    let size = [texture.width(), texture.height()];
    download_texture_rows(ctx, texture, [0, 0], size, |_, _, _, _| {}).unwrap();
}

/// The GPU steps of `complete` (`crates/deptheos_app/src/runs/session.rs`,
/// out of this crate's reach) on an uncropped stack, in its order: with `packer`, the result packed to rgba16 and the frame map read
/// back, then the stacker dropped and the packed result read back;
/// without, the result and the frame map read back. The CPU's conversions
/// are left out.
fn complete<S: Stack>(ctx: &GpuContext, stacker: S, packer: Option<&U16Packer>) {
    ctx.wait_all().unwrap();
    let result = stacker.result();
    let region = Rect { x: 0, y: 0, width: result.width(), height: result.height() };
    let packed = match packer {
        Some(packer) => Some(packer.pack(ctx, result, region)),
        None => {
            read_back(ctx, result);
            None
        }
    };
    if let Some(map) = stacker.frame_map() {
        read_back(ctx, map);
    }
    drop(stacker);
    if let Some(packed) = packed {
        read_back(ctx, &packed);
    }
}

/// A snapshot as the session takes one (`snapshot` in
/// `crates/deptheos_app/src/runs/session.rs`): fused rgba16unorm collapse
/// where `packer` is available, else full rgba32float collapse, read back.
fn snapshot(ctx: &GpuContext, stacker: &PyramidStacker, packer: Option<&U16Packer>) {
    match packer {
        Some(_) => {
            let (width, height) = stacker.size().unwrap();
            let region = Rect { x: 0, y: 0, width, height };
            let packed = stacker.collapse_u16(region).unwrap();
            read_back(ctx, &packed);
        }
        None => {
            let texture = stacker.collapse().unwrap();
            read_back(ctx, &texture);
        }
    }
}

/// The three stackers, as the test drives them.
trait Stack {
    /// Whether frames are read again in a blend pass.
    const BLENDS: bool;
    fn accumulate(&mut self, frame: &StagedUpload);
    fn end_pass_one(&mut self);
    fn blend_frame(&mut self, frame: &StagedUpload, index: u32);
    fn finalize(&mut self);
    fn result(&self) -> &wgpu::Texture;
    fn frame_map(&self) -> Option<&wgpu::Texture>;
}

impl Stack for PyramidStacker {
    const BLENDS: bool = false;
    fn accumulate(&mut self, frame: &StagedUpload) {
        PyramidStacker::accumulate(self, frame, None).unwrap();
    }
    fn end_pass_one(&mut self) {
        unreachable!("the pyramid has no blend pass")
    }
    fn blend_frame(&mut self, _: &StagedUpload, _: u32) {
        unreachable!("the pyramid has no blend pass")
    }
    fn finalize(&mut self) {
        PyramidStacker::finalize(self).unwrap();
    }
    fn result(&self) -> &wgpu::Texture {
        self.result_texture().unwrap()
    }
    fn frame_map(&self) -> Option<&wgpu::Texture> {
        // Match `StackingSession::complete`: read back the compact winner
        // record instead of expanding a full-resolution GPU intermediate.
        self.winner_record().map(|r| r.texture)
    }
}

/// A stacker with a blend pass.
macro_rules! blending_stack {
    ($stacker:ty) => {
        impl Stack for $stacker {
            const BLENDS: bool = true;
            fn accumulate(&mut self, frame: &StagedUpload) {
                <$stacker>::accumulate(self, frame, None).unwrap();
            }
            fn end_pass_one(&mut self) {
                <$stacker>::end_pass_one(self).unwrap();
            }
            fn blend_frame(&mut self, frame: &StagedUpload, index: u32) {
                <$stacker>::blend_frame(self, frame, index, None).unwrap();
            }
            fn finalize(&mut self) {
                <$stacker>::finalize(self).unwrap();
            }
            fn result(&self) -> &wgpu::Texture {
                self.result_texture().unwrap()
            }
            fn frame_map(&self) -> Option<&wgpu::Texture> {
                <$stacker>::frame_map(self)
            }
        }
    };
}
blending_stack!(DepthStacker);
blending_stack!(WaveletStacker);

/// Stack `frames`, sampling allocations while stacking and inside
/// `finalize`, and check the larger peak against `estimate`.
fn stack_and_measure<S: Stack>(
    ctx: &GpuContext,
    what: &str,
    mut stacker: S,
    frames: &[StagedUpload],
    estimate: u64,
    packer: Option<&U16Packer>,
) {
    let base = allocated(ctx);
    let stacking = peak_during(ctx, || {
        frames.iter().for_each(|f| Stack::accumulate(&mut stacker, f));
        if S::BLENDS {
            stacker.end_pass_one();
            frames.iter().enumerate().for_each(|(i, f)| stacker.blend_frame(f, i as u32));
        }
    }) - base;
    let finalizing = peak_during(ctx, || stacker.finalize()) - base;
    eprintln!(
        "{what}: stacking {} MB, in finalize {} MB at its peak",
        stacking >> 20,
        finalizing >> 20
    );
    assert_covers(what, estimate, stacking.max(finalizing));

    // Completing is not counted by the session: it must fit under stacking.
    let completing = peak_during(ctx, || complete(ctx, stacker, packer)) - base;
    eprintln!(
        "{what}: completing {} MB at its peak, estimate {} MB",
        completing >> 20,
        estimate >> 20
    );
    assert!(completing <= estimate, "{what}: completing holds more than stacking");
}

#[test]
fn estimates_match_the_measured_peak() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    if ctx.allocated_bytes().is_none() {
        eprintln!("skipping: this backend does not report its allocations");
        return;
    }
    // Made at launch, as the engine makes it.
    let packer = U16Packer::new(&ctx).ok();
    let packer = packer.as_ref();
    let info = StackInfo { total_frames: FRAMES, is_linear: false };
    for depth in [FrameDepth::Eight, FrameDepth::Sixteen] {
        let frames: Vec<_> = (0..FRAMES).map(|i| staged(&ctx, &frame(i, depth))).collect();
        let upload = upload_buffer(&ctx, depth);

        // Pyramid: the peak is stacking; finalize frees before it allocates.
        let stacker = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
        let estimate = PyramidStacker::gpu_bytes(&ctx, WIDTH, HEIGHT, depth) + upload;
        let what = format!("pyramid, {depth:?}-bit");
        stack_and_measure(&ctx, &what, stacker, &frames, estimate, packer);

        // A Pyramid that takes snapshots: the stack's peak plus a snapshot's.
        let mut stacker = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
        let estimate = estimate + PyramidStacker::snapshot_bytes(WIDTH, HEIGHT, packer.is_some());
        let base = allocated(&ctx);
        let peak = peak_during(&ctx, || {
            frames.iter().for_each(|f| Stack::accumulate(&mut stacker, f));
            snapshot(&ctx, &stacker, packer);
        });
        assert_covers(&format!("pyramid snapshot, {depth:?}-bit"), estimate, peak - base);
        drop(stacker);

        // Depth: the peak is the blend pass.
        let stacker = DepthStacker::new(ctx.clone(), DepthConfig::default(), info);
        let estimate = DepthStacker::gpu_bytes(&ctx, WIDTH, HEIGHT, depth) + upload;
        let what = format!("depth, {depth:?}-bit");
        stack_and_measure(&ctx, &what, stacker, &frames, estimate, packer);

        // Wavelet: the peak is the accumulate phase, with the runner-up
        // the consistency filter reads or without.
        for consistency in [0, 2] {
            let config = WaveletConfig { consistency, ..WaveletConfig::default() };
            let stacker = WaveletStacker::new(ctx.clone(), config, info);
            let estimate = WaveletStacker::gpu_bytes(&ctx, &config, WIDTH, HEIGHT, depth) + upload;
            let what = format!("wavelet, consistency {consistency}, {depth:?}-bit");
            stack_and_measure(&ctx, &what, stacker, &frames, estimate, packer);
        }
    }
}

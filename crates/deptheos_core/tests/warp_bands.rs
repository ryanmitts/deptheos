//! Checks of the Pyramid and Depth stackers' ring of warped rows, run by
//! hand. Every test is ignored; run one at a time, in release, by name:
//!
//! ```sh
//! cargo test --release -p deptheos_core --test warp_bands -- --exact hashes --ignored --nocapture --test-threads=1
//! ```
//!
//! - `hashes`: a hash of every output, live pictures, snapshots, results
//!   and frame maps, over many sizes. After a change to the ring or the
//!   shaders, run it on two builds and compare the `HASH` lines with
//!   `diff`: they match when the output is bit for bit the same.
//! - `times`: ms per 45 MP frame, aligned, submitting the frames and then
//!   waiting once, and the time `finalize` takes. `WARP_PROFILE=1` adds
//!   the GPU time of each pass.
//! - `memory`: the most allocated while stacking, in a Pyramid snapshot,
//!   inside `finalize` and after, in bytes per pixel against `gpu_bytes`.
//!   Metal only.

use std::borrow::Borrow;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use deptheos_core::depth::{DepthConfig, DepthStacker};
use deptheos_core::pyramid::{PyramidConfig, PyramidStacker};
use deptheos_core::upload::StagedUpload;
use deptheos_core::{Affine2, FrameAlignment, FrameDepth, StackInfo};
use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::download_texture_with;
use image::{DynamicImage, ImageBuffer, Rgb, RgbImage};

const LARGE: (u32, u32) = (8192, 5464);

fn noise(x: u32, y: u32, seed: u32) -> u32 {
    let mut v =
        x.wrapping_mul(0x9E37_79B1) ^ y.wrapping_mul(0x85EB_CA77) ^ seed.wrapping_mul(0xC2B2_AE3D);
    v ^= v >> 15;
    v = v.wrapping_mul(0x2C1B_3C6D);
    v ^ (v >> 12)
}

/// Frame `k`: fine noise in its own band of columns, coarse detail elsewhere.
fn frame(w: u32, h: u32, k: u32, n: u32, sixteen: bool) -> DynamicImage {
    let pixel = |x: u32, y: u32| {
        let coarse = noise(x / 9, y / 7, 2) & 0xffff;
        let sharp = (x * n / w.max(1) + y / 97) % n == k;
        let fine = if sharp { noise(x, y, 1) & 0xffff } else { noise(x / 3, y / 3, 1) & 0xffff };
        [fine as u16, coarse as u16, (fine / 2 + coarse / 2) as u16]
    };
    if sixteen {
        DynamicImage::ImageRgb16(ImageBuffer::from_fn(w, h, |x, y| Rgb(pixel(x, y))))
    } else {
        DynamicImage::ImageRgb8(RgbImage::from_fn(w, h, |x, y| {
            Rgb(pixel(x, y).map(|v| (v >> 8) as u8))
        }))
    }
}

/// Frame `k`'s alignment: none for the first, then rotations, scales and
/// fractional shifts past the edges, with exposure corrections.
fn alignment(k: u32) -> Option<FrameAlignment> {
    let (angle, scale, dx, dy, gain) = match k {
        0 => return None,
        1 => (0.02f32, 1.0f32, 6.5, -4.25, 1.07),
        2 => (-0.013, 1.03, -11.3, 9.75, 0.94),
        _ => (0.0, 0.985, 3.0, 17.5, 1.0),
    };
    let (s, c) = angle.sin_cos();
    Some(FrameAlignment::new(
        Affine2::from_matrix_unchecked(nalgebra::Matrix3::new(
            c * scale,
            -s * scale,
            dx,
            s * scale,
            c * scale,
            dy,
            0.0,
            0.0,
            1.0,
        )),
        gain,
    ))
}

fn hash(ctx: &GpuContext, t: impl Borrow<wgpu::Texture>) -> u64 {
    let t = t.borrow();
    let mut h = DefaultHasher::new();
    download_texture_with(ctx, t, [0, 0], [t.width(), t.height()], |row| row.hash(&mut h)).unwrap();
    h.finish()
}

/// Every hash, one a line: compare the output of two builds with `diff`.
#[test]
#[ignore]
fn hashes() {
    let ctx = GpuContext::new_or_skip().expect("a GPU");
    let live = wgpu::TextureFormat::Rgba8Unorm;
    let sizes = [
        (1, 1),
        (2, 3),
        (3, 2),
        (17, 9),
        (33, 31),
        (64, 48),
        (40, 257),
        (97, 513),
        (301, 203),
        (211, 641),
        (513, 1025),
        (1000, 777),
        (1537, 2049),
        (333, 3001),
        LARGE,
    ];
    for (w, h) in sizes {
        for (linear, sixteen) in [(false, false), (true, true)] {
            for aligned in [false, true] {
                let large = (w, h) == LARGE;
                if large && linear != aligned {
                    continue;
                }
                let n = if large { 3 } else { 4 };
                let frames: Vec<_> = (0..n).map(|k| frame(w, h, k, n, sixteen)).collect();
                let align = |k: u32| if aligned { alignment(k) } else { None };
                let info = StackInfo { total_frames: n, is_linear: linear };
                let tag = format!("{w}x{h} linear={linear} aligned={aligned}");

                // Smoothness 1 turns the focus blur off.
                for smoothness in if large { vec![4.0] } else { vec![1.0, 4.0, 10.0] } {
                    let config = PyramidConfig { smoothness };
                    let mut s = PyramidStacker::new(ctx.clone(), config, info);
                    let mut out = Vec::new();
                    for (k, f) in frames.iter().enumerate() {
                        s.accumulate(f, align(k as u32).as_ref()).unwrap();
                        out.push(hash(&ctx, s.render_live(1024, live).unwrap()));
                        if k == 1 {
                            out.push(hash(&ctx, s.collapse().unwrap()));
                            out.push(hash(&ctx, s.collapse_small(256).unwrap()));
                        }
                    }
                    s.finalize().unwrap();
                    out.push(hash(&ctx, s.result_texture().unwrap()));
                    out.push(hash(&ctx, s.frame_map().unwrap()));
                    println!("HASH pyramid {tag} s={smoothness} {out:016x?}");
                }
                if !large {
                    let info = StackInfo { total_frames: 9, is_linear: linear };
                    let mut s = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
                    for (k, f) in frames.iter().enumerate() {
                        s.accumulate(f, align(k as u32).as_ref()).unwrap();
                    }
                    s.finalize_taken().unwrap();
                    let out = [
                        hash(&ctx, s.result_texture().unwrap()),
                        hash(&ctx, s.frame_map().unwrap()),
                    ];
                    println!("HASH pyramid-taken {tag} {out:016x?}");
                }

                let mut s = DepthStacker::new(ctx.clone(), DepthConfig::default(), info);
                let mut out = Vec::new();
                for (k, f) in frames.iter().enumerate() {
                    s.accumulate(f, align(k as u32).as_ref()).unwrap();
                    out.push(hash(&ctx, s.render_live(1024, live).unwrap()));
                }
                s.end_pass_one().unwrap();
                for (k, f) in frames.iter().enumerate() {
                    s.blend_frame(f, k as u32, align(k as u32).as_ref()).unwrap();
                    out.push(hash(&ctx, s.render_live(1024, live).unwrap()));
                }
                s.finalize().unwrap();
                out.push(hash(&ctx, s.result_texture().unwrap()));
                out.push(hash(&ctx, s.frame_map().unwrap()));
                println!("HASH depth {tag} {out:016x?}");
            }
        }
    }
}

const TIMED: u32 = 40;

/// Submit every frame, then wait once, since a wait rounds up to its poll's
/// step; the mean in ms. The first frames run before the clock starts.
fn timed(ctx: &GpuContext, mut frame: impl FnMut(u32)) -> f64 {
    const WARM_UP: u32 = 4;
    (0..WARM_UP).for_each(&mut frame);
    ctx.wait_all().unwrap();
    let start = Instant::now();
    (WARM_UP..TIMED).for_each(&mut frame);
    ctx.wait_all().unwrap();
    start.elapsed().as_secs_f64() * 1e3 / f64::from(TIMED - WARM_UP)
}

fn print_passes(ctx: &GpuContext, what: &str) {
    for stage in deptheos_gpu::profile::take_report(ctx).gpu {
        let ms = stage.total.as_secs_f64() * 1e3 / f64::from(TIMED);
        println!("PASS {what} {:<20} {:>4} a frame {ms:7.2} ms", stage.label, stage.count / TIMED);
    }
}

/// Time per 45 MP frame, aligned. `WARP_PROFILE=1` adds GPU time per pass
/// (which slows the run, so its frame times don't count).
#[test]
#[ignore]
fn times() {
    let ctx = GpuContext::new_or_skip().expect("a GPU");
    let profile = std::env::var_os("WARP_PROFILE").is_some();
    let (w, h) = LARGE;
    for sixteen in [false, true] {
        let frames: Vec<_> = (0..3).map(|k| frame(w, h, k, 3, sixteen)).collect();
        let staged: Vec<_> =
            frames.iter().map(|f| StagedUpload::with_pool(&ctx, f, None).unwrap()).collect();
        let pick = |k: u32| (&staged[k as usize % 3], alignment(1 + k % 2));
        let info = StackInfo { total_frames: TIMED, is_linear: sixteen };
        let what = if sixteen { "16-bit linear" } else { "8-bit" };
        if profile {
            deptheos_gpu::profile::enable(&ctx);
        }
        for round in 0..if profile { 1 } else { 3 } {
            let mut s = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
            let frame = timed(&ctx, |k| {
                let (f, a) = pick(k);
                s.accumulate(f, a.as_ref()).unwrap();
            });
            if profile {
                print_passes(&ctx, &format!("pyramid {what}"));
            }
            let start = Instant::now();
            s.finalize().unwrap();
            ctx.wait_all().unwrap();
            let end = start.elapsed().as_secs_f64() * 1e3;
            println!(
                "TIME pyramid {what} round {round}: {frame:.2} ms a frame, finalize {end:.1} ms"
            );
            drop(s);

            let mut s = DepthStacker::new(ctx.clone(), DepthConfig::default(), info);
            let first = timed(&ctx, |k| {
                let (f, a) = pick(k);
                s.accumulate(f, a.as_ref()).unwrap();
            });
            s.end_pass_one().unwrap();
            ctx.wait_all().unwrap();
            if profile {
                let _ = deptheos_gpu::profile::take_report(&ctx);
            }
            let blend = timed(&ctx, |k| {
                let (f, a) = pick(k);
                s.blend_frame(f, k, a.as_ref()).unwrap();
            });
            if profile {
                print_passes(&ctx, &format!("depth {what}"));
            }
            let start = Instant::now();
            s.finalize().unwrap();
            ctx.wait_all().unwrap();
            let end = start.elapsed().as_secs_f64() * 1e3;
            println!(
                "TIME depth {what} round {round}: {blend:.2} ms a blend frame \
                 (pass 1 {first:.1}), finalize {end:.1} ms"
            );
        }
    }
}

/// The most allocated while `run` runs, sampled from another thread.
fn peak_during(ctx: &Arc<GpuContext>, run: impl FnOnce()) -> u64 {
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

/// What each stacker holds while stacking, at its peak inside `finalize`
/// and after, at 45 MP, in bytes per pixel.
#[test]
#[ignore]
fn memory() {
    let ctx = GpuContext::new_or_skip().expect("a GPU");
    let (w, h) = LARGE;
    let pixels = f64::from(w) * f64::from(h);
    for sixteen in [false, true] {
        let depth = if sixteen { FrameDepth::Sixteen } else { FrameDepth::Eight };
        let image = frame(w, h, 0, 1, sixteen);
        let staged = StagedUpload::with_pool(&ctx, &image, None).unwrap();
        let info = StackInfo { total_frames: 3, is_linear: sixteen };
        ctx.wait_all().unwrap();
        let base = ctx.allocated_bytes().unwrap();
        let per = |bytes: u64| bytes.saturating_sub(base) as f64 / pixels;
        let report = |what: &str, stacking: u64, finalizing: u64, after: u64, estimate: u64| {
            println!(
                "MEM {what} {depth:?}: stacking {:.2} B/px ({} MB), in finalize {:.2} ({} MB), \
                 after {:.2}, estimate {:.2}",
                per(stacking),
                (stacking - base) / 1_000_000,
                per(finalizing),
                (finalizing - base) / 1_000_000,
                per(after),
                estimate as f64 / pixels,
            );
        };

        let mut s = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
        let stacking = peak_during(&ctx, || {
            (0..3).for_each(|k| s.accumulate(&staged, alignment(k).as_ref()).unwrap())
        });
        let snapshot = peak_during(&ctx, || {
            hash(&ctx, s.collapse().unwrap());
        });
        ctx.wait_all().unwrap();
        println!("MEM pyramid {depth:?}: in a snapshot {:.2} B/px", per(snapshot));
        let finalizing = peak_during(&ctx, || s.finalize().unwrap());
        let after = ctx.allocated_bytes().unwrap();
        let estimate = PyramidStacker::gpu_bytes(&ctx, w, h, depth);
        report("pyramid", stacking, finalizing, after, estimate);
        drop(s);
        ctx.wait_all().unwrap();

        let mut s = DepthStacker::new(ctx.clone(), DepthConfig::default(), info);
        (0..3).for_each(|k| s.accumulate(&staged, alignment(k).as_ref()).unwrap());
        s.end_pass_one().unwrap();
        ctx.wait_all().unwrap();
        let stacking = peak_during(&ctx, || {
            (0..3).for_each(|k| s.blend_frame(&staged, k, alignment(k).as_ref()).unwrap())
        });
        let finalizing = peak_during(&ctx, || s.finalize().unwrap());
        let after = ctx.allocated_bytes().unwrap();
        let estimate = DepthStacker::gpu_bytes(&ctx, w, h, depth);
        report("depth", stacking, finalizing, after, estimate);
        drop(s);
        ctx.wait_all().unwrap();
    }
}

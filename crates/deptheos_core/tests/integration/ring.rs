//! The warped base's ring of rows (ADR-115), checked by its pixels: a stack
//! taller than the ring against the same frames transposed, which are held
//! whole. Every filter treats x and y alike, so the two agree up to float
//! rounding wherever the ring holds the right rows.

use std::sync::Arc;

use deptheos_core::depth::{DepthConfig, DepthStacker};
use deptheos_core::pyramid::{PyramidConfig, PyramidStacker};
use deptheos_core::{Affine2, FrameAlignment, StackInfo};
use deptheos_gpu::GpuContext;
use image::DynamicImage;

use crate::common::{download_result, golden_alignment, golden_frames};

/// Taller than the 512-row ring, and not a multiple of its steps; wide
/// enough for the pyramids to use it, and under 512 so the transposed
/// frames are held whole.
const SIZE: (u32, u32) = (509, 777);

fn transposed(image: &DynamicImage) -> DynamicImage {
    image.rotate90().fliph()
}

/// The alignment of the transposed frames: x and y swapped.
fn transposed_alignment(a: &FrameAlignment) -> FrameAlignment {
    let m = a.transform.matrix();
    FrameAlignment::new(
        Affine2::from_matrix_unchecked(nalgebra::Matrix3::new(
            m[(1, 1)],
            m[(1, 0)],
            m[(1, 2)],
            m[(0, 1)],
            m[(0, 0)],
            m[(0, 2)],
            0.0,
            0.0,
            1.0,
        )),
        a.brightness,
    )
}

/// The frames, frame 1 aligned, as given and transposed.
fn frames() -> ([Vec<DynamicImage>; 2], [Vec<Option<FrameAlignment>>; 2]) {
    let tall: Vec<_> = golden_frames(SIZE.0, SIZE.1).into_iter().collect();
    let wide = tall.iter().map(transposed).collect();
    let align = |k: usize, f: &dyn Fn(&FrameAlignment) -> FrameAlignment| {
        (k == 1).then(|| f(&golden_alignment()))
    };
    let tall_align = (0..4).map(|k| align(k, &|a| *a)).collect();
    let wide_align = (0..4).map(|k| align(k, &transposed_alignment)).collect();
    ([tall, wide], [tall_align, wide_align])
}

/// RGBA floats of a `w`×`h` result, transposed back.
fn untransposed(rgba: &[f32], (w, h): (u32, u32)) -> Vec<f32> {
    let mut out = vec![0.0; rgba.len()];
    for y in 0..h as usize {
        for x in 0..w as usize {
            let (src, dst) = ((y * w as usize + x) * 4, (x * h as usize + y) * 4);
            out[dst..dst + 4].copy_from_slice(&rgba[src..src + 4]);
        }
    }
    out
}

/// The share of channels that differ by more than 1/1000, and the largest
/// difference.
fn compare(tall: &[f32], wide: &[f32]) -> (f64, f32) {
    let diffs: Vec<f32> = tall.iter().zip(wide).map(|(a, b)| (a - b).abs()).collect();
    let off = diffs.iter().filter(|&&d| d > 1e-3).count() as f64 / diffs.len() as f64;
    (off, diffs.iter().copied().fold(0.0, f32::max))
}

fn result(ctx: &GpuContext, texture: Option<&wgpu::Texture>, size: (u32, u32)) -> Vec<f32> {
    let (bytes, w, h) = download_result(ctx, texture);
    assert_eq!((w, h), size);
    bytemuck::cast_slice(&bytes).to_vec()
}

fn pyramid(
    ctx: &Arc<GpuContext>,
    frames: &[DynamicImage],
    align: &[Option<FrameAlignment>],
) -> Vec<f32> {
    let info = StackInfo { total_frames: frames.len() as u32, is_linear: false };
    let mut stacker = PyramidStacker::new(ctx.clone(), PyramidConfig::default(), info);
    for (f, a) in frames.iter().zip(align) {
        stacker.accumulate(f, a.as_ref()).expect("accumulate");
    }
    stacker.finalize().expect("finalize");
    let size = (frames[0].width(), frames[0].height());
    result(ctx, stacker.result_texture(), size)
}

/// No smoothing: its sweeps run horizontal first, so they aren't symmetric.
fn depth(
    ctx: &Arc<GpuContext>,
    frames: &[DynamicImage],
    align: &[Option<FrameAlignment>],
) -> Vec<f32> {
    let info = StackInfo { total_frames: frames.len() as u32, is_linear: false };
    let config = DepthConfig { smoothing: 0.0, ..DepthConfig::default() };
    let mut stacker = DepthStacker::new(ctx.clone(), config, info);
    for (f, a) in frames.iter().zip(align) {
        stacker.accumulate(f, a.as_ref()).expect("accumulate");
    }
    stacker.end_pass_one().expect("end pass one");
    for (i, (f, a)) in frames.iter().zip(align).enumerate() {
        stacker.blend_frame(f, i as u32, a.as_ref()).expect("blend");
    }
    stacker.finalize().expect("finalize");
    let size = (frames[0].width(), frames[0].height());
    result(ctx, stacker.result_texture(), size)
}

#[test]
fn pyramid_through_the_ring_matches_the_frames_held_whole() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let ([tall, wide], [tall_align, wide_align]) = frames();
    let ring = pyramid(&ctx, &tall, &tall_align);
    let whole = untransposed(&pyramid(&ctx, &wide, &wide_align), (SIZE.1, SIZE.0));
    let (off, worst) = compare(&ring, &whole);
    assert!(off < 1e-3, "{:.4}% of channels differ, up to {worst}", off * 100.0);
}

#[test]
fn depth_through_the_ring_matches_the_frames_held_whole() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let ([tall, wide], [tall_align, wide_align]) = frames();
    let ring = depth(&ctx, &tall, &tall_align);
    let whole = untransposed(&depth(&ctx, &wide, &wide_align), (SIZE.1, SIZE.0));
    let (off, worst) = compare(&ring, &whole);
    assert!(off < 1e-3, "{:.4}% of channels differ, up to {worst}", off * 100.0);
}

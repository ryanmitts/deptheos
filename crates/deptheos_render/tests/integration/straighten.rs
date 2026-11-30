//! A straightened draw: a window of the canvas the drawn picture is
//! turned on, resampled once, the same however it is drawn.

use deptheos_dng::RenderParams;
use deptheos_gpu::GpuContext;
use deptheos_render::dng_render::{Constants, DngRenderPipeline};
use deptheos_render::reframe::{Rect, Size, Tilt};
use deptheos_render::{Adjustments, Color, OutputSpace, Vignette, resolve_adjusted};
use image::{DynamicImage, ImageBuffer, Rgb};

use crate::common::{download_rgba, upload};

/// Larger than one tile, and its part of the picture, both ways.
const SIZE: Size = Size { width: 2300, height: 1700 };

/// A smooth picture: a resample of it is close to its own formula.
fn smooth(x: f64, y: f64) -> [f64; 3] {
    let wave = |v: f64, period: f64| 0.5 + 0.35 * (v / period).sin();
    [wave(x, 40.0), wave(y, 55.0), wave(x + y, 70.0)]
}

fn picture(size: Size) -> ImageBuffer<Rgb<u16>, Vec<u16>> {
    let pixels = (0..size.width * size.height)
        .flat_map(|i| {
            let (x, y) = (f64::from(i % size.width) + 0.5, f64::from(i / size.width) + 0.5);
            smooth(x, y).map(|v| (v * 65_535.0).round() as u16)
        })
        .collect();
    ImageBuffer::from_raw(size.width, size.height, pixels).unwrap()
}

/// `window` straightened, as RGB.
fn straightened(
    ctx: &GpuContext,
    pipeline: &DngRenderPipeline,
    input: &wgpu::Texture,
    constants: Option<&Constants>,
    tilt: &Tilt,
    window: Rect,
) -> Vec<f32> {
    let width = window.width as usize;
    let mut out = vec![0.0; width * window.height as usize * 3];
    pipeline.render_straightened(ctx, input, constants, tilt, window, |place, texture| {
        let drawn = download_rgba(ctx, texture);
        let stride = texture.width() as usize * 4;
        for y in 0..place.height as usize {
            for x in 0..place.width as usize {
                let to = ((place.y as usize + y) * width + place.x as usize + x) * 3;
                out[to..to + 3].copy_from_slice(&drawn[y * stride + x * 4..][..3]);
            }
        }
    });
    out
}

/// Every pixel, the corners and the tiles' edges too, is the picture's
/// own formula at the stored point under it.
#[test]
fn each_pixel_is_the_picture_under_it() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let pipeline = DngRenderPipeline::new(&ctx);
    let input = upload(&ctx, &DynamicImage::ImageRgb16(picture(SIZE)));
    for angle in [-45.0, -8.0, 0.4, 20.0] {
        let tilt = Tilt::of(SIZE, angle);
        let window = tilt.largest();
        let out = straightened(&ctx, &pipeline, &input, None, &tilt, window);
        let mut worst = 0.0f64;
        for (i, rgb) in out.as_chunks::<3>().0.iter().enumerate() {
            let (x, y) = (i as u32 % window.width, i as u32 / window.width);
            let at = (f64::from(window.x + x) + 0.5, f64::from(window.y + y) + 0.5);
            let (sx, sy) = tilt.to_stored(at);
            for (got, want) in rgb.iter().zip(smooth(sx, sy)) {
                worst = worst.max((f64::from(*got) - want).abs());
            }
        }
        assert!(worst < 0.02, "{angle}: {worst}");
    }
}

/// Drawn a part at a time as it is resampled, or whole and then
/// resampled: the same to two 16-bit steps, with local tone and a
/// vignette.
#[test]
fn parts_draw_as_the_whole_then_resampled() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let pipeline = DngRenderPipeline::new(&ctx);
    let input = upload(&ctx, &DynamicImage::ImageRgb16(picture(SIZE)));
    let params = RenderParams { baseline_exposure: 0.2, ..RenderParams::srgb_identity() };
    let adjustments = Adjustments {
        highlights: -40.0,
        clarity: 30.0,
        vignette: Vignette { amount: -60.0, midpoint: 20.0 },
        ..Adjustments::NEUTRAL
    };
    let tilt = Tilt::of(SIZE, 17.0);
    let window = tilt.largest();
    for color in [Color::Linear(&params), Color::Standard(None)] {
        let constants =
            resolve_adjusted(color, &adjustments, OutputSpace::Srgb).straightened(&tilt, window);
        let parts = straightened(&ctx, &pipeline, &input, Some(&constants), &tilt, window);
        let whole = pipeline.render(&ctx, &input, &constants);
        let after = straightened(&ctx, &pipeline, &whole, None, &tilt, window);
        let worst = parts.iter().zip(&after).map(|(a, b)| (a - b).abs()).fold(0.0, f32::max);
        assert!(worst <= 2.0 / 65_535.0, "{}", worst * 65_535.0);
    }
}

/// The vignette turns with the crop: on an even gray its straightened
/// window mirrors onto itself both ways, its center untouched.
#[test]
fn a_straightened_vignette_is_centered_on_the_crop() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let pipeline = DngRenderPipeline::new(&ctx);
    let size = Size { width: 600, height: 400 };
    let gray = ImageBuffer::<Rgb<u16>, _>::from_pixel(600, 400, Rgb([30_000; 3]));
    let input = upload(&ctx, &DynamicImage::ImageRgb16(gray));
    let adjustments = Adjustments {
        vignette: Vignette { amount: -80.0, midpoint: 10.0 },
        ..Adjustments::NEUTRAL
    };
    let tilt = Tilt::of(size, 25.0);
    let canvas = tilt.canvas();
    // Off the picture's center.
    let window =
        Rect { x: canvas.width / 2 - 20, y: canvas.height / 2 - 60, width: 160, height: 100 };
    assert!(tilt.holds_crop(window));
    let constants = resolve_adjusted(Color::Standard(None), &adjustments, OutputSpace::Srgb)
        .straightened(&tilt, window);
    let out = straightened(&ctx, &pipeline, &input, Some(&constants), &tilt, window);
    let at = |x: u32, y: u32| out[((y * window.width + x) * 3) as usize];
    let (r, b) = (window.width - 1, window.height - 1);
    for (x, y) in [(0, 0), (10, 40), (70, 5), (30, 30)] {
        for other in [at(r - x, y), at(x, b - y), at(r - x, b - y)] {
            assert!((at(x, y) - other).abs() < 1e-3, "({x}, {y}): {} {other}", at(x, y));
        }
    }
    assert!((at(80, 50) - 30_000.0 / 65_535.0).abs() < 1e-3, "{}", at(80, 50));
    assert!(at(0, 0) < at(80, 50) - 0.05);
}

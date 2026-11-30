//! A straightened draw: a window of the canvas the drawn picture is
//! turned on, resampled once, the same however it is drawn.

use deptheos_dng::RenderParams;
use deptheos_gpu::GpuContext;
use deptheos_render::dng_render::{Constants, DngRenderPipeline, PreparedRender, Region, Source};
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

/// The whole canvas: the picture, black past its edges, the same drawn
/// into one texture and a tile at a time, whatever region is drawn.
#[test]
fn the_canvas_is_black_past_the_picture() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let pipeline = DngRenderPipeline::new(&ctx);
    let input = upload(&ctx, &DynamicImage::ImageRgb16(picture(SIZE)));
    let adjustments = Adjustments { contrast: 30.0, ..Adjustments::NEUTRAL };
    let constants = resolve_adjusted(Color::Standard(None), &adjustments, OutputSpace::Srgb);
    let prepared = PreparedRender::new(&ctx, &constants);
    for angle in [-45.0, 12.0] {
        let tilt = Tilt::of(SIZE, angle);
        let canvas = tilt.canvas();
        let all = Rect { x: 0, y: 0, width: canvas.width, height: canvas.height };
        // How far inside the picture a canvas pixel's center is.
        let depth = |x: u32, y: u32| {
            let (sx, sy) = tilt.to_stored((f64::from(x) + 0.5, f64::from(y) + 0.5));
            let (w, h) = (f64::from(SIZE.width), f64::from(SIZE.height));
            sx.min(sy).min(w - sx).min(h - sy)
        };
        let tiles = straightened(&ctx, &pipeline, &input, Some(&constants), &tilt, all);
        for (i, rgb) in tiles.as_chunks::<3>().0.iter().enumerate() {
            let (x, y) = (i as u32 % canvas.width, i as u32 / canvas.width);
            if depth(x, y) > 0.01 {
                assert!(rgb.iter().all(|&v| v > 0.01), "{angle}: ({x}, {y}) is {rgb:?}");
            } else if depth(x, y) < -0.01 {
                assert_eq!(*rgb, [0.0; 3], "{angle}: ({x}, {y})");
            }
        }
        for region in [
            Region::whole(canvas.width, canvas.height),
            Region { x: 517, y: 301, width: 1300, height: 1100 },
        ] {
            let output = DngRenderPipeline::create_output(&ctx, region.width, region.height);
            let source = Source::whole(&input);
            pipeline.draw_straightened(&ctx, &prepared, source, &tilt, region, None, &output);
            let drawn = download_rgba(&ctx, &output);
            let mut worst = 0.0f32;
            for y in 0..region.height {
                for x in 0..region.width {
                    // On the edge itself, rounding decides.
                    if depth(region.x + x, region.y + y).abs() < 0.01 {
                        continue;
                    }
                    let at = ((region.y + y) * canvas.width + region.x + x) as usize * 3;
                    let got = &drawn[(y * region.width + x) as usize * 4..][..3];
                    for (a, b) in got.iter().zip(&tiles[at..at + 3]) {
                        worst = worst.max((a - b).abs());
                    }
                }
            }
            assert!(worst <= 2.0 / 65_535.0, "{angle} {region:?}: {}", worst * 65_535.0);
        }
    }
}

/// A reduced draw straightened, its vignette placed on the canvas, is the
/// full-size canvas reduced.
#[test]
fn a_reduced_canvas_is_the_whole_one_reduced() {
    let Some(ctx) = GpuContext::new_or_skip() else { return };
    let pipeline = DngRenderPipeline::new(&ctx);
    let adjustments = Adjustments {
        vignette: Vignette { amount: -80.0, midpoint: 10.0 },
        ..Adjustments::NEUTRAL
    };
    let size = Size { width: 1200, height: 800 };
    let gray = |w, h| {
        let image = ImageBuffer::<Rgb<u16>, _>::from_pixel(w, h, Rgb([30_000; 3]));
        upload(&ctx, &DynamicImage::ImageRgb16(image))
    };
    // Unequal scales, as rounding a fitted size makes them.
    let (full, reduced) = (gray(1200, 800), gray(400, 200));
    for angle in [-30.0, 9.0] {
        let tilt = Tilt::of(size, angle);
        let (canvas, window) = (tilt.canvas(), tilt.largest());
        let all = Rect { x: 0, y: 0, width: canvas.width, height: canvas.height };
        let constants = resolve_adjusted(Color::Standard(None), &adjustments, OutputSpace::Srgb)
            .straightened(&tilt, window);
        let whole = straightened(&ctx, &pipeline, &full, Some(&constants), &tilt, all);
        let scaled = constants.scaled(400.0 / 1200.0, 200.0 / 800.0);
        let drawn = pipeline.render(&ctx, &reduced, &scaled);
        let out = [canvas.width / 3, canvas.height / 4];
        let texture = pipeline.straighten_reduced(&ctx, &drawn, &tilt, all, out);
        let small = download_rgba(&ctx, &texture);
        let per =
            |v: u32, from: u32, to: u32| (f64::from(v) + 0.5) * f64::from(from) / f64::from(to);
        let mut compared = 0;
        for y in 0..out[1] {
            for x in 0..out[0] {
                let at = (per(x, canvas.width, out[0]), per(y, canvas.height, out[1]));
                let (sx, sy) = tilt.to_stored(at);
                if sx < 12.0 || sy < 12.0 || sx > 1188.0 || sy > 788.0 {
                    continue;
                }
                let under = (at.1 as u32 * canvas.width + at.0 as u32) as usize * 3;
                let got = small[((y * texture.width() + x) * 4) as usize];
                let off = (got - whole[under]).abs();
                assert!(off < 4e-3, "{angle}: ({x}, {y}) is off by {off}");
                compared += 1;
            }
        }
        assert!(compared > 10_000, "{compared}");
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

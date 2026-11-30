//! A reframed export: its 16-bit pixels are the window of the same render
//! drawn whole, flipped and turned.

use deptheos_app::reframe::{Flip, Rect, Reframe, Size, Turn};
use deptheos_app::{Adjustments, Look, OutputSpace, SaveOptions};
use deptheos_gpu::GpuContext;

#[test]
fn a_reframed_export_is_the_window_of_the_whole() {
    if GpuContext::new_or_skip().is_none() {
        return;
    }
    let engine = deptheos_app::test_support::engine().unwrap();
    let (w, h): (u32, u32) = (97, 61);
    let pixels = (0..w * h * 3).map(|i| (i.wrapping_mul(2_654_435_761) >> 16) as u16).collect();
    let stack = deptheos_app::CompletedStack::srgb(w, h, pixels, Vec::new());
    let picture = Size { width: w, height: h };
    let dir = tempfile::tempdir().unwrap();
    let neutral = Adjustments::NEUTRAL;
    let draw = |reframe: Reframe, name: &str| {
        let path = dir.path().join(name);
        let look = Look::redrawn(&stack, &neutral, reframe, OutputSpace::StackProfile);
        engine.save(look, &path, SaveOptions::default()).unwrap();
        image::open(&path).unwrap().into_rgb16()
    };
    let whole = draw(Reframe::NONE, "whole.tif");
    let crop = Rect { x: 13, y: 7, width: 41, height: 29 };
    for (flip, turn) in [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)] {
        let reframe = Reframe { angle: 0.0, crop: Some(crop), flip, turn };
        let framed = draw(reframe, "framed.tif");
        let size = reframe.output_size(picture).unwrap();
        assert_eq!(framed.dimensions(), (size.width, size.height));
        let cut = reframe.cut(picture).unwrap().expect("no angle");
        let expected = cut.of(whole.as_raw(), 3);
        assert!(framed.as_raw() == &expected, "{reframe:?}");
    }
}

/// With a vignette, centered on the crop: a reframed export is the crop
/// exported as a picture of its own, then flipped and turned.
#[test]
fn a_reframed_vignette_is_the_crops_own() {
    if GpuContext::new_or_skip().is_none() {
        return;
    }
    let engine = deptheos_app::test_support::engine().unwrap();
    let (w, h): (u32, u32) = (97, 61);
    let pixels: Vec<u16> = (0..w * h * 3)
        .map(|i| 9000 + ((i.wrapping_mul(2_654_435_761) >> 16) % 40_000) as u16)
        .collect();
    let crop = Rect { x: 13, y: 7, width: 41, height: 29 };
    let cut: Vec<u16> = (crop.y..crop.y + crop.height)
        .flat_map(|y| {
            let start = ((y * w + crop.x) * 3) as usize;
            pixels[start..start + crop.width as usize * 3].iter().copied()
        })
        .collect();
    let stack = deptheos_app::CompletedStack::srgb(w, h, pixels, Vec::new());
    let alone = deptheos_app::CompletedStack::srgb(crop.width, crop.height, cut, Vec::new());
    let vignette = deptheos_app::Vignette { amount: -80.0, midpoint: 10.0 };
    let adjustments = Adjustments { vignette, ..Adjustments::NEUTRAL };
    let dir = tempfile::tempdir().unwrap();
    let draw = |stack, reframe: Reframe, name: &str| {
        let path = dir.path().join(name);
        let look = Look::redrawn(stack, &adjustments, reframe, OutputSpace::StackProfile);
        engine.save(look, &path, SaveOptions::default()).unwrap();
        image::open(&path).unwrap().into_rgb16()
    };
    let own = draw(&alone, Reframe::NONE, "alone.tif");
    let size = Size { width: crop.width, height: crop.height };
    for (flip, turn) in [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)] {
        let reframe = Reframe { angle: 0.0, crop: Some(crop), flip, turn };
        let framed = draw(&stack, reframe, "framed.tif");
        let expected = reframe.turning(size).of(own.as_raw(), 3);
        assert!(framed.as_raw() == &expected, "{flip:?} {turn:?}");
    }
}

/// A straightened export is the window of its canvas, flipped and turned,
/// each pixel the picture's at the stored point under it: no corner is
/// empty. An unadjusted 16-bit stack keeps its values between 8-bit steps.
#[test]
fn a_straightened_export_is_the_picture_at_its_angle() {
    if GpuContext::new_or_skip().is_none() {
        return;
    }
    let engine = deptheos_app::test_support::engine().unwrap();
    let picture = Size { width: 211, height: 143 };
    let at =
        |x: f64, y: f64| [12_000.0 + 150.0 * x, 20_000.0 + 120.0 * y, 30_000.0 + 40.0 * (x + y)];
    let pixels = (0..picture.width * picture.height)
        .flat_map(|i| {
            let (x, y) = (i % picture.width, i / picture.width);
            at(f64::from(x) + 0.5, f64::from(y) + 0.5).map(|v| v.round() as u16)
        })
        .collect();
    let stack = deptheos_app::CompletedStack::srgb(picture.width, picture.height, pixels, vec![]);
    let saved = |reframe| deptheos_app::library::adjustments::RenderAdjustments {
        adjustments: Adjustments::NEUTRAL,
        reframe,
    };
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("straightened.tif");
    let turns = [Turn::None, Turn::Quarter, Turn::Half, Turn::ThreeQuarters];
    for (flip, turn) in
        [Flip::None, Flip::Horizontal].into_iter().flat_map(|f| turns.map(|t| (f, t)))
    {
        for angle in [-31.0, 4.5] {
            let whole = Reframe { angle, crop: None, flip, turn };
            let w = whole.window(picture).unwrap();
            let crop = Rect { x: w.x + 3, y: w.y, width: w.width - 9, height: w.height - 20 };
            for reframe in [whole, Reframe { crop: Some(crop), ..whole }] {
                let saved = saved(reframe);
                engine.save(Look::saved(&stack, &saved), &path, SaveOptions::default()).unwrap();
                let out = image::open(&path).unwrap();
                let out = out.into_rgb16();
                let size = reframe.output_size(picture).unwrap();
                assert_eq!(out.dimensions(), (size.width, size.height));
                for (x, y, px) in out.enumerate_pixels() {
                    let p = (f64::from(x) + 0.5, f64::from(y) + 0.5);
                    let (sx, sy) = reframe.to_stored(picture, p).unwrap();
                    // At the picture's own edge the sampler leans on its
                    // last pixels.
                    let inside = sx.min(sy) >= 3.0
                        && sx <= f64::from(picture.width) - 3.0
                        && sy <= f64::from(picture.height) - 3.0;
                    let bound = if inside { 150.0 } else { 600.0 };
                    for (got, want) in px.0.into_iter().zip(at(sx, sy)) {
                        let off = (f64::from(got) - want).abs();
                        assert!(off <= bound, "{reframe:?} ({x}, {y}): {got}, not {want}");
                    }
                }
            }
        }
    }
}

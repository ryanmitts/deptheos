//! A straightened hand-off: the same picture as its export, turned and
//! flipped every way, below full size when memory is short, and what stays
//! unstraightened beside it.

use deptheos_core::io;
use deptheos_render::reframe::{Flip, Turn};
use deptheos_render::{Adjustments, OutputSpace, Vignette};

use super::*;
use crate::engine::present::{CpuImage, display_rgb16};
use crate::library::adjustments::RenderAdjustments;
use crate::runs::session::StackColor;
use crate::{CompletedStack, Look, SaveOptions};

/// Wider than a band of a display, and than a tile of a resample.
const PICTURE: Size = Size { width: 1500, height: 900 };

/// How far a channel of the settled picture may be from its export's, in
/// 8-bit codes: both round the same 16-bit resample, drawn whole or in
/// parts, which are two 16-bit steps apart at most.
const EXPORT_APART: u8 = 1;

fn scene() -> Vec<u16> {
    let wave = |v: f64, period: f64| ((0.5 + 0.4 * (v / period).sin()) * 65_535.0) as u16;
    let (w, h) = (PICTURE.width, PICTURE.height);
    let mut pixels = Vec::with_capacity((w * h * 3) as usize);
    for (y, x) in (0..h).flat_map(|y| (0..w).map(move |x| (f64::from(y), f64::from(x)))) {
        pixels.extend([wave(x, 30.0), wave(y, 41.0), wave(x + y, 57.0)]);
    }
    pixels
}

fn standard(profile: Option<io::IccProfile>) -> CompletedStack {
    let mut stack =
        CompletedStack::srgb(PICTURE.width, PICTURE.height, scene(), vec!["a.tif".into()]);
    let StackColor::Srgb { profile: held, .. } = &mut stack.color else { panic!("standard") };
    *held = profile;
    stack
}

fn every() -> impl Iterator<Item = (Flip, Turn)> {
    let turns = [Turn::None, Turn::Quarter, Turn::Half, Turn::ThreeQuarters];
    [Flip::None, Flip::Horizontal].into_iter().flat_map(move |f| turns.map(move |t| (f, t)))
}

/// `crop` of `image`, as display pixels.
fn cut(image: &CpuImage, crop: Rect) -> Vec<u8> {
    (crop.y..crop.y + crop.height)
        .flat_map(|y| {
            let at = ((y * image.width + crop.x) * 4) as usize;
            image.pixels[at..at + crop.width as usize * 4].to_vec()
        })
        .collect()
}

/// The result's window on the settled picture is the export's 16-bit
/// pixels as displayed, within [`EXPORT_APART`], every way turned: adjusted
/// with a vignette, unadjusted, and unadjusted in a wide space, whose
/// export keeps its values and its profile.
#[test]
fn the_settled_picture_is_the_export() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("out.tif");
    let adobe = io::IccProfile::adobe_rgb_compatible();
    let vignetted = Adjustments {
        exposure: 0.4,
        clarity: 20.0,
        vignette: Vignette { amount: -60.0, midpoint: 20.0 },
        ..Adjustments::NEUTRAL
    };
    let crop = Some(Rect { x: 500, y: 420, width: 601, height: 333 });
    for (profile, adjustments, crop) in [
        (None, vignetted, crop),
        (None, Adjustments::NEUTRAL, None),
        (Some(adobe.clone()), Adjustments::NEUTRAL, crop),
    ] {
        let stack = standard(profile.clone());
        for (flip, turn) in every() {
            let reframe = Reframe { angle: 11.5, crop, flip, turn };
            let saved = RenderAdjustments { adjustments: adjustments.clone(), reframe };
            let look = Look::saved(&stack, &saved);
            engine.save(look, &path, SaveOptions::default()).unwrap();
            let exported = image::open(&path).unwrap();
            assert_eq!(exported.color(), image::ColorType::Rgb16, "16 bits kept");
            let exported = exported.into_rgb16();
            if profile.is_some() {
                let bytes = std::fs::read(&path).unwrap();
                let icc = adobe.bytes();
                assert!(bytes.windows(icc.len()).any(|w| w == icc), "the profile is in the file");
            }
            let framing = Framing::of(PICTURE, reframe, Pane::Result);
            let shown = engine.present_display(&stack, &saved).unwrap();
            let held = framing.held().size();
            assert_eq!((shown.width(), shown.height()), (held.width, held.height));
            let window = framing.window().unwrap();
            assert_eq!(exported.dimensions(), (window.width, window.height), "{reframe:?}");
            let got = cut(&shown.levels[0].assemble(), window);
            let to = crate::engine::present::conversion(
                profile.as_ref(),
                crate::engine::present::display_space(),
            );
            let mut want = vec![0; got.len()];
            display_rgb16(exported.as_raw(), &mut want, to.convert.as_ref());
            let apart = got.iter().zip(&want).map(|(a, b)| a.abs_diff(*b)).max().unwrap();
            assert!(apart <= EXPORT_APART, "{reframe:?}: {apart} codes apart");
        }
    }
}

/// Short of memory, the display has the same levels but the full-size one.
#[test]
fn a_display_that_does_not_fit_is_handed_over_below_full_size() {
    let Some(engine) = crate::test_support::engine() else { return };
    let stack = standard(None);
    let texture = {
        let look = Look::redrawn(&stack, &Adjustments::NEUTRAL, Reframe::NONE, OutputSpace::Srgb);
        let constants = look.constants().unwrap();
        let (w, h) = (PICTURE.width, PICTURE.height);
        let input = engine.upload_for(&constants, &stack.pixels, w, h).unwrap();
        engine.color().render(engine.gpu(), &input, &constants)
    };
    let reframe = Reframe { angle: -20.0, turn: Turn::Quarter, ..Reframe::NONE };
    let all = canvas(reframe, PICTURE);
    let draw = |limit| present(&engine, &texture, &ToDisplay::SRGB, reframe, all, limit).unwrap();
    let (whole, short) = (draw(None), draw(Some(1 << 20)));
    assert_eq!((whole.first_level, short.first_level), (0, 1));
    assert_eq!((whole.width(), whole.height()), (short.width(), short.height()));
    assert_eq!(whole.levels.len(), short.levels.len() + 1);
    for (a, b) in whole.levels[1..].iter().zip(&short.levels) {
        assert!(a.assemble().pixels == b.assemble().pixels);
    }
    let size = Size { width: 1000, height: 600 };
    assert!(keeps_full(size, Some(3_200_000)) && !keeps_full(size, Some(3_199_999)));

    // Canceled, it is an error and no picture.
    let canceled = Cancel::root();
    canceled.cancel();
    let to = ToDisplay::SRGB;
    let stopped = present_until(&engine, &texture, &to, reframe, all, None, &canceled);
    assert!(matches!(stopped, Err(Error::Core(deptheos_core::CoreError::Canceled))));
}

/// Beside what it is compared with, the result is turned and flipped but
/// not straightened; a crop that doesn't fit drops the angle with it.
#[test]
fn a_compared_result_is_not_straightened() {
    let Some(engine) = crate::test_support::engine() else { return };
    let stack = standard(None);
    let reframe = Reframe { angle: 8.0, turn: Turn::Quarter, ..Reframe::NONE };
    let saved = RenderAdjustments { adjustments: Adjustments::NEUTRAL, reframe };
    let compared = engine.present_compared(&stack, &saved, &stack.pixels).unwrap();
    let upright = RenderAdjustments { reframe: reframe.oriented(), ..saved.clone() };
    let want = engine.present_display(&stack, &upright).unwrap();
    assert_eq!((compared.width(), compared.height()), (PICTURE.height, PICTURE.width));
    assert!(compared.levels[0].assemble().pixels == want.levels[0].assemble().pixels);
    let outside = Some(Rect { x: 0, y: 0, width: 900, height: 900 });
    let damaged = RenderAdjustments { reframe: Reframe { crop: outside, ..reframe }, ..saved };
    let shown = engine.present_display(&stack, &damaged).unwrap();
    assert!(shown.levels[0].assemble().pixels == want.levels[0].assemble().pixels);
}

/// The thumbnail of an unadjusted straightened render is its window, with
/// no empty corner.
#[test]
fn an_unadjusted_thumbnail_is_the_straightened_window() {
    let Some(engine) = crate::test_support::engine() else { return };
    let stack = standard(None);
    let generation = crate::engine::generation::Generation::ON_DISK;
    for (flip, turn) in every() {
        let reframe = Reframe { angle: 30.0, crop: None, flip, turn };
        let value = RenderAdjustments { adjustments: Adjustments::NEUTRAL, reframe };
        let drawn = crate::library::thumbnails::rewrite::draw(
            &engine,
            &stack,
            &stack.pixels,
            &value,
            generation,
        );
        let thumbnail = drawn.unwrap().unwrap();
        let size = reframe.output_size(PICTURE).unwrap();
        assert_eq!(thumbnail.width().max(thumbnail.height()), 512);
        assert_eq!(thumbnail.width() > thumbnail.height(), size.width > size.height);
        assert!(thumbnail.pixels().all(|p| p.0.iter().all(|&v| v > 10)), "{reframe:?}");
        // Its middle is the picture's, mapped back.
        let (tw, th) = thumbnail.dimensions();
        let per = f64::from(size.width) / f64::from(tw);
        let at = (f64::from(tw / 2) + 0.5, f64::from(th / 2) + 0.5);
        let (sx, sy) = reframe.to_stored(PICTURE, (at.0 * per, at.1 * per)).unwrap();
        let stored = ((sy as u32 * PICTURE.width + sx as u32) * 3) as usize;
        for c in 0..3 {
            let want = io::u16_to_u8(stack.pixels[stored + c]);
            let got = thumbnail.get_pixel(tw / 2, th / 2).0[c];
            assert!(got.abs_diff(want) <= 16, "{reframe:?}: {got} {want}");
        }
    }
}

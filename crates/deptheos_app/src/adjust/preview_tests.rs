//! The drag preview against the picture it settles on (ADR-138): a region
//! is that window of the full draw bit for bit, a fit tick keeps the level
//! of the settled picture at that zoom, the vignette stays where the full
//! draw puts it, and a tick reuses its slot. Both kinds of stack.

use std::path::Path;

use deptheos_render::reframe::Rect;
use deptheos_render::{Adjustments, Draw, Reframe, Sharpening, Vignette, WhiteBalance};

use super::*;
use crate::adjust::histogram::{Counted, Histogram};
use crate::adjust::preview::{Draft, FlatPicture, FlatSlot, HOT_FIT_LONG, Shown, read_flat};
use crate::engine::present::{display_pixel, rgb_of_display};
use crate::runs::session::StackColor;

const SIZE: [u32; 2] = [900, 600];

/// A fine-detail scene: dark lines a pixel or two wide every 7 on a bright
/// gradient, over noise, as pcb's pads and lettering are.
fn scene([w, h]: [u32; 2]) -> Vec<u16> {
    let mut pixels = Vec::with_capacity((w * h * 3) as usize);
    for y in 0..h {
        for x in 0..w {
            let line = x % 7 < 1 + (y / 150) % 2 || y % 11 == 0;
            let base = 0.25 + 0.6 * x as f32 / w as f32;
            for c in 0..3u32 {
                let noise = ((x * 7 + y * 13 + c * 5).wrapping_mul(2_654_435_761) >> 22) as f32;
                let v = if line { 0.04 } else { base * (0.9 + 0.1 * c as f32) };
                pixels.push(((v + (noise / 1024.0 - 0.5) * 0.03).clamp(0.0, 1.0) * 65535.0) as u16);
            }
        }
    }
    pixels
}

fn standard(pixels: Vec<u16>) -> CompletedStack {
    CompletedStack::srgb(SIZE[0], SIZE[1], pixels, Vec::new())
}

/// A linear stack of one synthetic DNG of `pixels`, with its color science.
fn linear(dir: &Path, pixels: Vec<u16>) -> CompletedStack {
    use deptheos_dng::test_dng::{Layout, TestDng};
    let [w, h] = SIZE;
    let dng = TestDng {
        width: w,
        height: h,
        cfa: false,
        big_endian: false,
        layout: Layout::Strips { rows: 16 },
        black: [0; 3],
        white: [65535; 3],
        active: [0, 0, h, w],
        crop: [0, 0, w, h],
    };
    let path = dir.join("scene.dng");
    dng.write(&path, &pixels);
    let (image, metadata) = crate::decode_linear_with_metadata(&path, Default::default()).unwrap();
    let render_params = metadata.render_params().unwrap();
    CompletedStack {
        color: StackColor::Linear { metadata, render_params },
        ..CompletedStack::srgb(w, h, image.to_rgb16().into_raw(), vec![path])
    }
}

/// Both kinds of the scene.
fn stacks(dir: &Path, pixels: Vec<u16>) -> [(&'static str, CompletedStack); 2] {
    [("standard", standard(pixels.clone())), ("linear", linear(dir, pixels))]
}

fn constants(stack: &CompletedStack, adjustments: &Adjustments, reframe: Reframe) -> Constants {
    match Look::adjusting(stack, adjustments, reframe).resolve() {
        Draw::Rendered(constants) => *constants,
        Draw::Stored { .. } => panic!("Adjust draws on the GPU"),
    }
}

/// The settled full picture, as the viewer reads it back.
fn full(engine: &Engine, copies: &mut GpuCopies, constants: &Constants) -> FlatPicture {
    let texture = copies.draw_full(engine, constants);
    let whole = Region::whole(SIZE[0], SIZE[1]);
    read_flat(engine.gpu(), &texture, SIZE, whole, constants.output(), &FlatSlot::default())
        .unwrap()
}

/// `picture`'s window `r`, row by row.
fn window(picture: &FlatPicture, r: Region) -> Vec<u8> {
    let row = picture.width as usize * 4;
    (r.y..r.y + r.height)
        .flat_map(|y| {
            let at = y as usize * row + r.x as usize * 4;
            picture.pixels[at..at + r.width as usize * 4].to_vec()
        })
        .collect()
}

/// `picture` as the mean of the display values each pixel of a `size`
/// copy covers, as the viewer's levels shrink it: red, green and blue.
fn shrunk(picture: &FlatPicture, [w, h]: [u32; 2]) -> Vec<[f64; 3]> {
    let (sx, sy) = (picture.width as f64 / w as f64, picture.height as f64 / h as f64);
    let mut out = vec![[0.0; 3]; (w * h) as usize];
    for (i, o) in out.iter_mut().enumerate() {
        let (gx, gy) = ((i as u32 % w) as f64, (i as u32 / w) as f64);
        let (mut sum, mut area) = ([0.0; 3], 0.0);
        let (x0, x1, y0, y1) = (gx * sx, (gx + 1.0) * sx, gy * sy, (gy + 1.0) * sy);
        for y in y0.floor() as u32..(y1.ceil() as u32).min(picture.height) {
            let hy = (y1.min(f64::from(y) + 1.0) - y0.max(f64::from(y))).max(0.0);
            for x in x0.floor() as u32..(x1.ceil() as u32).min(picture.width) {
                let wx = (x1.min(f64::from(x) + 1.0) - x0.max(f64::from(x))).max(0.0);
                let p = &picture.pixels[((y * picture.width + x) * 4) as usize..][..4];
                for (c, i) in [2, 1, 0].into_iter().enumerate() {
                    sum[c] += f64::from(p[i]) * wx * hy;
                }
                area += wx * hy;
            }
        }
        *o = sum.map(|s| s / area);
    }
    out
}

/// The mean and the largest of how far `a`'s and `b`'s values are apart,
/// and the mean signed difference, in 8-bit codes.
fn apart(a: &[[f64; 3]], b: &FlatPicture) -> (f64, f64, f64) {
    let b: Vec<[f64; 3]> = b
        .pixels
        .as_chunks::<4>()
        .0
        .iter()
        .map(|p| [f64::from(p[2]), f64::from(p[1]), f64::from(p[0])])
        .collect();
    assert_eq!(a.len(), b.len());
    let pairs = a.iter().zip(&b).flat_map(|(x, y)| (0..3).map(move |c| y[c] - x[c]));
    let (mut abs, mut worst, mut signed, mut n) = (0.0, 0.0f64, 0.0, 0.0);
    for d in pairs {
        abs += d.abs();
        worst = worst.max(d.abs());
        signed += d;
        n += 1.0;
    }
    (abs / n, worst, signed / n)
}

/// Every slider that reads neighbors, a vignette and a crop off center.
fn every_slider() -> (Adjustments, Reframe) {
    let adjustments = Adjustments {
        exposure: 0.4,
        contrast: 20.0,
        highlights: -40.0,
        shadows: 50.0,
        clarity: 30.0,
        texture: 40.0,
        sharpening: Sharpening { amount: 60.0, ..Sharpening::NONE },
        saturation: 15.0,
        vignette: Vignette { amount: -60.0, midpoint: 40.0 },
        ..Adjustments::NEUTRAL
    };
    let crop = Rect { x: 120, y: 40, width: 500, height: 400 };
    (adjustments, Reframe { crop: Some(crop), ..Reframe::NONE })
}

#[test]
fn a_region_tick_is_that_window_of_the_full_picture() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, reframe) = every_slider();
    let visible = Region { x: 200, y: 100, width: 300, height: 250 };
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let constants = constants(&stack, &adjustments, reframe);
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let slot = FlatSlot::default();
        let shown = Shown { zoom: 1.0, visible };
        let before = copies.draw_preview(&engine, &constants, shown, Draft::Tick, &slot).unwrap();
        let settled = full(&engine, &mut copies, &constants);
        let after = copies.draw_preview(&engine, &constants, shown, Draft::Settled, &slot).unwrap();
        assert_eq!((before.covers, before.width, before.height), (visible, 300, 250), "{kind}");
        let expected = window(&settled, visible);
        assert!(before.pixels == expected, "{kind}: a tick before the full draw");
        assert!(after.pixels == expected, "{kind}: settled, after it");
    }
}

/// A fit tick on the fine-detail scene keeps the settled picture's level
/// at that zoom: the picture drawn whole, its display values shrunk to the
/// size shown. Texture and Sharpening are left out of the tick.
#[test]
fn a_fit_tick_keeps_the_settled_level() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, _) = every_slider();
    let fine = Adjustments { texture: 0.0, sharpening: Sharpening::NONE, ..adjustments.clone() };
    let shown = Shown { zoom: 0.25, visible: Region::whole(SIZE[0], SIZE[1]) };
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let slot = FlatSlot::default();
        let with = constants(&stack, &adjustments, Reframe::NONE);
        let without = constants(&stack, &fine, Reframe::NONE);
        let tick = copies.draw_preview(&engine, &with, shown, Draft::Tick, &slot).unwrap();
        let plain = copies.draw_preview(&engine, &without, shown, Draft::Tick, &slot).unwrap();
        assert_eq!([tick.width, tick.height], [225, 150], "{kind}");
        assert!(tick.pixels == plain.pixels, "{kind}: Texture and Sharpening are left out");
        assert!(copies.is_settled(&without, shown), "{kind}: a first tick makes its planes");
        let settled = shrunk(&full(&engine, &mut copies, &without), [225, 150]);
        assert!(copies.is_settled(&without, shown), "{kind}: the full draw made its planes");
        let brighter = Adjustments { exposure: 1.0, ..fine.clone() };
        let brighter = constants(&stack, &brighter, Reframe::NONE);
        assert!(copies.is_settled(&brighter, shown), "{kind}: exposure keeps them");
        let white = match stack.color {
            StackColor::Linear { .. } => WhiteBalance::Kelvin { temperature: 4000.0, tint: 0.0 },
            StackColor::Srgb { .. } => WhiteBalance::Relative { temperature: 40.0, tint: 0.0 },
        };
        let warmer =
            constants(&stack, &Adjustments { white_balance: white, ..fine.clone() }, Reframe::NONE);
        assert!(!copies.is_settled(&warmer, shown), "{kind}: a white makes them anew");
        let (mean, worst, level) = apart(&settled, &tick);
        eprintln!(
            "{kind}: {mean:.2} codes apart on average, {worst:.0} at most, level {level:+.2}"
        );
        assert!(mean <= TICK_MEAN && level.abs() <= TICK_LEVEL, "{kind}: {mean:.2}, {level:+.2}");
    }
}

/// How far a fit tick may be from the settled picture at its zoom on the
/// fine-detail scene (a 4:1 reduction of lines a pixel or two wide), in
/// 8-bit codes: on average, and in mean level. Measured: 3.5 and 3.6 on
/// average, levels -0.5 (standard) and +2.4 (linear).
const TICK_MEAN: f64 = 4.0;
const TICK_LEVEL: f64 = 3.0;

/// The vignette on a plain gray picture: a fit tick puts it where the full
/// draw does, on the crop scaled to the copy's pixels.
#[test]
fn a_fit_tick_keeps_the_vignette_in_place() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let gray = vec![30_000u16; (SIZE[0] * SIZE[1] * 3) as usize];
    let adjustments = Adjustments {
        vignette: Vignette { amount: -80.0, midpoint: 30.0 },
        ..Adjustments::NEUTRAL
    };
    let crop = Rect { x: 40, y: 200, width: 400, height: 300 };
    let reframe = Reframe { crop: Some(crop), ..Reframe::NONE };
    let shown = Shown { zoom: 0.25, visible: Region::whole(SIZE[0], SIZE[1]) };
    for (kind, stack) in stacks(dir.path(), gray) {
        let constants = constants(&stack, &adjustments, reframe);
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let tick =
            copies.draw_preview(&engine, &constants, shown, Draft::Tick, &FlatSlot::default());
        let settled = shrunk(&full(&engine, &mut copies, &constants), [225, 150]);
        let (mean, worst, _) = apart(&settled, &tick.unwrap());
        eprintln!("{kind}: vignette {mean:.2} codes apart on average, {worst:.0} at most");
        assert!(worst <= VIGNETTE_WORST, "{kind}: {worst} codes apart");
    }
}

/// How far a fit tick's vignette may be from the full draw's, shrunk, in
/// 8-bit codes at any pixel.
const VIGNETTE_WORST: f64 = 2.0;

/// Ticks whose pictures are handed back draw into the same two buffers.
#[test]
fn a_tick_reuses_its_slot() {
    let Some(engine) = crate::test_support::engine() else { return };
    let stack = standard(scene(SIZE));
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let slot = FlatSlot::default();
    let mut on_screen: Option<FlatPicture> = None;
    for (i, zoom) in [0.25, 1.0].into_iter().cycle().take(12).enumerate() {
        let adjustments = Adjustments { exposure: i as f64 * 0.1, ..Adjustments::NEUTRAL };
        let constants = constants(&stack, &adjustments, Reframe::NONE);
        let visible = Region { x: 0, y: 0, width: 225, height: 150 };
        let shown = Shown { zoom, visible };
        let picture = copies.draw_preview(&engine, &constants, shown, Draft::Tick, &slot).unwrap();
        if let Some(replaced) = on_screen.replace(picture) {
            slot.give_back(replaced);
        }
    }
    assert_eq!(slot.allocations(), 2, "the one on screen and the one being drawn");
    let held = copies.memory().fit;
    assert!(held > 0 && held <= RenderMemory::of(SIZE[0], SIZE[1], 8).fit, "{held}");
}

/// At neutral a linear stack's region tick is what the viewer shows
/// today for that window: its unadjusted render.
#[test]
fn a_neutral_region_tick_draws_as_unadjusted() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let stack = linear(dir.path(), scene(SIZE));
    let shown_constants = match Look::shown(&stack, &Adjustments::NEUTRAL).resolve() {
        Draw::Rendered(constants) => constants,
        Draw::Stored { .. } => panic!("a linear stack draws on the GPU"),
    };
    let input = engine.upload_for(&shown_constants, &stack.pixels, SIZE[0], SIZE[1]).unwrap();
    let shown_texture = engine.color().render(engine.gpu(), &input, &shown_constants);
    let whole = Region::whole(SIZE[0], SIZE[1]);
    let slot = FlatSlot::default();
    let shown = read_flat(engine.gpu(), &shown_texture, SIZE, whole, OutputSpace::Srgb, &slot);
    let constants = constants(&stack, &Adjustments::NEUTRAL, Reframe::NONE);
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let visible = Region { x: 50, y: 60, width: 400, height: 300 };
    let tick = copies
        .draw_preview(&engine, &constants, Shown { zoom: 2.0, visible }, Draft::Tick, &slot)
        .unwrap();
    assert!(tick.pixels == window(&shown.unwrap(), visible));
}

/// Ticks and the settle at 45 MP on a synthetic standard stack, median
/// and 95th percentile: `cargo test --release -p deptheos_app --lib
/// preview_times -- --ignored --nocapture`.
#[test]
#[ignore = "a timing at 45 MP"]
fn preview_times_at_45mp() {
    use std::time::Instant;
    let Some(engine) = crate::test_support::engine() else { return };
    let [w, h] = [8256u32, 5504];
    let stack = CompletedStack::srgb(w, h, scene([w, h]), Vec::new());
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let slot = FlatSlot::default();
    let wait = |engine: &Engine| {
        let _ = engine.gpu().device.poll(wgpu::PollType::wait_indefinitely());
    };
    let stats = |ms: &mut Vec<f64>| {
        ms.sort_by(f64::total_cmp);
        let at = |q: f64| ms[((ms.len() - 1) as f64 * q).round() as usize];
        format!("{:.1} / {:.1} ms", at(0.5), at(0.95))
    };
    let local =
        Adjustments { shadows: 40.0, highlights: -30.0, clarity: 25.0, ..Adjustments::NEUTRAL };
    let fine = Adjustments {
        texture: 30.0,
        sharpening: Sharpening { amount: 50.0, ..Sharpening::NONE },
        ..local.clone()
    };
    let fit = Shown { zoom: 2048.0 / w as f32, visible: Region::whole(w, h) };
    let region =
        Shown { zoom: 1.0, visible: Region { x: 2800, y: 1900, width: 2560, height: 1600 } };
    let cases = [
        ("fit, per pixel", fit, Adjustments::NEUTRAL),
        ("fit, Highlights Shadows Clarity", fit, local.clone()),
        ("100%, per pixel", region, Adjustments::NEUTRAL),
        ("100%, Highlights Shadows Clarity", region, local.clone()),
        ("100%, with Texture and Sharpening", region, fine.clone()),
    ];
    for (name, shown, base) in cases {
        let start = Instant::now();
        let first = constants(&stack, &base, Reframe::NONE);
        copies
            .draw_preview(&engine, &first, shown, Draft::Settled, &slot)
            .map(|p| slot.give_back(p))
            .unwrap();
        wait(&engine);
        let made = start.elapsed().as_secs_f64() * 1e3;
        let mut ms = Vec::new();
        for i in 0..30 {
            let adjustments = Adjustments { exposure: 0.01 * i as f64, ..base.clone() };
            let constants = constants(&stack, &adjustments, Reframe::NONE);
            let start = Instant::now();
            let picture =
                copies.draw_preview(&engine, &constants, shown, Draft::Tick, &slot).unwrap();
            ms.push(start.elapsed().as_secs_f64() * 1e3);
            slot.give_back(picture);
        }
        eprintln!("{name}: tick {} (first, making its planes: {made:.0} ms)", stats(&mut ms));
    }
    for (name, base) in [("per pixel", Adjustments::NEUTRAL), ("local tone", local.clone())] {
        let mut ms = Vec::new();
        for i in 0..30 {
            let adjustments = Adjustments { exposure: 0.01 * i as f64, ..base.clone() };
            let constants = constants(&stack, &adjustments, Reframe::NONE);
            let start = Instant::now();
            copies.histogram(&engine, &constants, None, Draft::Tick).unwrap();
            ms.push(start.elapsed().as_secs_f64() * 1e3);
        }
        eprintln!("histogram, {name}: tick {}", stats(&mut ms));
    }
    for (name, adjustments) in [("per pixel", Adjustments::NEUTRAL), ("local tone", fine)] {
        let constants =
            constants(&stack, &Adjustments { exposure: 0.3, ..adjustments }, Reframe::NONE);
        let texture = copies.draw_full(&engine, &constants);
        let mut ms = Vec::new();
        for _ in 0..10 {
            let start = Instant::now();
            crate::adjust::histogram::clipping(&engine, &texture, None, None).unwrap();
            ms.push(start.elapsed().as_secs_f64() * 1e3);
        }
        eprintln!("settled clipping, {name}: {}", stats(&mut ms));
        drop(texture);
        let mut ms = Vec::new();
        for _ in 0..5 {
            let start = Instant::now();
            drop(copies.draw_full(&engine, &constants));
            wait(&engine);
            ms.push(start.elapsed().as_secs_f64() * 1e3);
        }
        eprintln!("full redraw, {name}: {}", stats(&mut ms));
    }
}

/// `picture`'s window `r` as 8-bit RGB rows.
fn rgb_window(picture: &FlatPicture, r: Region) -> Vec<u8> {
    window(picture, r).as_chunks::<4>().0.iter().flat_map(|p| rgb_of_display(*p)).collect()
}

/// How far apart two histograms are: the mean of each channel, and the
/// distance between their distributions (the mean shift, in 8-bit codes,
/// to move one onto the other).
fn histograms_apart(a: &Histogram, b: &Histogram) -> (f64, f64) {
    let (mut mean, mut moved) = (0.0f64, 0.0f64);
    for c in 0..3 {
        let m = |h: &Histogram| {
            let sum: f64 =
                h.channels[c].iter().enumerate().map(|(v, &n)| v as f64 * f64::from(n)).sum();
            sum / h.pixels as f64
        };
        mean = mean.max((m(a) - m(b)).abs());
        let (mut ca, mut cb, mut d) = (0.0, 0.0, 0.0);
        for v in 0..crate::adjust::histogram::BINS {
            ca += f64::from(a.channels[c][v]) / a.pixels as f64;
            cb += f64::from(b.channels[c][v]) / b.pixels as f64;
            d += (ca - cb).abs();
        }
        moved = moved.max(d);
    }
    (mean, moved)
}

/// The histogram, counted from the reduced copy's small draw under the
/// crop, keeps the settled full picture's level on the fine-detail scene,
/// and on a plain picture its distribution too: the vignette lands where
/// the full draw puts it.
#[test]
fn the_histogram_is_the_settled_pictures() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, reframe) = every_slider();
    let fine = Adjustments { texture: 0.0, sharpening: Sharpening::NONE, ..adjustments };
    let vignetted = Adjustments {
        exposure: 0.3,
        vignette: Vignette { amount: -80.0, midpoint: 30.0 },
        ..Adjustments::NEUTRAL
    };
    let crop = reframe.crop.unwrap();
    let window = Region { x: crop.x, y: crop.y, width: crop.width, height: crop.height };
    let gray = vec![30_000u16; (SIZE[0] * SIZE[1] * 3) as usize];
    let cases = [("fine", scene(SIZE), fine), ("plain", gray, vignetted)];
    for (scene_name, pixels, adjustments) in cases {
        for (kind, stack) in stacks(dir.path(), pixels.clone()) {
            let constants = constants(&stack, &adjustments, reframe);
            let mut copies =
                GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
            let small = copies.histogram(&engine, &constants, Some(crop), Draft::Settled).unwrap();
            let settled = full(&engine, &mut copies, &constants);
            let rgb = rgb_window(&settled, window);
            let whole = Histogram::count(rgb.chunks_exact(window.width as usize * 3));
            let (mean, moved) = histograms_apart(&small, &whole);
            eprintln!("{scene_name} {kind}: means {mean:.2} codes apart, distributions {moved:.2}");
            assert!(mean <= HISTOGRAM_MEAN, "{scene_name} {kind}: {mean}");
            if scene_name == "plain" {
                assert!(moved <= HISTOGRAM_MOVED, "{scene_name} {kind}: {moved}");
            }
            assert_eq!(small.clipping.counted, Counted::Small);
        }
    }
}

/// What an Adjust look draws through into `space`. A file's look is never
/// in Display P3 for a standard stack, so its constants for a screen in it
/// are resolved and framed here as the look's are.
fn drawn_into(
    stack: &CompletedStack,
    adjustments: &Adjustments,
    reframe: Reframe,
    space: OutputSpace,
) -> Constants {
    let drawn = match (&stack.color, space) {
        (StackColor::Srgb { profile, .. }, OutputSpace::DisplayP3) => {
            let color = deptheos_render::Color::Standard(profile.as_ref());
            let drawn = *deptheos_render::resolve_adjusted(color, adjustments, space);
            let picture = Size { width: stack.width, height: stack.height };
            match (reframe.angle != 0.0, reframe.crop) {
                (true, _) => {
                    drawn.straightened(&reframe.tilt(picture), reframe.window(picture).unwrap())
                }
                (false, Some(crop)) => drawn.framed(crop),
                (false, None) => drawn,
            }
        }
        _ => Look::redrawn(stack, adjustments, reframe, space).constants().unwrap(),
    };
    assert_eq!(drawn.output() == OutputSpace::DisplayP3, space == OutputSpace::DisplayP3);
    drawn
}

/// How two histograms differ, for a failure's message.
fn counts_apart(got: &Histogram, want: &Histogram) -> String {
    let sum = |h: &Histogram| h.luminance.iter().map(|&n| u64::from(n)).sum::<u64>();
    let bins = got.luminance.iter().zip(&want.luminance).filter(|(a, b)| a != b).count();
    let moved: u64 =
        got.luminance.iter().zip(&want.luminance).map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
    format!(
        "{} of {} pixels counted against {} of {}, {bins} luminance bins apart by {moved}, clipping {:?} against {:?}",
        sum(got),
        got.pixels,
        sum(want),
        want.pixels,
        got.clipping,
        want.clipping
    )
}

/// The histogram's GPU counts are the CPU's of the same draw, exactly, and
/// starting it before the picture changes neither, tick or settled, at
/// both tiers: for both kinds of stack and one with a profile, into sRGB,
/// from Display P3 and into the stack's profile, cropped and at an angle.
#[test]
fn the_histogram_counts_as_the_cpu_does_and_before_the_picture() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let mut pixels = scene(SIZE);
    pixels[..3000].fill(65535);
    pixels[3000..6000].fill(0);
    let mut profiled = standard(pixels.clone());
    let profile = Some(deptheos_core::io::IccProfile::adobe_rgb_compatible());
    profiled.color = StackColor::Srgb { sixteen_bit: true, profile };
    let [standard, linear] = stacks(dir.path(), pixels);
    let visible = Region { x: 290, y: 90, width: 300, height: 200 };
    let [fit, region] = [0.4, 1.0].map(|zoom| Shown { zoom, visible });
    let (first, _) = every_slider();
    let white = WhiteBalance::Relative { temperature: 40.0, tint: -20.0 };
    let moved = Adjustments { exposure: -0.4, white_balance: white, ..first.clone() };
    let steps = [
        (&first, fit, Draft::Settled),
        (&moved, fit, Draft::Tick),
        (&moved, region, Draft::Tick),
        (&moved, region, Draft::Settled),
        (&first, region, Draft::Tick),
    ];
    let crop = Some(Rect { x: 120, y: 0, width: 500, height: 400 });
    let reframes = [Reframe::NONE, Reframe { crop, ..Reframe::NONE }, tilted()];
    let spaces = [OutputSpace::Srgb, OutputSpace::DisplayP3, OutputSpace::StackProfile];
    for (kind, stack) in [standard, linear, ("profiled", profiled)] {
        for (reframe, space) in reframes.iter().flat_map(|r| spaces.map(|s| (*r, s))) {
            let make =
                || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
            let (mut before, mut after) = (make(), make());
            let slot = FlatSlot::default();
            for (i, (value, shown, draft)) in steps.into_iter().enumerate() {
                let name = format!("{kind} {space:?} {reframe:?} step {i}");
                let shown_in = drawn_into(&stack, value, reframe, space);
                let counted = match space {
                    OutputSpace::DisplayP3 => {
                        let srgb = drawn_into(&stack, value, reframe, OutputSpace::Srgb);
                        assert!(shown_in.clone().in_srgb() == srgb, "{name}: as resolved");
                        srgb
                    }
                    _ => shown_in.clone(),
                };
                let draw = |copies: &mut GpuCopies| {
                    let off = ClipView::Off;
                    let drawn =
                        copies.draw_clipped(&engine, &shown_in, &counted, shown, draft, off, &slot);
                    drawn.unwrap()
                };

                let picture = draw(&mut before);
                let zoom = SMALL_LONG as f32 / SIZE[0] as f32;
                let size = fit_size(
                    SIZE[0],
                    SIZE[1],
                    zoom,
                    [before.reduced.width(), before.reduced.height()],
                );
                let (small, under) =
                    before.draw_small(&engine, &counted, reframe.crop, size, draft);
                let rgb = read_rgb8(&engine, &small, under).unwrap();
                let want = Histogram::count(rgb.chunks_exact(under.width as usize * 3));

                let counting = after.start_histogram(&engine, &counted, reframe.crop, draft);
                let same = draw(&mut after);
                let got = after.finish_histogram(&engine, counting).unwrap();
                assert!(got == want, "{name}: the counts, {}", counts_apart(&got, &want));
                assert!(same.pixels == picture.pixels, "{name}: the picture");
            }
        }
    }
}

/// A full draw, whole or canceled, keeps the region's values of its planes,
/// and the next tick reads them as it would new ones; those of other
/// planes go.
#[test]
fn a_full_draw_keeps_the_regions_values_of_its_planes() {
    let Some(engine) = crate::test_support::engine() else { return };
    let (w, h) = (300, 1400);
    let stack = CompletedStack::srgb(w, h, scene([w, h]), Vec::new());
    let make = || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let value = |exposure, clarity| {
        let adjustments = Adjustments { exposure, clarity, texture: 30.0, ..Adjustments::NEUTRAL };
        constants(&stack, &adjustments, Reframe::NONE)
    };
    let region = Region { x: 20, y: 600, width: 200, height: 300 };
    let shown = Shown { zoom: 1.0, visible: region };
    let slot = FlatSlot::default();
    let tick = |copies: &mut GpuCopies, drawn: &Constants, draft| {
        copies.draw_preview(&engine, drawn, shown, draft, &slot).unwrap().pixels
    };
    let (mut copies, mut fresh) = (make(), make());
    tick(&mut copies, &value(0.0, 25.0), Draft::Settled);
    drop(copies.draw_full(&engine, &value(0.1, 25.0)));
    assert!(copies.region.is_some());
    let cancel = Cancel::root();
    cancel.cancel();
    assert!(copies.draw_full_until(&engine, &value(0.2, 25.0), &cancel).is_err());
    assert!(copies.region.is_some());
    let next = value(0.3, 25.0);
    assert!(tick(&mut copies, &next, Draft::Tick) == tick(&mut fresh, &next, Draft::Settled));
    drop(copies.draw_full(&engine, &value(0.3, 0.0)));
    assert!(copies.region.is_none());
}

/// A canceled full draw keeps nothing, and the next draws as one on fresh
/// copies, in its picture and at fit.
#[test]
fn a_canceled_full_draw_keeps_nothing() {
    let Some(engine) = crate::test_support::engine() else { return };
    let (value, reframe) = every_slider();
    let stack = standard(scene(SIZE));
    let make = || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let drawn = constants(&stack, &value, reframe);
    let (mut copies, mut fresh) = (make(), make());
    let cancel = Cancel::root();
    cancel.cancel();
    let canceled = copies.draw_full_until(&engine, &drawn, &cancel);
    assert!(matches!(canceled, Err(Error::Core(deptheos_core::CoreError::Canceled))));
    assert!(copies.grid.is_none());
    let (after, clean) = (full(&engine, &mut copies, &drawn), full(&engine, &mut fresh, &drawn));
    assert!(after.pixels == clean.pixels);
    let shown = Shown { zoom: 0.25, visible: Region::whole(SIZE[0], SIZE[1]) };
    let slot = FlatSlot::default();
    let fit = |copies: &mut GpuCopies| {
        copies.draw_preview(&engine, &drawn, shown, Draft::Settled, &slot).unwrap().pixels
    };
    assert!(fit(&mut copies) == fit(&mut fresh));
}

/// A release counts once: the full picture's histogram is the settled
/// view's, and what a new draw would count. Another value, crop or space is
/// counted again, and a tick's is never kept.
#[test]
fn a_settled_histogram_is_counted_once() {
    let Some(engine) = crate::test_support::engine() else { return };
    let (value, reframe) = every_slider();
    let stack = standard(scene(SIZE));
    let make = || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let mut copies = make();
    let drawn = drawn_into(&stack, &value, reframe, OutputSpace::Srgb);
    let crop = reframe.crop;
    let kept = |copies: &mut GpuCopies, constants: &Constants, crop, draft| {
        let counting = copies.start_histogram(&engine, constants, crop, draft);
        matches!(counting, Counting::Kept(_))
    };
    copies.histogram(&engine, &drawn, crop, Draft::Tick).unwrap();
    assert!(!kept(&mut copies, &drawn, crop, Draft::Settled), "a tick's isn't kept");
    let on_screen = copies.histogram(&engine, &drawn, crop, Draft::Settled).unwrap();
    drop(copies.draw_full(&engine, &drawn));
    assert!(kept(&mut copies, &drawn, crop, Draft::Settled));
    assert!(copies.histogram(&engine, &drawn, crop, Draft::Settled).unwrap() == on_screen);
    let mut fresh = make();
    drop(fresh.draw_full(&engine, &drawn));
    assert!(fresh.histogram(&engine, &drawn, crop, Draft::Settled).unwrap() == on_screen);

    assert!(!kept(&mut copies, &drawn, crop, Draft::Tick));
    assert!(!kept(&mut copies, &drawn, None, Draft::Settled), "another crop");
    let other = Adjustments { exposure: 0.1, ..value.clone() };
    let other = drawn_into(&stack, &other, reframe, OutputSpace::Srgb);
    assert!(!kept(&mut copies, &other, crop, Draft::Settled), "another value");
    let p3 = drawn_into(&stack, &value, reframe, OutputSpace::DisplayP3);
    assert!(!kept(&mut copies, &p3, crop, Draft::Settled), "another space");
}

/// How far the histogram may be from the settled picture's, in 8-bit
/// codes: its channels' means on the fine-detail scene, whose lines a
/// pixel or two wide the small draw averages, so its spread narrows; and
/// on the plain picture, the shift between the two distributions.
const HISTOGRAM_MEAN: f64 = 3.0;
const HISTOGRAM_MOVED: f64 = 1.0;

/// The settled clipping, counted on the GPU over the full redraw, is the
/// count of its pixels at 0 and 255 under the crop, a single pixel too.
#[test]
fn the_settled_clipping_counts_every_pixel() {
    let Some(engine) = crate::test_support::engine() else { return };
    let mut pixels = scene(SIZE);
    // Specks a pixel wide at white inside the crop, at black outside it.
    for (x, y, v) in [(200, 100, 65535), (301, 222, 65535), (10, 10, 0)] {
        let at = ((y * SIZE[0] + x) * 3) as usize;
        pixels[at..at + 3].fill(v);
    }
    let stack = standard(pixels);
    let adjustments = Adjustments { whites: 100.0, blacks: -100.0, ..Adjustments::NEUTRAL };
    let crop = Rect { x: 120, y: 40, width: 500, height: 400 };
    let reframe = Reframe { crop: Some(crop), ..Reframe::NONE };
    let constants = constants(&stack, &adjustments, reframe);
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let texture = copies.draw_full(&engine, &constants);
    let counted = crate::adjust::histogram::clipping(&engine, &texture, None, Some(crop)).unwrap();
    let whole = Region::whole(SIZE[0], SIZE[1]);
    let picture =
        read_flat(engine.gpu(), &texture, SIZE, whole, constants.output(), &FlatSlot::default())
            .unwrap();
    let window = Region { x: crop.x, y: crop.y, width: crop.width, height: crop.height };
    let rgb = rgb_window(&picture, window);
    let expected = Histogram::count(rgb.chunks_exact(window.width as usize * 3)).clipping;
    assert_eq!((counted.shadows, counted.highlights), (expected.shadows, expected.highlights));
    assert_eq!(counted.counted, Counted::Full);
    assert!(counted.highlights_clipped(), "the white specks count");
    let all = crate::adjust::histogram::clipping(&engine, &texture, None, None).unwrap();
    assert!(all.shadows[0] > counted.shadows[0], "the black speck is outside the crop");
}

/// A thumbnail of an adjusted, cropped and turned render is the settled
/// full picture's window, flipped and turned, within the fit tier's bound.
#[test]
fn a_thumbnail_is_the_settled_picture_reframed() {
    use deptheos_render::reframe::{Flip, Turn};
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, reframe) = every_slider();
    let fine = Adjustments { texture: 0.0, sharpening: Sharpening::NONE, ..adjustments };
    let reframe = Reframe { flip: Flip::Horizontal, turn: Turn::Quarter, ..reframe };
    let crop = reframe.crop.unwrap();
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let file = Look::redrawn(&stack, &fine, reframe, OutputSpace::Srgb);
        let Draw::Rendered(constants) = file.resolve() else { panic!("on the GPU") };
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let thumbnail = copies.thumbnail(&engine, &constants, reframe).unwrap();
        assert_eq!((thumbnail.width(), thumbnail.height()), (400, 500), "{kind}: turned");
        let settled = full(&engine, &mut copies, &constants);
        let window = Region { x: crop.x, y: crop.y, width: crop.width, height: crop.height };
        let rgb = rgb_window(&settled, window);
        let size = deptheos_render::reframe::Size { width: crop.width, height: crop.height };
        let expected = reframe.turning(size).of(&rgb, 3);
        let apart: f64 = expected
            .iter()
            .zip(thumbnail.as_raw())
            .map(|(a, b)| (f64::from(*a) - f64::from(*b)).abs())
            .sum::<f64>()
            / expected.len() as f64;
        eprintln!("{kind}: thumbnail {apart:.2} codes from the settled picture on average");
        assert!(apart <= TICK_MEAN, "{kind}: {apart}");
    }
}

/// A thumbnail reduced from a larger picture: its long side, and a crop
/// too small in the reduced copy drawn from the full-size source.
#[test]
fn a_thumbnail_is_its_side_long() {
    let Some(engine) = crate::test_support::engine() else { return };
    let [w, h] = [1800u32, 1200];
    let stack = CompletedStack::srgb(w, h, scene([w, h]), Vec::new());
    let adjustments = Adjustments { exposure: 0.5, ..Adjustments::NEUTRAL };
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    for (crop, size) in
        [(None, (512, 341)), (Some(Rect { x: 100, y: 100, width: 300, height: 200 }), (300, 200))]
    {
        let reframe = Reframe { crop, ..Reframe::NONE };
        let file = Look::redrawn(&stack, &adjustments, reframe, OutputSpace::Srgb);
        let Draw::Rendered(constants) = file.resolve() else { panic!("on the GPU") };
        let thumbnail = copies.thumbnail(&engine, &constants, reframe).unwrap();
        assert_eq!((thumbnail.width(), thumbnail.height()), size, "{crop:?}");
    }
}

/// An export of an adjusted render holds what the viewer's settled full
/// picture draws, bit for bit, in the export's space and before dither:
/// both kinds.
#[test]
fn an_export_is_the_settled_picture() {
    use crate::library::adjustments::RenderAdjustments;
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, _) = every_slider();
    let saved = RenderAdjustments { adjustments: adjustments.clone(), reframe: Reframe::NONE };
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let look = Look::saved(&stack, &saved);
        let output = look.resolve().output();
        let exported =
            crate::runs::session::export_pixels(&engine, look, &stack.pixels, (SIZE[0], SIZE[1]))
                .unwrap();
        let file = Look::redrawn(&stack, &adjustments, Reframe::NONE, output);
        let Draw::Rendered(constants) = file.resolve() else { panic!("on the GPU") };
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let texture = copies.draw_full(&engine, &constants);
        let whole = image::math::Rect { x: 0, y: 0, width: SIZE[0], height: SIZE[1] };
        let settled =
            crate::runs::session::readback::download_rgb(engine.gpu(), &texture, whole).unwrap();
        assert!(*exported == *settled, "{kind}");
    }
}

/// A reframe of [`SIZE`] at an angle, its crop off center.
fn tilted() -> Reframe {
    let crop = Rect { x: 260, y: 180, width: 420, height: 330 };
    let reframe = Reframe { angle: -13.0, crop: Some(crop), ..Reframe::NONE };
    assert!(reframe.window(Size { width: SIZE[0], height: SIZE[1] }).is_ok());
    reframe
}

/// The settled canvas of `constants`, neither turned nor flipped, as the
/// hand-off straightens it.
fn settled_canvas(
    engine: &Engine,
    copies: &mut GpuCopies,
    constants: &Constants,
    reframe: Reframe,
) -> FlatPicture {
    use crate::engine::{present::ToDisplay, straightened};
    let full = copies.draw_full(engine, constants);
    let canvas = straightened::canvas(reframe, Size { width: SIZE[0], height: SIZE[1] });
    let to = ToDisplay::drawn(constants.output());
    let made = straightened::present(engine, &full, &to, reframe.angled(), canvas, None).unwrap();
    let image = made.levels[0].assemble();
    FlatPicture {
        width: image.width,
        height: image.height,
        covers: Region::whole(image.width, image.height),
        angle: reframe.angle,
        space: constants.output(),
        format: crate::engine::present::DISPLAY_FORMAT,
        pixels: image.pixels,
    }
}

/// At an angle, a region tick is that window of the settled canvas bit
/// for bit, its empty corner too, with every slider.
#[test]
fn a_straightened_region_tick_is_that_window_of_the_canvas() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, _) = every_slider();
    let reframe = tilted();
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let constants = constants(&stack, &adjustments, reframe);
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let settled = settled_canvas(&engine, &mut copies, &constants, reframe);
        for visible in [
            Region { x: 300, y: 200, width: 300, height: 250 },
            Region { x: 0, y: 0, width: 260, height: 240 },
        ] {
            let shown = Shown { zoom: 1.0, visible };
            let tick = copies
                .draw_preview(&engine, &constants, shown, Draft::Settled, &FlatSlot::default())
                .unwrap();
            assert_eq!(tick.covers, visible, "{kind}");
            assert!(tick.pixels == window(&settled, visible), "{kind} {visible:?}");
        }
    }
}

/// As the picture turns, a region tick reads the values kept for every
/// angle, and is bit for bit the tick that makes its own, over the
/// picture's middle and over its corners.
#[test]
fn a_turning_region_tick_reads_the_values_kept() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, _) = every_slider();
    let slot = FlatSlot::default();
    let size = Size { width: SIZE[0], height: SIZE[1] };
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let make = || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK);
        let mut copies = make().unwrap();
        for whole in [false, true] {
            let mut held = None;
            for angle in [-13.0, -12.9, 4.0, 30.0] {
                let reframe = Reframe { angle, ..Reframe::NONE };
                let constants = constants(&stack, &adjustments, reframe);
                let canvas = reframe.tilt(size).canvas();
                let visible = match whole {
                    true => Region::whole(canvas.width, canvas.height),
                    false => Region {
                        x: canvas.width / 2 - 100,
                        y: canvas.height / 2 - 80,
                        width: 200,
                        height: 160,
                    },
                };
                let shown = Shown { zoom: 1.0, visible };
                let draw = |copies: &mut GpuCopies, draft| {
                    copies.draw_preview(&engine, &constants, shown, draft, &slot).unwrap()
                };
                let tick = draw(&mut copies, Draft::Tick);
                let (region, _, values) = copies.region.as_ref().expect("values kept");
                let now = (*region, (**values).clone());
                let kept = held.get_or_insert_with(|| now.clone());
                assert!(*kept == now, "{kind} at {angle}: made again");

                let mut fresh = make().unwrap();
                let alone = draw(&mut fresh, Draft::Settled);
                let mut made = make().unwrap();
                let output = color_output(&engine, visible.width, visible.height);
                let (prepared, _) = made.prepared(&engine, &constants, Draft::Settled);
                let tilt = constants.tilt().unwrap();
                let source = Source::whole(&made.source);
                engine.color().draw_straightened(
                    engine.gpu(),
                    &prepared,
                    source,
                    tilt,
                    visible,
                    None,
                    &output,
                );
                let size = [visible.width, visible.height];
                let space = constants.output();
                let by_tile =
                    read_flat(engine.gpu(), &output, size, visible, space, &slot).unwrap();
                assert!(tick.pixels == alone.pixels, "{kind} at {angle}: not a fresh tick");
                assert!(tick.pixels == by_tile.pixels, "{kind} at {angle}: not made by tile");
            }
        }
    }
}

/// As a turning view crosses the picture, the values kept move with it,
/// those they shared copied, and each tick is bit for bit a fresh one.
#[test]
fn the_values_kept_move_with_the_view() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let (adjustments, _) = every_slider();
    let slot = FlatSlot::default();
    for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
        let make = || GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK);
        let mut copies = make().unwrap();
        let mut moves = 0;
        let mut last = None;
        let canvas = Tilt::of(Size { width: SIZE[0], height: SIZE[1] }, 10.0).canvas();
        let middle = [(canvas.width - 96) / 2, (canvas.height - 64) / 2];
        let steps = [(0i32, 0i32), (40, 0), (40, 30), (-30, 30), (-30, -40), (60, -40)];
        for (i, (dx, dy)) in steps.into_iter().enumerate() {
            let reframe = Reframe { angle: 10.0 + 0.1 * i as f64, ..Reframe::NONE };
            let constants = constants(&stack, &adjustments, reframe);
            let x = middle[0].saturating_add_signed(dx);
            let y = middle[1].saturating_add_signed(dy);
            let visible = Region { x, y, width: 96, height: 64 };
            let shown = Shown { zoom: 1.0, visible };
            let draw = |copies: &mut GpuCopies, draft| {
                copies.draw_preview(&engine, &constants, shown, draft, &slot).unwrap()
            };
            let tick = draw(&mut copies, Draft::Tick);
            let alone = draw(&mut make().unwrap(), Draft::Settled);
            assert!(tick.pixels == alone.pixels, "{kind}, step {i}");
            let held = copies.region.as_ref().expect("values kept").0;
            moves += usize::from(last.is_some_and(|last| last != held));
            last = Some(held);
        }
        assert!(moves >= 2, "{kind}: the values moved {moves} times");
    }
}

#[test]
fn the_values_kept_move_no_further_than_the_view() {
    let at = |x, y, width, height| Region { x, y, width, height };
    let (last, frame) = (at(1000, 1000, 800, 800), [4000, 3000]);
    let around = at(1500, 1200, 800, 800);
    // Off the right, then off the top left, half the margin further.
    let moved = moved_onto(last, at(1300, 1100, 600, 600), around, frame);
    assert_eq!(moved, at(1116, 1000, 800, 800));
    let moved = moved_onto(last, at(950, 900, 600, 600), around, frame);
    assert_eq!(moved, at(934, 884, 800, 800));
    // At the picture's edge, and past what can be held.
    let moved = moved_onto(at(3200, 2200, 800, 800), at(3390, 2390, 610, 610), around, frame);
    assert_eq!(moved, at(3200, 2200, 800, 800));
    assert_eq!(moved_onto(last, at(900, 900, 900, 600), around, frame), around);
}

/// The values kept hold what the view reads at any angle turned around its
/// middle, are fewer when they don't fit, and none when those don't.
#[test]
fn the_values_kept_hold_every_angle_of_the_view() {
    let picture = Size { width: 8256, height: 5504 };
    let view = |angle: f64| {
        let tilt = Tilt::of(picture, angle);
        let canvas = tilt.canvas();
        let (width, height) = (2560, 1600);
        let (x, y) = ((canvas.width - width) / 2, (canvas.height - height) / 2);
        let region = Region { x, y, width, height };
        (tilt, region, straightened_reads(&tilt, region).unwrap())
    };
    let (tilt, region, reads) = view(5.0);
    let held = turning_region(&tilt, region, reads, u64::MAX).unwrap();
    for angle in -45..=45 {
        let (_, _, reads) = view(f64::from(angle));
        assert!(held.contains(reads), "{angle}: {reads:?} outside {held:?}");
    }
    let count = |r: Region| pixels(r.width, r.height);
    // A budget's screen, with what else a tick takes and a move's copy.
    let memory = RenderMemory::of(picture.width, picture.height, 8);
    assert!(memory.turning(8 * pixels(2560, 1600) + (96 << 20)) >= 2 * count(held));
    assert!(count(reads) < count(held));
    assert_eq!(turning_region(&tilt, region, reads, count(held) - 1), Some(reads));
    assert_eq!(turning_region(&tilt, region, reads, count(reads) - 1), None);
}

/// At an angle, a fit tick is the settled canvas at its zoom: the picture
/// and its vignette where the settled ones are.
#[test]
fn a_straightened_fit_tick_is_the_canvas_shrunk() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let gray = vec![30_000u16; (SIZE[0] * SIZE[1] * 3) as usize];
    let adjustments = Adjustments {
        vignette: Vignette { amount: -80.0, midpoint: 30.0 },
        ..Adjustments::NEUTRAL
    };
    let reframe = tilted();
    let tilt = reframe.tilt(Size { width: SIZE[0], height: SIZE[1] });
    let canvas = tilt.canvas();
    let visible = Region::whole(canvas.width, canvas.height);
    for (kind, stack) in stacks(dir.path(), gray) {
        let constants = constants(&stack, &adjustments, reframe);
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let shown = Shown { zoom: 0.25, visible };
        let tick = copies
            .draw_preview(&engine, &constants, shown, Draft::Tick, &FlatSlot::default())
            .unwrap();
        assert_eq!(tick.covers, visible, "{kind}: the whole canvas");
        let settled = settled_canvas(&engine, &mut copies, &constants, reframe);
        let want = shrunk(&settled, [tick.width, tick.height]);
        let mut compared = 0;
        for (i, want) in want.iter().enumerate() {
            let per =
                |v: u32, from: u32, to: u32| (f64::from(v) + 0.5) * f64::from(from) / f64::from(to);
            let x = per(i as u32 % tick.width, canvas.width, tick.width);
            let y = per(i as u32 / tick.width, canvas.height, tick.height);
            let (sx, sy) = tilt.to_stored((x, y));
            let (w, h) = (f64::from(SIZE[0]), f64::from(SIZE[1]));
            // Pixels the picture's edge crosses are part black.
            let depth = sx.min(sy).min(w - sx).min(h - sy);
            let got = f64::from(tick.pixels[i * 4 + 1]);
            if depth > 16.0 {
                assert!((got - want[1]).abs() <= VIGNETTE_WORST, "{kind}: {got} {}", want[1]);
                compared += 1;
            } else if depth < -16.0 {
                assert_eq!(got, 0.0, "{kind}: past the picture");
            }
        }
        assert!(compared > 5_000, "{kind}: {compared}");
    }
}

/// At an angle, the settled clipping is the count of the straightened
/// picture's pixels under the crop, or with none its largest window, and
/// the small histogram is near theirs: no empty corner counts.
#[test]
fn straightened_counts_are_the_pixels_under_the_crop() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let adjustments = Adjustments { whites: 60.0, blacks: -20.0, ..Adjustments::NEUTRAL };
    let picture = Size { width: SIZE[0], height: SIZE[1] };
    let gray = vec![30_000u16; (SIZE[0] * SIZE[1] * 3) as usize];
    for reframe in [tilted(), Reframe { crop: None, ..tilted() }] {
        let crop = reframe.window(picture).unwrap();
        let under = Region { x: crop.x, y: crop.y, width: crop.width, height: crop.height };
        for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
            let constants = constants(&stack, &adjustments, reframe);
            let mut copies =
                GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
            let full = copies.draw_full(&engine, &constants);
            let counted =
                crate::adjust::histogram::clipping(&engine, &full, constants.tilt(), reframe.crop)
                    .unwrap();
            drop(full);
            let settled = settled_canvas(&engine, &mut copies, &constants, reframe);
            let rgb = rgb_window(&settled, under);
            let want = Histogram::count(rgb.chunks_exact(under.width as usize * 3));
            assert_eq!(counted.shadows, want.clipping.shadows, "{kind}");
            assert_eq!(counted.highlights, want.clipping.highlights, "{kind}");
            let draft = Draft::Settled;
            let small = copies.histogram(&engine, &constants, reframe.crop, draft).unwrap();
            let (mean, _) = histograms_apart(&small, &want);
            assert!(mean <= HISTOGRAM_MEAN, "{kind}: {mean}");
        }
        let stack = standard(gray.clone());
        let constants = constants(&stack, &Adjustments::NEUTRAL, reframe);
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let small = copies.histogram(&engine, &constants, reframe.crop, Draft::Tick).unwrap();
        assert_eq!(small.channels[0][0], 0, "no empty corner is counted");
    }
}

/// An adjusted straightened render's thumbnail is the settled window,
/// flipped and turned, from the reduced copy and from full size.
#[test]
fn a_straightened_thumbnail_is_the_settled_window() {
    use deptheos_render::reframe::{Flip, Turn};
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let adjustments = Adjustments { exposure: 0.3, clarity: 20.0, ..Adjustments::NEUTRAL };
    let small = Rect { x: 400, y: 300, width: 120, height: 90 };
    let reframe = Reframe { flip: Flip::Horizontal, turn: Turn::Quarter, ..tilted() };
    for reframe in [reframe, Reframe { crop: Some(small), ..reframe }] {
        let crop = reframe.crop.unwrap();
        for (kind, stack) in stacks(dir.path(), scene(SIZE)) {
            let file = Look::redrawn(&stack, &adjustments, reframe, OutputSpace::Srgb);
            let Draw::Rendered(constants) = file.resolve() else { panic!("on the GPU") };
            let mut copies =
                GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
            let thumbnail = copies.thumbnail(&engine, &constants, reframe).unwrap();
            assert_eq!(thumbnail.dimensions(), (crop.height, crop.width), "{kind}: turned");
            let settled = settled_canvas(&engine, &mut copies, &constants, reframe);
            let (x, y, width, height) = (crop.x, crop.y, crop.width, crop.height);
            let rgb = rgb_window(&settled, Region { x, y, width, height });
            let want = reframe.turning(Size { width, height }).of(&rgb, 3);
            let pairs = want.iter().zip(thumbnail.as_raw());
            let apart: f64 = pairs.map(|(a, b)| f64::from(a.abs_diff(*b))).sum();
            let apart = apart / want.len() as f64;
            assert!(apart <= TICK_MEAN, "{kind}: {apart}");
        }
    }
}

#[test]
fn a_hot_device_draws_fit_ticks_smaller_and_leaves_regions_alone() {
    let whole = Region::whole(8256, 5504);
    let fit = Shown { zoom: 2048.0 / 8256.0, visible: whole };
    let hot = fit.hot(8256, 5504);
    assert_eq!(hot.zoom, HOT_FIT_LONG as f32 / 8256.0);
    assert_eq!(hot.visible, whole);
    let small = Shown { zoom: 0.05, visible: whole };
    assert_eq!(small.hot(8256, 5504), small, "already smaller");
    let region = Shown { zoom: 1.0, visible: Region { x: 0, y: 0, width: 2560, height: 1600 } };
    assert_eq!(region.hot(8256, 5504), region);
}

/// A mid gray with patches at each end, in one channel alone, and single
/// clipped pixels.
fn clipping_scene() -> Vec<u16> {
    let patches: [([u32; 4], [u16; 3]); 6] = [
        ([100, 100, 60, 40], [65535; 3]),
        ([300, 100, 60, 40], [0; 3]),
        ([500, 100, 60, 40], [65535, 9000, 9000]),
        ([700, 100, 60, 40], [40000, 40000, 0]),
        ([450, 301, 1, 1], [65535; 3]),
        ([451, 420, 1, 1], [0; 3]),
    ];
    let mut pixels = Vec::new();
    for y in 0..SIZE[1] {
        for x in 0..SIZE[0] {
            let patch = patches.iter().find(|([px, py, w, h], _)| {
                (*px..px + w).contains(&x) && (*py..py + h).contains(&y)
            });
            pixels.extend(patch.map_or([24000; 3], |(_, rgb)| *rgb));
        }
    }
    pixels
}

fn srgb_constants(stack: &CompletedStack, adjustments: &Adjustments) -> Constants {
    Look::redrawn(stack, adjustments, Reframe::NONE, OutputSpace::Srgb).constants().unwrap()
}

fn clipped_at_both_ends() -> Adjustments {
    Adjustments { whites: 80.0, blacks: -80.0, ..Adjustments::NEUTRAL }
}

/// The marks are the pixels the histogram's clipping counts, whole and
/// under a crop, on both kinds of stack: each end, and each channel.
#[test]
fn the_marks_are_the_pixels_the_clipping_counts() {
    use crate::adjust::histogram::clipping;
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let crops = [None, Some(Rect { x: 483, y: 90, width: 301, height: 77 })];
    for (kind, stack) in stacks(dir.path(), clipping_scene()) {
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let drawn = copies.draw_full(&engine, &srgb_constants(&stack, &clipped_at_both_ends()));
        for crop in crops {
            let r = match crop {
                Some(c) => Region { x: c.x, y: c.y, width: c.width, height: c.height },
                None => Region::whole(SIZE[0], SIZE[1]),
            };
            let find = |test| engine.color().clip_bits(engine.gpu(), &drawn, r, test).unwrap();
            let either = find(ClipTest::Either);
            let (low, high) = (find(ClipTest::Shadows), find(ClipTest::Highlights));
            let (mut shadows, mut highlights, mut one_channel) = ([0u64; 3], [0u64; 3], 0);
            for y in 0..r.height {
                for x in 0..r.width {
                    let (l, h) = (low.at(x, y), high.at(x, y));
                    for c in 0..3 {
                        shadows[c] += u64::from(l >> c & 1);
                        highlights[c] += u64::from(h >> c & 1);
                    }
                    one_channel += u32::from(l.count_ones() == 1 || h.count_ones() == 1);
                    let mark = if h != 0 { ClipBits::HIGHLIGHT } else { 0 }
                        | if l != 0 { ClipBits::SHADOW } else { 0 };
                    assert_eq!(either.at(x, y), mark, "{kind} {crop:?} ({x}, {y})");
                }
            }
            let counted = clipping(&engine, &drawn, None, crop).unwrap();
            assert_eq!((shadows, highlights), (counted.shadows, counted.highlights), "{kind}");
            assert!(counted.shadows_clipped() && counted.highlights_clipped(), "{kind} {crop:?}");
            assert!(one_channel > 0, "{kind} {crop:?}: a channel clips alone");
        }
        // A histogram of the draw has the same clipping.
        let whole = Region::whole(SIZE[0], SIZE[1]);
        let rgb = read_rgb8(&engine, &drawn, whole).unwrap();
        let histogram = Histogram::count(rgb.chunks(SIZE[0] as usize * 3));
        let counted = clipping(&engine, &drawn, None, None).unwrap();
        assert_eq!(histogram.clipping.shadows, counted.shadows, "{kind}");
        assert_eq!(histogram.clipping.highlights, counted.highlights, "{kind}");
    }
}

/// Off draws the preview bit for bit; the overlay is that preview but for
/// its marks; a clip-only view is its channels. A drag's region and the
/// settled picture's layer mark the same pixels, and the histogram doesn't
/// change.
#[test]
fn each_clip_view_draws_over_the_same_picture() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let visible = Region { x: 290, y: 90, width: 480, height: 340 };
    let only = |end| ClipView::Only { end, then: marks::Resting::Off };
    for (kind, stack) in stacks(dir.path(), clipping_scene()) {
        let constants = srgb_constants(&stack, &clipped_at_both_ends());
        let mut copies =
            GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
        let slot = FlatSlot::default();
        let before = copies.histogram(&engine, &constants, None, Draft::Tick).unwrap();
        for shown in [Shown { zoom: 0.4, visible }, Shown { zoom: 1.0, visible }] {
            let mut draw = |clips| {
                copies
                    .draw_clipped(&engine, &constants, &constants, shown, Draft::Tick, clips, &slot)
                    .unwrap()
            };
            let (off, over) = (draw(ClipView::Off), draw(ClipView::Overlay));
            let (high, low) = (draw(only(marks::End::Highlights)), draw(only(marks::End::Shadows)));
            let plain =
                copies.draw_preview(&engine, &constants, shown, Draft::Tick, &slot).unwrap();
            assert!(off.pixels == plain.pixels, "{kind} {}", shown.zoom);
            let at = |p: &FlatPicture, i: usize| [0, 1, 2, 3].map(|c| p.pixels[i * 4 + c]);
            let (mut red, mut blue) = (0, 0);
            for i in 0..(off.width * off.height) as usize {
                let rgb = rgb_of_display(at(&off, i));
                let clips = |v: u8| rgb.contains(&v);
                let want = if clips(255) {
                    red += 1;
                    display_pixel([255, 0, 0])
                } else if clips(0) {
                    blue += 1;
                    display_pixel([0, 0, 255])
                } else {
                    at(&off, i)
                };
                assert_eq!(at(&over, i), want, "{kind} {} {i}", shown.zoom);
                let highs = display_pixel(rgb.map(|v| if v == 255 { 255 } else { 0 }));
                let lows = display_pixel(rgb.map(|v| if v == 0 { 0 } else { 255 }));
                assert_eq!((at(&high, i), at(&low, i)), (highs, lows), "{kind} {i}");
            }
            assert!(red > 0 && blue > 0, "{kind} {}: {red} red, {blue} blue", shown.zoom);
        }
        // At 100% the settled layer has exactly the drag's marks.
        let shown = Shown { zoom: 1.0, visible };
        let drag = copies
            .draw_clipped(
                &engine,
                &constants,
                &constants,
                shown,
                Draft::Tick,
                ClipView::Overlay,
                &slot,
            )
            .unwrap();
        let plain = copies.draw_preview(&engine, &constants, shown, Draft::Tick, &slot).unwrap();
        let full = copies.draw_full(&engine, &constants);
        let bits = GpuCopies::find_marks(&engine, &full, None).unwrap();
        drop(full);
        let found = marks::Marks {
            bits,
            space: constants.output(),
            orient: crate::engine::orient::Orient::of(
                Reframe::NONE,
                Size { width: SIZE[0], height: SIZE[1] },
            ),
        };
        let layer = found.layer(found.placed(shown), &slot);
        assert_eq!((layer.covers, layer.width), (visible, visible.width), "{kind}");
        let pairs = layer.pixels.as_chunks::<4>().0.iter().zip(plain.pixels.as_chunks::<4>().0);
        let composed: Vec<u8> =
            pairs.flat_map(|(mark, under)| if mark[3] == 0 { *under } else { *mark }).collect();
        assert!(composed == drag.pixels, "{kind}: the layer over the picture is the drag's");
        // At fit, pixels a pixel wide are still marked.
        let fit = found.placed(Shown { zoom: 0.1, visible });
        let layer = found.layer(fit, &slot);
        let marked = |x: u32, y: u32| {
            let i = ((y * layer.height / SIZE[1]) * layer.width + x * layer.width / SIZE[0]) * 4;
            layer.pixels[i as usize + 3] != 0
        };
        assert!(marked(450, 301) && marked(451, 420) && !marked(50, 500), "{kind}");
        let after = copies.histogram(&engine, &constants, None, Draft::Tick).unwrap();
        assert!(before == after, "{kind}: the histogram");
    }
}

/// On a Display P3 screen the marks are still the sRGB draw's, and only
/// they change the P3 picture.
#[test]
fn a_p3_picture_is_marked_where_srgb_clips() {
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    // Every mix of red and green over a little blue: saturated colors.
    let ramp = (0..SIZE[1]).flat_map(|y| {
        (0..SIZE[0]).flat_map(move |x| {
            [(x * 65_000 / SIZE[0]) as u16, (y * 65_000 / SIZE[1]) as u16, 4_000]
        })
    });
    let stack = linear(dir.path(), ramp.collect());
    let adjustments = Adjustments { saturation: 40.0, ..Adjustments::NEUTRAL };
    let p3 = Look::redrawn(&stack, &adjustments, Reframe::NONE, OutputSpace::DisplayP3);
    let (p3, srgb) = (p3.constants().unwrap(), srgb_constants(&stack, &adjustments));
    assert!(p3 != srgb);
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let slot = FlatSlot::default();
    let shown = Shown { zoom: 1.0, visible: Region::whole(SIZE[0], SIZE[1]) };
    let mut draw = |c: &Constants, clips| {
        copies.draw_clipped(&engine, c, &srgb, shown, Draft::Tick, clips, &slot).unwrap()
    };
    let (plain, over) = (draw(&p3, ClipView::Off), draw(&p3, ClipView::Overlay));
    let counted = draw(&srgb, ClipView::Off);
    assert_eq!(over.space, OutputSpace::DisplayP3);
    let mut differs = 0;
    for i in (0..plain.pixels.len()).step_by(4) {
        let at = |p: &FlatPicture| [0, 1, 2, 3].map(|c| p.pixels[i + c]);
        let (srgb, wide) = (rgb_of_display(at(&counted)), rgb_of_display(at(&plain)));
        let want = if srgb.contains(&255) {
            display_pixel([255, 0, 0])
        } else if srgb.contains(&0) {
            display_pixel([0, 0, 255])
        } else {
            at(&plain)
        };
        assert_eq!(at(&over), want, "{}", i / 4);
        let clips = |rgb: [u8; 3]| rgb.contains(&255) || rgb.contains(&0);
        differs += u32::from(clips(srgb) != clips(wide));
    }
    assert!(differs > 0, "some pixels clip in sRGB alone");
}

/// `pixel` with the overlay's mark where `counted`, its sRGB pixel, clips.
fn overlaid(pixel: [u8; 4], counted: [u8; 3]) -> [u8; 4] {
    if counted.contains(&255) {
        display_pixel([255, 0, 0])
    } else if counted.contains(&0) {
        display_pixel([0, 0, 255])
    } else {
        pixel
    }
}

/// A straightened picture several tiles wide: one resample of its canvas
/// gives the lights' count under a crop off the tiles' grid, as a pass of
/// the crop alone does, and the marks, each the settled canvas's pixels.
#[test]
fn a_canvas_of_several_tiles_is_counted_and_marked_in_one_pass() {
    use crate::adjust::histogram::{clipping, clipping_and_marks};
    use crate::engine::{present::ToDisplay, straightened};
    use deptheos_render::dng_render::STRAIGHTENED_TILE;
    let Some(engine) = crate::test_support::engine() else { return };
    let (w, h) = (2300u32, 1500u32);
    let pixels: Vec<u16> = (0..w * h)
        .flat_map(|i| match (i % w / 37 + 2 * (i / w / 29)) % 5 {
            0 => [65535; 3],
            1 => [0; 3],
            2 => [65535, 9000, 9000],
            _ => [24000; 3],
        })
        .collect();
    let stack = CompletedStack::srgb(w, h, pixels, Vec::new());
    let picture = Size { width: w, height: h };
    let crop = Rect { x: 700, y: 500, width: 1130, height: 610 };
    let reframe = Reframe { angle: -13.0, crop: Some(crop), ..Reframe::NONE };
    assert!(reframe.window(picture).is_ok());
    let tilt = reframe.tilt(picture);
    let clipped = clipped_at_both_ends();
    let srgb = Look::redrawn(&stack, &clipped, reframe, OutputSpace::Srgb).constants().unwrap();
    let mut copies = GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
    let full = copies.draw_full(&engine, &srgb);
    let (lights, bits) = clipping_and_marks(&engine, &full, Some(&tilt), Some(crop), true).unwrap();
    let bits = bits.unwrap();
    assert_eq!(lights, clipping(&engine, &full, Some(&tilt), Some(crop)).unwrap());

    let canvas = straightened::canvas(reframe, picture);
    assert!(canvas.width > 2 * STRAIGHTENED_TILE && canvas.height > STRAIGHTENED_TILE);
    let to = ToDisplay::drawn(srgb.output());
    let made = straightened::present(&engine, &full, &to, reframe.angled(), canvas, None).unwrap();
    let image = made.levels[0].assemble();
    assert_eq!([bits.width(), bits.height()], [image.width, image.height]);
    let (mut low, mut high) = ([0u64; 3], [0u64; 3]);
    for (i, p) in image.pixels.as_chunks::<4>().0.iter().enumerate() {
        let (x, y) = (i as u32 % image.width, i as u32 / image.width);
        let rgb = rgb_of_display(*p);
        let mark = if rgb.contains(&255) { ClipBits::HIGHLIGHT } else { 0 }
            | if rgb.contains(&0) { ClipBits::SHADOW } else { 0 };
        let (sx, sy) = tilt.to_stored((f64::from(x) + 0.5, f64::from(y) + 0.5));
        let depth = sx.min(sy).min(f64::from(w) - sx).min(f64::from(h) - sy);
        if depth < -0.01 {
            assert_eq!(bits.at(x, y), 0, "({x}, {y}) is empty");
        } else if depth > 0.01 {
            assert_eq!(bits.at(x, y), mark, "({x}, {y})");
        }
        let inside = (crop.x..crop.x + crop.width).contains(&x)
            && (crop.y..crop.y + crop.height).contains(&y);
        for c in 0..3 {
            low[c] += u64::from(inside && rgb[c] == 0);
            high[c] += u64::from(inside && rgb[c] == 255);
        }
    }
    assert_eq!((lights.shadows, lights.highlights), (low, high));
    assert!(lights.shadows_clipped() && lights.highlights_clipped());
}

/// At an angle, flipped and turned, the lights, the painted previews and
/// the settled layer mark the same pixels of the straightened picture, on
/// an sRGB screen and a Display P3 one, and no empty corner.
#[test]
fn straightened_marks_are_the_pixels_the_lights_count() {
    use crate::engine::{orient::Orient, present::PixelRect};
    use deptheos_render::reframe::{Flip, Turn};
    let Some(engine) = crate::test_support::engine() else { return };
    let dir = tempfile::tempdir().unwrap();
    let picture = Size { width: SIZE[0], height: SIZE[1] };
    let slot = FlatSlot::default();
    let turns = [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)];
    for (kind, stack) in stacks(dir.path(), clipping_scene()) {
        for (flip, turn) in turns {
            let reframe = Reframe { flip, turn, ..tilted() };
            let tilt = reframe.tilt(picture);
            let clipped = clipped_at_both_ends();
            let wide = Look::redrawn(&stack, &clipped, reframe, OutputSpace::DisplayP3);
            let p3 = wide.constants().unwrap();
            let srgb = Look::redrawn(&stack, &clipped, reframe, OutputSpace::Srgb);
            let srgb = srgb.constants().unwrap();
            assert!(p3.clone().in_srgb() == srgb, "{kind}: as resolved");
            let mut copies =
                GpuCopies::make(&engine, &stack, &stack.pixels, Generation::ON_DISK).unwrap();
            let full = copies.draw_full(&engine, &srgb);
            let bits = GpuCopies::find_marks(&engine, &full, Some(&tilt)).unwrap();
            let crop = reframe.crop;
            let lights =
                crate::adjust::histogram::clipping(&engine, &full, Some(&tilt), crop).unwrap();
            drop(full);
            let settled = settled_canvas(&engine, &mut copies, &srgb, reframe);
            assert_eq!([bits.width(), bits.height()], [settled.width, settled.height]);

            // Every pixel of the canvas, and the lights' count of the crop.
            let crop = crop.unwrap();
            let (mut empty, mut low, mut high) = (0, [0u64; 3], [0u64; 3]);
            for (i, p) in settled.pixels.as_chunks::<4>().0.iter().enumerate() {
                let (x, y) = (i as u32 % settled.width, i as u32 / settled.width);
                let rgb = rgb_of_display(*p);
                let mark = if rgb.contains(&255) { ClipBits::HIGHLIGHT } else { 0 }
                    | if rgb.contains(&0) { ClipBits::SHADOW } else { 0 };
                let (sx, sy) = tilt.to_stored((f64::from(x) + 0.5, f64::from(y) + 0.5));
                let depth = sx.min(sy).min(f64::from(SIZE[0]) - sx).min(f64::from(SIZE[1]) - sy);
                if depth < -0.01 {
                    empty += 1;
                    assert_eq!(bits.at(x, y), 0, "{kind} ({x}, {y}) is empty");
                } else if depth > 0.01 {
                    assert_eq!(bits.at(x, y), mark, "{kind} ({x}, {y})");
                }
                let inside = (crop.x..crop.x + crop.width).contains(&x)
                    && (crop.y..crop.y + crop.height).contains(&y);
                for c in 0..3 {
                    low[c] += u64::from(inside && rgb[c] == 0);
                    high[c] += u64::from(inside && rgb[c] == 255);
                }
            }
            assert!(empty > 10_000, "{kind}: {empty}");
            assert_eq!((lights.shadows, lights.highlights), (low, high), "{kind}");
            assert!(lights.shadows_clipped() && lights.highlights_clipped(), "{kind}");

            let orient = Orient::canvas(reframe, picture);
            let visible = Region { x: 0, y: 0, width: 620, height: 420 };
            // How far inside the stored picture pixel `i` of `flat` is.
            let depth_of = |flat: &FlatPicture, i: usize| {
                let (x, y) = (i as u32 % flat.width, i as u32 / flat.width);
                let on = |v: u32, n: u32, from: u32, span: u32| {
                    from + ((f64::from(v) + 0.5) * f64::from(span) / f64::from(n)) as u32
                };
                let c = flat.covers;
                let (x, y) = (on(x, flat.width, c.x, c.width), on(y, flat.height, c.y, c.height));
                let at = orient.to_stored(PixelRect { x, y, width: 1, height: 1 });
                let p = (f64::from(at.x) + 0.5, f64::from(at.y) + 0.5);
                let (sx, sy) = tilt.to_stored(p);
                sx.min(sy).min(f64::from(SIZE[0]) - sx).min(f64::from(SIZE[1]) - sy)
            };
            for shown_in in [&srgb, &p3] {
                let space = shown_in.output();
                let region = Shown { zoom: 1.0, visible };
                for shown in [region, Shown { zoom: 0.4, visible }] {
                    let mut draw = |c: &Constants, clips| {
                        let draft = Draft::Settled;
                        copies
                            .draw_clipped(&engine, c, &srgb, shown, draft, clips, &slot)
                            .unwrap()
                            .oriented(&orient, &slot)
                    };
                    let plain = draw(shown_in, ClipView::Off);
                    let over = draw(shown_in, ClipView::Overlay);
                    let counted = draw(&srgb, ClipView::Off);
                    assert_eq!((over.angle, over.covers), (reframe.angle, plain.covers));
                    let pixels = |p: &FlatPicture| p.pixels.as_chunks::<4>().0.to_vec();
                    let (plain_px, over_px) = (pixels(&plain), pixels(&over));
                    let mut unmarked_black = 0;
                    for (i, counted) in pixels(&counted).iter().enumerate() {
                        let rgb = rgb_of_display(*counted);
                        let want = overlaid(plain_px[i], rgb);
                        // Only an empty corner's black goes unmarked, give
                        // or take the pixels of its edge.
                        if rgb == [0; 3] && over_px[i] == plain_px[i] {
                            let depth = depth_of(&over, i);
                            assert!(depth < 2.0 / f64::from(shown.zoom), "{kind} {i}: {depth}");
                            unmarked_black += 1;
                        } else {
                            assert_eq!(over_px[i], want, "{kind} {} {i}", shown.zoom);
                        }
                    }
                    assert!(unmarked_black > 1_000, "{kind} {}", shown.zoom);
                    let found = marks::Marks { bits: copy_of(&bits), space, orient };
                    let layer = found.layer(found.placed(shown), &slot);
                    assert_eq!((layer.angle, layer.covers), (over.angle, over.covers), "{kind}");
                    if shown != region {
                        // At fit, a pixel of the layer is marked when any
                        // pixel of the canvas under it is.
                        let (lw, lh) = (layer.width as usize, layer.height as usize);
                        let (cw, ch) = (layer.covers.width as usize, layer.covers.height as usize);
                        let mut want = vec![false; lw * lh];
                        for (i, _) in settled.pixels.as_chunks::<4>().0.iter().enumerate() {
                            let (x, y) = (i as u32 % settled.width, i as u32 / settled.width);
                            if bits.at(x, y) == 0 {
                                continue;
                            }
                            let at = orient.to_shown(PixelRect { x, y, width: 1, height: 1 });
                            let (x, y) = (at.x as usize, at.y as usize);
                            for ly in y * lh / ch..((y + 1) * lh).div_ceil(ch) {
                                for lx in x * lw / cw..((x + 1) * lw).div_ceil(cw) {
                                    want[ly * lw + lx] = true;
                                }
                            }
                        }
                        let got: Vec<bool> = pixels(&layer).iter().map(|p| p[3] != 0).collect();
                        assert!(got == want, "{kind} {space:?}: the layer at fit");
                        continue;
                    }
                    let composed: Vec<[u8; 4]> = pixels(&layer)
                        .iter()
                        .zip(&plain_px)
                        .map(|(mark, under)| if mark[3] == 0 { *under } else { *mark })
                        .collect();
                    assert!(composed == over_px, "{kind} {space:?}: the layer is the drag's");
                }
            }
        }
    }
}

fn copy_of(bits: &ClipBits) -> ClipBits {
    ClipBits::from_fn(bits.width(), bits.height(), |x, y| bits.at(x, y))
}

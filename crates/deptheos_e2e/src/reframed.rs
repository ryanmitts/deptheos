//! A reframed export (ADR-136): its size, its picture put back as stored
//! to be matched with the frames, and where its crop sits on them.

use deptheos_adjust::reframe::{Rect, Size, Tilt};
use deptheos_adjust::{Flip, Reframe, Turn};

use crate::read::Small;
use crate::{Frames, MIN_SIDE, Report};

fn turned(turn: Turn) -> bool {
    matches!(turn, Turn::Quarter | Turn::ThreeQuarters)
}

fn degrees(turn: Turn) -> u32 {
    match turn {
        Turn::None => 0,
        Turn::Quarter => 90,
        Turn::Half => 180,
        Turn::ThreeQuarters => 270,
    }
}

/// Whether an export of `export` pixels fits a reframe of a stack of
/// `frames`-sized frames: the crop's size, turned, or with no crop the
/// stack's (no larger than the frames, at least [`MIN_SIDE`] of them),
/// turned. With what it says.
pub(crate) fn size(frames: (u32, u32), export: (u32, u32), reframe: &Reframe) -> (bool, String) {
    let (fw, fh) = frames;
    let turn = match reframe.turn {
        Turn::None => String::new(),
        t => format!(", turned {}°", degrees(t)),
    };
    if let Some(crop) = reframe.crop {
        let (w, h) = if turned(reframe.turn) {
            (crop.height, crop.width)
        } else {
            (crop.width, crop.height)
        };
        // At an angle, inside the canvas: where on it the picture is
        // depends on how the stack was cut.
        let Size { width: cw, height: ch } =
            Tilt::of(Size { width: fw, height: fh }, reframe.angle).canvas();
        let inside = u64::from(crop.x) + u64::from(crop.width) <= u64::from(cw)
            && u64::from(crop.y) + u64::from(crop.height) <= u64::from(ch);
        let angle = match reframe.angle {
            0.0 => String::new(),
            angle => format!(", straightened {angle}°"),
        };
        let detail = format!(
            "{} × {}; the crop {} × {} at ({}, {}){angle}{turn} is {w} × {h}",
            export.0, export.1, crop.width, crop.height, crop.x, crop.y
        );
        if !inside {
            let of = if reframe.angle == 0.0 { "frames'" } else { "frames' canvas of" };
            return (false, format!("{detail}, which reaches past the {of} {cw} × {ch}"));
        }
        return (export == (w, h), detail);
    }
    let (w, h) = if turned(reframe.turn) { (export.1, export.0) } else { export };
    let (w, h, fwf, fhf) = (w as f32, h as f32, fw as f32, fh as f32);
    let ok = w <= fwf && h <= fhf && w >= MIN_SIDE * fwf && h >= MIN_SIDE * fhf;
    let detail = format!(
        "{:.1}% × {:.1}% of the frames' {fw} × {fh}{} (at least {:.0}% each way)",
        100.0 * w / fwf,
        100.0 * h / fhf,
        if turn.is_empty() { String::new() } else { format!(" upright{turn}") },
        100.0 * MIN_SIDE
    );
    (ok, detail)
}

/// The export's picture with its flip and turn undone, as the stack holds
/// it (the crop's window of it).
pub(crate) fn upright(small: &Small, reframe: &Reframe) -> Small {
    if reframe.flip == Flip::None && reframe.turn == Turn::None {
        return small.clone();
    }
    // A mirror and a turn undo themselves; a turn alone undoes by the
    // turn that makes a whole one.
    let undo = match reframe.flip {
        Flip::Horizontal => *reframe,
        Flip::None => Reframe {
            turn: match reframe.turn {
                Turn::Quarter => Turn::ThreeQuarters,
                Turn::ThreeQuarters => Turn::Quarter,
                t => t,
            },
            ..Reframe::NONE
        },
    };
    let cut = undo.turning(Size { width: small.w as u32, height: small.h as u32 });
    let size = cut.size();
    Small { w: size.width as usize, h: size.height as usize, px: cut.of(&small.px, 1) }
}

/// The most of an upright export, straightened by `angle`, that is level
/// with the frames: the largest rectangle of its shape centered on it,
/// turned back. The export itself at angle 0.
pub(crate) fn level(small: &Small, angle: f64) -> Small {
    if angle == 0.0 {
        return small.clone();
    }
    let tilt = Tilt::of(Size { width: small.w as u32, height: small.h as u32 }, angle);
    let Rect { width, height, .. } = tilt.largest();
    let canvas = tilt.canvas();
    let half = |v: usize| v as f64 / 2.0;
    let last = |v: usize| v.saturating_sub(1);
    let at = |x: f64, y: f64| {
        let (x, y) = ((x - 0.5).max(0.0), (y - 0.5).max(0.0));
        let (x0, y0) = ((x as usize).min(last(small.w)), (y as usize).min(last(small.h)));
        let (x1, y1) = ((x0 + 1).min(last(small.w)), (y0 + 1).min(last(small.h)));
        let (fx, fy) = ((x - x0 as f64) as f32, (y - y0 as f64) as f32);
        let px = |x: usize, y: usize| small.px[y * small.w + x];
        let (a, b, c, d) = (px(x0, y0), px(x1, y0), px(x0, y1), px(x1, y1));
        std::array::from_fn(|i| {
            let (top, bottom) = (a[i] + (b[i] - a[i]) * fx, c[i] + (d[i] - c[i]) * fx);
            top + (bottom - top) * fy
        })
    };
    let (w, h) = (width as usize, height as usize);
    let px = (0..h * w)
        .map(|i| {
            let (dx, dy) = ((i % w) as f64 + 0.5 - half(w), (i / w) as f64 + 0.5 - half(h));
            let (x, y) = tilt.to_canvas((half(small.w) + dx, half(small.h) + dy));
            let (cx, cy) = (half(canvas.width as usize), half(canvas.height as usize));
            at(x - cx + half(small.w), y - cy + half(small.h))
        })
        .collect();
    Small { w, h, px }
}

/// Where `crop`'s level part ([`level`]) starts on frames of `frames`
/// pixels, as the least and the most over the stacks the aligner can
/// leave, at most `1 - MIN_SIDE` of each side cut.
fn level_corner(frames: (u32, u32), crop: Rect, angle: f64) -> ((f64, f64), (f64, f64)) {
    let part = Tilt::of(Size { width: crop.width, height: crop.height }, angle).largest();
    let center = (
        f64::from(crop.x) + f64::from(crop.width) / 2.0,
        f64::from(crop.y) + f64::from(crop.height) / 2.0,
    );
    let cut = |side: u32| [(f64::from(side) * f64::from(MIN_SIDE)).ceil() as u32, side];
    let (mut least, mut most) =
        ((f64::INFINITY, f64::INFINITY), (f64::NEG_INFINITY, f64::NEG_INFINITY));
    // The corner moves evenly with the stack's size, so its ends are at
    // the sizes'.
    for width in cut(frames.0) {
        for height in cut(frames.1) {
            let (x, y) = Tilt::of(Size { width, height }, angle).to_stored(center);
            let (x, y) = (x - f64::from(part.width) / 2.0, y - f64::from(part.height) / 2.0);
            least = (least.0.min(x), least.1.min(y));
            most = (
                most.0.max(x + f64::from(frames.0 - width)),
                most.1.max(y + f64::from(frames.1 - height)),
            );
        }
    }
    (least, most)
}

/// Where the upright export sits on the frames, or at an angle its level
/// part ([`level`]), `at` in their pixels; with a crop, at the crop's
/// corner of a stack the aligner cut by at most `1 - MIN_SIDE` of each
/// side, within two measuring pixels.
pub(crate) fn placed(report: &mut Report, frames: &Frames, at: (usize, usize), reframe: &Reframe) {
    let detail = format!("at ({}, {}) on the frames", at.0, at.1);
    let Some(crop) = reframe.crop else {
        report.check("placed", true, detail);
        return;
    };
    let slack = 2.0 * frames.k as f32;
    if reframe.angle != 0.0 {
        let (least, most) = level_corner((frames.width, frames.height), crop, reframe.angle);
        let slack = f64::from(slack);
        let fits = |at: usize, least: f64, most: f64| {
            (least - slack..=most + slack).contains(&(at as f64))
        };
        report.check(
            "placed",
            fits(at.0, least.0, most.0) && fits(at.1, least.1, most.1),
            format!(
                "{detail}; the crop's level part starts from ({:.0}, {:.0}) to ({:.0}, {:.0}) \
                 of a stack cut by at most {:.0}% a side",
                least.0,
                least.1,
                most.0,
                most.1,
                100.0 * (1.0 - MIN_SIDE)
            ),
        );
        return;
    }
    let fits = |at: usize, corner: u32, side: u32| {
        let (at, corner) = (at as f32, corner as f32);
        at + slack >= corner && at <= corner + (1.0 - MIN_SIDE) * side as f32 + slack
    };
    let ok = fits(at.0, crop.x, frames.width) && fits(at.1, crop.y, frames.height);
    report.check(
        "placed",
        ok,
        format!(
            "{detail}; the crop's corner ({}, {}) of a stack cut by at most {:.0}% a side",
            crop.x,
            crop.y,
            100.0 * (1.0 - MIN_SIDE)
        ),
    );
}

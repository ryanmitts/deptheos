//! A slider's number dragged sideways: which presses become a drag, and
//! the value each place sets. Pure; the desktop app has the pointer.

use deptheos_render::slider::SliderSpec;

/// How far the pointer moves, in points, before a press on a number is a
/// drag rather than a click.
pub const THRESHOLD: f32 = 3.0;
/// Points per step of the slider.
const POINTS: f64 = 2.0;
/// What ⇧ multiplies the steps by, as it does the arrow keys'.
const TENFOLD: f64 = 10.0;

/// Whether a press at `pressed`, now at `x`, is a drag.
pub fn starts(pressed: f32, x: f32) -> bool {
    (x - pressed).abs() >= THRESHOLD
}

/// A drag of a number: the value where it started, or where ⇧ last
/// changed, and the pointer's place then.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Scrub {
    from: f64,
    at: f32,
    tenfold: bool,
}

impl Scrub {
    /// A drag from `value` starting at `x`.
    pub fn new(value: f64, x: f32, tenfold: bool) -> Self {
        Self { from: value, at: x, tenfold }
    }

    /// The pointer at `x`, with ⇧ down or not: the drag as it goes on and
    /// its value. A change of ⇧ starts again from the value there, so it
    /// never jumps.
    pub fn moved(self, x: f32, tenfold: bool, spec: &SliderSpec) -> (Self, f64) {
        let value = scrubbed(spec, self.from, x - self.at, self.tenfold);
        if tenfold == self.tenfold { (self, value) } else { (Self::new(value, x, tenfold), value) }
    }
}

/// `from` moved `points` sideways, right for more: a step of `spec` every
/// two points, or ten steps when `tenfold`, on a step and within the range.
/// Under a step, it is `from` itself, which may be between steps.
pub fn scrubbed(spec: &SliderSpec, from: f64, points: f32, tenfold: bool) -> f64 {
    let steps = (f64::from(points) / POINTS).trunc() * if tenfold { TENFOLD } else { 1.0 };
    if steps == 0.0 || !steps.is_finite() {
        return spec.clamp(from);
    }
    spec.snap(from + steps * spec.step)
}

#[cfg(test)]
mod tests {
    use deptheos_render::slider::{CONTRAST, EXPOSURE, SHARPEN_RADIUS, TEMPERATURE_KELVIN};

    use super::*;

    #[test]
    fn a_small_move_is_a_click() {
        assert!(!starts(100.0, 100.0) && !starts(100.0, 102.9) && !starts(100.0, 97.1));
        assert!(starts(100.0, 103.0) && starts(100.0, 97.0));
    }

    #[test]
    fn a_scrub_moves_by_the_sliders_steps() {
        let cases = [
            // A step every two points, either way; ten with ⇧.
            (CONTRAST, 0.0, 20.0, false, 10.0),
            (CONTRAST, 0.0, -20.0, false, -10.0),
            (CONTRAST, 0.0, 4.0, true, 20.0),
            (EXPOSURE, 0.0, 3.9, false, 0.01),
            (EXPOSURE, 0.35, -10.0, false, 0.3),
            (EXPOSURE, 0.0, 20.0, true, 1.0),
            (SHARPEN_RADIUS, 1.0, 6.0, false, 1.3),
            // Less than a step changes nothing, even between steps.
            (TEMPERATURE_KELVIN, 5201.0, 1.9, true, 5201.0),
            (TEMPERATURE_KELVIN, 5201.0, 2.0, false, 5250.0),
            // Within the range.
            (CONTRAST, 90.0, 1000.0, false, 100.0),
            (CONTRAST, -90.0, -1000.0, true, -100.0),
            (EXPOSURE, 0.5, f32::NAN, false, 0.5),
        ];
        for (spec, from, points, tenfold, want) in cases {
            let got = scrubbed(&spec, from, points, tenfold);
            assert!((got - want).abs() < 1e-9, "{from} by {points} ({tenfold}): {got}, not {want}");
        }
    }

    #[test]
    fn a_scrub_back_where_it_started_is_its_value() {
        let scrub = Scrub::new(5201.0, 50.0, false);
        let (scrub, _) = scrub.moved(90.0, false, &TEMPERATURE_KELVIN);
        assert_eq!(scrub.moved(50.0, false, &TEMPERATURE_KELVIN).1, 5201.0);
        // Past the end of the range and back too.
        let scrub = Scrub::new(90.0, 0.0, false);
        let (scrub, end) = scrub.moved(500.0, false, &CONTRAST);
        assert_eq!((end, scrub.moved(0.0, false, &CONTRAST).1), (100.0, 90.0));
    }

    #[test]
    fn shift_takes_effect_from_where_the_scrub_is() {
        let scrub = Scrub::new(0.0, 0.0, false);
        let (scrub, v) = scrub.moved(20.0, true, &CONTRAST);
        assert_eq!(v, 10.0, "no jump as ⇧ goes down");
        let (scrub, v) = scrub.moved(24.0, true, &CONTRAST);
        assert_eq!(v, 30.0);
        let (scrub, v) = scrub.moved(24.0, false, &CONTRAST);
        assert_eq!(v, 30.0, "nor as it comes up");
        assert_eq!(scrub.moved(26.0, false, &CONTRAST).1, 31.0);
    }
}

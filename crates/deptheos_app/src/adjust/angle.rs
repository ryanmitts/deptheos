//! The crop tool's angle slider (ADR-136): its numbers and words. It is
//! part of the reframe, so no [`super::Slider`]: Paste Adjustments and
//! Reset All leave it. [`super::AdjustSession::straighten`] moves it.

pub use deptheos_render::slider::ANGLE as SPEC;

use super::sliders::typed;
use crate::words::{Words, say};

/// `v` as the crop tool writes it: "+1.25°", "0.00°".
pub fn value_text(v: f64, words: &Words) -> String {
    let hundredths = (SPEC.clamp(v) * 100.0).round();
    let number = match hundredths {
        h if h > 0.0 => format!("+{:.2}", h / 100.0),
        // `+ 0.0` makes -0.0 plain 0.
        h => format!("{:.2}", h / 100.0 + 0.0),
    };
    say!(words, "adjust-value-degrees", value = number)
}

/// An angle typed, as [`super::Slider::parse`] reads a value, with or
/// without its "°". `None` if it isn't a number.
pub fn parse(text: &str) -> Option<f64> {
    typed(text, false)
}

/// Its name: "Straighten".
pub fn label(words: &Words) -> String {
    say!(words, "adjust-straighten")
}

/// What moving it does, one sentence.
pub fn help(words: &Words) -> String {
    say!(words, "adjust-straighten-help")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Platform;

    #[test]
    fn an_angle_reads_back_as_it_is_written() {
        let w = Words::english(Platform::Desktop);
        let cases = [(1.25, "+1.25°"), (-0.1, "-0.10°"), (0.0, "0.00°"), (-0.001, "0.00°")];
        for (v, text) in cases {
            assert_eq!(value_text(v, &w), text);
            assert!((parse(text).unwrap() - v).abs() < 0.005, "{text}");
        }
        assert_eq!(value_text(60.0, &w), "+45.00°");
    }

    #[test]
    fn a_typed_angle_takes_a_comma_and_a_minus_sign() {
        let cases = [
            ("\u{2212}1,25°", Some(-1.25)),
            (" 3 ° ", Some(3.0)),
            ("+2.5", Some(2.5)),
            ("1,250", Some(1.25)),
            ("1.2.3", None),
            ("°", None),
            ("", None),
            ("level", None),
        ];
        for (text, want) in cases {
            assert_eq!(parse(text), want, "{text:?}");
        }
    }
}

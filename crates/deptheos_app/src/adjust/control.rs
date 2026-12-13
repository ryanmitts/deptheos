//! What one row of Adjust's sliders moves, for every app: a slider, or
//! the crop tool's angle, which is part of the reframe.

use deptheos_render::slider::SliderSpec;

use super::angle;
use super::sliders::{Panel, Slider};
use crate::library::adjustments::RenderAdjustments;
use crate::words::Words;

/// A slider, or the crop tool's angle, which no Copy, Paste or Reset All
/// takes.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Control {
    Slider(Slider),
    Angle,
}

impl From<Slider> for Control {
    fn from(slider: Slider) -> Self {
        Self::Slider(slider)
    }
}

impl Control {
    pub fn slider(self) -> Option<Slider> {
        match self {
            Self::Slider(slider) => Some(slider),
            Self::Angle => None,
        }
    }

    pub fn spec(self, panel: &Panel) -> SliderSpec {
        match self {
            Self::Slider(slider) => slider.spec(panel),
            Self::Angle => angle::SPEC,
        }
    }

    pub fn neutral(self, panel: &Panel) -> f64 {
        match self {
            Self::Slider(slider) => slider.neutral(panel),
            Self::Angle => 0.0,
        }
    }

    /// Its value in `value`; the angle as the person sees it, clockwise.
    pub fn get(self, value: &RenderAdjustments, panel: &Panel) -> f64 {
        match self {
            Self::Slider(slider) => slider.get(&value.adjustments, panel),
            Self::Angle => value.reframe.shown_angle(),
        }
    }

    /// Whether it is at its default: its reset does nothing.
    pub fn is_default(self, value: &RenderAdjustments, panel: &Panel) -> bool {
        match self {
            Self::Slider(slider) => slider.is_neutral(&value.adjustments, panel),
            Self::Angle => value.reframe.shown_angle() == 0.0,
        }
    }

    /// Whether moving it changes nothing now (`Slider::is_inert`).
    pub fn is_inert(self, value: &RenderAdjustments, panel: &Panel) -> bool {
        self.slider().is_some_and(|s| s.is_inert(&value.adjustments, panel))
    }

    /// `v` as its row writes it: "+0.35 EV", "+1.25°".
    pub fn value_text(self, v: f64, panel: &Panel, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.value_text(v, panel, words),
            Self::Angle => angle::value_text(v, words),
        }
    }

    /// A value typed, on its step; an angle keeps its hundredths. `None`
    /// if it isn't a number.
    pub fn parse(self, text: &str, panel: &Panel) -> Option<f64> {
        match self {
            Self::Slider(slider) => Some(slider.spec(panel).snap(slider.parse(text)?)),
            Self::Angle => angle::parse(text),
        }
    }

    pub fn label(self, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.label(words),
            Self::Angle => angle::label(words),
        }
    }

    pub fn help(self, words: &Words) -> String {
        match self {
            Self::Slider(slider) => slider.help(words),
            Self::Angle => angle::help(words),
        }
    }
}

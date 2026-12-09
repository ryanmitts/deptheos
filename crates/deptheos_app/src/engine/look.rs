//! What a draw turns a stack's stored pixels into: the stack's color, the
//! render's adjustments and the output space, as one value every draw
//! takes. Unadjusted source previews, the depth map and aligned frames show
//! the stored picture, through [`Look::stored`] and [`Look::exported`] with
//! no adjustments, so a draw with none says so.

use std::sync::Arc;

use deptheos_core::io;
use deptheos_dng::{RenderParams, Temperature, WhiteXy};
use deptheos_render::dng_render::Constants;
use deptheos_render::reframe::Size;
use deptheos_render::{Adjustments, Color, Draw, OutputSpace, Reframe, WhiteBalance, resolve};
use deptheos_render::{resolve_adjusted, slider};

use crate::engine::present::display_space;
use crate::library::adjustments::RenderAdjustments;
use crate::runs::session::{CompletedStack, StackColor};

#[derive(Clone, Copy)]
pub struct Look<'a> {
    stack: &'a CompletedStack,
    adjusted: Adjusted<'a>,
    /// The window drawn, applied last: the redraw command's and Adjust's.
    reframe: Reframe,
    target: Target,
}

/// What a look does to the stored picture.
#[derive(Clone, Copy, Debug)]
enum Adjusted<'a> {
    /// Nothing: the stored picture.
    Stored,
    /// These adjustments; neutral ones draw as the stored picture does.
    Set(&'a Adjustments),
    /// These adjustments through the adjusted path even when neutral, on
    /// the GPU: the redraw command's and Adjust's.
    Redrawn(&'a Adjustments),
}

/// Where a look's colors go.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Target {
    /// The screen: its space while Color Management is on, else a
    /// standard stack's values in its own profile ([`display_space`]).
    Display,
    File(OutputSpace),
}

impl<'a> Look<'a> {
    /// The render on screen, under `adjustments`.
    pub fn shown(stack: &'a CompletedStack, adjustments: &'a Adjustments) -> Self {
        Self {
            stack,
            adjusted: Adjusted::Set(adjustments),
            reframe: Reframe::NONE,
            target: Target::Display,
        }
    }

    /// The render on screen under what it was saved with: its sliders, a
    /// vignette centered on its crop. The crop, turn and flip themselves
    /// are applied at the hand-off (`view::Framing`).
    pub fn shown_saved(stack: &'a CompletedStack, saved: &'a RenderAdjustments) -> Self {
        Self { reframe: saved.reframe, ..Self::shown(stack, &saved.adjustments) }
    }

    /// The stored picture on screen, with no adjustments: unadjusted source
    /// frames and the depth map.
    pub fn stored(stack: &'a CompletedStack) -> Self {
        Self { stack, adjusted: Adjusted::Stored, reframe: Reframe::NONE, target: Target::Display }
    }

    /// The render exported, under `adjustments` (`None`: the stored
    /// picture, as aligned frames export): a linear stack in sRGB, a
    /// standard one in its own profile.
    pub fn exported(stack: &'a CompletedStack, adjustments: Option<&'a Adjustments>) -> Self {
        let output = match stack.color {
            StackColor::Linear { .. } => OutputSpace::Srgb,
            StackColor::Srgb { .. } => OutputSpace::StackProfile,
        };
        let adjusted = adjustments.map_or(Adjusted::Stored, Adjusted::Set);
        Self { stack, adjusted, reframe: Reframe::NONE, target: Target::File(output) }
    }

    /// The render exported under what it was saved with in the Library:
    /// its adjustments and reframe, into [`Self::exported`]'s space. With
    /// none set it draws as [`Self::exported`] with no slider set.
    pub fn saved(stack: &'a CompletedStack, saved: &'a RenderAdjustments) -> Self {
        let exported = Self::exported(stack, Some(&saved.adjustments));
        Self { reframe: saved.reframe, ..exported }
    }

    /// [`Self::saved`], a RAW render in `space` (`sixteen_bit` or not),
    /// adjusted or not; a standard stack keeps its own profile, but for one
    /// drawn through tables, which writes sRGB (ADR-133).
    pub fn saved_in(
        stack: &'a CompletedStack,
        saved: &'a RenderAdjustments,
        space: crate::ExportSpace,
        sixteen_bit: bool,
    ) -> Self {
        let look = Self::saved(stack, saved);
        match stack.color {
            StackColor::Linear { .. } => {
                Self { target: Target::File(space.output(sixteen_bit)), ..look }
            }
            StackColor::Srgb { .. } => look,
        }
    }

    /// The render exported under `adjustments` and `reframe` into
    /// `output`, always through the adjusted path: the redraw command's,
    /// which shows that path before any slider is set.
    pub fn redrawn(
        stack: &'a CompletedStack,
        adjustments: &'a Adjustments,
        reframe: Reframe,
        output: OutputSpace,
    ) -> Self {
        let (adjusted, target) = (Adjusted::Redrawn(adjustments), Target::File(output));
        Self { stack, adjusted, reframe, target }
    }

    /// The render on screen in Adjust under `adjustments` and `reframe`,
    /// always through the adjusted path, so every tick and the picture it
    /// settles on draw alike (ADR-138).
    pub fn adjusting(
        stack: &'a CompletedStack,
        adjustments: &'a Adjustments,
        reframe: Reframe,
    ) -> Self {
        Self { stack, adjusted: Adjusted::Redrawn(adjustments), reframe, target: Target::Display }
    }

    /// The shader's constants it draws with, when it draws on the GPU (an
    /// Adjust look always does): for benches and probes.
    pub fn constants(&self) -> Option<Constants> {
        match self.resolve() {
            Draw::Rendered(constants) => Some(*constants),
            Draw::Stored { .. } => None,
        }
    }

    /// Whether a slider is off its default: such an export can take 16
    /// bits from an 8-bit stack.
    pub fn is_adjusted(&self) -> bool {
        match self.adjusted {
            Adjusted::Stored => false,
            Adjusted::Set(adjustments) | Adjusted::Redrawn(adjustments) => {
                !adjustments.is_neutral()
            }
        }
    }

    pub fn reframe(&self) -> Reframe {
        self.reframe
    }

    pub fn stack(&self) -> &'a CompletedStack {
        self.stack
    }

    /// The space this look's colors go to, the screen's as it is now. A
    /// standard stack's file is never in a wide space: it draws them in
    /// sRGB, which its export then says (ADR-135).
    pub fn output(&self) -> OutputSpace {
        match (self.target, &self.stack.color) {
            (Target::Display, _) => display_space(),
            (Target::File(output), StackColor::Linear { .. }) => output,
            (Target::File(output), StackColor::Srgb { .. }) => match output.wide_profile() {
                Some(_) => OutputSpace::Srgb,
                None => output,
            },
        }
    }

    /// How this look draws the stack's pixels, a vignette centered on the
    /// reframe's rectangle and turned with it.
    pub(crate) fn resolve(&self) -> Draw<'a> {
        let reframe = self.reframe;
        let picture = Size { width: self.stack.width, height: self.stack.height };
        match self.drawn() {
            Draw::Rendered(constants) if reframe.angle != 0.0 => {
                Draw::Rendered(match reframe.window(picture) {
                    Ok(window) => Box::new(constants.straightened(&reframe.tilt(picture), window)),
                    Err(_) => constants,
                })
            }
            Draw::Rendered(constants) => Draw::Rendered(match reframe.crop {
                Some(crop) => Box::new(constants.framed(crop)),
                None => constants,
            }),
            draw => draw,
        }
    }

    /// [`Self::resolve`] on the whole picture.
    fn drawn(&self) -> Draw<'a> {
        let (color, output) = (self.color(), self.output());
        let adjustments = match self.adjusted {
            Adjusted::Stored => return resolve(color, None, output),
            Adjusted::Set(adjustments) | Adjusted::Redrawn(adjustments) => adjustments,
        };
        if let Some(balanced) = self.balanced() {
            let color = Color::Linear(&balanced);
            return Draw::Rendered(resolve_adjusted(color, adjustments, output));
        }
        match self.adjusted {
            Adjusted::Redrawn(_) => Draw::Rendered(resolve_adjusted(color, adjustments, output)),
            _ => resolve(color, Some(adjustments), output),
        }
    }

    /// The white a camera RAW stack is set to, when not as shot: the DNG
    /// SDK's white point for its kelvins and tint.
    pub fn white(&self) -> Option<WhiteXy> {
        let (Adjusted::Set(adjustments) | Adjusted::Redrawn(adjustments)) = self.adjusted else {
            return None;
        };
        match (&self.stack.color, adjustments.white_balance) {
            (StackColor::Linear { .. }, WhiteBalance::Kelvin { temperature, tint }) => {
                let kelvin = slider::TEMPERATURE_KELVIN.clamp(temperature);
                let tint = slider::TINT_RAW.clamp(tint);
                Some(Temperature { kelvin, tint }.white())
            }
            _ => None,
        }
    }

    /// A camera RAW stack's color science at [`Self::white`], the stored
    /// one's if the SDK can't make it (logged).
    fn balanced(&self) -> Option<Arc<RenderParams>> {
        let StackColor::Linear { metadata, .. } = &self.stack.color else { return None };
        let white = self.white()?;
        match metadata.kept_params_at(white) {
            Ok(params) => Some(params),
            Err(e) => {
                tracing::warn!("white balance at {white:?} not rendered, drawn as shot: {e}");
                None
            }
        }
    }

    fn color(&self) -> Color<'a> {
        match &self.stack.color {
            StackColor::Linear { render_params, .. } => Color::Linear(render_params),
            StackColor::Srgb { profile, .. } => Color::Standard(profile.as_ref()),
        }
    }

    /// The ICC profile an export in this look carries: the stack's own when
    /// its values are drawn in it, a wide space's, else none (sRGB).
    pub(crate) fn icc(&self) -> Option<io::IccProfile> {
        match self.resolve().output() {
            OutputSpace::StackProfile => self.stack.profile().cloned(),
            OutputSpace::Srgb => None,
            wide @ (OutputSpace::DisplayP3 | OutputSpace::AdobeRgb | OutputSpace::ProPhoto) => {
                wide.wide_icc()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ExportSpace;

    /// A flat linear stack from a small test DNG.
    fn linear_stack(dir: &std::path::Path) -> CompletedStack {
        use deptheos_dng::test_dng::{Layout, TestDng};
        let (w, h) = (16, 16);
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
        let path = dir.join("flat.dng");
        dng.write(&path, &vec![20000u16; (w * h * 3) as usize]);
        let (image, metadata) =
            crate::decode_linear_with_metadata(&path, Default::default()).unwrap();
        let render_params = metadata.render_params().unwrap();
        CompletedStack {
            color: StackColor::Linear { metadata, render_params },
            ..CompletedStack::srgb(w, h, image.to_rgb16().into_raw(), vec![path])
        }
    }

    /// A RAW render exports in the space asked for, adjusted or not, with
    /// that space's profile.
    #[test]
    fn a_raw_render_exports_in_its_space_unadjusted() {
        let dir = tempfile::tempdir().unwrap();
        let stack = linear_stack(dir.path());
        let adjusted = RenderAdjustments {
            adjustments: Adjustments { exposure: 0.5, ..Adjustments::NEUTRAL },
            ..RenderAdjustments::NONE
        };
        for saved in [RenderAdjustments::NONE, adjusted] {
            let look = Look::saved_in(&stack, &saved, ExportSpace::DisplayP3, false);
            assert_eq!(look.resolve().output(), OutputSpace::DisplayP3, "{saved:?}");
            assert_eq!(look.icc(), Some(io::IccProfile::display_p3()), "{saved:?}");
            let look = Look::saved_in(&stack, &saved, ExportSpace::ProPhoto, true);
            assert_eq!(look.icc(), Some(io::IccProfile::pro_photo()), "{saved:?}");
        }
        let srgb = Look::saved_in(&stack, &RenderAdjustments::NONE, ExportSpace::Srgb, false);
        assert_eq!(srgb.icc(), None);
    }
}

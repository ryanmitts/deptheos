//! The resolve step: a stack's color, its adjustments and an output space
//! in, how the draw goes out. Pure, with no GPU, so a table test reads it
//! as the behavior. Each slider's law is here: what its value does to the
//! numbers the shaders take.

use deptheos_adjust::{Adjustments, WhiteBalance, slider};
use deptheos_core::io::IccProfile;
use deptheos_dng::RenderParams;

use crate::chroma::Chroma;
use crate::curve::Curve;
use crate::dng_render::{Constants, Exposure, LocalTone, Stages};

/// Where a draw's colors go. The screen is sRGB or Display P3, as the
/// display is, or a standard stack's own profile while Color Management is
/// off.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OutputSpace {
    Srgb,
    /// A standard stack's own profile, its values passed through when
    /// unadjusted; a linear stack's render is sRGB.
    StackProfile,
    /// A camera RAW stack's export spaces, each with moxcms's profile; a
    /// standard stack draws Adobe RGB and ProPhoto in sRGB. Display P3 is
    /// also a wide-gamut screen's, for either kind.
    DisplayP3,
    AdobeRgb,
    /// At 16 bits only: its gamut needs more than 8.
    ProPhoto,
}

impl OutputSpace {
    /// The ICC profile an export in this space embeds, for the wide
    /// spaces: moxcms's, dated the same each time so an export made twice
    /// is the same bytes.
    pub fn wide_icc(self) -> Option<IccProfile> {
        let profile = match self {
            Self::Srgb | Self::StackProfile => return None,
            Self::DisplayP3 => moxcms::ColorProfile::new_display_p3(),
            Self::AdobeRgb => moxcms::ColorProfile::new_adobe_rgb(),
            Self::ProPhoto => moxcms::ColorProfile::new_pro_photo_rgb(),
        };
        let mut bytes = profile.encode().ok()?;
        // moxcms's encode() stamps the current UTC time into the ICC header's
        // creation date/time (bytes 24..36), ignoring `creation_date_time`;
        // pin it to 2026-01-01 00:00:00 UTC so repeated calls match byte for byte.
        if bytes.len() >= 36 {
            bytes[24..36].copy_from_slice(&[7, 234, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0]);
        }
        IccProfile::from_bytes(bytes)
    }

    /// The wide space's profile as its ICC reads back, its colorants
    /// rounded as the file holds them: what the render encodes for.
    pub fn wide_profile(self) -> Option<moxcms::ColorProfile> {
        moxcms::ColorProfile::new_from_slice(self.wide_icc()?.bytes()).ok()
    }
}

/// A stack's color, as the draw needs it.
#[derive(Clone, Copy)]
pub enum Color<'a> {
    /// Linear camera RGB, rendered through the reference frame's color
    /// science.
    Linear(&'a RenderParams),
    /// Stored values in `profile` (`None`: sRGB).
    Standard(Option<&'a IccProfile>),
}

/// How stored pixels become the output's colors.
#[derive(Debug, PartialEq)]
pub enum Draw<'a> {
    /// On the GPU through the color render, into [`Constants::output`].
    Rendered(Box<Constants>),
    /// The stored values as they are, converted on the CPU from `profile`
    /// (`None`: sRGB) to `output`.
    Stored { profile: Option<&'a IccProfile>, output: OutputSpace },
}

impl Draw<'_> {
    /// The space the drawn values are in.
    pub fn output(&self) -> OutputSpace {
        match self {
            Draw::Rendered(constants) => constants.output(),
            Draw::Stored { output, .. } => *output,
        }
    }
}

/// How `color` draws under `adjustments` (`None`: the stored picture, as
/// source frames and Retouch show it) into `output`. A neutral adjustment
/// draws as none does: a standard stack's stored values on the CPU.
pub fn resolve<'a>(
    color: Color<'a>,
    adjustments: Option<&Adjustments>,
    output: OutputSpace,
) -> Draw<'a> {
    // A standard stack draws Adobe RGB and ProPhoto in sRGB.
    let output = match (color, output) {
        (Color::Standard(_), OutputSpace::AdobeRgb | OutputSpace::ProPhoto) => OutputSpace::Srgb,
        _ => output,
    };
    match (color, adjustments) {
        (Color::Standard(profile), None) => Draw::Stored { profile, output },
        (Color::Standard(profile), Some(a)) if a.is_neutral() => Draw::Stored { profile, output },
        (color, Some(adjustments)) => Draw::Rendered(resolve_adjusted(color, adjustments, output)),
        (color @ Color::Linear(_), None) => {
            Draw::Rendered(resolve_adjusted(color, &Adjustments::NEUTRAL, output))
        }
    }
}

/// The constants `color` draws with on the GPU under `adjustments`, neutral
/// ones too: the path an adjusted stack takes, which the tests and the
/// redraw command take for a standard stack before any slider is set.
pub fn resolve_adjusted(
    color: Color<'_>,
    adjustments: &Adjustments,
    output: OutputSpace,
) -> Box<Constants> {
    let exposure = slider::EXPOSURE.clamp(adjustments.exposure);
    let contrast = slider::CONTRAST.clamp(adjustments.contrast);
    let whites = slider::WHITES.clamp(adjustments.whites);
    let blacks = slider::BLACKS.clamp(adjustments.blacks);
    let local_tone = local_tone(
        slider::HIGHLIGHTS.clamp(adjustments.highlights),
        slider::SHADOWS.clamp(adjustments.shadows),
        slider::CLARITY.clamp(adjustments.clarity),
        slider::TEXTURE.clamp(adjustments.texture),
        sharpen(adjustments.sharpening),
        exposure,
    );
    let chroma = Chroma::new(
        slider::VIBRANCE.clamp(adjustments.vibrance),
        slider::SATURATION.clamp(adjustments.saturation),
    );
    let vignette = crate::vignette::Vig::new(
        slider::VIGNETTE.clamp(adjustments.vignette.amount),
        slider::VIGNETTE_MIDPOINT.clamp(adjustments.vignette.midpoint),
    );
    Box::new(match color {
        Color::Linear(params) => {
            // A camera RAW stack's white is in `params` (the SDK's white point).
            let baseline = params.baseline_exposure;
            let exposure = linear_exposure(exposure, baseline).or(local_tone.map(|_| Exposure {
                ramp: baseline,
                gain: 1.0,
                knee: 1.0,
            }));
            let curve = Curve::raw(contrast, whites, blacks);
            let stages =
                Stages { white_balance: None, exposure, local_tone, curve, chroma, vignette };
            Constants::linear(params, &stages, output)
        }
        Color::Standard(profile) => {
            let white_balance = relative_white_balance(adjustments.white_balance);
            let curve = Curve::standard(contrast, whites, blacks);
            let exposure = standard_exposure(exposure).or(local_tone.map(|_| Exposure {
                ramp: 0.0,
                gain: 1.0,
                knee: 1.0,
            }));
            let stages = Stages { white_balance, exposure, local_tone, curve, chroma, vignette };
            Constants::standard(profile, output, &stages)
        }
    })
}

/// A standard stack's white balance on the relative scale: one Bradford
/// adaptation in linear ProPhoto, white's largest channel kept at 1
/// (`crate::white`). As shot, or kelvins, which are a camera RAW stack's,
/// adapt nothing.
fn relative_white_balance(white_balance: WhiteBalance) -> Option<crate::white::Mat3> {
    let WhiteBalance::Relative { temperature, tint } = white_balance else { return None };
    let temperature = slider::TEMPERATURE_RELATIVE.clamp(temperature);
    let tint = slider::TINT_RELATIVE.clamp(tint);
    (temperature != 0.0 || tint != 0.0).then(|| crate::white::relative_matrix(temperature, tint))
}

/// The sliders that read neighbors, lightcraft's laws as they stand
/// (lightcraft 5bdb4e7a6 `crates/pipeline/src/finish.rs`, `FinishParams`,
/// `tone_slider`, `texture_slider`): Highlights and Clarity linear, Shadows
/// eased, a negative Texture at 0.67 of its strength, and Sharpening. The base is the
/// picture's before exposure, so exposure's stops shift it. All at 0: none,
/// and exposure's ramp keeps its clamp.
fn local_tone(
    highlights: f64,
    shadows: f64,
    clarity: f64,
    texture: f64,
    sharpen: Option<crate::local_tone::Sharpen>,
    exposure: f64,
) -> Option<LocalTone> {
    use crate::local_tone::{
        clarity_strength, highlights_strength, shadows_strength, texture_strength,
    };
    let any =
        [highlights, shadows, clarity, texture].iter().any(|&v| v != 0.0) || sharpen.is_some();
    any.then(|| LocalTone {
        highlights: highlights_strength(highlights),
        shadows: shadows_strength(shadows),
        ev: exposure as f32,
        clarity: clarity_strength(clarity),
        texture: texture_strength(texture),
        sharpen,
    })
}

/// Sharpening's numbers, lightcraft's as they stand (lightcraft 5bdb4e7a6
/// `crates/pipeline/src/finish.rs`, `FinishParams`): `None` at Amount 0.
fn sharpen(s: deptheos_adjust::Sharpening) -> Option<crate::local_tone::Sharpen> {
    crate::local_tone::Sharpen::new(
        slider::SHARPENING.clamp(s.amount),
        slider::SHARPEN_RADIUS.clamp(s.radius),
        slider::SHARPEN_DETAIL.clamp(s.detail),
        slider::SHARPEN_MASKING.clamp(s.masking),
    )
}

/// Stops below white where the shoulder starts once exposure has raised
/// the picture far past white; it fades in from a clamp at white as the
/// raise grows ([`knee`]): lightcraft's `GENERIC_KNEE_STOPS` (craft-libs
/// b2d2a1e94 `crates/develop/src/tone.rs`).
pub const SHOULDER_STOPS: f64 = 0.5;

/// The shoulder's knee when exposure raises the picture `raised` stops
/// past what was white: 1 (a clamp) at none, approaching
/// [`SHOULDER_STOPS`] below white as it grows.
fn knee(raised: f64) -> f64 {
    let raised = raised.max(0.0);
    (-SHOULDER_STOPS * (1.0 - (-raised).exp2())).exp2()
}

/// Exposure on a linear stack: `stops` on top of its `baseline`. The law
/// is on the total: the SDK's ramp and darkening curve take as much of it
/// as they can, never less than the baseline's own darkening, and a linear
/// gain takes the rest, so a positive slider renders as the SDK's exposure
/// does and a negative one darkens white as well. The shoulder takes only
/// what is raised past the baseline's own white.
fn linear_exposure(stops: f64, baseline: f64) -> Option<Exposure> {
    if stops == 0.0 {
        return None;
    }
    let total = baseline + stops;
    let ramp = total.max(baseline.min(0.0));
    let raised = ramp.max(0.0) - baseline.max(0.0);
    Some(Exposure { ramp, gain: (total - ramp).exp2(), knee: knee(raised) })
}

/// Exposure on a standard stack: a linear gain of `stops`, its shoulder
/// taking what passes white.
fn standard_exposure(stops: f64) -> Option<Exposure> {
    (stops != 0.0).then(|| Exposure { ramp: 0.0, gain: stops.exp2(), knee: knee(stops) })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params() -> RenderParams {
        RenderParams { baseline_exposure: 0.35, ..RenderParams::srgb_identity() }
    }

    /// Neutral draws exactly as no adjustments, for both kinds and every
    /// output.
    #[test]
    fn neutral_is_none() {
        let (params, profile) = (params(), IccProfile::adobe_rgb_compatible());
        let outputs = [OutputSpace::Srgb, OutputSpace::StackProfile];
        for color in
            [Color::Linear(&params), Color::Standard(None), Color::Standard(Some(&profile))]
        {
            for output in outputs {
                let neutral = resolve(color, Some(&Adjustments::NEUTRAL), output);
                assert_eq!(neutral, resolve(color, None, output));
                // Vignette's Midpoint alone changes nothing.
                let vignette = deptheos_adjust::Vignette { amount: 0.0, midpoint: 85.0 };
                let midpoint = Adjustments { vignette, ..Adjustments::NEUTRAL };
                assert_eq!(resolve(color, Some(&midpoint), output), resolve(color, None, output));
            }
        }
    }

    /// A linear stack renders on the GPU whatever the output, from its own
    /// parameters; a standard one draws as stored, toward the output.
    #[test]
    fn each_kind_draws_its_way() {
        let (params, profile) = (params(), IccProfile::adobe_rgb_compatible());
        let srgb = OutputSpace::Srgb;
        assert_eq!(
            resolve(Color::Linear(&params), None, srgb),
            Draw::Rendered(Box::new(Constants::linear(
                &params,
                &Stages::default(),
                OutputSpace::Srgb
            )))
        );
        assert_ne!(
            resolve(Color::Linear(&params), None, srgb),
            resolve(Color::Linear(&RenderParams::srgb_identity()), None, srgb)
        );
        let own = OutputSpace::StackProfile;
        assert_eq!(
            resolve(Color::Standard(Some(&profile)), None, own),
            Draw::Stored { profile: Some(&profile), output: own }
        );
    }

    /// Exposure takes the total: the SDK's ramp and darkening curve as far
    /// as they go, a gain for the rest, the shoulder for what is raised
    /// past white.
    /// A linear stack draws into a wide space, whose profile reads back
    /// with its own primaries; a standard stack draws Display P3, a
    /// screen's, and the others in sRGB.
    #[test]
    fn the_wide_spaces_are_a_linear_stacks() {
        let (params, profile) = (params(), IccProfile::adobe_rgb_compatible());
        let colorants = |p: &moxcms::ColorProfile| {
            [p.red_colorant, p.green_colorant, p.blue_colorant].map(|c| [c.x, c.y, c.z])
        };
        for wide in [OutputSpace::DisplayP3, OutputSpace::AdobeRgb, OutputSpace::ProPhoto] {
            let linear = resolve(Color::Linear(&params), None, wide);
            assert_eq!(linear.output(), wide);
            let drawn = match wide {
                OutputSpace::DisplayP3 => wide,
                _ => OutputSpace::Srgb,
            };
            let standard = resolve(Color::Standard(Some(&profile)), None, wide);
            assert_eq!(standard.output(), drawn);
            let adjusted = Adjustments { exposure: 1.0, ..Adjustments::NEUTRAL };
            let standard = resolve(Color::Standard(Some(&profile)), Some(&adjusted), wide);
            assert_eq!(standard.output(), drawn);
            let read = wide.wide_profile().unwrap();
            let made = match wide {
                OutputSpace::DisplayP3 => moxcms::ColorProfile::new_display_p3(),
                OutputSpace::AdobeRgb => moxcms::ColorProfile::new_adobe_rgb(),
                _ => moxcms::ColorProfile::new_pro_photo_rgb(),
            };
            // s15Fixed16 in the file.
            let (read, made) = (colorants(&read), colorants(&made));
            let gap =
                read.as_flattened().iter().zip(made.as_flattened()).map(|(a, b)| (a - b).abs());
            assert!(gap.fold(0.0, f64::max) < 1e-4, "{wide:?}: {read:?} {made:?}");
        }
        assert_eq!(OutputSpace::Srgb.wide_icc(), None);
    }

    #[test]
    fn exposure_is_a_law_on_the_total() {
        let e = |stops, baseline| linear_exposure(stops, baseline).unwrap();
        let close = |a: f64, b: f64| (a - b).abs() < 1e-12;
        assert_eq!(linear_exposure(0.0, 0.35), None);
        // Raised: the SDK's own exposure at the total, whatever its sign.
        for (stops, baseline) in [(1.0, 0.35), (0.3, -0.5), (1.0, -0.5)] {
            let got = e(stops, baseline);
            assert!(close(got.ramp, baseline + stops) && close(got.gain, 1.0), "{got:?}");
        }
        assert!(e(1.0, -0.5).knee < 1.0 && close(e(0.3, -0.5).knee, 1.0));
        // Lowered: the ramp unclipped down to a total of 0, then a gain;
        // a negative baseline keeps its own darkening.
        let lowered = e(-0.35, 0.35);
        assert!(close(lowered.ramp, 0.0) && close(lowered.gain, 1.0) && close(lowered.knee, 1.0));
        let darker = e(-1.0, 0.35);
        assert!(close(darker.ramp, 0.0) && close(darker.gain, (-0.65f64).exp2()));
        let negative = e(-1.0, -0.5);
        assert!(close(negative.ramp, -0.5) && close(negative.gain, 0.5));
        // The shoulder fades in from a clamp and never passes its reach.
        assert!(close(knee(0.0), 1.0) && knee(0.01) < 1.0 && knee(0.01) > 0.99);
        assert!(knee(40.0) > (-SHOULDER_STOPS).exp2() - 1e-9);
        assert_eq!(standard_exposure(0.0), None);
        assert!(close(standard_exposure(-1.0).unwrap().gain, 0.5));
        assert!(close(standard_exposure(-1.0).unwrap().knee, 1.0));
    }

    /// The adjusted path draws a matrix-and-curves standard stack on the
    /// GPU, in its own profile when asked, with no CPU pass first.
    #[test]
    fn an_adjusted_standard_stack_draws_on_the_gpu() {
        let profile = IccProfile::adobe_rgb_compatible();
        let neutral = Adjustments::NEUTRAL;
        for (output, drawn) in [
            (OutputSpace::StackProfile, OutputSpace::StackProfile),
            (OutputSpace::Srgb, OutputSpace::Srgb),
        ] {
            let constants = resolve_adjusted(Color::Standard(Some(&profile)), &neutral, output);
            assert_eq!(constants.output(), drawn);
            assert!(constants.linearizer().is_none());
        }
    }

    /// Constants taken into sRGB are those resolved for it, from every
    /// space and for each kind.
    #[test]
    fn constants_taken_into_srgb_are_those_resolved_for_it() {
        let (params, profile) = (params(), IccProfile::adobe_rgb_compatible());
        let adjustments = Adjustments {
            exposure: 0.7,
            contrast: 20.0,
            shadows: 30.0,
            saturation: 10.0,
            ..Adjustments::NEUTRAL
        };
        let outputs = [OutputSpace::Srgb, OutputSpace::StackProfile, OutputSpace::DisplayP3];
        for color in
            [Color::Linear(&params), Color::Standard(None), Color::Standard(Some(&profile))]
        {
            let srgb = resolve_adjusted(color, &adjustments, OutputSpace::Srgb);
            for output in outputs {
                let taken = resolve_adjusted(color, &adjustments, output).in_srgb();
                assert_eq!(taken, *srgb, "{output:?}");
            }
        }
    }
}

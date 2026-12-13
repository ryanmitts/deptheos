//! The color space of a stack of standard images.
//!
//! Standard frames stack on their stored values, so a stack is in its first
//! frame's color space and its exports must say so. A frame's space comes
//! from its [`ColorTag`]; sRGB or no space is `None`. A gray frame's space
//! is RGB from its gray curve, a linear frame's its primaries on sRGB's
//! curve (ADR-132, [`super::input`]).

use std::fmt;
use std::sync::Arc;

use super::input::{ColorTag, Refused};

/// An RGB ICC profile, not sRGB, that a stack's pixels are encoded in.
#[derive(Clone, PartialEq, Eq)]
pub struct IccProfile(Arc<[u8]>);

impl fmt::Debug for IccProfile {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "IccProfile({:?}, {} bytes)", self.name(), self.0.len())
    }
}

/// The profile header's color space for RGB data.
const RGB_SPACE: &[u8; 4] = b"RGB ";

impl IccProfile {
    /// `bytes` as a profile when they are an ICC profile for RGB data;
    /// `None` for anything else (grayscale, CMYK, Lab, malformed).
    pub fn from_bytes(bytes: Vec<u8>) -> Option<Self> {
        let header_ok = bytes.len() >= 128
            && &bytes[36..40] == b"acsp"
            && &bytes[16..20] == RGB_SPACE
            && u32::from_be_bytes(bytes[0..4].try_into().ok()?) as usize <= bytes.len();
        header_ok.then(|| Self(bytes.into()))
    }

    /// The profile's bytes, as embedded in a file.
    pub fn bytes(&self) -> &[u8] {
        &self.0
    }

    /// The profile's description, for messages; `None` when it has none.
    pub fn name(&self) -> Option<String> {
        profile_description(&self.0)
    }

    /// Whether `self` and `other` describe the same color space: the same
    /// bytes, or the same primaries and tone curves (one space written by
    /// two programs differs in its description and dates).
    pub(crate) fn same_space(&self, other: &Self) -> bool {
        self.0 == other.0
            || matches!(
                (Colorimetry::of_bytes(&self.0), Colorimetry::of_bytes(&other.0)),
                (Some(a), Some(b)) if a.matches(&b)
            )
    }

    /// A profile for Adobe RGB (1998), for in-camera Adobe RGB JPEGs, which
    /// carry none. Written from the published primaries, white and gamma,
    /// since Adobe's may not be redistributed; version 2, which every
    /// color-managed reader takes (Firefox ignores version 4).
    pub fn adobe_rgb_compatible() -> Self {
        Self(ADOBE_RGB_V2.into())
    }

    /// A version 2 profile for Display P3, for exports in that space.
    pub fn display_p3() -> Self {
        Self(DISPLAY_P3_V2.into())
    }

    /// A version 2 profile for ProPhoto RGB, for exports in that space.
    pub fn pro_photo() -> Self {
        Self(PRO_PHOTO_V2.into())
    }

    /// Whether this profile is sRGB's space, under another name.
    fn is_srgb(&self) -> bool {
        Colorimetry::of_bytes(&self.0).is_some_and(|c| c.matches(&Colorimetry::srgb()))
    }

    /// The profile parsed, for a conversion into its space.
    pub(super) fn parsed(&self) -> Option<moxcms::ColorProfile> {
        moxcms::ColorProfile::new_from_slice(&self.0).ok()
    }
}

/// The description an ICC profile (of any color space) gives itself, for
/// messages; `None` when it gives none (the front ends word that).
fn profile_description(bytes: &[u8]) -> Option<String> {
    use moxcms::ProfileText;
    let description =
        moxcms::ColorProfile::new_from_slice(bytes).ok().and_then(|p| match p.description? {
            ProfileText::PlainString(s) => Some(s),
            ProfileText::Localizable(strings) => strings.into_iter().next().map(|s| s.value),
            ProfileText::Description(d) => Some(d.ascii_string),
        });
    description.map(|s| s.trim_end_matches('\0').trim().to_owned()).filter(|s| !s.is_empty())
}

/// A 16-bit RGB conversion for the screen (relative colorimetric,
/// clipping): from a profile's space to sRGB or Display P3, or from sRGB to
/// Display P3. Exports keep the profile.
#[derive(Clone)]
pub struct RgbConversion(Arc<moxcms::Transform16BitExecutor>);

impl fmt::Debug for RgbConversion {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("RgbConversion")
    }
}

impl IccProfile {
    /// The conversion from this profile to sRGB; `None` when the profile
    /// cannot be built into one (then its pixels are shown as they are).
    pub fn to_srgb(&self) -> Option<RgbConversion> {
        let source = moxcms::ColorProfile::new_from_slice(&self.0).ok()?;
        RgbConversion::between(&source, &moxcms::ColorProfile::new_srgb())
    }

    /// [`Self::to_srgb`], to Display P3.
    pub fn to_display_p3(&self) -> Option<RgbConversion> {
        let source = moxcms::ColorProfile::new_from_slice(&self.0).ok()?;
        RgbConversion::between(&source, &moxcms::ColorProfile::new_display_p3())
    }
}

impl RgbConversion {
    /// sRGB's values in Display P3.
    pub fn srgb_to_display_p3() -> Option<Self> {
        let p3 = moxcms::ColorProfile::new_display_p3();
        Self::between(&moxcms::ColorProfile::new_srgb(), &p3)
    }

    /// Display P3's values in sRGB, clipped.
    pub fn display_p3_to_srgb() -> Option<Self> {
        let srgb = moxcms::ColorProfile::new_srgb();
        Self::between(&moxcms::ColorProfile::new_display_p3(), &srgb)
    }

    fn between(source: &moxcms::ColorProfile, target: &moxcms::ColorProfile) -> Option<Self> {
        let options = moxcms::TransformOptions {
            rendering_intent: moxcms::RenderingIntent::RelativeColorimetric,
            ..Default::default()
        };
        let layout = moxcms::Layout::Rgb;
        source.create_transform_16bit(layout, target, layout, options).ok().map(Self)
    }

    /// `src`, interleaved RGB, converted into `dst` (the same length).
    pub fn convert(&self, src: &[u16], dst: &mut [u16]) {
        if self.0.transform(src, dst).is_err() {
            dst.copy_from_slice(src);
        }
    }
}

/// What a frame's [`ColorTag`] makes of its stored values, from its
/// header alone ([`source_space`]).
pub(super) struct SourceSpace {
    /// The stored values' space, gray expanded to RGB.
    pub source: moxcms::ColorProfile,
    /// Linear light (identity curves), which the stage encodes to sRGB's
    /// curve.
    pub linear: bool,
    /// The space the frame comes out in unconverted (a linear one on sRGB's
    /// curve); `None` for sRGB.
    pub encoded: Option<IccProfile>,
}

/// The [`SourceSpace`] of a frame tagged `color`. An unreadable or
/// mismatched tag counts as none; an HDR transfer is refused.
pub(super) fn source_space(
    color: &ColorTag,
    gray: bool,
    float: bool,
) -> std::result::Result<SourceSpace, Refused> {
    use moxcms::{ColorProfile, DataColorSpace};
    let untagged = || if float { linear_srgb() } else { ColorProfile::new_srgb() };
    let (source, kept) = match color {
        ColorTag::Icc(bytes) => match ColorProfile::new_from_slice(bytes) {
            Ok(profile) => {
                refuse_hdr(profile.cicp.map(|c| c.transfer_characteristics as u8))?;
                match (profile.color_space, gray) {
                    (DataColorSpace::Rgb, false) => (profile, Some(bytes.clone())),
                    (DataColorSpace::Gray, true) => match profile.gray_trc {
                        Some(trc) => (from_gray(trc), None),
                        None => (untagged(), None),
                    },
                    (space, _) => {
                        tracing::debug!(
                            "ignoring an embedded {space:?} profile on a frame of other data"
                        );
                        (untagged(), None)
                    }
                }
            }
            Err(e) => {
                tracing::debug!("ignoring an embedded ICC profile that can't be read: {e}");
                (untagged(), None)
            }
        },
        &ColorTag::Cicp { primaries, transfer, full_range } => {
            refuse_hdr(Some(transfer))?;
            match cicp_profile(primaries, transfer) {
                // Narrow range is video's: read as untagged rather than with
                // its blacks and whites left unexpanded.
                _ if !full_range => {
                    tracing::debug!("ignoring narrow-range cICP {primaries}/{transfer}");
                    (untagged(), None)
                }
                Some(profile) if gray => (from_gray(profile.red_trc.expect("a curve")), None),
                Some(profile) => (profile, None),
                None => {
                    tracing::debug!("ignoring cICP {primaries}/{transfer}: no space this reads");
                    (untagged(), None)
                }
            }
        }
        &ColorTag::PngChunks { srgb, gamma, chromaticities } => {
            (png_chunk_profile(srgb, gamma, if gray { None } else { chromaticities }), None)
        }
        ColorTag::DcfAdobeRgb if !gray => {
            let bytes = IccProfile::adobe_rgb_compatible().bytes().to_vec();
            (ColorProfile::new_from_slice(&bytes).expect("the shipped profile reads"), Some(bytes))
        }
        ColorTag::DcfAdobeRgb | ColorTag::Untagged => (untagged(), None),
    };
    let linear = [&source.red_trc, &source.green_trc, &source.blue_trc]
        .iter()
        .all(|trc| trc.as_ref().is_some_and(is_identity));
    let encoded = if linear {
        let mut encoded = ColorProfile::new_srgb();
        encoded.red_colorant = source.red_colorant;
        encoded.green_colorant = source.green_colorant;
        encoded.blue_colorant = source.blue_colorant;
        encoded.media_white_point = source.media_white_point;
        encoded.cicp = None;
        made(encoded, "Linear frame, encoded to the sRGB curve")
    } else {
        match kept {
            Some(bytes) => IccProfile::from_bytes(bytes).filter(|p| !p.is_srgb()),
            None => made(source.clone(), "Frame color space"),
        }
    };
    Ok(SourceSpace { source, linear, encoded })
}

/// The RGB space a host decoder decoded a frame into, as the platform
/// reports it. The host adapts the colorants to D50 (Bradford); the engine
/// adapts nothing further.
#[derive(Clone, Debug, PartialEq)]
pub struct HostSpace {
    /// For messages, as the platform names it.
    pub name: String,
    /// Red's, green's and blue's XYZ, adapted to D50.
    pub colorants: [[f32; 3]; 3],
    /// From stored to linear, ICC's parametric curve `g, a, b, c, d, e, f`:
    /// `(a·x + b)^g + e` from `d` up, `c·x + f` below.
    pub curve: [f64; 7],
}

impl HostSpace {
    /// The tag of pixels in this space from a file whose own profile is
    /// `file`: that profile when it describes this space, else none for
    /// 8-bit sRGB (untagged floats are linear), else one made for this
    /// space. An HDR transfer in the file's profile is refused.
    pub fn tag(&self, file: Option<Vec<u8>>, float: bool) -> Result<ColorTag, Refused> {
        let space = self.profile();
        let colorimetry = Colorimetry::of(&space);
        let parsed = file.map(|b| (moxcms::ColorProfile::new_from_slice(&b), b));
        if let Some((Ok(parsed), bytes)) = parsed {
            refuse_hdr(parsed.cicp.map(|c| c.transfer_characteristics as u8))?;
            let describes = parsed.color_space == moxcms::DataColorSpace::Rgb
                && matches!(
                    (Colorimetry::of(&parsed), &colorimetry),
                    (Some(a), Some(b)) if a.matches(b)
                );
            if describes {
                tracing::debug!("the file's profile describes {}", self.name);
                return Ok(ColorTag::Icc(bytes));
            }
        }
        if !float && colorimetry.is_some_and(|c| c.matches(&Colorimetry::srgb())) {
            return Ok(ColorTag::Untagged);
        }
        tracing::debug!("a profile made for {}", self.name);
        Ok(ColorTag::Icc(space.encode().expect("a matrix and parametric curves encode")))
    }

    /// A version 4 profile of this space, white D50, its curve the shortest
    /// parametric function that holds it.
    fn profile(&self) -> moxcms::ColorProfile {
        let [g, a, b, c, d, e, f] = self.curve;
        let curve: Vec<f32> = if [a, b, c, d, e, f] == [1.0, 0.0, 0.0, 0.0, 0.0, 0.0] {
            vec![g]
        } else if e == 0.0 && f == 0.0 {
            vec![g, a, b, c, d]
        } else {
            vec![g, a, b, c, d, e, f]
        }
        .into_iter()
        .map(|v| v as f32)
        .collect();
        let xyz = |[x, y, z]: [f32; 3]| moxcms::Xyzd::new(x.into(), y.into(), z.into());
        let [red, green, blue] = self.colorants;
        let mut profile = moxcms::ColorProfile::new_srgb();
        profile.red_colorant = xyz(red);
        profile.green_colorant = xyz(green);
        profile.blue_colorant = xyz(blue);
        profile.red_trc = Some(moxcms::ToneReprCurve::Parametric(curve.clone()));
        profile.green_trc = Some(moxcms::ToneReprCurve::Parametric(curve.clone()));
        profile.blue_trc = Some(moxcms::ToneReprCurve::Parametric(curve));
        profile.media_white_point = Some(profile.white_point);
        profile.chromatic_adaptation = None;
        profile.cicp = None;
        profile.description = Some(moxcms::ProfileText::PlainString(self.name.clone()));
        profile.copyright = None;
        profile
    }
}

/// An HDR transfer (PQ, HLG) refused.
fn refuse_hdr(transfer: Option<u8>) -> std::result::Result<(), Refused> {
    use moxcms::TransferCharacteristics::{Hlg, Smpte2084};
    match transfer {
        Some(t) if t == Smpte2084 as u8 || t == Hlg as u8 => Err(Refused::Hdr),
        _ => Ok(()),
    }
}

/// The profile of a PNG's `cICP` (an RGB one; full range, the only kind a
/// PNG holds); `None` for code points with no primaries or curve here.
fn cicp_profile(primaries: u8, transfer: u8) -> Option<moxcms::ColorProfile> {
    let cicp = moxcms::CicpProfile {
        color_primaries: primaries.try_into().ok()?,
        transfer_characteristics: transfer.try_into().ok()?,
        matrix_coefficients: moxcms::MatrixCoefficients::Bt709,
        full_range: true,
    };
    // Code points this reads: primaries and a curve.
    let _: moxcms::ColorPrimaries = cicp.color_primaries.try_into().ok()?;
    let _: moxcms::ToneReprCurve = cicp.transfer_characteristics.try_into().ok()?;
    let mut profile = moxcms::ColorProfile::new_srgb();
    profile.update_rgb_colorimetry_from_cicp(cicp);
    // The curve made, not the code points, says what it is from here on.
    profile.cicp = None;
    Some(profile)
}

/// sRGB's primaries with a gray curve on each channel, so gray expanded to
/// R = G = B keeps its meaning.
fn from_gray(trc: moxcms::ToneReprCurve) -> moxcms::ColorProfile {
    let mut profile = moxcms::ColorProfile::new_srgb();
    profile.red_trc = Some(trc.clone());
    profile.green_trc = Some(trc.clone());
    profile.blue_trc = Some(trc);
    profile.cicp = None;
    profile
}

/// `profile` as one a stack carries, described as `description`; `None`
/// when it is sRGB, or can't be written.
fn made(mut profile: moxcms::ColorProfile, description: &str) -> Option<IccProfile> {
    if Colorimetry::of(&profile).is_some_and(|c| c.matches(&Colorimetry::srgb())) {
        return None;
    }
    profile.description = Some(moxcms::ProfileText::PlainString(description.into()));
    IccProfile::from_bytes(profile.encode().ok()?)
}

/// Whether a tone curve is the identity, to the tolerance spaces are
/// matched to.
fn is_identity(trc: &moxcms::ToneReprCurve) -> bool {
    (0..Colorimetry::SAMPLES).all(|i| {
        let x = i as f32 / (Colorimetry::SAMPLES - 1) as f32;
        eval_trc(trc, x).is_some_and(|y| (y - x).abs() <= Colorimetry::CURVE_TOLERANCE)
    })
}

/// A PNG's `sRGB`, `gAMA` and `cHRM` chunks as a profile, `sRGB` first by
/// the PNG specification. Gamma 1/2.2 (to 1%) counts as sRGB's curve.
fn png_chunk_profile(
    srgb: bool,
    gamma: Option<f32>,
    chromaticities: Option<[(f32, f32); 4]>,
) -> moxcms::ColorProfile {
    use moxcms::{Chromaticity, ColorPrimaries, ColorProfile};
    let mut profile = ColorProfile::new_srgb();
    if srgb {
        return profile;
    }
    // A file gamma of 0 or past 10 is no gamma at all.
    let gamma = gamma.filter(|g| *g > 0.0 && *g <= 10.0);
    let chromaticities = chromaticities.filter(|c| {
        c.iter()
            .all(|&(x, y)| x.is_finite() && y.is_finite() && (0.0..=1.0).contains(&x) && y > 0.0)
    });
    if let Some([white, red, green, blue]) = chromaticities {
        let xy = |(x, y): (f32, f32)| Chromaticity::new(x, y);
        let primaries = ColorPrimaries { red: xy(red), green: xy(green), blue: xy(blue) };
        profile.update_rgb_colorimetry(xy(white).to_xyyb(), primaries);
        profile.media_white_point = Some(xy(white).to_xyzd());
    }
    // sRGB's own curve stands for the gamma 1/2.2 beside it.
    if let Some(gamma) = gamma.filter(|g| (g * 2.2 - 1.0).abs() > 0.01) {
        // The file gamma is the encoding exponent.
        let curve = moxcms::curve_from_gamma(1.0 / gamma);
        profile.red_trc = Some(curve.clone());
        profile.green_trc = Some(curve.clone());
        profile.blue_trc = Some(curve);
    }
    profile.cicp = None;
    profile
}

/// The profile assumed for floating-point values that come without one:
/// linear light with sRGB's primaries, as 32-bit editors write them.
fn linear_srgb() -> moxcms::ColorProfile {
    let mut profile = moxcms::ColorProfile::new_srgb();
    let linear = moxcms::curve_from_gamma(1.0);
    profile.red_trc = Some(linear.clone());
    profile.green_trc = Some(linear.clone());
    profile.blue_trc = Some(linear);
    profile.cicp = None;
    profile
}

/// What makes a matrix/tone-curve profile's color space: its colorant
/// matrix and its three tone curves, sampled.
struct Colorimetry {
    colorants: [[f64; 3]; 3],
    curves: [[f32; Self::SAMPLES]; 3],
}

impl Colorimetry {
    const SAMPLES: usize = 17;
    /// Primaries match to this (in XYZ), curves to this (0–1). Far looser
    /// than the profiles' fixed-point rounding, far tighter than any two
    /// distinct working spaces.
    const COLORANT_TOLERANCE: f64 = 2e-3;
    const CURVE_TOLERANCE: f32 = 2e-3;

    fn srgb() -> Self {
        Self::of(&moxcms::ColorProfile::new_srgb()).expect("sRGB is a matrix and tone curves")
    }

    fn of_bytes(bytes: &[u8]) -> Option<Self> {
        Self::of(&moxcms::ColorProfile::new_from_slice(bytes).ok()?)
    }

    /// `None` for a profile that is not a plain matrix and tone curves,
    /// such as one that also carries tables, which readers use instead.
    fn of(profile: &moxcms::ColorProfile) -> Option<Self> {
        let tables = [
            &profile.lut_a_to_b_perceptual,
            &profile.lut_a_to_b_colorimetric,
            &profile.lut_a_to_b_saturation,
            &profile.lut_b_to_a_perceptual,
            &profile.lut_b_to_a_colorimetric,
            &profile.lut_b_to_a_saturation,
        ];
        if tables.iter().any(|t| t.is_some()) {
            return None;
        }
        let trcs = [&profile.red_trc, &profile.green_trc, &profile.blue_trc];
        let mut curves = [[0.0; Self::SAMPLES]; 3];
        for (curve, trc) in curves.iter_mut().zip(trcs) {
            let trc = trc.as_ref()?;
            for (i, sample) in curve.iter_mut().enumerate() {
                *sample = eval_trc(trc, i as f32 / (Self::SAMPLES - 1) as f32)?;
            }
        }
        Some(Self { colorants: profile.colorant_matrix().v, curves })
    }

    fn matches(&self, other: &Self) -> bool {
        let colorants = self.colorants.iter().flatten().zip(other.colorants.iter().flatten());
        let curves = self.curves.iter().flatten().zip(other.curves.iter().flatten());
        colorants.into_iter().all(|(a, b)| (a - b).abs() <= Self::COLORANT_TOLERANCE)
            && curves.into_iter().all(|(a, b)| (a - b).abs() <= Self::CURVE_TOLERANCE)
    }
}

/// A tone curve at `x` (0–1).
fn eval_trc(trc: &moxcms::ToneReprCurve, x: f32) -> Option<f32> {
    use moxcms::ToneReprCurve::{Lut, Parametric};
    Some(match trc {
        Lut(table) if table.is_empty() => x,
        Lut(table) if table.len() == 1 => x.powf(f32::from(table[0]) / 256.0),
        Lut(table) => {
            let at = x * (table.len() - 1) as f32;
            let i = (at.floor() as usize).min(table.len() - 2);
            let t = at - i as f32;
            (f32::from(table[i]) * (1.0 - t) + f32::from(table[i + 1]) * t) / 65535.0
        }
        Parametric(params) => moxcms::ParametricCurve::new(params)?.eval(x),
    })
}

/// A version 2 ICC profile for Adobe RGB (1998): moxcms's D50-adapted
/// colorants, D65 media white, one gamma of 563/256, no date.
const ADOBE_RGB_V2: &[u8] = include_bytes!("adobe_rgb_v2.icc");

/// A version 2 ICC profile for Display P3: moxcms's D50-adapted colorants,
/// D65 media white, sRGB's curve as a 1024-entry table, no date.
const DISPLAY_P3_V2: &[u8] = include_bytes!("display_p3_v2.icc");

/// A version 2 ICC profile for ProPhoto RGB: moxcms's colorants, D50 media
/// white, one gamma of 461/256, no date.
const PRO_PHOTO_V2: &[u8] = include_bytes!("pro_photo_v2.icc");

#[cfg(test)]
mod tests {
    use super::*;

    fn encoded(profile: moxcms::ColorProfile) -> Vec<u8> {
        profile.encode().expect("moxcms encodes its own profiles")
    }

    const D65: moxcms::Xyzd = moxcms::Xyzd { x: 0.95045, y: 1.0, z: 1.08905 };
    const D50: moxcms::Xyzd = moxcms::Xyzd { x: 0.9642, y: 1.0, z: 0.8249 };

    /// A version 2 matrix and curves display profile, as the shipped ones
    /// are laid out: `desc`, `cprt`, `wtpt`, the three colorants, and one
    /// `curv` the three channels share (one entry: a gamma in u8Fixed8).
    fn v2_profile(
        description: &str,
        made: &moxcms::ColorProfile,
        white: moxcms::Xyzd,
        curve: &[u16],
    ) -> Vec<u8> {
        let xyz = |c: moxcms::Xyzd| {
            let mut b = b"XYZ \0\0\0\0".to_vec();
            for v in [c.x, c.y, c.z] {
                b.extend(((v * 65536.0).round() as i32).to_be_bytes());
            }
            b
        };
        let mut desc = b"desc\0\0\0\0".to_vec();
        desc.extend((description.len() as u32 + 1).to_be_bytes());
        desc.extend(description.as_bytes());
        desc.push(0);
        // No Unicode or ScriptCode description.
        desc.extend([0; 8 + 3 + 67]);
        let cprt = b"text\0\0\0\0Public domain\0".to_vec();
        let mut curv = b"curv\0\0\0\0".to_vec();
        curv.extend((curve.len() as u32).to_be_bytes());
        curve.iter().for_each(|v| curv.extend(v.to_be_bytes()));
        let tags: [(&[u8; 4], Vec<u8>); 7] = [
            (b"desc", desc),
            (b"cprt", cprt),
            (b"wtpt", xyz(white)),
            (b"rXYZ", xyz(made.red_colorant)),
            (b"gXYZ", xyz(made.green_colorant)),
            (b"bXYZ", xyz(made.blue_colorant)),
            (b"rTRC", curv),
        ];
        let mut table = Vec::new();
        let mut data = Vec::new();
        let start = 128 + 4 + 12 * (tags.len() + 2);
        for (signature, bytes) in tags {
            let entry = [(start + data.len()) as u32, bytes.len() as u32];
            let signatures: &[&[u8; 4]] =
                if signature == b"rTRC" { &[b"rTRC", b"gTRC", b"bTRC"] } else { &[signature] };
            for signature in signatures {
                table.extend(*signature);
                entry.iter().for_each(|v| table.extend(v.to_be_bytes()));
            }
            data.extend(bytes);
            data.resize(data.len().next_multiple_of(4), 0);
        }
        let mut header = [0u8; 128];
        header[0..4].copy_from_slice(&((start + data.len()) as u32).to_be_bytes());
        header[8..12].copy_from_slice(&[2, 0x10, 0, 0]);
        header[12..24].copy_from_slice(b"mntrRGB XYZ ");
        header[36..40].copy_from_slice(b"acsp");
        // The PCS illuminant, D50.
        header[68..80].copy_from_slice(&[0, 0, 0xf6, 0xd6, 0, 1, 0, 0, 0, 0, 0xd3, 0x2d]);
        let count = (table.len() / 12) as u32;
        [&header[..], &count.to_be_bytes(), &table, &data].concat()
    }

    /// sRGB's curve, sampled for a `curv` table.
    fn srgb_table() -> Vec<u16> {
        (0..1024)
            .map(|i| {
                let v = f64::from(i) / 1023.0;
                let y = if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) };
                (y * 65535.0).round() as u16
            })
            .collect()
    }

    /// Each shipped profile is [`v2_profile`]'s, bit for bit. Run with
    /// `DEPTHEOS_WRITE_ICC=1` to write them again.
    #[test]
    fn the_shipped_profiles_are_made_here() {
        let made = [
            (
                "adobe_rgb_v2.icc",
                ADOBE_RGB_V2,
                v2_profile(
                    "Compatible with Adobe RGB (1998)",
                    &moxcms::ColorProfile::new_adobe_rgb(),
                    D65,
                    &[563],
                ),
            ),
            (
                "display_p3_v2.icc",
                DISPLAY_P3_V2,
                v2_profile(
                    "Display P3",
                    &moxcms::ColorProfile::new_display_p3(),
                    D65,
                    &srgb_table(),
                ),
            ),
            (
                "pro_photo_v2.icc",
                PRO_PHOTO_V2,
                v2_profile("ProPhoto RGB", &moxcms::ColorProfile::new_pro_photo_rgb(), D50, &[461]),
            ),
        ];
        for (name, shipped, made) in made {
            if std::env::var_os("DEPTHEOS_WRITE_ICC").is_some() {
                let path =
                    std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("src/io").join(name);
                std::fs::write(path, &made).unwrap();
            } else {
                assert!(shipped == made.as_slice(), "{name} differs from what v2_profile makes");
            }
        }
    }

    /// The shipped Adobe RGB profile's bytes and contents are pinned.
    #[test]
    fn the_shipped_profile_is_pinned() {
        let bytes = ADOBE_RGB_V2;
        let fnv1a = bytes.iter().fold(0xcbf2_9ce4_8422_2325u64, |h, &b| {
            (h ^ u64::from(b)).wrapping_mul(0x0100_0000_01b3)
        });
        assert_eq!((bytes.len(), fnv1a), (484, 0x9931_2edc_ca68_05ee));
        assert_eq!(&bytes[0..4], &484u32.to_be_bytes());
        assert_eq!(&bytes[8..24], b"\x02\x10\0\0mntrRGB XYZ ");
        let parsed = moxcms::ColorProfile::new_from_slice(bytes).expect("a valid profile");
        let adobe = moxcms::ColorProfile::new_adobe_rgb();
        let s15 = |c: moxcms::Xyzd| [c.x, c.y, c.z].map(|v| (v * 65536.0).round());
        assert_eq!(s15(parsed.red_colorant), s15(adobe.red_colorant));
        assert_eq!(s15(parsed.green_colorant), s15(adobe.green_colorant));
        assert_eq!(s15(parsed.blue_colorant), s15(adobe.blue_colorant));
        assert_eq!(
            s15(parsed.media_white_point.unwrap()),
            s15(moxcms::Xyzd::new(0.95045, 1.0, 1.08905))
        );
        for trc in [&parsed.red_trc, &parsed.green_trc, &parsed.blue_trc] {
            assert_eq!(trc, &Some(moxcms::ToneReprCurve::Lut(vec![563])));
        }
    }

    #[test]
    fn the_adobe_rgb_profile_reads_back_as_adobe_rgb() {
        let ours = IccProfile::adobe_rgb_compatible();
        let parsed = moxcms::ColorProfile::new_from_slice(ours.bytes()).expect("a valid profile");
        assert_eq!(parsed.color_space, moxcms::DataColorSpace::Rgb);
        assert_eq!(ours.name().as_deref(), Some("Compatible with Adobe RGB (1998)"));
        let moxcms_adobe = IccProfile::from_bytes(encoded(moxcms::ColorProfile::new_adobe_rgb()));
        assert!(ours.same_space(&moxcms_adobe.unwrap()), "same primaries and gamma");
        assert_eq!(ours.bytes(), IccProfile::adobe_rgb_compatible().bytes(), "deterministic");
    }

    /// sRGB's matrix and curves beside a table is not sRGB: readers use
    /// the table.
    #[test]
    fn a_profile_with_tables_is_no_plain_space() {
        use moxcms::{LutDataType, LutStore, LutType, LutWarehouse, Matrix3d};
        let ramp = |n: usize| LutStore::Store16((0..n).map(|i| (i % 2) as u16 * 65535).collect());
        let table = LutWarehouse::Lut(LutDataType {
            num_input_channels: 3,
            num_output_channels: 3,
            num_clut_grid_points: 2,
            matrix: Matrix3d::IDENTITY,
            num_input_table_entries: 2,
            num_output_table_entries: 2,
            input_table: ramp(6),
            clut_table: ramp(24),
            output_table: ramp(6),
            lut_type: LutType::Lut16,
        });
        let srgb = moxcms::ColorProfile::new_srgb();
        assert!(Colorimetry::of(&srgb).is_some());
        let mut hybrid = srgb.clone();
        hybrid.lut_a_to_b_perceptual = Some(table.clone());
        assert!(Colorimetry::of(&hybrid).is_none());
        let mut hybrid = srgb;
        hybrid.lut_b_to_a_colorimetric = Some(table);
        assert!(Colorimetry::of(&hybrid).is_none());
    }

    /// Every export profile is version 2 with no `cicp` tag, and reads
    /// back as moxcms's own space.
    #[test]
    fn the_export_profiles_are_version_2_and_their_spaces() {
        let profiles = [
            (IccProfile::adobe_rgb_compatible(), moxcms::ColorProfile::new_adobe_rgb()),
            (IccProfile::display_p3(), moxcms::ColorProfile::new_display_p3()),
            (IccProfile::pro_photo(), moxcms::ColorProfile::new_pro_photo_rgb()),
        ];
        for (ours, theirs) in profiles {
            assert_eq!(ours.bytes()[8], 2, "{ours:?}");
            let parsed = ours.parsed().expect("a valid profile");
            assert!(parsed.cicp.is_none(), "{ours:?}");
            let theirs = IccProfile::from_bytes(encoded(theirs)).unwrap();
            assert!(ours.same_space(&theirs), "{ours:?}");
            assert!(!ours.is_srgb(), "{ours:?}");
        }
        assert_eq!(IccProfile::display_p3().name().as_deref(), Some("Display P3"));
        assert_eq!(IccProfile::pro_photo().name().as_deref(), Some("ProPhoto RGB"));
    }

    #[test]
    fn display_p3_converts_to_srgb() {
        let p3 = IccProfile::from_bytes(encoded(moxcms::ColorProfile::new_display_p3())).unwrap();
        let to_srgb = p3.to_srgb().expect("a matrix profile converts");
        let from_u8 = |v: [u16; 3]| v.map(|c| c * 257);
        // sRGB (219, 61, 77) is (202, 74, 81) in Display P3; gray stays gray.
        let src = [from_u8([202, 74, 81]), from_u8([128, 128, 128])].concat();
        let mut dst = [0u16; 6];
        to_srgb.convert(&src, &mut dst);
        let got: Vec<i32> = dst.iter().map(|&v| (v as f32 / 257.0).round() as i32).collect();
        for (got, want) in got.iter().zip([219, 61, 77, 128, 128, 128]) {
            assert!((got - want).abs() <= 1, "{got:?} vs {want}: {dst:?}");
        }
    }

    /// The space a frame tagged `color` comes out in when not converted.
    fn encoded_space(color: ColorTag) -> Option<IccProfile> {
        source_space(&color, false, false).ok().unwrap().encoded
    }

    #[test]
    fn srgb_and_no_profile_are_none() {
        assert_eq!(encoded_space(ColorTag::Untagged), None);
        assert_eq!(encoded_space(ColorTag::Icc(encoded(moxcms::ColorProfile::new_srgb()))), None);
    }

    #[test]
    fn wide_gamut_profiles_are_kept_and_told_apart() {
        let p3_bytes = encoded(moxcms::ColorProfile::new_display_p3());
        let p3 = encoded_space(ColorTag::Icc(p3_bytes.clone())).expect("Display P3 is not sRGB");
        assert_eq!(p3.bytes(), p3_bytes.as_slice(), "an embedded profile is kept as it is");
        let prophoto =
            encoded_space(ColorTag::Icc(encoded(moxcms::ColorProfile::new_pro_photo_rgb())))
                .expect("ProPhoto is not sRGB");
        assert!(!p3.same_space(&prophoto));
        assert!(!p3.same_space(&IccProfile::adobe_rgb_compatible()));
        assert!(p3.same_space(&p3.clone()));
        let adobe = encoded_space(ColorTag::DcfAdobeRgb);
        assert_eq!(adobe, Some(IccProfile::adobe_rgb_compatible()), "an in-camera Adobe RGB JPEG");
    }

    /// A linear profile is linear, and comes out with its primaries on
    /// sRGB's curve: sRGB itself for sRGB's primaries.
    #[test]
    fn a_linear_profile_comes_out_on_the_srgb_curve() {
        let mut linear = moxcms::ColorProfile::new_srgb();
        let identity = moxcms::curve_from_gamma(1.0);
        linear.red_trc = Some(identity.clone());
        linear.green_trc = Some(identity.clone());
        linear.blue_trc = Some(identity);
        let space = source_space(&ColorTag::Icc(encoded(linear)), false, false).unwrap();
        assert!(space.linear);
        assert_eq!(space.encoded, None);
        let float = source_space(&ColorTag::Untagged, false, true).unwrap();
        assert!(float.linear && float.encoded.is_none(), "float without a tag: linear sRGB");
    }

    #[test]
    fn profiles_for_other_data_are_ignored() {
        let mut cmyk = encoded(moxcms::ColorProfile::new_srgb());
        cmyk[16..20].copy_from_slice(b"CMYK");
        assert_eq!(encoded_space(ColorTag::Icc(cmyk)), None);
        assert_eq!(encoded_space(ColorTag::Icc(vec![0; 40])), None, "malformed");
    }

    /// HDR transfers are refused wherever they are declared.
    #[test]
    fn hdr_transfers_are_refused() {
        let pq = ColorTag::Cicp { primaries: 9, transfer: 16, full_range: true };
        assert!(matches!(source_space(&pq, false, false), Err(Refused::Hdr)));
        let hlg = ColorTag::Cicp { primaries: 9, transfer: 18, full_range: true };
        assert!(matches!(source_space(&hlg, true, false), Err(Refused::Hdr)));
        let mut profile = moxcms::ColorProfile::new_bt2020_pq();
        profile.description = None;
        let bytes = encoded(profile);
        assert!(matches!(source_space(&ColorTag::Icc(bytes), false, false), Err(Refused::Hdr)));
        // Display P3 by code points is P3.
        let p3 = ColorTag::Cicp { primaries: 12, transfer: 13, full_range: true };
        let p3 = encoded_space(p3).expect("not sRGB");
        let ours = IccProfile::from_bytes(encoded(moxcms::ColorProfile::new_display_p3())).unwrap();
        assert!(p3.same_space(&ours));
        let narrow = ColorTag::Cicp { primaries: 12, transfer: 13, full_range: false };
        assert_eq!(encoded_space(narrow), None, "narrow range reads as untagged");
        let narrow_pq = ColorTag::Cicp { primaries: 9, transfer: 16, full_range: false };
        assert!(matches!(source_space(&narrow_pq, false, false), Err(Refused::Hdr)));
    }

    fn chunks(srgb: bool, gamma: Option<f32>, chromaticities: Option<[(f32, f32); 4]>) -> ColorTag {
        ColorTag::PngChunks { srgb, gamma, chromaticities }
    }

    #[test]
    fn png_chunks_that_are_srgb_in_all_but_name_are_srgb() {
        assert_eq!(encoded_space(chunks(true, Some(1.0), None)), None, "sRGB chunk wins");
        assert_eq!(encoded_space(chunks(false, None, None)), None, "nothing declared");
        assert_eq!(encoded_space(chunks(false, Some(0.45455), None)), None, "gamma 1/2.2");
        let srgb = [(0.3127, 0.3290), (0.64, 0.33), (0.30, 0.60), (0.15, 0.06)];
        assert_eq!(encoded_space(chunks(false, Some(0.45455), Some(srgb))), None);
    }

    /// A PNG with Adobe RGB's primaries gets a profile of its own, which
    /// the stack then keeps.
    #[test]
    fn png_chunks_for_other_spaces_make_a_profile() {
        let adobe = [(0.3127, 0.3290), (0.64, 0.33), (0.21, 0.71), (0.15, 0.06)];
        let profile = encoded_space(chunks(false, Some(1.0 / 2.2), Some(adobe))).expect("not sRGB");
        let parsed = profile.parsed().unwrap();
        let ours = IccProfile::adobe_rgb_compatible().parsed().unwrap();
        for (a, b) in [
            (parsed.red_colorant, ours.red_colorant),
            (parsed.green_colorant, ours.green_colorant),
            (parsed.blue_colorant, ours.blue_colorant),
        ] {
            for (a, b) in [(a.x, b.x), (a.y, b.y), (a.z, b.z)] {
                assert!((a - b).abs() < 2e-3, "Adobe RGB colorants, adapted to D50");
            }
        }
        let linear = source_space(&chunks(false, Some(1.0), None), false, false).unwrap();
        assert!(linear.linear, "gamma 1.0");
    }

    /// sRGB's curve and a gamma, as Android's `TransferParameters`.
    const SRGB_CURVE: [f64; 7] = [2.4, 1.0 / 1.055, 0.055 / 1.055, 1.0 / 12.92, 0.04045, 0.0, 0.0];
    const fn gamma(g: f64) -> [f64; 7] {
        [g, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    }

    /// A space as Android reports it: `colorants` column by column, as
    /// `ColorSpace.adapt(space, ILLUMINANT_D50, BRADFORD).transform`.
    fn android(name: &str, colorants: [f32; 9], curve: [f64; 7]) -> HostSpace {
        let c = colorants;
        HostSpace {
            name: name.into(),
            colorants: [[c[0], c[1], c[2]], [c[3], c[4], c[5]], [c[6], c[7], c[8]]],
            curve,
        }
    }

    fn android_srgb() -> HostSpace {
        let d50 = [
            0.4360219, 0.2224752, 0.0139281, 0.3851088, 0.7169066, 0.0971016, 0.1430812, 0.0606182,
            0.7141586,
        ];
        android("sRGB IEC61966-2.1", d50, SRGB_CURVE)
    }

    fn android_display_p3() -> HostSpace {
        let d50 = [
            0.5150973, 0.2411795, -0.0010491, 0.2919698, 0.692244, 0.0418831, 0.1571449, 0.0665765,
            0.7843543,
        ];
        android("Display P3", d50, SRGB_CURVE)
    }

    fn android_adobe_rgb() -> HostSpace {
        let d50 = [
            0.609719, 0.3111021, 0.0194767, 0.2052683, 0.6256769, 0.0608892, 0.1492247, 0.063221,
            0.7448225,
        ];
        android("Adobe RGB (1998)", d50, gamma(2.2))
    }

    /// The profile the engine takes a host's frame in.
    fn tagged(space: &HostSpace, file: Option<Vec<u8>>, float: bool) -> Option<IccProfile> {
        match space.tag(file, float).unwrap() {
            ColorTag::Icc(bytes) => Some(IccProfile(bytes.into())),
            ColorTag::Untagged => None,
            other => panic!("{other:?}"),
        }
    }

    /// Android's D50 colorants are moxcms's, so the engine adapts nothing
    /// again; its colorants at their own white are not.
    #[test]
    fn a_host_space_is_adapted_once() {
        let made = |space: &HostSpace| tagged(space, None, true).expect("floats are tagged");
        let srgb = made(&android_srgb());
        assert!(srgb.is_srgb());
        let p3 = made(&android_display_p3());
        assert!(p3.same_space(&IccProfile::display_p3()));
        let adobe = made(&android_adobe_rgb());
        assert!(adobe.same_space(&IccProfile::adobe_rgb_compatible()));
        // sRGB's colorants at D65, as `ColorSpace.Rgb.transform` reports them.
        let d65 = [
            0.4123866, 0.2126368, 0.0193306, 0.3575915, 0.715183, 0.1191972, 0.1804505, 0.0721802,
            0.9503726,
        ];
        assert!(!made(&android("sRGB at D65", d65, SRGB_CURVE)).is_srgb());
        // DCI-P3, whose white is neither D50 nor D65, adapted by Android.
        let d50 = [
            0.4861433, 0.2266762, -0.0008005, 0.323835, 0.7103272, 0.0432384, 0.1542338, 0.0629966,
            0.7827504,
        ];
        let dci = made(&android("DCI-P3", d50, gamma(2.6)));
        let mut theirs = moxcms::ColorProfile::new_srgb();
        let primaries = moxcms::ColorPrimaries {
            red: moxcms::Chromaticity::new(0.680, 0.320),
            green: moxcms::Chromaticity::new(0.265, 0.690),
            blue: moxcms::Chromaticity::new(0.150, 0.060),
        };
        theirs.update_rgb_colorimetry(moxcms::Chromaticity::new(0.314, 0.351).to_xyyb(), primaries);
        let curve = moxcms::ToneReprCurve::Parametric(vec![2.6]);
        (theirs.red_trc, theirs.green_trc, theirs.blue_trc) =
            (Some(curve.clone()), Some(curve.clone()), Some(curve));
        assert!(dci.same_space(&IccProfile::from_bytes(encoded(theirs)).unwrap()));
    }

    /// A made profile holds the host's colorants and curve as given.
    #[test]
    fn a_made_profile_holds_the_host_space() {
        let space = android_display_p3();
        let made = tagged(&space, None, false).unwrap().parsed().unwrap();
        let s15 = |v: f64| (v * 65536.0).round();
        let ours = [made.red_colorant, made.green_colorant, made.blue_colorant];
        for (ours, theirs) in ours.iter().zip(space.colorants) {
            assert_eq!([ours.x, ours.y, ours.z].map(s15), theirs.map(|v| s15(v.into())));
        }
        let Some(moxcms::ToneReprCurve::Parametric(curve)) = &made.red_trc else { panic!() };
        for (ours, theirs) in curve.iter().zip(SRGB_CURVE) {
            assert!((f64::from(*ours) - theirs).abs() < 1e-4, "{curve:?}");
        }
        assert_eq!(made.green_trc, made.red_trc);
        assert_eq!(made.blue_trc, made.red_trc);
        let adobe = tagged(&android_adobe_rgb(), None, false).unwrap().parsed().unwrap();
        let Some(moxcms::ToneReprCurve::Parametric(curve)) = adobe.red_trc else { panic!() };
        assert!(matches!(curve[..], [g] if (g - 2.2).abs() < 1e-4), "a gamma alone: {curve:?}");
        assert_eq!(IccProfile(made_bytes(&space).into()).name().as_deref(), Some("Display P3"));
    }

    fn made_bytes(space: &HostSpace) -> Vec<u8> {
        let ColorTag::Icc(bytes) = space.tag(None, true).unwrap() else { panic!() };
        bytes
    }

    /// The file's own profile goes when it describes the decoded space;
    /// else one is made for the decoded space, and 8-bit sRGB is untagged.
    #[test]
    fn a_host_frame_keeps_its_files_profile_when_it_describes_its_pixels() {
        let p3_file = encoded(moxcms::ColorProfile::new_display_p3());
        let kept = tagged(&android_display_p3(), Some(p3_file.clone()), false).unwrap();
        assert_eq!(kept.bytes(), p3_file.as_slice());
        let adobe_file = IccProfile::adobe_rgb_compatible().bytes().to_vec();
        let kept = tagged(&android_adobe_rgb(), Some(adobe_file.clone()), false).unwrap();
        assert_eq!(kept.bytes(), adobe_file.as_slice());
        let srgb_file = encoded(moxcms::ColorProfile::new_srgb());
        let kept = tagged(&android_srgb(), Some(srgb_file.clone()), false).unwrap();
        assert_eq!(kept.bytes(), srgb_file.as_slice(), "the file's sRGB, kept as it is");
        assert_eq!(tagged(&android_srgb(), None, false), None, "8-bit sRGB is untagged");
        assert!(tagged(&android_srgb(), None, true).is_some(), "floats are tagged");
        // A custom profile the platform converted from: P3's primaries on a
        // gamma of 1.8, decoded into Display P3.
        let mut custom = moxcms::ColorProfile::new_display_p3();
        let curve = moxcms::curve_from_gamma(1.8);
        (custom.red_trc, custom.green_trc, custom.blue_trc) =
            (Some(curve.clone()), Some(curve.clone()), Some(curve));
        let made = tagged(&android_display_p3(), Some(encoded(custom)), false).unwrap();
        assert!(made.same_space(&IccProfile::display_p3()), "made for the decoded space");
        let not_a_profile = tagged(&android_display_p3(), Some(vec![1; 200]), false).unwrap();
        assert!(not_a_profile.same_space(&IccProfile::display_p3()));
        let mut pq = moxcms::ColorProfile::new_bt2020_pq();
        pq.description = None;
        let refused = android_display_p3().tag(Some(encoded(pq)), false);
        assert!(matches!(refused, Err(Refused::Hdr)), "an HDR transfer, though not kept");
    }
}

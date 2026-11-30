//! A standard stack's constants for `standard.wgsl`: the decode table of
//! its profile's curves, the matrices through linear ProPhoto, and how the
//! output is encoded. A table-based profile has no curves to tabulate, so
//! its pixels are linearized on the CPU by moxcms ([`Linearizer`]).

use std::fmt;
use std::sync::{Arc, LazyLock, Mutex, Weak};

use deptheos_core::io::IccProfile;
use deptheos_gpu::GpuContext;
use glam::{UVec4, Vec4};
use moxcms::{ColorProfile, Matrix3d, ToneReprCurve};

use super::Stages;
use super::tables::Table;
use crate::OutputSpace;

/// Codes a 16-bit channel holds, each with its entry in the decode table.
pub(super) const CODES: usize = 1 << 16;

pub(super) mod params {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    use glam::{UVec4, Vec4};

    /// Mirror of the WGSL `StandardParams` uniform.
    #[derive(Clone, Copy, Debug, PartialEq, encase::ShaderType)]
    pub(crate) struct StandardParams {
        pub(crate) to_prophoto_c0: Vec4,
        pub(crate) to_prophoto_c1: Vec4,
        pub(crate) to_prophoto_c2: Vec4,
        pub(crate) from_prophoto_c0: Vec4,
        pub(crate) from_prophoto_c1: Vec4,
        pub(crate) from_prophoto_c2: Vec4,
        pub(crate) flags: UVec4,
        pub(crate) exposure_gain_knee: Vec4,
        pub(crate) late: Vec4,
        pub(crate) local_tone: Vec4,
        pub(crate) local_detail: Vec4,
        pub(crate) vignette: Vec4,
        pub(crate) vignette_window: Vec4,
        pub(crate) vignette_x: Vec4,
        pub(crate) vignette_y: Vec4,
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct StandardConstants {
    pub(crate) uniform: params::StandardParams,
    /// [`Input::decode`]; empty also where nothing reads it
    /// ([`super::Constants::reduced`]).
    pub(crate) decode: Table,
    pub(crate) input: Arc<Input>,
    /// Contrast, Whites and Blacks.
    pub(crate) curve: Option<crate::curve::Curve>,
    /// The space the drawn values are in.
    pub(crate) output: OutputSpace,
}

impl StandardConstants {
    /// Stored values in `profile` (`None`, or one moxcms can't read: sRGB)
    /// drawn into `output` through `stages`. A table-based profile draws in
    /// sRGB: its own space has no curves to encode back through.
    pub(crate) fn new(profile: Option<&IccProfile>, output: OutputSpace, stages: &Stages) -> Self {
        let input = Input::shared(profile);
        // White balance follows with no clamp between, so it joins the matrix.
        let to_prophoto = match stages.white_balance {
            Some(balance) => {
                let m = input.to_prophoto.v.map(|row| row.map(f64::from));
                let m = crate::white::mul(&balance, &m);
                Matrix3d { v: m.map(|row| row.map(|v| v as _)) }
            }
            None => input.to_prophoto,
        };
        let (late_stages, late) = stages.late();
        let [t0, t1, t2] = columns(&to_prophoto);
        let uniform = params::StandardParams {
            to_prophoto_c0: t0,
            to_prophoto_c1: t1,
            to_prophoto_c2: t2,
            from_prophoto_c0: Vec4::ZERO,
            from_prophoto_c1: Vec4::ZERO,
            from_prophoto_c2: Vec4::ZERO,
            flags: UVec4::new(
                u32::from(input.decode.is_empty()),
                0,
                u32::from(stages.exposure.is_some()) | stages.local_tone.map_or(0, |l| l.terms()),
                late_stages,
            ),
            exposure_gain_knee: stages
                .exposure
                .map_or(Vec4::new(1.0, 1.0, 0.0, 0.0), |exposure| exposure.gain_knee()),
            late,
            local_tone: stages.local_tone.map_or(Vec4::ZERO, |l| l.packed()),
            local_detail: stages.local_tone.map_or(Vec4::ZERO, |l| l.detail()),
            vignette: stages.vignette(),
            vignette_window: Vec4::ZERO,
            vignette_x: Vec4::ZERO,
            vignette_y: Vec4::ZERO,
        };
        let (decode, curve) = (input.decode.clone(), stages.curve.clone());
        Self { uniform, decode, input, curve, output }.into_space(output)
    }

    /// These constants drawing into `output`, as [`Self::new`] takes it.
    pub(super) fn into_space(mut self, output: OutputSpace) -> Self {
        let (output, from_prophoto, own_curves) = match (output, self.input.from_prophoto) {
            (OutputSpace::StackProfile, Some(own)) => (output, own, true),
            // Display P3 shares sRGB's curve, so only the matrix differs.
            (OutputSpace::DisplayP3, _) => (output, *PROPHOTO_TO_P3, false),
            (OutputSpace::StackProfile | OutputSpace::Srgb, _)
            | (OutputSpace::AdobeRgb | OutputSpace::ProPhoto, _) => {
                (OutputSpace::Srgb, *PROPHOTO_TO_SRGB, false)
            }
        };
        let [f0, f1, f2] = columns(&from_prophoto);
        let u = &mut self.uniform;
        (u.from_prophoto_c0, u.from_prophoto_c1, u.from_prophoto_c2) = (f0, f1, f2);
        u.flags.y = u32::from(own_curves);
        Self { output, ..self }
    }
}

static PROPHOTO_TO_SRGB: LazyLock<Matrix3d> =
    LazyLock::new(|| ColorProfile::new_pro_photo_rgb().transform_matrix(&ColorProfile::new_srgb()));

static PROPHOTO_TO_P3: LazyLock<Matrix3d> = LazyLock::new(|| {
    let p3 = OutputSpace::DisplayP3.wide_profile().expect("moxcms makes Display P3");
    ColorProfile::new_pro_photo_rgb().transform_matrix(&p3)
});

/// What every draw of one profile's stored values shares, whatever the
/// adjustments: all that is made from the profile.
#[derive(Debug)]
pub(crate) struct Input {
    profile: Option<IccProfile>,
    to_prophoto: Matrix3d,
    /// From linear ProPhoto back to the profile's linear values; `None`
    /// when the input is linearized.
    from_prophoto: Option<Matrix3d>,
    /// Each channel's linear value for every code, red's, green's then
    /// blue's; empty when the input is linearized.
    decode: Table,
    pub(super) linearizer: Option<Linearizer>,
}

/// One profile makes one input.
impl PartialEq for Input {
    fn eq(&self, other: &Self) -> bool {
        self.profile == other.profile
    }
}

/// The inputs in use, for [`Input::shared`].
static INPUTS: Mutex<Vec<Weak<Input>>> = Mutex::new(Vec::new());

impl Input {
    /// `profile`'s, made once for as long as any constants hold it. Adjust
    /// holds some while a render is open, so its ticks make none.
    fn shared(profile: Option<&IccProfile>) -> Arc<Self> {
        let mut inputs = INPUTS.lock().unwrap_or_else(|e| e.into_inner());
        inputs.retain(|input| input.strong_count() > 0);
        let mut held = inputs.iter().filter_map(Weak::upgrade);
        if let Some(input) = held.find(|i| i.profile.as_ref() == profile) {
            return input;
        }
        let input = Arc::new(Self::new(profile));
        inputs.push(Arc::downgrade(&input));
        input
    }

    fn new(profile: Option<&IccProfile>) -> Self {
        let parsed = profile.and_then(|p| Some((p, ColorProfile::new_from_slice(p.bytes()).ok()?)));
        let source = match parsed {
            Some((icc, parsed)) if is_table_based(&parsed) => {
                if let Some(linearizer) = Linearizer::new(icc.clone(), &parsed) {
                    return Self {
                        profile: Some(icc.clone()),
                        to_prophoto: Matrix3d::IDENTITY,
                        from_prophoto: None,
                        decode: Table::default(),
                        linearizer: Some(linearizer),
                    };
                }
                ColorProfile::new_srgb()
            }
            Some((_, parsed)) => parsed,
            None => ColorProfile::new_srgb(),
        };
        let prophoto = ColorProfile::new_pro_photo_rgb();
        Self {
            profile: profile.cloned(),
            to_prophoto: source.transform_matrix(&prophoto),
            from_prophoto: Some(prophoto.transform_matrix(&source)),
            decode: decode_table(&source).into(),
            linearizer: None,
        }
    }
}

/// Whether an adjusted picture in `profile` is drawn, and written, in
/// sRGB: a table-based profile has no curves to encode back through.
pub fn adjusted_in_srgb(profile: &IccProfile) -> bool {
    ColorProfile::new_from_slice(profile.bytes()).is_ok_and(|p| is_table_based(&p))
}

/// A profile drawn through moxcms on the CPU: one with lookup tables, or
/// without a matrix and three curves.
fn is_table_based(profile: &ColorProfile) -> bool {
    !profile.is_matrix_shaper()
        || profile.lut_a_to_b_colorimetric.is_some()
        || profile.lut_a_to_b_perceptual.is_some()
}

/// Every code of each channel through its curve. A curve moxcms can't
/// evaluate is taken as linear.
fn decode_table(profile: &ColorProfile) -> Vec<f32> {
    let curves = [&profile.red_trc, &profile.green_trc, &profile.blue_trc];
    let mut table = Vec::with_capacity(3 * CODES);
    for curve in curves {
        let evaluator = curve.as_ref().and_then(|c| c.make_linear_evaluator().ok());
        table.extend((0..CODES).map(|code| {
            let v = code as f32 / 65535.0;
            evaluator.as_ref().map_or(v, |e| e.evaluate_value(v))
        }));
    }
    table
}

/// A row-major matrix's columns, for a WGSL `mat3x3f`.
fn columns(m: &Matrix3d) -> [Vec4; 3] {
    std::array::from_fn(|c| Vec4::new(m.v[0][c] as f32, m.v[1][c] as f32, m.v[2][c] as f32, 0.0))
}

/// A table-based profile's pixels to linear ProPhoto, on the CPU.
#[derive(Clone)]
pub struct Linearizer {
    profile: IccProfile,
    transform: Arc<moxcms::TransformF32Executor>,
}

impl PartialEq for Linearizer {
    fn eq(&self, other: &Self) -> bool {
        self.profile == other.profile
    }
}

impl fmt::Debug for Linearizer {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Linearizer({:?})", self.profile)
    }
}

/// Pixels linearized at a time, bounding the scratch rows.
const LINEARIZE_CHUNK: usize = 1 << 20;

impl Linearizer {
    fn new(profile: IccProfile, parsed: &ColorProfile) -> Option<Self> {
        let mut linear = ColorProfile::new_pro_photo_rgb();
        let identity = ToneReprCurve::Lut(Vec::new());
        linear.red_trc = Some(identity.clone());
        linear.green_trc = Some(identity.clone());
        linear.blue_trc = Some(identity);
        let options = moxcms::TransformOptions {
            rendering_intent: moxcms::RenderingIntent::RelativeColorimetric,
            ..Default::default()
        };
        let layout = moxcms::Layout::Rgb;
        match parsed.create_transform_f32(layout, &linear, layout, options) {
            Ok(transform) => Some(Self { profile, transform }),
            Err(e) => {
                tracing::warn!("can't linearize {:?}, drawing it as sRGB: {e}", profile.name());
                None
            }
        }
    }

    /// `rgb16` (`width`×`height` interleaved RGB) linearized into a new
    /// Rgba32Float texture, a band of rows at a time.
    pub fn upload(
        &self,
        ctx: &GpuContext,
        rgb16: &[u16],
        width: u32,
        height: u32,
    ) -> wgpu::Texture {
        let texture = ctx.create_texture(
            width,
            height,
            wgpu::TextureFormat::Rgba32Float,
            wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            "linearized",
        );
        let band = (LINEARIZE_CHUNK as u32 / width.max(1)).max(1);
        for top in (0..height).step_by(band as usize) {
            let rows = band.min(height - top);
            let (start, end) = ((top * width * 3) as usize, ((top + rows) * width * 3) as usize);
            let rgba = self.linearize(&rgb16[start..end]);
            ctx.queue.write_texture(
                wgpu::TexelCopyTextureInfo {
                    texture: &texture,
                    mip_level: 0,
                    origin: wgpu::Origin3d { x: 0, y: top, z: 0 },
                    aspect: wgpu::TextureAspect::All,
                },
                bytemuck::cast_slice(&rgba),
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(width * 16),
                    rows_per_image: Some(rows),
                },
                wgpu::Extent3d { width, height: rows, depth_or_array_layers: 1 },
            );
        }
        texture
    }

    /// `rgb16` (interleaved RGB) in linear ProPhoto, as interleaved RGBA
    /// with alpha 1.
    pub fn linearize(&self, rgb16: &[u16]) -> Vec<f32> {
        let mut out = Vec::with_capacity(rgb16.len() / 3 * 4);
        let (mut src, mut dst) = (Vec::new(), Vec::new());
        for chunk in rgb16.chunks(LINEARIZE_CHUNK * 3) {
            src.clear();
            src.extend(chunk.iter().map(|&v| f32::from(v) / 65535.0));
            dst.resize(src.len(), 0.0);
            if self.transform.transform(&src, &mut dst).is_err() {
                dst.copy_from_slice(&src);
            }
            out.extend(dst.as_chunks::<3>().0.iter().flat_map(|&[r, g, b]| [r, g, b, 1.0]));
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A profile's input is made once while anything holds it, and its
    /// planes are keyed by the same table; another profile has its own.
    #[test]
    fn one_profile_shares_one_input() {
        let profile = IccProfile::adobe_rgb_compatible();
        let held = Input::shared(Some(&profile));
        let read_again = IccProfile::from_bytes(profile.bytes().to_vec()).unwrap();
        assert!(Arc::ptr_eq(&held, &Input::shared(Some(&read_again))));
        let srgb = Input::shared(None);
        assert!(!Arc::ptr_eq(&held, &srgb));
        assert!(held.decode != srgb.decode);
        assert!(held.decode == Table::from(&held.decode[..]), "by its bits");
    }
}

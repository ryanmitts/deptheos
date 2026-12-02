//! What a run makes: a [`CompletedStack`] of CPU data, with its geometry
//! ([`StackGeometry`]), color model ([`StackColor`]) and saving
//! ([`SaveOptions`]).

use std::borrow::Cow;
use std::path::{Path, PathBuf};

use deptheos_core::{Affine2, FrameAlignment, PlaneRamp, io};
use deptheos_render::Draw;
use deptheos_render::dng_render::{Constants, Region};
use image::math::Rect;
use image::{ImageBuffer, Luma};

use super::SessionOptions;
use super::readback::download_rgb;
use crate::engine::look::Look;
use crate::engine::present::conversion;
use crate::engine::present::{PresentedImage, present_frame_map};
use crate::frames::names::file_label;
use crate::library::export::ExportFormat;
use crate::runs::stacker::StackerConfig;
use crate::words::{Words, say};
use crate::{Engine, Error, Result};

/// How [`CompletedStack::save`] encodes PNG, TIFF and JPEG (DNG is always
/// the linear pixels).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SaveOptions {
    /// JPEG quality, 1–100.
    pub jpeg_quality: u8,
    /// PNG and TIFF keep 16 bits where the result has them; off rounds to 8.
    pub sixteen_bit: bool,
    /// How TIFF files compress their pixels.
    pub tiff_compression: io::TiffCompression,
    /// The space an adjusted RAW render is written in; others ignore it.
    pub space: ExportSpace,
}

/// The color space an adjusted RAW render is exported in (ADR-133).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ExportSpace {
    #[default]
    Srgb,
    DisplayP3,
    AdobeRgb,
    /// At 16 bits only; at 8 it writes Adobe RGB.
    ProPhoto,
}

impl ExportSpace {
    pub const ALL: [Self; 4] = [Self::Srgb, Self::DisplayP3, Self::AdobeRgb, Self::ProPhoto];

    /// The space written with `sixteen_bit` or not.
    pub fn output(self, sixteen_bit: bool) -> deptheos_render::OutputSpace {
        use deptheos_render::OutputSpace;
        match self {
            Self::Srgb => OutputSpace::Srgb,
            Self::DisplayP3 => OutputSpace::DisplayP3,
            Self::AdobeRgb => OutputSpace::AdobeRgb,
            Self::ProPhoto if sixteen_bit => OutputSpace::ProPhoto,
            Self::ProPhoto => OutputSpace::AdobeRgb,
        }
    }

    /// Whether an export as `format` picks its space: an adjusted camera
    /// RAW render's JPEG, PNG or TIFF. A standard stack keeps its own
    /// profile and a DNG has none.
    pub fn offered(format: ExportFormat, linear: bool, adjusted: bool) -> bool {
        linear && adjusted && format != ExportFormat::Dng
    }

    /// Whether `format` writes it: ProPhoto only where 16 bits can be
    /// (`source`, the stack has them or is adjusted).
    pub fn is_available(self, format: ExportFormat, source: bool) -> bool {
        self != Self::ProPhoto || format.depth(true, source)
    }

    /// The space written as `format`: Adobe RGB in place of a ProPhoto it
    /// can't write.
    pub fn for_format(self, format: ExportFormat, source: bool) -> Self {
        if self.is_available(format, source) { self } else { Self::AdobeRgb }
    }

    /// "Display P3": its name in the Export sheet.
    pub fn label(self, words: &Words) -> String {
        match self {
            Self::Srgb => say!(words, "export-space-srgb"),
            Self::DisplayP3 => say!(words, "export-space-display-p3"),
            Self::AdobeRgb => say!(words, "export-space-adobe-rgb"),
            Self::ProPhoto => say!(words, "export-space-prophoto"),
        }
    }

    /// Under the spaces: ProPhoto takes 16 bits.
    pub fn prophoto_note(words: &Words) -> String {
        say!(words, "export-space-prophoto-note")
    }
}

impl Default for SaveOptions {
    fn default() -> Self {
        Self {
            jpeg_quality: io::JPEG_QUALITY,
            sixteen_bit: true,
            tiff_compression: io::TiffCompression::default(),
            space: ExportSpace::Srgb,
        }
    }
}

impl SaveOptions {
    /// The core's encoding settings.
    pub fn encoding(&self) -> io::Encoding {
        io::Encoding { jpeg_quality: self.jpeg_quality, tiff_compression: self.tiff_compression }
    }
}

/// Where each frame landed in a finished stack: per-frame transforms and the
/// crop. Used to compare sources and to replay the alignment
/// ([`super::StackingSession::with_alignment`]).
#[derive(Clone, Debug, PartialEq)]
pub struct StackGeometry {
    /// Per-frame transform and brightness factor, one per path **in the
    /// order given**; `None` when alignment was off.
    pub transforms: Vec<Option<FrameAlignment>>,
    /// The result's crop, in full-frame coordinates, when it trimmed any.
    pub crop: Option<Rect>,
    /// Stacked last to first, so the last path is the reference.
    pub reversed: bool,
    /// Frames left out, by index into the paths, in order; each keeps its
    /// place (and plane), and its transform is `None`.
    pub left_out: Vec<LeftOut>,
}

/// A frame a stack left out (unreadable or unalignable), and why.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LeftOut {
    pub index: usize,
    pub reason: String,
}

/// `index` of `n` frames mapped between given and processing order; the
/// same unless `reversed`.
pub(super) fn flip(reversed: bool, n: usize, index: usize) -> usize {
    if reversed { n - 1 - index } else { index }
}

impl StackGeometry {
    /// Whether frame `index` was left out.
    pub fn is_left_out(&self, index: usize) -> bool {
        self.left_out.iter().any(|l| l.index == index)
    }

    /// Frame `index` between path and accumulation order.
    pub(crate) fn accumulated(&self, index: usize) -> usize {
        flip(self.reversed, self.transforms.len(), index)
    }

    /// The frames stacked (indexes into the paths), in stacking order.
    pub(crate) fn stacked_order(&self) -> Vec<usize> {
        let n = self.transforms.len();
        (0..n).map(|i| self.accumulated(i)).filter(|&i| !self.is_left_out(i)).collect()
    }

    /// The reference: the first stacked, whose metadata exports carry.
    pub fn reference(&self) -> Option<usize> {
        self.stacked_order().first().copied()
    }
}

/// What a stack left out, for a notice: "Left out a.CR3 (why)"; `None`
/// when nothing was. Reasons are in the language they were made in.
pub fn left_out_message<'a>(
    words: &Words,
    frames: impl IntoIterator<Item = (&'a Path, &'a str)>,
) -> Option<String> {
    let frames: Vec<String> = frames
        .into_iter()
        .map(|(path, reason)| {
            say!(words, "left-out-item", name = file_label(path), reason = reason)
        })
        .collect();
    match frames.len() {
        0 => None,
        1 => Some(say!(words, "left-out-frame", frame = frames[0].as_str())),
        n => {
            let frames = frames
                .into_iter()
                .reduce(|items, next| say!(words, "left-out-items", items = items, next = next));
            Some(say!(words, "left-out-frames", count = n, frames = frames.unwrap_or_default()))
        }
    }
}

/// "2 frames left out", before the button that selects them.
pub fn left_out_line(words: &Words, count: usize) -> String {
    say!(words, "left-out-line", count = count)
}

impl CompletedStack {
    /// Whether this stack stacked `path` (included it and did not leave it out).
    pub fn stacked(&self, path: &Path) -> bool {
        self.paths.iter().position(|p| p == path).is_some_and(|i| !self.geometry.is_left_out(i))
    }

    /// The frames left out, with each lower-case reason.
    pub fn left_out_frames(&self) -> impl Iterator<Item = (&Path, &str)> {
        self.geometry
            .left_out
            .iter()
            .filter_map(|l| Some((self.paths.get(l.index)?.as_path(), l.reason.as_str())))
    }

    /// [`left_out_message`] for this stack.
    pub fn left_out_message(&self, words: &Words) -> Option<String> {
        left_out_message(words, self.left_out_frames())
    }
}

/// How many of `frames` may be left out: one in ten, 1 to 3. More likely
/// means frames that aren't one stack.
pub(crate) fn left_out_limit(frames: usize) -> usize {
    (frames / 10).clamp(1, 3)
}

/// The color model a stack ran in, from its frames' kind.
// One per stack, so the size spread between variants is harmless.
#[allow(clippy::large_enum_variant)]
pub enum StackColor {
    /// Standard sources: stored values, sRGB unless `profile` says otherwise.
    Srgb {
        /// Some source frame had 16-bit channels (PNG/TIFF save at 16 bits).
        sixteen_bit: bool,
        /// The reference's color space when not sRGB, embedded in exports.
        profile: Option<io::IccProfile>,
    },
    /// Camera RAW/DNG sources: the pixels are linear camera RGB.
    Linear {
        /// The reference frame's color science, for DNG output.
        metadata: deptheos_dng::DngImage,
        /// How the linear pixels render to sRGB.
        render_params: deptheos_dng::RenderParams,
    },
}

/// How `metadata`'s linear pixels render to sRGB, or sRGB identity (logged)
/// when that can't be computed, so the picture still shows.
pub(crate) fn render_params_or_identity(
    metadata: &deptheos_dng::DngImage,
) -> deptheos_dng::RenderParams {
    metadata.render_params().unwrap_or_else(|e| {
        tracing::warn!("render params failed ({e}), falling back to sRGB identity");
        deptheos_dng::RenderParams::srgb_identity()
    })
}

/// A one-channel 16-bit image: a stack's frame map.
pub type Gray16Image = ImageBuffer<Luma<u16>, Vec<u16>>;

/// A finished stack: everything needed to show, save, compare or persist
/// it, on the CPU.
pub struct CompletedStack {
    pub width: u32,
    pub height: u32,
    /// The cropped result, interleaved RGB u16: linear camera RGB for
    /// [`StackColor::Linear`], else sRGB.
    pub pixels: Vec<u16>,
    /// Which frame each pixel came from, as its plane ([`PlaneRamp::plane`])
    /// × 65535, cropped like the result. `None` for a render saved without.
    pub frame_map: Option<Gray16Image>,
    pub color: StackColor,
    /// Source frames in the order they were given.
    pub paths: Vec<PathBuf>,
    pub geometry: StackGeometry,
    pub config: StackerConfig,
    pub options: SessionOptions,
    /// What loading the frames assumed or lost ([`io::LoadNote`]); empty
    /// for a render read from disk.
    pub notes: Vec<String>,
    /// [`Self::frame_contributions`], once counted.
    pub contributions: super::Contributions,
}

impl CompletedStack {
    /// A bare sRGB stack of `pixels` from `paths`, with defaults elsewhere,
    /// for tests, benches and bindings.
    pub fn srgb(width: u32, height: u32, pixels: Vec<u16>, paths: Vec<PathBuf>) -> Self {
        assert_eq!(pixels.len(), 3 * width as usize * height as usize, "RGB pixels");
        Self {
            width,
            height,
            pixels,
            frame_map: None,
            color: StackColor::Srgb { sixteen_bit: true, profile: None },
            geometry: StackGeometry {
                transforms: vec![None; paths.len()],
                crop: None,
                reversed: false,
                left_out: Vec::new(),
            },
            paths,
            config: StackerConfig::Pyramid(deptheos_core::pyramid::PyramidConfig::default()),
            options: SessionOptions::default(),
            notes: Vec::new(),
            contributions: Default::default(),
        }
    }

    /// The frames left out, then the load notes; `None` when nothing.
    pub fn notice(&self, words: &Words) -> Option<String> {
        let parts: Vec<String> =
            self.left_out_message(words).into_iter().chain(self.notes.clone()).collect();
        (!parts.is_empty()).then(|| crate::words::notices(words, &parts))
    }

    /// Whether the stack is linear camera RGB, as DNG output needs.
    pub fn is_linear(&self) -> bool {
        matches!(self.color, StackColor::Linear { .. })
    }

    /// Whether PNG and TIFF can keep 16 bits: linear stacks and stacks of
    /// 16-bit frames.
    pub fn has_sixteen_bit(&self) -> bool {
        match &self.color {
            StackColor::Srgb { sixteen_bit, .. } => *sixteen_bit,
            StackColor::Linear { .. } => true,
        }
    }

    /// A standard stack's color space when not sRGB; `None` otherwise.
    pub fn profile(&self) -> Option<&io::IccProfile> {
        match &self.color {
            StackColor::Srgb { profile, .. } => profile.as_ref(),
            StackColor::Linear { .. } => None,
        }
    }

    /// A camera RAW stack's as-shot white balance, where its sliders
    /// start; `None` for a standard or monochrome stack.
    pub fn as_shot(&self) -> Option<deptheos_dng::Temperature> {
        let StackColor::Linear { metadata, .. } = &self.color else { return None };
        match metadata.as_shot_white() {
            Ok(white) => white.map(deptheos_dng::Temperature::of),
            Err(e) => {
                tracing::warn!("the as-shot white balance is unread: {e}");
                None
            }
        }
    }

    /// Whether the color sliders (white balance, Vibrance, Saturation)
    /// have color to work on: a camera RAW stack with a color profile, a
    /// standard stack whose stored channels aren't all equal.
    pub fn has_color(&self) -> bool {
        match &self.color {
            StackColor::Linear { .. } => self.as_shot().is_some(),
            StackColor::Srgb { .. } => {
                self.pixels.as_chunks::<3>().0.iter().any(|p| p[0] != p[1] || p[1] != p[2])
            }
        }
    }

    /// How linear pixels render to sRGB; `None` for sRGB stacks.
    pub fn render_params(&self) -> Option<&deptheos_dng::RenderParams> {
        match &self.color {
            StackColor::Linear { render_params, .. } => Some(render_params),
            StackColor::Srgb { .. } => None,
        }
    }

    /// The plane of frame `index` on [`Self::frame_map`], with its blend
    /// ramp; planes follow accumulation order and span left-out frames.
    pub fn frame_plane(&self, index: usize) -> PlaneRamp {
        let g = &self.geometry;
        PlaneRamp::new(g.accumulated(index) as u32, self.paths.len() as u32, |j| {
            !g.is_left_out(g.accumulated(j as usize))
        })
    }

    /// The sRGB legend color of frame `index` on [`Self::present_map`];
    /// `None` for a left-out frame.
    pub fn frame_color(&self, index: usize) -> Option<[u8; 3]> {
        if index >= self.paths.len() || self.geometry.is_left_out(index) {
            return None;
        }
        Some(crate::engine::present::legend_color(
            self.geometry.accumulated(index),
            self.paths.len(),
        ))
    }

    /// The depth map as displayed, each frame in its legend color
    /// ([`Self::frame_color`]). With `lit` (an index into `paths`) the rest
    /// is dimmed; a left-out `lit` shows the map whole. `None` without a
    /// frame map.
    pub fn present_map(&self, lit: Option<usize>) -> Option<PresentedImage> {
        let map = self.frame_map.as_ref()?;
        let ramp = lit
            .filter(|&i| i < self.paths.len() && !self.geometry.is_left_out(i))
            .map(|i| self.frame_plane(i));
        Some(present_frame_map(map, ramp.as_ref()))
    }

    /// The frame (into [`Self::paths`]) with the largest share of the pixel
    /// at `x`, `y`; `None` without a frame map, or outside it.
    pub fn frame_at(&self, x: u32, y: u32) -> Option<usize> {
        let map = self.frame_map.as_ref()?;
        if x >= map.width() || y >= map.height() {
            return None;
        }
        let z = f32::from(map.get_pixel(x, y).0[0]) / 65535.0;
        (0..self.paths.len())
            .filter(|&i| !self.geometry.is_left_out(i))
            .map(|i| (i, self.frame_plane(i).weight(z)))
            .filter(|&(_, w)| w > 0.0)
            .max_by(|a, b| a.1.total_cmp(&b.1))
            .map(|(i, _)| i)
    }

    /// The backward map from this stack's full-frame coordinates to
    /// `other`'s result pixels, for [`deptheos_core::warp`].
    ///
    /// Through a frame `c` both stacked, `T_other(c)⁻¹ · T_self(c)`, then
    /// `other`'s crop origin. `None` when they share no frame recorded the
    /// same way (aligned in both or neither), or decoded RAW with different
    /// backends, whose pixels don't line up.
    ///
    /// With it comes the exposure match: `other`'s pixels times
    /// `brightness` (`b_self(c) / b_other(c)`) read in this stack's exposure.
    pub fn alignment_to(&self, other: &CompletedStack) -> Option<FrameAlignment> {
        if self.options.raw_backend != other.options.raw_backend {
            return None;
        }
        let origin = other.geometry.crop.map_or((0.0, 0.0), |r| (r.x as f32, r.y as f32));
        #[rustfmt::skip]
        let to_pixels = Affine2::from_matrix_unchecked(nalgebra::Matrix3::new(
            1.0, 0.0, -origin.0,
            0.0, 1.0, -origin.1,
            0.0, 0.0, 1.0,
        ));
        let through =
            through_shared_frame(&self.paths, &self.geometry, &other.paths, &other.geometry)?;
        Some(FrameAlignment::new(to_pixels * through.transform, through.brightness))
    }
}

impl StackGeometry {
    /// How the frame at `path` lands on this stack's result, in full-frame
    /// coordinates, for [`deptheos_core::warp`]: its own alignment, else a
    /// sibling's (same RAW backend) carried over through a shared frame.
    /// `None` when nothing relates them.
    pub(crate) fn frame_alignment<'a>(
        &self,
        my_paths: &[PathBuf],
        path: &Path,
        siblings: impl IntoIterator<Item = (&'a [PathBuf], &'a StackGeometry)>,
    ) -> Option<FrameAlignment> {
        if let Some(i) = my_paths.iter().position(|p| p == path)
            && !self.is_left_out(i)
        {
            return Some(self.transforms.get(i)?.unwrap_or_else(FrameAlignment::identity));
        }
        siblings.into_iter().find_map(|(paths, geometry)| {
            let j = paths.iter().position(|p| p == path)?;
            if geometry.is_left_out(j) {
                return None;
            }
            let to_sibling = through_shared_frame(my_paths, self, paths, geometry)?;
            let frame = match geometry.transforms.get(j)? {
                Some(frame) => *frame,
                // An unaligned sibling relates only through unaligned frames.
                None => FrameAlignment::identity(),
            };
            Some(FrameAlignment::new(
                frame.transform * to_sibling.transform,
                frame.brightness * to_sibling.brightness,
            ))
        })
    }
}

/// Writes `pixels` (`look`'s stack's own, or retouched) to `path` tagged
/// `tags`, its format from the extension: `.dng` the linear pixels (linear
/// stacks only), others drawn in `look` ([`export_pixels`]).
pub(crate) fn export(
    engine: &Engine,
    look: Look<'_>,
    pixels: &[u16],
    path: &Path,
    save: SaveOptions,
    tags: &io::metadata::ExportMetadata,
) -> Result<()> {
    let stack = look.stack();
    let (width, height) = (stack.width, stack.height);
    let (encoding, allow_sixteen) = (save.encoding(), save.sixteen_bit);
    let sixteen = match &stack.color {
        StackColor::Linear { metadata, .. } if io::is_dng(path) => {
            // Every pixel is kept: the reframe is the file's user crop and
            // orientation, which a raw editor can undo. It can't hold an
            // angle, so the user crop is the box around the tilted one.
            let reframe = look.reframe();
            let picture = deptheos_render::reframe::Size { width, height };
            let crop = reframe.window(picture).map_err(|e| {
                Error::InvalidState(format!(
                    "{:?} is outside the {width} × {height} picture",
                    e.crop
                ))
            })?;
            let crop = reframe.tilt(picture).stored_bounds(crop);
            let cropped = reframe.crop.is_some() || reframe.angle != 0.0;
            let user_crop = cropped.then_some(deptheos_dng::DngRect {
                x: crop.x,
                y: crop.y,
                width: crop.width,
                height: crop.height,
            });
            let dng_tags = deptheos_dng::DngTags {
                software: &tags.software,
                comment: tags.comment.as_deref().unwrap_or_default(),
                xmp: tags.xmp.as_deref().unwrap_or_default(),
                capture_time: &crate::library::export_tags::capture_time_iso(tags),
                fields: &crate::library::export_tags::dng_fields(tags),
                white: look.white(),
                user_crop,
                orientation: reframe.orientation(),
            };
            // Written to a temporary moved into place, as every save.
            return io::write_replacing(path, |tmp| {
                Ok(metadata.write_tagged(tmp, pixels, width, height, 3, &dng_tags)?)
            })
            .map_err(Error::from);
        }
        _ if io::is_dng(path) => return Err(Error::NotRaw),
        StackColor::Linear { .. } => allow_sixteen,
        StackColor::Srgb { sixteen_bit, .. } => {
            (*sixteen_bit || look.is_adjusted()) && allow_sixteen
        }
    };
    let jpeg = matches!(image::ImageFormat::from_path(path), Ok(image::ImageFormat::Jpeg));
    if look.resolve().output() == deptheos_render::OutputSpace::ProPhoto && (jpeg || !sixteen) {
        return Err(Error::InvalidState("ProPhoto exports at 16 bits".into()));
    }
    let (framed, size) = framed_pixels(engine, look, pixels)?;
    io::save_rgb16(path, &framed, size.width, size.height, sixteen, encoding, tags)?;
    Ok(())
}

/// `pixels` (`look`'s stack's) as an export of `look` holds them, with its
/// reframe: only the window is drawn, then flipped and turned.
fn framed_pixels<'p>(
    engine: &Engine,
    look: Look<'_>,
    pixels: &'p [u16],
) -> Result<(Cow<'p, [u16]>, deptheos_render::reframe::Size)> {
    let (width, height) = (look.stack().width, look.stack().height);
    let picture = deptheos_render::reframe::Size { width, height };
    let reframe = look.reframe();
    if reframe.is_none() {
        return Ok((export_pixels(engine, look, pixels, (width, height))?, picture));
    }
    let window = reframe.window(picture).map_err(|e| {
        Error::InvalidState(format!("{:?} is outside the {width} × {height} picture", e.crop))
    })?;
    let drawn = if reframe.angle == 0.0 {
        let rect = Rect { x: window.x, y: window.y, width: window.width, height: window.height };
        export_window(engine, look, pixels, (width, height), rect)?
    } else {
        Cow::Owned(straightened_pixels(engine, look, pixels, picture, window)?)
    };
    let size = deptheos_render::reframe::Size { width: window.width, height: window.height };
    let turning = reframe.turning(size);
    let framed = if turning.is_whole() { drawn } else { Cow::Owned(turning.of(&drawn, 3)) };
    Ok((framed, turning.size()))
}

/// `window` of the canvas `look`'s angle turns `pixels` on: what
/// [`export_pixels`] draws, resampled once.
fn straightened_pixels(
    engine: &Engine,
    look: Look<'_>,
    pixels: &[u16],
    picture: deptheos_render::reframe::Size,
    window: deptheos_render::reframe::Rect,
) -> Result<Vec<u16>> {
    let (width, height) = (picture.width, picture.height);
    let (input, constants) = match look.resolve() {
        Draw::Rendered(constants) => {
            (engine.upload_for(&constants, pixels, width, height)?, Some(constants))
        }
        Draw::Stored { .. } => {
            let drawn = export_pixels(engine, look, pixels, (width, height))?;
            (engine.upload_rgb16(&drawn, width, height)?, None)
        }
    };
    let row = window.width as usize * 3;
    let mut out = vec![0u16; row * window.height as usize];
    let mut failed = None;
    let tilt = look.reframe().tilt(picture);
    engine.color().render_straightened(
        engine.gpu(),
        &input,
        constants.as_deref(),
        &tilt,
        window,
        |place, texture| {
            if failed.is_some() {
                return;
            }
            let rect = Rect { x: 0, y: 0, width: place.width, height: place.height };
            match download_rgb(engine.gpu(), texture, rect) {
                Ok(tile) => {
                    for (y, from) in tile.chunks_exact(place.width as usize * 3).enumerate() {
                        let at = (place.y as usize + y) * row + place.x as usize * 3;
                        out[at..at + from.len()].copy_from_slice(from);
                    }
                }
                Err(e) => failed = Some(e),
            }
        },
    );
    failed.map_or(Ok(out), Err)
}

/// `pixels` (`width`×`height`, of `look`'s stack or a region or snapshot
/// of it) as an export holds them: rendered on the GPU, converted, or as
/// stored.
pub(crate) fn export_pixels<'p>(
    engine: &Engine,
    look: Look<'_>,
    pixels: &'p [u16],
    (width, height): (u32, u32),
) -> Result<Cow<'p, [u16]>> {
    let whole = Rect { x: 0, y: 0, width, height };
    export_window(engine, look, pixels, (width, height), whole)
}

/// `window` of what [`export_pixels`] makes of `pixels`, the same values,
/// drawn or converted alone.
fn export_window<'p>(
    engine: &Engine,
    look: Look<'_>,
    pixels: &'p [u16],
    (width, height): (u32, u32),
    window: Rect,
) -> Result<Cow<'p, [u16]>> {
    let whole = window == Rect { x: 0, y: 0, width, height };
    // The window's rows: all of them when it is as wide as the picture.
    let rows = || {
        let row = width as usize * 3;
        let rows = &pixels[window.y as usize * row..(window.y + window.height) as usize * row];
        match window.width == width {
            true => Cow::Borrowed(rows),
            false => {
                let (x, w) = (window.x as usize * 3, window.width as usize * 3);
                Cow::Owned(rows.chunks_exact(row).flat_map(|r| &r[x..x + w]).copied().collect())
            }
        }
    };
    Ok(match look.resolve() {
        Draw::Rendered(constants) => {
            Cow::Owned(render_pixels(engine, pixels, width, height, window, &constants)?)
        }
        Draw::Stored { profile, output } => match conversion(profile, output).convert {
            Some(to_srgb) => {
                let from = rows();
                let mut out = vec![0; from.len()];
                to_srgb.convert(&from, &mut out);
                Cow::Owned(out)
            }
            None if whole => Cow::Borrowed(pixels),
            None => rows(),
        },
    })
}

/// `window` of `pixels` rendered through `constants` on the GPU and read
/// back.
fn render_pixels(
    engine: &Engine,
    pixels: &[u16],
    width: u32,
    height: u32,
    window: Rect,
    constants: &Constants,
) -> Result<Vec<u16>> {
    let ctx = engine.gpu();
    let input = engine.upload_for(constants, pixels, width, height)?;
    let region = Region { x: window.x, y: window.y, width: window.width, height: window.height };
    let size = Rect { x: 0, y: 0, width: window.width, height: window.height };
    if !constants.has_local_tone() {
        let rendered = engine.color().render_window(ctx, &input, constants, region);
        return download_rgb(ctx, &rendered, size);
    }
    // The sliders that read neighbors hold their planes beside the draw:
    // a band at a time, an iPhone draws them inside the memory an
    // unadjusted whole draw takes (ADR-135).
    let row = window.width as usize * 3;
    let mut out = vec![0u16; row * window.height as usize];
    let mut failed = None;
    let color = engine.color();
    color.render_window_bands(ctx, &input, constants, region, EXPORT_BAND, |band, texture| {
        if failed.is_some() {
            return;
        }
        let rect = Rect { x: 0, y: 0, width: band.width, height: band.height };
        match download_rgb(ctx, texture, rect) {
            Ok(rows) => {
                let at = (band.y - window.y) as usize * row;
                out[at..at + rows.len()].copy_from_slice(&rows);
            }
            Err(e) => failed = Some(e),
        }
    });
    failed.map_or(Ok(out), Err)
}

/// Rows an export with the neighbor-reading sliders draws at a time.
const EXPORT_BAND: u32 = 512;

/// A's reference coordinates to B's and B's exposure to A's, through the
/// first shared frame recorded the same way in both: `T_b(c)⁻¹ · T_a(c)`
/// and `b_a(c) / b_b(c)`.
fn through_shared_frame(
    a_paths: &[PathBuf],
    a: &StackGeometry,
    b_paths: &[PathBuf],
    b: &StackGeometry,
) -> Option<FrameAlignment> {
    a_paths.iter().zip(&a.transforms).enumerate().find_map(|(index, (path, mine))| {
        let theirs = b_paths.iter().position(|p| p == path)?;
        if a.is_left_out(index) || b.is_left_out(theirs) {
            return None;
        }
        match (mine, b.transforms.get(theirs)?) {
            (Some(mine), Some(theirs)) => Some(FrameAlignment::new(
                theirs.transform.try_inverse()? * mine.transform,
                mine.brightness / theirs.brightness,
            )),
            (None, None) => Some(FrameAlignment::identity()),
            _ => None,
        }
    })
}

#[cfg(test)]
mod frame_at_tests {
    use super::*;

    /// A 3×1 stack of four frames whose frame map holds each pixel's plane.
    fn stack(planes: [u16; 3]) -> CompletedStack {
        let paths = (0..4).map(|i| PathBuf::from(format!("f{i}.jpg"))).collect();
        let map = Gray16Image::from_raw(3, 1, planes.to_vec()).unwrap();
        CompletedStack { frame_map: Some(map), ..CompletedStack::srgb(3, 1, vec![0; 9], paths) }
    }

    #[test]
    fn the_frame_whose_plane_is_nearest() {
        // Planes 0, 1/3, 2/3 and 1 for four frames.
        let s = stack([0, 65535 / 3 + 100, 65535]);
        assert_eq!(s.frame_at(0, 0), Some(0));
        assert_eq!(s.frame_at(1, 0), Some(1));
        assert_eq!(s.frame_at(2, 0), Some(3));
        assert_eq!(s.frame_at(3, 0), None);
    }

    #[test]
    fn none_without_a_frame_map() {
        let s = CompletedStack::srgb(1, 1, vec![0; 3], vec![PathBuf::from("a.jpg")]);
        assert_eq!(s.frame_at(0, 0), None);
    }

    #[test]
    fn left_out_frame_uses_sibling_alignment_instead_of_identity() {
        let paths = vec![PathBuf::from("a.jpg"), PathBuf::from("b.jpg"), PathBuf::from("c.jpg")];
        let shifted = FrameAlignment::new(
            Affine2::from_matrix_unchecked(nalgebra::Matrix3::new(
                1.0, 0.0, 5.0, 0.0, 1.0, -3.0, 0.0, 0.0, 1.0,
            )),
            1.25,
        );
        let mut s = CompletedStack::srgb(1, 1, vec![0; 3], paths.clone());
        s.geometry.transforms = vec![Some(FrameAlignment::identity()), None, Some(shifted)];
        s.geometry.left_out = vec![LeftOut { index: 1, reason: "blurry".into() }];

        // Without a sibling that stacked `b.jpg`, it has no alignment.
        assert_eq!(
            s.geometry.frame_alignment(&s.paths, Path::new("b.jpg"), std::iter::empty()),
            None
        );

        // A sibling that stacked both gives `b.jpg` its alignment.
        let sibling = StackGeometry {
            transforms: vec![Some(FrameAlignment::identity()), Some(shifted), None],
            crop: None,
            reversed: false,
            left_out: vec![LeftOut { index: 2, reason: "blurry".into() }],
        };
        assert_eq!(
            s.geometry.frame_alignment(
                &s.paths,
                Path::new("b.jpg"),
                [(paths.as_slice(), &sibling)]
            ),
            Some(shifted)
        );
    }
}

#[cfg(test)]
mod render_pixels_tests {
    use deptheos_render::{Adjustments, Color, OutputSpace, resolve_adjusted};

    use super::*;

    /// An export with the local tone, drawn in bands, is the whole
    /// draw bit for bit.
    #[test]
    fn bands_draw_as_the_whole_picture() {
        let Some(engine) = crate::test_support::engine() else { return };
        let (width, height) = (300u32, EXPORT_BAND * 2 + 37);
        let pixels: Vec<u16> = (0..width * height * 3)
            .map(|i| {
                let (x, y) = (i / 3 % width, i / 3 / width);
                let block = if (x / 70 + y / 90) % 2 == 0 { 3000 } else { 50_000 };
                (block + (i.wrapping_mul(2_654_435_761) >> 21) % 3000) as u16
            })
            .collect();
        let toned = Adjustments { highlights: -50.0, shadows: 60.0, ..Adjustments::NEUTRAL };
        let constants = resolve_adjusted(Color::Standard(None), &toned, OutputSpace::Srgb);
        assert!(constants.has_local_tone());
        let whole = Rect { x: 0, y: 0, width, height };
        let banded = render_pixels(&engine, &pixels, width, height, whole, &constants).unwrap();
        let ctx = engine.gpu();
        let input = constants.linearizer().map_or_else(
            || {
                let mut uploader = engine.common().uploader();
                crate::engine::preview::upload_rgb16_texture(
                    ctx,
                    &mut uploader,
                    &pixels,
                    width,
                    height,
                )
                .unwrap()
            },
            |l| l.upload(ctx, &pixels, width, height),
        );
        let whole = engine.color().render(ctx, &input, &constants);
        let whole = download_rgb(ctx, &whole, Rect { x: 0, y: 0, width, height }).unwrap();
        assert!(banded == whole);
    }

    /// A cropped export, drawn or converted over its window alone, is the
    /// window of the whole picture's export bit for bit, flipped and
    /// turned: both kinds of stack, with local tone, without, and as
    /// stored, crops on every edge.
    #[test]
    fn a_crop_is_drawn_as_the_window_of_the_whole() {
        use deptheos_render::reframe::{Flip, Reframe, Size, Turn};
        use deptheos_render::{Sharpening, Vignette};
        let Some(engine) = crate::test_support::engine() else { return };
        let (w, h) = (301u32, EXPORT_BAND * 2 + 37);
        let pixels: Vec<u16> = (0..w * h * 3)
            .map(|i| {
                let (x, y) = (i / 3 % w, i / 3 / w);
                let block = if (x / 70 + y / 90) % 2 == 0 { 3000 } else { 50_000 };
                (block + (i.wrapping_mul(2_654_435_761) >> 21) % 3000) as u16
            })
            .collect();
        let dir = tempfile::tempdir().unwrap();
        let linear = {
            use deptheos_dng::test_dng::{Layout, TestDng};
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
            let path = dir.path().join("scene.dng");
            dng.write(&path, &pixels);
            let (image, metadata) =
                crate::decode_linear_with_metadata(&path, Default::default()).unwrap();
            let render_params = metadata.render_params().unwrap();
            CompletedStack {
                color: StackColor::Linear { metadata, render_params },
                ..CompletedStack::srgb(w, h, image.to_rgb16().into_raw(), vec![path])
            }
        };
        let standard = CompletedStack::srgb(w, h, pixels.clone(), Vec::new());
        let adobe = CompletedStack {
            color: StackColor::Srgb {
                sixteen_bit: true,
                profile: Some(io::IccProfile::adobe_rgb_compatible()),
            },
            ..CompletedStack::srgb(w, h, pixels, Vec::new())
        };
        let local = Adjustments {
            highlights: -40.0,
            clarity: 30.0,
            sharpening: Sharpening { amount: 60.0, ..Sharpening::NONE },
            vignette: Vignette { amount: -60.0, midpoint: 40.0 },
            ..Adjustments::NEUTRAL
        };
        let global = Adjustments { exposure: 0.3, contrast: 20.0, ..Adjustments::NEUTRAL };
        let neutral = Adjustments::NEUTRAL;
        // How each is drawn: on the GPU, or as stored (converted to the
        // screen's space when shown, as Color Management is by default).
        enum Way {
            Redrawn(OutputSpace),
            Saved,
            Shown,
        }
        let looks = [
            ("linear local", &linear, &local, Way::Redrawn(OutputSpace::Srgb)),
            ("linear global", &linear, &global, Way::Redrawn(OutputSpace::Srgb)),
            ("linear neutral", &linear, &neutral, Way::Redrawn(OutputSpace::DisplayP3)),
            ("standard local", &standard, &local, Way::Redrawn(OutputSpace::Srgb)),
            ("standard global", &standard, &global, Way::Redrawn(OutputSpace::DisplayP3)),
            ("standard stored", &standard, &neutral, Way::Saved),
            ("adobe stored", &adobe, &neutral, Way::Saved),
            ("adobe converted", &adobe, &neutral, Way::Shown),
        ];
        let crops = [
            Rect { x: 0, y: 0, width: 120, height: 700 },
            Rect { x: w - 41, y: h - 600, width: 41, height: 600 },
            Rect { x: 13, y: 7, width: 205, height: 29 },
            Rect { x: 0, y: 300, width: w, height: 555 },
            Rect { x: 1, y: 1, width: w - 2, height: h - 2 },
        ];
        let picture = Size { width: w, height: h };
        for (kind, stack, adjustments, way) in looks {
            for crop in crops {
                let crop = deptheos_render::reframe::Rect {
                    x: crop.x,
                    y: crop.y,
                    width: crop.width,
                    height: crop.height,
                };
                for (flip, turn) in [(Flip::None, Turn::None), (Flip::Horizontal, Turn::Quarter)] {
                    let reframe = Reframe { angle: 0.0, crop: Some(crop), flip, turn };
                    let saved = crate::library::adjustments::RenderAdjustments {
                        adjustments: adjustments.clone(),
                        reframe,
                    };
                    let look = match way {
                        Way::Redrawn(output) => Look::redrawn(stack, adjustments, reframe, output),
                        Way::Saved => Look::saved(stack, &saved),
                        Way::Shown => Look::shown_saved(stack, &saved),
                    };
                    let stored = matches!(look.resolve(), Draw::Stored { .. });
                    assert_eq!(stored, !matches!(way, Way::Redrawn(_)), "{kind}");
                    let whole = export_pixels(&engine, look, &stack.pixels, (w, h)).unwrap();
                    let cut = reframe.cut(picture).unwrap().expect("no angle");
                    let (framed, size) = framed_pixels(&engine, look, &stack.pixels).unwrap();
                    assert_eq!(size, cut.size(), "{kind} {crop:?}");
                    assert!(*framed == *cut.of(&whole, 3), "{kind} {crop:?} {flip:?} {turn:?}");
                }
            }
        }
    }
}

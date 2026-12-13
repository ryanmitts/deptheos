//! Decoding frames through the app's [`FrameDecoder`].

use std::path::{Path, PathBuf};
use std::sync::Arc;

use deptheos_core::CoreError;
use deptheos_core::io::{self, HostDecoder, OpenFrame};
use deptheos_open::MAX_FRAME_PIXELS;

use crate::EngineError;

/// What a frame's samples are stored as.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SampleDepth {
    Eight,
    /// Native-endian.
    Sixteen,
    /// IEEE 16-bit float, native-endian (an Android `RGBA_F16` bitmap).
    Half,
}

/// How a pixel's samples are laid out. Alpha is premultiplied, as a bitmap
/// context draws it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FrameLayout {
    Gray,
    GrayAlpha,
    /// Red, green, blue and a fourth sample the engine skips.
    Rgbx,
    Rgba,
}

impl FrameLayout {
    fn channels(self) -> usize {
        match self {
            Self::Gray => 1,
            Self::GrayAlpha => 2,
            Self::Rgbx | Self::Rgba => 4,
        }
    }
}

/// A frame's colors.
#[derive(Clone, Debug, PartialEq, uniffi::Enum)]
pub enum FrameColor {
    /// In the space this ICC profile describes.
    Icc { profile: Vec<u8> },
    /// In the space the platform decoded into. The engine keeps the file's
    /// own profile, `file_profile`, when it describes that space, and
    /// otherwise makes one (`io::HostSpace`, ADR-132).
    Decoded { space: DecodedSpace, file_profile: Option<Vec<u8>> },
    /// No profile: taken as sRGB.
    Untagged,
    /// A space with an ITU-R BT.2100 transfer: refused by name before
    /// anything is drawn.
    Hdr,
}

/// An RGB space as the platform reports it.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct DecodedSpace {
    /// For messages.
    pub name: String,
    /// RGB to XYZ, adapted to D50 by the app (Bradford): red's XYZ, then
    /// green's, then blue's. The engine adapts nothing further.
    pub to_xyz_d50: Vec<f32>,
    /// From stored to linear, ICC's parametric curve `g, a, b, c, d, e, f`:
    /// `(a·x + b)^g + e` from `d` up, `c·x + f` below.
    pub transfer: Vec<f64>,
}

impl DecodedSpace {
    fn host_space(&self) -> Option<io::HostSpace> {
        let m: [f32; 9] = self.to_xyz_d50.as_slice().try_into().ok()?;
        Some(io::HostSpace {
            name: self.name.clone(),
            colorants: [[m[0], m[1], m[2]], [m[3], m[4], m[5]], [m[6], m[7], m[8]]],
            curve: self.transfer.as_slice().try_into().ok()?,
        })
    }
}

/// A frame as the app's decoder opened it.
#[derive(Clone, Debug, uniffi::Record)]
pub struct FrameHeader {
    /// As stored, not turned.
    pub width: u32,
    pub height: u32,
    pub depth: SampleDepth,
    pub layout: FrameLayout,
    pub color: FrameColor,
    /// The EXIF orientation, 1 to 8, which the engine applies.
    pub orientation: u8,
}

/// The app's decoder for the standard images the engine has no decoder
/// for (HEIF; WebP on Android), and camera RAW and mosaic DNGs when a
/// stack asks (`CameraRaw::Host`, ADR-131). Called from the
/// prefetch threads, several frames at once: it must be thread-safe.
#[uniffi::export(foreign)]
pub trait FrameDecoder: Send + Sync {
    /// Opens `path` once, for its header then its pixels (ADR-132). Fails
    /// when it can't be read as an image. Not `open`: a Swift keyword the
    /// C header carries unescaped.
    fn open_frame(&self, path: PathBuf) -> std::result::Result<Arc<dyn OpenedFrame>, EngineError>;
}

/// A frame the app's decoder opened.
#[uniffi::export(foreign)]
pub trait OpenedFrame: Send + Sync {
    /// What the frame is, without its pixels.
    fn header(&self) -> FrameHeader;

    /// Draws the frame as stored into `destination`: `width × height` pixels
    /// in the header's layout, depth and color, rows tightly packed.
    /// `destination` addresses a buffer of `length` bytes live for the call;
    /// the decoder must write exactly that size.
    fn decode_into(&self, destination: u64, length: u64) -> std::result::Result<(), EngineError>;
}

/// [`FrameDecoder`] as the engine's [`HostDecoder`].
pub(crate) struct HostAdapter(pub(crate) Arc<dyn FrameDecoder>);

/// Why a frame's header size can't be decoded.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Unfit {
    /// No pixels.
    Empty,
    /// More than [`MAX_FRAME_PIXELS`], or more than memory can address.
    TooLarge,
}

/// The samples of a `w × h` frame of `channels` a pixel, if within
/// [`MAX_FRAME_PIXELS`] and not empty.
pub(crate) fn frame_samples(w: u32, h: u32, channels: usize) -> std::result::Result<usize, Unfit> {
    let pixels = u64::from(w) * u64::from(h);
    if pixels == 0 {
        return Err(Unfit::Empty);
    }
    if pixels > MAX_FRAME_PIXELS {
        return Err(Unfit::TooLarge);
    }
    usize::try_from(pixels).ok().and_then(|p| p.checked_mul(channels)).ok_or(Unfit::TooLarge)
}

/// `n` zeroes, or `None` when they can't be allocated.
fn zeroed<T: Clone + Default>(n: usize) -> Option<Vec<T>> {
    let mut v = Vec::new();
    v.try_reserve_exact(n).ok()?;
    v.resize(n, T::default());
    Some(v)
}

impl HostDecoder for HostAdapter {
    /// Android's bitmap decoder reads WebP too.
    fn extensions(&self) -> &'static [&'static str] {
        if cfg!(target_os = "android") { &["heic", "heif", "webp"] } else { io::HOST_EXTENSIONS }
    }

    fn open(&self, path: &Path) -> deptheos_core::Result<Box<dyn OpenFrame>> {
        let undecodable = |message: String| CoreError::Decode { path: path.to_path_buf(), message };
        let opened =
            self.0.open_frame(path.to_path_buf()).map_err(|e| undecodable(e.to_string()))?;
        let header = opened.header();
        let refused = |what| CoreError::Refused { path: path.to_path_buf(), what };
        let color = match &header.color {
            FrameColor::Icc { profile } => io::ColorTag::Icc(profile.clone()),
            FrameColor::Decoded { space, file_profile } => space
                .host_space()
                .ok_or_else(|| {
                    undecodable("its color space is not 9 colorants and 7 curve values".into())
                })?
                .tag(file_profile.clone(), header.depth == SampleDepth::Half)
                .map_err(refused)?,
            FrameColor::Untagged => io::ColorTag::Untagged,
            FrameColor::Hdr => return Err(refused(io::Refused::Hdr)),
        };
        let premultiplied = io::Alpha::Premultiplied;
        let decoded = io::DecodedHeader {
            width: header.width,
            height: header.height,
            depth: match header.depth {
                SampleDepth::Eight => io::StoredDepth::U8,
                SampleDepth::Sixteen => io::StoredDepth::U16,
                SampleDepth::Half => io::StoredDepth::F16,
            },
            layout: match header.layout {
                FrameLayout::Gray => io::Layout::Gray,
                FrameLayout::GrayAlpha => io::Layout::GrayAlpha(premultiplied),
                FrameLayout::Rgbx => io::Layout::Rgbx,
                FrameLayout::Rgba => io::Layout::RgbAlpha(premultiplied),
            },
            color,
            orientation: image::metadata::Orientation::from_exif(header.orientation)
                .unwrap_or(image::metadata::Orientation::NoTransforms),
        };
        Ok(Box::new(HostFrame { opened, path: path.to_path_buf(), header, decoded }))
    }
}

/// A frame the app's decoder opened, with its header as the engine reads it.
struct HostFrame {
    opened: Arc<dyn OpenedFrame>,
    path: PathBuf,
    header: FrameHeader,
    decoded: io::DecodedHeader,
}

impl OpenFrame for HostFrame {
    fn header(&self) -> &io::DecodedHeader {
        &self.decoded
    }

    fn decode(self: Box<Self>) -> deptheos_core::Result<io::Decoded> {
        let Self { opened, path, header, decoded } = *self;
        let undecodable = |message: String| CoreError::Decode { path: path.clone(), message };
        let (w, h) = (header.width, header.height);
        let samples =
            frame_samples(w, h, header.layout.channels()).map_err(|unfit| match unfit {
                Unfit::Empty => undecodable(format!("the header claims {w} × {h}")),
                Unfit::TooLarge => CoreError::TooLarge {
                    path: path.clone(),
                    width: w,
                    height: h,
                    max_pixels: MAX_FRAME_PIXELS,
                },
            })?;
        let no_memory = || CoreError::NoMemory { path: path.clone(), width: w, height: h };
        // The decoder gets a raw address. Sound because the buffer outlives
        // the synchronous call, Rust doesn't touch it until it returns, and
        // the length is exactly its size in bytes.
        fn fill<T: Clone + Default>(
            opened: &dyn OpenedFrame,
            samples: usize,
        ) -> Option<std::result::Result<Vec<T>, EngineError>> {
            let mut pixels = zeroed::<T>(samples)?;
            let bytes = samples.checked_mul(std::mem::size_of::<T>())? as u64;
            Some(opened.decode_into(pixels.as_mut_ptr() as u64, bytes).map(|()| pixels))
        }
        let failed = |e: EngineError| undecodable(e.to_string());
        // Handed over as the host wrote them: the input stage reads RGBX
        // and half floats itself, so no second frame-sized buffer.
        let samples = match header.depth {
            SampleDepth::Eight => io::Samples::U8(
                fill::<u8>(&*opened, samples).ok_or_else(no_memory)?.map_err(failed)?,
            ),
            SampleDepth::Sixteen => io::Samples::U16(
                fill::<u16>(&*opened, samples).ok_or_else(no_memory)?.map_err(failed)?,
            ),
            SampleDepth::Half => io::Samples::F16(
                fill::<u16>(&*opened, samples).ok_or_else(no_memory)?.map_err(failed)?,
            ),
        };
        Ok(io::Decoded { header: decoded, samples })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// One RGBX pixel of half floats, as an Android `RGBA_F16` bitmap holds.
    struct HalfPixel;

    impl FrameDecoder for HalfPixel {
        fn open_frame(&self, _: PathBuf) -> std::result::Result<Arc<dyn OpenedFrame>, EngineError> {
            Ok(Arc::new(HalfPixel))
        }
    }

    impl OpenedFrame for HalfPixel {
        fn header(&self) -> FrameHeader {
            FrameHeader {
                width: 1,
                height: 1,
                depth: SampleDepth::Half,
                layout: FrameLayout::Rgbx,
                color: FrameColor::Untagged,
                orientation: 1,
            }
        }

        fn decode_into(
            &self,
            destination: u64,
            length: u64,
        ) -> std::result::Result<(), EngineError> {
            let halves = [0.5f32, 1.0, 0.25, 7.0].map(|v| half::f16::from_f32(v).to_bits());
            assert_eq!(length, 8);
            // SAFETY: the engine hands a live buffer of `length` bytes.
            unsafe { std::ptr::copy_nonoverlapping(halves.as_ptr(), destination as *mut u16, 4) };
            Ok(())
        }
    }

    /// Half floats and their fourth sample arrive as the host wrote them.
    #[test]
    fn half_floats_arrive_as_written() {
        let frame = HostAdapter(Arc::new(HalfPixel)).open(Path::new("half.heic")).unwrap();
        assert_eq!(frame.header().depth, io::StoredDepth::F16);
        assert_eq!(frame.header().layout, io::Layout::Rgbx);
        let decoded = frame.decode().unwrap();
        let io::Samples::F16(samples) = decoded.samples else { panic!("not f16") };
        let values: Vec<f32> = samples.iter().map(|&h| half::f16::from_bits(h).to_f32()).collect();
        assert_eq!(values, [0.5, 1.0, 0.25, 7.0]);
    }
}

//! Reading a stack's GPU results back: the RGB result, the 8-bit map and
//! the frame map, and the crop they are cut from.

use deptheos_core::pyramid::WinnerRecord;
use deptheos_core::{CoreError, FramePlane, io};
use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::download_texture_rows;
use image::GrayImage;
use image::math::Rect;
use rayon::prelude::*;

use super::Gray16Image;
use crate::{Error, Result};

/// Download `rect` of an Rgba16Unorm or Rgba32Float result as interleaved
/// RGB u16, rows converted from the mapping in parallel.
pub(crate) fn download_rgb(
    ctx: &GpuContext,
    texture: &wgpu::Texture,
    rect: Rect,
) -> Result<Vec<u16>> {
    let format = texture.format();
    let row_len = rect.width as usize * 3;
    let mut rgb = vec![0u16; row_len * rect.height as usize];
    download_texture_rows(
        ctx,
        texture,
        [rect.x, rect.y],
        [rect.width, rect.height],
        |top, mapped, stride, row_bytes| {
            rgb[top as usize * row_len..]
                .par_chunks_mut(row_len)
                .zip(mapped.par_chunks(stride))
                .for_each(|(out, row)| io::rgba_row_to_rgb_u16(&row[..row_bytes], format, out))
        },
    )
    .map_err(CoreError::from)?;
    Ok(rgb)
}

/// Download `rect` of an 8-bit grayscale visualization (R8Unorm, or
/// Rgba8Unorm with the gray in every channel) as a single-channel image.
pub(crate) fn download_gray(
    ctx: &GpuContext,
    texture: &wgpu::Texture,
    rect: Rect,
) -> Result<GrayImage> {
    let (w, h) = (rect.width, rect.height);
    let row_len = w as usize;
    let mut gray = vec![0u8; row_len * h as usize];
    let rgba = texture.format() == wgpu::TextureFormat::Rgba8Unorm;
    download_texture_rows(
        ctx,
        texture,
        [rect.x, rect.y],
        [w, h],
        |top, mapped, stride, row_bytes| {
            let gray = &mut gray[top as usize * row_len..];
            gray.par_chunks_mut(row_len).zip(mapped.par_chunks(stride)).for_each(|(out, row)| {
                let row = &row[..row_bytes];
                if rgba {
                    for (o, p) in out.iter_mut().zip(row.as_chunks::<4>().0) {
                        *o = p[0];
                    }
                } else {
                    out.copy_from_slice(row);
                }
            });
        },
    )
    .map_err(CoreError::from)?;
    GrayImage::from_raw(w, h, gray)
        .ok_or_else(|| Error::InvalidState("map buffer size mismatch".into()))
}

/// Download `rect` of an r32float map of frame planes in [0, 1] as a
/// 16-bit image, each plane quantized to `round(plane × 65535)`.
pub(super) fn download_planes(
    ctx: &GpuContext,
    texture: &wgpu::Texture,
    rect: Rect,
) -> Result<Gray16Image> {
    let (w, h) = (rect.width, rect.height);
    let row_len = w as usize;
    let mut planes = vec![0u16; row_len * h as usize];
    download_texture_rows(
        ctx,
        texture,
        [rect.x, rect.y],
        [w, h],
        |top, mapped, stride, row_bytes| {
            let planes = &mut planes[top as usize * row_len..];
            planes.par_chunks_mut(row_len).zip(mapped.par_chunks(stride)).for_each(|(out, row)| {
                for (o, &b) in out.iter_mut().zip(row[..row_bytes].as_chunks::<4>().0) {
                    *o = (f32::from_ne_bytes(b).clamp(0.0, 1.0) * 65535.0).round() as u16;
                }
            });
        },
    )
    .map_err(CoreError::from)?;
    Gray16Image::from_raw(w, h, planes)
        .ok_or_else(|| Error::InvalidState("frame map buffer size mismatch".into()))
}

/// Download `rect` of a compact [`WinnerRecord`] and expand + quantize it
/// directly into a full-resolution 16-bit frame map on the CPU, matching the
/// GPU `frame_map` shader + [`download_planes`] bit-for-bit.
pub(super) fn download_winner_planes(
    ctx: &GpuContext,
    record: WinnerRecord<'_>,
    rect: Rect,
) -> Result<Gray16Image> {
    let (w, h) = (rect.width, rect.height);
    if w == 0 || h == 0 {
        return Gray16Image::from_raw(w, h, Vec::new())
            .ok_or_else(|| Error::InvalidState("frame map buffer size mismatch".into()));
    }
    let shift = record.shift;
    let rx0 = rect.x >> shift;
    let ry0 = rect.y >> shift;
    let rx1 = (rect.x + w - 1) >> shift;
    let ry1 = (rect.y + h - 1) >> shift;
    let rw = rx1 - rx0 + 1;
    let rh = ry1 - ry0 + 1;

    let lut: Vec<u16> = (0..record.planes.max(1))
        .map(|i| (FramePlane::new(i, record.planes).plane.clamp(0.0, 1.0) * 65535.0).round() as u16)
        .collect();
    let last = (record.recorded_total.max(2) - 1) as f32;
    let max_idx = lut.len() - 1;

    let rw_usize = rw as usize;
    let mut compact = vec![0u16; rw_usize * rh as usize];
    download_texture_rows(
        ctx,
        record.texture,
        [rx0, ry0],
        [rw, rh],
        |top, mapped, stride, row_bytes| {
            let dst_rows = &mut compact[top as usize * rw_usize..];
            dst_rows.par_chunks_mut(rw_usize).zip(mapped.par_chunks(stride)).for_each(
                |(out, row)| {
                    for (o, &b) in out.iter_mut().zip(row[..row_bytes].as_chunks::<4>().0) {
                        let plane = f32::from_ne_bytes(b);
                        let idx = ((plane * last).round().max(0.0) as usize).min(max_idx);
                        *o = lut[idx];
                    }
                },
            );
        },
    )
    .map_err(CoreError::from)?;

    let w_usize = w as usize;
    let mut planes = vec![0u16; w_usize * h as usize];
    planes.par_chunks_mut(w_usize).enumerate().for_each(|(y_rel, row)| {
        let ry = (((rect.y + y_rel as u32) >> shift) - ry0) as usize;
        let src_row = &compact[ry * rw_usize..(ry + 1) * rw_usize];
        for (x_rel, dst) in row.iter_mut().enumerate() {
            let rx = (((rect.x + x_rel as u32) >> shift) - rx0) as usize;
            *dst = src_row[rx];
        }
    });
    Gray16Image::from_raw(w, h, planes)
        .ok_or_else(|| Error::InvalidState("frame map buffer size mismatch".into()))
}

/// Copy a rectangle of a texture into a fresh displayable, readable one.
pub(super) fn crop_texture(ctx: &GpuContext, source: &wgpu::Texture, rect: Rect) -> wgpu::Texture {
    let cropped = ctx.create_texture(
        rect.width,
        rect.height,
        source.format(),
        wgpu::TextureUsages::COPY_DST
            | wgpu::TextureUsages::COPY_SRC
            | wgpu::TextureUsages::TEXTURE_BINDING,
        "cropped_result",
    );
    let mut encoder = ctx.encoder("crop_result");
    encoder.copy_texture_to_texture(
        wgpu::TexelCopyTextureInfo {
            texture: source,
            mip_level: 0,
            origin: wgpu::Origin3d { x: rect.x, y: rect.y, z: 0 },
            aspect: wgpu::TextureAspect::All,
        },
        wgpu::TexelCopyTextureInfo {
            texture: &cropped,
            mip_level: 0,
            origin: wgpu::Origin3d::ZERO,
            aspect: wgpu::TextureAspect::All,
        },
        wgpu::Extent3d { width: rect.width, height: rect.height, depth_or_array_layers: 1 },
    );
    ctx.submit(encoder);
    cropped
}

#[cfg(test)]
mod tests {
    use super::*;
    use deptheos_core::StackInfo;
    use deptheos_core::pyramid::{PyramidConfig, PyramidStacker};
    use image::{DynamicImage, RgbImage};

    fn test_frame(width: u32, height: u32, phase: u32) -> DynamicImage {
        DynamicImage::ImageRgb8(RgbImage::from_fn(width, height, |x, y| {
            let sharp = ((x / 3 + y / 3 + phase) % 2) as u8 * 220;
            let region = if (x + y * 2) % 3 == phase % 3 { sharp } else { 80 };
            image::Rgb([region, region / 2, 255 - region])
        }))
    }

    #[test]
    fn winner_planes_match_gpu_expanded_frame_map() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        // Odd dimensions, crop offsets (odd & even), and `finalize_taken`.
        let (w, h) = (67, 53);
        for taken in [false, true] {
            let total = if taken { 5 } else { 3 };
            let mut stacker = PyramidStacker::new(
                ctx.clone(),
                PyramidConfig::default(),
                StackInfo { total_frames: total, is_linear: false },
            );
            for i in 0..3 {
                stacker.accumulate(&test_frame(w, h, i), None).unwrap();
            }
            if taken {
                stacker.finalize_taken().unwrap();
            } else {
                stacker.finalize().unwrap();
            }
            let record = stacker.winner_record().expect("winner record");
            let full = stacker.frame_map().expect("gpu frame map");
            for rect in [
                Rect { x: 0, y: 0, width: w, height: h },
                Rect { x: 1, y: 1, width: w - 2, height: h - 2 },
                Rect { x: 3, y: 2, width: 31, height: 29 },
                Rect { x: 2, y: 3, width: 30, height: 28 },
            ] {
                let cpu = download_winner_planes(&ctx, record, rect).unwrap();
                let gpu = download_planes(&ctx, full, rect).unwrap();
                assert_eq!(
                    cpu.as_raw(),
                    gpu.as_raw(),
                    "mismatch for taken={taken}, rect={rect:?}"
                );
            }
        }
    }
}

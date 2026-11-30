//! A drawn picture's histogram, counted on the GPU (`histogram.wgsl`)
//! without reading the picture back.

use deptheos_core::pack::{QUANTIZE_MODULE, threshold_bind_group};
use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{
    Download, WORKGROUP_SIZE, create_bind_group, create_compute_pipeline, dispatch_compute_with,
    tex,
};

use super::Region;

const BYTES: u64 = 4 * 256 * 4;

pub(super) struct Count {
    pipeline: wgpu::ComputePipeline,
    thresholds: wgpu::BindGroup,
}

impl Count {
    pub(super) fn new(ctx: &GpuContext) -> Self {
        let source = include_str!("histogram.wgsl");
        let module = ctx.create_shader_module_composed(source, "histogram", &[QUANTIZE_MODULE]);
        let pipeline = create_compute_pipeline(&ctx.device, &module, "histogram");
        let thresholds = threshold_bind_group(ctx, &pipeline);
        Self { pipeline, thresholds }
    }
}

/// How many pixels of a window show each 8-bit value.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Bins {
    /// Red, green, blue.
    pub channels: [[u32; 256]; 3],
    /// Rec. 709 luma of the display values.
    pub luminance: [u32; 256],
}

/// A window's [`Bins`], submitted to the GPU and not yet read back.
pub struct PendingBins(Download);

impl PendingBins {
    /// Wait for the GPU to count them.
    pub fn read(self, ctx: &GpuContext) -> deptheos_gpu::Result<Bins> {
        let bytes = self.0.read(ctx)?;
        let curve = |c: usize| -> [u32; 256] {
            std::array::from_fn(|i| {
                let at = 4 * (256 * c + i);
                u32::from_le_bytes(bytes[at..at + 4].try_into().expect("4 bytes"))
            })
        };
        Ok(Bins { channels: [0, 1, 2].map(curve), luminance: curve(3) })
    }
}

impl super::DngRenderPipeline {
    /// Submit a count of every pixel of `window` of `picture`, a drawn
    /// output in display values. The picture may go back to its pool then.
    pub fn count_bins(
        &self,
        ctx: &GpuContext,
        picture: &wgpu::Texture,
        window: Region,
    ) -> PendingBins {
        let bins = ctx.create_storage_buffer("histogram_bins", BYTES, wgpu::BufferUsages::COPY_SRC);
        let area = [window.x, window.y, window.width, window.height];
        let area = ctx.create_buffer_with_data(
            "histogram_window",
            bytemuck::cast_slice(&area),
            wgpu::BufferUsages::UNIFORM,
        );
        let view = picture.create_view(&Default::default());
        let group = create_bind_group(
            &ctx.device,
            &self.count.pipeline,
            0,
            "histogram",
            &[tex(&view), bins.as_entire_binding(), area.as_entire_binding()],
        );
        let mut encoder = ctx.encoder("histogram");
        dispatch_compute_with(
            &mut encoder,
            &self.count.pipeline,
            &[&group, &self.count.thresholds],
            "histogram",
            window.width,
            window.height,
            WORKGROUP_SIZE,
        );
        PendingBins(Download::submit(ctx, encoder, &bins, BYTES))
    }
}

#[cfg(test)]
mod tests {
    use deptheos_core::io::{quantize_u16, u16_to_u8};

    use super::*;

    const WIDTH: u32 = 1024;

    /// `texels` (RGBA, rows of [`WIDTH`]) as a texture of `format`.
    fn texture(ctx: &GpuContext, format: wgpu::TextureFormat, texels: &[u8]) -> wgpu::Texture {
        let row = WIDTH * format.block_copy_size(None).unwrap();
        let size = wgpu::Extent3d {
            width: WIDTH,
            height: texels.len() as u32 / row,
            depth_or_array_layers: 1,
        };
        let texture = ctx.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("histogram_test"),
            size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        let layout = wgpu::TexelCopyBufferLayout {
            offset: 0,
            bytes_per_row: Some(row),
            rows_per_image: None,
        };
        ctx.queue.write_texture(texture.as_image_copy(), texels, layout, size);
        texture
    }

    /// The bins of `window` of `codes`, rows of [`WIDTH`], on the CPU.
    fn counted(codes: &[[u16; 3]], window: Region) -> Bins {
        let mut bins = Bins { channels: [[0; 256]; 3], luminance: [0; 256] };
        for y in window.y..window.y + window.height {
            for x in window.x..window.x + window.width {
                let v = codes[(y * WIDTH + x) as usize].map(u16_to_u8);
                for (channel, v) in bins.channels.iter_mut().zip(v) {
                    channel[usize::from(v)] += 1;
                }
                let [r, g, b] = v.map(u32::from);
                let luma = (2126 * r + 7152 * g + 722 * b + 5000) / 10_000;
                bins.luminance[luma as usize] += 1;
            }
        }
        bins
    }

    fn windows(height: u32) -> [Region; 2] {
        let part = Region { x: 5, y: 3, width: WIDTH - 22, height: height - 7 };
        [Region::whole(WIDTH, height), part]
    }

    /// Floats at, just below and just above where each 16-bit code starts,
    /// and past both ends, count as the CPU rounds them, with any alpha.
    #[test]
    fn float_pixels_count_as_the_cpu_rounds_them() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let pipeline = super::super::DngRenderPipeline::new(&ctx);
        let edges = (0..=65_535u32).flat_map(|k| {
            let edge = ((f64::from(k) - 0.5) / 65_535.0).max(0.0) as f32;
            let below = if edge > 0.0 { edge.next_down() } else { -0.25 };
            [below, edge, edge.next_up(), if k % 2 == 0 { 1.5 } else { k as f32 / 65_535.0 }]
        });
        let values: Vec<f32> = edges.collect();
        let n = values.len();
        let pixels: Vec<[f32; 3]> =
            (0..n).map(|i| [values[i], values[n - 1 - i], values[(i * 7) % n]]).collect();
        let texels: Vec<f32> = pixels
            .iter()
            .enumerate()
            .flat_map(|(i, &[r, g, b])| [r, g, b, (i % 2) as f32])
            .collect();
        let format = wgpu::TextureFormat::Rgba32Float;
        let picture = texture(&ctx, format, bytemuck::cast_slice(&texels));
        let codes: Vec<_> = pixels.iter().map(|p| p.map(quantize_u16)).collect();
        for window in windows(picture.height()) {
            let bins = pipeline.count_bins(&ctx, &picture, window).read(&ctx).unwrap();
            assert!(bins == counted(&codes, window), "{window:?}");
        }
    }

    /// Every stored 16-bit code counts as the CPU's 8-bit value of it.
    #[test]
    fn every_16_bit_code_counts_as_its_8_bit_value() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        if !ctx.format_support.rgba16unorm_storage {
            return;
        }
        let pipeline = super::super::DngRenderPipeline::new(&ctx);
        let codes: Vec<[u16; 3]> =
            (0..=65_535u16).map(|k| [k, 65_535 - k, k.wrapping_mul(257)]).collect();
        let texels: Vec<u16> =
            codes.iter().flat_map(|&[r, g, b]| [r, g, b, r % 2 * 65_535]).collect();
        let format = wgpu::TextureFormat::Rgba16Unorm;
        let picture = texture(&ctx, format, bytemuck::cast_slice(&texels));
        for window in windows(picture.height()) {
            let bins = pipeline.count_bins(&ctx, &picture, window).read(&ctx).unwrap();
            assert!(bins == counted(&codes, window), "{window:?}");
        }
    }
}

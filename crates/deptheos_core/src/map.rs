//! The 8-bit rendering of the stackers' live pictures (the pyramid's
//! winner record, the depth map, the wavelet's winners and frame map), one
//! kernel for all of them.

use std::sync::Arc;

use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{create_bind_group, create_compute_pipeline, dispatch_compute, tex};
use wgpu::Texture;

use crate::error::{CoreError, Result};

/// How a map rendered smaller reduces each pixel's footprint (`map.wgsl`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MapReduce {
    /// The box average: the depth map, whose in-between values are blends.
    Average,
    /// The center texel: a map naming one frame a pixel, where an average
    /// of two planes would name a third frame.
    Pick,
}

mod params {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    #[derive(Clone, Copy, encase::ShaderType)]
    pub(super) struct MapParams {
        pub(super) reduce: u32,
        /// Map pixel `p` is texel `p >> shift`.
        pub(super) shift: u32,
        /// The map's size, in pixels.
        pub(super) width: u32,
        pub(super) height: u32,
    }
}

/// The map kernel, compiled once a device for every stacker
/// (`GpuContext::programs`): Rgba8Unorm output always, R8Unorm where the
/// adapter stores it (`GpuContext::map_format`).
struct MapKernel {
    rgba8: wgpu::ComputePipeline,
    r8: Option<wgpu::ComputePipeline>,
}

impl MapKernel {
    fn new(ctx: &GpuContext) -> Self {
        let module = ctx.create_shader_module_composed(
            include_str!("map.wgsl"),
            "map",
            &[crate::pipelines::WARP_MODULE],
        );
        Self {
            rgba8: create_compute_pipeline(&ctx.device, &module, "map_to_rgba8"),
            r8: ctx
                .format_support
                .r8_storage
                .then(|| create_compute_pipeline(&ctx.device, &module, "map_to_r8")),
        }
    }
}

/// The map kernel reducing one way.
pub(crate) struct MapPipelines {
    kernel: Arc<MapKernel>,
    /// `MapParams::reduce`.
    reduce: u32,
}

impl MapPipelines {
    pub fn new(ctx: &GpuContext, reduce: MapReduce) -> Self {
        let reduce = match reduce {
            MapReduce::Average => 0,
            MapReduce::Pick => 1,
        };
        Self { kernel: ctx.programs(MapKernel::new), reduce }
    }

    fn for_format(&self, format: wgpu::TextureFormat) -> Result<&wgpu::ComputePipeline> {
        match format {
            wgpu::TextureFormat::Rgba8Unorm => Ok(&self.kernel.rgba8),
            wgpu::TextureFormat::R8Unorm => self.kernel.r8.as_ref().ok_or_else(|| {
                CoreError::InvalidState("this GPU cannot store R8Unorm; use map_format()".into())
            }),
            other => Err(CoreError::InvalidState(format!("{other:?} is not a map format"))),
        }
    }

    /// Render `map` to a new 8-bit texture in `format`, its longest side
    /// capped at `max_side` (`None`: full size).
    pub fn render(
        &self,
        ctx: &GpuContext,
        map: &Texture,
        max_side: Option<u32>,
        format: wgpu::TextureFormat,
    ) -> Result<(Texture, u32, u32)> {
        self.render_blocks(ctx, map, (map.width(), map.height(), 0), max_side, format)
    }

    /// [`Self::render`] of `map` upsampled bilinearly to `size` as it is
    /// read (`upsampled_sample`); at its own size, `map` itself.
    pub fn render_at(
        &self,
        ctx: &GpuContext,
        map: &Texture,
        [width, height]: [u32; 2],
        max_side: Option<u32>,
        format: wgpu::TextureFormat,
    ) -> Result<(Texture, u32, u32)> {
        self.render_blocks(ctx, map, (width, height, 0), max_side, format)
    }

    /// [`Self::render`] for a `width`×`height` map stored a texel per
    /// 2^`shift` × 2^`shift` block of pixels; with no shift and a smaller
    /// `map`, upsampled ([`Self::render_at`]).
    pub fn render_blocks(
        &self,
        ctx: &GpuContext,
        map: &Texture,
        blocks: (u32, u32, u32),
        max_side: Option<u32>,
        format: wgpu::TextureFormat,
    ) -> Result<(Texture, u32, u32)> {
        let mut encoder = ctx.encoder("map_u8");
        let rendered = self.encode_blocks(ctx, &mut encoder, map, blocks, max_side, format)?;
        ctx.submit(encoder);
        Ok(rendered)
    }

    /// [`Self::render_blocks`] into `encoder`, for the caller to submit
    /// with the work that writes `map`.
    pub fn encode_blocks(
        &self,
        ctx: &GpuContext,
        encoder: &mut wgpu::CommandEncoder,
        map: &Texture,
        (width, height, shift): (u32, u32, u32),
        max_side: Option<u32>,
        format: wgpu::TextureFormat,
    ) -> Result<(Texture, u32, u32)> {
        let pipeline = self.for_format(format)?;
        let params = params::MapParams { reduce: self.reduce, shift, width, height };
        let params = ctx.create_uniform_buffer(&params, "map_params");
        let (width, height) = map_size(width, height, max_side);
        let output = ctx.create_texture(
            width,
            height,
            format,
            wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            "map_u8",
        );
        let (view, output_view) =
            (map.create_view(&Default::default()), output.create_view(&Default::default()));
        let resources = [tex(&view), tex(&output_view), params.as_entire_binding()];
        let bind_group = create_bind_group(&ctx.device, pipeline, 0, "map_u8", &resources);
        dispatch_compute(encoder, pipeline, &bind_group, "map_u8", width, height);
        Ok((output, width, height))
    }
}

/// The size a map renders at with its longest side capped; sides ≥ 1.
pub(crate) fn map_size(width: u32, height: u32, max_side: Option<u32>) -> (u32, u32) {
    match max_side {
        Some(side) if width.max(height) > side.max(1) => {
            let s = side.max(1) as f64 / width.max(height) as f64;
            (
                ((width as f64 * s).round() as u32).max(1),
                ((height as f64 * s).round() as u32).max(1),
            )
        }
        _ => (width, height),
    }
}

#[cfg(test)]
mod tests {
    use super::map_size;

    #[test]
    fn map_size_caps_the_longest_side() {
        assert_eq!(map_size(7000, 6300, None), (7000, 6300));
        assert_eq!(map_size(800, 600, Some(1024)), (800, 600));
        assert_eq!(map_size(8192, 5464, Some(1024)), (1024, 683));
        assert_eq!(map_size(100, 4000, Some(1024)), (26, 1024));
        assert_eq!(map_size(5000, 1, Some(10)), (10, 1));
    }
}

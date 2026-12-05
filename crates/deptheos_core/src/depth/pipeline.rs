use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{create_compute_pipeline, create_tiled_compute_pipeline};
use wgpu::ComputePipeline;

use crate::focus::FocusKernels;
use crate::map::{MapPipelines, MapReduce};
use crate::scalar::FillPipeline;

pub struct DepthPipelines {
    // Accumulation
    pub focus: FocusKernels,
    pub depth_wta_accumulate: ComputePipeline,

    // Finalization
    pub opacity_diff: ComputePipeline,
    pub histogram_accumulate: ComputePipeline,
    pub histogram_percentile: ComputePipeline,
    pub normalize_opacity: ComputePipeline,
    pub iir_sweep: ComputePipeline,
    pub depth_feather: ComputePipeline,
    pub upsample_bilinear: ComputePipeline,

    // Blend
    pub blend_warp: ComputePipeline,
    pub gauss_down2: ComputePipeline,
    /// The depth pyramid's levels above 1, and level 1 from the map grid.
    pub conf_down2: ComputePipeline,
    pub conf_down2_map: ComputePipeline,
    pub blend_level: ComputePipeline,
    /// `blend_level` at level 0, reading the map grid.
    pub blend_level_map: ComputePipeline,
    pub blend_top: ComputePipeline,
    /// `blend_top` for a one-level pyramid, reading the map grid.
    pub blend_top_map: ComputePipeline,
    pub collapse_level: ComputePipeline,
    /// Level 0 of the collapse, over its accumulator, then into the result.
    pub collapse_base: ComputePipeline,
    pub store_base: ComputePipeline,
    pub blend_resolve_top: ComputePipeline,

    // Visualization
    pub map: MapPipelines,

    /// Starts the WTA's best focus at −1.
    pub fill: FillPipeline,
}

impl DepthPipelines {
    /// `blend_level` for pyramid level `level`.
    pub fn blend_level_at(&self, level: usize) -> &ComputePipeline {
        if level == 0 { &self.blend_level_map } else { &self.blend_level }
    }

    /// `blend_top` for a pyramid whose top is level `top`.
    pub fn blend_top_at(&self, top: usize) -> &ComputePipeline {
        if top == 0 { &self.blend_top_map } else { &self.blend_top }
    }

    pub fn new(ctx: &GpuContext) -> Self {
        let module = ctx.create_shader_module_composed(
            include_str!("depth.wgsl"),
            "depth",
            crate::pipelines::SHARED_SHADER_MODULES,
        );
        let device = &ctx.device;
        let make = |name| create_compute_pipeline(device, &module, name);

        Self {
            focus: FocusKernels::new(ctx, &module),
            depth_wta_accumulate: make("depth_wta_accumulate"),
            opacity_diff: make("opacity_diff"),
            histogram_accumulate: make("histogram_accumulate"),
            histogram_percentile: make("histogram_percentile"),
            normalize_opacity: make("normalize_opacity"),
            iir_sweep: make("iir_sweep"),
            depth_feather: make("depth_feather"),
            upsample_bilinear: make("upsample_bilinear"),
            blend_warp: make("blend_warp"),
            // Tiled kernel: every tile entry is written before it is read.
            gauss_down2: create_tiled_compute_pipeline(device, &module, "gauss_down2"),
            conf_down2: make("conf_down2"),
            conf_down2_map: make("conf_down2_map"),
            blend_level: make("blend_level"),
            blend_level_map: make("blend_level_map"),
            blend_top: make("blend_top"),
            blend_top_map: make("blend_top_map"),
            collapse_level: make("collapse_level"),
            collapse_base: make("collapse_base"),
            store_base: make("store_base"),
            blend_resolve_top: make("blend_resolve_top"),
            map: MapPipelines::new(ctx, MapReduce::Average),
            fill: FillPipeline::new(ctx),
        }
    }
}

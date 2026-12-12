use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{create_compute_pipeline, create_tiled_compute_pipeline};
use wgpu::ComputePipeline;

use crate::map::{MapPipelines, MapReduce};
use crate::pack::{QUANTIZE_MODULE, threshold_bind_group};
use crate::scalar::FillPipeline;

pub struct PyramidPipelines {
    pub warp_rgba: ComputePipeline,
    pub downsample: ComputePipeline,
    pub laplacian_add: ComputePipeline,
    /// Fused final collapse + crop + u16 pack into Rgba16Unorm (pipeline + threshold BG),
    /// available when the adapter supports `rgba16unorm_storage`.
    pub laplacian_add_u16: Option<(ComputePipeline, wgpu::BindGroup)>,
    pub focus_wta: ComputePipeline,
    pub focus_wta_record: ComputePipeline,
    pub accumulate_sum: ComputePipeline,
    pub normalize: ComputePipeline,
    pub prior_downsample: ComputePipeline,
    /// The winner record at full size, its planes a given stack's.
    pub frame_map: ComputePipeline,
    /// The picture while a stack runs: the winner record's planes.
    pub live_map: MapPipelines,
    /// Starts the running bests at `FOCUS_SENTINEL`.
    pub fill: FillPipeline,
}

impl PyramidPipelines {
    pub fn new(ctx: &GpuContext) -> Self {
        let module = ctx.create_shader_module_composed(
            include_str!("pyramid.wgsl"),
            "pyramid",
            crate::pipelines::SHARED_SHADER_MODULES,
        );
        let device = &ctx.device;
        let make = |name| create_compute_pipeline(device, &module, name);

        let laplacian_add_u16 = ctx.format_support.rgba16unorm_storage.then(|| {
            let mut modules = crate::pipelines::SHARED_SHADER_MODULES.to_vec();
            modules.push(QUANTIZE_MODULE);
            let u16_module = ctx.create_shader_module_composed(
                include_str!("collapse_u16.wgsl"),
                "pyramid_collapse_u16",
                &modules,
            );
            let pipeline = create_compute_pipeline(device, &u16_module, "laplacian_add_u16");
            let thresholds = threshold_bind_group(ctx, &pipeline);
            (pipeline, thresholds)
        });

        Self {
            warp_rgba: make("warp_rgba"),
            // Tiled kernels: every tile entry they read is written first.
            downsample: create_tiled_compute_pipeline(device, &module, "downsample"),
            laplacian_add: make("laplacian_add"),
            laplacian_add_u16,
            focus_wta: create_tiled_compute_pipeline(device, &module, "focus_wta"),
            focus_wta_record: create_tiled_compute_pipeline(device, &module, "focus_wta_record"),
            accumulate_sum: make("accumulate_sum"),
            normalize: make("normalize_coarsest"),
            prior_downsample: create_tiled_compute_pipeline(device, &module, "prior_downsample"),
            frame_map: make("frame_map"),
            live_map: MapPipelines::new(ctx, MapReduce::Pick),
            fill: FillPipeline::new(ctx),
        }
    }
}

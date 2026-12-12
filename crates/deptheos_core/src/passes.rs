//! Where a frame's dispatches are recorded: one compute pass for them all,
//! or a timed pass each while GPU profiling is on, so its timestamps stay
//! per kernel. Both record the same dispatches in the same order.

use deptheos_gpu::gpu_utils::dispatch_compute_with;

/// The compute passes a frame's dispatches go into.
pub(crate) enum Passes<'p, 'e> {
    /// A timed pass per dispatch, for the profiler.
    Timed(&'p mut wgpu::CommandEncoder),
    /// Every dispatch in one pass.
    Batched(&'p mut wgpu::ComputePass<'e>),
}

impl Passes<'_, '_> {
    /// Record `f`'s dispatches into `encoder`, batched unless profiling.
    pub(crate) fn record(
        encoder: &mut wgpu::CommandEncoder,
        label: &str,
        f: impl FnOnce(&mut Passes<'_, '_>),
    ) {
        if deptheos_gpu::profile::is_active() {
            f(&mut Passes::Timed(encoder));
        } else {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some(label),
                timestamp_writes: None,
            });
            f(&mut Passes::Batched(&mut pass));
        }
    }

    /// Dispatch `pipeline` over `width`×`height` in `group`×`group`
    /// workgroups, with `bind_groups` at indices 0, 1, ...
    pub(crate) fn dispatch(
        &mut self,
        pipeline: &wgpu::ComputePipeline,
        bind_groups: &[&wgpu::BindGroup],
        label: &str,
        (width, height): (u32, u32),
        group: u32,
    ) {
        match self {
            Self::Timed(encoder) => {
                dispatch_compute_with(encoder, pipeline, bind_groups, label, width, height, group);
            }
            Self::Batched(pass) => {
                pass.set_pipeline(pipeline);
                for (index, bind_group) in bind_groups.iter().enumerate() {
                    pass.set_bind_group(index as u32, *bind_group, &[]);
                }
                pass.dispatch_workgroups(width.div_ceil(group), height.div_ceil(group), 1);
            }
        }
    }
}

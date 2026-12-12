//! The Pyramid and Depth stackers' warped base, held as a ring of rows
//! (ADR-115).
//!
//! Each step warps the next rows over the oldest, then every pass that
//! depends on them runs as far as its inputs go: every row of every pass
//! is dispatched once a frame, in whole workgroups. `deptheos::bands` in
//! the shaders maps a row to its place.

use std::ops::Range;

use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{create_bind_group, dispatch_compute_with};

/// The ring's rows, a power of two. A frame no taller is warped at once.
pub(crate) const RING_ROWS: u32 = 512;

// Wrapped in a module so the inner allow covers the layout-check fns the
// encase derive generates.
mod params {
    #![allow(dead_code)]

    /// `Band` in the shaders (`deptheos::bands`).
    #[derive(Clone, Copy, encase::ShaderType)]
    pub(super) struct Band {
        pub(super) first_row: u32,
        pub(super) row_mask: u32,
        pub(super) height: u32,
    }
}
use params::Band;

/// A texture the passes read by row: its image's height, and the mask that
/// takes a row to its place (all ones where every row is held).
#[derive(Clone, Copy, Debug)]
pub(crate) struct Rows {
    pub(crate) height: u32,
    mask: u32,
}

impl Rows {
    /// An image held whole.
    pub(crate) fn whole(height: u32) -> Self {
        Self { height, mask: u32::MAX }
    }

    /// A warped base `height` rows tall: a ring, or whole if it fits one
    /// or `whole` says so.
    pub(crate) fn base(height: u32, whole: bool) -> Self {
        if whole || height <= RING_ROWS {
            Self::whole(height)
        } else {
            Self { height, mask: RING_ROWS - 1 }
        }
    }

    /// The rows its texture holds.
    pub(crate) fn held(self) -> u32 {
        if self.mask == u32::MAX { self.height } else { RING_ROWS }
    }

    /// The rows warped after each step, `step` more at a time.
    pub(crate) fn steps(self, step: u32) -> impl Iterator<Item = u32> {
        let step = if self.mask == u32::MAX { self.height } else { step };
        (1..=self.height.div_ceil(step)).map(move |k| (k * step).min(self.height))
    }
}

/// The warped base's bytes for a `width`×`height` frame at most, with
/// Metal's 1/16 texture padding.
pub(crate) fn ring_bytes(width: u32, height: u32) -> u64 {
    u64::from(width) * u64::from(height.min(RING_ROWS)) * 17
}

/// How far a pass whose inputs reach `limit` rows gets: whole workgroups of
/// `group`, or all `height` rows once its inputs are `complete`.
pub(crate) fn reach(complete: bool, height: u32, limit: u32, group: u32) -> u32 {
    if complete { height } else { (limit / group * group).min(height) }
}

/// One dispatch of a pass: its rows, and where they start as a uniform.
pub(crate) struct BandPass {
    rows: u32,
    band: wgpu::BindGroup,
}

impl BandPass {
    /// `rows` of `pipeline`, whose banded image is `image`; `None` if there
    /// are none. `rows` starts at a workgroup.
    pub(crate) fn new(
        ctx: &GpuContext,
        pipeline: &wgpu::ComputePipeline,
        image: Rows,
        rows: Range<u32>,
    ) -> Option<Self> {
        if rows.is_empty() {
            return None;
        }
        let band = Band { first_row: rows.start, row_mask: image.mask, height: image.height };
        let uniform = ctx.create_uniform_buffer(&band, "band");
        let band =
            create_bind_group(&ctx.device, pipeline, 1, "band", &[uniform.as_entire_binding()]);
        Some(Self { rows: rows.len() as u32, band })
    }

    /// Dispatch it over `width` columns, in `group`×`group` workgroups.
    pub(crate) fn encode(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        pipeline: &wgpu::ComputePipeline,
        resources: &wgpu::BindGroup,
        label: &str,
        width: u32,
        group: u32,
    ) {
        let groups = [resources, &self.band];
        dispatch_compute_with(encoder, pipeline, &groups, label, width, self.rows, group);
    }

    /// Like [`Self::encode`], with an additional `@group(2)` bind group.
    pub(crate) fn encode_with_extra(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        pipeline: &wgpu::ComputePipeline,
        (resources, extra): (&wgpu::BindGroup, &wgpu::BindGroup),
        label: &str,
        width: u32,
        group: u32,
    ) {
        let groups = [resources, &self.band, extra];
        dispatch_compute_with(encoder, pipeline, &groups, label, width, self.rows, group);
    }

    /// Record this dispatch into an already-open compute pass.
    pub(crate) fn record_in_pass<'a>(
        &'a self,
        pass: &mut wgpu::ComputePass<'a>,
        pipeline: &'a wgpu::ComputePipeline,
        resources: &'a wgpu::BindGroup,
        extra: Option<&'a wgpu::BindGroup>,
        width: u32,
        group: u32,
    ) {
        pass.set_pipeline(pipeline);
        pass.set_bind_group(0, resources, &[]);
        pass.set_bind_group(1, &self.band, &[]);
        if let Some(extra) = extra {
            pass.set_bind_group(2, extra, &[]);
        }
        pass.dispatch_workgroups(width.div_ceil(group), self.rows.div_ceil(group), 1);
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// A ring as a run fills it, which checks every read of it.
    pub(crate) struct Ring {
        rows: Rows,
        warped: u32,
    }

    impl Ring {
        pub(crate) fn new(rows: Rows) -> Self {
            Self { rows, warped: 0 }
        }

        pub(crate) fn warp_to(&mut self, end: u32) {
            assert!(end > self.warped && end <= self.rows.height);
            assert!(end - self.warped <= self.rows.held());
            self.warped = end;
        }

        /// Rows `first..=last`, clamped to the image, are warped and held.
        pub(crate) fn read(&self, first: i64, last: i64) {
            let max = i64::from(self.rows.height) - 1;
            let (first, last) = (first.clamp(0, max), last.clamp(0, max));
            let warped = i64::from(self.warped);
            assert!(last < warped, "row {last} of {warped} warped");
            let oldest = warped - i64::from(self.rows.held());
            assert!(first >= oldest, "row {first} overwritten ({oldest} is the oldest)");
        }
    }

    /// Frame heights either side of every size the schedules turn on.
    pub(crate) fn heights() -> impl Iterator<Item = u32> {
        (1..70).chain(RING_ROWS - 40..RING_ROWS * 3 + 40).chain([3001, 4000, 5464, 8192, 11_648])
    }
}

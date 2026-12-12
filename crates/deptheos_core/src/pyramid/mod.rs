//! Pyramid focus stacking (Burt & Adelson 1983 Laplacian pyramid, soft WTA).
//!
//! One `accumulate` per frame, `collapse` for the stack so far after any
//! of them, then `finalize` (the stages are `State`'s).

pub(crate) mod pipeline;

use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{
    self, WORKGROUP_SIZE, create_bind_group, dispatch_compute, dispatch_compute_with, encode_clear,
    tex,
};
use image::math::Rect;
use pipeline::PyramidPipelines;
use std::ops::Range;
use std::sync::Arc;
use tracing::{debug, info};
use wgpu::Texture;

use crate::StackInfo;
use crate::accum::{FinishBuffers, check_accum_fits, create_accum, level_sizes};
use crate::bands::{BandPass, RING_ROWS, Rows, reach, ring_bytes};
use crate::error::{CoreError, Result};
use crate::focus::{BlurParams, blur_half_width, iir_blur_sigma};
use crate::plane::FramePlane;
use crate::scalar::ScalarMap;
use crate::stacker::{self, Intake};
use crate::transform::{FrameAlignment, WarpParams};
use crate::upload::{FrameDepth, FrameInput, Source};

// Wrapped in a module so the inner allow covers the layout-check fns the
// encase derive generates.
mod params {
    #![allow(dead_code)]

    /// Per-level constants: the soft-WTA exponent and the margin mask's inputs.
    #[derive(Clone, Copy, encase::ShaderType)]
    pub(super) struct LevelParams {
        pub(super) exponent: f32,
        /// `2^level`: full-resolution pixels per pixel of this level.
        pub(super) level_scale: f32,
        /// The full-resolution frame size, for the margin mask.
        pub(super) src_w: f32,
        pub(super) src_h: f32,
        /// Where the level reads the frame's focus prior ([`prior_source`]).
        pub(super) prior_source: u32,
        /// Ratio below which a losing frame's `pow(ratio, exponent) < 1e-8`.
        pub(super) min_ratio: f32,
    }

    /// The winner record expanded to the frame map (`frame_map`).
    #[derive(Clone, Copy, encase::ShaderType)]
    pub(super) struct FrameMapParams {
        /// The recording level: full-size pixel `p` reads record pixel
        /// `p >> shift`.
        pub(super) shift: u32,
        /// The last plane's index in the stack the record was written for.
        pub(super) last: f32,
    }
    /// Crop origin and full level-0 width for `laplacian_add_u16`.
    #[derive(Clone, Copy, encase::ShaderType)]
    pub(super) struct CropParams {
        pub(super) origin_x: u32,
        pub(super) origin_y: u32,
        pub(super) full_width: u32,
        pub(super) _pad: u32,
    }
}
use params::{CropParams, FrameMapParams, LevelParams};

#[derive(Clone, Copy, Debug)]
pub struct PyramidConfig {
    /// Smoothness of the focus blend, 1.0 (sharp) to 10.0 (smooth): the WTA
    /// exponent schedule across levels.
    pub smoothness: f32,
}

/// Inclusive `smoothness` range, enforced: past 13 the WTA exponent
/// (`13 − s`) goes negative and the result NaN.
pub const SMOOTHNESS_RANGE: (f32, f32) = (1.0, 10.0);
/// The app's slider step for `smoothness`.
pub const SMOOTHNESS_STEP: f32 = 0.1;

impl PyramidConfig {
    pub const DEFAULT_SMOOTHNESS: f32 = 4.0;

    /// Reject values that would produce a degenerate or NaN result.
    pub fn validate(&self) -> Result<()> {
        crate::error::Setting::Smoothness.check(self.smoothness, SMOOTHNESS_RANGE)
    }
}

impl Default for PyramidConfig {
    fn default() -> Self {
        Self { smoothness: Self::DEFAULT_SMOOTHNESS }
    }
}

/// The level the winner record is decided at (the shader's `focus_wta`):
/// level 1 holds 2–4 px detail, where level 0's noise would decide flat
/// regions at random. Clamped below the coarsest level, which has no metric.
const RECORD_LEVEL: usize = 1;

/// The focus prior's exponent: every level's focus is multiplied by
/// `prior^PRIOR_EXPONENT`, the frame's fine-scale sharpness at
/// [`RECORD_LEVEL`], so coarse levels don't pick a blurred bright edge and
/// leave a glow. 0 is the plain per-level pick; large values tend to one
/// frame per area (ADR-120). The shader's `PRIOR_EXPONENT` matches.
pub(crate) const PRIOR_EXPONENT: f32 = 0.75;

/// The shader's `PRIOR_FROM_*`: the recording level computes the prior,
/// coarser levels read their level of it, and level 0 upsamples it.
fn prior_source(level: usize, record_level: usize) -> u32 {
    match level.cmp(&record_level) {
        std::cmp::Ordering::Equal => 0,
        std::cmp::Ordering::Greater => 1,
        std::cmp::Ordering::Less => {
            debug_assert_eq!(record_level, level + 1, "the prior upsamples by one level only");
            2
        }
    }
}

/// Levels go down until the shorter side is about this many pixels.
pub(crate) const LEVEL_FLOOR_PX: f32 = 16.0;
/// At least two levels: the focus map lives on every level but the
/// coarsest, so a single level would have none.
pub(crate) const MIN_LEVELS: usize = 2;
/// The focus blur half-width the shader's tile holds (`FW_HALO`).
const FOCUS_HALO: u32 = 3;
/// The rows `focus_wta`'s tile reads either side of its outputs.
const FW_HALO: u32 = FOCUS_HALO;
/// The best-focus start value, below every key (masked keys are in [-1, 0)).
const FOCUS_SENTINEL: f32 = -2.0;
/// The finest level's WTA exponent is `EXPONENT_BASE - smoothness`.
pub(crate) const EXPONENT_BASE: f32 = 13.0;
/// The coarsest level's exponent is the finest's times this.
pub(crate) const COARSEST_EXPONENT_RATIO: f32 = 0.5;
/// Neither end of the exponent schedule goes below this.
const MIN_EXPONENT: f32 = 1.0;
/// The focus blur's IIR radius is `(trunc(smoothness) - 1) / BLUR_RADIUS_DIVISOR`.
const BLUR_RADIUS_DIVISOR: f32 = 5.0;

/// Level count for a frame size, down to about [`LEVEL_FLOOR_PX`]: the
/// coarsest level is a plain average, so a higher floor turns exposure drift
/// into low-frequency haze over more of the image. At least [`MIN_LEVELS`].
fn num_levels(width: u32, height: u32) -> usize {
    let min_dim = width.min(height);
    (((min_dim as f32 / LEVEL_FLOOR_PX).log2().floor() as i32 + 1).max(MIN_LEVELS as i32)) as usize
}

/// Gaussian blur over the focus metric, the same σ at every level: radius
/// (trunc(smoothness) − 1)/5 through `focus::iir_blur_sigma` (σ ≈ 0.71–0.82).
/// Below smoothness 2, half-width 0, the shader's "no blur".
pub(crate) fn focus_blur(smoothness: f32) -> BlurParams {
    let blur_s = (smoothness.trunc() - 1.0).max(0.0);
    if blur_s > 0.0 {
        let sigma = iir_blur_sigma(blur_s / BLUR_RADIUS_DIVISOR);
        BlurParams { sigma, half_width: blur_half_width(sigma) }
    } else {
        BlurParams { sigma: 0.0, half_width: 0 }
    }
}

/// WTA exponent schedule: smoothness 1..10 → finest 12..3, coarsest half
/// that (at least 1), linear between. `num_levels` ≥ 2.
pub(crate) fn exponent_schedule(smoothness: f32, num_levels: usize) -> Vec<f32> {
    let finest_exponent = (EXPONENT_BASE - smoothness).max(MIN_EXPONENT);
    let coarsest_exponent = (finest_exponent * COARSEST_EXPONENT_RATIO).max(MIN_EXPONENT);
    (0..num_levels)
        .map(|level| {
            let t = level as f32 / (num_levels - 1) as f32; // num_levels ≥ 2
            finest_exponent + (coarsest_exponent - finest_exponent) * t
        })
        .collect()
}

/// Rows warped a step: the focus passes' lag behind the warp and the rows
/// they read above ([`schedule`]) fit the rest of the ring.
const STEP_ROWS: u32 = RING_ROWS - 96;

/// The rows of each pass in one step of a frame.
#[derive(Debug, PartialEq)]
struct Step {
    /// Level 0, warped into the base.
    warp: Range<u32>,
    /// Levels 1 and 2, downsampled.
    down: [Range<u32>; 2],
    /// The recording level's focus, when that is level 1.
    record: Range<u32>,
    /// Level 0's focus.
    finest: Range<u32>,
}

/// A frame's steps over levels of `heights`: level 0's focus reads the
/// prior, which the recording level's focus makes from levels 1 and 2, so
/// each pass runs as far as the one before it allows. Fewer than three
/// levels take one step, with level 0 the recording level.
fn schedule(base: Rows, heights: &[u32]) -> Vec<Step> {
    let three = heights.len() > 2;
    let height = |level: usize| if level == 0 || three { heights[level] } else { 0 };
    let halo = FW_HALO;
    let (mut warped, mut down1, mut down2, mut record, mut finest) = (0, 0, 0, 0, 0);
    let advance = |from: &mut u32, to: u32| {
        let start = std::mem::replace(from, to.max(*from));
        start..*from
    };
    base.steps(STEP_ROWS)
        .map(|end| {
            let done = end == heights[0];
            let warp = advance(&mut warped, end);
            // Output row t reads rows to 2t + 2; whole 8-row workgroups.
            let to = reach(done, heights[1], end.saturating_sub(1) / 2, 8);
            let first = advance(&mut down1, to);
            let to = reach(done, height(2), to.saturating_sub(1) / 2, 8);
            let second = advance(&mut down2, to);
            // Row y's tile reads rows to y + halo, upsampled from the next
            // level's rows to (y + halo) / 2 + 1; whole 16-row workgroups.
            let fine = down1.saturating_sub(halo);
            let coarse = (2 * down2).saturating_sub(halo + 2);
            let to = reach(done, if three { heights[1] } else { 0 }, fine.min(coarse), 16);
            let recorded = advance(&mut record, to);
            // Level 0 reads the prior's rows to y / 2 + 1 too.
            let fine = end.saturating_sub(halo);
            let coarse = (2 * down1).saturating_sub(halo + 2);
            let prior = (2 * record).saturating_sub(2);
            let to = reach(done, heights[0], fine.min(coarse).min(prior), 16);
            let level0 = advance(&mut finest, to);
            Step { warp, down: [first, second], record: recorded, finest: level0 }
        })
        .collect()
}

/// [`Step`]'s dispatches.
struct StepPasses {
    warp: Option<BandPass>,
    down: [Option<BandPass>; 2],
    record: Option<BandPass>,
    finest: Option<BandPass>,
}

/// GPU resources for the accumulation phase. Buffers only a pass reads
/// (the soft-WTA sums, focus bests, the prior pyramid) live only in the bind
/// groups, which keep them alive.
struct AccumResources {
    // Uploader target, warped into scratch_gaussian[0].
    source: Source,
    /// Each level's size, finest first.
    sizes: Vec<(u32, u32)>,
    /// The Gaussian pyramid, finest first. Level 0, the warped base, is a
    /// ring of rows (`crate::bands`).
    scratch_gaussian: Vec<Texture>,
    /// The warp and the passes of levels 0 to 2 that follow it, in order.
    steps: Vec<StepPasses>,
    /// The downsamples from level 2 down, then the focus passes of levels
    /// 2 and up, each over its whole level.
    coarse_down: Vec<BandPass>,
    coarse_focus: Vec<BandPass>,
    /// The winner record so far, as the winning frame's plane (r32float,
    /// at the recording level's size), decided at [`RECORD_LEVEL`].
    winners: Texture,
    /// The level the record is decided at.
    record_level: usize,
    /// The focus prior's downsamples from the recording level, one a level.
    prior_downsample_bgs: Vec<wgpu::BindGroup>,

    // Pre-created bind groups (these texture pairings never change)
    warp_bg: wgpu::BindGroup,
    warp_params_buffer: wgpu::Buffer, // rewritten each frame
    downsample_bgs: Vec<wgpu::BindGroup>,
    focus_wta_bgs: Vec<wgpu::BindGroup>,
    /// `@group(2)` for `focus_wta_record`: winner map, best pooled key, prior out.
    focus_record_bg: wgpu::BindGroup,
    accumulate_sum_bg: wgpu::BindGroup,
    normalize_coarsest_bg: wgpu::BindGroup,
    /// From level 1; [`PyramidStacker::encode_finishing`] makes the last.
    laplacian_add_bgs: Vec<wgpu::BindGroup>,
    /// Each level's soft-WTA sums and the finish step, for the collapse's
    /// last level, which goes into a texture of its own.
    sums: Vec<wgpu::Buffer>,
    finish: FinishBuffers,
}

impl AccumResources {
    /// The frame size, level 0's.
    fn size(&self) -> (u32, u32) {
        self.sizes[0]
    }

    /// The pyramid's levels, the coarsest last.
    fn levels(&self) -> usize {
        self.sizes.len()
    }

    /// What the result and the frame map are made from once the collapse
    /// is down to level 1; the rest is dropped.
    fn into_collapsed(self) -> Collapsed {
        Collapsed {
            size: self.size(),
            record_level: self.record_level,
            winners: self.winners,
            coarse: self.scratch_gaussian.into_iter().nth(1).expect("level 1"),
            sums: self.sums.into_iter().next().expect("level 0"),
            finish: self.finish,
        }
    }
}

/// [`AccumResources::into_collapsed`].
struct Collapsed {
    size: (u32, u32),
    record_level: usize,
    winners: Texture,
    /// Level 1 of the collapse.
    coarse: Texture,
    /// Level 0's sums.
    sums: wgpu::Buffer,
    finish: FinishBuffers,
}

/// The compact winner record produced by [`PyramidStacker::finalize`]:
/// `R32Float` plane values at `1 << shift` downsampling, avoiding a
/// full-resolution `R32Float` GPU intermediate and 4× readback traffic.
#[derive(Clone, Copy)]
pub struct WinnerRecord<'a> {
    pub texture: &'a Texture,
    pub shift: u32,
    pub full_size: (u32, u32),
    /// Total frames the record was written for (maps stored plane to index).
    pub recorded_total: u32,
    /// Final stack plane count (`<= recorded_total`, e.g. from `finalize_taken`).
    pub planes: u32,
}

/// Where a stack is.
///
/// Lifecycle: `Uninitialized` → `Accumulating` (the first
/// [`PyramidStacker::allocate`] whose textures all allocate; it stays
/// `Uninitialized` if one fails) → `Finalized`
/// ([`PyramidStacker::finalize`]; a failure before the accumulators are
/// freed leaves it `Accumulating`, one after makes it `Failed`). Changed
/// only by the [`PyramidStacker`]'s methods.
// One instance per stacker, so the size spread between variants is harmless.
#[allow(clippy::large_enum_variant)]
enum State {
    Uninitialized,
    Accumulating(AccumResources),
    Finalized {
        /// The stacked image (rgba32float or rgba16unorm).
        result: Texture,
        /// The compact winner record (r32float, at `record_level`).
        winners: Texture,
        record_level: u32,
        full_size: (u32, u32),
        recorded_total: u32,
        planes: u32,
        /// Lazily expanded full-resolution frame map for callers of `frame_map()`.
        expanded_map: std::sync::OnceLock<Texture>,
    },
    /// A failure of `finalize` once the accumulators were freed; nothing
    /// runs from here.
    Failed,
}

impl State {
    /// Whether the stack still takes frames, and so can leave one out.
    fn in_first_pass(&self) -> bool {
        matches!(self, State::Uninitialized | State::Accumulating(_))
    }
}

pub struct PyramidStacker {
    ctx: Arc<GpuContext>,
    /// Built once per device ([`GpuContext::programs`]).
    pipelines: Arc<PyramidPipelines>,
    config: PyramidConfig,
    info: StackInfo,
    state: State,
    intake: Intake,
}

/// The warp ingest's bind group: `source` resampled into the pyramid's
/// base, `base`.
fn warp_bind_group(
    ctx: &GpuContext,
    pipelines: &PyramidPipelines,
    source: &Source,
    base: &Texture,
    params: &wgpu::Buffer,
) -> wgpu::BindGroup {
    let src = source.texture().create_view(&Default::default());
    let dst = base.create_view(&Default::default());
    create_bind_group(
        &ctx.device,
        &pipelines.warp_rgba,
        0,
        "pyramid_warp_bg",
        &[tex(&src), tex(&dst), params.as_entire_binding()],
    )
}

impl PyramidStacker {
    pub fn new(ctx: Arc<GpuContext>, config: PyramidConfig, info: StackInfo) -> Self {
        Self {
            pipelines: ctx.programs(PyramidPipelines::new),
            intake: Intake::new(&ctx, info.total_frames),
            ctx,
            config,
            info,
            state: State::Uninitialized,
        }
    }

    /// Leave the next frame out, keeping its index so later frames keep theirs.
    pub fn skip_frame(&mut self) -> Result<()> {
        self.intake.skip(self.state.in_first_pass())
    }

    /// Size the pyramid ahead of the first [`Self::accumulate`], so a caller
    /// can allocate while the first frame decodes. Does nothing once sized.
    pub fn allocate(&mut self, width: u32, height: u32, depth: FrameDepth) -> Result<()> {
        if !matches!(self.state, State::Uninitialized) {
            return Ok(());
        }
        self.config.validate()?;
        self.intake.check_size(&self.ctx, width, height)?;
        check_accum_fits(&self.ctx, width, height)?;
        let accum = self.allocate_and_init(width, height, depth);
        self.state = State::Accumulating(stacker::allocated(&self.ctx, accum)?);
        debug!("pyramid stacker: accumulating");
        Ok(())
    }

    /// The peak GPU memory of a `width`×`height` stack of `depth` frames:
    /// [`Self::BYTES_PER_PIXEL`], the warped base and the source texture,
    /// as `stacker::gpu_bytes` counts. A snapshot adds
    /// [`Self::snapshot_bytes`].
    pub fn gpu_bytes(ctx: &GpuContext, width: u32, height: u32, depth: FrameDepth) -> u64 {
        let pixels = stacker::pixels(width, height);
        let held = pixels * Self::BYTES_PER_PIXEL + ring_bytes(width, height);
        stacker::gpu_bytes(ctx, width, height, depth, held)
            .max(pixels * Self::FINALIZE_BYTES_PER_PIXEL)
    }

    /// What a stack holds a pixel besides its source and the warped base,
    /// Metal's 1/16 texture padding included: each level's accumulator,
    /// the Gaussian scratch above level 0, the focus bests and priors, and
    /// the winner record at the recording level.
    pub const BYTES_PER_PIXEL: u64 = 36;

    /// What a [`Self::collapse`] makes, per pixel, with Metal's padding.
    const COLLAPSE_BYTES_PER_PIXEL: u64 = 17;

    /// What taking a snapshot adds to a stack's peak: the fused rgba16unorm
    /// collapse when `packs`, else the rgba32float collapse, plus readback staging.
    pub fn snapshot_bytes(width: u32, height: u32, packs: bool) -> u64 {
        let pixels = stacker::pixels(width, height);
        let output = if packs {
            pixels * 8 + pixels * 8 / 16
        } else {
            pixels * Self::COLLAPSE_BYTES_PER_PIXEL
        };
        output + gpu_utils::READBACK_BYTES
    }

    /// `finalize`'s peak: level 0's sums, level 1 of the collapse, the
    /// result and the winner record (38.3).
    const FINALIZE_BYTES_PER_PIXEL: u64 = 39;

    /// Accumulate one frame with an optional alignment. The first call sizes
    /// the pyramid (unless [`Self::allocate`] did); later frames must match.
    pub fn accumulate<'a>(
        &mut self,
        frame: impl Into<FrameInput<'a>>,
        alignment: Option<&FrameAlignment>,
    ) -> Result<()> {
        let frame = frame.into();
        self.allocate(frame.width(), frame.height(), frame.depth())?;
        let State::Accumulating(r) = &self.state else {
            return Err(CoreError::InvalidState("expected Accumulating state".into()));
        };
        let (index, prep) = self.intake.first_pass(&self.ctx, frame, &r.source)?;

        // The warp always runs: it is also the ingest that sRGB-encodes.
        let plane = FramePlane::new(index, self.info.total_frames).plane;
        let warp = WarpParams::for_frame(alignment, self.info.is_linear).at_plane(plane);
        self.ctx.write_uniform_buffer(&r.warp_params_buffer, &warp);

        let mut encoder = self.ctx.encoder("pyramid_accumulate");

        // Unpack the upload into source, warp into the pyramid base.
        prep.dispatch_to_rgba(&self.ctx, &mut encoder, r.source.texture());
        if deptheos_gpu::profile::is_active() {
            self.encode_accumulate(&mut AccumDispatch::Profile(&mut encoder), r);
        } else {
            // Batch every Pyramid dispatch of this frame into a single compute
            // pass unless GPU profiling needs per-pass timestamp boundaries.
            let mut cpass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("pyramid_accumulate"),
                timestamp_writes: None,
            });
            self.encode_accumulate(&mut AccumDispatch::Batched(&mut cpass), r);
        }

        self.ctx.submit(encoder);
        self.intake.frames.push_stacked(index);
        Ok(())
    }

    /// Record all Pyramid passes for one frame through `dispatch`, keeping
    /// profiled and batched paths in exact lockstep.
    fn encode_accumulate<'a>(
        &'a self,
        dispatch: &mut AccumDispatch<'_, 'a>,
        r: &'a AccumResources,
    ) {
        let p = &self.pipelines;
        let width = |level: usize| r.sizes[level].0;
        let down = |d: &mut AccumDispatch<'_, 'a>, bp: &'a BandPass, level: usize| {
            // 8×8 workgroups (`downsample` in the shader).
            d.band(
                bp,
                &p.downsample,
                (&r.downsample_bgs[level], None),
                "downsample",
                (width(level + 1), 8),
            );
        };
        let focus = |d: &mut AccumDispatch<'_, 'a>, bp: &'a BandPass, level: usize| {
            let (pipeline, extra) = if level == r.record_level {
                (&p.focus_wta_record, Some(&r.focus_record_bg))
            } else {
                (&p.focus_wta, None)
            };
            d.band(bp, pipeline, (&r.focus_wta_bgs[level], extra), "focus_wta", (width(level), 16));
        };

        // Level 1's focus writes the prior level 0's reads.
        for step in &r.steps {
            if let Some(bp) = &step.warp {
                dispatch.band(bp, &p.warp_rgba, (&r.warp_bg, None), "warp_ingest", (width(0), 16));
            }
            for (level, bp) in step.down.iter().enumerate() {
                if let Some(bp) = bp {
                    down(dispatch, bp, level);
                }
            }
            if let Some(bp) = &step.record {
                focus(dispatch, bp, 1);
            }
            if let Some(bp) = &step.finest {
                focus(dispatch, bp, 0);
            }
        }

        for (level, bp) in (2..).zip(&r.coarse_down) {
            down(dispatch, bp, level);
        }
        // The prior is pyramided down before the coarser levels read it.
        // Prior level `l` is the size of the pyramid's level `l`.
        let prior_levels = &r.sizes[r.record_level + 1..];
        for (&size, bg) in prior_levels.iter().zip(&r.prior_downsample_bgs) {
            dispatch.plain(&p.prior_downsample, bg, "prior_downsample", size, 8);
        }
        for (level, bp) in (2..).zip(&r.coarse_focus) {
            focus(dispatch, bp, level);
        }

        let last = r.levels() - 1;
        // Coarsest level: mask-weighted running sum, averaged at finalize.
        dispatch.plain(
            &p.accumulate_sum,
            &r.accumulate_sum_bg,
            "accumulate_sum",
            r.sizes[last],
            WORKGROUP_SIZE,
        );
    }

    /// The frame's full dimensions once allocated.
    pub fn size(&self) -> Option<(u32, u32)> {
        match &self.state {
            State::Accumulating(r) => Some(r.size()),
            State::Finalized { full_size, .. } => Some(*full_size),
            State::Uninitialized | State::Failed => None,
        }
    }

    /// The stack so far, in a texture of its own (rgba32float, full size),
    /// leaving the stacker accumulating. A collapse after `k` frames
    /// equals a `k`-frame stack of them, up to float rounding.
    /// [`CoreError::NoFrames`] before any frame was stacked.
    pub fn collapse(&self) -> Result<Texture> {
        Ok(self.collapse_at(self.collapsible()?, 0))
    }

    /// The stack so far cropped to `rect` and quantized directly into an
    /// `Rgba16Unorm` texture, skipping the full-size `Rgba32Float` temporary.
    /// Requires `FormatSupport::rgba16unorm_storage`.
    pub fn collapse_u16(&self, rect: Rect) -> Result<Texture> {
        let accum = self.collapsible()?;
        let size = accum.size();
        self.check_crop_rect(size, rect, "collapse_u16")?;
        if self.pipelines.laplacian_add_u16.is_none() {
            return Err(CoreError::InvalidState(
                "collapse_u16 requires Rgba16Unorm storage support".into(),
            ));
        }
        let mut encoder = self.ctx.encoder("pyramid_collapse_u16");
        self.encode_collapse(&mut encoder, accum, 1);
        let out = self.encode_finishing_u16(
            &mut encoder,
            &accum.sums[0],
            &accum.scratch_gaussian[1],
            &accum.finish,
            size,
            rect,
        );
        self.ctx.submit(encoder);
        Ok(out)
    }

    fn check_crop_rect(&self, (full_w, full_h): (u32, u32), rect: Rect, op: &str) -> Result<()> {
        if rect.width == 0
            || rect.height == 0
            || rect.x.saturating_add(rect.width) > full_w
            || rect.y.saturating_add(rect.height) > full_h
        {
            return Err(CoreError::InvalidState(format!(
                "{op} rect {}x{} at ({}, {}) is outside {full_w}x{full_h}",
                rect.width, rect.height, rect.x, rect.y
            )));
        }
        Ok(())
    }

    /// The accumulators, once a frame was stacked.
    fn collapsible(&self) -> Result<&AccumResources> {
        if self.intake.frames.stacked_count() == 0 {
            return Err(CoreError::NoFrames);
        }
        match &self.state {
            State::Accumulating(accum) => Ok(accum),
            _ => Err(CoreError::InvalidState("a collapse requires Accumulating state".into())),
        }
    }

    /// The stack so far, small: the pyramid collapsed only down to its
    /// finest level no longer than `max_side` (the one above the coarsest
    /// at least), finished as the result is, in a texture of its own
    /// (rgba32float). It costs what that level's pixels do, so it can
    /// follow every frame; the stacker stays accumulating.
    pub fn collapse_small(&self, max_side: u32) -> Result<Texture> {
        let accum = self.collapsible()?;
        let last = accum.levels() - 1;
        let fits = |level: &usize| {
            let (width, height) = accum.sizes[*level];
            width.max(height) <= max_side
        };
        let level = (0..last).find(fits).unwrap_or(last - 1);
        Ok(self.collapse_at(accum, level))
    }

    /// The stack so far at `level`, finished, in a texture of its own.
    fn collapse_at(&self, accum: &AccumResources, level: usize) -> Texture {
        let mut encoder = self.ctx.encoder("pyramid_collapse");
        self.encode_collapse(&mut encoder, accum, level + 1);
        let coarse = &accum.scratch_gaussian[level + 1];
        let (sums, finish) = (&accum.sums[level], &accum.finish);
        let out = self.encode_finishing(&mut encoder, sums, coarse, finish, accum.sizes[level]);
        self.ctx.submit(encoder);
        out
    }

    /// Collapse down to `to`, 1 or coarser, in the Gaussian scratch:
    /// G[i] = normalize(L[i]) + Upsample(G[i+1]).
    fn encode_collapse(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        accum: &AccumResources,
        to: usize,
    ) {
        let last = accum.levels() - 1;
        let p = &self.pipelines;
        // Coarsest level: mask-weighted average.
        let (width, height) = accum.sizes[last];
        let bg = &accum.normalize_coarsest_bg;
        dispatch_compute(encoder, &p.normalize, bg, "normalize_coarsest", width, height);
        for level in (to..last).rev() {
            let (width, height) = accum.sizes[level];
            let bg = &accum.laplacian_add_bgs[level - 1];
            dispatch_compute(encoder, &p.laplacian_add, bg, "laplacian_add", width, height);
        }
    }

    /// The collapse's last level, finished, in a new texture of its `size`:
    /// its `sums` and the level above, `coarse`.
    fn encode_finishing(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        sums: &wgpu::Buffer,
        coarse: &Texture,
        finish: &FinishBuffers,
        (width, height): (u32, u32),
    ) -> Texture {
        let out = self.ctx.create_texture(
            width,
            height,
            wgpu::TextureFormat::Rgba32Float,
            wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            "pyramid_collapsed",
        );
        let coarse = coarse.create_view(&Default::default());
        let view = out.create_view(&Default::default());
        let pipeline = &self.pipelines.laplacian_add;
        let bg = create_bind_group(
            &self.ctx.device,
            pipeline,
            0,
            "laplacian_add_finishing",
            &[
                sums.as_entire_binding(),
                tex(&coarse),
                tex(&view),
                finish.for_level(0).as_entire_binding(),
            ],
        );
        dispatch_compute(encoder, pipeline, &bg, "laplacian_add", width, height);
        out
    }

    /// The collapse's last level, cropped to `rect` and quantized directly to
    /// `Rgba16Unorm`, skipping the full-size `Rgba32Float` intermediate.
    fn encode_finishing_u16(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        sums: &wgpu::Buffer,
        coarse: &Texture,
        finish: &FinishBuffers,
        (full_w, _full_h): (u32, u32),
        rect: Rect,
    ) -> Texture {
        let (pipeline, thresholds) = self
            .pipelines
            .laplacian_add_u16
            .as_ref()
            .expect("caller checked laplacian_add_u16 support");
        let out = self.ctx.create_texture(
            rect.width,
            rect.height,
            wgpu::TextureFormat::Rgba16Unorm,
            wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            "pyramid_collapsed_u16",
        );
        let coarse = coarse.create_view(&Default::default());
        let view = out.create_view(&Default::default());
        let crop = self.ctx.create_uniform_buffer(
            &CropParams { origin_x: rect.x, origin_y: rect.y, full_width: full_w, _pad: 0 },
            "pyramid_crop_params",
        );
        let bg = create_bind_group(
            &self.ctx.device,
            pipeline,
            0,
            "laplacian_add_u16",
            &[
                sums.as_entire_binding(),
                tex(&coarse),
                tex(&view),
                finish.for_level(0).as_entire_binding(),
                crop.as_entire_binding(),
            ],
        );
        dispatch_compute_with(
            encoder,
            pipeline,
            &[&bg, thresholds],
            "laplacian_add_u16",
            rect.width,
            rect.height,
            WORKGROUP_SIZE,
        );
        out
    }

    /// Collapse, then Finalized, keeping only the result and the frame map.
    pub fn finalize(&mut self) -> Result<()> {
        self.finish(None, None)
    }

    /// Like [`Self::finalize`], fusing crop and `Rgba16Unorm` quantization into
    /// the final collapse level to skip the full-size `Rgba32Float` result.
    /// Requires `FormatSupport::rgba16unorm_storage`.
    pub fn finalize_u16(&mut self, rect: Rect) -> Result<()> {
        self.finish(None, Some(rect))
    }

    /// [`Self::finalize`] for a stack that ends at the frames taken so far,
    /// fewer than `total_frames` (one stacked as it is shot): the frame
    /// map's planes become those of a stack of that many.
    pub fn finalize_taken(&mut self) -> Result<()> {
        let taken = self.intake.frames.next();
        self.finish((taken < self.info.total_frames).then_some(taken), None)
    }

    /// [`Self::finalize_taken`] with fused crop and `Rgba16Unorm` quantization.
    pub fn finalize_taken_u16(&mut self, rect: Rect) -> Result<()> {
        let taken = self.intake.frames.next();
        self.finish((taken < self.info.total_frames).then_some(taken), Some(rect))
    }

    /// [`Self::finalize`], as a stack of `taken` frames if given, and quantized
    /// directly to `Rgba16Unorm` over `u16_crop` when given.
    fn finish(&mut self, taken: Option<u32>, u16_crop: Option<Rect>) -> Result<()> {
        let accum = self.collapsible()?;
        if let Some(rect) = u16_crop {
            self.check_crop_rect(accum.size(), rect, "finalize_u16")?;
            if self.pipelines.laplacian_add_u16.is_none() {
                return Err(CoreError::InvalidState(
                    "finalize_u16 requires Rgba16Unorm storage support".into(),
                ));
            }
        }
        let mut encoder = self.ctx.encoder("pyramid_collapse");
        self.encode_collapse(&mut encoder, accum, 1);
        let submitted = self.ctx.submit(encoder);
        // A failure is reported before the state moves on, leaving the
        // accumulators in place.
        self.ctx.check()?;
        let State::Accumulating(accum) = std::mem::replace(&mut self.state, State::Failed) else {
            unreachable!("collapsible checked the state");
        };
        let recorded_total = self.info.total_frames;
        let planes = taken.unwrap_or(recorded_total);
        let made = self.finish_collapsed(accum.into_collapsed(), submitted, u16_crop);
        let (result, winners, record_level, full_size) = match made {
            Ok(made) => made,
            Err(e) => {
                debug!("pyramid stacker: failed");
                return Err(e);
            }
        };
        if let Some(taken) = taken {
            self.info.total_frames = taken;
            self.intake.frames.end_here();
        }
        self.intake.finish();

        self.state = State::Finalized {
            result,
            winners,
            record_level,
            full_size,
            recorded_total,
            planes,
            expanded_map: std::sync::OnceLock::new(),
        };
        debug!("pyramid stacker: finalized");
        Ok(())
    }

    /// The result and the compact winner record. wgpu frees what was dropped
    /// once the GPU is done with it, so the result is made after a wait once
    /// only `from` is left of the stack, and `(coarse, sums)` are released
    /// before returning.
    fn finish_collapsed(
        &self,
        from: Collapsed,
        submitted: wgpu::SubmissionIndex,
        u16_crop: Option<Rect>,
    ) -> Result<(Texture, Texture, u32, (u32, u32))> {
        let Collapsed { size, record_level, winners, coarse, sums, finish } = from;
        self.ctx.wait_for(submitted)?;
        let mut encoder = self.ctx.encoder("pyramid_result");
        let result = match u16_crop {
            Some(rect) => {
                self.encode_finishing_u16(&mut encoder, &sums, &coarse, &finish, size, rect)
            }
            None => self.encode_finishing(&mut encoder, &sums, &coarse, &finish, size),
        };
        let submitted = self.ctx.submit(encoder);
        self.ctx.check()?;
        drop((coarse, sums));
        self.ctx.wait_for(submitted)?;
        Ok((result, winners, record_level as u32, size))
    }

    /// The frame map: the winner `record`, at recording level `shift` of a
    /// `width`×`height` frame and written for `recorded_total`, at full size,
    /// with each frame's plane the one it has in a stack of `planes`:
    /// exactly [`FramePlane`]'s, looked up by index.
    fn frame_map_from(
        &self,
        record: &Texture,
        shift: u32,
        width: u32,
        height: u32,
        recorded_total: u32,
        planes: u32,
    ) -> Texture {
        let planes: Vec<f32> = (0..planes).map(|i| FramePlane::new(i, planes).plane).collect();
        let planes = self.ctx.create_buffer_with_data(
            "frame_map_planes",
            bytemuck::cast_slice(&planes),
            wgpu::BufferUsages::STORAGE,
        );
        let last = (recorded_total.max(2) - 1) as f32;
        let params =
            self.ctx.create_uniform_buffer(&FrameMapParams { shift, last }, "frame_map_params");
        let map = self.ctx.create_texture(
            width,
            height,
            record.format(),
            record.usage(),
            "pyramid_frame_map",
        );
        let src = record.create_view(&Default::default());
        let dst = map.create_view(&Default::default());
        let bg = create_bind_group(
            &self.ctx.device,
            &self.pipelines.frame_map,
            0,
            "frame_map_bg",
            &[tex(&src), tex(&dst), planes.as_entire_binding(), params.as_entire_binding()],
        );
        let mut encoder = self.ctx.encoder("pyramid_frame_map");
        dispatch_compute(&mut encoder, &self.pipelines.frame_map, &bg, "frame_map", width, height);
        self.ctx.submit(encoder);
        map
    }

    pub fn result_texture(&self) -> Option<&Texture> {
        match &self.state {
            State::Finalized { result, .. } => Some(result),
            _ => None,
        }
    }

    /// The picture while the stack runs: the winner record so far (8-bit, in
    /// `format`, its longest side capped at `max_side`). Valid from the first
    /// accumulated frame.
    pub fn render_live(&self, max_side: u32, format: wgpu::TextureFormat) -> Result<Texture> {
        let map = &self.pipelines.live_map;
        let (live, _, _) = match &self.state {
            State::Accumulating(r) if self.intake.frames.stacked_count() > 0 => {
                let (width, height) = r.size();
                let blocks = (width, height, r.record_level as u32);
                map.render_blocks(&self.ctx, &r.winners, blocks, Some(max_side), format)?
            }
            State::Finalized {
                winners, record_level, full_size, recorded_total, planes, ..
            } => {
                if planes == recorded_total {
                    let blocks = (full_size.0, full_size.1, *record_level);
                    map.render_blocks(&self.ctx, winners, blocks, Some(max_side), format)?
                } else {
                    let full = self.frame_map().ok_or(CoreError::NoFrames)?;
                    map.render(&self.ctx, full, Some(max_side), format)?
                }
            }
            _ => return Err(CoreError::NoFrames),
        };
        Ok(live)
    }

    /// The compact winner record (r32float at the recording level); `None`
    /// before [`Self::finalize`]. Prefer this over [`Self::frame_map`] when
    /// reading back to CPU to avoid allocating and downloading a full-size
    /// `R32Float` intermediate texture.
    pub fn winner_record(&self) -> Option<WinnerRecord<'_>> {
        match &self.state {
            State::Finalized {
                winners, record_level, full_size, recorded_total, planes, ..
            } => Some(WinnerRecord {
                texture: winners,
                shift: *record_level,
                full_size: *full_size,
                recorded_total: *recorded_total,
                planes: *planes,
            }),
            _ => None,
        }
    }

    /// The frame map (r32float, full resolution, [`FramePlane`] values);
    /// `None` before [`Self::finalize`]. Lazily expanded on the GPU on first
    /// call.
    pub fn frame_map(&self) -> Option<&Texture> {
        match &self.state {
            State::Finalized {
                winners,
                record_level,
                full_size,
                recorded_total,
                planes,
                expanded_map,
                ..
            } => Some(expanded_map.get_or_init(|| {
                self.frame_map_from(
                    winners,
                    *record_level,
                    full_size.0,
                    full_size.1,
                    *recorded_total,
                    *planes,
                )
            })),
            _ => None,
        }
    }

    fn allocate_and_init(&self, width: u32, height: u32, depth: FrameDepth) -> AccumResources {
        let num_levels = num_levels(width, height);
        // Below the coarsest, which has no metric.
        let record_level = RECORD_LEVEL.min(num_levels - 2);

        info!("allocating pyramid: {width}x{height}, {num_levels} levels");

        let rgba_usage = wgpu::TextureUsages::TEXTURE_BINDING
            | wgpu::TextureUsages::STORAGE_BINDING
            | wgpu::TextureUsages::COPY_SRC
            | wgpu::TextureUsages::COPY_DST;
        // The winner record is cleared by a render pass.
        let clear_usage = rgba_usage | wgpu::TextureUsages::RENDER_ATTACHMENT;

        let source = Source::new(&self.ctx, width, height, depth, "pyramid_source");
        let sizes: Vec<_> = level_sizes(width, height, num_levels).collect();
        // With two levels the recording level is level 0, too narrow a
        // frame to need a ring.
        let base = Rows::base(height, num_levels < 3);

        let mut scratch_gaussian = Vec::with_capacity(num_levels);
        let mut best_rgb_pyramid = Vec::with_capacity(num_levels);
        let mut best_focus_pyramid = Vec::with_capacity(num_levels);

        for (level, &(w, h)) in sizes.iter().enumerate() {
            scratch_gaussian.push(self.ctx.create_texture(
                w,
                if level == 0 { base.held() } else { h },
                wgpu::TextureFormat::Rgba32Float,
                rgba_usage,
                &format!("scratch_gaussian_{level}"),
            ));
            best_rgb_pyramid.push(create_accum(&self.ctx, w, h, &format!("best_rgb_{level}")));
            // The coarsest level has no focus metric.
            if level + 1 < num_levels {
                best_focus_pyramid.push(ScalarMap::new(
                    &self.ctx,
                    w,
                    h,
                    &format!("best_focus_{level}"),
                ));
            }
        }
        let last = num_levels - 1;
        let (record_width, record_height) = sizes[record_level];
        let winners = self.ctx.create_texture(
            record_width,
            record_height,
            wgpu::TextureFormat::R32Float,
            clear_usage,
            "pyramid_winners",
        );
        let winners_best =
            ScalarMap::new(&self.ctx, record_width, record_height, "pyramid_winners_best");

        let prior = self.prior_chain(&sizes, record_level, last);

        let blur = focus_blur(self.config.smoothness);
        assert!(
            blur.half_width <= FOCUS_HALO,
            "focus blur half-width {} exceeds the tile halo",
            blur.half_width
        );
        let focus_blur_params_buffer = self.ctx.create_uniform_buffer(&blur, "focus_blur_params");

        let level_params_buffers = self.level_params(num_levels, record_level, width, height);

        let warp_params_buffer =
            self.ctx.create_uniform_buffer(&WarpParams::identity(false), "pyramid_warp_params");
        let warp_bg = warp_bind_group(
            &self.ctx,
            &self.pipelines,
            &source,
            &scratch_gaussian[0],
            &warp_params_buffer,
        );

        let mut downsample_bgs = Vec::with_capacity(last);
        for level in 0..last {
            let src = scratch_gaussian[level].create_view(&Default::default());
            let dst = scratch_gaussian[level + 1].create_view(&Default::default());
            downsample_bgs.push(create_bind_group(
                &self.ctx.device,
                &self.pipelines.downsample,
                0,
                &format!("downsample_bg_{level}"),
                &[tex(&src), tex(&dst)],
            ));
        }

        let winners_view = winners.create_view(&Default::default());
        let focus_record_bg = create_bind_group(
            &self.ctx.device,
            &self.pipelines.focus_wta_record,
            2,
            "focus_record_bg",
            &[
                tex(&winners_view),     // fw_winner
                winners_best.binding(), // fw_winner_best
                tex(&prior.views[0]),   // fw_prior_out
            ],
        );
        let mut focus_wta_bgs = Vec::with_capacity(last);
        for level in 0..last {
            let fine = scratch_gaussian[level].create_view(&Default::default());
            let coarse = scratch_gaussian[level + 1].create_view(&Default::default());
            if level == record_level {
                focus_wta_bgs.push(create_bind_group(
                    &self.ctx.device,
                    &self.pipelines.focus_wta_record,
                    0,
                    &format!("focus_wta_record_bg_{level}"),
                    &[
                        tex(&fine),                                      // fw_gauss_fine
                        tex(&coarse),                                    // fw_gauss_coarse
                        best_rgb_pyramid[level].as_entire_binding(),     // fw_best_rgb
                        best_focus_pyramid[level].binding(),             // fw_best_focus
                        level_params_buffers[level].as_entire_binding(), // fw_level
                        warp_params_buffer.as_entire_binding(),          // fw_warp
                        focus_blur_params_buffer.as_entire_binding(),    // fw_blur
                    ],
                ));
            } else {
                let prior_in = &prior.views[level.saturating_sub(record_level)];
                focus_wta_bgs.push(create_bind_group(
                    &self.ctx.device,
                    &self.pipelines.focus_wta,
                    0,
                    &format!("focus_wta_bg_{level}"),
                    &[
                        tex(&fine),                                      // fw_gauss_fine
                        tex(&coarse),                                    // fw_gauss_coarse
                        best_rgb_pyramid[level].as_entire_binding(),     // fw_best_rgb
                        best_focus_pyramid[level].binding(),             // fw_best_focus
                        level_params_buffers[level].as_entire_binding(), // fw_level
                        warp_params_buffer.as_entire_binding(),          // fw_warp
                        focus_blur_params_buffer.as_entire_binding(),    // fw_blur
                        tex(prior_in),                                   // fw_prior_in
                    ],
                ));
            }
        }

        let coarse_gauss = scratch_gaussian[last].create_view(&Default::default());
        let accumulate_sum_bg = create_bind_group(
            &self.ctx.device,
            &self.pipelines.accumulate_sum,
            0,
            "accumulate_sum_bg",
            &[
                tex(&coarse_gauss),
                best_rgb_pyramid[last].as_entire_binding(),
                level_params_buffers[last].as_entire_binding(),
                warp_params_buffer.as_entire_binding(),
            ],
        );

        let finish = FinishBuffers::new(&self.ctx, self.info.is_linear);
        let normalize_coarsest_bg = create_bind_group(
            &self.ctx.device,
            &self.pipelines.normalize,
            0,
            "normalize_coarsest",
            &[
                best_rgb_pyramid[last].as_entire_binding(),
                tex(&coarse_gauss),
                finish.for_level(last).as_entire_binding(),
            ],
        );
        let mut laplacian_add_bgs = Vec::with_capacity(last);
        for level in 1..last {
            let coarse = scratch_gaussian[level + 1].create_view(&Default::default());
            let fine = scratch_gaussian[level].create_view(&Default::default());
            laplacian_add_bgs.push(create_bind_group(
                &self.ctx.device,
                &self.pipelines.laplacian_add,
                0,
                &format!("laplacian_add_{level}"),
                &[
                    best_rgb_pyramid[level].as_entire_binding(),
                    tex(&coarse),
                    tex(&fine),
                    finish.for_level(level).as_entire_binding(),
                ],
            ));
        }

        self.clear_accumulators(&best_rgb_pyramid, &best_focus_pyramid, &winners, &winners_best);

        let steps = self.step_passes(base, &sizes, record_level);
        let whole = |pipeline, image: (u32, u32), out: (u32, u32)| {
            BandPass::new(&self.ctx, pipeline, Rows::whole(image.1), 0..out.1)
                .expect("a level has rows")
        };
        let p = &self.pipelines;
        let coarse_down = (2..last).map(|l| whole(&p.downsample, sizes[l], sizes[l + 1])).collect();
        let coarse_focus = (2..last).map(|l| whole(&p.focus_wta, sizes[l], sizes[l])).collect();

        AccumResources {
            source,
            sizes,
            scratch_gaussian,
            steps,
            coarse_down,
            coarse_focus,
            winners,
            record_level,
            prior_downsample_bgs: prior.downsample_bgs,
            warp_bg,
            warp_params_buffer,
            downsample_bgs,
            focus_wta_bgs,
            focus_record_bg,
            accumulate_sum_bg,
            normalize_coarsest_bg,
            laplacian_add_bgs,
            sums: best_rgb_pyramid,
            finish,
        }
    }

    /// [`schedule`]'s dispatches for levels of `sizes`.
    fn step_passes(
        &self,
        base: Rows,
        sizes: &[(u32, u32)],
        record_level: usize,
    ) -> Vec<StepPasses> {
        let heights: Vec<u32> = sizes.iter().map(|size| size.1).collect();
        let level1 = Rows::whole(heights[1]);
        let p = &self.pipelines;
        let pass = |pipeline, image, rows| BandPass::new(&self.ctx, pipeline, image, rows);
        let finest_pipeline = if record_level == 0 { &p.focus_wta_record } else { &p.focus_wta };
        schedule(base, &heights)
            .into_iter()
            .map(|Step { warp, down: [first, second], record, finest }| StepPasses {
                warp: pass(&p.warp_rgba, base, warp),
                down: [pass(&p.downsample, base, first), pass(&p.downsample, level1, second)],
                record: pass(&p.focus_wta_record, level1, record),
                finest: pass(finest_pipeline, base, finest),
            })
            .collect()
    }

    /// The focus prior per level from the recording level to the one above
    /// the coarsest, and its downsample chain.
    fn prior_chain(&self, sizes: &[(u32, u32)], record_level: usize, last: usize) -> PriorChain {
        let prior_usage =
            wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::STORAGE_BINDING;
        let prior_pyramid: Vec<Texture> = (record_level..last)
            .map(|level| {
                let (width, height) = sizes[level];
                self.ctx.create_texture(
                    width,
                    height,
                    wgpu::TextureFormat::R32Float,
                    prior_usage,
                    &format!("prior_{level}"),
                )
            })
            .collect();
        let prior_views: Vec<wgpu::TextureView> =
            prior_pyramid.iter().map(|t| t.create_view(&Default::default())).collect();
        let prior_downsample_bgs: Vec<wgpu::BindGroup> = prior_views
            .windows(2)
            .map(|pair| {
                create_bind_group(
                    &self.ctx.device,
                    &self.pipelines.prior_downsample,
                    0,
                    "prior_downsample_bg",
                    &[tex(&pair[0]), tex(&pair[1])],
                )
            })
            .collect();
        PriorChain { views: prior_views, downsample_bgs: prior_downsample_bgs }
    }

    /// One [`LevelParams`] buffer per level, the coarsest included (mask
    /// fields only).
    fn level_params(
        &self,
        num_levels: usize,
        record_level: usize,
        width: u32,
        height: u32,
    ) -> Vec<wgpu::Buffer> {
        let exponents = exponent_schedule(self.config.smoothness, num_levels);
        let mut level_params_buffers = Vec::with_capacity(num_levels);
        for (level, exponent) in exponents.into_iter().enumerate() {
            level_params_buffers.push(self.ctx.create_uniform_buffer(
                &LevelParams {
                    exponent,
                    level_scale: (1u32 << level) as f32,
                    src_w: width as f32,
                    src_h: height as f32,
                    prior_source: prior_source(level, record_level),
                    min_ratio: 1e-8_f32.powf(1.0 / exponent),
                },
                &format!("level_params_{level}"),
            ));
        }
        level_params_buffers
    }

    /// best_rgb starts at zero, best_focus at `FOCUS_SENTINEL`.
    fn clear_accumulators(
        &self,
        best_rgb_pyramid: &[wgpu::Buffer],
        best_focus_pyramid: &[ScalarMap],
        winners: &Texture,
        winners_best: &ScalarMap,
    ) {
        let mut encoder = self.ctx.encoder("init_accumulators");
        for buffer in best_rgb_pyramid {
            encoder.clear_buffer(buffer, 0, None);
        }
        let fill = &self.pipelines.fill;
        for map in best_focus_pyramid {
            fill.encode(&self.ctx, &mut encoder, map, FOCUS_SENTINEL);
        }
        // The record's best starts at the sentinel, so the first frame writes
        // every pixel; the texture's clear only defines it.
        encode_clear(&mut encoder, winners, wgpu::Color::TRANSPARENT);
        fill.encode(&self.ctx, &mut encoder, winners_best, FOCUS_SENTINEL);
        self.ctx.submit(encoder);
    }
}

/// [`PyramidStacker::prior_chain`]'s views and downsample chain, which hold
/// its textures.
/// Where [`PyramidStacker::encode_accumulate`] records each dispatch:
/// separate timed passes when profiling, or one batched pass otherwise.
enum AccumDispatch<'p, 'a> {
    Profile(&'p mut wgpu::CommandEncoder),
    Batched(&'p mut wgpu::ComputePass<'a>),
}

impl<'a> AccumDispatch<'_, 'a> {
    fn band(
        &mut self,
        bp: &'a BandPass,
        pipeline: &'a wgpu::ComputePipeline,
        (resources, extra): (&'a wgpu::BindGroup, Option<&'a wgpu::BindGroup>),
        label: &str,
        (width, group): (u32, u32),
    ) {
        match self {
            Self::Profile(encoder) => match extra {
                Some(extra) => {
                    bp.encode_with_extra(encoder, pipeline, (resources, extra), label, width, group)
                }
                None => bp.encode(encoder, pipeline, resources, label, width, group),
            },
            Self::Batched(pass) => {
                bp.record_in_pass(pass, pipeline, resources, extra, width, group);
            }
        }
    }

    fn plain(
        &mut self,
        pipeline: &'a wgpu::ComputePipeline,
        bg: &'a wgpu::BindGroup,
        label: &str,
        (width, height): (u32, u32),
        group: u32,
    ) {
        match self {
            Self::Profile(encoder) => {
                dispatch_compute_with(encoder, pipeline, &[bg], label, width, height, group);
            }
            Self::Batched(pass) => {
                pass.set_pipeline(pipeline);
                pass.set_bind_group(0, bg, &[]);
                pass.dispatch_workgroups(width.div_ceil(group), height.div_ceil(group), 1);
            }
        }
    }
}

struct PriorChain {
    views: Vec<wgpu::TextureView>,
    downsample_bgs: Vec<wgpu::BindGroup>,
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An earlier frame's failure, reported by `finalize`, leaves the
    /// stacker accumulating.
    #[test]
    fn an_earlier_frame_s_failure_leaves_it_accumulating() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let info = StackInfo { total_frames: 2, is_linear: false };
        let mut stacker = PyramidStacker::new(ctx, PyramidConfig::default(), info);
        let frame = image::DynamicImage::new_rgb8(64, 48);
        stacker.accumulate(&frame, None).unwrap();
        let State::Accumulating(r) = &stacker.state else { unreachable!() };
        stacker.ctx.device.poll(wgpu::PollType::wait_indefinitely()).unwrap();
        r.source.texture().destroy();
        // The frame's work fails on the GPU, unchecked until `finalize`.
        stacker.accumulate(&frame, None).unwrap();
        assert!(stacker.finalize().is_err());
        assert!(matches!(stacker.state, State::Accumulating(_)));
    }

    /// A pyramid stacker that has accumulated two blank frames, its work
    /// done; the frame.
    fn accumulated() -> Option<(PyramidStacker, image::DynamicImage)> {
        let ctx = GpuContext::new_or_skip()?;
        let info = StackInfo { total_frames: 2, is_linear: false };
        let mut stacker = PyramidStacker::new(ctx, PyramidConfig::default(), info);
        let frame = image::DynamicImage::new_rgb8(64, 48);
        stacker.accumulate(&frame, None).unwrap();
        stacker.accumulate(&frame, None).unwrap();
        stacker.ctx.device.poll(wgpu::PollType::wait_indefinitely()).unwrap();
        Some((stacker, frame))
    }

    /// `finalize` failing after the accumulators are freed leaves the
    /// stacker failed: it has no result and refuses a second `finalize`
    /// and more frames.
    fn assert_failed_late(stacker: &mut PyramidStacker, frame: &image::DynamicImage) {
        assert!(stacker.finalize().is_err());
        assert!(matches!(stacker.state, State::Failed));
        assert!(stacker.result_texture().is_none());
        assert!(stacker.frame_map().is_none());
        assert!(matches!(stacker.finalize(), Err(CoreError::InvalidState(_))));
        assert!(stacker.accumulate(frame, None).is_err());
    }

    /// Level 0's sums are read only by the last level of the collapse, so
    /// with them destroyed `finalize` fails making the result.
    #[test]
    fn the_result_failing_leaves_it_failed() {
        let Some((mut stacker, frame)) = accumulated() else { return };
        let State::Accumulating(r) = &stacker.state else { unreachable!() };
        r.sums[0].destroy();
        assert_failed_late(&mut stacker, &frame);
    }

    /// `winner_record` is absent in Failed state, matching `frame_map`.
    #[test]
    fn failed_state_has_no_winner_record() {
        let Some((mut stacker, frame)) = accumulated() else { return };
        let State::Accumulating(r) = &stacker.state else { unreachable!() };
        r.sums[0].destroy();
        assert_failed_late(&mut stacker, &frame);
        assert!(stacker.winner_record().is_none());
    }

    /// Each pass covers every row once, in order and from a workgroup's
    /// start, and reads only rows already made and, of the base, held.
    #[test]
    fn the_schedule_reads_only_rows_the_ring_holds() {
        use crate::bands::tests::{Ring, heights};
        for height in heights() {
            for levels in [2usize, 3, 8] {
                let heights: Vec<u32> = level_sizes(height, height, levels).map(|s| s.1).collect();
                let three = levels > 2;
                let base = Rows::base(height, !three);
                let mut ring = Ring::new(base);
                // Rows done: warp, levels 1 and 2, record, level 0's focus.
                let mut done = [0u32; 5];
                let mut next = |pass: usize, rows: &Range<u32>, group: u32| {
                    assert_eq!(rows.start, done[pass], "{height}: pass {pass} skips or repeats");
                    assert!(rows.is_empty() || rows.start.is_multiple_of(group));
                    done[pass] = rows.end;
                    done
                };
                // Rows up to `last` of a level `height` tall are made.
                let made = |last: u32, height: u32, done: u32| {
                    assert!(last.min(height - 1) < done, "row {last} of {done} made");
                };
                for step in schedule(base, &heights) {
                    next(0, &step.warp, 16);
                    ring.warp_to(step.warp.end);
                    let [first, second] = &step.down;
                    next(1, first, 8);
                    if !first.is_empty() {
                        let (a, b) = (i64::from(first.start), i64::from(first.end - 1));
                        ring.read(2 * a - 2, 2 * b + 2);
                    }
                    let now = next(2, second, 8);
                    if !second.is_empty() {
                        made(2 * (second.end - 1) + 2, heights[1], now[1]);
                    }
                    let now = next(3, &step.record, 16);
                    if !step.record.is_empty() {
                        let last = (step.record.end - 1 + FW_HALO).min(heights[1] - 1);
                        made(last, heights[1], now[1]);
                        made(last / 2 + 1, heights[2], now[2]);
                    }
                    let now = next(4, &step.finest, 16);
                    if !step.finest.is_empty() {
                        let (a, b) = (step.finest.start, step.finest.end - 1);
                        let halo = i64::from(FW_HALO);
                        ring.read(i64::from(a) - halo, i64::from(b) + halo);
                        made((b + FW_HALO).min(height - 1) / 2 + 1, heights[1], now[1]);
                        if three {
                            made(b / 2 + 1, heights[1], now[3]);
                        }
                    }
                }
                let two = if three { heights[2] } else { 0 };
                let record = if three { heights[1] } else { 0 };
                assert_eq!(done, [height, heights[1], two, record, height], "{height}, {levels}");
            }
        }
    }

    #[test]
    fn the_shader_s_prior_exponent_is_the_stacker_s() {
        let line = format!("const PRIOR_EXPONENT: f32 = {PRIOR_EXPONENT:?};");
        assert!(include_str!("pyramid.wgsl").contains(&line), "pyramid.wgsl should have {line}");
    }
}

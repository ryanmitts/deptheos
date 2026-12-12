//! Pass 2: each frame's Laplacian pyramid blended per level by depth
//! proximity, then collapsed into the result.

use deptheos_gpu::gpu_utils::{WORKGROUP_SIZE, create_bind_group, dispatch_compute_textures, tex};
use std::ops::Range;
use tracing::{debug, info};
use wgpu::Texture;

use super::curves::blend_pyramid_levels;
use super::params::{BlendParams, BoxDownSize, DepthDownParams};
use super::{AccumResources, DepthStacker, State};
use crate::accum::{FinishBuffers, create_accum, level_sizes};
use crate::bands::{BandPass, RING_ROWS, Rows, reach};
use crate::error::{CoreError, Result};
use crate::ledger::SecondPass;
use crate::passes::Passes;
use crate::transform::{FrameAlignment, WarpParams};
use crate::upload::{FrameInput, Source};

/// Rows warped a step: the blend's lag behind the warp, and the rows the
/// downsample reads above, fit the rest of the ring ([`schedule`]).
const STEP_ROWS: u32 = RING_ROWS - 32;

/// The rows of each pass in one step of a frame.
struct Step {
    /// Level 0, warped into the base.
    warp: Range<u32>,
    /// Level 1, downsampled.
    down: Range<u32>,
    /// Level 0, blended.
    blend: Range<u32>,
}

/// A frame's steps, level 1 being `half` rows tall.
fn schedule(base: Rows, half: u32) -> Vec<Step> {
    let (mut warped, mut halved, mut blended) = (0, 0, 0);
    let advance = |from: &mut u32, to: u32| {
        let start = std::mem::replace(from, to.max(*from));
        start..*from
    };
    base.steps(STEP_ROWS)
        .map(|end| {
            let done = end == base.height;
            let warp = advance(&mut warped, end);
            // Output row t reads rows 2t − 3 to 2t + 4; 8-row workgroups.
            let down = advance(&mut halved, reach(done, half, end.saturating_sub(3) / 2, 8));
            // Row y reads level 1 to y / 2 + 2; 16-row workgroups.
            let limit = end.min((2 * halved).saturating_sub(4));
            let blend = advance(&mut blended, reach(done, base.height, limit, 16));
            Step { warp, down, blend }
        })
        .collect()
}

/// [`Step`]'s dispatches.
struct StepPasses {
    warp: Option<BandPass>,
    /// Both `None` for a pyramid of one level.
    down: Option<BandPass>,
    blend: Option<BandPass>,
}

pub(super) struct BlendResources {
    /// Which frames have been blended.
    pass: SecondPass,
    pub(super) width: u32,
    pub(super) height: u32,
    /// The finished depth map on the map grid. Level 0 of the depth pyramid
    /// is it upsampled to full size, made as the blend reads it.
    pub(super) depth_map: Texture,
    source: Source, // reused uploader target from accumulation
    /// Each level's size, finest first.
    sizes: Vec<(u32, u32)>,
    /// Frame Gaussian pyramid, which the collapse reuses above level 0.
    /// Level 0, the warped base, is a ring of rows (`crate::bands`).
    gauss: Vec<Texture>,
    /// The warp and the passes that read it, in order.
    steps: Vec<StepPasses>,
    /// The downsamples from level 1 down, each over its whole level.
    coarse_down: Vec<BandPass>,
    /// Accumulator pyramid: weighted Laplacian sums (Gaussian residual on
    /// top), weight in alpha, row-major (`deptheos::accum`).
    acc: Vec<wgpu::Buffer>,
    warp_bg: wgpu::BindGroup,
    warp_params_buffer: wgpu::Buffer,  // rewritten each frame
    down_bgs: Vec<wgpu::BindGroup>,    // gauss[l] → gauss[l+1]
    blend_bgs: Vec<wgpu::BindGroup>,   // levels below the top, with `blend_level`
    blend_top_bg: wgpu::BindGroup,     // the top level, with `blend_top`
    blend_params_buffer: wgpu::Buffer, // rewritten each frame
}

/// What the result and the frame map are made from once the collapse is
/// down to level 1.
struct Collapsed {
    size: [u32; 2],
    depth_map: Texture,
    /// Level 1 of the collapse; `None` for a pyramid of one level.
    coarse: Option<Texture>,
    /// Level 0's accumulator.
    acc: wgpu::Buffer,
}

impl BlendResources {
    /// What is left to finish from; the rest is freed.
    fn into_collapsed(self) -> Collapsed {
        Collapsed {
            size: [self.width, self.height],
            depth_map: self.depth_map,
            coarse: self.gauss.into_iter().nth(1),
            acc: self.acc.into_iter().next().expect("blend pyramid has at least one level"),
        }
    }
}

impl DepthStacker {
    /// Set up the blend phase once `finished`, the map's finalization, is
    /// done, keeping only the finished `depth_map` (on the map grid) and the
    /// source.
    pub(super) fn begin_blend(
        &mut self,
        accum: AccumResources,
        depth_map: Texture,
        finished: wgpu::SubmissionIndex,
    ) -> Result<()> {
        // Pass 1's scratch drops before the pyramids allocate; wgpu frees it
        // only once the finalization using it is done, so wait for that.
        let (width, height, source, guide) = accum.into_blend_inputs();
        self.ctx.wait_for(finished)?;
        let levels = blend_pyramid_levels(width, height);
        info!("depth blend: {levels}-level pyramid");

        let sizes: Vec<_> = level_sizes(width, height, levels).collect();
        // A one-level pyramid is of a tiny frame.
        let base = Rows::base(height, levels < 2);
        // Before the blend's targets, so the guide and the pyramid's
        // weights are freed by the time those allocate.
        let depth_pyramid = self.build_depth_pyramid(&depth_map, guide, [width, height], &sizes)?;
        let (gauss, acc) = self.blend_targets(&sizes, base);

        let device = &self.ctx.device;
        let p = &self.pipelines;
        let view = |t: &Texture| t.create_view(&Default::default());
        let gauss_v: Vec<_> = gauss.iter().map(view).collect();
        let mut depth_v = vec![view(&depth_map)];
        depth_v.extend(depth_pyramid.iter().map(view));

        let warp_params_buffer =
            self.ctx.create_uniform_buffer(&WarpParams::identity(false), "blend_warp_params");
        let warp_bg = create_bind_group(
            device,
            &p.blend_warp,
            0,
            "blend_warp_bg",
            &[
                tex(&view(source.texture())),
                tex(&gauss_v[0]),
                warp_params_buffer.as_entire_binding(),
            ],
        );
        let down_bgs = (0..levels - 1)
            .map(|l| {
                create_bind_group(
                    device,
                    &p.gauss_down2,
                    0,
                    "blend_down_bg",
                    &[tex(&gauss_v[l]), tex(&gauss_v[l + 1])],
                )
            })
            .collect();
        let blend_params_buffer = self.ctx.create_uniform_buffer(
            &BlendParams { scaled_frame_idx: 0.0, dist_below: 0.0, dist_above: 0.0, _pad: 0.0 },
            "blend_params",
        );
        let top = levels - 1;
        let blend_bgs = (0..top)
            .map(|l| {
                create_bind_group(
                    device,
                    p.blend_level_at(l),
                    0,
                    "blend_level_bg",
                    &[
                        tex(&gauss_v[l]),
                        tex(&gauss_v[l + 1]),
                        tex(&depth_v[l]),
                        acc[l].as_entire_binding(),
                        blend_params_buffer.as_entire_binding(),
                    ],
                )
            })
            .collect();
        let blend_top_bg = create_bind_group(
            device,
            p.blend_top_at(top),
            0,
            "blend_top_bg",
            &[
                tex(&gauss_v[top]),
                tex(&depth_v[top]),
                acc[top].as_entire_binding(),
                blend_params_buffer.as_entire_binding(),
            ],
        );

        let steps = self.step_passes(base, &sizes);
        let coarse_down = (1..levels - 1)
            .map(|l| {
                let (image, rows) = (Rows::whole(sizes[l].1), 0..sizes[l + 1].1);
                BandPass::new(&self.ctx, &p.gauss_down2, image, rows).expect("a level has rows")
            })
            .collect();

        self.state = State::Blending(BlendResources {
            pass: SecondPass::new(&self.intake.frames),
            width,
            height,
            depth_map,
            source,
            sizes,
            gauss,
            steps,
            coarse_down,
            acc,
            warp_bg,
            warp_params_buffer,
            down_bgs,
            blend_bgs,
            blend_top_bg,
            blend_params_buffer,
        });
        Ok(())
    }

    /// [`schedule`]'s dispatches for levels of `sizes`.
    fn step_passes(&self, base: Rows, sizes: &[(u32, u32)]) -> Vec<StepPasses> {
        let p = &self.pipelines;
        let pass = |pipeline, rows| BandPass::new(&self.ctx, pipeline, base, rows);
        let Some(&(_, half)) = sizes.get(1) else {
            let warp = pass(&p.blend_warp, 0..base.height);
            return vec![StepPasses { warp, down: None, blend: None }];
        };
        schedule(base, half)
            .into_iter()
            .map(|Step { warp, down, blend }| StepPasses {
                warp: pass(&p.blend_warp, warp),
                down: pass(&p.gauss_down2, down),
                blend: pass(p.blend_level_at(0), blend),
            })
            .collect()
    }

    /// The blend's Gaussian pyramid of `sizes` and its accumulators,
    /// cleared.
    fn blend_targets(&self, sizes: &[(u32, u32)], base: Rows) -> (Vec<Texture>, Vec<wgpu::Buffer>) {
        let rgba_usage =
            wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::STORAGE_BINDING;
        let mut encoder = self.ctx.encoder("depth_begin_blend");
        let (gauss, acc): (Vec<_>, Vec<_>) = sizes
            .iter()
            .enumerate()
            .map(|(level, &(w, h))| {
                let gauss = self.ctx.create_texture(
                    w,
                    if level == 0 { base.held() } else { h },
                    wgpu::TextureFormat::Rgba32Float,
                    rgba_usage,
                    &format!("blend_gauss_{level}"),
                );
                let acc = create_accum(&self.ctx, w, h, &format!("blend_acc_{level}"));
                encoder.clear_buffer(&acc, 0, None);
                (gauss, acc)
            })
            .unzip();
        self.ctx.submit(encoder);
        (gauss, acc)
    }

    /// Levels 1.. of the depth pyramid of `sizes` (level 0 is never
    /// stored), down from `depth_map` upsampled to `width`×`height` and
    /// weighted by the confidence `guide` if `confidence_edges` is on. Returns once the guide and the
    /// weights are freed.
    fn build_depth_pyramid(
        &self,
        depth_map: &Texture,
        guide: Texture,
        [width, height]: [u32; 2],
        sizes: &[(u32, u32)],
    ) -> Result<Vec<Texture>> {
        let usage = wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::STORAGE_BINDING;
        let level = |name: &str, l: usize| {
            let (w, h) = sizes[l];
            self.ctx.create_texture(
                w,
                h,
                wgpu::TextureFormat::R32Float,
                usage,
                &format!("{name}_{l}"),
            )
        };
        let depths: Vec<_> = (1..sizes.len()).map(|l| level("blend_depth", l)).collect();
        let weights: Vec<_> = (1..sizes.len()).map(|l| level("depth_weight", l)).collect();
        let weighted = u32::from(self.config.confidence_edges);
        let params = DepthDownParams { width, height, weighted };
        let full = self.ctx.create_uniform_buffer(&params, "depth_down_params");
        let mut encoder = self.ctx.encoder("depth_pyramid");
        for (i, (dst, dst_weight)) in depths.iter().zip(&weights).enumerate() {
            let size = dst.size();
            let (pipeline, src, weight, uniforms) = match i {
                0 => (
                    &self.pipelines.conf_down2_map,
                    depth_map,
                    &guide,
                    vec![full.as_entire_binding()],
                ),
                _ => (&self.pipelines.conf_down2, &depths[i - 1], &weights[i - 1], vec![]),
            };
            dispatch_compute_textures(
                &mut encoder,
                &self.ctx.device,
                pipeline,
                "conf_down2",
                &[src, weight, dst, dst_weight],
                &uniforms,
                size.width,
                size.height,
            );
        }
        let built = self.ctx.submit(encoder);
        drop((guide, weights));
        self.ctx.wait_for(built)?;
        Ok(depths)
    }

    /// Blend one frame, `frame_index` being its place in pass 1. The blend
    /// is a sum weighted by index alone, so frames may come in any order,
    /// each once.
    pub fn blend_frame<'a>(
        &mut self,
        frame: impl Into<FrameInput<'a>>,
        frame_index: u32,
        alignment: Option<&FrameAlignment>,
    ) -> Result<()> {
        let frame = frame.into();
        let State::Blending(r) = &mut self.state else {
            return Err(CoreError::InvalidState("blend_frame() requires Blending state".into()));
        };
        let ramp = self.intake.frames.plane_ramp(frame_index);
        let prep = self.intake.second_pass(&self.ctx, frame, frame_index, &r.pass, &r.source)?;
        self.ctx.write_uniform_buffer(
            &r.blend_params_buffer,
            &BlendParams {
                scaled_frame_idx: ramp.plane,
                dist_below: ramp.below,
                dist_above: ramp.above,
                _pad: 0.0,
            },
        );
        // No sRGB step: the blend keeps linear input linear. Brightness
        // applies here.
        self.ctx
            .write_uniform_buffer(&r.warp_params_buffer, &WarpParams::for_frame(alignment, false));

        let mut encoder = self.ctx.encoder("depth_blend_frame");
        prep.dispatch_to_rgba(&self.ctx, &mut encoder, r.source.texture());
        let p = &self.pipelines;
        let width = |level: usize| r.sizes[level].0;
        Passes::record(&mut encoder, "depth_blend_frame", |passes| {
            let down = |passes: &mut Passes, band: &BandPass, level: usize| {
                // 8×8 workgroups (`gauss_down2` in the shader).
                let bg = (&r.down_bgs[level], None);
                band.dispatch(passes, &p.gauss_down2, bg, "gauss_down2", (width(level + 1), 8));
            };
            for step in &r.steps {
                if let Some(band) = &step.warp {
                    let bg = (&r.warp_bg, None);
                    band.dispatch(passes, &p.blend_warp, bg, "blend_warp", (width(0), 16));
                }
                if let Some(band) = &step.down {
                    down(passes, band, 0);
                }
                if let Some(band) = &step.blend {
                    let (pipeline, bg) = (p.blend_level_at(0), (&r.blend_bgs[0], None));
                    band.dispatch(passes, pipeline, bg, "blend_level", (width(0), 16));
                }
            }
            for (level, band) in (1..).zip(&r.coarse_down) {
                down(passes, band, level);
            }
            for (level, bg) in r.blend_bgs.iter().enumerate().skip(1) {
                let pipeline = p.blend_level_at(level);
                passes.dispatch(pipeline, &[bg], "blend_level", r.sizes[level], WORKGROUP_SIZE);
            }
            let top = r.sizes.len() - 1;
            let pipeline = p.blend_top_at(top);
            passes.dispatch(
                pipeline,
                &[&r.blend_top_bg],
                "blend_top",
                r.sizes[top],
                WORKGROUP_SIZE,
            );
        });
        self.ctx.submit(encoder);
        r.pass.mark(frame_index);
        Ok(())
    }

    /// Normalize the accumulators and collapse the pyramid into the result,
    /// then upsample the depth map to full size for the frame map.
    pub fn finalize(&mut self) -> Result<()> {
        let State::Blending(blend) = &self.state else {
            return Err(CoreError::InvalidState("finalize() requires Blending state".into()));
        };
        // A frame not blended would leave its share of the picture empty.
        blend.pass.check_complete(&self.intake.frames)?;
        // A frame's earlier failure leaves the stacker blending.
        self.ctx.check()?;
        let State::Blending(blend) = self.state.take() else {
            unreachable!("checked above");
        };
        // No frame comes after: the upload buffer goes with the blend.
        self.intake.finish();

        let mut encoder = self.ctx.encoder("depth_finalize_blend");

        // The blend keeps the source's encoding: no decode at the finish.
        let finish = FinishBuffers::new(&self.ctx, false);
        let top = blend.acc.len() - 1;

        // Down to level 1 in the frame pyramid; a single level has nothing
        // above its result.
        if top > 0 {
            self.encode_resolve_top(&mut encoder, &blend.acc[top], &blend.gauss[top], &finish, top);
            for l in (1..top).rev() {
                let (coarse, dst) = (&blend.gauss[l + 1], &blend.gauss[l]);
                self.encode_collapse(&mut encoder, coarse, &blend.acc[l], dst, &finish, l);
            }
        }
        let collapsed = self.ctx.submit(encoder);
        // The collapse wrote over the frame pyramid, so a failure is final.
        match self.finish_collapsed(blend, finish, collapsed) {
            Ok((result, depth_map)) => {
                self.state = State::Finalized { result, depth_map };
                debug!("depth stacker: finalized");
                Ok(())
            }
            Err(e) => {
                self.state = State::Failed;
                debug!("depth stacker: failed");
                Err(e)
            }
        }
    }

    /// The top accumulator `acc`, normalized, into `dst`, level `top`.
    fn encode_resolve_top(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        acc: &wgpu::Buffer,
        dst: &Texture,
        finish: &FinishBuffers,
        top: usize,
    ) {
        dispatch_compute_textures(
            encoder,
            &self.ctx.device,
            &self.pipelines.blend_resolve_top,
            "blend_resolve_top",
            &[dst],
            &[acc.as_entire_binding(), finish.for_level(top).as_entire_binding()],
            dst.width(),
            dst.height(),
        );
    }

    /// Level `level` of the collapse into `dst`, from `coarse` above it.
    fn encode_collapse(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        coarse: &Texture,
        acc: &wgpu::Buffer,
        dst: &Texture,
        finish: &FinishBuffers,
        level: usize,
    ) {
        dispatch_compute_textures(
            encoder,
            &self.ctx.device,
            &self.pipelines.collapse_level,
            "collapse_level",
            &[coarse, dst],
            &[acc.as_entire_binding(), finish.for_level(level).as_entire_binding()],
            dst.width(),
            dst.height(),
        );
    }

    /// The result and the full-size depth map. wgpu frees what was dropped
    /// once the GPU is done with it, so each is made after a wait: the
    /// result once level 0 is collapsed in its accumulator and the rest is
    /// freed, the depth map once only the result and its map grid are left.
    fn finish_collapsed(
        &self,
        blend: BlendResources,
        finish: FinishBuffers,
        collapsed: wgpu::SubmissionIndex,
    ) -> Result<(Texture, Texture)> {
        self.ctx.check()?;
        let Collapsed { size: [width, height], depth_map, coarse, acc } = blend.into_collapsed();
        self.ctx.wait_for(collapsed)?;
        let base_collapsed = coarse.is_some();
        if let Some(coarse) = coarse {
            let size = self.ctx.create_uniform_buffer(&BoxDownSize { width, height }, "base_size");
            let mut encoder = self.ctx.encoder("depth_collapse_base");
            dispatch_compute_textures(
                &mut encoder,
                &self.ctx.device,
                &self.pipelines.collapse_base,
                "collapse_base",
                &[&coarse],
                &[
                    acc.as_entire_binding(),
                    finish.for_level(0).as_entire_binding(),
                    size.as_entire_binding(),
                ],
                width,
                height,
            );
            let submitted = self.ctx.submit(encoder);
            self.ctx.check()?;
            drop(coarse);
            self.ctx.wait_for(submitted)?;
        }
        let result = self.ctx.create_texture(
            width,
            height,
            wgpu::TextureFormat::Rgba32Float,
            wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            "depth_result",
        );
        let mut encoder = self.ctx.encoder("depth_result");
        if base_collapsed {
            dispatch_compute_textures(
                &mut encoder,
                &self.ctx.device,
                &self.pipelines.store_base,
                "store_base",
                &[&result],
                &[acc.as_entire_binding()],
                width,
                height,
            );
        } else {
            self.encode_resolve_top(&mut encoder, &acc, &result, &finish, 0);
        }
        let submitted = self.ctx.submit(encoder);
        self.ctx.check()?;
        drop(acc);
        self.ctx.wait_for(submitted)?;

        let mut encoder = self.ctx.encoder("depth_frame_map");
        let full = self.encode_upsample(&mut encoder, &depth_map, width, height);
        self.ctx.submit(encoder);
        self.ctx.check()?;
        Ok((result, full))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::StackInfo;
    use crate::depth::DepthConfig;
    use deptheos_gpu::GpuContext;

    /// A depth stacker blending a stack of two blank frames, the first
    /// blended; the frame.
    fn blending() -> Option<(DepthStacker, image::DynamicImage)> {
        let ctx = GpuContext::new_or_skip()?;
        let info = StackInfo { total_frames: 2, is_linear: false };
        let mut stacker = DepthStacker::new(ctx, DepthConfig::default(), info);
        let frame = image::DynamicImage::new_rgb8(64, 48);
        stacker.accumulate(&frame, None).unwrap();
        stacker.accumulate(&frame, None).unwrap();
        stacker.end_pass_one().unwrap();
        stacker.blend_frame(&frame, 0, None).unwrap();
        stacker.ctx.device.poll(wgpu::PollType::wait_indefinitely()).unwrap();
        Some((stacker, frame))
    }

    /// Each pass covers every row once, in order and from a workgroup's
    /// start, and reads only rows already made and, of the base, held.
    #[test]
    fn the_schedule_reads_only_rows_the_ring_holds() {
        use crate::bands::tests::{Ring, heights};
        for height in heights() {
            let half = height.div_ceil(2);
            let base = Rows::base(height, false);
            let mut ring = Ring::new(base);
            let (mut warped, mut halved, mut blended) = (0, 0, 0);
            for Step { warp, down, blend } in schedule(base, half) {
                assert_eq!((warp.start, down.start, blend.start), (warped, halved, blended));
                assert!(warp.start.is_multiple_of(16));
                assert!(down.is_empty() || down.start.is_multiple_of(8));
                assert!(blend.is_empty() || blend.start.is_multiple_of(16));
                (warped, halved, blended) = (warp.end, down.end, blend.end);
                ring.warp_to(warped);
                if !down.is_empty() {
                    ring.read(2 * i64::from(down.start) - 3, 2 * i64::from(down.end - 1) + 4);
                }
                if !blend.is_empty() {
                    ring.read(i64::from(blend.start), i64::from(blend.end - 1));
                    assert!(((blend.end - 1) / 2 + 2).min(half - 1) < halved, "{height}");
                }
            }
            assert_eq!((warped, halved, blended), (height, half, height));
        }
    }

    /// An earlier frame's failure, reported by `finalize`, leaves the
    /// stacker blending: nothing is collapsed.
    #[test]
    fn an_earlier_frame_s_failure_leaves_it_blending() {
        let Some((mut stacker, frame)) = blending() else { return };
        let State::Blending(r) = &stacker.state else { unreachable!() };
        r.source.texture().destroy();
        // The frame's work fails on the GPU, unchecked until `finalize`.
        stacker.blend_frame(&frame, 1, None).unwrap();
        assert!(stacker.finalize().is_err());
        assert!(matches!(stacker.state, State::Blending(_)));
    }

    /// A failure in the collapse leaves the stacker failed: it refuses a
    /// second `finalize` and more frames, and has no result. Level 0's
    /// accumulator is read only after the collapse to level 1, by
    /// `collapse_base` and `store_base`.
    #[test]
    fn finalize_failing_late_refuses_further_use() {
        let Some((mut stacker, frame)) = blending() else { return };
        stacker.blend_frame(&frame, 1, None).unwrap();
        let State::Blending(r) = &stacker.state else { unreachable!() };
        stacker.ctx.device.poll(wgpu::PollType::wait_indefinitely()).unwrap();
        r.acc[0].destroy();
        assert!(stacker.finalize().is_err());
        assert!(matches!(stacker.state, State::Failed));
        assert!(matches!(stacker.finalize(), Err(CoreError::InvalidState(_))));
        assert!(matches!(stacker.blend_frame(&frame, 1, None), Err(CoreError::InvalidState(_))));
        assert!(stacker.result_texture().is_none());
        assert!(stacker.render_live(64, wgpu::TextureFormat::Rgba8Unorm).is_err());
    }

    /// The depth map on the map grid is read only by the frame map, so
    /// with it destroyed `finalize` fails at the last step, after the
    /// result is made, and the stacker is failed with no result.
    #[test]
    fn the_frame_map_failing_leaves_it_failed() {
        let Some((mut stacker, frame)) = blending() else { return };
        stacker.blend_frame(&frame, 1, None).unwrap();
        let State::Blending(r) = &stacker.state else { unreachable!() };
        stacker.ctx.device.poll(wgpu::PollType::wait_indefinitely()).unwrap();
        r.depth_map.destroy();
        assert!(stacker.finalize().is_err());
        assert!(matches!(stacker.state, State::Failed));
        assert!(stacker.result_texture().is_none());
        assert!(stacker.frame_map().is_none());
        assert!(matches!(stacker.finalize(), Err(CoreError::InvalidState(_))));
    }
}

//! Display pixels for a rect of the canvas, as the whole result displays:
//! unadjusted standard stacks on the CPU, linear or adjusted stacks on the
//! GPU and read back.
//!
//! Paint owns its uploader, as `CommonPipelines::uploader`'s lock is held
//! through a preview's full-frame upload. Buffers are prepared once per
//! [`Constants`] (with the open canvas's local tone planes, [`Planes`])
//! and textures pooled, so a dab costs one small upload, dispatch and
//! readback.

use std::sync::Arc;

use deptheos_core::io;
use deptheos_core::upload::ImageUploader;
use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::download_texture_with;
use deptheos_render::Draw;
use deptheos_render::dng_render::{
    Constants, DngRenderPipeline, KeptPlanes, PreparedRender, Region, Source,
};

use crate::engine::look::Look;
use crate::engine::present::{
    CpuImage, PixelRect, conversion, display_pixel, display_rgb16, source_rgb,
};
use crate::{Error, Result};

pub(crate) struct RectRenderer {
    uploader: ImageUploader,
    planes: Planes,
    prepared: Option<(Box<Constants>, PreparedRender)>,
    /// The upload target and the render output, grown to the largest rect
    /// lately; a rect uses their top-left corner.
    pool: Option<(wgpu::Texture, wgpu::Texture)>,
    /// Renders in a row that used a small corner of the pool.
    oversized: u32,
}

/// Pooled textures grow in steps of this many pixels a side.
const POOL_STEP: u32 = 256;
/// Slack past which a pool shrinks, so one huge rect doesn't keep
/// full-frame textures all session.
const POOL_SLACK: u64 = 1 << 22;
/// How many renders in a row must fit a quarter of the pool before it
/// shrinks.
const SHRINK_AFTER: u32 = 64;

/// The whole canvas's local tone planes, which every rect's draw reads.
///
/// Lifecycle: none (no local tone), current or stale; changed by
/// [`RectRenderer::painted`], [`RectRenderer::refreshed`] and
/// [`RectRenderer::keep_planes`].
///
/// ```text
/// Current ──painted──▶ Stale ──refreshed, keep_planes──▶ Current
/// ```
enum Planes {
    None,
    /// Made from the canvas as it is.
    Current(KeptPlanes),
    /// Made before the canvas last changed: rects draw with them until
    /// the worker makes new ones.
    Stale(KeptPlanes),
}

impl Planes {
    fn of(kept: KeptPlanes) -> Self {
        if kept.is_kept() { Self::Current(kept) } else { Self::None }
    }
}

impl RectRenderer {
    pub(crate) fn new(ctx: &GpuContext, kept: KeptPlanes) -> Self {
        Self {
            uploader: ImageUploader::new(ctx),
            planes: Planes::of(kept),
            prepared: None,
            pool: None,
            oversized: 0,
        }
    }

    /// The canvas changed: its planes are stale.
    pub(crate) fn painted(&mut self) {
        if let Planes::Current(kept) = std::mem::replace(&mut self.planes, Planes::None) {
            tracing::debug!(from = "current", to = "stale", "paint planes");
            self.planes = Planes::Stale(kept);
        }
    }

    /// Whether the planes were made before the canvas last changed.
    pub(crate) fn is_stale(&self) -> bool {
        matches!(self.planes, Planes::Stale(_))
    }

    /// Stale planes kept as current: new ones couldn't be made.
    pub(crate) fn keep_planes(&mut self) {
        if let Planes::Stale(kept) = std::mem::replace(&mut self.planes, Planes::None) {
            tracing::debug!(from = "stale", to = "current", "paint planes kept");
            self.planes = Planes::Current(kept);
        }
    }

    /// Planes made from the canvas as it is now.
    pub(crate) fn refreshed(&mut self, kept: KeptPlanes) {
        tracing::debug!(to = "current", "paint planes");
        self.planes = Planes::of(kept);
        self.prepared = None;
    }

    /// The display pixels of `rect` in a `frame`-sized picture, equal to
    /// that rect of the whole display in `look`: rendered on the GPU, or
    /// rounded and converted on the CPU. `read` supplies the stored RGB u16
    /// pixels of the source rectangle needed (`rect`, or grown by local
    /// tone's margin).
    pub(crate) fn render(
        &mut self,
        ctx: &Arc<GpuContext>,
        color: &DngRenderPipeline,
        frame: [u32; 2],
        rect: PixelRect,
        look: Look<'_>,
        read: impl FnOnce(PixelRect) -> Vec<u16>,
    ) -> Result<CpuImage> {
        let (width, height) = (rect.width, rect.height);
        let (w, h) = (width as usize, height as usize);
        if w == 0 || h == 0 {
            return Err(Error::InvalidState(format!("empty {width}x{height} paint rect")));
        }
        let constants = match look.resolve() {
            Draw::Rendered(constants) => constants,
            Draw::Stored { profile, output } => {
                let pixels = read(rect);
                if pixels.len() != w * h * 3 {
                    return Err(Error::InvalidState(format!(
                        "{} values for a {width}x{height} RGB rect",
                        pixels.len()
                    )));
                }
                let mut out = vec![0; w * h * 4];
                display_rgb16(&pixels, &mut out, conversion(profile, output).convert.as_ref());
                return Ok(CpuImage { width, height, pixels: out });
            }
        };

        if self.prepared.as_ref().is_none_or(|(c, _)| *c != constants) {
            let none = KeptPlanes::default();
            let kept = match &self.planes {
                Planes::Current(kept) | Planes::Stale(kept) => kept,
                Planes::None => &none,
            };
            let prepared =
                color.prepare_with_kept(ctx, &constants, frame, kept).ok_or_else(|| {
                    Error::InvalidState("local tone planes missing for paint rect".into())
                })?;
            self.prepared = Some((constants, prepared));
        }
        let (constants, prepared) = self.prepared.as_ref().expect("prepared above");
        let region = Region { x: rect.x, y: rect.y, width, height };
        let src_region = prepared.source_region(region);
        let src_rect = PixelRect {
            x: src_region.x,
            y: src_region.y,
            width: src_region.width,
            height: src_region.height,
        };
        let pixels = read(src_rect);
        let (sw, sh) = (src_region.width as usize, src_region.height as usize);
        if pixels.len() != sw * sh * 3 {
            return Err(Error::InvalidState(format!(
                "{} values for a {}x{} RGB rect",
                pixels.len(),
                src_region.width,
                src_region.height
            )));
        }

        // The pooled textures fit the source rect, which holds `rect`.
        let linearizer = constants.linearizer().cloned();
        let (pooled_in, output) = self.textures(ctx, src_region.width, src_region.height);
        let linearized = linearizer
            .as_ref()
            .map(|l| l.upload(ctx, &pixels, src_region.width, src_region.height));
        let input = match &linearized {
            Some(tex) => tex,
            None => {
                let prep = self
                    .uploader
                    .prepare_rgb16(ctx, &pixels, src_region.width, src_region.height)
                    .map_err(Error::Core)?;
                let mut encoder = ctx.encoder("paint_upload");
                prep.dispatch_to_rgba(ctx, &mut encoder, &pooled_in);
                ctx.submit(encoder);
                &pooled_in
            }
        };
        let prepared = &self.prepared.as_ref().expect("prepared above").1;
        color.draw(ctx, prepared, Source::part(input, src_region, frame), region, &output);

        let mut out = Vec::with_capacity(w * h * 4);
        let texel = output.format().block_copy_size(None).unwrap_or(8) as usize;
        download_texture_with(ctx, &output, [0, 0], [width, height], |row| {
            out.extend(
                row.chunks_exact(texel)
                    .flat_map(|t| display_pixel(source_rgb(t).map(io::u16_to_u8))),
            );
        })
        .map_err(|e| Error::Core(e.into()))?;
        Ok(CpuImage { width, height, pixels: out })
    }

    /// Pooled textures at least `width`×`height`, shrunk after a run of
    /// small renders.
    fn textures(
        &mut self,
        ctx: &GpuContext,
        width: u32,
        height: u32,
    ) -> (wgpu::Texture, wgpu::Texture) {
        let (pool_w, pool_h) = self.pool.as_ref().map_or((0, 0), |(t, _)| (t.width(), t.height()));
        let fits = pool_w >= width && pool_h >= height;
        let (want_w, want_h) =
            (width.next_multiple_of(POOL_STEP), height.next_multiple_of(POOL_STEP));
        let (pool_area, want_area) =
            (u64::from(pool_w) * u64::from(pool_h), u64::from(want_w) * u64::from(want_h));
        if fits && pool_area > 4 * want_area && pool_area - want_area > POOL_SLACK {
            self.oversized += 1;
        } else {
            self.oversized = 0;
        }
        let (w, h) = if !fits {
            (want_w.max(pool_w), want_h.max(pool_h))
        } else if self.oversized >= SHRINK_AFTER {
            (want_w, want_h)
        } else {
            return self.pool.clone().expect("fits, so the pool is there");
        };
        self.oversized = 0;
        self.pool = Some((
            ImageUploader::create_target(ctx, w, h, "paint_upload"),
            DngRenderPipeline::create_output(ctx, w, h),
        ));
        self.pool.clone().expect("pool filled above")
    }
}

//! The render function: a region of a source drawn through one look's
//! constants, tile by tile, optionally followed by a stage that reads each
//! pixel's neighbors. A region draws as that region of the whole picture.

use std::sync::Arc;

use deptheos_core::cancel::Cancel;
use deptheos_gpu::gpu_utils::{WORKGROUP_SIZE, create_bind_group, dispatch_compute_with, tex};
use deptheos_gpu::{GpuContext, PooledTexture};

use super::values::{GridPlanes, LocalPlanes, values_texture};
use super::{DngRenderPipeline, KeptTables, Planes, Prepared, PreparedRender, place};

/// The side of a tile, in pixels: one dispatch and one submit each, so no
/// single GPU command runs long on a large picture.
pub const TILE: u32 = 2048;

/// The rows of a draw's strip with local tone: fewer than a tile's, so
/// its local tone's values and the passes that make them take less memory
/// and canceling waits for fewer of them.
pub const FULL_STRIP: u32 = 512;

/// A rectangle of the frame, in its pixels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Region {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

impl Region {
    /// All of a `width`×`height` frame.
    pub fn whole(width: u32, height: u32) -> Self {
        Self { x: 0, y: 0, width, height }
    }

    fn end(self) -> [u32; 2] {
        [self.x + self.width, self.y + self.height]
    }

    /// Whether all of `inner` is in this region.
    pub fn contains(self, inner: Region) -> bool {
        let ([x1, y1], [ix1, iy1]) = (self.end(), inner.end());
        inner.x >= self.x && inner.y >= self.y && ix1 <= x1 && iy1 <= y1
    }

    /// What both regions hold, if anything.
    pub fn overlap(self, other: Region) -> Option<Region> {
        let ([x1, y1], [ox1, oy1]) = (self.end(), other.end());
        let (x, y) = (self.x.max(other.x), self.y.max(other.y));
        let (x_end, y_end) = (x1.min(ox1), y1.min(oy1));
        (x < x_end && y < y_end).then(|| Region { x, y, width: x_end - x, height: y_end - y })
    }

    /// This region without `inner`, which it holds: above, below, left and
    /// right of it, any of them empty.
    fn around(self, inner: Region) -> [Region; 4] {
        let ([x1, y1], [ix1, iy1]) = (self.end(), inner.end());
        [
            Region { height: inner.y - self.y, ..self },
            Region { y: iy1, height: y1 - iy1, ..self },
            Region { x: self.x, width: inner.x - self.x, ..inner },
            Region { x: ix1, width: x1 - ix1, ..inner },
        ]
    }

    /// The smallest region holding both.
    pub(super) fn union(self, other: Region) -> Region {
        let ([x1, y1], [ox1, oy1]) = (self.end(), other.end());
        let (x, y) = (self.x.min(other.x), self.y.min(other.y));
        Region { x, y, width: x1.max(ox1) - x, height: y1.max(oy1) - y }
    }

    /// Grown by `margin` on every side, kept within `bounds`.
    pub(super) fn grown(self, margin: u32, bounds: Region) -> Self {
        let [x1, y1] = self.end();
        let [bx1, by1] = bounds.end();
        let x = self.x.saturating_sub(margin).max(bounds.x);
        let y = self.y.saturating_sub(margin).max(bounds.y);
        let (x_end, y_end) = ((x1 + margin).min(bx1), (y1 + margin).min(by1));
        Self { x, y, width: x_end - x, height: y_end - y }
    }

    /// The strips of whole rows of tiles of `side` covering this region.
    pub(super) fn strips(self, side: u32) -> impl Iterator<Item = Region> {
        let y1 = self.end()[1];
        (self.y..y1).step_by(side as usize).map(move |y| Region {
            y,
            height: side.min(y1 - y),
            ..self
        })
    }

    /// The tiles of `side` covering this region, row by row.
    pub(super) fn tiles(self, side: u32) -> impl Iterator<Item = Region> {
        let [x1, y1] = self.end();
        (self.y..y1).step_by(side as usize).flat_map(move |y| {
            (self.x..x1).step_by(side as usize).map(move |x| Region {
                x,
                y,
                width: side.min(x1 - x),
                height: side.min(y1 - y),
            })
        })
    }
}

/// Pixels to draw from: a texture holding `covers` of a `frame`-sized
/// picture, its texel (0, 0) at the region's top-left. A full-size source
/// covers the whole frame; a rectangle of paint's canvas covers itself.
#[derive(Clone, Copy)]
pub struct Source<'a> {
    texture: &'a wgpu::Texture,
    covers: Region,
    pub(super) frame: [u32; 2],
}

impl<'a> Source<'a> {
    /// A texture of the whole frame.
    pub fn whole(texture: &'a wgpu::Texture) -> Self {
        let (width, height) = (texture.width(), texture.height());
        Self { texture, covers: Region::whole(width, height), frame: [width, height] }
    }

    /// The top-left of `texture`, holding `covers` of a `frame`-sized
    /// picture.
    pub fn part(texture: &'a wgpu::Texture, covers: Region, frame: [u32; 2]) -> Self {
        assert!(
            covers.width <= texture.width() && covers.height <= texture.height(),
            "a {}x{} part in a {}x{} texture",
            covers.width,
            covers.height,
            texture.width(),
            texture.height()
        );
        assert!(Region::whole(frame[0], frame[1]).contains(covers), "{covers:?} outside {frame:?}");
        Self { texture, covers, frame }
    }

    /// The source texel holding frame pixel (`x`, `y`).
    fn texel(&self, x: u32, y: u32) -> [u32; 2] {
        [x - self.covers.x, y - self.covers.y]
    }
}

/// The local tone's planes of one source kept between draws
/// ([`DngRenderPipeline::with_kept_planes`]), with what they were made
/// from.
#[derive(Default)]
pub struct KeptPlanes(Option<(super::PlanesKey, Arc<LocalPlanes>)>);

impl KeptPlanes {
    /// Whether it holds planes.
    pub fn is_kept(&self) -> bool {
        self.0.is_some()
    }

    /// Bytes of GPU memory the kept planes hold.
    pub fn bytes(&self) -> u64 {
        self.0.as_ref().map_or(0, |(_, planes)| planes.bytes())
    }

    /// What the kept planes were made from.
    pub fn key(&self) -> Option<&super::PlanesKey> {
        self.0.as_ref().map(|(key, _)| key)
    }
}

/// A second look at a full draw's picture, drawn a strip at a time while
/// the strip's local tone values are held: a Display P3 picture's sRGB
/// values, for its clipping (ADR-138).
pub struct Also<'a> {
    /// The second look's constants, of the same planes as the draw's.
    pub prepared: &'a PreparedRender,
    /// Takes each strip's region of the frame and a texture holding it
    /// from texel (0, 0).
    pub each: &'a mut dyn FnMut(Region, &wgpu::Texture) -> deptheos_core::Result<()>,
}

/// What draws whose caller can't cancel them give.
const NEVER: &str = "a draw never canceled";

/// A stage that reads each pixel's neighbors, run after the per-pixel
/// pass: the pass draws the region grown by `margin` (within what the
/// source covers), and the stage writes the region from it.
///
/// Its WGSL entry point `stage` binds, in group 0: the per-pixel result
/// around the region (`texture_2d<f32>`), the output (a write-only
/// storage texture of `ctx.source_format()`, `SOURCE_RGBA16UNORM` defined
/// when it is Rgba16Unorm), a `NeighborPlace` uniform (`neighbor_place`
/// below), and a whole-frame
/// input (`texture_2d<f32>`) read at frame coordinates. It may read up to
/// `margin` pixels from each it writes, clamped to the input's rectangle.
pub struct NeighborStage {
    pipeline: wgpu::ComputePipeline,
    margin: u32,
}

impl NeighborStage {
    pub fn new(ctx: &GpuContext, wgsl: &str, label: &str, margin: u32) -> Self {
        let module = ctx.create_shader_module_composed(wgsl, label, &[]);
        let pipeline =
            deptheos_gpu::gpu_utils::create_compute_pipeline(&ctx.device, &module, "stage");
        Self { pipeline, margin }
    }
}

mod neighbor_place {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    use glam::UVec4;

    /// Mirror of a neighbor stage's `NeighborPlace` uniform, all in frame
    /// pixels: its tile (x, y, width, height), the per-pixel result's
    /// rectangle, and the output texel the tile's first pixel goes to (xy)
    /// with the frame's size (zw).
    #[derive(Clone, Copy, Debug, encase::ShaderType)]
    pub(super) struct NeighborPlace {
        pub(super) tile: UVec4,
        pub(super) input: UVec4,
        pub(super) out_frame: UVec4,
    }
}
use neighbor_place::NeighborPlace;

impl DngRenderPipeline {
    /// Draw frame `region` of `source` through `prepared` into `output`'s
    /// top-left, in tiles of [`TILE`].
    pub fn draw(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        output: &wgpu::Texture,
    ) {
        self.draw_tiled(ctx, prepared, source, region, output, TILE);
    }

    /// [`Self::draw`], then `stage` over the region, reading
    /// `frame_input` at frame coordinates.
    #[allow(clippy::too_many_arguments)]
    pub fn draw_with(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        stage: &NeighborStage,
        frame_input: &wgpu::Texture,
        output: &wgpu::Texture,
    ) {
        self.draw_with_tiled(ctx, prepared, source, region, stage, frame_input, output, TILE);
    }

    /// The log brightness the local tone's planes are taken of, over frame
    /// `region` of `source`, texel (0, 0) its top-left.
    pub(super) fn log_brightness(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
    ) -> PooledTexture {
        assert!(source.covers.contains(region), "{region:?} outside {:?}", source.covers);
        let _drawing = ctx.drawing();
        let output = ctx.pooled_texture(
            region.width,
            region.height,
            wgpu::TextureFormat::R32Float,
            wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            "log_brightness",
        );
        let (in_view, out_view) = (
            source.texture.create_view(&Default::default()),
            output.create_view(&Default::default()),
        );
        for tile in region.tiles(TILE) {
            let [sx, sy] = source.texel(tile.x, tile.y);
            let placement = place::Placement {
                origins: glam::UVec4::new(sx, sy, tile.x - region.x, tile.y - region.y),
                size: glam::UVec4::new(tile.width, tile.height, 0, 0),
                frame: glam::UVec4::new(tile.x, tile.y, source.frame[0], source.frame[1]),
            };
            let placement = ctx.create_uniform_buffer(&placement, "log_brightness_place");
            let (shader, entries): (_, Vec<wgpu::BindingResource>) = match &prepared.buffers {
                Prepared::Linear { params, hsm, look, .. } => (
                    &self.linear,
                    vec![
                        tex(&in_view),
                        params.as_entire_binding(),
                        hsm.as_entire_binding(),
                        look.as_entire_binding(),
                        placement.as_entire_binding(),
                        tex(&out_view),
                    ],
                ),
                Prepared::Standard { params, decode, .. } => (
                    &self.standard,
                    vec![
                        tex(&in_view),
                        params.as_entire_binding(),
                        decode.as_entire_binding(),
                        placement.as_entire_binding(),
                        tex(&out_view),
                    ],
                ),
            };
            let bindings: &[u32] = match &prepared.buffers {
                Prepared::Linear { .. } => &[0, 2, 4, 5, 6, 9],
                Prepared::Standard { .. } => &[0, 2, 3, 4, 7],
            };
            let layout = shader.brightness.get_bind_group_layout(0);
            let entries: Vec<wgpu::BindGroupEntry> = bindings
                .iter()
                .zip(entries)
                .map(|(&binding, resource)| wgpu::BindGroupEntry { binding, resource })
                .collect();
            let group = ctx.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("log_brightness"),
                layout: &layout,
                entries: &entries,
            });
            let mut encoder = ctx.encoder("log_brightness");
            dispatch_compute_with(
                &mut encoder,
                &shader.brightness,
                &[&group],
                "log_brightness",
                tile.width,
                tile.height,
                WORKGROUP_SIZE,
            );
            ctx.submit(encoder);
        }
        output
    }

    /// `prepared` with the local tone's planes of `source`'s whole frame.
    /// Without local tone it is returned as it is.
    pub fn with_planes(
        &self,
        ctx: &GpuContext,
        mut prepared: PreparedRender,
        source: Source<'_>,
    ) -> PreparedRender {
        let Planes::Needed(needs) = prepared.planes else { return prepared };
        let planes = self.build_planes(ctx, &prepared, source, needs);
        prepared.planes = Planes::Built(Arc::new(planes));
        prepared
    }

    /// [`Self::with_planes`], taking them from `kept` when it holds the
    /// planes these constants read of this `source`, and keeping them
    /// there. The caller empties `kept` when the source's pixels change.
    /// Its tables' buffers are kept in `tables` ([`PreparedRender::keeping`]).
    pub fn with_kept_planes(
        &self,
        ctx: &GpuContext,
        constants: &super::Constants,
        source: Source<'_>,
        kept: &mut KeptPlanes,
        tables: &mut KeptTables,
    ) -> PreparedRender {
        let mut prepared = PreparedRender::keeping(ctx, constants, tables);
        let Some(key) = constants.planes_key(source.frame) else { return prepared };
        if let Some((held, planes)) = &kept.0
            && *held == key
        {
            prepared.planes = Planes::Built(planes.clone());
            return prepared;
        }
        let prepared = self.with_planes(ctx, prepared, source);
        if let Planes::Built(planes) = &prepared.planes {
            kept.0 = Some((key, planes.clone()));
        }
        prepared
    }

    /// `prepared`'s constants with the planes `kept` holds when they are
    /// of the same sliders (`PlanesKey::same_sliders`), though made under
    /// another white or profile: a drag's draw, which doesn't wait for new
    /// planes. `None` when it holds none such.
    pub fn with_planes_like(
        &self,
        ctx: &GpuContext,
        constants: &super::Constants,
        frame: [u32; 2],
        kept: &KeptPlanes,
        tables: &mut KeptTables,
    ) -> Option<PreparedRender> {
        let key = constants.planes_key(frame)?;
        let (held, planes) = kept.0.as_ref()?;
        held.same_sliders(&key).then(|| {
            let mut prepared = PreparedRender::keeping(ctx, constants, tables);
            prepared.planes = Planes::Built(planes.clone());
            prepared
        })
    }

    /// The local tone's values over frame `region`
    /// ([`Self::values`]); `None` without local tone.
    fn region_values(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
    ) -> Option<PooledTexture> {
        match &prepared.planes {
            Planes::None => None,
            Planes::Needed(_) => panic!("local tone draws with its planes (`with_planes`)"),
            Planes::Built(planes) => Some(self.values(ctx, prepared, planes, source, region)),
        }
    }

    /// The local tone's values over frame `region` as a texture a draw
    /// reads at output texels, its texel (0, 0) the region's top-left; a
    /// placeholder without local tone. [`Self::draw_reading`] takes it.
    pub fn region_planes(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
    ) -> PooledTexture {
        match &prepared.planes {
            Planes::None => values_texture(ctx, 1, 1),
            _ => self.region_planes_by(ctx, prepared, source, region, FULL_STRIP, None),
        }
    }

    /// [`Self::region_planes`] of constants with local tone, made as many
    /// pixels at a time as `rows` of the frame, so only a strip's passes
    /// are ever held beside the texture. Those `kept` has, the values of
    /// its region by the same planes, are copied from it.
    pub fn region_planes_by(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        rows: u32,
        kept: Option<(Region, &wgpu::Texture)>,
    ) -> PooledTexture {
        let Planes::Built(planes) = &prepared.planes else {
            panic!("local tone draws with its planes (`with_planes`)")
        };
        let _drawing = ctx.drawing();
        let texture = values_texture(ctx, region.width, region.height);
        let shared = kept.and_then(|(held, from)| Some((region.overlap(held)?, held, from)));
        if let Some((both, held, from)) = shared {
            let place = |texture, of: Region| wgpu::TexelCopyTextureInfo {
                texture,
                mip_level: 0,
                origin: wgpu::Origin3d { x: both.x - of.x, y: both.y - of.y, z: 0 },
                aspect: wgpu::TextureAspect::All,
            };
            let size =
                wgpu::Extent3d { width: both.width, height: both.height, depth_or_array_layers: 1 };
            let mut encoder = ctx.encoder("local_values_copy");
            encoder.copy_texture_to_texture(place(from, held), place(&texture, region), size);
            ctx.submit(encoder);
        }
        let missing = match shared {
            Some((both, ..)) => region.around(both).to_vec(),
            None => vec![region],
        };
        // A narrow part's strips are taller, for as many pixels each.
        let rows_of = |part: &Region| rows * (source.frame[0] / part.width).max(1);
        let missing = missing.into_iter().filter(|part| part.width > 0);
        for strip in missing.flat_map(|part| part.strips(rows_of(&part))) {
            let at = [strip.x - region.x, strip.y - region.y];
            self.values_into(ctx, prepared, planes, source, strip, (&texture, at));
        }
        texture
    }

    /// The local tone's values of `source`'s whole frame gathered into
    /// `grid`, a strip of [`FULL_STRIP`] rows at a time.
    pub fn gather_planes(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        grid: &GridPlanes,
    ) {
        let whole = Region::whole(source.frame[0], source.frame[1]);
        for strip in whole.strips(FULL_STRIP) {
            if let Some(values) = self.region_values(ctx, prepared, source, strip) {
                self.gather(ctx, grid, strip, &values);
            }
        }
    }

    /// [`Self::draw`] over the whole frame, until `cancel` is canceled,
    /// which leaves `output` and `grid` unfinished. Each strip is drawn
    /// through `also` too, when given. Its local tone's values are also gathered into `grid`,
    /// so a reduced draw reads the planes this draw did.
    #[allow(clippy::too_many_arguments)]
    pub fn draw_until(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        output: &wgpu::Texture,
        grid: Option<&GridPlanes>,
        also: Option<Also<'_>>,
        cancel: &Cancel,
    ) -> deptheos_core::Result<()> {
        let whole = Region::whole(source.frame[0], source.frame[1]);
        let cancel = Some(cancel);
        self.draw_strips(ctx, prepared, source, whole, output, [TILE; 2], grid, also, cancel)
    }

    /// Frame `region` of `source` through `prepared` into `output`'s
    /// top-left, reading the local tone's values from `planes`, whose
    /// texel (0, 0) holds the region's top-left ([`Self::region_planes`],
    /// or a grid's [`Self::grid_texture`]), rather than making
    /// them.
    pub fn draw_reading(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        planes: &wgpu::Texture,
        output: &wgpu::Texture,
    ) {
        self.draw_reading_in(ctx, prepared, source, region, region, (region, planes), output);
    }

    /// [`Self::draw_reading`] of `only` within `region`, which lies in
    /// `output` as if all of it were drawn, from the planes of `held`,
    /// which holds `only`.
    #[allow(clippy::too_many_arguments)]
    pub(super) fn draw_reading_in(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        only: Region,
        (held, planes): (Region, &wgpu::Texture),
        output: &wgpu::Texture,
    ) {
        assert!(source.covers.contains(region), "{region:?} outside {:?}", source.covers);
        assert!(region.contains(only) && held.contains(only), "{only:?}: {region:?}, {held:?}");
        assert!(region.width <= output.width() && region.height <= output.height());
        let _drawing = ctx.drawing();
        let views = self.views(source, output);
        let planes_view = planes.create_view(&Default::default());
        let at = [held.x, held.y];
        for strip in only.strips(TILE) {
            self.draw_strip_tiles(
                ctx,
                prepared,
                source,
                region,
                strip,
                TILE,
                &views,
                &planes_view,
                at,
            );
        }
    }

    fn views(&self, source: Source<'_>, output: &wgpu::Texture) -> [wgpu::TextureView; 2] {
        [source.texture.create_view(&Default::default()), output.create_view(&Default::default())]
    }

    pub(super) fn draw_tiled(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        output: &wgpu::Texture,
        side: u32,
    ) {
        self.draw_strips(ctx, prepared, source, region, output, [side; 2], None, None, None)
            .expect(NEVER);
    }

    /// In tiles `side` wide of strips of `rows`. With `cancel`, until it is
    /// canceled, a strip with local tone at a time on the GPU.
    #[allow(clippy::too_many_arguments)]
    fn draw_strips(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        output: &wgpu::Texture,
        [side, rows]: [u32; 2],
        grid: Option<&GridPlanes>,
        mut also: Option<Also<'_>>,
        cancel: Option<&Cancel>,
    ) -> deptheos_core::Result<()> {
        assert!(source.covers.contains(region), "{region:?} outside {:?}", source.covers);
        assert!(region.width <= output.width() && region.height <= output.height());
        let _drawing = ctx.drawing();
        let views = self.views(source, output);
        // The local tone's values are made a strip at a time, so a whole
        // picture never holds them at once.
        let rows = match (&prepared.planes, &also) {
            (Planes::None, None) => rows,
            _ => rows.min(FULL_STRIP),
        };
        // One strip's texture for the second look, used for each in turn.
        let second = also.as_ref().map(|_| {
            let texture = Self::pooled_output(ctx, region.width, rows.min(region.height));
            let views = self.views(source, &texture);
            (texture, views)
        });
        for strip in region.strips(rows) {
            if let Some(cancel) = cancel {
                cancel.check()?;
            }
            let values = self.region_values(ctx, prepared, source, strip);
            if let (Some(grid), Some(values)) = (grid, &values) {
                self.gather(ctx, grid, strip, values);
            }
            let local = values.is_some();
            let planes = values.unwrap_or_else(|| values_texture(ctx, 1, 1));
            let planes_view = planes.create_view(&Default::default());
            let at = [strip.x, strip.y];
            let last = self.draw_strip_tiles(
                ctx,
                prepared,
                source,
                region,
                strip,
                side,
                &views,
                &planes_view,
                at,
            );
            if let (Some(also), Some((texture, views))) = (also.as_mut(), &second) {
                self.draw_strip_tiles(
                    ctx,
                    also.prepared,
                    source,
                    strip,
                    strip,
                    side,
                    views,
                    &planes_view,
                    at,
                );
                (also.each)(strip, texture)?;
            }
            // One strip's passes on the GPU at a time, so canceling stops
            // the rest and another draw waits for no more than a strip.
            if let Some(last) = last.filter(|_| local && cancel.is_some()) {
                ctx.wait_for(last)?;
            }
        }
        Ok(())
    }

    /// The tiles of `side` of `strip`, frame pixel `planes_at` at the
    /// planes' texel (0, 0). Gives the last one's submission.
    #[allow(clippy::too_many_arguments)]
    fn draw_strip_tiles(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        strip: Region,
        side: u32,
        views: &[wgpu::TextureView; 2],
        planes_view: &wgpu::TextureView,
        planes_at: [u32; 2],
    ) -> Option<wgpu::SubmissionIndex> {
        let [in_view, out_view] = views;
        let mut last = None;
        for tile in strip.tiles(side) {
            let [sx, sy] = source.texel(tile.x, tile.y);
            let placement = place::Placement {
                origins: glam::UVec4::new(sx, sy, tile.x - region.x, tile.y - region.y),
                size: glam::UVec4::new(
                    tile.width,
                    tile.height,
                    tile.x - planes_at[0],
                    tile.y - planes_at[1],
                ),
                frame: glam::UVec4::new(tile.x, tile.y, source.frame[0], source.frame[1]),
            };
            let placement = ctx.create_uniform_buffer(&placement, "dng_render_place");
            let (shader, entries): (_, Vec<wgpu::BindingResource>) = match &prepared.buffers {
                Prepared::Linear { params, tone, hsm, look, curve } => (
                    &self.linear,
                    vec![
                        tex(in_view),                  // in_tex
                        tex(out_view),                 // out_tex
                        params.as_entire_binding(),    // params
                        tone.as_entire_binding(),      // tone_curve
                        hsm.as_entire_binding(),       // hsm_lut
                        look.as_entire_binding(),      // look_lut
                        placement.as_entire_binding(), // place
                        curve.as_entire_binding(),     // curve_luts
                        tex(planes_view),              // local_planes
                    ],
                ),
                Prepared::Standard { params, decode, curve } => (
                    &self.standard,
                    vec![
                        tex(in_view),                  // in_tex
                        tex(out_view),                 // out_tex
                        params.as_entire_binding(),    // params
                        decode.as_entire_binding(),    // decode
                        placement.as_entire_binding(), // place
                        curve.as_entire_binding(),     // curve_luts
                        tex(planes_view),              // local_planes
                    ],
                ),
            };
            let group0 =
                create_bind_group(&ctx.device, &shader.pipeline, 0, "dng_render", &entries);
            let groups: Vec<&wgpu::BindGroup> =
                std::iter::once(&group0).chain(shader.thresholds.as_ref()).collect();
            let mut encoder = ctx.encoder("dng_render");
            dispatch_compute_with(
                &mut encoder,
                &shader.pipeline,
                &groups,
                "dng_render",
                tile.width,
                tile.height,
                WORKGROUP_SIZE,
            );
            last = Some(ctx.submit(encoder));
        }
        last
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn draw_with_tiled(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        region: Region,
        stage: &NeighborStage,
        frame_input: &wgpu::Texture,
        output: &wgpu::Texture,
        side: u32,
    ) {
        let _drawing = ctx.drawing();
        let grown = region.grown(stage.margin, source.covers);
        let around = Self::pooled_output(ctx, grown.width, grown.height);
        self.draw_tiled(ctx, prepared, source, grown, &around, side);

        let views =
            [around.create_view(&Default::default()), output.create_view(&Default::default())];
        let frame_view = frame_input.create_view(&Default::default());
        for tile in region.tiles(side) {
            let placement = NeighborPlace {
                tile: glam::UVec4::new(tile.x, tile.y, tile.width, tile.height),
                input: glam::UVec4::new(grown.x, grown.y, grown.width, grown.height),
                out_frame: glam::UVec4::new(
                    tile.x - region.x,
                    tile.y - region.y,
                    source.frame[0],
                    source.frame[1],
                ),
            };
            let placement = ctx.create_uniform_buffer(&placement, "neighbor_place");
            let group = create_bind_group(
                &ctx.device,
                &stage.pipeline,
                0,
                "neighbor_stage",
                &[tex(&views[0]), tex(&views[1]), placement.as_entire_binding(), tex(&frame_view)],
            );
            let mut encoder = ctx.encoder("neighbor_stage");
            dispatch_compute_with(
                &mut encoder,
                &stage.pipeline,
                &[&group],
                "neighbor_stage",
                tile.width,
                tile.height,
                WORKGROUP_SIZE,
            );
            ctx.submit(encoder);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use deptheos_gpu::gpu_utils::download_texture_with;

    #[test]
    fn tiles_cover_a_region_once() {
        let region = Region { x: 5, y: 7, width: 130, height: 65 };
        let tiles: Vec<_> = region.tiles(64).collect();
        assert_eq!(tiles.len(), 3 * 2);
        assert_eq!(tiles[2], Region { x: 133, y: 7, width: 2, height: 64 });
        assert_eq!(tiles[5], Region { x: 133, y: 71, width: 2, height: 1 });
        let area: u32 = tiles.iter().map(|t| t.width * t.height).sum();
        assert_eq!(area, 130 * 65);
    }

    /// With every slider that reads neighbors, a draw in small tiles, whose
    /// planes are made strip by strip, equals one in a single tile.
    #[test]
    fn strips_of_planes_draw_as_one() {
        use deptheos_core::upload::ImageUploader;
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let (w, h) = (230u32, 170u32);
        let pixels: Vec<u16> = (0..w * h * 3)
            .map(|i| {
                let (x, y) = (i / 3 % w, i / 3 / w);
                let block = if (x / 40 + y / 30) % 2 == 0 { 4000 } else { 45_000 };
                (block + (i.wrapping_mul(2_654_435_761) >> 21) % 5000) as u16
            })
            .collect();
        let mut uploader = ImageUploader::new(&ctx);
        let prep = uploader.prepare_rgb16(&ctx, &pixels, w, h).unwrap();
        let input = ImageUploader::create_target(&ctx, w, h, "strips_source");
        let mut encoder = ctx.encoder("strips_upload");
        prep.dispatch_to_rgba(&ctx, &mut encoder, &input);
        ctx.submit(encoder);
        let adjustments = crate::Adjustments {
            highlights: -40.0,
            shadows: 50.0,
            clarity: 30.0,
            texture: 40.0,
            sharpening: crate::Sharpening { amount: 60.0, ..crate::Sharpening::NONE },
            ..crate::Adjustments::NEUTRAL
        };
        let color = crate::Color::Standard(None);
        let constants = crate::resolve_adjusted(color, &adjustments, crate::OutputSpace::Srgb);
        let pipeline = DngRenderPipeline::new(&ctx);
        let source = Source::whole(&input);
        let prepared = pipeline.with_planes(&ctx, PreparedRender::new(&ctx, &constants), source);
        let whole = Region::whole(w, h);
        let drawn = |side| {
            let output = DngRenderPipeline::create_output(&ctx, w, h);
            pipeline.draw_tiled(&ctx, &prepared, source, whole, &output, side);
            let mut bytes = Vec::new();
            download_texture_with(&ctx, &output, [0, 0], [w, h], |row| {
                bytes.extend_from_slice(row)
            })
            .unwrap();
            bytes
        };
        assert!(drawn(TILE) == drawn(48));
    }

    #[test]
    fn a_margin_stays_in_bounds() {
        let bounds = Region::whole(100, 80);
        let inside = Region { x: 10, y: 20, width: 30, height: 30 };
        assert_eq!(inside.grown(4, bounds), Region { x: 6, y: 16, width: 38, height: 38 });
        let corner = Region { x: 1, y: 70, width: 99, height: 10 };
        assert_eq!(corner.grown(4, bounds), Region { x: 0, y: 66, width: 100, height: 14 });
    }
}

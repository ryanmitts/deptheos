//! The straightened picture: a window of the canvas a picture is turned
//! on ([`Tilt`]), resampled once from the drawn values. It goes a tile at
//! a time, each drawn from the part of the picture under it, so no second
//! full-size texture is needed.

use deptheos_core::pack::{QUANTIZE_MODULE, threshold_bind_group};
use deptheos_core::pipelines::{COLOR_MODULE, WARP_MODULE};
use deptheos_gpu::gpu_utils::{
    WORKGROUP_SIZE, create_bind_group, create_compute_pipeline, dispatch_compute_with, tex,
};
use deptheos_gpu::{GpuContext, PooledTexture};
use glam::{UVec4, Vec4};

use super::{Constants, DngRenderPipeline, Planes, PreparedRender, Region, Source};
use crate::reframe::{Rect, Tilt};

/// The side of a tile of the straightened picture.
pub const STRAIGHTENED_TILE: u32 = 1024;

/// How far from its position the sampler reads, in pixels, and one more
/// for the position's rounding.
const REACH: f64 = 4.0;

mod params {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    use glam::{UVec4, Vec4};

    /// Mirror of the WGSL `StraightenParams` uniform.
    #[derive(Clone, Copy, Debug, encase::ShaderType)]
    pub(super) struct StraightenParams {
        pub(super) at: Vec4,
        pub(super) steps: Vec4,
        pub(super) edges: Vec4,
        pub(super) size: UVec4,
        pub(super) first: UVec4,
    }
}

/// How a draw's pixels lie on its input.
struct Place<'a> {
    tilt: &'a Tilt,
    /// The canvas point at its cell's top left, and the canvas pixels one
    /// of the draw's pixels takes each way.
    canvas: (f64, f64),
    step: (f64, f64),
    /// The whole picture's texel at the input's top left, and its texels
    /// per stored pixel each way.
    origin: [u32; 2],
    scale: (f64, f64),
}

impl Place<'_> {
    /// The cell of the canvas whose first pixel is `cell`, at full size,
    /// from an input whose first texel is stored pixel `origin`.
    fn full(tilt: &Tilt, cell: [u32; 2], origin: [u32; 2]) -> Place<'_> {
        Place {
            tilt,
            canvas: (f64::from(cell[0]), f64::from(cell[1])),
            step: (1.0, 1.0),
            origin,
            scale: (1.0, 1.0),
        }
    }

    /// Stored point `p` among the whole picture's texels, a texel's center
    /// at its index.
    fn texel(&self, p: (f64, f64)) -> (f64, f64) {
        (p.0 * self.scale.0 - 0.5, p.1 * self.scale.1 - 0.5)
    }

    /// The uniform of a `size` draw at `to` of its output, from pixel
    /// `first` of its cell. In f64 from the cell's corner, so the shader's
    /// f32 spans only the cell, and the same whatever the input's origin.
    fn params(&self, first: [u32; 2], size: [u32; 2], to: [u32; 2]) -> params::StraightenParams {
        let under = |x: f64, y: f64| {
            let (cx, cy) = self.canvas;
            self.texel(self.tilt.to_stored((cx + x * self.step.0, cy + y * self.step.1)))
        };
        let (at, across, down) = (under(0.5, 0.5), under(1.5, 0.5), under(0.5, 1.5));
        let picture = self.tilt.picture();
        let least = self.texel((0.0, 0.0));
        let greatest = self.texel((f64::from(picture.width), f64::from(picture.height)));
        let vec = |v: [f64; 4]| Vec4::from_array(v.map(|v| v as f32));
        let whole = (at.0.floor(), at.1.floor());
        let [x, y] = self.origin.map(f64::from);
        params::StraightenParams {
            at: vec([at.0 - whole.0, at.1 - whole.1, whole.0 - x, whole.1 - y]),
            steps: vec([across.0 - at.0, across.1 - at.1, down.0 - at.0, down.1 - at.1]),
            edges: vec([least.0 - x, least.1 - y, greatest.0 - x, greatest.1 - y]),
            size: UVec4::new(size[0], size[1], to[0], to[1]),
            first: UVec4::new(first[0], first[1], 0, 0),
        }
    }
}

pub(super) struct Straighten {
    pipeline: wgpu::ComputePipeline,
    thresholds: Option<wgpu::BindGroup>,
}

impl Straighten {
    pub(super) fn new(ctx: &GpuContext) -> Self {
        let module = ctx.create_shader_module_composed(
            include_str!("straighten.wgsl"),
            "straighten",
            &[QUANTIZE_MODULE, COLOR_MODULE, WARP_MODULE],
        );
        let pipeline = create_compute_pipeline(&ctx.device, &module, "straighten");
        let thresholds =
            ctx.format_support.rgba16unorm_storage.then(|| threshold_bind_group(ctx, &pipeline));
        Self { pipeline, thresholds }
    }

    /// `tile` of the canvas at full size, from `input`, whose first texel
    /// is stored pixel `origin`, into `output` at `to`. Drawn by the cells
    /// of a grid fixed on the canvas, so a pixel is the same bit for bit
    /// whatever the tile and the input.
    #[allow(clippy::too_many_arguments)]
    fn draw_tile(
        &self,
        ctx: &GpuContext,
        input: &wgpu::Texture,
        tilt: &Tilt,
        tile: Region,
        origin: [u32; 2],
        output: &wgpu::Texture,
        to: [u32; 2],
    ) {
        for part in by_cell(tile) {
            let first = [part.x % STRAIGHTENED_TILE, part.y % STRAIGHTENED_TILE];
            let place = Place::full(tilt, [part.x - first[0], part.y - first[1]], origin);
            let to = [to[0] + part.x - tile.x, to[1] + part.y - tile.y];
            let params = place.params(first, [part.width, part.height], to);
            self.draw(ctx, input, &params, output);
        }
    }

    /// `params`' draw of `input` into `output`.
    fn draw(
        &self,
        ctx: &GpuContext,
        input: &wgpu::Texture,
        params: &params::StraightenParams,
        output: &wgpu::Texture,
    ) {
        let size = params.size;
        let params = ctx.create_uniform_buffer(params, "straighten_params");
        let (from, to) =
            (input.create_view(&Default::default()), output.create_view(&Default::default()));
        let group = create_bind_group(
            &ctx.device,
            &self.pipeline,
            0,
            "straighten",
            &[tex(&from), tex(&to), params.as_entire_binding()],
        );
        let groups: Vec<&wgpu::BindGroup> =
            std::iter::once(&group).chain(self.thresholds.as_ref()).collect();
        let mut encoder = ctx.encoder("straighten");
        dispatch_compute_with(
            &mut encoder,
            &self.pipeline,
            &groups,
            "straighten",
            size.x,
            size.y,
            WORKGROUP_SIZE,
        );
        ctx.submit(encoder);
    }
}

/// `tile` cut where the canvas's grid of [`STRAIGHTENED_TILE`] cells is.
fn by_cell(tile: Region) -> impl Iterator<Item = Region> {
    let spans = |at: u32, len: u32| {
        let (cell, end) = (STRAIGHTENED_TILE, at + len);
        (at / cell..end.div_ceil(cell)).map(move |i| {
            let start = at.max(i * cell);
            (start, end.min((i + 1) * cell) - start)
        })
    };
    let columns = spans(tile.x, tile.width);
    spans(tile.y, tile.height).flat_map(move |(y, height)| {
        columns.clone().map(move |(x, width)| Region { x, y, width, height })
    })
}

/// The part of the picture under `tile` of the canvas, with what the
/// sampler reads around it: `size`, moved to stay on the picture, so only
/// the picture's own edges cut the sampler short.
fn under(tilt: &Tilt, picture: [u32; 2], size: [u32; 2], tile: Region) -> Region {
    let (x, y) = (f64::from(tile.x), f64::from(tile.y));
    let (r, b) = (x + f64::from(tile.width), y + f64::from(tile.height));
    let corners = [(x, y), (r, y), (r, b), (x, b)].map(|p| tilt.to_stored(p));
    let start = |of: fn((f64, f64)) -> f64, picture: u32, size: u32| {
        let least = corners.iter().map(|&p| of(p)).fold(f64::INFINITY, f64::min);
        ((least - REACH).floor().max(0.0) as u32).min(picture - size)
    };
    Region {
        x: start(|p| p.0, picture[0], size[0]),
        y: start(|p| p.1, picture[1], size[1]),
        width: size[0],
        height: size[1],
    }
}

/// The stored pixels the sampler reads for `region` of the canvas, no more
/// than [`under`]'s size for a tile; `None` when none are on the picture.
pub fn straightened_reads(tilt: &Tilt, region: Region) -> Option<Region> {
    let (x, y) = (f64::from(region.x), f64::from(region.y));
    let (r, b) = (x + f64::from(region.width), y + f64::from(region.height));
    let corners = [(x, y), (r, y), (r, b), (x, b)].map(|p| tilt.to_stored(p));
    let span = |of: fn((f64, f64)) -> f64, side: u32| {
        let least = corners.iter().map(|&p| of(p)).fold(f64::INFINITY, f64::min);
        let most = corners.iter().map(|&p| of(p)).fold(f64::NEG_INFINITY, f64::max);
        let within = |v: f64| v.clamp(0.0, f64::from(side)) as u32;
        let (from, to) = (within((least - REACH).floor()), within((most + REACH).ceil()));
        (from < to).then_some((from, to - from))
    };
    let picture = tilt.picture();
    let ((x, width), (y, height)) = (span(|p| p.0, picture.width)?, span(|p| p.1, picture.height)?);
    Some(Region { x, y, width, height })
}

/// Whether any of `tile` of the canvas may be on the picture.
fn touches(tilt: &Tilt, tile: Region) -> bool {
    let rect = Rect { x: tile.x, y: tile.y, width: tile.width, height: tile.height };
    let under = tilt.stored_bounds(rect);
    under.width > 0 && under.height > 0
}

/// The size of the part of a `picture` drawn under each tile of the
/// canvas: a tile's corners are at most its diagonal apart.
fn part_size(picture: [u32; 2]) -> [u32; 2] {
    let reach =
        (f64::from(STRAIGHTENED_TILE) * std::f64::consts::SQRT_2 + 2.0 * REACH).ceil() as u32;
    picture.map(|side| side.min(reach + 1))
}

impl DngRenderPipeline {
    /// `region` of the canvas `tilt` turns `source`'s whole picture on,
    /// drawn through `prepared` and resampled into `output`'s top-left a
    /// tile at a time, as [`Self::render_straightened`] draws: black past
    /// the picture's edges. The local tone's values are read from `kept`,
    /// the stored region its texture holds ([`Self::region_planes_by`]),
    /// which holds what `region` reads ([`straightened_reads`]), or made
    /// for each tile without it: the same picture bit for bit.
    #[allow(clippy::too_many_arguments)]
    pub fn draw_straightened(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        tilt: &Tilt,
        region: Region,
        kept: Option<(Region, &wgpu::Texture)>,
        output: &wgpu::Texture,
    ) {
        let picture = [tilt.picture().width, tilt.picture().height];
        let size = part_size(picture);
        let drawn = Self::pooled_output(ctx, size[0], size[1]);
        // Without local tone, the placeholder serves anywhere.
        let whole = Region::whole(picture[0], picture[1]);
        let none = (kept.is_none() && matches!(prepared.planes, Planes::None))
            .then(|| self.region_planes(ctx, prepared, source, whole));
        let kept = kept.or(none.as_ref().map(|planes| (whole, &**planes)));
        for tile in region.tiles(STRAIGHTENED_TILE) {
            let part = under(tilt, picture, size, tile);
            if touches(tilt, tile) {
                // Only what is read, where the part has it: the part's
                // edges stay the ones that cut the sampler short.
                match (straightened_reads(tilt, tile), kept) {
                    (Some(reads), Some(kept)) => {
                        self.draw_reading_in(ctx, prepared, source, part, reads, kept, &drawn);
                    }
                    (Some(reads), None) => {
                        self.draw_reads(ctx, prepared, source, part, reads, &drawn);
                    }
                    (None, _) => self.draw(ctx, prepared, source, part, &drawn),
                }
            }
            let to = [tile.x - region.x, tile.y - region.y];
            self.straighten.draw_tile(ctx, &drawn, tilt, tile, [part.x, part.y], output, to);
        }
    }

    /// `reads` of `part` drawn into `output` where [`Self::draw`] of
    /// `part` puts it, its local tone's values made over `reads` alone.
    fn draw_reads(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        part: Region,
        reads: Region,
        output: &wgpu::Texture,
    ) {
        let planes = self.region_planes(ctx, prepared, source, reads);
        self.draw_reading_in(ctx, prepared, source, part, reads, (reads, &planes), output);
    }

    /// `drawn`, the whole stored picture at any size, resampled to `size`
    /// pixels of `covers` of the canvas `tilt` turns it on: black past the
    /// picture's edges.
    pub fn straighten_reduced(
        &self,
        ctx: &GpuContext,
        drawn: &wgpu::Texture,
        tilt: &Tilt,
        covers: Rect,
        size: [u32; 2],
    ) -> PooledTexture {
        let per = |from: u32, to: u32| f64::from(from) / f64::from(to);
        let picture = tilt.picture();
        let place = Place {
            tilt,
            canvas: (f64::from(covers.x), f64::from(covers.y)),
            step: (per(covers.width, size[0]), per(covers.height, size[1])),
            origin: [0, 0],
            scale: (per(drawn.width(), picture.width), per(drawn.height(), picture.height)),
        };
        let output = Self::pooled_output(ctx, size[0], size[1]);
        self.straighten.draw(ctx, drawn, &place.params([0, 0], size, [0, 0]), &output);
        output
    }

    /// `window` of the canvas `tilt` turns `input` on, drawn through
    /// `constants` (`None`: `input`'s values as they are) and resampled, a
    /// tile at a time: each goes to `sink` with its place in the window, at
    /// the top-left of a texture reused for the next, black past the
    /// picture's edges. With constants a tile takes one texture for the
    /// part of the picture under it, at most about 1,460 pixels a side,
    /// and one for itself.
    pub fn render_straightened(
        &self,
        ctx: &GpuContext,
        input: &wgpu::Texture,
        constants: Option<&Constants>,
        tilt: &Tilt,
        window: Rect,
        mut sink: impl FnMut(Region, &wgpu::Texture),
    ) {
        let picture = [input.width(), input.height()];
        let source = Source::whole(input);
        let drawing = constants.map(|constants| {
            let prepared = self.with_planes(ctx, PreparedRender::new(ctx, constants), source);
            let size = part_size(picture);
            (prepared, size, Self::pooled_output(ctx, size[0], size[1]))
        });
        let (width, height) =
            (window.width.min(STRAIGHTENED_TILE), window.height.min(STRAIGHTENED_TILE));
        let output = Self::pooled_output(ctx, width, height);
        for place in Region::whole(window.width, window.height).tiles(STRAIGHTENED_TILE) {
            let tile = Region { x: window.x + place.x, y: window.y + place.y, ..place };
            let (from, origin): (&wgpu::Texture, _) = match &drawing {
                Some((prepared, size, drawn)) => {
                    let part = under(tilt, picture, *size, tile);
                    if touches(tilt, tile) {
                        match straightened_reads(tilt, tile) {
                            Some(reads) => {
                                self.draw_reads(ctx, prepared, source, part, reads, drawn);
                            }
                            None => self.draw(ctx, prepared, source, part, drawn),
                        }
                    }
                    (drawn, [part.x, part.y])
                }
                None => (input, [0, 0]),
            };
            self.straighten.draw_tile(ctx, from, tilt, tile, origin, &output, [0, 0]);
            sink(place, &output);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::reframe::Size;

    /// The part drawn for a tile holds all the sampler reads there that is
    /// on the picture.
    #[test]
    fn the_part_under_a_tile_holds_what_it_samples() {
        for (width, height) in [(3000, 2000), (1200, 4000), (5000, 900)] {
            for angle in [-45.0, -12.5, 0.3, 30.0, 45.0] {
                let tilt = Tilt::of(Size { width, height }, angle);
                let size = [width, height].map(|side| side.min(1458));
                let w = tilt.largest();
                for place in Region::whole(w.width, w.height).tiles(STRAIGHTENED_TILE) {
                    let tile = Region { x: w.x + place.x, y: w.y + place.y, ..place };
                    let part = under(&tilt, [width, height], size, tile);
                    assert!(part.x + part.width <= width && part.y + part.height <= height);
                    let (x, y) = (f64::from(tile.x), f64::from(tile.y));
                    let (r, b) = (x + f64::from(tile.width), y + f64::from(tile.height));
                    for corner in [(x, y), (r, y), (r, b), (x, b)] {
                        let (sx, sy) = tilt.to_stored(corner);
                        let held = |v: f64, at: u32, len: u32, side: u32| {
                            v - 3.0 >= f64::from(at) - f64::from(u32::from(at == 0)) * 4.0
                                && (v + 3.0 <= f64::from(at + len) || at + len == side)
                        };
                        assert!(
                            held(sx, part.x, part.width, width)
                                && held(sy, part.y, part.height, height),
                            "{width}×{height} at {angle}: {tile:?} from {part:?}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn a_tile_is_cut_where_the_canvass_cells_are() {
        let tile = Region { x: 1000, y: 2040, width: 1100, height: 20 };
        let parts: Vec<_> = by_cell(tile).collect();
        let part = |x, y, width, height| Region { x, y, width, height };
        let rows = [(2040, 8), (2048, 12)];
        let columns = [(1000, 24), (1024, 1024), (2048, 52)];
        let want = rows.iter().flat_map(|&(y, h)| columns.map(|(x, w)| part(x, y, w, h)));
        assert_eq!(parts, want.collect::<Vec<_>>());
        let cell = part(1024, 0, 1024, 1024);
        assert_eq!(by_cell(cell).collect::<Vec<_>>(), [cell]);
    }

    #[test]
    fn the_uniform_matches_its_wgsl() {
        deptheos_gpu::wgsl_mirror::assert_mirrors(
            include_str!("straighten.rs"),
            include_str!("straighten.wgsl"),
            &["StraightenParams"],
        );
    }

    /// Drawing only what the sampler reads of each part, with local tone
    /// or without, gives the same canvas bit for bit as drawing all of it.
    /// A software GPU draws the smaller picture at three angles: WARP took
    /// over five minutes for all of them.
    #[test]
    fn drawing_what_is_read_draws_as_the_whole_part() {
        use deptheos_core::upload::ImageUploader;
        use deptheos_gpu::gpu_utils::download_texture_with;
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let pipeline = DngRenderPipeline::new(&ctx);
        let bytes = |texture: &wgpu::Texture, size: [u32; 2]| {
            let mut bytes = Vec::new();
            download_texture_with(&ctx, texture, [0, 0], size, |row| bytes.extend_from_slice(row))
                .unwrap();
            bytes
        };
        let params = deptheos_dng::RenderParams::srgb_identity();
        let local = crate::Adjustments {
            highlights: -40.0,
            clarity: 30.0,
            texture: 25.0,
            sharpening: crate::Sharpening { amount: 60.0, ..crate::Sharpening::NONE },
            ..crate::Adjustments::NEUTRAL
        };
        let global = crate::Adjustments { contrast: 30.0, ..crate::Adjustments::NEUTRAL };
        let software = ctx.device_info().is_software();
        let sizes: &[(u32, u32)] =
            if software { &[(900, 1300)] } else { &[(2300, 1700), (900, 1300)] };
        let angles: &[f64] =
            if software { &[-45.0, -2.5, 8.0] } else { &[-45.0, -17.0, -2.5, 0.4, 8.0, 30.0] };
        for &(w, h) in sizes {
            let pixels: Vec<u16> = (0..w * h * 3)
                .map(|i| {
                    let (x, y) = (i / 3 % w, i / 3 / w);
                    let block = if (x / 90 + y / 70) % 2 == 0 { 4000 } else { 45_000 };
                    (block + (i.wrapping_mul(2_654_435_761) >> 21) % 5000) as u16
                })
                .collect();
            let mut uploader = ImageUploader::new(&ctx);
            let prep = uploader.prepare_rgb16(&ctx, &pixels, w, h).unwrap();
            let input = ImageUploader::create_target(&ctx, w, h, "reads_source");
            let mut encoder = ctx.encoder("reads_upload");
            prep.dispatch_to_rgba(&ctx, &mut encoder, &input);
            ctx.submit(encoder);
            let source = Source::whole(&input);
            let picture = [w, h];
            for &angle in angles {
                let tilt = Tilt::of(Size { width: w, height: h }, angle);
                let window = tilt.largest();
                for color in [crate::Color::Linear(&params), crate::Color::Standard(None)] {
                    for adjustments in [&local, &global] {
                        let constants =
                            crate::resolve_adjusted(color, adjustments, crate::OutputSpace::Srgb)
                                .straightened(&tilt, window);
                        let prepared = pipeline.with_planes(
                            &ctx,
                            PreparedRender::new(&ctx, &constants),
                            source,
                        );
                        let size = part_size(picture);
                        let drawn = DngRenderPipeline::pooled_output(&ctx, size[0], size[1]);
                        // Each part drawn whole, into a window as large as the canvas's.
                        let whole =
                            DngRenderPipeline::create_output(&ctx, window.width, window.height);
                        let region = Region {
                            x: window.x,
                            y: window.y,
                            width: window.width,
                            height: window.height,
                        };
                        for tile in region.tiles(STRAIGHTENED_TILE) {
                            let part = under(&tilt, picture, size, tile);
                            if touches(&tilt, tile) {
                                pipeline.draw(&ctx, &prepared, source, part, &drawn);
                            }
                            let to = [tile.x - region.x, tile.y - region.y];
                            let origin = [part.x, part.y];
                            pipeline
                                .straighten
                                .draw_tile(&ctx, &drawn, &tilt, tile, origin, &whole, to);
                        }
                        let want = bytes(&whole, [window.width, window.height]);
                        let output =
                            DngRenderPipeline::create_output(&ctx, window.width, window.height);
                        pipeline.draw_straightened(
                            &ctx, &prepared, source, &tilt, region, None, &output,
                        );
                        let at = format!("{w}×{h} at {angle}, {adjustments:?}");
                        assert!(bytes(&output, [window.width, window.height]) == want, "{at}");
                        // An export's tiles, each where the whole draw put it.
                        let stride = want.len() / window.height as usize;
                        let texel = stride / window.width as usize;
                        pipeline.render_straightened(
                            &ctx,
                            &input,
                            Some(&constants),
                            &tilt,
                            window,
                            |place, texture| {
                                let got = bytes(texture, [place.width, place.height]);
                                let row = place.width as usize * texel;
                                for (y, got) in got.chunks_exact(row).enumerate() {
                                    let from =
                                        (place.y as usize + y) * stride + place.x as usize * texel;
                                    assert!(got == &want[from..from + row], "{at}: {place:?}");
                                }
                            },
                        );
                    }
                }
            }
        }
    }
}

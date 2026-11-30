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

use super::{Constants, DngRenderPipeline, PreparedRender, Region, Source, TILE};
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
    }
}

/// How a draw's pixels lie on its input.
struct Place<'a> {
    tilt: &'a Tilt,
    /// The canvas point at the draw's top left, and the canvas pixels one
    /// of its pixels takes each way.
    canvas: (f64, f64),
    step: (f64, f64),
    /// The stored point at the input's top left, and its texels per stored
    /// pixel each way.
    stored: (f64, f64),
    scale: (f64, f64),
}

impl Place<'_> {
    /// `tile` of the canvas at full size, from an input whose first texel
    /// is stored pixel `origin`.
    fn full(tilt: &Tilt, tile: Region, [x, y]: [u32; 2]) -> Place<'_> {
        Place {
            tilt,
            canvas: (f64::from(tile.x), f64::from(tile.y)),
            step: (1.0, 1.0),
            stored: (f64::from(x), f64::from(y)),
            scale: (1.0, 1.0),
        }
    }

    /// Stored point `p` on the input, a texel's center at its index.
    fn texel(&self, p: (f64, f64)) -> (f64, f64) {
        let on = |p: f64, origin: f64, scale: f64| (p - origin) * scale - 0.5;
        (on(p.0, self.stored.0, self.scale.0), on(p.1, self.stored.1, self.scale.1))
    }

    /// The uniform of a `size` draw at `to` of its output. In f64 from the
    /// draw's corner, so the shader's f32 spans only the draw.
    fn params(&self, size: [u32; 2], to: [u32; 2]) -> params::StraightenParams {
        let under = |x: f64, y: f64| {
            let (cx, cy) = self.canvas;
            self.texel(self.tilt.to_stored((cx + x * self.step.0, cy + y * self.step.1)))
        };
        let (at, across, down) = (under(0.5, 0.5), under(1.5, 0.5), under(0.5, 1.5));
        let picture = self.tilt.picture();
        let least = self.texel((0.0, 0.0));
        let greatest = self.texel((f64::from(picture.width), f64::from(picture.height)));
        let vec = |v: [f64; 4]| Vec4::from_array(v.map(|v| v as f32));
        params::StraightenParams {
            at: vec([at.0, at.1, 0.0, 0.0]),
            steps: vec([across.0 - at.0, across.1 - at.1, down.0 - at.0, down.1 - at.1]),
            edges: vec([least.0, least.1, greatest.0, greatest.1]),
            size: UVec4::new(size[0], size[1], to[0], to[1]),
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

    /// `size` pixels of `input`, placed by `place`, into `output` at `to`.
    fn draw(
        &self,
        ctx: &GpuContext,
        input: &wgpu::Texture,
        place: &Place<'_>,
        size: [u32; 2],
        output: &wgpu::Texture,
        to: [u32; 2],
    ) {
        let params = ctx.create_uniform_buffer(&place.params(size, to), "straighten_params");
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
            size[0],
            size[1],
            WORKGROUP_SIZE,
        );
        ctx.submit(encoder);
    }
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
    /// the picture's edges.
    pub fn draw_straightened(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        tilt: &Tilt,
        region: Region,
        output: &wgpu::Texture,
    ) {
        let picture = [tilt.picture().width, tilt.picture().height];
        let size = part_size(picture);
        let drawn = Self::pooled_output(ctx, size[0], size[1]);
        for tile in region.tiles(STRAIGHTENED_TILE) {
            let part = under(tilt, picture, size, tile);
            if touches(tilt, tile) {
                self.draw(ctx, prepared, source, part, &drawn);
            }
            let place = Place::full(tilt, tile, [part.x, part.y]);
            let to = [tile.x - region.x, tile.y - region.y];
            self.straighten.draw(ctx, &drawn, &place, [tile.width, tile.height], output, to);
        }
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
            stored: (0.0, 0.0),
            scale: (per(drawn.width(), picture.width), per(drawn.height(), picture.height)),
        };
        let output = Self::pooled_output(ctx, size[0], size[1]);
        self.straighten.draw(ctx, drawn, &place, size, &output, [0, 0]);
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
            let band = picture[1].min(TILE);
            let prepared = self.with_planes(ctx, PreparedRender::new(ctx, constants), source, band);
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
                        self.draw(ctx, prepared, source, part, drawn);
                    }
                    (drawn, [part.x, part.y])
                }
                None => (input, [0, 0]),
            };
            let on = Place::full(tilt, tile, origin);
            self.straighten.draw(ctx, from, &on, [tile.width, tile.height], &output, [0, 0]);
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
    fn the_uniform_matches_its_wgsl() {
        deptheos_gpu::wgsl_mirror::assert_mirrors(
            include_str!("straighten.rs"),
            include_str!("straighten.wgsl"),
            &["StraightenParams"],
        );
    }
}

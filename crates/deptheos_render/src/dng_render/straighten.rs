//! The straightened picture: a window of the canvas a picture is turned
//! on ([`Tilt`]), resampled once from the drawn values. It goes a tile at
//! a time, each drawn from the part of the picture under it, so no second
//! full-size texture is needed.

use deptheos_core::pack::{QUANTIZE_MODULE, threshold_bind_group};
use deptheos_core::pipelines::{COLOR_MODULE, WARP_MODULE};
use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{
    WORKGROUP_SIZE, create_bind_group, create_compute_pipeline, dispatch_compute_with, tex,
};
use glam::{UVec4, Vec4};

use super::{Constants, DngRenderPipeline, PreparedRender, Region, Source, TILE};
use crate::reframe::{Rect, Tilt};

/// The side of a tile of the straightened picture.
const SIDE: u32 = 1024;

/// How far from its position the sampler reads, in pixels, and one more
/// for the position's rounding.
const REACH: f64 = 4.0;

mod params {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    use glam::{UVec4, Vec4};

    /// Mirror of the WGSL `StraightenParams` uniform.
    #[derive(Clone, Copy, Debug, encase::ShaderType)]
    pub(super) struct StraightenParams {
        pub(super) place: Vec4,
        pub(super) size: UVec4,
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

    /// `tile` of the canvas into `output`'s top-left, from `input`, whose
    /// first texel is stored pixel `origin`.
    fn draw(
        &self,
        ctx: &GpuContext,
        tilt: &Tilt,
        input: &wgpu::Texture,
        origin: [u32; 2],
        tile: Region,
        output: &wgpu::Texture,
    ) {
        // In f64 from the tile's corner, so the shader's f32 spans only a
        // tile.
        let first = (f64::from(tile.x) + 0.5, f64::from(tile.y) + 0.5);
        let at = tilt.to_stored(first);
        let next = tilt.to_stored((first.0 + 1.0, first.1));
        let place = [
            at.0 - 0.5 - f64::from(origin[0]),
            at.1 - 0.5 - f64::from(origin[1]),
            next.0 - at.0,
            next.1 - at.1,
        ];
        let params = params::StraightenParams {
            place: Vec4::from_array(place.map(|v| v as f32)),
            size: UVec4::new(tile.width, tile.height, 0, 0),
        };
        let params = ctx.create_uniform_buffer(&params, "straighten_params");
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
            tile.width,
            tile.height,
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

impl DngRenderPipeline {
    /// `window` of the canvas `tilt` turns `input` on, drawn through
    /// `constants` (`None`: `input`'s values as they are) and resampled, a
    /// tile at a time: each goes to `sink` with its place in the window, at
    /// the top-left of a texture reused for the next. The window is on the
    /// picture. With constants a tile takes one texture for the part of the
    /// picture under it, at most about 1,460 pixels a side, and one for
    /// itself.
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
            // A tile's corners are at most its diagonal apart.
            let reach = (f64::from(SIDE) * std::f64::consts::SQRT_2 + 2.0 * REACH).ceil() as u32;
            let size = picture.map(|side| side.min(reach + 1));
            (prepared, size, Self::pooled_output(ctx, size[0], size[1]))
        });
        let (width, height) = (window.width.min(SIDE), window.height.min(SIDE));
        let output = Self::pooled_output(ctx, width, height);
        for place in Region::whole(window.width, window.height).tiles(SIDE) {
            let tile = Region { x: window.x + place.x, y: window.y + place.y, ..place };
            match &drawing {
                Some((prepared, size, drawn)) => {
                    let part = under(tilt, picture, *size, tile);
                    self.draw(ctx, prepared, source, part, drawn);
                    let origin = [part.x, part.y];
                    self.straighten.draw(ctx, tilt, drawn, origin, tile, &output);
                }
                None => self.straighten.draw(ctx, tilt, input, [0, 0], tile, &output),
            }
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
                for place in Region::whole(w.width, w.height).tiles(SIDE) {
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

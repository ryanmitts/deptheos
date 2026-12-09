//! The local tone's values on the GPU (`values.wgsl`): the whole frame's
//! planes ([`LocalPlanes`]), small textures made once, and each
//! rectangle's values made from them and the log brightness around it,
//! none of it read back but the small planes as they are made.

use std::collections::HashMap;
use std::fmt::Write as _;
use std::sync::{Arc, Mutex};

use deptheos_core::cancel::Cancel;
use deptheos_gpu::gpu_utils::{
    WORKGROUP_SIZE, create_compute_pipeline, dispatch_compute_with, download_texture_with, tex,
};
use deptheos_gpu::{GpuContext, PooledTexture};
use glam::{UVec4, Vec4};

use super::{DngRenderPipeline, PreparedRender, Region, Source};
use crate::local_tone::{self, Needs, Plane};

/// The rows of the frame a pass of [`DngRenderPipeline::build_planes`]
/// reads at once: whole cells of every plane, whose steps divide 48.
const BAND: u32 = 1008;

/// The pixels a cell of the coarse median covers.
const COARSE_STEP: u32 = local_tone::BASE_COARSE_STEP as u32;

mod uniforms {
    #![allow(dead_code)] // encase derive emits layout-check fns flagged as unused

    use glam::{UVec4, Vec4};

    /// Mirror of the WGSL `Pass` uniform.
    #[derive(Clone, Copy, Debug, Default, encase::ShaderType)]
    pub(super) struct Pass {
        pub(super) src: UVec4,
        pub(super) dst: UVec4,
        pub(super) at: UVec4,
        pub(super) n: UVec4,
        pub(super) more: UVec4,
    }

    /// Mirror of the WGSL `Finish` uniform.
    #[derive(Clone, Copy, Debug, encase::ShaderType)]
    pub(super) struct Finish {
        pub(super) rect: UVec4,
        pub(super) frame: UVec4,
        pub(super) origins: UVec4,
        pub(super) steps: UVec4,
        pub(super) at: UVec4,
    }

    /// Mirror of the WGSL `Gather` uniform.
    #[derive(Clone, Copy, Debug, encase::ShaderType)]
    pub(super) struct Gather {
        pub(super) strip: UVec4,
        pub(super) cells: UVec4,
        pub(super) grid: UVec4,
        pub(super) pixels: Vec4,
    }
}
use uniforms::{Finish, Gather, Pass};

/// The median's passes at one radius.
struct Median {
    rows: wgpu::ComputePipeline,
    detail_free: wgpu::ComputePipeline,
}

/// The compiled passes.
pub(super) struct Values {
    shrink: wgpu::ComputePipeline,
    blur: wgpu::ComputePipeline,
    /// By radius, each compiled when a frame first needs it.
    medians: Mutex<HashMap<u32, Arc<Median>>>,
    finish: wgpu::ComputePipeline,
    gather: wgpu::ComputePipeline,
    means: wgpu::ComputePipeline,
    /// Bound where a pass reads nothing.
    blank: wgpu::Texture,
}

impl Values {
    pub(super) fn new(ctx: &GpuContext) -> Self {
        let source = [COMMON, include_str!("values.wgsl")].concat();
        let module = ctx.create_shader_module_composed(&source, "local_values", &[]);
        let pipeline = |entry| create_compute_pipeline(&ctx.device, &module, entry);
        Self {
            shrink: pipeline("shrink"),
            blur: pipeline("blur"),
            medians: Mutex::default(),
            finish: pipeline("finish"),
            gather: pipeline("gather_strip"),
            means: pipeline("grid_means"),
            blank: plane_texture(ctx, [1, 1], "local_blank"),
        }
    }
}

impl Values {
    /// The median's passes at `radius`.
    fn median(&self, ctx: &GpuContext, radius: u32) -> Arc<Median> {
        let medians = || self.medians.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(made) = medians().get(&radius) {
            return made.clone();
        }
        // Compiled outside the lock, so another radius's draw doesn't wait;
        // of two threads compiling one radius, the first stored is kept.
        let source = [COMMON, &median_along(radius), include_str!("median.wgsl")].concat();
        let module = ctx.create_shader_module_composed(&source, "local_median", &[]);
        let pipeline = |entry| create_compute_pipeline(&ctx.device, &module, entry);
        let made = Arc::new(Median {
            rows: pipeline("median_rows"),
            detail_free: pipeline("detail_free"),
        });
        medians().entry(radius).or_insert(made).clone()
    }
}

impl Values {
    /// The separable median of the whole of `plane` at `radius`, as
    /// `local_tone::median` gives it.
    fn median_of(&self, ctx: &GpuContext, plane: &wgpu::Texture, radius: u32) -> wgpu::Texture {
        let size = [plane.width(), plane.height()];
        let whole = Region::whole(size[0], size[1]);
        let median = plane_texture(ctx, size, "local_coarse_median");
        let base = DetailFree { detail: radius, coarse: None };
        let mut passes = Recorder::new(ctx, self);
        passes.detail_free_into(&base, (plane, [0, 0]), whole, size, &median);
        passes.submit();
        median
    }
}

/// What every pass's module starts with.
const COMMON: &str = include_str!("values_common.wgsl");

/// A sorting network's compare-exchanges that the median of `n` values
/// needs, in order: the two places, the lesser left in the first, and
/// which of the two a later one reads. Knuth's merge exchange (5.2.2 M),
/// without what the middle place doesn't depend on.
fn median_network(n: usize) -> Vec<([usize; 2], [bool; 2])> {
    let mut all = Vec::new();
    let top = n.next_power_of_two() / 2;
    let mut p = top;
    while p > 0 {
        let (mut q, mut r, mut d) = (top, 0, p);
        loop {
            all.extend((0..n - d).filter(|i| i & p == r).map(|i| [i, i + d]));
            if q == p {
                break;
            }
            (d, q, r) = (q - p, q / 2, p);
        }
        p /= 2;
    }
    let mut read = vec![false; n];
    read[n / 2] = true;
    let mut kept: Vec<_> = all
        .into_iter()
        .rev()
        .filter_map(|[i, j]| {
            let outputs = [read[i], read[j]];
            (outputs[0] || outputs[1]).then(|| {
                (read[i], read[j]) = (true, true);
                ([i, j], outputs)
            })
        })
        .collect();
    kept.reverse();
    kept
}

/// The WGSL of `median_along` for a median of `2 * radius + 1` values.
fn median_along(radius: u32) -> String {
    let n = 2 * radius as usize + 1;
    let mut wgsl = String::from(
        "fn median_along(p: vec2i, across: bool) -> f32 {\n    \
         let along = vec2i(i32(across), i32(!across));\n    \
         let last = vec2i(job.at.zw) - vec2i(1);\n",
    );
    let mut names: Vec<String> = (0..n).map(|k| format!("v{k}")).collect();
    for (k, name) in names.iter().enumerate() {
        let offset = k as i64 - i64::from(radius);
        writeln!(
            wgsl,
            "    let {name} = load(src, clamp(p + along * ({offset}), vec2i(0), last), job.src.xy);"
        )
        .unwrap();
    }
    for (step, ([i, j], [low, high])) in median_network(n).into_iter().enumerate() {
        let (a, b) = (names[i].clone(), names[j].clone());
        if low {
            names[i] = format!("l{step}");
            writeln!(wgsl, "    let {} = min({a}, {b});", names[i]).unwrap();
        }
        if high {
            names[j] = format!("h{step}");
            writeln!(wgsl, "    let {} = max({a}, {b});", names[j]).unwrap();
        }
    }
    writeln!(wgsl, "    return {};\n}}\n", names[n / 2]).unwrap();
    wgsl
}

fn xywh(r: Region) -> UVec4 {
    UVec4::new(r.x, r.y, r.width, r.height)
}

/// A texture a pass writes one value a texel to, and a later one reads.
fn plane_texture(ctx: &GpuContext, [width, height]: [u32; 2], label: &str) -> wgpu::Texture {
    ctx.create_texture(width, height, wgpu::TextureFormat::R32Float, plane_usage(), label)
}

fn plane_usage() -> wgpu::TextureUsages {
    wgpu::TextureUsages::STORAGE_BINDING
        | wgpu::TextureUsages::TEXTURE_BINDING
        | wgpu::TextureUsages::COPY_SRC
}

fn pooled_plane(ctx: &GpuContext, width: u32, height: u32, label: &str) -> PooledTexture {
    ctx.pooled_texture(width, height, wgpu::TextureFormat::R32Float, plane_usage(), label)
}

/// A texture of the local tone's values over a `width`×`height` rectangle.
pub(super) fn values_texture(ctx: &GpuContext, width: u32, height: u32) -> PooledTexture {
    ctx.pooled_texture(
        width,
        height,
        wgpu::TextureFormat::Rgba32Float,
        wgpu::TextureUsages::STORAGE_BINDING
            | wgpu::TextureUsages::TEXTURE_BINDING
            | wgpu::TextureUsages::COPY_DST
            | wgpu::TextureUsages::COPY_SRC,
        "local_planes",
    )
}

/// `texture`'s values read back.
fn read_plane(ctx: &GpuContext, texture: &wgpu::Texture) -> Plane {
    let (width, height) = (texture.width(), texture.height());
    let mut data = Vec::with_capacity(width as usize * height as usize);
    let read = download_texture_with(ctx, texture, [0, 0], [width, height], |row| {
        data.extend(row.as_chunks::<4>().0.iter().map(|b| f32::from_ne_bytes(*b)));
    });
    // Zeros, the fault kept for the caller's check.
    if let Err(fault) = read {
        tracing::warn!("a local tone plane not read back: {fault}");
        ctx.record(fault);
        data = vec![0.0; width as usize * height as usize];
    }
    Plane { width: width as usize, height: height as usize, data }
}

/// `texels` of `channels` values each as a texture a pass reads.
fn upload(
    ctx: &GpuContext,
    [width, height]: [usize; 2],
    channels: u32,
    texels: &[f32],
    label: &str,
) -> wgpu::Texture {
    let format = match channels {
        1 => wgpu::TextureFormat::R32Float,
        _ => wgpu::TextureFormat::Rg32Float,
    };
    let (width, height) = (width as u32, height as u32);
    let usage = wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST;
    let texture = ctx.create_texture(width, height, format, usage, label);
    ctx.write_texture(
        texture.as_image_copy(),
        bytemuck::cast_slice(texels),
        wgpu::TexelCopyBufferLayout {
            offset: 0,
            bytes_per_row: Some(width * channels * 4),
            rows_per_image: Some(height),
        },
        wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
    );
    texture
}

/// A guided filter's coefficients of a plane of cells of `step` pixels, as
/// a texture of (a, b).
fn coefficients(ctx: &GpuContext, small: &Plane, step: u32, sigma: f32, eps: f32) -> Cells {
    let (a, b) = local_tone::guided_coeffs(small, sigma / step as f32, eps);
    let texels: Vec<f32> = a.data.iter().zip(&b.data).flat_map(|(a, b)| [*a, *b]).collect();
    let texture = upload(ctx, [small.width, small.height], 2, &texels, "local_coefficients");
    Cells { step, texture }
}

/// A plane of the whole frame in cells of `step` pixels.
struct Cells {
    step: u32,
    texture: wgpu::Texture,
}

/// Taps in the planes' buffer.
#[derive(Clone, Copy)]
struct Taps {
    first: u32,
    radius: u32,
}

/// What takes a frame's detail out of its log brightness: the median's
/// radius and the coarse median.
struct DetailFree {
    detail: u32,
    coarse: Option<wgpu::Texture>,
}

/// The base's planes: its detail's removal and the guided filter's
/// coefficients.
struct BasePlanes {
    free: DetailFree,
    coefficients: Cells,
}

/// The whole frame's planes a draw's local tone reads, far smaller than
/// the frame: with them and the log brightness around a rectangle,
/// [`DngRenderPipeline::values`] gives each pixel's values there.
pub struct LocalPlanes {
    frame: [u32; 2],
    base: Option<BasePlanes>,
    /// Clarity's guided filter's coefficients.
    clarity: Option<Cells>,
    /// Texture's blur: the pixels a cell of it covers, and its taps.
    texture: Option<(u32, Taps)>,
    sharpen: Option<Taps>,
    taps: wgpu::Buffer,
}

impl LocalPlanes {
    /// Bytes of GPU memory the planes hold.
    pub fn bytes(&self) -> u64 {
        let of = |t: &wgpu::Texture| {
            let texel = u64::from(t.format().block_copy_size(None).unwrap_or(4));
            u64::from(t.width()) * u64::from(t.height()) * texel
        };
        let base = self
            .base
            .as_ref()
            .map_or(0, |b| of(&b.coefficients.texture) + b.free.coarse.as_ref().map_or(0, of));
        base + self.clarity.as_ref().map_or(0, |c| of(&c.texture))
    }

    /// The source pixels [`DngRenderPipeline::values_into`] reads for
    /// `region`: `region` grown by the detail-free median, Sharpening and
    /// Texture footprints, clamped to the frame.
    pub(super) fn source_region(&self, region: Region) -> Region {
        let frame = self.frame;
        let whole = Region::whole(frame[0], frame[1]);
        let detail = self.base.as_ref().map_or(0, |b| b.free.detail);
        let reach = detail.max(self.sharpen.map_or(0, |t| t.radius));
        let mut around = region.grown(reach, whole);
        if let Some((step, taps)) = self.texture {
            let space = [frame[0].div_ceil(step), frame[1].div_ceil(step)];
            let read = enlarged_cells(region, step, frame);
            let blurred = read.grown(taps.radius, Region::whole(space[0], space[1]));
            around = around.union(pixels_of(blurred, step, frame));
        }
        around
    }
}

/// The cells of `step` pixels, of `cells` along an axis, that an
/// enlargement reads for pixels `start..start + len`: the first, and how
/// many.
fn enlarged_span(start: u32, len: u32, step: u32, cells: u32) -> (u32, u32) {
    let last = i64::from(cells) - 1;
    let below = |x: u32| {
        (2 * i64::from(x) + 1 - i64::from(step)).div_euclid(2 * i64::from(step)).clamp(0, last)
    };
    let (lo, hi) = (below(start), (below(start + len - 1) + 1).min(last));
    (lo as u32, (hi - lo + 1) as u32)
}

/// The cells of `step` pixels an enlargement over `region` reads.
fn enlarged_cells(region: Region, step: u32, frame: [u32; 2]) -> Region {
    let (x, width) = enlarged_span(region.x, region.width, step, frame[0].div_ceil(step));
    let (y, height) = enlarged_span(region.y, region.height, step, frame[1].div_ceil(step));
    Region { x, y, width, height }
}

/// The frame's pixels in `cells` of `step` pixels.
fn pixels_of(cells: Region, step: u32, frame: [u32; 2]) -> Region {
    let (x, y) = (cells.x * step, cells.y * step);
    let x_end = ((cells.x + cells.width) * step).min(frame[0]);
    let y_end = ((cells.y + cells.height) * step).min(frame[1]);
    Region { x, y, width: x_end - x, height: y_end - y }
}

/// One simple pass, recorded into an encoder.
struct Recorder<'a> {
    ctx: &'a GpuContext,
    values: &'a Values,
    encoder: deptheos_gpu::Encoder,
}

impl<'a> Recorder<'a> {
    fn new(ctx: &'a GpuContext, values: &'a Values) -> Self {
        Self { ctx, values, encoder: ctx.encoder("local_values") }
    }

    fn run(
        &mut self,
        pipeline: &wgpu::ComputePipeline,
        label: &str,
        first: u32,
        uniform: wgpu::Buffer,
        resources: &[(u32, wgpu::BindingResource)],
        [width, height]: [u32; 2],
    ) {
        let uniform = [(first, uniform.as_entire_binding())];
        let entries: Vec<wgpu::BindGroupEntry> = uniform
            .iter()
            .chain(resources)
            .map(|(binding, resource)| wgpu::BindGroupEntry {
                binding: *binding,
                resource: resource.clone(),
            })
            .collect();
        let group = self.ctx.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some(label),
            layout: &pipeline.get_bind_group_layout(0),
            entries: &entries,
        });
        dispatch_compute_with(
            &mut self.encoder,
            pipeline,
            &[&group],
            label,
            width,
            height,
            WORKGROUP_SIZE,
        );
    }

    /// A pass of the `Pass` uniform from `src` into `dst`, with the other
    /// bindings it reads.
    fn pass(
        &mut self,
        pipeline: &wgpu::ComputePipeline,
        label: &str,
        pass: Pass,
        src: &wgpu::Texture,
        dst: &wgpu::Texture,
        more: &[(u32, wgpu::BindingResource)],
    ) {
        let uniform = self.ctx.create_uniform_buffer(&pass, label);
        let views = [src.create_view(&Default::default()), dst.create_view(&Default::default())];
        let mut resources = vec![(1, tex(&views[0])), (2, tex(&views[1]))];
        resources.extend(more.iter().cloned());
        self.run(pipeline, label, 0, uniform, &resources, [pass.dst.z, pass.dst.w]);
    }

    /// `cells` of `step` pixels, each the mean of `src`'s pixels in it,
    /// into `dst` at `at`. `src`'s first texel is frame pixel `origin`.
    fn shrink(
        &mut self,
        (src, origin): (&wgpu::Texture, [u32; 2]),
        (dst, at): (&wgpu::Texture, [u32; 2]),
        cells: Region,
        step: u32,
        frame: [u32; 2],
    ) {
        let pass = Pass {
            src: UVec4::new(origin[0], origin[1], 0, 0),
            dst: xywh(cells),
            at: UVec4::new(at[0], at[1], frame[0], frame[1]),
            n: UVec4::new(step, 0, 0, 0),
            ..Pass::default()
        };
        let values = self.values;
        self.pass(&values.shrink, "local_shrink", pass, src, dst, &[]);
    }

    /// One direction of a blur with `taps` over `out` of a `space`-sized
    /// plane, into `dst`'s top-left. `src`'s first texel is `origin`.
    #[allow(clippy::too_many_arguments)]
    fn blur(
        &mut self,
        (src, origin): (&wgpu::Texture, [u32; 2]),
        dst: &wgpu::Texture,
        out: Region,
        space: [u32; 2],
        taps: Taps,
        down: bool,
        buffer: &wgpu::Buffer,
    ) {
        let pass = Pass {
            src: UVec4::new(origin[0], origin[1], 0, 0),
            dst: xywh(out),
            at: UVec4::new(0, 0, space[0], space[1]),
            n: UVec4::new(taps.first, taps.radius, u32::from(down), 0),
            ..Pass::default()
        };
        let more = [(3, buffer.as_entire_binding())];
        let values = self.values;
        self.pass(&values.blur, "local_blur", pass, src, dst, &more);
    }

    /// `light` (its first texel frame pixel `origin`) over `region`
    /// without detail finer than the base's median.
    fn detail_free(
        &mut self,
        base: &DetailFree,
        (light, origin): (&wgpu::Texture, [u32; 2]),
        region: Region,
        frame: [u32; 2],
    ) -> PooledTexture {
        let free = pooled_plane(self.ctx, region.width, region.height, "local_free");
        self.detail_free_into(base, (light, origin), region, frame, &free);
        free
    }

    /// [`Self::detail_free`] into `free`'s top-left.
    fn detail_free_into(
        &mut self,
        base: &DetailFree,
        (light, origin): (&wgpu::Texture, [u32; 2]),
        region: Region,
        frame: [u32; 2],
        free: &wgpu::Texture,
    ) {
        let (ctx, values) = (self.ctx, self.values);
        if base.detail == 0 {
            self.shrink((light, origin), (free, [0, 0]), region, 1, frame);
            return;
        }
        let median = values.median(ctx, base.detail);
        let whole = Region::whole(frame[0], frame[1]);
        let rows = Region { x: region.x, width: region.width, ..region.grown(base.detail, whole) };
        let across = pooled_plane(ctx, rows.width, rows.height, "local_median");
        let place = |src: [u32; 2], dst: Region, n: UVec4| Pass {
            src: UVec4::new(src[0], src[1], 0, 0),
            dst: xywh(dst),
            at: UVec4::new(0, 0, frame[0], frame[1]),
            n,
            more: UVec4::new(origin[0], origin[1], 0, 0),
        };
        let pass = place(origin, rows, UVec4::new(0, base.detail, 0, 0));
        self.pass(&median.rows, "local_median", pass, light, &across, &[]);
        let coarse = base.coarse.as_ref();
        let n = UVec4::new(COARSE_STEP, base.detail, u32::from(coarse.is_some()), 0);
        let views = [
            light.create_view(&Default::default()),
            coarse.unwrap_or(&values.blank).create_view(&Default::default()),
        ];
        let more = [(4, tex(&views[0])), (5, tex(&views[1]))];
        let pass = place([rows.x, rows.y], region, n);
        self.pass(&median.detail_free, "local_detail_free", pass, &across, free, &more);
    }

    fn submit(self) -> wgpu::SubmissionIndex {
        self.ctx.submit(self.encoder)
    }
}

impl DngRenderPipeline {
    /// The whole frame's planes `needs` names, of `source` under
    /// `prepared`'s constants. With `cancel`, until it is canceled, which
    /// is an error: a band's passes on the GPU at a time.
    pub(super) fn build_planes(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        source: Source<'_>,
        needs: Needs,
        cancel: Option<&Cancel>,
    ) -> deptheos_core::Result<LocalPlanes> {
        let frame = source.frame;
        let whole = Region::whole(frame[0], frame[1]);
        // A band is done before the next is recorded, so canceling stops
        // the rest.
        let held = |last: wgpu::SubmissionIndex| -> deptheos_core::Result<()> {
            let Some(cancel) = cancel else { return Ok(()) };
            ctx.wait_for(last)?;
            cancel.check()
        };
        if let Some(cancel) = cancel {
            cancel.check()?;
        }
        let long = frame[0].max(frame[1]) as usize;
        let light = |region| self.log_brightness(ctx, prepared, source, region);
        let small = |step: u32, label| {
            plane_texture(ctx, [frame[0].div_ceil(step), frame[1].div_ceil(step)], label)
        };
        let cells_of = |band: Region, step: u32| Region {
            x: 0,
            y: band.y / step,
            width: frame[0].div_ceil(step),
            height: band.height.div_ceil(step),
        };

        let mut taps = Vec::new();
        let mut keep = |t: Vec<f32>| {
            let at = Taps { first: taps.len() as u32, radius: (t.len() / 2) as u32 };
            taps.extend(t);
            at
        };
        let texture = needs.texture.then(|| {
            let (step, taps) = local_tone::texture_blur(long);
            (step as u32, keep(taps))
        });
        let sharpen = needs.sharpen.map(|sigma| keep(local_tone::gauss_taps(sigma)));
        let taps = if taps.is_empty() { vec![1.0] } else { taps };
        let taps = ctx.create_buffer_with_data(
            "local_taps",
            bytemuck::cast_slice(&taps),
            wgpu::BufferUsages::STORAGE,
        );

        let (base_sigma, detail) = local_tone::base_sizes(long);
        let detail = detail as u32;
        let clarity_sigma = local_tone::clarity_sigma(long);
        let clarity_step = local_tone::guided_step(clarity_sigma) as u32;
        // The coarse median's cells and Clarity's, in one pass over the frame.
        let coarse = (needs.base && detail > 0).then(|| small(COARSE_STEP, "local_coarse"));
        let clarity = needs.clarity.then(|| small(clarity_step, "local_clarity"));
        if coarse.is_some() || clarity.is_some() {
            for band in whole.strips(BAND) {
                let light = light(band);
                let mut passes = Recorder::new(ctx, &self.values);
                for (dst, step) in [(&coarse, COARSE_STEP), (&clarity, clarity_step)] {
                    if let Some(dst) = dst {
                        let cells = cells_of(band, step);
                        passes.shrink(
                            (&light, [band.x, band.y]),
                            (dst, [0, cells.y]),
                            cells,
                            step,
                            frame,
                        );
                    }
                }
                held(passes.submit())?;
            }
        }
        let coarse = coarse.map(|small| self.values.median_of(ctx, &small, detail));
        let clarity = clarity.map(|small| {
            let small = read_plane(ctx, &small);
            coefficients(ctx, &small, clarity_step, clarity_sigma, local_tone::CLARITY_EPS)
        });

        // The base's guided filter is of the log brightness without detail.
        let base = needs.base.then(|| -> deptheos_core::Result<BasePlanes> {
            let step = local_tone::guided_step(base_sigma) as u32;
            let free = DetailFree { detail, coarse };
            let small = small(step, "local_base");
            for band in whole.strips(BAND) {
                let around = band.grown(detail, whole);
                let light = light(around);
                let mut passes = Recorder::new(ctx, &self.values);
                let flat = passes.detail_free(&free, (&light, [around.x, around.y]), band, frame);
                let cells = cells_of(band, step);
                passes.shrink(
                    (&flat, [band.x, band.y]),
                    (&small, [0, cells.y]),
                    cells,
                    step,
                    frame,
                );
                held(passes.submit())?;
            }
            let small = read_plane(ctx, &small);
            let coefficients = coefficients(ctx, &small, step, base_sigma, local_tone::BASE_EPS);
            Ok(BasePlanes { free, coefficients })
        });
        let base = base.transpose()?;
        tracing::debug!("local tone planes: {needs:?} built");
        Ok(LocalPlanes { frame, base, clarity, texture, sharpen, taps })
    }

    /// [`Self::values_into`] a texture of its own, texel (0, 0) the
    /// region's top-left.
    pub(super) fn values(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        planes: &LocalPlanes,
        source: Source<'_>,
        region: Region,
    ) -> PooledTexture {
        let output = values_texture(ctx, region.width, region.height);
        self.values_into(ctx, prepared, planes, source, region, (&output, [0, 0]));
        output
    }

    /// The local tone's values over frame `region` of `source`, into
    /// `output` from its texel `at`: each pixel's base, or its log
    /// brightness without one; then its log brightness less Clarity's
    /// filter, less Texture's blur and less Sharpening's, each 0 without
    /// it.
    pub(super) fn values_into(
        &self,
        ctx: &GpuContext,
        prepared: &PreparedRender,
        planes: &LocalPlanes,
        source: Source<'_>,
        region: Region,
        (output, at): (&wgpu::Texture, [u32; 2]),
    ) {
        let frame = planes.frame;
        let whole = Region::whole(frame[0], frame[1]);
        let around = planes.source_region(region);
        // Texture's blur is of cells: those the region's enlargement
        // reads, and those their blur reads.
        let texture = planes.texture.map(|(step, taps)| {
            let space = [frame[0].div_ceil(step), frame[1].div_ceil(step)];
            let read = enlarged_cells(region, step, frame);
            let blurred = read.grown(taps.radius, Region::whole(space[0], space[1]));
            (step, taps, space, read, blurred)
        });
        let light = self.log_brightness(ctx, prepared, source, around);
        let light_at = [around.x, around.y];
        let mut passes = Recorder::new(ctx, &self.values);

        let free = planes
            .base
            .as_ref()
            .map(|base| passes.detail_free(&base.free, (&light, light_at), region, frame));
        let blurred = texture.map(|(step, taps, space, read, blurred)| {
            let cells = pooled_plane(ctx, blurred.width, blurred.height, "local_cells");
            passes.shrink((&light, light_at), (&cells, [0, 0]), blurred, step, frame);
            let rows = Region { x: read.x, width: read.width, ..blurred };
            let across = pooled_plane(ctx, rows.width, rows.height, "local_cells_across");
            let from = (&*cells, [blurred.x, blurred.y]);
            passes.blur(from, &across, rows, space, taps, false, &planes.taps);
            let out = pooled_plane(ctx, read.width, read.height, "local_cells_blurred");
            let from = (&*across, [rows.x, rows.y]);
            passes.blur(from, &out, read, space, taps, true, &planes.taps);
            (out, cells, across)
        });
        let sharpened = planes.sharpen.map(|taps| {
            let rows =
                Region { x: region.x, width: region.width, ..region.grown(taps.radius, whole) };
            let across = pooled_plane(ctx, rows.width, rows.height, "local_sharpen_across");
            passes.blur((&light, light_at), &across, rows, frame, taps, false, &planes.taps);
            let out = pooled_plane(ctx, region.width, region.height, "local_sharpen");
            let from = (&*across, [rows.x, rows.y]);
            passes.blur(from, &out, region, frame, taps, true, &planes.taps);
            (out, across)
        });

        let terms = u32::from(planes.base.is_some())
            | u32::from(planes.clarity.is_some()) << 1
            | u32::from(texture.is_some()) << 2
            | u32::from(planes.sharpen.is_some()) << 3;
        let cells_at = texture.map_or([0, 0], |(.., read, _)| [read.x, read.y]);
        let step_of = |c: Option<&Cells>| c.map_or(1, |c| c.step);
        let finish = Finish {
            rect: xywh(region),
            frame: UVec4::new(frame[0], frame[1], terms, 0),
            origins: UVec4::new(light_at[0], light_at[1], cells_at[0], cells_at[1]),
            steps: UVec4::new(
                step_of(planes.base.as_ref().map(|b| &b.coefficients)),
                step_of(planes.clarity.as_ref()),
                texture.map_or(1, |(step, ..)| step),
                0,
            ),
            at: UVec4::new(at[0], at[1], 0, 0),
        };
        let blank = &self.values.blank;
        let view = |t: Option<&wgpu::Texture>| t.unwrap_or(blank).create_view(&Default::default());
        let views = [
            view(Some(&light)),
            view(free.as_deref()),
            view(planes.base.as_ref().map(|b| &b.coefficients.texture)),
            view(planes.clarity.as_ref().map(|c| &c.texture)),
            view(blurred.as_ref().map(|(out, ..)| &**out)),
            view(sharpened.as_ref().map(|(out, _)| &**out)),
            view(Some(output)),
        ];
        let resources: Vec<_> = (11..).zip(views.iter().map(tex)).collect();
        let uniform = ctx.create_uniform_buffer(&finish, "local_finish");
        let size = [region.width, region.height];
        passes.run(&self.values.finish, "local_finish", 10, uniform, &resources, size);
        passes.submit();
    }

    /// `values`, the local tone's over frame `strip`, added to `grid`.
    pub(super) fn gather(
        &self,
        ctx: &GpuContext,
        grid: &GridPlanes,
        strip: Region,
        values: &wgpu::Texture,
    ) {
        let step = grid.step();
        // A cell more on each side than the strip can touch adds nothing.
        let span = |start: u32, len: u32, step: f32, cells: u32| {
            let first = ((start as f32 / step) as u32).saturating_sub(1);
            let end = (((start + len) as f32 / step).ceil() as u32 + 1).min(cells);
            (first, end.saturating_sub(first))
        };
        let (x, width) = span(strip.x, strip.width, step[0], grid.size[0]);
        let (y, height) = span(strip.y, strip.height, step[1], grid.size[1]);
        let uniform = grid.uniform(ctx, strip, Region { x, y, width, height });
        let view = values.create_view(&Default::default());
        let resources = [(21, tex(&view)), (22, grid.sums.as_entire_binding())];
        let mut passes = Recorder::new(ctx, &self.values);
        passes.run(&self.values.gather, "local_gather", 20, uniform, &resources, [width, height]);
        passes.submit();
    }

    /// `grid`'s means, as a texture [`Self::draw_reading`] takes.
    pub fn grid_texture(&self, ctx: &GpuContext, grid: &GridPlanes) -> wgpu::Texture {
        let [width, height] = grid.size;
        let texture = ctx.create_texture(
            width,
            height,
            wgpu::TextureFormat::Rgba32Float,
            wgpu::TextureUsages::STORAGE_BINDING | wgpu::TextureUsages::TEXTURE_BINDING,
            "grid_planes",
        );
        let none = Region { x: 0, y: 0, width: 0, height: 0 };
        let uniform = grid.uniform(ctx, none, none);
        let view = texture.create_view(&Default::default());
        let resources = [(22, grid.sums.as_entire_binding()), (23, tex(&view))];
        let mut passes = Recorder::new(ctx, &self.values);
        passes.run(&self.values.means, "local_grid", 20, uniform, &resources, grid.size);
        passes.submit();
        texture
    }
}

/// The local tone's values of a whole frame, each texel of a smaller
/// `size` grid the mean of the frame's values it covers, edge pixels
/// weighted by how much of them it covers, as the reduced copy is made: what
/// a reduced draw reads, so it takes the planes of the full-size pixels
/// (ADR-138).
pub struct GridPlanes {
    frame: [u32; 2],
    size: [u32; 2],
    /// Each cell's sum, four values a cell.
    sums: wgpu::Buffer,
}

impl GridPlanes {
    /// An empty grid of `size` for a `frame`-sized picture.
    pub fn new(ctx: &GpuContext, frame: [u32; 2], size: [u32; 2]) -> Self {
        let bytes = 16 * u64::from(size[0]) * u64::from(size[1]);
        let sums = ctx.create_storage_buffer("grid_sums", bytes, wgpu::BufferUsages::empty());
        Self { frame, size, sums }
    }

    pub fn size(&self) -> [u32; 2] {
        self.size
    }

    /// The frame's pixels a cell covers, across and down.
    fn step(&self) -> [f32; 2] {
        [0, 1].map(|i| self.frame[i] as f32 / self.size[i] as f32)
    }

    fn uniform(&self, ctx: &GpuContext, strip: Region, cells: Region) -> wgpu::Buffer {
        let step = self.step();
        let gather = Gather {
            strip: xywh(strip),
            cells: xywh(cells),
            grid: UVec4::new(self.size[0], self.size[1], 0, 0),
            pixels: Vec4::new(step[0], step[1], 0.0, 0.0),
        };
        ctx.create_uniform_buffer(&gather, "local_gather")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Each network's middle place ends with the median, ties and all.
    #[test]
    fn a_network_leaves_the_median_in_the_middle() {
        for n in (1..=49).step_by(2) {
            let network = median_network(n);
            for seed in 0..40u32 {
                let hash = |k: usize| (k as u32 + 1).wrapping_mul(2_654_435_761 + seed * 97) >> 7;
                let mut v: Vec<u32> = (0..n).map(|k| hash(k) % (2 + seed)).collect();
                let mut sorted = v.clone();
                sorted.sort_unstable();
                for &([i, j], _) in &network {
                    (v[i], v[j]) = (v[i].min(v[j]), v[i].max(v[j]));
                }
                assert_eq!(v[n / 2], sorted[n / 2], "{n} values, seed {seed}");
            }
        }
        // 25 values take far fewer than the 300 pairs.
        assert!(median_network(25).len() < 140, "{}", median_network(25).len());
    }

    #[test]
    fn the_uniforms_match_their_wgsl() {
        let wgsl = [COMMON, include_str!("values.wgsl")].concat();
        let names = ["Pass", "Finish", "Gather"];
        deptheos_gpu::wgsl_mirror::assert_mirrors(include_str!("values.rs"), &wgsl, &names);
    }

    /// The passes' median of a plane is the CPU's, value for value, at
    /// the least radius, a 45 MP picture's and the largest.
    #[test]
    fn the_median_passes_give_the_cpus_median() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let values = Values::new(&ctx);
        let (w, h) = (150usize, 110usize);
        let pattern = |w: usize, h: usize| {
            let data = (0..w * h)
                .map(|i| {
                    let (x, y) = (i % w, i / w);
                    let hash = (x.wrapping_mul(73_856_093) ^ y.wrapping_mul(19_349_663)) % 1000;
                    (if (x / 17 + y / 13) % 3 == 0 { -3.0 } else { 0.5 }) + hash as f32 / 500.0
                })
                .collect();
            Plane { width: w, height: h, data }
        };
        let plane = pattern(w, h);
        let light = upload(&ctx, [w, h], 1, &plane.data, "median_test");
        let frame = [w as u32, h as u32];
        for detail in [1, 12, local_tone::BASE_DETAIL_MAX as u32] {
            let base = DetailFree { detail, coarse: None };
            let mut passes = Recorder::new(&ctx, &values);
            let whole = Region::whole(frame[0], frame[1]);
            let free = passes.detail_free(&base, (&light, [0, 0]), whole, frame);
            passes.submit();
            let made = read_plane(&ctx, &free);
            assert!(made == local_tone::median(&plane, detail as usize), "radius {detail}");
        }
        // A 45 MP picture's coarse plane, as `build_planes` takes its median.
        let step = COARSE_STEP as usize;
        let plane = pattern(8256usize.div_ceil(step), 5504usize.div_ceil(step));
        let coarse = upload(&ctx, [plane.width, plane.height], 1, &plane.data, "median_test");
        let detail = local_tone::base_sizes(8256).1;
        let made = read_plane(&ctx, &values.median_of(&ctx, &coarse, detail as u32));
        assert!(made == local_tone::median(&plane, detail), "the coarse plane");
        ctx.check().unwrap();
    }

    #[test]
    fn an_enlargement_reads_the_cells_around_its_pixels() {
        // Pixel 0 of cells of 4 is before the first cell's center.
        assert_eq!(enlarged_span(0, 1, 4, 10), (0, 2));
        // Pixels 2 to 5 lie between the centers of cells 0 and 1.
        assert_eq!(enlarged_span(2, 4, 4, 10), (0, 2));
        assert_eq!(enlarged_span(6, 1, 4, 10), (1, 2));
        assert_eq!(enlarged_span(38, 2, 4, 10), (9, 1));
        // Cells of one pixel are the pixels.
        assert_eq!(enlarged_span(5, 3, 1, 10), (5, 4));
    }
}

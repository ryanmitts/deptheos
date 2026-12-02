//! Clipping found on the GPU over a drawn picture, without reading the
//! picture back: how many pixels of a window show each channel at 8-bit 0
//! or 255, and which pixels they are. Both use one test, `clip.wgsl`'s
//! `ends`.

use deptheos_gpu::GpuContext;
use deptheos_gpu::gpu_utils::{
    WORKGROUP_SIZE, create_bind_group, create_compute_pipeline, dispatch_compute_with,
    download_buffer, tex,
};

use super::{Region, TILE};

pub(super) struct Clip {
    count: wgpu::ComputePipeline,
    mark: wgpu::ComputePipeline,
}

impl Clip {
    pub(super) fn new(ctx: &GpuContext) -> Self {
        let module = ctx.create_shader_module_composed(include_str!("clip.wgsl"), "clip", &[]);
        let pipeline = |entry| create_compute_pipeline(&ctx.device, &module, entry);
        Self { count: pipeline("clip"), mark: pipeline("mark") }
    }
}

/// Pixels of a window at 8-bit 0 (`shadows`) and 255 (`highlights`), per
/// channel, red first.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Clipped {
    pub shadows: [u32; 3],
    pub highlights: [u32; 3],
}

/// Clipping counted on the GPU and not yet read back: every window
/// [`super::DngRenderPipeline::clip_into`] added.
pub struct ClipCounts(wgpu::Buffer);

impl ClipCounts {
    pub fn new(ctx: &GpuContext) -> Self {
        let counts = ctx.create_storage_buffer(
            "clip_counts",
            6 * 4,
            wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
        );
        ctx.write_buffer(&counts, &[0; 24]);
        Self(counts)
    }

    /// Wait for the GPU to count them.
    pub fn read(&self, ctx: &GpuContext) -> deptheos_gpu::Result<Clipped> {
        let bytes = download_buffer(ctx, &self.0, 24)?;
        let n = |i: usize| u32::from_le_bytes(bytes[4 * i..][..4].try_into().expect("4 bytes"));
        Ok(Clipped { shadows: [n(0), n(1), n(2)], highlights: [n(3), n(4), n(5)] })
    }
}

/// Clipped pixels found on the GPU and not yet read back: the bits of a
/// `width`×`height` window, every part
/// [`super::DngRenderPipeline::mark_into`] put, none elsewhere. As large
/// as its [`ClipBits`], so a picture's are found a band at a time.
pub struct ClipMarks {
    width: u32,
    height: u32,
    words: wgpu::Buffer,
}

impl ClipMarks {
    pub fn new(ctx: &GpuContext, width: u32, height: u32) -> Self {
        let bytes = ClipBits::bytes(width, height).max(4);
        let words = ctx.create_storage_buffer("clip_marks", bytes, wgpu::BufferUsages::COPY_SRC);
        Self { width, height, words }
    }

    /// Wait for the GPU to find them.
    pub fn read(&self, ctx: &GpuContext) -> deptheos_gpu::Result<ClipBits> {
        let (width, height) = (self.width, self.height);
        let words = match ClipBits::bytes(width, height) {
            0 => Vec::new(),
            bytes => {
                let bytes = download_buffer(ctx, &self.words, bytes)?;
                bytes.as_chunks::<4>().0.iter().map(|b| u32::from_le_bytes(*b)).collect()
            }
        };
        Ok(ClipBits { width, height, words })
    }
}

/// What [`ClipBits`] holds of each pixel.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ClipTest {
    /// [`ClipBits::HIGHLIGHT`] and [`ClipBits::SHADOW`], each from any
    /// channel.
    Either,
    /// A bit for each channel at 8-bit 0, red lowest.
    Shadows,
    /// A bit for each channel at 8-bit 255, red lowest.
    Highlights,
}

/// Which pixels of a window are clipped: four bits each, as its
/// [`ClipTest`] says.
pub struct ClipBits {
    width: u32,
    height: u32,
    /// Rows of whole words, eight pixels each, the first lowest.
    words: Vec<u32>,
}

impl ClipBits {
    pub const HIGHLIGHT: u8 = 1;
    pub const SHADOW: u8 = 2;

    /// The bits `f` gives each pixel.
    pub fn from_fn(width: u32, height: u32, f: impl Fn(u32, u32) -> u8) -> Self {
        let stride = width.div_ceil(8);
        let mut words = vec![0; stride as usize * height as usize];
        for y in 0..height {
            for x in 0..width {
                let word = &mut words[(y * stride + x / 8) as usize];
                *word |= u32::from(f(x, y) & 15) << (4 * (x % 8));
            }
        }
        Self { width, height, words }
    }

    /// No pixel of a `width`×`height` window marked.
    pub fn none(width: u32, height: u32) -> Self {
        Self { width, height, words: vec![0; (width.div_ceil(8) * height) as usize] }
    }

    /// Put `part`, the bits of the pixels from (`x`, `y`), in these. `x` is
    /// a multiple of eight, and `part` ends at one or at the right edge.
    pub fn put(&mut self, [x, y]: [u32; 2], part: &Self) {
        let right = x + part.width;
        assert!(x.is_multiple_of(8) && (right.is_multiple_of(8) || right == self.width));
        let (stride, from) = (self.width.div_ceil(8) as usize, (x / 8) as usize);
        for row in 0..part.height {
            let words = part.row(row);
            let at = (y + row) as usize * stride + from;
            self.words[at..][..words.len()].copy_from_slice(words);
        }
    }

    pub fn width(&self) -> u32 {
        self.width
    }

    pub fn height(&self) -> u32 {
        self.height
    }

    /// The memory a `width`×`height` window's bits take.
    pub fn bytes(width: u32, height: u32) -> u64 {
        u64::from(width.div_ceil(8)) * 4 * u64::from(height)
    }

    fn row(&self, y: u32) -> &[u32] {
        let stride = self.width.div_ceil(8) as usize;
        &self.words[y as usize * stride..][..stride]
    }

    /// The bits of the pixel at (`x`, `y`).
    pub fn at(&self, x: u32, y: u32) -> u8 {
        (self.row(y)[x as usize / 8] >> (4 * (x % 8)) & 15) as u8
    }

    /// Each pixel with a bit set among the `width` of row `y` from `x`:
    /// its place among them and its bits.
    pub fn marked(&self, y: u32, x: u32, width: u32, mut f: impl FnMut(u32, u8)) {
        let end = x + width;
        let row = self.row(y);
        for w in x / 8..end.div_ceil(8) {
            let mut word = row[w as usize];
            while word != 0 {
                let i = word.trailing_zeros() / 4;
                let at = w * 8 + i;
                if (x..end).contains(&at) {
                    f(at - x, (word >> (4 * i) & 15) as u8);
                }
                word &= !(15 << (4 * i));
            }
        }
    }
}

fn words(values: [u32; 4]) -> Vec<u8> {
    values.iter().flat_map(|v| v.to_le_bytes()).collect()
}

impl super::DngRenderPipeline {
    /// Which pixels of `window` of `picture`, a drawn output in display
    /// values, are clipped, as `test` says; [`Self::clipped`] counts the
    /// same ones. Found and read back a band of rows at a time.
    pub fn clip_bits(
        &self,
        ctx: &GpuContext,
        picture: &wgpu::Texture,
        window: Region,
        test: ClipTest,
    ) -> deptheos_gpu::Result<ClipBits> {
        let mut found = ClipBits::none(window.width, window.height);
        for top in (0..window.height).step_by(TILE as usize) {
            let rows =
                Region { y: window.y + top, height: TILE.min(window.height - top), ..window };
            let marks = ClipMarks::new(ctx, rows.width, rows.height);
            self.mark_into(ctx, picture, rows, test, &marks, [0, 0]);
            found.put([0, top], &marks.read(ctx)?);
        }
        Ok(found)
    }

    /// Submit a search of `window` of `picture`, a drawn output in display
    /// values, for the pixels `test` says are clipped, their bits put in
    /// `marks` from (`x`, `y`). The picture may be drawn over then. `x` is
    /// a multiple of eight, and the window ends at one or at the marks'
    /// right edge, as [`ClipBits::put`] takes a part.
    pub fn mark_into(
        &self,
        ctx: &GpuContext,
        picture: &wgpu::Texture,
        window: Region,
        test: ClipTest,
        marks: &ClipMarks,
        [x, y]: [u32; 2],
    ) {
        let right = x + window.width;
        assert!(x.is_multiple_of(8) && (right.is_multiple_of(8) || right == marks.width));
        assert!(right <= marks.width && y + window.height <= marks.height);
        if window.width == 0 || window.height == 0 {
            return;
        }
        let kind = match test {
            ClipTest::Either => 0,
            ClipTest::Shadows => 1,
            ClipTest::Highlights => 2,
        };
        let stride = marks.width.div_ceil(8);
        let uniform = wgpu::BufferUsages::UNIFORM;
        let place = words([kind, y * stride + x / 8, stride, 0]);
        let place = ctx.create_buffer_with_data("clip_kind", &place, uniform);
        let area = words([window.x, window.y, window.width, window.height]);
        let area = ctx.create_buffer_with_data("clip_window", &area, uniform);
        let view = picture.create_view(&Default::default());
        let group = create_bind_group(
            &ctx.device,
            &self.clip.mark,
            0,
            "clip_mark",
            &[
                tex(&view),
                marks.words.as_entire_binding(),
                area.as_entire_binding(),
                place.as_entire_binding(),
            ],
        );
        let mut encoder = ctx.encoder("clip_mark");
        dispatch_compute_with(
            &mut encoder,
            &self.clip.mark,
            &[&group],
            "clip_mark",
            window.width.div_ceil(8),
            window.height,
            WORKGROUP_SIZE,
        );
        ctx.submit(encoder);
    }

    /// The clipping of `window` of `picture`, a drawn output in display
    /// values.
    pub fn clipped(
        &self,
        ctx: &GpuContext,
        picture: &wgpu::Texture,
        window: Region,
    ) -> deptheos_gpu::Result<Clipped> {
        let counts = ClipCounts::new(ctx);
        self.clip_into(ctx, picture, window, &counts);
        counts.read(ctx)
    }

    /// Submit a count of `window` of `picture`, a drawn output in display
    /// values, added to `counts`. The picture may be drawn over then.
    pub fn clip_into(
        &self,
        ctx: &GpuContext,
        picture: &wgpu::Texture,
        window: Region,
        counts: &ClipCounts,
    ) {
        let area = ctx.create_buffer_with_data(
            "clip_window",
            &words([window.x, window.y, window.width, window.height]),
            wgpu::BufferUsages::UNIFORM,
        );
        let view = picture.create_view(&Default::default());
        let group = create_bind_group(
            &ctx.device,
            &self.clip.count,
            0,
            "clip",
            &[tex(&view), counts.0.as_entire_binding(), area.as_entire_binding()],
        );
        let mut encoder = ctx.encoder("clip");
        dispatch_compute_with(
            &mut encoder,
            &self.clip.count,
            &[&group],
            "clip",
            window.width,
            window.height,
            WORKGROUP_SIZE,
        );
        ctx.submit(encoder);
    }
}

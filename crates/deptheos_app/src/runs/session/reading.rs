//! How a run reads its frames: how many ahead, checked against the stack's
//! memory budget before any decode, and what the app has left as they feed.

use std::ops::RangeInclusive;
use std::path::Path;

use deptheos_core::pyramid::PyramidStacker;
use deptheos_core::{CoreError, FrameDepth, StagingPool, io};
use deptheos_gpu::{GpuContext, GpuError, MemoryBudget, MemoryPool, StagedFrames};

use super::{SessionOptions, StackingSession};
use crate::RawBackend;
use crate::Result;
use crate::runs::stacker::Stacker;

impl SessionOptions {
    /// Decoded bytes of standard images the prefetch window keeps in flight
    /// (`deptheos_core::io::FramePrefetcher`), also the decode parallelism.
    /// Past this, frames compete for memory bandwidth: on 16 cores 45 MP
    /// JPEGs are fastest at 8–12 in flight, 16-bit TIFFs at about 4.
    pub const PREFETCH_BYTES: u64 = 1200 << 20;
    /// The frames ahead for DNG sources: the SDK decode is multi-threaded,
    /// and 1 stacks about twice as fast as 2, with up to 2 GB less peak
    /// memory.
    pub(crate) const PREFETCH_DNG: usize = 1;
    /// LibRaw frames ahead: one per 8 hardware threads. Each decode holds
    /// ≈ 0.6 GB at 44 MP and is partly parallel itself: a second gains
    /// nothing on 10 threads, three or four are a quarter faster on 32.
    pub(crate) const PREFETCH_RAW_MAX: usize = 4;

    /// The most frames the source type decodes at once: the frames ahead
    /// it chooses, from `first`'s `header` ([`io::header_info`]) and
    /// `budget` bytes for standard images ([`Self::PREFETCH_BYTES`] by
    /// default), and the frame being waited for. A conversion decodes as
    /// DNG. A run may decode fewer ([`ReadAhead`]).
    fn decodes(first: &Path, header: io::Header, budget: u64, backend: RawBackend) -> usize {
        let threads = std::thread::available_parallelism().map_or(4, |n| n.get());
        let ahead = if io::is_dng(first) || backend.converts(first) {
            Self::PREFETCH_DNG
        } else if io::is_raw_file(first) {
            // Apple's decoder too: a RAW decode's working memory is several
            // frames.
            (threads / 8).clamp(1, Self::PREFETCH_RAW_MAX)
        } else {
            let pixels = u64::from(header.width) * u64::from(header.height);
            let frame = header.depth.rgb_bytes(pixels);
            let by_bytes = (budget / frame.max(1)) as usize;
            // At most half the hardware threads: on 18 threads, 8 in flight
            // beat 6 by 7–9% for 0.8 GB more peak memory.
            by_bytes.clamp(2, (threads / 2).max(2))
        };
        ahead + 1
    }
}

impl StackingSession {
    /// How this run reads its frames, decided before the first decode: the
    /// frames' depth and color space ([`Self::plan_frames`]) and the most
    /// decodes at once, up to [`SessionOptions::decodes`], that the stack
    /// fits beside, or a refusal. A phone decodes one at a time, or two
    /// when asked and they fit (ADR-116).
    /// The budget is read once, here, and every later check uses it. With
    /// no header, checked once a frame says its size ([`Self::ensure_fits`]).
    pub(super) fn reading(&self, first: &Path) -> Result<Reading> {
        // Free what was let go before the stack once the GPU is done with it.
        self.ctx.wait_all().map_err(CoreError::from)?;
        let budget = crate::engine::memory::stack_budget(&self.ctx);
        self.ctx.log_memory("before the stack", budget);
        crate::engine::memory::log("before the stack");
        let (depth, space) = self.plan_frames()?;
        let header = match &self.files {
            Some(_) => None,
            None => io::header_info(first, self.options.raw_backend.camera_raw()),
        };
        let phone = budget.is_some_and(|b| b.pool == MemoryPool::Shared);
        let ahead = match header {
            Some(header) => {
                let chosen = match phone {
                    true if self.options.two_decodes_on_a_phone => ReadAhead::PHONE_MOST,
                    true => ReadAhead::FEWEST,
                    false => SessionOptions::decodes(
                        first,
                        header,
                        self.options.prefetch_bytes,
                        self.options.raw_backend,
                    ),
                };
                let frame = FrameShape::new(header.width, header.height, depth);
                let decodes = self.fit(budget, ReadAhead::FEWEST.min(chosen)..=chosen, frame)?;
                if decodes < chosen {
                    tracing::info!(
                        "read-ahead: {decodes} decodes at once, not {chosen}: the stack doesn't fit in memory beside {chosen}"
                    );
                }
                ReadAhead::Sized { decodes, frame }
            }
            None => ReadAhead::Unsized {
                decodes: if phone { ReadAhead::FEWEST } else { ReadAhead::UNSIZED },
            },
        };
        tracing::debug!("read-ahead: {ahead:?}");
        Ok(Reading {
            ahead,
            staging: StagingPool::new(ReadAhead::staged(ahead.decodes())),
            budget,
            depth,
            space,
            headroom: Headroom::for_budget(budget),
        })
    }

    /// The frames planned from their headers (ADR-132): the first readable
    /// frame's color space, and the deepest frame, which sizes the stacker's
    /// source. An unstackable frame (CMYK, Lab, HDR, a TIFF layout) stops
    /// the stack here, by name. An unreadable header, camera RAW and DNG
    /// count as 16-bit.
    fn plan_frames(&self) -> Result<(FrameDepth, io::StackSpace)> {
        if self.files.is_some() {
            return Ok((FrameDepth::Sixteen, io::StackSpace::default()));
        }
        let raw = self.options.raw_backend.camera_raw();
        let mut space = None;
        let mut deep = false;
        // A replay plans from the frames it reads ([`Self::to_read`]).
        for path in &self.to_read(&self.paths) {
            // Camera RAW is always 16-bit: later headers say nothing new.
            if io::is_raw_file(path) && (space.is_some() || io::is_raw_source(path, raw)) {
                deep = true;
                continue;
            }
            let header = match io::standard_header(path, raw) {
                Ok(Some(header)) => header,
                Ok(None) => {
                    deep = true;
                    continue;
                }
                Err(e @ CoreError::Refused { .. }) => return Err(e.into()),
                Err(e) => {
                    tracing::debug!("{}: no header to plan from ({e})", path.display());
                    deep = true;
                    continue;
                }
            };
            if space.is_none() {
                let first = io::StackSpace::of(path, &header)?;
                tracing::debug!("the stack's color space: {:?}", first.profile());
                space = Some(first);
            }
            let into = io::Target::Stack(space.as_ref().expect("set above"));
            match io::input_header(path, &header, into) {
                Ok(header) => deep |= header.depth == FrameDepth::Sixteen,
                Err(e @ CoreError::Refused { .. }) => return Err(e.into()),
                Err(e) => {
                    tracing::debug!("{}: can't be planned ({e})", path.display());
                    deep = true;
                }
            }
        }
        let depth = if deep { FrameDepth::Sixteen } else { FrameDepth::Eight };
        tracing::debug!("frames' depth: {depth:?}");
        Ok((depth, space.unwrap_or_default()))
    }

    /// Refuse a stack of frames like `frame` that doesn't fit `reading`'s
    /// budget, before allocating, rather than run out partway (on iOS, the
    /// system ends the app). For a shape not checked yet: no header, a
    /// reversed restart, or a reference unlike its header. The decodes at
    /// once stay.
    pub(super) fn ensure_fits(&self, reading: &mut Reading, frame: FrameShape) -> Result<()> {
        let decodes = match reading.ahead {
            ReadAhead::Sized { frame: checked, .. } if checked == frame => return Ok(()),
            ahead => ahead.decodes(),
        };
        self.fit(reading.budget, decodes..=decodes, frame)?;
        let next = ReadAhead::Sized { decodes, frame };
        tracing::debug!("read-ahead: {:?} → {next:?}", reading.ahead);
        reading.ahead = next;
        Ok(())
    }

    /// The most decodes at once in `windows` that fit `budget`
    /// ([`window_that_fits`], [`Self::memory_need`]), logged; refused when
    /// none fits.
    fn fit(
        &self,
        budget: Option<MemoryBudget>,
        windows: RangeInclusive<usize>,
        frame: FrameShape,
    ) -> Result<usize> {
        let FrameShape { width, height, .. } = frame;
        let mut tried = (0, MemoryNeed::default());
        let fitted = window_that_fits(windows, |window| {
            let need = self.memory_need(budget.map(|b| b.pool), window, frame);
            tried = (window, need);
            budget.map_or(Ok(()), |b| b.check(need.total(), width, height))
        });
        let (window, need) = tried;
        need.log(frame, window, budget);
        fitted.map_err(|e| CoreError::from(e).into())
    }

    /// A stack's peak need with `decodes` at once: the stacker's peak and
    /// the frame-size staging and upload buffers. With
    /// [`MemoryPool::Shared`], also the CPU's frames: each decode what its
    /// decoder holds at its peak ([`io::decode_bytes`], the most of any
    /// frame's), and, when aligning, their preparations and the reference.
    /// Pass 1 bounds pass 2.
    ///
    /// Completing the stack holds less (`deptheos_core/tests/gpu_memory.rs`).
    fn memory_need(
        &self,
        pool: Option<MemoryPool>,
        decodes: usize,
        frame: FrameShape,
    ) -> MemoryNeed {
        let FrameShape { width, height, depth, frame_bytes } = frame;
        // As the staging pool is sized, plus the upload buffer.
        let upload = match self.ctx.staged_frames() {
            StagedFrames::Copied => 1,
            StagedFrames::InPlace => 0,
        };
        let frames = (ReadAhead::staged(decodes) as u64 + upload) * frame_bytes;
        let host = match pool {
            Some(MemoryPool::Shared) => {
                let raw = self.options.raw_backend.camera_raw();
                let pixels = u64::from(width) * u64::from(height);
                let decode = self
                    .paths
                    .iter()
                    .map(|path| io::decode_bytes(path, raw, depth, pixels))
                    .max()
                    .unwrap_or_default();
                let prepared = self.new_aligner().map_or(0, |a| a.preparer().bytes(width, height));
                let decoding = decodes as u64;
                decoding * decode + (decoding + 1) * prepared
            }
            Some(MemoryPool::Gpu) | None => 0,
        };
        let mut gpu = Stacker::gpu_bytes(&self.ctx, self.config, width, height, depth);
        if self.takes_snapshots {
            let packs = self.common.packer.is_some();
            gpu += PyramidStacker::snapshot_bytes(width, height, packs);
        }
        MemoryNeed { gpu, frames, host }
    }
}

/// The most decodes at once in `windows` that `check` passes, or its error
/// at the fewest: the count only sets speed.
fn window_that_fits<E>(
    windows: RangeInclusive<usize>,
    mut check: impl FnMut(usize) -> std::result::Result<(), E>,
) -> std::result::Result<usize, E> {
    let (fewest, mut window) = (*windows.start(), *windows.end().max(windows.start()));
    loop {
        match check(window) {
            Ok(()) => return Ok(window),
            Err(e) if window <= fewest => return Err(e),
            Err(_) => window -= 1,
        }
    }
}

/// How many frames a run decodes at once, owned by its [`Reading`]: set by
/// [`StackingSession::reading`], changed only by
/// [`StackingSession::ensure_fits`], and kept by both passes and the
/// restart. It changes only the speed.
///
/// `Unsized` → `Sized` once a frame says its size, as many at once.
/// `Sized` → `Sized` for another shape, as many at once. A stack that doesn't
/// fit is refused. Transitions are logged at debug.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum ReadAhead {
    /// No header to size by yet: `decodes` at once, a phone's one.
    Unsized { decodes: usize },
    /// Checked for `frame`'s shape: the most decodes at once that fit.
    Sized { decodes: usize, frame: FrameShape },
}

impl ReadAhead {
    /// The fewest decodes at once, and a phone's: the next frame decodes
    /// while the GPU works on the last.
    const FEWEST: usize = 1;
    /// A phone's decodes at once when two are asked for and fit.
    const PHONE_MOST: usize = 2;
    /// The desktop's decodes at once for a stack not sized yet.
    const UNSIZED: usize = 2;

    /// The frames decoding at once, as the prefetcher is told
    /// (`deptheos_core::io::FramePrefetcher`).
    pub(super) fn decodes(self) -> usize {
        match self {
            Self::Unsized { decodes } | Self::Sized { decodes, .. } => decodes,
        }
    }

    /// The frames loaded ahead while one is fed, which share the cores.
    pub(super) fn ahead(self) -> usize {
        (self.decodes() - 1).max(1)
    }

    /// The staging buffers `decodes` at once take: the frames ahead, the
    /// one being fed and one the GPU is still reading. A single decode
    /// ends long after the GPU is done with the frame before the last, so
    /// it waits for that buffer if it must.
    fn staged(decodes: usize) -> usize {
        match decodes {
            1 => 2,
            _ => decodes + 1,
        }
    }
}

/// How a run reads its frames ([`StackingSession::reading`]).
pub(super) struct Reading {
    pub(super) ahead: ReadAhead,
    /// Staging buffers for the window, shared by both passes' prefetchers.
    pub(super) staging: StagingPool,
    /// What the stack may use, read once before the first decode.
    budget: Option<MemoryBudget>,
    /// The deepest frame's depth, which the stacker is sized for
    /// ([`StackingSession::plan_frames`]).
    pub(super) depth: FrameDepth,
    /// The color space standard images are converted into.
    pub(super) space: io::StackSpace,
    /// What the app has left, watched as frames are fed.
    pub(super) headroom: Headroom,
}

/// What the app has left before the system ends it, read before each frame
/// with [`MemoryPool::Shared`] (a phone): the estimate's safety net
/// (ADR-116). A reading under the floor plus the largest fall from one
/// frame to the next so far waits for the GPU and reads again; still
/// under, the stack stops with [`GpuError::LowMemory`]. The fall over a
/// pass's first frame isn't counted: the stacker's memory, which the plan
/// counts, lands with that frame's work.
///
/// Lifecycle: `Off` with no limit to watch; otherwise `Watching` from the
/// first reading, each reading updating its last and its largest fall
/// (logged at debug), its last forgotten at each pass ([`Self::new_pass`]),
/// until a stop.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Headroom {
    /// No limit to watch: a budget of the GPU's alone, or none.
    Off,
    /// The last reading, and the most one frame has taken.
    Watching { last: Last, fall: u64 },
}

/// A pass's last reading of what is left.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Last {
    /// None yet this pass.
    Unread,
    /// Before the pass's first frame: the fall from it isn't a frame's.
    First(u64),
    /// Before a later frame.
    Later(u64),
}

impl Headroom {
    fn for_budget(budget: Option<MemoryBudget>) -> Self {
        match budget.map(|b| b.pool) {
            Some(MemoryPool::Shared) => Self::Watching { last: Last::Unread, fall: 0 },
            Some(MemoryPool::Gpu) | None => Self::Off,
        }
    }

    /// A pass begins: its first frame's fall isn't counted either.
    pub(super) fn new_pass(&mut self) {
        if let Self::Watching { last, .. } = self {
            *last = Last::Unread;
        }
    }

    /// Take a reading of `left` bytes; whether it leaves less than the
    /// floor plus the largest fall.
    fn low(&mut self, left: u64) -> bool {
        let Self::Watching { last, fall } = self else { return false };
        *last = match *last {
            Last::Unread => Last::First(left),
            Last::First(_) => Last::Later(left),
            Last::Later(before) => {
                let drop = before.saturating_sub(left);
                if drop > *fall {
                    tracing::debug!("headroom: largest fall {} MB", drop >> 20);
                    *fall = drop;
                }
                Last::Later(left)
            }
        };
        left < crate::engine::memory::FLOOR + *fall
    }

    /// Read what is left; when low, again once the GPU's work is done and
    /// what it let go is freed.
    pub(super) fn check(&mut self, ctx: &GpuContext) -> Result<()> {
        if *self == Self::Off {
            return Ok(());
        }
        let _ = ctx.device.poll(wgpu::PollType::Poll);
        let Some(left) = crate::engine::memory::left() else { return Ok(()) };
        tracing::debug!("memory left: {} MB", left >> 20);
        if !self.low(left) {
            return Ok(());
        }
        ctx.wait_all().map_err(CoreError::from)?;
        let Some(left) = crate::engine::memory::left() else { return Ok(()) };
        tracing::debug!("memory left once the GPU is done: {} MB", left >> 20);
        if self.low(left) {
            let fall = match *self {
                Self::Watching { fall, .. } => fall,
                Self::Off => 0,
            };
            tracing::warn!(
                "stopping the stack: {} MB of memory left, under the floor and a fall of {} MB",
                left >> 20,
                fall >> 20
            );
            return Err(CoreError::from(GpuError::LowMemory { left }).into());
        }
        Ok(())
    }
}

/// The frames' size, depth and bytes as staged.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct FrameShape {
    width: u32,
    height: u32,
    depth: FrameDepth,
    frame_bytes: u64,
}

impl FrameShape {
    /// RGB frames of `width`×`height` at `depth`, as they are staged.
    pub(super) fn new(width: u32, height: u32, depth: FrameDepth) -> Self {
        let frame_bytes = depth.rgb_bytes(u64::from(width) * u64::from(height));
        Self { width, height, depth, frame_bytes }
    }
}

/// A stack's peak need ([`StackingSession::memory_need`]), in parts.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct MemoryNeed {
    /// The stacker's peak, with Metal's padding.
    gpu: u64,
    /// The frame-size buffers frames are staged and uploaded through.
    frames: u64,
    /// CPU frames, decoded and prepared, when the CPU shares the budget.
    host: u64,
}

impl MemoryNeed {
    fn total(self) -> u64 {
        self.gpu + self.frames + self.host
    }

    /// Log at info, in parts, with what `budget` leaves usable.
    fn log(self, frame: FrameShape, decodes: usize, budget: Option<MemoryBudget>) {
        let FrameShape { width, height, .. } = frame;
        tracing::info!(
            "a {width}x{height} stack decoding {decodes} at once needs about {} MB: {} MB on the GPU, {} MB of staged frames, {} MB of frames on the CPU (usable {:?} MB)",
            self.total() >> 20,
            self.gpu >> 20,
            self.frames >> 20,
            self.host >> 20,
            budget.map(|b| b.usable >> 20)
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A reading is low under the floor plus the largest fall so far, which
    /// only grows and leaves out each pass's first frame; with no limit
    /// nothing is.
    #[test]
    fn headroom_keeps_the_largest_fall_above_the_floor() {
        use crate::engine::memory::FLOOR;
        const MB: u64 = 1 << 20;
        let mut headroom =
            Headroom::for_budget(Some(MemoryBudget { usable: 0, pool: MemoryPool::Shared }));
        assert!(!headroom.low(5200 * MB));
        assert!(!headroom.low(3000 * MB), "the first frame's fall isn't counted");
        assert!(!headroom.low(2000 * MB), "a fall of 1000 MB leaves 2000");
        assert!(!headroom.low(2900 * MB));
        assert!(headroom.low(1000 * MB + FLOOR - 1), "under the fall plus the floor");
        assert_eq!(
            headroom,
            Headroom::Watching {
                last: Last::Later(1000 * MB + FLOOR - 1),
                fall: 1900 * MB - FLOOR + 1
            }
        );
        headroom.new_pass();
        assert!(headroom.low(FLOOR + 1900 * MB - FLOOR), "a new pass keeps the fall");
        assert!(!Headroom::Off.low(0));
    }

    /// One decode at once takes a staging buffer fewer than two, and
    /// frames are always loaded ahead.
    #[test]
    fn a_single_decode_stages_fewer_frames() {
        let frame = FrameShape::new(8, 8, FrameDepth::Eight);
        let sized = |decodes| ReadAhead::Sized { decodes, frame };
        assert_eq!([1, 2, 3, 5].map(ReadAhead::staged), [2, 3, 4, 6]);
        assert_eq!([1, 2, 3, 5].map(|d| sized(d).ahead()), [1, 1, 2, 4]);
        let pending = ReadAhead::Unsized { decodes: ReadAhead::UNSIZED };
        assert_eq!((pending.decodes(), pending.ahead()), (2, 1));
    }

    /// The most decodes at once that fit; refused only when one doesn't.
    #[test]
    fn the_window_narrows_before_a_stack_is_refused() {
        let fits_up_to = |most: usize| move |w: usize| if w <= most { Ok(()) } else { Err(w) };
        assert_eq!(window_that_fits(1..=4, fits_up_to(9)), Ok(4));
        assert_eq!(window_that_fits(1..=4, fits_up_to(2)), Ok(2));
        assert_eq!(window_that_fits(1..=4, fits_up_to(1)), Ok(1));
        assert_eq!(window_that_fits(1..=4, fits_up_to(0)), Err(1));
        assert_eq!(window_that_fits(1..=1, fits_up_to(0)), Err(1));
        // A window already under way is checked alone.
        assert_eq!(window_that_fits(3..=3, fits_up_to(2)), Err(3));
    }
}

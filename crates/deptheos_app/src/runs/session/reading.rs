//! How a run reads its frames: how many ahead, checked against the stack's
//! memory budget before any decode, and what the app has left as they feed.

use std::ops::RangeInclusive;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use deptheos_core::pyramid::PyramidStacker;
use deptheos_core::{CoreError, FrameDepth, StagingPool, io};
use deptheos_gpu::{GpuContext, GpuError, MemoryBudget, MemoryPool, StagedFrames};

use super::{SessionOptions, StackingSession};
use crate::RawBackend;
use crate::Result;
use crate::engine::memory::{self, FLOOR};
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
    /// LibRaw frames ahead: Bayer RAWs skip `dcraw_process()` and hold
    /// ≈ 230 MB at 45 MP (ADR-179), so one per 4 hardware threads (up to 7
    /// ahead / 8 decodes) keeps both 4-plane CR3 and single-threaded RAW
    /// unpackers busy without exceeding the old peak memory.
    pub(crate) const PREFETCH_RAW_MAX: usize = 7;

    /// The most frames the source type decodes at once: the frames ahead
    /// it chooses, from `first`'s `header` ([`io::header_info`]) and
    /// `budget` bytes for standard images ([`Self::PREFETCH_BYTES`] by
    /// default), and the frame being waited for. A conversion decodes as
    /// DNG. A run may decode fewer ([`ReadAhead`]).
    ///
    /// When `aligning` is false (Pass 2 `blend`, or alignment disabled), no
    /// aligner shares the CPU cores or RAM, so standard images can decode
    /// across more cores.
    fn decodes(
        first: &Path,
        header: io::Header,
        budget: u64,
        backend: RawBackend,
        aligning: bool,
    ) -> usize {
        let threads = std::thread::available_parallelism().map_or(4, |n| n.get());
        let ahead = if io::is_dng(first) || backend.converts(first) {
            Self::PREFETCH_DNG
        } else if io::is_raw_file(first) {
            match backend.camera_raw() {
                // Apple's decoder holds several frames of working memory and
                // is internally parallel.
                io::CameraRaw::Host => (threads / 8).clamp(1, 4),
                io::CameraRaw::LibRaw => (threads / 4).clamp(1, Self::PREFETCH_RAW_MAX),
            }
        } else {
            let pixels = u64::from(header.width) * u64::from(header.height);
            let frame = header.depth.rgb_bytes(pixels);
            let (effective_budget, max_threads) = if aligning {
                // At most half the hardware threads: on 18 threads, 8 in flight
                // beat 6 by 7–9% for 0.8 GB more peak memory.
                (budget, (threads / 2).max(2))
            } else {
                // No aligner competing for cores or RAM: leave 2 cores for GPU
                // submission/OS, cap at 11 ahead (12 decodes total) so high-core
                // desktops don't oversubscribe DDR5 or pin ~2.7 GB of staging.
                (budget.saturating_mul(2), threads.saturating_sub(2).clamp(2, 11))
            };
            let by_bytes = (effective_budget / frame.max(1)) as usize;
            by_bytes.clamp(2, max_threads)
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
        // Under a limit, the engine lets go of what is cheap to remake, so
        // the budget is what the stack can have. Freed once the GPU is done
        // with it.
        if memory::left().is_some() {
            memory::shed(memory::Shed::Moderate);
        }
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
        let aligning = matches!(self.options.alignment, super::Alignment::On(_));
        let (ahead, blend_decodes) = match header {
            Some(header) => {
                let chosen = match phone {
                    true if self.options.two_decodes_on_a_phone => ReadAhead::PHONE_MOST,
                    true => ReadAhead::FEWEST,
                    false => self.options.prefetch_decodes.map(|d| d.max(1)).unwrap_or_else(|| {
                        SessionOptions::decodes(
                            first,
                            header,
                            self.options.prefetch_bytes,
                            self.options.raw_backend,
                            aligning,
                        )
                    }),
                };
                let frame = FrameShape::new(header.width, header.height, depth);
                let decodes = self.fit(budget, ReadAhead::FEWEST.min(chosen)..=chosen, frame)?;
                if decodes < chosen {
                    tracing::info!(
                        "read-ahead: {decodes} decodes at once, not {chosen}: the stack doesn't fit in memory beside {chosen}"
                    );
                }
                let blend = if !phone
                    && self.config.needs_blend()
                    && self.options.prefetch_decodes.is_none()
                    && aligning
                {
                    let unaligned = SessionOptions::decodes(
                        first,
                        header,
                        self.options.prefetch_bytes,
                        self.options.raw_backend,
                        false,
                    );
                    if unaligned > decodes {
                        self.fit(budget, decodes..=unaligned, frame).unwrap_or(decodes)
                    } else {
                        decodes
                    }
                } else {
                    decodes
                };
                (ReadAhead::Sized { decodes, frame }, blend)
            }
            None => {
                let decodes = if phone { ReadAhead::FEWEST } else { ReadAhead::UNSIZED };
                (ReadAhead::Unsized { decodes }, decodes)
            }
        };
        tracing::debug!("read-ahead: {ahead:?}, blend_decodes: {blend_decodes}");
        Ok(Reading {
            ahead,
            blend_decodes,
            staging: StagingPool::new(ReadAhead::staged(ahead.decodes().max(blend_decodes))),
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
    /// ([`window_that_fits`], [`Self::memory_need`]), logged. When none
    /// fits, a shared budget refuses, as the system would end the app; the
    /// GPU's own is a paging threshold, so the stack runs with the fewest
    /// (ADR-111).
    fn fit(
        &self,
        budget: Option<MemoryBudget>,
        windows: RangeInclusive<usize>,
        frame: FrameShape,
    ) -> Result<usize> {
        let FrameShape { width, height, .. } = frame;
        let host = self.host_frame(budget.map(|b| b.pool), frame);
        let mut tried = (0, MemoryNeed::default());
        let fitted = window_that_fits(windows, |window| {
            let need = self.memory_need(host, window, frame);
            tried = (window, need);
            budget.map_or(Ok(()), |b| b.check(need.total(), width, height))
        });
        let (window, need) = tried;
        need.log(frame, window, budget);
        match fitted {
            Err(e) if budget.is_some_and(|b| b.pool == MemoryPool::Gpu) => {
                tracing::warn!("the stack is past the GPU's working set and may page: {e}");
                Ok(window)
            }
            fitted => fitted.map_err(|e| CoreError::from(e).into()),
        }
    }

    /// What the CPU holds of a stack's frames when it shares the budget
    /// ([`MemoryPool::Shared`]): a decode at its peak
    /// ([`io::decode_bytes`], the most of any frame's, read from each
    /// header for the engine's own decoders) and, when aligning, a
    /// preparation and the reference. Read once for every window tried.
    fn host_frame(&self, pool: Option<MemoryPool>, frame: FrameShape) -> Option<HostFrame> {
        if pool != Some(MemoryPool::Shared) {
            return None;
        }
        let FrameShape { width, height, depth, .. } = frame;
        let raw = self.options.raw_backend.camera_raw();
        let pixels = u64::from(width) * u64::from(height);
        let decode = self
            .paths
            .iter()
            .map(|path| io::decode_bytes(path, raw, depth, pixels))
            .max()
            .unwrap_or_default();
        let preparer = self.new_aligner().map(|a| a.preparer());
        Some(HostFrame {
            decode,
            prepared: preparer.as_ref().map_or(0, |p| p.bytes(width, height)),
            reference: preparer.as_ref().map_or(0, |p| p.reference_bytes(width, height)),
        })
    }

    /// A stack's peak need with `decodes` at once: the stacker's peak and
    /// the frame-size staging and upload buffers, and with `host`
    /// ([`Self::host_frame`]) the CPU's: each decode, the prepared frames
    /// loaded ahead and the one aligned, and the reference. Pass 1 bounds
    /// pass 2.
    ///
    /// Completing the stack holds less (`deptheos_core/tests/gpu_memory.rs`).
    fn memory_need(
        &self,
        host: Option<HostFrame>,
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
        // The prefetcher keeps `decodes - 1` loads ahead, at least one, while
        // the frame before is aligned (`deptheos_core::io::prefetch`).
        let prepared = decodes.saturating_sub(1).max(1) as u64 + 1;
        let host =
            host.map_or(0, |h| decodes as u64 * h.decode + prepared * h.prepared + h.reference);
        let mut gpu = Stacker::gpu_bytes(&self.ctx, self.config, width, height, depth);
        if self.takes_snapshots {
            let packs = self.common.packer.is_some();
            gpu += PyramidStacker::snapshot_bytes(width, height, packs);
        }
        MemoryNeed { gpu, frames, host }
    }
}

/// One frame's CPU memory when the CPU shares the budget
/// ([`StackingSession::host_frame`]).
#[derive(Clone, Copy)]
struct HostFrame {
    decode: u64,
    prepared: u64,
    reference: u64,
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
/// fit a shared budget is refused. Transitions are logged at debug.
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
    pub(super) fn ahead_for(decodes: usize) -> usize {
        (decodes - 1).max(1)
    }

    #[cfg(test)]
    fn ahead(self) -> usize {
        Self::ahead_for(self.decodes())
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
    /// Concurrent decodes for Pass 2 (`blend`), where no aligner competes for
    /// CPU cores or memory. Always `>= ahead.decodes()`.
    pub(super) blend_decodes: usize,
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

impl Reading {
    /// The stack shares its memory with the app: a phone's (ADR-116).
    pub(super) fn shared(&self) -> bool {
        self.budget.is_some_and(|b| b.pool == MemoryPool::Shared)
    }
}

/// The stack's safety net on iOS (ADR-116): before each frame, with
/// Verbose Logging, the memory reading; on iOS, if what the app has left is
/// under [`FLOOR`] once the GPU is done and the engine has shed, the stack
/// stops with [`GpuError::LowMemory`]. Android's reading is the system's,
/// which its own low-memory killer acts on, so there it only logs.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Headroom {
    /// Nothing to stop for: the desktop, Android, or a test's budget.
    Off,
    /// iOS: stops under the floor.
    Watching,
}

impl Headroom {
    fn for_budget(budget: Option<MemoryBudget>) -> Self {
        match budget.map(|b| b.pool) {
            Some(MemoryPool::Shared) if memory::LEFT_IS_THE_APP_S => Self::Watching,
            Some(MemoryPool::Shared | MemoryPool::Gpu) | None => Self::Off,
        }
    }

    /// Whether `left` bytes stops the stack.
    fn low(self, left: u64) -> bool {
        self == Self::Watching && left < FLOOR
    }

    /// Read what is left; when low, again once the GPU's work is done and
    /// the engine has shed.
    pub(super) fn check(self, ctx: &GpuContext) -> Result<()> {
        if memory::left().is_none() {
            return Ok(());
        }
        let _ = ctx.device.poll(wgpu::PollType::Poll);
        let Some(left) = memory::left() else { return Ok(()) };
        tracing::debug!("memory before a frame: {}", memory::reading());
        if !self.low(left) {
            return Ok(());
        }
        ctx.wait_all().map_err(CoreError::from)?;
        memory::shed(memory::Shed::Critical);
        let Some(left) = memory::left() else { return Ok(()) };
        if self.low(left) {
            tracing::warn!("stopping the stack: {} MB of memory left", left >> 20);
            return Err(CoreError::from(GpuError::LowMemory { left }).into());
        }
        Ok(())
    }
}

/// How often a decode's footprint is read.
const FOOTPRINT_SAMPLE: Duration = Duration::from_millis(5);

/// `decode` run with the app's footprint sampled from a thread of its own,
/// and how far it rose above where it started: what a phone's decode held,
/// with whatever else the app took meanwhile. `None` where the footprint
/// can't be read.
fn footprint_rise<T>(decode: impl FnOnce() -> T) -> (T, Option<u64>) {
    let Some(start) = memory::footprint() else { return (decode(), None) };
    let (done, peak) = (AtomicBool::new(false), AtomicU64::new(start));
    let out = std::thread::scope(|scope| {
        let sampler = crate::engine::work::thread("decode-memory").spawn_scoped(scope, || {
            while !done.load(Ordering::Relaxed) {
                if let Some(now) = memory::footprint() {
                    peak.fetch_max(now, Ordering::Relaxed);
                }
                std::thread::park_timeout(FOOTPRINT_SAMPLE);
            }
        });
        // Stops the sampler even if `decode` panics; otherwise the scope
        // would wait on it forever.
        let _stop = StopSampler { done: &done, sampler: sampler.ok().map(|s| s.thread().clone()) };
        decode()
    });
    (out, Some(peak.into_inner().saturating_sub(start)))
}

/// Stops [`footprint_rise`]'s sampler when dropped.
struct StopSampler<'a> {
    done: &'a AtomicBool,
    sampler: Option<std::thread::Thread>,
}

impl Drop for StopSampler<'_> {
    fn drop(&mut self) {
        self.done.store(true, Ordering::Relaxed);
        if let Some(sampler) = &self.sampler {
            sampler.unpark();
        }
    }
}

/// `path` loaded by `load` for a stack of `depth` that shares its memory
/// (a phone's), its footprint's rise logged beside what the plan counted
/// for the decode ([`io::decode_bytes`]): at debug, and at info when it
/// rose further, so a figure a system has outgrown shows in a user's log.
pub(super) fn load_watched(
    path: &Path,
    raw: io::CameraRaw,
    depth: FrameDepth,
    load: impl FnOnce() -> deptheos_core::Result<io::StackFrame>,
) -> deptheos_core::Result<io::StackFrame> {
    let (frame, rose) = footprint_rise(load);
    if let (Ok(frame), Some(rose)) = (&frame, rose) {
        let (width, height) = frame.size();
        let pixels = u64::from(width) * u64::from(height);
        let planned = io::decode_bytes(path, raw, depth, pixels);
        let (rose_mb, planned_mb) = (rose >> 20, planned >> 20);
        if rose > planned {
            tracing::info!(
                "decode memory: the footprint rose {rose_mb} MB as {} decoded, over the {planned_mb} MB planned",
                path.display()
            );
        } else {
            tracing::debug!(
                "decode memory: the footprint rose {rose_mb} MB as {} decoded, {planned_mb} MB planned",
                path.display()
            );
        }
    }
    frame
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

    /// A decode that panics passes its panic on rather than leaving the
    /// sampler running.
    #[test]
    fn footprint_rise_survives_a_panicking_decode() {
        let caught = std::panic::catch_unwind(|| footprint_rise(|| panic!("decoder")));
        assert!(caught.is_err());
        assert_eq!(footprint_rise(|| 7).0, 7);
    }

    /// Only iOS stops, and only under the floor.
    #[test]
    fn headroom_stops_only_under_the_floor() {
        assert!(Headroom::Watching.low(FLOOR - 1));
        assert!(!Headroom::Watching.low(FLOOR));
        assert!(!Headroom::Off.low(0));
        let shared = Some(MemoryBudget { usable: 0, pool: MemoryPool::Shared });
        assert_eq!(Headroom::for_budget(shared) == Headroom::Watching, cfg!(target_os = "ios"));
        assert_eq!(Headroom::for_budget(None), Headroom::Off);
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

//! A pyramid stack fed as its frames are shot: [`LiveFeed`] carries each
//! frame's file from the camera to the stack thread, where
//! [`StackingSession::run_live`] takes them in the order shot. The stack is
//! never reversed, and ends at the frames that came.

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Instant;

use deptheos_aligner::Aligner;
use deptheos_core::{Cancel, CoreError, FrameDepth, io};
use deptheos_render::Color;

use super::reading::FrameShape;
use super::{
    LeftOut, Pass, Placing, Reference, SessionOutput, StackingSession, TakenFrame, check_cancel,
    left_out_limit, load_metadata_source, load_note, mixed_kinds, render_params_or_identity,
};
use crate::frames::names::file_label;
use crate::words::say;
use crate::{Error, FrameKind, Result, lock};

/// The frames of a burst, from the camera to the stack thread.
///
/// Lifecycle: `Open` (frames come, [`LiveFeed::push`]) → `Ended`
/// ([`LiveFeed::finish`]: the frames waiting are the last). Changed only by
/// those two; a frame pushed after the end is dropped.
pub struct LiveFeed {
    inlet: Mutex<Inlet>,
    changed: Condvar,
}

enum Inlet {
    Open(VecDeque<PathBuf>),
    Ended(VecDeque<PathBuf>),
}

impl Inlet {
    fn waiting(&mut self) -> &mut VecDeque<PathBuf> {
        match self {
            Self::Open(waiting) | Self::Ended(waiting) => waiting,
        }
    }
}

/// What [`LiveFeed::wait`] woke for.
enum Woke {
    Frame,
    Ended,
    Canceled,
}

impl LiveFeed {
    pub fn new() -> Arc<Self> {
        Arc::new(Self { inlet: Mutex::new(Inlet::Open(VecDeque::new())), changed: Condvar::new() })
    }

    /// The next frame, written whole to `path`, in the order shot.
    pub fn push(&self, path: PathBuf) {
        match &mut *lock(&self.inlet) {
            Inlet::Open(waiting) => waiting.push_back(path),
            Inlet::Ended(_) => {
                tracing::warn!("live feed: {} came after the end", path.display());
                return;
            }
        }
        self.changed.notify_all();
    }

    /// No frame comes after those pushed.
    pub fn finish(&self) {
        let mut inlet = lock(&self.inlet);
        if let Inlet::Open(waiting) = &mut *inlet {
            tracing::debug!("live feed: open → ended, {} waiting", waiting.len());
            *inlet = Inlet::Ended(std::mem::take(waiting));
        }
        drop(inlet);
        self.changed.notify_all();
    }

    fn take(&self) -> Option<PathBuf> {
        lock(&self.inlet).waiting().pop_front()
    }

    fn waiting(&self) -> usize {
        lock(&self.inlet).waiting().len()
    }

    /// Block until a frame waits, the feed has ended with none, or `cancel`.
    fn wait(self: &Arc<Self>, cancel: &Cancel) -> Woke {
        let feed = self.clone();
        // Under the lock, so the wake can't fall between the check and the wait.
        let _wake = cancel.on_cancel(move || {
            let _inlet = lock(&feed.inlet);
            feed.changed.notify_all();
        });
        let mut inlet = lock(&self.inlet);
        loop {
            if cancel.is_canceled() {
                return Woke::Canceled;
            }
            match &*inlet {
                Inlet::Open(waiting) | Inlet::Ended(waiting) if !waiting.is_empty() => {
                    return Woke::Frame;
                }
                Inlet::Ended(_) => return Woke::Ended,
                Inlet::Open(_) => {}
            }
            inlet = self.changed.wait(inlet).unwrap_or_else(|e| e.into_inner());
        }
    }

    /// The first frame, waited for; [`Error::NoFrames`] if the feed ends
    /// without one.
    pub(crate) fn first(self: &Arc<Self>, cancel: &Cancel) -> Result<PathBuf> {
        loop {
            match self.wait(cancel) {
                Woke::Frame => {
                    if let Some(path) = self.take() {
                        return Ok(path);
                    }
                }
                Woke::Ended => return Err(Error::NoFrames),
                Woke::Canceled => return Err(Error::Canceled),
            }
        }
    }
}

/// Where a live stack is, for its front end.
///
/// Lifecycle: `Waiting` (for the first frame) → `Taking` after each frame
/// taken in, stacked or left out → `Finishing` (the feed ended and every
/// frame is in) → `Completed`. Changed only by `Engine::live_stack` and
/// [`StackingSession::run_live`], which hand each to the caller and log it
/// at debug.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LiveStep {
    Waiting,
    Taking {
        /// Frames taken in, the left-out ones included.
        taken: u32,
        left_out: u32,
        /// Frames shot and not yet taken in.
        waiting: u32,
    },
    Finishing {
        taken: u32,
        left_out: u32,
    },
    Completed,
}

impl StackingSession {
    /// Stack the session's first frame and those `feed` brings, in the
    /// order shot, until the feed ends: a pyramid stack of at most `most`
    /// frames, as [`Self::run`] makes of the same frames when it doesn't
    /// reverse. After each stacked frame `on_preview` gets the stack so
    /// far, `preview_side` at most on its long side, in the reference's
    /// color; none without a side. A frame that can't be read or aligned is left out, checked
    /// against [`left_out_limit`] at the end.
    pub(crate) fn run_live(
        mut self,
        most: u32,
        preview_side: Option<u32>,
        feed: &Arc<LiveFeed>,
        on_step: &mut dyn FnMut(LiveStep),
        on_preview: &mut dyn FnMut(wgpu::Texture, Color<'_>),
        cancel: &Cancel,
    ) -> Result<SessionOutput> {
        if self.config.needs_blend() {
            return Err(Error::InvalidState("a live stack is a pyramid stack".into()));
        }
        let started = Instant::now();
        self.ctx.clear_fault();
        self.gpu_check()?;
        let backend = self.options.raw_backend;
        let first = self.paths[0].clone();
        let kind = FrameKind::of(&first, backend);
        let mut reading = self.reading(&first)?;
        let mut aligner = self.new_aligner();
        let preparer = aligner.as_ref().map(Aligner::preparer);
        // Streaming capture appends frames dynamically, so disable speculative
        // pairwise ECC (which sizes its handoff slots to a fixed frame list).
        let mut frames = self.prefetcher(&reading, &self.paths, preparer, false, false, cancel)?;
        let mut stacker = self.new_stacker(most);

        // Sized from the first header, so allocating overlaps its decode.
        let mut allocated = None;
        if let Some(io::Header { width, height, .. }) =
            io::header_info(&first, backend.camera_raw())
        {
            let shape = FrameShape::new(width, height, reading.depth);
            self.ensure_fits(&mut reading, shape)?;
            stacker.allocate(width, height, reading.depth)?;
            allocated = Some((width, height));
        }

        let mut transforms = Vec::new();
        let mut left_out: Vec<LeftOut> = Vec::new();
        let mut depth = FrameDepth::Eight;
        let mut reference: Option<Reference> = None;
        // A linear reference's color science, for the previews.
        let mut preview_params = None;
        let mut notes: Vec<(io::LoadNote, usize)> = Vec::new();
        let mut most_waiting = 0;

        let mut taken = 0;
        loop {
            while let Some(path) = feed.take() {
                if FrameKind::of(&path, backend) != kind {
                    return Err(mixed_kinds(&first, &path, backend));
                }
                self.paths.push(path.clone());
                frames.push(path);
            }
            if taken == self.paths.len() {
                match feed.wait(cancel) {
                    Woke::Frame => continue,
                    Woke::Ended => break,
                    Woke::Canceled => return Err(Error::Canceled),
                }
            }
            check_cancel(cancel)?;
            let i = taken;
            let path = self.paths[i].clone();
            let frame_started = Instant::now();
            let placing = match aligner.as_mut() {
                Some(aligner) => Placing::Align(aligner),
                None => Placing::AsIs,
            };
            let attempt = self
                .take_frame(&mut frames, &path, placing, reference.as_ref(), false)?
                .map_err(|e| {
                    tracing::warn!("{} can't be stacked: {e}", path.display());
                    crate::words::explain::left_out_reason(&e, &self.words)
                });
            let ready = frame_started.elapsed();
            match attempt {
                Err(reason) => {
                    // Not a frame failed by the cancel or by a lost GPU.
                    check_cancel(cancel)?;
                    self.gpu_check()?;
                    tracing::warn!("leaving {} out of the stack: {reason}", path.display());
                    left_out.push(LeftOut { index: i, reason });
                    stacker.skip_frame()?;
                    transforms.push(None);
                }
                Ok(TakenFrame { staged, transform, profile, notes: frame_notes }) => {
                    if reference.is_none() {
                        let size = (staged.width(), staged.height());
                        if allocated != Some(size) {
                            let shape = FrameShape::new(size.0, size.1, reading.depth);
                            self.ensure_fits(&mut reading, shape)?;
                            // A header or a left-out frame of another size
                            // may have sized it.
                            if allocated.is_some() {
                                stacker = self.new_stacker(most);
                                // The dropped stacker's buffers free
                                // before the next allocates.
                                self.ctx.wait_all().map_err(CoreError::from)?;
                                for _ in 0..i {
                                    stacker.skip_frame()?;
                                }
                            }
                            stacker.allocate(size.0, size.1, reading.depth)?;
                            allocated = Some(size);
                        }
                        let metadata = match self.is_linear() {
                            true => Some(load_metadata_source(&path, self.options.camera_profile)?),
                            false => None,
                        };
                        preview_params = metadata.as_ref().map(render_params_or_identity);
                        reference = Some(Reference { size, profile, metadata });
                    }
                    depth = depth.max(staged.depth());
                    transforms.push(transform);
                    reading.headroom.check(&self.ctx)?;
                    stacker.accumulate(&staged, transform.as_ref())?;
                    self.gpu_check()?;
                    for note in frame_notes {
                        match notes.iter_mut().find(|(n, _)| *n == note) {
                            Some((_, count)) => *count += 1,
                            None => notes.push((note, 1)),
                        }
                    }
                    let color = match (&preview_params, &reference) {
                        (Some(params), _) => Color::Linear(params),
                        (None, reference) => {
                            Color::Standard(reference.as_ref().and_then(|r| r.profile.as_ref()))
                        }
                    };
                    if let Some(side) = preview_side {
                        match stacker.collapse_small(side) {
                            Ok(small) => on_preview(small, color),
                            Err(e) => tracing::debug!("no preview of the stack so far: {e}"),
                        }
                        self.gpu_check()?;
                    }
                }
            }
            taken += 1;
            let waiting = self.paths.len() - taken + feed.waiting();
            most_waiting = most_waiting.max(waiting);
            tracing::debug!(
                "live frame {taken}: ready in {} ms, stacked in {} ms, {waiting} waiting",
                ready.as_millis(),
                (frame_started.elapsed() - ready).as_millis(),
            );
            on_step(LiveStep::Taking {
                taken: taken as u32,
                left_out: left_out.len() as u32,
                waiting: waiting as u32,
            });
        }
        drop(frames);

        let n = self.paths.len();
        if left_out.len() > left_out_limit(n) || n - left_out.len() < 2.min(n) {
            let first = &left_out[0];
            return Err(Error::TooManyLeftOut {
                count: left_out.len(),
                total: n,
                first: file_label(&self.paths[first.index]),
                reason: first.reason.clone(),
            });
        }
        let crops = self.options.alignment.crops();
        let crop = aligner.as_ref().filter(|_| crops).and_then(Aligner::crop);
        let reference =
            reference.ok_or_else(|| Error::InvalidState("no frame was stacked".into()))?;
        let finalize_crop = crop.filter(|r| super::trims(r, reference.size.0, reference.size.1));
        tracing::debug!("live stack: taking → finishing");
        on_step(LiveStep::Finishing { taken: n as u32, left_out: left_out.len() as u32 });
        check_cancel(cancel)?;
        stacker.finalize_taken(finalize_crop, self.common.packer.is_some())?;
        self.gpu_check()?;
        let mut notes: Vec<String> =
            notes.into_iter().map(|(note, n)| load_note(&note, n, &self.words)).collect();
        if crops && aligner.is_some() && crop.is_none() {
            notes.push(say!(self.words, "note-uncropped"));
        }
        tracing::info!(
            "live stack: {n} frames in {:.1} s, {} left out, at most {most_waiting} waiting",
            started.elapsed().as_secs_f64(),
            left_out.len()
        );
        let order = self.paths.clone();
        let pass = Pass { order, stacker, transforms, crop, depth, reference, left_out, notes };
        self.complete(pass, false, &reading.staging)
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use deptheos_core::pyramid::PyramidConfig;
    use deptheos_render::Adjustments;

    use super::*;
    use crate::runs::session::SessionOptions;
    use crate::runs::stacker::StackerConfig;
    use crate::test_support::{checkerboard_frames, engine};

    /// Frames fed one at a time, to a stack sized for more, make the
    /// stack a run over the same frames makes: the picture, the frame map
    /// and the geometry. A step and a preview follow every frame.
    #[test]
    fn a_live_stack_is_the_stack_of_its_frames() {
        let Some(engine) = engine() else { return };
        let dir = tempfile::tempdir().unwrap();
        let paths = checkerboard_frames(dir.path(), 4, (160, 120));
        let config = StackerConfig::Pyramid(PyramidConfig::default());
        let (options, neutral) = (SessionOptions::default(), Adjustments::NEUTRAL);
        let cancel = Cancel::root();
        let run = engine
            .stack(paths.clone(), config, options, &neutral, 64, &cancel, |_| {}, |_| {})
            .unwrap()
            .stack;
        assert!(!run.geometry.reversed, "the frames compare only unreversed");

        let feed = LiveFeed::new();
        let previews = std::sync::atomic::AtomicUsize::new(0);
        let mut steps = Vec::new();
        let live = std::thread::scope(|scope| {
            scope.spawn(|| {
                for path in &paths {
                    std::thread::sleep(Duration::from_millis(30));
                    feed.push(path.clone());
                }
                feed.finish();
            });
            engine.live_stack(
                &feed,
                120,
                config,
                options,
                &neutral,
                Some(64),
                &cancel,
                |step| steps.push(step),
                |_| {
                    previews.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                },
            )
        })
        .unwrap()
        .stack;

        assert_eq!(live.paths, run.paths);
        assert_eq!((live.width, live.height), (run.width, run.height));
        assert!(live.pixels == run.pixels, "the picture differs");
        assert!(live.frame_map == run.frame_map, "the frame map differs");
        assert_eq!(live.geometry, run.geometry);
        assert_eq!(steps.first(), Some(&LiveStep::Waiting));
        assert_eq!(steps.last(), Some(&LiveStep::Completed));
        let taken: Vec<u32> = steps
            .iter()
            .filter_map(|s| match s {
                LiveStep::Taking { taken, .. } => Some(*taken),
                _ => None,
            })
            .collect();
        assert_eq!(taken, [1, 2, 3, 4]);
        assert!(steps.contains(&LiveStep::Finishing { taken: 4, left_out: 0 }));
        assert!(previews.into_inner() >= 1, "the stack so far was shown");
    }

    /// A feed that ends with no frame is no stack; a cancel ends the wait.
    #[test]
    fn a_feed_with_no_frame_and_a_canceled_wait() {
        let Some(engine) = engine() else { return };
        let config = StackerConfig::Pyramid(PyramidConfig::default());
        let (options, neutral) = (SessionOptions::default(), Adjustments::NEUTRAL);
        let live = |feed: &Arc<LiveFeed>, cancel: &Cancel| {
            engine
                .live_stack(feed, 8, config, options, &neutral, Some(64), cancel, |_| {}, |_| {})
                .map(|_| ())
        };
        let feed = LiveFeed::new();
        feed.finish();
        assert!(matches!(live(&feed, &Cancel::root()), Err(Error::NoFrames)));

        let (feed, cancel) = (LiveFeed::new(), Cancel::root());
        let result = std::thread::scope(|scope| {
            scope.spawn(|| {
                std::thread::sleep(Duration::from_millis(50));
                cancel.cancel();
            });
            live(&feed, &cancel)
        });
        assert!(matches!(result, Err(Error::Canceled)));
    }
}

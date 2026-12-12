//! Decoding frames ahead of the consumer.

use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::thread::JoinHandle;

use crate::cancel::Cancel;
use crate::error::{CoreError, Result};

type Task<T> = Box<dyn FnOnce() -> Result<T> + Send + 'static>;
type Job<T> = (Task<T>, mpsc::SyncSender<Result<T>>);

struct WorkerPool<T: Send + 'static> {
    state: Mutex<QueueState<T>>,
    wake: Condvar,
}

struct QueueState<T: Send + 'static> {
    jobs: VecDeque<Job<T>>,
    closed: bool,
}

enum Pending<T> {
    Queued(mpsc::Receiver<Result<T>>),
    SpawnFailed(std::io::Error),
}

/// Decodes frames ahead of the consumer on a fixed pool of persistent
/// background workers and hands them out in order.
///
/// Decode is the CPU-bound half of a stack (a 44 MP JPEG ~110 ms, camera
/// RAW seconds), longer than the GPU's work per frame. At most `decodes`
/// frames decode at once, each up to ~270 MB at 44 MP 16-bit, so the
/// session picks `decodes` by source type (`SessionOptions::PREFETCH_*`).
/// One fewer wait ahead while the consumer works on a frame, but always
/// one: with a single decode the next starts once the last is handed
/// over, so it still overlaps the consumer's work. Dropping the
/// prefetcher cancels and joins the workers, so none outlives its session
/// and any thread-local recycled pixel buffers are released.
///
/// The loader is the caller's ([`with_loader`](Self::with_loader)), so
/// per-frame work (decode, alignment preparation, staging the upload) runs
/// on the decode threads.
pub struct FramePrefetcher<T: Send + 'static> {
    paths: Vec<PathBuf>,
    decodes: usize,
    next_spawn: usize,
    next_yield: usize,
    pending: VecDeque<Pending<T>>,
    pool: Arc<WorkerPool<T>>,
    workers: Vec<JoinHandle<()>>,
    spawn_error: Option<std::io::ErrorKind>,
    loader: TaskFactory<T>,
    /// The loads' token, a child of the run's, canceled when the window is
    /// abandoned (drop, reorder).
    stop: Cancel,
    /// The run's token, for a window started again ([`Self::reorder`]).
    run: Cancel,
}

/// Loads one frame on a prefetch thread. Once the token is canceled the
/// loader may return early with any result, which is thrown away.
pub type Loader<T> = Arc<dyn Fn(&Path, &Cancel) -> Result<T> + Send + Sync>;

/// Prepares one frame's task on the calling thread before enqueueing it.
/// If no worker could be started, the returned closure is dropped immediately
/// on the calling thread so any RAII guards release cleanly.
pub type TaskFactory<T> = Arc<
    dyn Fn(usize, PathBuf, Cancel) -> Box<dyn FnOnce() -> Result<T> + Send + 'static> + Send + Sync,
>;

/// The name prefetch threads run under, for profilers and crash reports.
const THREAD_NAME: &str = "frame-prefetch";

impl<T: Send + 'static> FramePrefetcher<T> {
    /// Start loading the first frames now, at most `decodes` (at least 1)
    /// at once, so the caller's setup overlaps them. The loads are
    /// canceled with `run`.
    pub fn with_loader(
        paths: Vec<PathBuf>,
        decodes: usize,
        loader: Loader<T>,
        run: &Cancel,
    ) -> Self {
        let factory: TaskFactory<T> = Arc::new(move |_, path, stop| {
            let loader = Arc::clone(&loader);
            Box::new(move || loader(&path, &stop))
        });
        Self::with_task_factory(paths, decodes, factory, run)
    }

    /// Like [`Self::with_loader`], building each frame's task on the calling
    /// thread with its index in `paths` so RAII guards drop cleanly on error.
    pub fn with_task_factory(
        paths: Vec<PathBuf>,
        decodes: usize,
        loader: TaskFactory<T>,
        run: &Cancel,
    ) -> Self {
        assert!(decodes >= 1, "a prefetcher that decodes no frames");
        let pool = Arc::new(WorkerPool {
            state: Mutex::new(QueueState { jobs: VecDeque::new(), closed: false }),
            wake: Condvar::new(),
        });
        let mut workers = Vec::with_capacity(decodes);
        let mut spawn_error = None;
        for _ in 0..decodes {
            let worker_pool = Arc::clone(&pool);
            match crate::threads::thread(THREAD_NAME).spawn(move || worker_loop(worker_pool)) {
                Ok(handle) => workers.push(handle),
                Err(err) => {
                    spawn_error.get_or_insert(err.kind());
                    break;
                }
            }
        }
        let mut frames = Self {
            paths,
            decodes,
            next_spawn: 0,
            next_yield: 0,
            pending: VecDeque::new(),
            pool,
            workers,
            spawn_error,
            loader,
            stop: run.child(),
            run: run.clone(),
        };
        frames.top_up(frames.ahead());
        frames
    }

    /// The frames loaded ahead while the consumer works on one.
    fn ahead(&self) -> usize {
        (self.decodes - 1).max(1)
    }

    /// Start over in a new order (the session's reverse check). Loads under
    /// way are thrown away, not kept: each holds a staging buffer from a
    /// pool sized for one window, so keeping them could deadlock the new
    /// window's next frame.
    pub fn reorder(self, paths: Vec<PathBuf>) -> Self {
        let (decodes, loader, run) = (self.decodes, self.loader.clone(), self.run.clone());
        drop(self);
        Self::with_task_factory(paths, decodes, loader, &run)
    }

    /// One more frame at the end, for a stack fed as its frames are shot;
    /// its load starts now if the window has room.
    pub fn push(&mut self, path: PathBuf) {
        self.paths.push(path);
        self.top_up(self.ahead());
    }

    /// Enqueue loads until `ahead` are pending.
    fn top_up(&mut self, ahead: usize) {
        while self.pending.len() < ahead && self.next_spawn < self.paths.len() {
            let idx = self.next_spawn;
            let path = self.paths[idx].clone();
            let task = (self.loader)(idx, path, self.stop.clone());
            self.next_spawn += 1;
            if self.workers.is_empty() {
                drop(task);
                let kind = self.spawn_error.unwrap_or(std::io::ErrorKind::Other);
                self.pending.push_back(Pending::SpawnFailed(std::io::Error::new(
                    kind,
                    "failed to spawn frame-prefetch worker",
                )));
                continue;
            }
            let (tx, rx) = mpsc::sync_channel(1);
            {
                let mut state = self.pool.state.lock().unwrap_or_else(|e| e.into_inner());
                state.jobs.push_back((task, tx));
            }
            self.pool.wake.notify_one();
            self.pending.push_back(Pending::Queued(rx));
        }
    }
}

fn worker_loop<T: Send + 'static>(pool: Arc<WorkerPool<T>>) {
    let _recycle = super::decoders::BufferRecycleScope::enter();
    loop {
        let job = {
            let mut state = pool.state.lock().unwrap_or_else(|e| e.into_inner());
            loop {
                if state.closed {
                    break None;
                }
                if let Some(job) = state.jobs.pop_front() {
                    break Some(job);
                }
                state = pool.wake.wait(state).unwrap_or_else(|e| e.into_inner());
            }
        };
        let Some((task, tx)) = job else {
            break;
        };
        let result =
            std::panic::catch_unwind(std::panic::AssertUnwindSafe(task)).unwrap_or_else(|_| {
                Err(CoreError::InvalidState("frame decode thread panicked".into()))
            });
        let _ = tx.send(result);
    }
}

impl<T: Send + 'static> Iterator for FramePrefetcher<T> {
    type Item = Result<T>;

    /// The next frame in path order, or `None` past the end. A decode error
    /// is returned for the frame it belongs to; later frames keep decoding.
    fn next(&mut self) -> Option<Result<T>> {
        if self.next_yield >= self.paths.len() {
            return None;
        }
        self.top_up(self.ahead());
        let pending = self.pending.pop_front().expect("top_up enqueued the next frame");
        // This frame may still be decoding: only the rest of the decodes
        // start beside it.
        self.top_up(self.decodes - 1);
        self.next_yield += 1;
        let frame = recv_load(pending);
        // Keep frames ahead while the caller processes this one.
        self.top_up(self.ahead());
        Some(frame)
    }
}

/// A load's result; a pool that could not start any worker fails its frame.
fn recv_load<T>(pending: Pending<T>) -> Result<T> {
    match pending {
        Pending::SpawnFailed(err) => Err(err.into()),
        Pending::Queued(rx) => rx.recv().unwrap_or_else(|_| {
            Err(CoreError::InvalidState("frame decode thread panicked".into()))
        }),
    }
}

impl<T: Send + 'static> Drop for FramePrefetcher<T> {
    /// Cancel and join the workers, so none keeps decoding (≈ 1 GB each for
    /// RAW) under the next session and recycled pixel buffers are freed.
    fn drop(&mut self) {
        self.stop.cancel();
        let unstarted: Vec<Job<T>> = {
            let mut state = self.pool.state.lock().unwrap_or_else(|e| e.into_inner());
            state.closed = true;
            state.jobs.drain(..).collect()
        };
        drop(unstarted);
        self.pool.wake.notify_all();
        self.pending.clear();
        for handle in self.workers.drain(..) {
            let _ = handle.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{DynamicImage, Rgb};

    fn image_loader() -> Loader<DynamicImage> {
        Arc::new(|path: &Path, _: &Cancel| {
            crate::io::load_image(path, crate::io::CameraRaw::LibRaw)
        })
    }

    /// Dropping a prefetcher with decodes pending joins them.
    #[test]
    fn prefetcher_drop_joins_pending_decodes() {
        let dir = tempfile::tempdir().unwrap();
        let paths: Vec<PathBuf> = (0..4)
            .map(|i| {
                let path = dir.path().join(format!("f{i}.png"));
                image::ImageBuffer::<Rgb<u8>, Vec<u8>>::from_pixel(8, 8, Rgb([i as u8, 0, 0]))
                    .save(&path)
                    .unwrap();
                path
            })
            .collect();
        let mut frames = FramePrefetcher::with_loader(paths, 4, image_loader(), &Cancel::root());
        let first = frames.next().unwrap().unwrap();
        assert_eq!((first.width(), first.height()), (8, 8));
        assert_eq!(frames.next_yield, 1);
        assert_eq!(frames.pending.len(), 3, "window refilled behind the consumed frame");
        drop(frames);
        // Removable: every decode finished before the drop returned.
        dir.close().unwrap();
    }

    /// Loads run on named threads, and a drop cancels them before it waits.
    #[test]
    fn drop_stops_loads_that_check_the_flag() {
        let paths: Vec<PathBuf> = (0..3).map(|i| PathBuf::from(format!("f{i}"))).collect();
        let loader: Loader<String> = Arc::new(|_: &Path, stop: &Cancel| {
            let name = std::thread::current().name().unwrap_or_default().to_owned();
            if name != THREAD_NAME {
                return Ok(name);
            }
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(30);
            while !stop.is_canceled() {
                assert!(std::time::Instant::now() < deadline, "never told to stop");
                std::thread::sleep(std::time::Duration::from_millis(1));
            }
            Err(CoreError::Canceled)
        });
        let frames = FramePrefetcher::with_loader(paths, 2, loader, &Cancel::root());
        let started = std::time::Instant::now();
        drop(frames);
        assert!(started.elapsed() < std::time::Duration::from_secs(10));
    }

    /// `capacity` tokens, like the session's staging pool: a load takes one
    /// and holds it until its frame is dropped.
    #[derive(Clone)]
    struct Pool(Arc<(std::sync::Mutex<usize>, std::sync::Condvar)>);

    struct Held(String, Pool);

    impl Pool {
        fn new(capacity: usize) -> Self {
            Self(Arc::new((std::sync::Mutex::new(capacity), std::sync::Condvar::new())))
        }

        fn take(&self, name: String) -> Held {
            let (free, returned) = &*self.0;
            let mut free = free.lock().unwrap();
            while *free == 0 {
                free = returned.wait(free).unwrap();
            }
            *free -= 1;
            Held(name, self.clone())
        }
    }

    impl Drop for Held {
        fn drop(&mut self) {
            let (free, returned) = &*self.1.0;
            *free.lock().unwrap() += 1;
            returned.notify_all();
        }
    }

    /// A reversed restart with loads holding buffers from a pool of
    /// `window + 2` (as the session sizes it for `window + 1` decodes)
    /// doesn't deadlock.
    #[test]
    fn reorder_with_a_bounded_pool_does_not_hang() {
        let window = 4;
        let paths: Vec<PathBuf> = (0..10).map(|i| PathBuf::from(format!("f{i}"))).collect();
        let pool = Pool::new(window + 2);
        let loader: Loader<Held> = Arc::new(move |path: &Path, _: &Cancel| {
            let name = path.display().to_string();
            if name == "f9" {
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
            Ok(pool.take(name))
        });
        let reversed: Vec<PathBuf> = paths.iter().rev().cloned().collect();
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut frames =
                FramePrefetcher::with_loader(paths, window + 1, loader, &Cancel::root());
            assert_eq!(frames.next().unwrap().unwrap().0, "f0");
            assert_eq!(frames.next().unwrap().unwrap().0, "f1");
            // f2..f5 are loading; restart reversed.
            let frames = frames.reorder(reversed);
            let order: Vec<String> = frames.map(|r| r.unwrap().0.clone()).collect();
            let _ = tx.send(order);
        });
        let order = rx
            .recv_timeout(std::time::Duration::from_secs(10))
            .expect("the reversed pass hung waiting for a buffer");
        assert_eq!(order, ["f9", "f8", "f7", "f6", "f5", "f4", "f3", "f2", "f1", "f0"]);
    }

    /// The most loads running at once over a whole pass of `decodes`, the
    /// consumer taking `work` over each frame.
    fn most_at_once(decodes: usize, work: std::time::Duration) -> usize {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let (running, most) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let paths: Vec<PathBuf> = (0..8).map(|i| PathBuf::from(format!("f{i}"))).collect();
        let loader: Loader<String> = {
            let (running, most) = (running.clone(), most.clone());
            Arc::new(move |path: &Path, _: &Cancel| {
                most.fetch_max(running.fetch_add(1, Ordering::SeqCst) + 1, Ordering::SeqCst);
                std::thread::sleep(std::time::Duration::from_millis(20));
                running.fetch_sub(1, Ordering::SeqCst);
                Ok(path.display().to_string())
            })
        };
        let frames = FramePrefetcher::with_loader(paths, decodes, loader, &Cancel::root());
        let order: Vec<String> = frames
            .map(|frame| {
                std::thread::sleep(work);
                frame.unwrap()
            })
            .collect();
        assert_eq!(order, ["f0", "f1", "f2", "f3", "f4", "f5", "f6", "f7"]);
        most.load(Ordering::SeqCst)
    }

    /// No more frames decode at once than asked, a slow or a fast consumer.
    #[test]
    fn no_more_frames_decode_at_once_than_asked() {
        let (slow, fast) = (std::time::Duration::from_millis(40), std::time::Duration::ZERO);
        for work in [slow, fast] {
            assert_eq!(most_at_once(1, work), 1);
            assert!(most_at_once(2, work) <= 2);
            assert!(most_at_once(4, work) <= 4);
        }
    }

    /// With one decode, the next frame loads while the consumer works.
    #[test]
    fn a_single_decode_still_runs_ahead_of_the_consumer() {
        let paths: Vec<PathBuf> = (0..3).map(|i| PathBuf::from(format!("f{i}"))).collect();
        let loader: Loader<()> = Arc::new(|_: &Path, _: &Cancel| Ok(()));
        let mut frames = FramePrefetcher::with_loader(paths, 1, loader, &Cancel::root());
        assert_eq!(frames.pending.len(), 1);
        frames.next().unwrap().unwrap();
        assert_eq!(frames.pending.len(), 1, "the next frame started as this one was handed over");
    }
}

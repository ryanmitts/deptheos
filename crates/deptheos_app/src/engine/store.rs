//! The store thread (ADR-143): one serial thread for every Library write
//! and the desktop's preferences, in the order sent. It never encodes
//! (that is the pool's), so a rename never waits behind an encode.
//!
//! A write is never canceled; dropping its [`Written`] only stops the
//! wait. A kept value ([`Store::keep`]) is written, newest only, once it
//! has stood for [`KEEP_AFTER`]. Quit waits ([`Store::busy`],
//! [`Store::flush`]).

use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::panic::AssertUnwindSafe;
use std::pin::Pin;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use futures::channel::oneshot;

use crate::lock;

/// How long a kept value stands unchanged before it is written.
pub const KEEP_AFTER: Duration = Duration::from_millis(250);

type Job = Box<dyn FnOnce() + Send>;

/// The process's store thread, started on first use.
pub fn store() -> &'static Store {
    static STORE: OnceLock<Store> = OnceLock::new();
    STORE.get_or_init(Store::start)
}

/// The handle to the store thread; see the module.
pub struct Store {
    inner: Arc<Inner>,
    thread: std::thread::ThreadId,
}

struct Inner {
    queue: Mutex<Queue>,
    /// Wakes the thread for a job, and waiters once it is idle.
    changed: Condvar,
}

/// The jobs in the order sent, and the kept values by key until due.
#[derive(Default)]
struct Queue {
    /// Each with its key when a flush made it of a kept value, so a
    /// [`Store::forget`] still finds it.
    jobs: VecDeque<(Option<String>, Job)>,
    /// Kept values not written yet, by key: the newest, and when it is due.
    kept: HashMap<String, (Instant, Job)>,
    mode: Mode,
    /// Jobs run so far, kept values included: a flush waits for its count.
    done: u64,
}

/// Lifecycle: waiting or writing, changed by the store thread as it runs
/// each job ([`Mode::start_job`], [`Mode::end_job`]).
///
/// ```text
/// Waiting ──a job──▶ Writing ──done──▶ Waiting
/// ```
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum Mode {
    #[default]
    Waiting,
    Writing,
}

impl Mode {
    fn start_job(&mut self) {
        self.to(Self::Writing);
    }

    fn end_job(&mut self) {
        self.to(Self::Waiting);
    }

    fn to(&mut self, next: Self) {
        if *self != next {
            tracing::debug!("store: {self:?} -> {next:?}");
            *self = next;
        }
    }
}

impl Queue {
    fn is_idle(&self) -> bool {
        self.jobs.is_empty() && self.kept.is_empty() && self.mode == Mode::Waiting
    }

    /// Every kept value as a job now, after the jobs sent, soonest due
    /// first; then the count of jobs run once all sent so far are.
    fn flush(&mut self) -> u64 {
        let mut kept: Vec<_> = self.kept.drain().collect();
        kept.sort_by_key(|(_, (at, _))| *at);
        self.jobs.extend(kept.into_iter().map(|(key, (_, job))| (Some(key), job)));
        let running = u64::from(self.mode == Mode::Writing);
        self.done + running + self.jobs.len() as u64
    }

    /// The next job to run now, or how long until a kept one is due.
    fn next(&mut self) -> Result<Job, Option<Duration>> {
        if let Some((_, job)) = self.jobs.pop_front() {
            return Ok(job);
        }
        let now = Instant::now();
        let due = self.kept.iter().filter(|(_, (at, _))| *at <= now);
        if let Some(key) = due.min_by_key(|(_, (at, _))| *at).map(|(k, _)| k.clone()) {
            return Ok(self.kept.remove(&key).expect("a key just found").1);
        }
        Err(self.kept.values().map(|(at, _)| at.saturating_duration_since(now)).min())
    }

    /// Drops `key`'s value, kept or flushed and not yet run; a flushed one
    /// becomes a job that does nothing, so a flush's count still holds.
    fn forget(&mut self, key: &str) -> bool {
        let mut found = self.kept.remove(key).is_some();
        for (flushed, job) in &mut self.jobs {
            if flushed.as_deref() == Some(key) {
                *flushed = None;
                *job = Box::new(|| {});
                found = true;
            }
        }
        found
    }
}

impl Store {
    fn start() -> Self {
        let inner = Arc::new(Inner { queue: Mutex::default(), changed: Condvar::new() });
        let worker = inner.clone();
        let thread = crate::engine::work::thread("store")
            .spawn(move || worker.run())
            .expect("the store thread could not start");
        Self { inner, thread: thread.thread().id() }
    }

    /// Whether the caller runs on the store thread, where waiting on a
    /// write would deadlock.
    pub(crate) fn is_current(&self) -> bool {
        std::thread::current().id() == self.thread
    }

    /// Writes with `f` after everything sent before it.
    pub fn write<T, F>(&self, f: F) -> Written<T>
    where
        T: Send + 'static,
        F: FnOnce() -> T + Send + 'static,
    {
        let (tx, rx) = oneshot::channel();
        let job: Job = Box::new(move || {
            let _ = tx.send(f());
        });
        #[cfg(any(test, feature = "test-support"))]
        if let Some(opened) = crate::engine::work::gate::of(crate::engine::work::gate::STORE) {
            let inner = self.inner.clone();
            std::thread::spawn(move || {
                let _ = futures::executor::block_on(opened);
                lock(&inner.queue).jobs.push_back((None, job));
                inner.changed.notify_all();
            });
            return Written(rx);
        }
        self.send(job);
        Written(rx)
    }

    /// Writes `key`'s value with `f` once it has stood [`KEEP_AFTER`]; a
    /// newer one replaces it and restarts the wait.
    pub fn keep(&self, key: impl Into<String>, f: impl FnOnce() + Send + 'static) {
        let mut queue = lock(&self.inner.queue);
        queue.kept.insert(key.into(), (Instant::now() + KEEP_AFTER, Box::new(f)));
        drop(queue);
        self.inner.changed.notify_all();
    }

    /// Drops `key`'s unwritten kept value, for a write that supersedes it,
    /// even one a flush has already queued.
    pub fn forget(&self, key: &str) {
        if lock(&self.inner.queue).forget(key) {
            tracing::debug!("store: {key}'s kept value dropped for a write over it");
        }
        self.inner.changed.notify_all();
    }

    fn send(&self, job: Job) {
        lock(&self.inner.queue).jobs.push_back((None, job));
        self.inner.changed.notify_all();
    }

    /// Something is queued, kept or being written.
    pub fn busy(&self) -> bool {
        !lock(&self.inner.queue).is_idle()
    }

    /// Writes everything sent so far now, kept values too, waiting up to
    /// `timeout`; `true` once it is all written. What is sent meanwhile
    /// isn't waited for.
    pub fn flush(&self, timeout: Duration) -> bool {
        let until = Instant::now() + timeout;
        let mut queue = lock(&self.inner.queue);
        let ticket = queue.flush();
        self.inner.changed.notify_all();
        while queue.done < ticket {
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                break;
            }
            queue =
                self.inner.changed.wait_timeout(queue, left).unwrap_or_else(|e| e.into_inner()).0;
        }
        queue.done >= ticket
    }
}

impl Inner {
    fn run(&self) {
        let mut queue = lock(&self.queue);
        loop {
            let job = match queue.next() {
                Ok(job) => job,
                Err(due) => {
                    queue = match due {
                        Some(wait) => {
                            self.changed
                                .wait_timeout(queue, wait)
                                .unwrap_or_else(|e| e.into_inner())
                                .0
                        }
                        None => self.changed.wait(queue).unwrap_or_else(|e| e.into_inner()),
                    };
                    continue;
                }
            };
            queue.mode.start_job();
            drop(queue);
            if let Err(panic) = std::panic::catch_unwind(AssertUnwindSafe(job)) {
                tracing::error!("a write panicked: {}", crate::engine::work::panic_message(&panic));
            }
            queue = lock(&self.queue);
            queue.mode.end_job();
            queue.done += 1;
            self.changed.notify_all();
        }
    }
}

/// A write's result, to await or wait for. Dropping it doesn't stop the
/// write.
pub struct Written<T>(oneshot::Receiver<T>);

impl<T> Written<T> {
    /// Block until the write is done; `None` if it panicked, or at once
    /// on the store thread, where the write would never run.
    pub fn wait(self) -> Option<T> {
        if store().is_current() {
            tracing::error!("a write waited for on the store thread: refused");
            debug_assert!(false, "Written::wait on the store thread");
            return None;
        }
        futures::executor::block_on(self.0).ok()
    }
}

impl<T> Future for Written<T> {
    /// `None` if the write panicked.
    type Output = Option<T>;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        Pin::new(&mut self.0).poll(cx).map(Result::ok)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Writes land in order: two quick renames end with the second name.
    #[test]
    fn writes_land_in_the_order_sent() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("name");
        let slow = {
            let path = path.clone();
            store().write(move || {
                std::thread::sleep(Duration::from_millis(30));
                std::fs::write(&path, "first").unwrap();
            })
        };
        let quick = {
            let path = path.clone();
            store().write(move || std::fs::write(&path, "second").unwrap())
        };
        assert_eq!(quick.wait(), Some(()));
        assert_eq!(slow.wait(), Some(()));
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "second");
    }

    /// A kept value is written once, the newest, after it stands; a flush
    /// writes it at once.
    #[test]
    fn a_kept_value_is_written_once_it_stands() {
        // Its own store: another test's flush would make it due at once.
        let store = Store::start();
        let written = Arc::new(Mutex::new(Vec::new()));
        for value in 1..=3 {
            let written = written.clone();
            store.keep("store-test", move || written.lock().unwrap().push(value));
        }
        assert!(store.busy());
        assert!(store.flush(Duration::from_secs(5)));
        assert_eq!(*written.lock().unwrap(), [3]);
        let later = written.clone();
        store.keep("store-test", move || later.lock().unwrap().push(4));
        let start = Instant::now();
        while written.lock().unwrap().len() < 2 {
            assert!(start.elapsed() < Duration::from_secs(5), "never written");
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(start.elapsed() >= KEEP_AFTER - Duration::from_millis(5));
        assert_eq!(*written.lock().unwrap(), [3, 4]);
    }

    /// A value forgotten before it stands is never written.
    #[test]
    fn a_forgotten_value_is_not_written() {
        let store = Store::start();
        let written = Arc::new(Mutex::new(Vec::new()));
        let kept = written.clone();
        store.keep("store-forget-test", move || kept.lock().unwrap().push(1));
        store.forget("store-forget-test");
        assert!(store.flush(Duration::from_secs(5)));
        assert!(written.lock().unwrap().is_empty());
    }

    /// A value a flush queued behind a write is still dropped when that
    /// write forgets it: a stack switch in flight as the app backgrounds.
    #[test]
    fn a_flushed_value_forgotten_before_it_runs_is_not_written() {
        let store = Store::start();
        let (started, release) = (Arc::new(Mutex::new(false)), Arc::new(Mutex::new(false)));
        let written = Arc::new(Mutex::new(Vec::new()));
        let kept = written.clone();
        store.keep("store-flushed-test", move || kept.lock().unwrap().push("stale"));
        let switch = {
            let (started, release) = (started.clone(), release.clone());
            store.write(move || {
                *started.lock().unwrap() = true;
                while !*release.lock().unwrap() {
                    std::thread::sleep(Duration::from_millis(1));
                }
            })
        };
        while !*started.lock().unwrap() {
            std::thread::sleep(Duration::from_millis(1));
        }
        std::thread::scope(|scope| {
            let flushed = scope.spawn(|| store.flush(Duration::from_secs(5)));
            std::thread::sleep(Duration::from_millis(20));
            // What the switch does as it runs, now behind the flush.
            store.forget("store-flushed-test");
            *release.lock().unwrap() = true;
            assert!(flushed.join().unwrap(), "the flush's count holds");
        });
        assert_eq!(switch.wait(), Some(()));
        assert!(written.lock().unwrap().is_empty());
    }

    /// A write that panics is reported, and the next one still runs.
    #[test]
    fn a_panicking_write_does_not_stop_the_thread() {
        assert_eq!(store().write(|| panic!("died")).wait(), None::<()>);
        assert_eq!(store().write(|| 7).wait(), Some(7));
    }

    /// A wait on the store thread returns rather than wait forever (and
    /// panics in a debug build, which the write reports as `None`).
    #[test]
    fn a_wait_on_the_store_thread_returns() {
        let nested = store().write(|| store().write(|| 7).wait());
        let waited = nested.wait();
        assert!(matches!(waited, None | Some(None)), "{waited:?}");
    }

    /// A flush makes every kept value a job, soonest due first, after the
    /// jobs already sent, and counts them all.
    #[test]
    fn a_flush_queues_kept_values_after_the_jobs_sent() {
        let order = Arc::new(Mutex::new(Vec::new()));
        let push = |n: u32| -> Job {
            let order = order.clone();
            Box::new(move || order.lock().unwrap().push(n))
        };
        let mut queue = Queue { done: 5, ..Queue::default() };
        queue.jobs.push_back((None, push(1)));
        let now = Instant::now();
        queue.kept.insert("late".into(), (now + KEEP_AFTER, push(3)));
        queue.kept.insert("soon".into(), (now, push(2)));
        assert_eq!(queue.flush(), 8);
        assert!(queue.kept.is_empty());
        while let Ok(job) = queue.next() {
            job();
        }
        assert_eq!(*order.lock().unwrap(), [1, 2, 3]);
    }

    /// A flush waits for what was sent before it, not for what is kept
    /// while it waits.
    #[test]
    fn a_flush_does_not_wait_for_values_kept_after_it() {
        let store = Store::start();
        let (started, release) = (Arc::new(Mutex::new(false)), Arc::new(Mutex::new(false)));
        let slow = {
            let (started, release) = (started.clone(), release.clone());
            store.write(move || {
                *started.lock().unwrap() = true;
                while !*release.lock().unwrap() {
                    std::thread::sleep(Duration::from_millis(1));
                }
            })
        };
        while !*started.lock().unwrap() {
            std::thread::sleep(Duration::from_millis(1));
        }
        // Kept before the flush: queued by it, so the flush has begun once
        // nothing is kept.
        store.keep("before", || {});
        std::thread::scope(|scope| {
            let flushed = scope.spawn(|| store.flush(Duration::from_secs(5)));
            while !lock(&store.inner.queue).kept.is_empty() {
                std::thread::sleep(Duration::from_millis(1));
            }
            store.keep("after", || {});
            *release.lock().unwrap() = true;
            assert!(flushed.join().unwrap());
        });
        assert!(store.busy(), "the value kept after it stands");
        drop(slow);
    }
}

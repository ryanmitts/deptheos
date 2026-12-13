//! A session's outgoing messages, queued under its machine's lock and
//! delivered after it is released, one at a time, so an observer that
//! calls back in can't deadlock.

use std::collections::VecDeque;
use std::sync::Mutex;

/// Messages queued in order, and delivered in order by one thread at a time.
pub(crate) struct Outbox<T>(Mutex<Queue<T>>);

struct Queue<T> {
    items: VecDeque<T>,
    delivering: bool,
}

impl<T> Default for Outbox<T> {
    fn default() -> Self {
        Self(Mutex::new(Queue { items: VecDeque::new(), delivering: false }))
    }
}

impl<T> Outbox<T> {
    pub(crate) fn push(&self, item: T) {
        crate::lock(&self.0).items.push_back(item);
    }

    pub(crate) fn extend(&self, items: impl IntoIterator<Item = T>) {
        crate::lock(&self.0).items.extend(items);
    }

    /// Hand each queued message to `hand` outside the lock, unless another
    /// thread already is. A panicking `hand` leaves the rest to the next
    /// call.
    pub(crate) fn deliver(&self, mut hand: impl FnMut(T)) {
        {
            let mut queue = crate::lock(&self.0);
            if queue.delivering {
                return;
            }
            queue.delivering = true;
        }
        let _unwinding = Unwinding(&self.0);
        loop {
            let next = {
                let mut queue = crate::lock(&self.0);
                match queue.items.pop_front() {
                    Some(item) => item,
                    None => {
                        queue.delivering = false;
                        return;
                    }
                }
            };
            hand(next);
        }
    }
}

/// Frees the outbox if its deliverer unwinds.
struct Unwinding<'a, T>(&'a Mutex<Queue<T>>);

impl<T> Drop for Unwinding<'_, T> {
    fn drop(&mut self) {
        if std::thread::panicking() {
            crate::lock(self.0).delivering = false;
        }
    }
}

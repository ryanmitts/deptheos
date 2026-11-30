//! Bytes the CPU and the GPU send each other, for logs.

use std::cell::Cell;

thread_local! {
    static SENT: Cell<Traffic> = const { Cell::new(Traffic { uploaded: 0, read_back: 0 }) };
}

/// Bytes one thread has sent the GPU and read back from it: those written
/// through [`crate::GpuContext`] and read through [`crate::gpu_utils`],
/// with the padding of the rows read back. Each thread counts its own, so
/// another's work is not in a draw's.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Traffic {
    pub uploaded: u64,
    pub read_back: u64,
}

impl Traffic {
    /// All this thread has sent so far.
    pub fn now() -> Self {
        SENT.get()
    }

    /// What this thread has sent since `self` was [`Self::now`].
    pub fn since(self) -> Self {
        let now = Self::now();
        Self { uploaded: now.uploaded - self.uploaded, read_back: now.read_back - self.read_back }
    }

    pub(crate) fn add_uploaded(bytes: usize) {
        let sent = SENT.get();
        SENT.set(Self { uploaded: sent.uploaded + bytes as u64, ..sent });
    }

    pub(crate) fn add_read_back(bytes: usize) {
        let sent = SENT.get();
        SENT.set(Self { read_back: sent.read_back + bytes as u64, ..sent });
    }
}

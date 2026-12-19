//! Zero-copy upload ring shared with the JVM.
//!
//! `liblodrender.so` is loaded into the Minecraft JVM by FFM, so Java and Rust share one
//! address space: the ring buffer is allocated here and Java writes into it directly via
//! `MemorySegment.ofAddress(lr_init`'s `ring_ptr)`. `publish` marks a written range and the
//! upload thread consumes it (copy queue in the renderer); `consumed_cursor` tells Java how
//! much of the ring is free again.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, Mutex};

pub struct UploadRing {
    data: Box<[u8]>,
    capacity: usize,
    pending: Mutex<VecDeque<(usize, usize)>>,
    wake: Condvar,
    consumed: AtomicU64,
    closed: AtomicBool,
}

impl UploadRing {
    pub fn new(bytes: u64) -> Result<Self, ()> {
        let capacity = usize::try_from(bytes).map_err(|_| ())?;
        if capacity == 0 {
            return Err(());
        }
        // A plain heap allocation: the address is handed to Java and must not move.
        Ok(Self {
            data: vec![0u8; capacity].into_boxed_slice(),
            capacity,
            pending: Mutex::new(VecDeque::new()),
            wake: Condvar::new(),
            consumed: AtomicU64::new(0),
            closed: AtomicBool::new(false),
        })
    }

    /// Pointer Java writes into (`MemorySegment.ofAddress`).
    pub fn data_ptr(&self) -> *const u8 {
        self.data.as_ptr()
    }

    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Java has written `[offset, offset + len)` and wants it consumed.
    pub fn publish(&self, offset: usize, len: usize) {
        if len == 0 || offset.checked_add(len).map_or(true, |end| end > self.capacity) {
            return;
        }
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push_back((offset, len));
        self.wake.notify_one();
    }

    /// Monotonic cursor: everything below it is free for Java to overwrite.
    pub fn consumed_cursor(&self) -> u64 {
        self.consumed.load(Ordering::Acquire)
    }

    /// Blocks until Java publishes something (or the ring closes); drains the pending list.
    pub fn take_segments(&self) -> Vec<(usize, usize)> {
        let mut queue = self.pending.lock().unwrap_or_else(|e| e.into_inner());
        while queue.is_empty() && !self.closed.load(Ordering::Acquire) {
            queue = self.wake.wait(queue).unwrap_or_else(|e| e.into_inner());
        }
        queue.drain(..).collect()
    }

    pub fn read(&self, offset: usize, len: usize) -> &[u8] {
        let start = offset.min(self.capacity);
        let end = start.saturating_add(len).min(self.capacity);
        &self.data[start..end]
    }

    pub fn advance_consumed(&self, len: usize) {
        self.consumed.fetch_add(len as u64, Ordering::Release);
    }

    /// Wakes the upload thread so it can exit (called on shutdown).
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        self.wake.notify_all();
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }
}

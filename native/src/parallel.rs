//! Fixed reusable bounded worker pool for large independent 4K MVS/staging batches.
//! Never spawns per-frame threads, never spins when idle, and executes strictly
//! inline on single-CPU (or pinned-CPU CI) environments.
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{
    Condvar, Mutex, OnceLock,
    atomic::{AtomicU64, AtomicUsize, Ordering},
};
use std::thread;
use std::time::Instant;

const MAX_WORKERS: usize = 3;
const WORKER_STACK_BYTES: usize = 256 * 1024;

#[derive(Clone, Copy)]
struct Task {
    run: fn(*const (), usize, usize),
    data: *const (),
    total: usize,
    chunk: usize,
    epoch: usize,
}

// SAFETY: `Task` pointers are only published while `Pool::dispatch` holds `dispatch_lock`
// and are cleared before `dispatch_work` returns, so the referenced closure (`F: Sync`)
// outlives every worker invocation.
unsafe impl Send for Task {}

struct Shared {
    state: Mutex<Option<Task>>,
    wake: Condvar,
    done: Condvar,
    next: AtomicUsize,
    remaining: AtomicUsize,
    panicked: AtomicUsize,
}

struct Pool {
    workers: usize,
    dispatch_lock: Mutex<()>,
    shared: &'static Shared,
}

static POOL: OnceLock<Pool> = OnceLock::new();
static WORKER_COUNT: OnceLock<usize> = OnceLock::new();

/// Number of background helper threads used alongside the caller thread.
/// Returns 0 on <4-core hosts (including 1-CPU pinned CI runners).
#[inline]
pub(crate) fn worker_count() -> usize {
    *WORKER_COUNT.get_or_init(|| {
        let cpus = thread::available_parallelism().map(usize::from).unwrap_or(1);
        if cpus < 4 {
            0
        } else if cpus == 4 {
            2
        } else {
            MAX_WORKERS
        }
    })
}

impl Pool {
    fn new() -> Self {
        Self::spawn(worker_count())
    }

    fn spawn(workers: usize) -> Self {
        let shared: &'static Shared = Box::leak(Box::new(Shared {
            state: Mutex::new(None),
            wake: Condvar::new(),
            done: Condvar::new(),
            next: AtomicUsize::new(0),
            remaining: AtomicUsize::new(0),
            panicked: AtomicUsize::new(0),
        }));
        let mut spawned = 0usize;
        for id in 0..workers {
            let builder = thread::Builder::new()
                .name(format!("evnc-w{id}"))
                .stack_size(WORKER_STACK_BYTES);
            if builder.spawn(move || worker_loop(shared)).is_ok() {
                spawned += 1;
            }
        }
        Self {
            workers: spawned,
            dispatch_lock: Mutex::new(()),
            shared,
        }
    }
}

fn run_work(shared: &Shared, task: Task) {
    loop {
        let start = shared.next.fetch_add(task.chunk, Ordering::Relaxed);
        if start >= task.total {
            break;
        }
        let end = (start + task.chunk).min(task.total);
        if catch_unwind(AssertUnwindSafe(|| (task.run)(task.data, start, end))).is_err() {
            shared.panicked.fetch_add(1, Ordering::Relaxed);
            break;
        }
    }
}

fn worker_loop(shared: &'static Shared) {
    let mut seen_epoch = 0usize;
    loop {
        let task = {
            let mut guard = shared.state.lock().unwrap_or_else(|e| e.into_inner());
            loop {
                if let Some(t) = *guard {
                    if t.epoch != seen_epoch {
                        seen_epoch = t.epoch;
                        break t;
                    }
                }
                guard = shared.wake.wait(guard).unwrap_or_else(|e| e.into_inner());
            }
        };
        run_work(shared, task);
        if shared.remaining.fetch_sub(1, Ordering::AcqRel) == 1 {
            let _guard = shared.state.lock().unwrap_or_else(|e| e.into_inner());
            shared.done.notify_one();
        }
    }
}

#[derive(Clone, Copy)]
enum Dispatch {
    Ineligible,
    Unavailable,
    Busy,
    Parallel,
}

/// One instance per geometry and workload. Counters are advisory, never used
/// for dispatch decisions. Elapsed time is wall time, including overlapped work.
#[derive(Default)]
pub(crate) struct DispatchStats {
    eligible: AtomicU64,
    parallel: AtomicU64,
    busy: AtomicU64,
    parallel_ns: AtomicU64,
    busy_ns: AtomicU64,
}

impl DispatchStats {
    pub(crate) fn unavailable(&self) {
        self.record(Dispatch::Unavailable, 0);
    }
    fn record(&self, dispatch: Dispatch, elapsed: u64) {
        if matches!(dispatch, Dispatch::Ineligible) { return; }
        self.eligible.fetch_add(1, Ordering::Relaxed);
        match dispatch {
            Dispatch::Busy => {
                self.busy.fetch_add(1, Ordering::Relaxed);
                self.busy_ns.fetch_add(elapsed, Ordering::Relaxed);
            }
            Dispatch::Parallel => {
                self.parallel.fetch_add(1, Ordering::Relaxed);
                self.parallel_ns.fetch_add(elapsed, Ordering::Relaxed);
            }
            _ => {}
        }
    }

    pub(crate) fn snapshot(&self) -> [u64; 5] {
        [&self.eligible, &self.parallel, &self.busy, &self.parallel_ns, &self.busy_ns]
            .map(|n| n.load(Ordering::Relaxed))
    }
}

pub(crate) fn measured<F: Fn(usize, usize) + Sync, D: FnOnce()>(
    total: usize, chunk: usize, f: &F, during: D, stats: &DispatchStats,
) -> bool {
    let start = (total > chunk.max(1)).then(Instant::now);
    let dispatch = dispatch_work(total, chunk, f, during, || {
        (worker_count() != 0).then(|| POOL.get_or_init(Pool::new))
    });
    if let Some(start) = start {
        stats.record(dispatch, start.elapsed().as_nanos().min(u64::MAX as u128) as u64);
    }
    matches!(dispatch, Dispatch::Parallel)
}

/// Partition `0..total` into chunks of `chunk_size` across the caller and fixed workers.
/// If workers are unavailable or busy on another thread (e.g. concurrent reader + presenter),
/// falls back immediately to inline execution without blocking.
#[cfg(test)]
fn for_each_chunk<F: Fn(usize, usize) + Sync>(total: usize, chunk_size: usize, f: &F) {
    dispatch_work(total, chunk_size, f, || (), || {
        (worker_count() != 0).then(|| POOL.get_or_init(Pool::new))
    });
}

/// Run reader work on the calling thread while the fixed workers render.
/// The join also runs on unwind so the workers never outlive borrowed inputs.
fn dispatch_work<'a, F: Fn(usize, usize) + Sync, D: FnOnce()>(
    total: usize, chunk_size: usize, f: &F, during: D, pool: impl FnOnce() -> Option<&'a Pool>,
) -> Dispatch {
    let chunk = chunk_size.max(1);
    let inline = |during: D, outcome| {
        if total != 0 { f(0, total); }
        during();
        outcome
    };
    if total <= chunk { return inline(during, Dispatch::Ineligible); }
    let Some(pool) = pool().filter(|pool| pool.workers != 0) else {
        return inline(during, Dispatch::Unavailable);
    };
    let Ok(_dispatch) = pool.dispatch_lock.try_lock() else {
        return inline(during, Dispatch::Busy);
    };

    fn trampoline<F: Fn(usize, usize) + Sync>(data: *const (), start: usize, end: usize) {
        // SAFETY: `data` points to `f: &F` on the caller's stack for the duration of `dispatch_work`.
        let func = unsafe { &*(data as *const F) };
        func(start, end);
    }

    let shared = pool.shared;
    let task = {
        let mut guard = shared.state.lock().unwrap_or_else(|e| e.into_inner());
        let next_epoch = guard.map_or(1, |t| t.epoch.wrapping_add(1).max(1));
        shared.next.store(0, Ordering::Relaxed);
        shared.panicked.store(0, Ordering::Relaxed);
        shared.remaining.store(pool.workers, Ordering::Release);
        let task = Task {
            run: trampoline::<F>,
            data: (f as *const F).cast::<()>(),
            total,
            chunk,
            epoch: next_epoch,
        };
        *guard = Some(task);
        shared.wake.notify_all();
        task
    };

    let caller = catch_unwind(AssertUnwindSafe(during));
    if caller.is_ok() { run_work(shared, task); }

    {
        let mut guard = shared.state.lock().unwrap_or_else(|e| e.into_inner());
        while shared.remaining.load(Ordering::Acquire) != 0 {
            guard = shared.done.wait(guard).unwrap_or_else(|e| e.into_inner());
        }
        // Clear task pointer before releasing dispatch_lock so no dangling pointer persists.
        if let Some(t) = guard.as_mut() {
            t.data = std::ptr::null();
            t.total = 0;
        }
    }
    if let Err(error) = caller { std::panic::resume_unwind(error); }
    assert_eq!(shared.panicked.load(Ordering::Relaxed), 0, "worker task panicked");
    Dispatch::Parallel
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn isolated_pool_counts_exact_parallel_busy_and_unavailable_attempts() {
        let pool = Pool::spawn(1);
        assert_eq!(pool.workers, 1);
        let stats = DispatchStats::default();
        let count = AtomicUsize::new(0);
        let run = |start, end| { count.fetch_add(end - start, Ordering::Relaxed); };
        stats.record(dispatch_work(8, 2, &run, || (), || Some(&pool)), 100);
        {
            let _occupied = pool.dispatch_lock.lock().unwrap();
            stats.record(dispatch_work(8, 2, &run, || (), || Some(&pool)), 250);
        }
        stats.record(dispatch_work(8, 2, &run, || (), || None), 400);
        stats.record(dispatch_work(1, 2, &run, || (), || panic!("small work requested a pool")), 500);
        assert_eq!(stats.snapshot(), [3, 1, 1, 100, 250]);
        assert_eq!(count.load(Ordering::Relaxed), 25);
    }

    #[test]
    fn chunk_dispatch_covers_every_element_exactly_once() {
        for (total, chunk) in [(0, 4), (1, 4), (7, 4), (60, 4), (1025, 16)] {
            let counts: Vec<AtomicUsize> = (0..total).map(|_| AtomicUsize::new(0)).collect();
            for_each_chunk(total, chunk, &|start, end| {
                for slot in &counts[start..end] {
                    slot.fetch_add(1, Ordering::Relaxed);
                }
            });
            assert!(counts.iter().all(|c| c.load(Ordering::Relaxed) == 1),
                "total={total} chunk={chunk}");
        }
    }

    #[test]
    fn concurrent_callers_never_deadlock_and_complete_all_work() {
        let handles: Vec<_> = (0..4).map(|round| {
            thread::spawn(move || {
                let mut results = vec![0usize; 512];
                let ptr = results.as_mut_ptr() as usize;
                for_each_chunk(512, 16, &|start, end| {
                    // SAFETY: disjoint slice [start..end] inside `results`.
                    let slice = unsafe {
                        std::slice::from_raw_parts_mut((ptr as *mut usize).add(start), end - start)
                    };
                    for (offset, dst) in slice.iter_mut().enumerate() {
                        *dst = (start + offset) * 3 + round;
                    }
                });
                for (i, &v) in results.iter().enumerate() {
                    assert_eq!(v, i * 3 + round);
                }
            })
        }).collect();
        for h in handles {
            h.join().unwrap();
        }
    }
}

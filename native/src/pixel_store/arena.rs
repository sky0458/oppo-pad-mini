//! The mapping is private to one geometry. A Block owns exactly one physical slot.
//! Arc<Block> (the existing COW proof) protects both CPU and GPU readers. Neither a
//! pixel slice nor a Vulkan pointer crosses JNI. JVM handles are still integers.
use super::{zero_pixels, Error, Geometry};
#[cfg(any(target_os = "android", test))]
use super::SLOTS;
use std::ffi::c_void;
use std::ops::{Deref, DerefMut};
use std::ptr::NonNull;
use std::sync::Arc;
use crate::mvs::decode_task::{Dependencies, EncodeBatch, Qualification, BATCH_WORDS, BLOCKS, MAX_TASKS};

const SLOT_WORDS: usize = 64 * 32;
#[cfg(any(target_os = "android", test))]
const QUANTUM: usize = 4 * 1024 * 1024;
const HEADER_WORDS: usize = 8;

#[repr(C)]
pub(super) struct Mapping {
    pub(super) owner: *mut c_void,
    pixels: *mut u32,
    tables: *mut u32,
    allocation: u64,
    release: unsafe extern "C" fn(*mut c_void),
    valid: unsafe extern "C" fn(*mut c_void) -> i32,
    device_key: [u32; 3],
    trial: u32,
    begin_batch: Option<unsafe extern "C" fn(*mut c_void) -> *mut u32>,
    submit_batch: Option<unsafe extern "C" fn(*mut c_void) -> i32>,
    join_batch: Option<unsafe extern "C" fn(*mut c_void) -> i32>,
}

// SAFETY: atom-disjoint slots; sole writers require exclusive Block ownership.
// Device work pins its immutable version until the submission fence is observed.
// The C owner serializes final retirement independently of the WSI generation.
unsafe impl Send for Mapping {}
unsafe impl Sync for Mapping {}

impl Drop for Mapping {
    fn drop(&mut self) {
        unsafe { (self.release)(self.owner) }
    }
}

#[cfg(target_os = "android")]
extern "C" {
    fn evnc_uvpp_enabled() -> i32;
    fn evnc_uvpp_create(width: u32, height: u32, ceiling: u64, out: *mut Mapping) -> i32;
}

#[cfg(any(target_os = "android", test))]
pub(super) fn ceiling(g: Geometry) -> Option<usize> {
    if (g.tw, g.th) != (64, 32) {
        return None;
    }
    let words = g.count().checked_mul(SLOTS * (SLOT_WORDS + 1))?.checked_add(HEADER_WORDS + BATCH_WORDS)?;
    let bytes = usize::try_from((words as u64).checked_mul(460)?.div_ceil(100)).ok()?;
    bytes.div_ceil(QUANTUM).checked_mul(QUANTUM)
}

pub(super) fn debug_requested() -> bool {
    #[cfg(target_os = "android")]
    { unsafe { evnc_uvpp_enabled() == 1 } }
    #[cfg(not(target_os = "android"))]
    { false }
}

pub(super) fn requested(g: Geometry, prefer_mapping: bool) -> Option<usize> {
    #[cfg(any(target_os = "android", test))]
    if prefer_mapping { return ceiling(g); }
    let _ = (g, prefer_mapping);
    None
}

impl Mapping {
    pub(super) fn open(g: Geometry, prefer_mapping: bool) -> Result<(Option<Arc<Self>>, i32), Error> {
        #[cfg(target_os = "android")]
        {
            let Some(cap) = requested(g, prefer_mapping) else { return Ok((None, -3)); };
            let mut out = std::mem::MaybeUninit::<Mapping>::uninit();
            // The versioned C ABI initializes every field on success, including
            // the drop function, and rolls back fully on failed admission.
            match unsafe { evnc_uvpp_create(g.width as u32, g.height as u32, cap as u64, out.as_mut_ptr()) } {
                0 => {}
                -2 => return Err(Error::Budget), // unresolved/quarantined physical allocation
                status => return Ok((None, status)),
            }
            let map = unsafe { out.assume_init() };
            if map.owner.is_null() || map.pixels.is_null() || map.tables.is_null()
                || map.allocation > cap as u64 || map.allocation < (g.count() * SLOTS * SLOT_WORDS * 4) as u64 {
                return Err(Error::Allocation);
            }
            Ok((Some(Arc::new(map)), 0))
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (g, prefer_mapping);
            Ok((None, if prefer_mapping { -1 } else { -3 }))
        }
    }

    pub(super) fn bytes(&self) -> usize { self.allocation as usize }

    pub(super) fn alive(&self) -> bool {
        unsafe { (self.valid)(self.owner) == 1 }
    }

    /// The external parser already resolved all predictors. The encoder
    /// admits only complete, independent non-Match, non-cache destinations.
    /// SAFETY: slots belong to exclusively checked-out blocks until join.
    pub(super) unsafe fn start(self: &Arc<Self>, slots: &[u32; BLOCKS], encode: &EncodeBatch<'_>)
        -> Option<Flight> {
        let evidence = Qualification::for_device(self.device_key);
        if self.trial != 1 && !evidence.accepts(MAX_TASKS, Dependencies::default()) {
            return None;
        }
        let (begin, submit, join) = (self.begin_batch?, self.submit_batch?, self.join_batch?);
        let words = unsafe { begin(self.owner) };
        if words.is_null() { return None; }
        // C returns only the bounded, atom-disjoint coefficient region and
        // only when no device work still reads it. End borrow before submit.
        if !encode(unsafe { std::slice::from_raw_parts_mut(words, BATCH_WORDS) }, slots) {
            return None;
        }
        if unsafe { submit(self.owner) } != 0 { return None; }
        Some(Flight { arena: self.clone(), join: Some(join) })
    }

    /// Only the admitted single renderer may prepare a table. The C worker
    /// verifies no previous flight and validates every slot before submission.
    pub(super) unsafe fn write_table(&self, index: usize, entries: &[super::Entry]) {
        let start = HEADER_WORDS + index * entries.len();
        for (tile, entry) in entries.iter().enumerate() {
            let slot = entry.slot * entries.len() + tile;
            unsafe { self.tables.add(start + tile).write(slot as u32) };
        }
    }

    #[cfg(test)]
    pub(super) fn mock(g: Geometry) -> Arc<Self> {
        struct Storage(Vec<u32>, Vec<u32>);
        unsafe extern "C" fn release(ptr: *mut c_void) {
            unsafe { drop(Box::from_raw(ptr.cast::<Storage>())) }
        }
        unsafe extern "C" fn valid(_: *mut c_void) -> i32 { 1 }
        let mut data = Box::new(Storage(vec![0; g.count() * SLOTS * SLOT_WORDS],
            vec![0; HEADER_WORDS + g.count() * SLOTS]));
        Arc::new(Self {
            pixels: data.0.as_mut_ptr(), tables: data.1.as_mut_ptr(),
            owner: Box::into_raw(data).cast(), allocation: ceiling(g).unwrap() as u64, release, valid,
            device_key: [0; 3], trial: 0, begin_batch: None, submit_batch: None, join_batch: None,
        })
    }

    #[cfg(test)]
    pub(super) fn oracle_pixel(&self, g: Geometry, table: usize, x: usize, y: usize) -> u32 {
        let tile = (y / g.th) * g.cols + x / g.tw;
        let pitch = (g.width - (x / g.tw) * g.tw).min(g.tw);
        unsafe {
            let slot = *self.tables.add(HEADER_WORDS + table * g.count() + tile) as usize;
            *self.pixels.add(slot * SLOT_WORDS + (y % g.th) * pitch + x % g.tw)
        }
    }
}

pub(super) struct Flight {
    arena: Arc<Mapping>,
    join: Option<unsafe extern "C" fn(*mut c_void) -> i32>,
}
impl Flight {
    pub(super) fn finish(&mut self) -> Result<(), Error> {
        if let Some(join) = self.join.take() {
            if unsafe { join(self.arena.owner) } != 0 { return Err(Error::Untrusted); }
        }
        Ok(())
    }
}
impl Drop for Flight {
    fn drop(&mut self) {
        // Unwinding the CPU parser cannot return pending slots to the pool.
        let _ = self.finish();
    }
}

pub(super) struct Pixels {
    slice: NonNull<[u32]>,
    pub(super) arena: Option<Arc<Mapping>>,
}
// SAFETY: construction is confined to Store::allocate, with one disjoint
// range per (geometry, tile, slot). DerefMut always requires exclusive access.
unsafe impl Send for Pixels {}
unsafe impl Sync for Pixels {}

impl Pixels {
    pub(super) fn new(n: usize, index: usize, arena: Option<&Arc<Mapping>>) -> Result<Self, Error> {
        let slice = if let Some(map) = arena {
            assert!(n <= SLOT_WORDS);
            // SAFETY: C checked actual mapping length and zeroed the slots.
            // Clipped edge tiles remain tightly packed, not padded per row.
            let ptr = unsafe { map.pixels.add(index * SLOT_WORDS) };
            NonNull::slice_from_raw_parts(NonNull::new(ptr).ok_or(Error::Allocation)?, n)
        } else {
            NonNull::from(Box::leak(zero_pixels(n)?))
        };
        Ok(Self { slice, arena: arena.cloned() })
    }
}
impl Deref for Pixels {
    type Target = [u32];
    #[inline]
    fn deref(&self) -> &[u32] { unsafe { self.slice.as_ref() } }
}
impl DerefMut for Pixels {
    #[inline]
    fn deref_mut(&mut self) -> &mut [u32] { unsafe { self.slice.as_mut() } }
}
impl Drop for Pixels {
    fn drop(&mut self) {
        if self.arena.is_none() {
            // SAFETY: only the heap fallback was created from Box::leak.
            unsafe { drop(Box::from_raw(self.slice.as_ptr())) }
        }
    }
}

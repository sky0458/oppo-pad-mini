//! Bounded staging batch and exact copy-progress contract, independent of JNI.
//! A preview never consumes pixels or progress. The renderer must still prove
//! accepted queue submission, texture version, and final Lease acknowledgement.
use super::sparse_damage::{Plan, Rect};

pub(super) const MAX_CHUNKS: usize = 32;
// Largest usable pixel range. Only the UHD tiled bridge may request it.
pub(super) const MAX_STAGING: u32 = 32 * 1024 * 1024 - 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CaptureKey {
    pub capture: u64,
    pub epoch: u64,
    pub target: u64,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Cursor {
    region: usize,
    rows: u32,
}

/// C-compatible descriptor: tightly packed RGBA/BGRA pixels at byte offset.
/// Vulkan texel block alignment is 4 bytes for both supported formats.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[repr(C)]
pub struct Chunk {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
    pub offset: u32,
}

impl Chunk {
    fn of(rect: Rect, rows: u32, height: u32, offset: u32) -> Self {
        Self { x: rect.x, y: rect.y + rows, width: rect.w, height, offset }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PackError {
    InvalidCapacity,
    RowTooWide,
    InvalidProof,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Batch {
    key: CaptureKey,
    start: Cursor,
    end: Cursor,
    capacity: u32,
    chunks: [Chunk; MAX_CHUNKS],
    len: usize,
    bytes: u32,
    final_batch: bool,
}

impl Batch {
    pub fn chunks(&self) -> &[Chunk] { &self.chunks[..self.len] }
    pub fn bytes(&self) -> u32 { self.bytes }
    pub fn is_final(&self) -> bool { self.final_batch }
}

/// One trusted immutable plan and monotonically advancing cursor.
/// This is CPU copy progress only, not a GPU submission/visibility proof.
pub struct Transaction {
    key: CaptureKey,
    plan: Plan,
    cursor: Cursor,
}

impl Transaction {
    pub fn new(key: CaptureKey, plan: Plan) -> Option<Self> {
        if key.capture == 0 || key.epoch == 0 || key.target == 0 { return None; }
        Some(Self { key, plan, cursor: Cursor::default() })
    }

    pub fn complete(&self) -> bool {
        self.cursor.region == self.plan.regions().len() && self.cursor.rows == 0
    }

    pub fn preview(&self, capacity: u32) -> Result<Option<Batch>, PackError> {
        if !(4..=MAX_STAGING).contains(&capacity) { return Err(PackError::InvalidCapacity); }
        if self.complete() { return Ok(None); }
        let mut batch = Batch {
            key: self.key,
            start: self.cursor, end: self.cursor, capacity,
            chunks: [Chunk::default(); MAX_CHUNKS], len: 0, bytes: 0, final_batch: false,
        };
        let regions = self.plan.regions();
        while batch.end.region < regions.len() && batch.len < MAX_CHUNKS {
            let rect = regions[batch.end.region];
            let row_bytes = rect.w * 4; // planner bounds all dimensions by MAX_PIXELS
            let rows = ((capacity - batch.bytes) / row_bytes).min(rect.h - batch.end.rows);
            if rows == 0 {
                if batch.len == 0 { return Err(PackError::RowTooWide); }
                break;
            }
            batch.chunks[batch.len] = Chunk::of(rect, batch.end.rows, rows, batch.bytes);
            batch.bytes += row_bytes * rows; // rows were limited by remaining capacity
            batch.len += 1;
            batch.end.rows += rows;
            if batch.end.rows == rect.h {
                batch.end.region += 1;
                batch.end.rows = 0;
            }
        }
        batch.final_batch = batch.end.region == regions.len();
        Ok(Some(batch))
    }

    /// Revalidate exact descriptors and identity, not a caller's claimed final
    /// flag or cursor. Wrong byte count, replay, foreign capture/version, or
    /// different plan geometry never advances progress.
    pub fn accept(&mut self, batch: &Batch, copied: u32) -> Result<(), PackError> {
        if copied != batch.bytes || self.preview(batch.capacity)?.as_ref() != Some(batch) {
            return Err(PackError::InvalidProof);
        }
        self.cursor = batch.end;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::sparse_damage::Planner;

    fn rect(x: u32, y: u32, w: u32, h: u32) -> Rect { Rect { x, y, w, h } }
    fn key(capture: u64) -> CaptureKey { CaptureKey { capture, epoch: 2, target: 3 } }
    fn plan(w: u32, h: u32, rects: &[Rect]) -> Plan {
        let mut p = Planner::new(w, h, 0).unwrap();
        for &r in rects { assert!(p.add(r)); }
        p.finish()
    }
    fn transaction(w: u32, h: u32, rects: &[Rect]) -> Transaction {
        Transaction::new(key(1), plan(w, h, rects)).unwrap()
    }

    #[test]
    fn seed_bands_respect_actual_staging_capacity() {
        for (capacity, expected) in [(MAX_STAGING, 1), ((16 << 20) - 1024, 2), (16 << 20, 2), (8 << 20, 4), (2 << 20, 16)] {
            let mut t = transaction(3840, 2160, &[rect(0, 0, 3840, 2160)]);
            let mut rows = 0;
            let mut bytes = 0;
            let mut batches = 0;
            while let Some(b) = t.preview(capacity).unwrap() {
                assert_eq!(b.chunks().len(), 1);
                let chunk = b.chunks()[0];
                assert_eq!((chunk.x, chunk.y, chunk.width, chunk.offset), (0, rows, 3840, 0));
                rows += chunk.height;
                bytes += b.bytes();
                batches += 1;
                assert_eq!(b.is_final(), rows == 2160);
                t.accept(&b, b.bytes()).unwrap();
            }
            assert!(t.complete());
            assert_eq!((rows, bytes, batches), (2160, 33_177_600, expected));
        }
    }

    #[test]
    fn separated_regions_share_a_single_batch() {
        let mut t = transaction(3840, 2160, &[rect(0, 0, 16, 16), rect(3824, 2144, 16, 16)]);
        let b = t.preview(4096).unwrap().unwrap();
        assert_eq!(b.bytes(), 2048);
        assert_eq!(b.chunks(), &[
            Chunk { x: 0, y: 0, width: 16, height: 16, offset: 0 },
            Chunk { x: 3824, y: 2144, width: 16, height: 16, offset: 1024 },
        ]);
        assert!(b.is_final());
        t.accept(&b, 2048).unwrap();
        assert!(t.complete());
    }

    #[test]
    fn busy_preview_short_copy_replay_and_foreign_capture_cannot_advance() {
        let input = [rect(0, 0, 8, 8), rect(20, 20, 8, 8)];
        let mut t = transaction(32, 32, &input);
        let first = t.preview(64).unwrap().unwrap();
        assert_eq!(t.preview(64).unwrap().as_ref(), Some(&first));
        assert_eq!(t.accept(&first, 60), Err(PackError::InvalidProof));
        let other = Transaction::new(key(4), plan(32, 32, &input)).unwrap();
        let foreign = other.preview(64).unwrap().unwrap();
        assert_eq!(t.accept(&foreign, 64), Err(PackError::InvalidProof));
        let mut different = transaction(32, 32, &[rect(1, 0, 8, 8), input[1]]);
        let wrong = different.preview(64).unwrap().unwrap();
        assert_eq!(t.accept(&wrong, 64), Err(PackError::InvalidProof));
        different.accept(&wrong, 64).unwrap();
        t.accept(&first, 64).unwrap();
        assert_eq!(t.accept(&first, 64), Err(PackError::InvalidProof));
        let second = t.preview(64).unwrap().unwrap();
        assert_eq!(second.chunks()[0].y, 2);
        assert!(!t.complete());
    }

    #[test]
    fn reject_invalid_capacity_or_row_and_empty_transaction_has_no_copy() {
        let t = transaction(32, 32, &[rect(0, 0, 8, 8)]);
        for capacity in [0, 3, MAX_STAGING + 1] {
            assert_eq!(t.preview(capacity), Err(PackError::InvalidCapacity));
        }
        assert_eq!(t.preview(31), Err(PackError::RowTooWide));
        let empty = transaction(32, 32, &[]);
        assert!(empty.complete());
        assert_eq!(empty.preview(32).unwrap(), None);
        assert!(Transaction::new(key(0), plan(32, 32, &[])).is_none());
    }

    #[test]
    fn every_planned_pixel_is_packed_once_across_mixed_capacity_batches() {
        let input = [
            rect(1, 2, 7, 9), rect(40, 3, 6, 5), rect(3, 30, 9, 7),
            rect(45, 40, 11, 11), rect(15, 17, 3, 2),
        ];
        let p = plan(64, 64, &input);
        let mut expected = [false; 4096];
        for r in p.regions() {
            for y in r.y..r.y+r.h {
                for x in r.x..r.x+r.w { expected[(y*64+x) as usize] = true; }
            }
        }
        for capacity in [45, 64, 127, 512, MAX_STAGING] {
            let mut t = transaction(64, 64, &input);
            let mut seen = [false; 4096];
            while let Some(b) = t.preview(capacity).unwrap() {
                let mut offset = 0;
                for c in b.chunks() {
                    assert_eq!(c.offset, offset);
                    offset += c.width*c.height*4;
                    for y in c.y..c.y+c.height {
                        for x in c.x..c.x+c.width {
                            let index = (y*64+x) as usize;
                            assert!(!seen[index]);
                            seen[index] = true;
                        }
                    }
                }
                assert_eq!(offset, b.bytes());
                assert!(offset <= capacity);
                t.accept(&b, offset).unwrap();
                assert_eq!(b.is_final(), t.complete());
            }
            assert_eq!(seen, expected);
        }
    }
}

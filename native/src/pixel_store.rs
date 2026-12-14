//! Bounded single-writer, immutable committed tile versions. Slot storage is encapsulated in arena.rs.
//! Protocol history validation and transport reservation are caller responsibilities.
//! The store enforces initial coverage and poisons failed pixel transactions.
//! At most one renderer lease can coexist with the latest commit and the working version.
use std::mem::size_of;
use crate::mvs::decode_task::{BLOCKS as GPU_BLOCKS, EncodeBatch};
use std::sync::{Arc, Mutex, atomic::{AtomicBool, Ordering}};

pub mod flat;
mod tiled_staging;
pub(crate) use tiled_staging::MAX_STAGING_REGIONS;
mod arena;

const SLOTS: usize = 3;
pub const PIXEL_BUDGET: usize = 160 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Identity {
    pub session: u64,
    pub transport: u64,
    pub geometry: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Rect {
    pub x: usize,
    pub y: usize,
    pub w: usize,
    pub h: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Geometry,
    Budget,
    Allocation,
    Busy,
    NoTransaction,
    Sequence,
    Untrusted,
    Poisoned,
    Bounds,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Traffic {
    pub cow_bytes: u64,
    pub written_bytes: u64,
    pub changed_tiles: u64,
}

/// Exact writer-side operation counts. Entry updates count logical metadata
/// replacement/initialization, not machine instructions or DRAM traffic.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct VersionStats {
    pub begins: u64,
    pub commits: u64,
    pub aborts: u64,
    pub refreshes: u64,
    pub scanned_entries: u64,
    pub replaced_entries: u64,
    pub seeded_entries: u64,
    pub full_refreshes: u64,
    pub incremental_refreshes: u64,
    pub dense_fallbacks: u64,
}
impl VersionStats {
    pub fn since(self, previous: Self) -> Self {
        Self {
            begins: self.begins-previous.begins, commits: self.commits-previous.commits,
            aborts: self.aborts-previous.aborts, refreshes: self.refreshes-previous.refreshes,
            scanned_entries: self.scanned_entries-previous.scanned_entries,
            replaced_entries: self.replaced_entries-previous.replaced_entries,
            seeded_entries: self.seeded_entries-previous.seeded_entries,
            full_refreshes: self.full_refreshes-previous.full_refreshes,
            incremental_refreshes: self.incremental_refreshes-previous.incremental_refreshes,
            dense_fallbacks: self.dense_fallbacks-previous.dense_fallbacks,
        }
    }
}

// Separate COW storage granularity (up to 128x128) from damage granularity.
// Column/row bands retain the last write version, not just the last rectangle.
// Their Cartesian bounding rectangle can overestimate damage but cannot omit
// any changed pixel, even if the renderer skips arbitrarily many commits.
const DAMAGE_BAND: usize = 8;

struct Block {
    pixels: arena::Pixels,
    bands: Box<[u64]>,
    // Exact committed provenance only; never infer equality from historical
    // damage. None fences aborted and in-progress physical contents.
    committed_version: Option<u64>,
}

impl Block {
    fn new(r: Rect, index: usize, map: Option<&Arc<arena::Mapping>>) -> Result<Self, Error> {
        let n = r.w.div_ceil(DAMAGE_BAND) + r.h.div_ceil(DAMAGE_BAND);
        let mut bands = capacity(n)?;
        bands.resize(n, 0);
        Ok(Self { pixels: arena::Pixels::new(r.w*r.h, index, map)?, bands: bands.into_boxed_slice(),
            committed_version: Some(0) })
    }

    fn mark(&mut self, tile: Rect, r: Rect, sequence: u64) {
        let cols = tile.w.div_ceil(DAMAGE_BAND);
        let x = r.x-tile.x;
        let y = r.y-tile.y;
        self.bands[x/DAMAGE_BAND..=(x+r.w-1)/DAMAGE_BAND].fill(sequence);
        self.bands[cols+y/DAMAGE_BAND..=cols+(y+r.h-1)/DAMAGE_BAND].fill(sequence);
    }

    fn damage(&self, tile: Rect, since: u64) -> Option<Rect> {
        let cols = tile.w.div_ceil(DAMAGE_BAND);
        let (xs, ys) = self.bands.split_at(cols);
        let x0 = xs.iter().position(|&v| v>since)?*DAMAGE_BAND;
        let x1 = ((xs.iter().rposition(|&v| v>since)?+1)*DAMAGE_BAND).min(tile.w);
        let y0 = ys.iter().position(|&v| v>since)?*DAMAGE_BAND;
        let y1 = ((ys.iter().rposition(|&v| v>since)?+1)*DAMAGE_BAND).min(tile.h);
        Some(Rect { x: tile.x+x0, y: tile.y+y0, w: x1-x0, h: y1-y0 })
    }
}

#[derive(Clone)]
struct Entry {
    slot: usize,
    version: u64,
    block: Arc<Block>,
}

/// Writer-private change index for a table, including a table held by the reader.
/// Deduplicated entries are bounded by a quarter of the geometry (minimum one).
/// Saturation discards the index, never the information that full refresh is needed.
struct PendingRefresh {
    bits: Vec<u64>,
    indices: Vec<usize>,
    limit: usize,
    full: bool,
}
impl PendingRefresh {
    fn limit(n: usize) -> usize { (n/4).max(1) }
    fn reserved(n: usize) -> usize {
        n.div_ceil(64)*size_of::<u64>() + Self::limit(n)*size_of::<usize>() + 256
    }
    fn new(n: usize) -> Result<Self, Error> {
        let mut bits=capacity(n.div_ceil(64))?;
        bits.resize(n.div_ceil(64),0);
        let limit=Self::limit(n);
        Ok(Self{bits,indices:capacity(limit)?,limit,full:false})
    }
    fn clear(&mut self) {
        for i in self.indices.drain(..) {
            self.bits[i/64] &= !(1u64<<(i%64));
        }
        self.full=false;
    }
    fn record(&mut self, dirty: &[usize]) {
        if self.full { return; }
        // Dense shortcut: each transaction's dirty list contains unique indices.
        if dirty.len()>self.limit { self.clear(); self.full=true; return; }
        for &i in dirty {
            let mask=1u64<<(i%64);
            if self.bits[i/64]&mask!=0 { continue; }
            if self.indices.len()==self.limit {
                self.clear();self.full=true;return;
            }
            self.bits[i/64]|=mask;
            self.indices.push(i);
        }
    }
}

#[derive(Default)]
struct Version {
    table: usize,
    sequence: u64,
    entries: Vec<Entry>,
    // Max tile version in each geometry row. Immutable while published or leased.
    row_versions: Vec<u64>,
}

impl Version {
    fn new(entries: Vec<Entry>, rows: usize) -> Result<Self, Error> {
        let mut row_versions = capacity(rows)?;
        row_versions.resize(rows, 0);
        Ok(Self { table: 0, sequence: 0, entries, row_versions })
    }

    fn refresh_rows(&mut self, source: &Self) {
        self.row_versions.copy_from_slice(&source.row_versions);
    }

    /// Retired tables are private. Refresh only entries whose committed tile
    /// version differs, dropping all stale block references before any write.
    /// An aborted table is empty and must be seeded again.
    fn refresh_from(&mut self, source: &Self, stats: &mut VersionStats) {
        stats.refreshes += 1;
        stats.full_refreshes += 1;
        if self.entries.is_empty() {
            self.entries.extend(source.entries.iter().cloned());
            stats.seeded_entries += source.entries.len() as u64;
        } else {
            debug_assert_eq!(self.entries.len(), source.entries.len());
            let mut replaced = 0;
            for (entry, latest) in self.entries.iter_mut().zip(&source.entries) {
                if entry.version != latest.version {
                    *entry = latest.clone();
                    replaced += 1;
                }
            }
            stats.scanned_entries += source.entries.len() as u64;
            stats.replaced_entries += replaced;
        }
        self.refresh_rows(source);
        self.sequence = source.sequence;
    }

    fn refresh_pending(&mut self, source: &Self, pending: &mut PendingRefresh, stats: &mut VersionStats, cols:usize) {
        if self.entries.is_empty() || pending.full {
            if pending.full {stats.dense_fallbacks+=1;}
            self.refresh_from(source,stats);
        } else {
            stats.refreshes+=1;
            stats.incremental_refreshes+=1;
            stats.scanned_entries+=pending.indices.len() as u64;
            for &i in &pending.indices {
                let latest=&source.entries[i];
                if self.entries[i].version!=latest.version {
                    self.entries[i]=latest.clone();
                    stats.replaced_entries+=1;
                }
            }
            // The pending index contains every changed tile since this
            // retired version. Row maxima can change only in those rows.
            // No-op commits need no row copy. For larger batches retain the
            // contiguous copy instead of paying division for every tile.
            if pending.indices.len()<=4{
                for &i in &pending.indices{
                    let row=i/cols;
                    self.row_versions[row]=source.row_versions[row];
                }
            }else{
                self.refresh_rows(source);
            }
            self.sequence=source.sequence;
        }
        pending.clear();
    }
}

struct Published {
    mvs_dispatch: crate::parallel::DispatchStats,
    staging_dispatch: crate::parallel::DispatchStats,
    latest: Mutex<Option<Arc<Version>>>,
    leased: AtomicBool,
    geometry: Geometry,
    identity: Identity,
}

#[derive(Clone, Copy)]
struct Geometry {
    width: usize,
    height: usize,
    tw: usize,
    th: usize,
    cols: usize,
    rows: usize,
    tw_shift: u32,
    th_shift: u32,
}

impl Geometry {
    fn new(width: usize, height: usize, tw: usize, th: usize) -> Result<Self, Error> {
        if width == 0 || height == 0 || width > 16_384 || height > 16_384
            || width.checked_mul(height).is_none_or(|n| n > 16_777_216)
            || !(8..=128).contains(&tw) || !(8..=128).contains(&th)
            || !tw.is_power_of_two() || !th.is_power_of_two() {
            return Err(Error::Geometry);
        }
        Ok(Self { width, height, tw, th, cols: width.div_ceil(tw), rows: height.div_ceil(th),
            tw_shift: tw.trailing_zeros(), th_shift: th.trailing_zeros() })
    }

    fn rect(self, tile: usize) -> Rect {
        let x = tile % self.cols * self.tw;
        let y = tile / self.cols * self.th;
        Rect { x, y, w: self.tw.min(self.width - x), h: self.th.min(self.height - y) }
    }

    // Caller validated the complete, aligned 8x8 rectangle. Power-of-two
    // tile dimensions guarantee that it lies within one storage block.
    #[inline]
    fn mvs_span(self,r:Rect)->(usize,Rect,usize) {
        let tx=r.x>>self.tw_shift; let ty=r.y>>self.th_shift;
        let x=r.x&!(self.tw-1); let y=r.y&!(self.th-1);
        let b=Rect{x,y,w:self.tw.min(self.width-x),h:self.th.min(self.height-y)};
        (ty*self.cols+tx,b,(r.y-y)*b.w+r.x-x)
    }

    fn check(self, r: Rect) -> Result<(), Error> {
        if r.w == 0 || r.h == 0 || r.x >= self.width || r.y >= self.height
            || r.w > self.width - r.x || r.h > self.height - r.y {
            return Err(Error::Bounds);
        }
        Ok(())
    }

    fn count(self) -> usize { self.cols * self.rows }

    /// Exact pixel backing plus fixed-size metadata reservation. Allocator overhead
    /// is separately conservatively charged per allocation, not hidden in pixel bytes.
    fn reservation(self, prefer_mapping: bool) -> Result<usize, Error> {
        let pixels = self.width.checked_mul(self.height)
            .and_then(|n| n.checked_mul(size_of::<u32>() * SLOTS)).ok_or(Error::Budget)?;
        // Charge the band backing and one additional allocation conservatively
        // at full tile dimensions, including partially clipped edge tiles.
        let band_bytes = (self.tw.div_ceil(DAMAGE_BAND)+self.th.div_ceil(DAMAGE_BAND))*size_of::<u64>();
        let per_tile = size_of::<[Option<Arc<Block>>; SLOTS]>()
            + SLOTS * (size_of::<Entry>() + size_of::<Block>() + 2 * size_of::<usize>() + 128 + band_bytes + 128)
            + size_of::<usize>();
        // Shared allocation replaces, rather than supplements, the heap backing.
        // Preflight charges the ceiling; the native ledger also logs actual Vk bytes.
        let backing = arena::requested(self, prefer_mapping).unwrap_or(pixels);
        backing.checked_add(self.count().checked_mul(per_tile).ok_or(Error::Budget)?)
            // One fixed row index per version, including retired/leased tables.
            .and_then(|n| n.checked_add(SLOTS * (self.rows * size_of::<u64>() + size_of::<Vec<u64>>() + 128)))
            .and_then(|n| n.checked_add(self.width * size_of::<u32>()))
            .and_then(|n| n.checked_add(Trust::bytes(self)))
            .and_then(|n| n.checked_add(4096)).ok_or(Error::Budget)
    }
}

/// A zero-valued pixel is not proof of coverage. Keep two preallocated initial
/// coverage bitmaps until the first trusted baseline, then bypass them entirely.
/// A failed write cannot publish even if the caller accidentally requests commit.
struct Coverage {
    bits: Vec<u64>,
    missing: usize,
}
impl Coverage {
    fn new(n: usize) -> Result<Self, Error> {
        let mut bits = capacity(n.div_ceil(64))?;
        bits.resize(n.div_ceil(64), 0);
        Ok(Self { bits, missing: n })
    }
    fn copy_from(&mut self, other: &Self) {
        self.bits.copy_from_slice(&other.bits);
        self.missing = other.missing;
    }
    fn mark(&mut self, mut at: usize, end: usize) {
        while at < end {
            let n = (64 - at % 64).min(end - at);
            let mask = (u64::MAX >> (64 - n)) << (at % 64);
            let word = &mut self.bits[at / 64];
            self.missing -= (mask & !*word).count_ones() as usize;
            *word |= mask;
            at += n;
        }
    }
    fn contains(&self, mut at: usize, end: usize) -> bool {
        while at < end {
            let n = (64 - at % 64).min(end - at);
            let mask = (u64::MAX >> (64 - n)) << (at % 64);
            if self.bits[at / 64] & mask != mask { return false; }
            at += n;
        }
        true
    }
}
struct Trust {
    width: usize,
    complete: bool,
    failed: bool,
    committed: Coverage,
    working: Coverage,
}
impl Trust {
    fn bytes(g: Geometry) -> usize { 2 * (g.width * g.height).div_ceil(64) * size_of::<u64>() }
    fn new(g: Geometry) -> Result<Self, Error> {
        let n = g.width * g.height;
        Ok(Self { width: g.width, complete: false, failed: false,
            committed: Coverage::new(n)?, working: Coverage::new(n)? })
    }
    fn begin(&mut self) {
        self.failed = false;
        if !self.complete { self.working.copy_from(&self.committed); }
    }
    fn usable(&self) -> Result<(), Error> {
        if self.failed { Err(Error::Poisoned) } else { Ok(()) }
    }
    fn record_write(&mut self, r: Rect, result: Result<(), Error>) -> Result<(), Error> {
        if result.is_err() { self.failed = true; }
        else if !self.complete {
            for y in r.y..r.y + r.h {
                let start = y * self.width + r.x;
                self.working.mark(start, start + r.w);
            }
        }
        result
    }
    /// Bounds have already been validated by Geometry.
    fn check_source(&self, r: Rect) -> Result<(), Error> {
        self.usable()?;
        if !self.complete {
            for y in r.y..r.y + r.h {
                let start = y * self.width + r.x;
                if !self.working.contains(start, start + r.w) { return Err(Error::Untrusted); }
            }
        }
        Ok(())
    }
    fn validate_commit(&self, complete: bool) -> Result<(), Error> {
        self.usable()?;
        if (self.complete && !complete) || (complete && !self.complete && self.working.missing != 0) {
            return Err(Error::Untrusted);
        }
        Ok(())
    }
    fn commit(&mut self, complete: bool) {
        if !self.complete { std::mem::swap(&mut self.committed, &mut self.working); }
        self.complete = complete;
    }
    fn abort(&mut self) { self.failed = false; }
}

fn capacity<T>(n: usize) -> Result<Vec<T>, Error> {
    let mut v = Vec::new();
    v.try_reserve_exact(n).map_err(|_| Error::Allocation)?;
    Ok(v)
}

fn zero_pixels(n: usize) -> Result<Box<[u32]>, Error> {
    let mut v = capacity(n)?;
    v.resize(n, 0);
    Ok(v.into_boxed_slice())
}

/// The caller must charge reservation_bytes() against the transport-wide budget before
/// construction and keep it charged until both Store and all readers/leases are retired.
pub struct Store {
    g: Geometry,
    publication: Arc<Published>,
    // The pool owns all non-working blocks. A working block is moved out of its slot
    // into the exclusive working version, so subsequent writes need no locks/refcounts.
    pool: Vec<[Option<Arc<Block>>; SLOTS]>,
    versions: [Arc<Version>; SLOTS],
    current: usize,
    working: Option<usize>,
    // Own the retired table's vectors only while the transaction is open.
    // Their original Arc stays empty and cannot be acquired by the reader.
    draft: Version,
    dirty: Vec<usize>,
    row: Vec<u32>,
    trust: Trust,
    reservation: usize,
    mapping_admission: i32,
    traffic: Traffic,
    version_stats: VersionStats,
    pending_refresh: Option<[PendingRefresh; SLOTS]>,
}

impl Store {
    pub(crate) fn debug_mapping_requested() -> bool { arena::debug_requested() }

    pub fn required_bytes(width: usize, height: usize, tw: usize, th: usize) -> Result<usize, Error> {
        Geometry::new(width, height, tw, th)?.reservation(arena::debug_requested())
    }

    pub fn new(identity: Identity, width: usize, height: usize, tw: usize, th: usize,
               budget: usize) -> Result<Self, Error> {
        Self::new_with_refresh(identity,width,height,tw,th,budget,false)
    }

    /// Candidate selection happens at construction, never per MVS tile.
    pub fn required_bytes_with_refresh(width:usize,height:usize,tw:usize,th:usize,incremental:bool)->Result<usize,Error>{
        Self::required_bytes_with_backing(width,height,tw,th,incremental,arena::debug_requested())
    }

    pub(crate) fn required_bytes_with_backing(width:usize,height:usize,tw:usize,th:usize,
                incremental:bool,prefer_mapping:bool)->Result<usize,Error>{
        let g=Geometry::new(width,height,tw,th)?;
        g.reservation(prefer_mapping)?.checked_add(if incremental {SLOTS*PendingRefresh::reserved(g.count())}else{0}).ok_or(Error::Budget)
    }

    pub fn new_with_refresh(identity: Identity, width: usize, height: usize, tw: usize, th: usize,
                            budget:usize,incremental:bool)->Result<Self,Error>{
        Self::new_with_backing(identity,width,height,tw,th,budget,incremental,arena::debug_requested())
    }

    pub(crate) fn new_with_backing(identity:Identity,width:usize,height:usize,tw:usize,th:usize,
                budget:usize,incremental:bool,prefer_mapping:bool)->Result<Self,Error>{
        let g = Geometry::new(width, height, tw, th)?;
        let reservation = Self::required_bytes_with_backing(width,height,tw,th,incremental,prefer_mapping)?;
        if reservation > budget.min(PIXEL_BUDGET) { return Err(Error::Budget); }
        let (mapping, status) = arena::Mapping::open(g, prefer_mapping)?;
        let actual = if mapping.is_some() { reservation } else {
            Self::required_bytes_with_backing(width,height,tw,th,incremental,false)?
        };
        if actual > budget.min(PIXEL_BUDGET) { return Err(Error::Budget); }
        let mut store = Self::allocate(identity, g, actual, incremental, mapping)?;
        store.mapping_admission = status;
        Ok(store)
    }

    fn allocate(identity: Identity, g: Geometry, reservation: usize, incremental: bool,
                map: Option<Arc<arena::Mapping>>) -> Result<Self,Error> {
        let width = g.width;
        let n = g.count();
        let pending_refresh=if incremental {
            Some([PendingRefresh::new(n)?,PendingRefresh::new(n)?,PendingRefresh::new(n)?])
        }else{None};
        let mut pool = capacity(n)?;
        let mut initial = capacity(n)?;
        for tile in 0..n {
            let r = g.rect(tile);
            let make = |slot: usize| -> Result<Option<Arc<Block>>, Error> {
                Ok(Some(Arc::new(Block::new(r, slot*n+tile, map.as_ref())?)))
            };
            let slots = [make(0)?, make(1)?, make(2)?];
            initial.push(Entry { slot: 0, version: 0, block: slots[0].as_ref().unwrap().clone() });
            pool.push(slots);
        }
        let versions = [
            Arc::new(Version::new(initial, g.rows)?),
            Arc::new(Version::new(capacity(n)?, g.rows)?),
            Arc::new(Version::new(capacity(n)?, g.rows)?),
        ];
        let mut row = capacity(width)?;
        row.resize(width, 0);
        Ok(Self { g, pool, versions, current: 0, working: None, draft: Version::default(), dirty: capacity(n)?, row,
            trust: Trust::new(g)?, reservation, mapping_admission: -3, traffic: Traffic::default(),
            version_stats: VersionStats::default(), pending_refresh,
            publication: Arc::new(Published { latest: Mutex::new(None), leased: AtomicBool::new(false),
                geometry: g, identity, mvs_dispatch: Default::default(), staging_dispatch: Default::default() }) })
    }

    pub fn reservation_bytes(&self) -> usize { self.reservation }
    pub(crate) fn mapping_admission(&self) -> i32 { self.mapping_admission }
    pub(crate) fn mapping_owner(&self) -> usize {
        self.versions[self.current].entries[0].block.pixels.arena.as_ref().map_or(0, |a| a.owner as usize)
    }

    pub(crate) fn shared_bytes(&self) -> usize {
        self.versions[self.current].entries[0].block.pixels.arena.as_ref().map_or(0, |a| a.bytes())
    }
    pub fn traffic(&self) -> Traffic { self.traffic }
    pub fn version_stats(&self) -> VersionStats { self.version_stats }
    pub fn version_entry_bytes() -> usize { size_of::<Entry>() }
    /// Version 2: geometry-scoped store and pool dispatch counters, not transport deltas.
    pub(crate) fn diagnostic_snapshot(&self)->[u64;26]{
        let s=self.version_stats;
        let mut values = [0; 26];
        values[..16].copy_from_slice(&[2,u64::from(self.pending_refresh.is_some()),self.g.tw as u64,self.g.th as u64,
            self.g.count() as u64,self.reservation as u64,s.begins,s.commits,s.aborts,s.refreshes,
            s.scanned_entries,s.replaced_entries,s.seeded_entries,s.full_refreshes,
            s.incremental_refreshes,s.dense_fallbacks]);
        values[16..21].copy_from_slice(&self.publication.mvs_dispatch.snapshot());
        values[21..].copy_from_slice(&self.publication.staging_dispatch.snapshot());
        values
    }
    pub fn reader(&self) -> Reader { Reader(self.publication.clone()) }

    /// Permanently fence new readers before dropping a geometry. A successful
    /// CAS proves that no outstanding Lease retains any old tile table.
    pub(crate) fn retire_for_resize(&self) -> Result<(), Error> {
        self.publication.leased.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .map_err(|_| Error::Busy)?;
        *self.publication.latest.lock().unwrap() = None;
        Ok(())
    }

    fn ensure_live(&self) -> Result<(), Error> {
        if self.versions[self.current].entries[0].block.pixels.arena.as_ref().is_some_and(|a| !a.alive()) {
            return Err(Error::Untrusted);
        }
        Ok(())
    }

    pub fn begin(&mut self) -> Result<(), Error> {
        self.ensure_live()?;
        if self.working.is_some() { return Err(Error::Busy); }
        if self.versions[self.current].sequence == u64::MAX { return Err(Error::Sequence); }
        // Only the current published table can be acquired by a new reader.
        // Synchronize every reusable retired table to the current entries before
        // mutation: neither retired metadata nor a slow lease may strand a
        // fourth distinct block in a three-slot tile pool.
        let current = self.current;
        let mut free = None;
        for i in 0..SLOTS {
            if i == current { continue; }
            let (src, dst) = if current < i {
                let (a, b) = self.versions.split_at_mut(i);
                (&a[current], &mut b[0])
            } else {
                let (a, b) = self.versions.split_at_mut(current);
                (&b[0], &mut a[i])
            };
            if let Some(table) = Arc::get_mut(dst) {
                if let Some(pending)=self.pending_refresh.as_mut(){
                    table.refresh_pending(src,&mut pending[i],&mut self.version_stats,self.g.cols);
                }else{
                    table.refresh_from(src, &mut self.version_stats);
                }
                free = Some(i);
            }
        }
        let i = free.ok_or(Error::Busy)?;
        // Move the table headers, never the pixels. Check exclusivity once
        // here and once on return instead of atomically on every tile write.
        let table = Arc::get_mut(&mut self.versions[i]).expect("exclusive retired table");
        self.draft = std::mem::take(table);
        self.draft.table = i;
        self.draft.sequence += 1;
        self.working = Some(i);
        self.trust.begin();
        self.dirty.clear();
        self.version_stats.begins += 1;
        Ok(())
    }

    fn writable(&mut self, tile: usize, overwrite: bool) -> Result<&mut Block, Error> {
        self.working.ok_or(Error::NoTransaction)?;
        let v = &mut self.draft;
        let entry = &mut v.entries[tile];
        // begin() assigns current+1 after refreshing every retired table.
        // Only a first write assigns that sequence to an entry; abort clears
        // the table. Therefore a matching sequence proves writer ownership.
        if entry.version == v.sequence {
            debug_assert!(self.pool[tile][entry.slot].is_none());
            return Ok(Arc::get_mut(&mut entry.block).expect("exclusive working block"));
        }
        let slots = &mut self.pool[tile];
        debug_assert!(slots[entry.slot].is_some());
        let slot = slots.iter().position(|s| s.as_ref().is_some_and(|b| Arc::strong_count(b) == 1))
            .ok_or(Error::Busy)?;
        let block = slots[slot].take().expect("free slot");
        // Move the previous Arc into a local rather than cloning it. Install
        // the selected block first, then acquire its mutable reference once.
        let previous = std::mem::replace(entry, Entry { slot, version: v.sequence, block });
        v.row_versions[tile / self.g.cols] = v.sequence;
        self.dirty.push(tile);
        self.traffic.changed_tiles += 1;
        let next = Arc::get_mut(&mut entry.block).expect("exclusive free block");
        if !overwrite && next.committed_version != Some(previous.version) {
            next.pixels.copy_from_slice(&previous.block.pixels);
            next.bands.copy_from_slice(&previous.block.bands);
            self.traffic.cow_bytes += (next.pixels.len() * size_of::<u32>()) as u64;
        }
        next.committed_version = None;
        Ok(next)
    }

    /// A validated source rectangle; src stride counts u32 pixels. Bounds are checked
    /// before mutation. Full tile replacement avoids reading/copying the previous tile.
    /// An identical span does not take ownership or advance its tile version.
    pub fn write_rect(&mut self, r: Rect, src: &[u32], stride: usize) -> Result<(), Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.write_inner(r, src, stride);
        self.trust.record_write(r, result)
    }

    /// MVS aligned 8x8 write, preserving the same trust/poisoning contract
    /// as write_rect. Other rectangles use the generic reference path.
    #[inline]
    pub fn write_mvs_tile(&mut self, r: Rect, src: &[u32], stride: usize) -> Result<(), Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.write_mvs_inner(r, src, stride);
        self.trust.record_write(r, result)
    }

    /// Eight consecutive Full DCT tiles in one horizontal block. The prior
    /// pixels and bands are retained for unchanged columns and unmodified rows.
    pub(crate) fn write_mvs_row(&mut self, x:usize, y:usize, row:&[[u32;64];8])->Result<(), Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let r=Rect{x,y,w:64,h:8};
        if let Err(err)=self.g.check(r) { return self.trust.record_write(r,Err(err)); }
        if self.g.tw!=64 || self.g.th!=32 || x%64!=0 || y%8!=0 {
            for (col,src) in row.iter().enumerate() {
                self.write_mvs_tile(Rect{x:x+8*col,y,w:8,h:8},src,8)?;
            }
            return Ok(());
        }
        let (tile,_,start)=self.g.mvs_span(r);
        let old=&self.draft.entries[tile].block.pixels;
        let mut changed=0u32;
        for (col,src) in row.iter().enumerate() {
            if !Self::matches_mvs_64(old,start+8*col,src) { changed |= 1<<col; }
        }
        if changed!=0 {
            let seq=self.draft.sequence;
            let block=match self.writable(tile,false) {
                Ok(b)=>b,
                Err(err)=>return self.trust.record_write(r,Err(err)),
            };
            block.bands[8+(start>>9)]=seq;
            for (col,src) in row.iter().enumerate() {
                if changed & (1<<col) != 0 {
                    block.bands[col]=seq;
                    Self::copy_mvs_64(&mut block.pixels,start+8*col,src);
                }
            }
            self.traffic.written_bytes+=u64::from(changed.count_ones())*256;
        }
        self.trust.record_write(r,Ok(()))
    }

    /// Direct-to-pool parallel 64x32 block render & diff for large Full MVS
    /// strips. Workers write pixels straight into exclusive free pool blocks
    /// and compare against immutable `old` blocks while L1-hot, eliminating
    /// both intermediate block copies and 8 KiB COW copies.
    #[cfg(test)]
    pub(crate) fn render_full_mvs_blocks<F>(
        &mut self, x:usize, y:usize, blocks_x:usize, blocks_y:usize, render_block:&F,
    )->Result<(), Error>
    where F: Fn(usize, usize, &mut [u32; 2048]) + Sync,
    {
        self.render_full_mvs_blocks_with(x,y,blocks_x,blocks_y,render_block,||(),None).map(|_|())
    }

    #[inline(never)]
    pub(crate) fn render_full_mvs_blocks_with<F>(
        &mut self, x:usize, y:usize, blocks_x:usize, blocks_y:usize, render_block:&F,
        during:impl FnOnce(), encode:Option<&EncodeBatch<'_>>,
    )->Result<bool, Error>
    where F: Fn(usize, usize, &mut [u32; 2048]) + Sync,
    {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        if blocks_x==0 || blocks_y==0 { during(); return Ok(false); }
        let r=Rect{x,y,w:blocks_x*64,h:blocks_y*32};
        if let Err(err)=self.g.check(r) { self.trust.record_write(r,Err(err))?; return Err(err); }
        if self.g.tw!=64 || self.g.th!=32 || x%64!=0 || y%32!=0 {
            let mut scratch=[0u32;2048];
            for by in 0..blocks_y {
                for bx in 0..blocks_x {
                    render_block(bx,by,&mut scratch);
                    self.write_rect(Rect{x:x+bx*64,y:y+by*32,w:64,h:32},&scratch,64)?;
                }
            }
            during(); return Ok(false);
        }
        let total=blocks_x*blocks_y;
        let seq=self.draft.sequence;
        let cols=self.g.cols;
        let base_tx=x>>6;
        let base_ty=y>>5;

        // Checkout free exclusive blocks for every non-owned tile before dispatching workers.
        struct Job {
            tile:usize,
            bx:usize,
            by:usize,
            owned:bool,
            free_slot:usize,
            free_block:Option<Arc<Block>>,
            old_ptr:usize,
            dst_ptr:usize,
            col_mask:u8,
            row_mask:u8,
            changed:u8,
        }
        let mut jobs:Vec<Job>=Vec::with_capacity(total);
        let mut checkout_err:Option<Error>=None;
        'outer: for by in 0..blocks_y {
            let row_base=(base_ty+by)*cols+base_tx;
            for bx in 0..blocks_x {
                let tile=row_base+bx;
                let entry=&mut self.draft.entries[tile];
                if entry.version==seq {
                    let block=Arc::get_mut(&mut entry.block).expect("exclusive working block");
                    let ptr=block.pixels.as_mut_ptr() as usize;
                    jobs.push(Job{
                        tile,bx,by,owned:true,free_slot:entry.slot,free_block:None,
                        old_ptr:ptr,dst_ptr:ptr,col_mask:0,row_mask:0,changed:0,
                    });
                } else {
                    let slots=&mut self.pool[tile];
                    let Some(slot)=slots.iter().position(|s|s.as_ref().is_some_and(|b|Arc::strong_count(b)==1)) else {
                        checkout_err=Some(Error::Busy);
                        break 'outer;
                    };
                    let mut block=slots[slot].take().expect("free slot");
                    let old_ptr=entry.block.pixels.as_ptr() as usize;
                    let dst_ptr=Arc::get_mut(&mut block).expect("exclusive free block").pixels.as_mut_ptr() as usize;
                    jobs.push(Job{
                        tile,bx,by,owned:false,free_slot:slot,free_block:Some(block),
                        old_ptr,dst_ptr,col_mask:0,row_mask:0,changed:0,
                    });
                }
            }
        }
        if let Some(err)=checkout_err {
            for job in jobs {
                if let Some(block)=job.free_block {
                    self.pool[job.tile][job.free_slot]=Some(block);
                }
            }
            self.trust.record_write(r,Err(err))?; return Err(err);
        }

        // Never pass an already-mutated working block or a partial block to
        // the device. The first group is exclusively owned until its fence.
        let mut flight=encode.and_then(|encode| {
            let batch=jobs.get(..GPU_BLOCKS)?;
            let map=batch.first()?.free_block.as_ref()?.pixels.arena.as_ref()?;
            if batch.iter().any(|job|job.owned) { return None; }
            let slots=std::array::from_fn(|i| (batch[i].free_slot*self.g.count()+batch[i].tile) as u32);
            // SAFETY: pool.take + exclusive Arc proof above, disjoint full slots.
            unsafe {map.start(&slots,encode)}
        });
        let gpu_count=if flight.is_some(){GPU_BLOCKS}else{0};
        let jobs_ptr=jobs[gpu_count..].as_mut_ptr() as usize;
        let parallel=crate::parallel::measured(total-gpu_count,4,&|start,end|{
            // SAFETY: disjoint job slice `[start..end]`; every non-owned job writes to its
            // exclusive checked-out free block while reading immutable `old_ptr`, and every
            // owned job renders into a stack block before updating its exclusive block.
            let slice=unsafe{std::slice::from_raw_parts_mut((jobs_ptr as *mut Job).add(start),end-start)};
            for job in slice {
                if !job.owned {
                    let dst:&mut [u32;2048]=unsafe{&mut *(job.dst_ptr as *mut [u32;2048])};
                    let old:&[u32;2048]=unsafe{&*(job.old_ptr as *const [u32;2048])};
                    render_block(job.bx,job.by,dst);
                    let (cm,rm,ch)=Self::diff_full_64(old,dst);
                    job.col_mask=cm;
                    job.row_mask=rm;
                    job.changed=ch;
                } else {
                    let mut tmp=[0u32;2048];
                    render_block(job.bx,job.by,&mut tmp);
                    let cur:&mut [u32;2048]=unsafe{&mut *(job.dst_ptr as *mut [u32;2048])};
                    let (cm,rm,ch)=Self::diff_full_64(cur,&tmp);
                    if ch!=0 {
                        cur.copy_from_slice(&tmp);
                        job.col_mask=cm;
                        job.row_mask=rm;
                        job.changed=ch;
                    }
                }
            }
        },during,&self.publication.mvs_dispatch);

        if let Some(ref mut pending)=flight {
            if let Err(err)=pending.finish() {
                for job in jobs {
                    if let Some(block)=job.free_block {
                        self.pool[job.tile][job.free_slot]=Some(block);
                    }
                }
                self.trust.record_write(r,Err(err))?;
                return Err(err);
            }
            for job in &mut jobs[..gpu_count] {
                // SAFETY: completion includes host visibility/invalidate. Both
                // slots are now immutable for the existing exact damage oracle.
                let dst=unsafe{&*(job.dst_ptr as *const [u32;2048])};
                let old=unsafe{&*(job.old_ptr as *const [u32;2048])};
                (job.col_mask,job.row_mask,job.changed)=Self::diff_full_64(old,dst);
            }
        }

        for job in jobs {
            if job.changed==0 {
                if let Some(mut block)=job.free_block {
                    // Pixels were written during render; clear committed_version before returning to pool.
                    Arc::get_mut(&mut block).expect("exclusive free block").committed_version=None;
                    self.pool[job.tile][job.free_slot]=Some(block);
                }
                continue;
            }
            if let Some(mut block)=job.free_block {
                let entry=&mut self.draft.entries[job.tile];
                let preserve_bands=job.changed<32;
                let mut prev_bands=[0u64;12];
                if preserve_bands {
                    prev_bands.copy_from_slice(&entry.block.bands);
                }
                let next=Arc::get_mut(&mut block).expect("exclusive free block");
                next.committed_version=None;
                if preserve_bands {
                    next.bands.copy_from_slice(&prev_bands);
                }
                for col in 0..8 {
                    if job.col_mask&(1<<col)!=0 { next.bands[col]=seq; }
                }
                for band_y in 0..4 {
                    if job.row_mask&(1<<band_y)!=0 { next.bands[8+band_y]=seq; }
                }
                let _previous=std::mem::replace(entry,Entry{slot:job.free_slot,version:seq,block});
                self.draft.row_versions[job.tile/cols]=seq;
                self.dirty.push(job.tile);
                self.traffic.changed_tiles+=1;
            } else {
                let block=Arc::get_mut(&mut self.draft.entries[job.tile].block).expect("exclusive working block");
                for col in 0..8 {
                    if job.col_mask&(1<<col)!=0 { block.bands[col]=seq; }
                }
                for band_y in 0..4 {
                    if job.row_mask&(1<<band_y)!=0 { block.bands[8+band_y]=seq; }
                }
            }
            self.traffic.written_bytes+=u64::from(job.changed)*256;
        }
        self.trust.record_write(r,Ok(()))?;
        Ok(parallel)
    }

    #[inline]
    fn diff_full_64(old:&[u32;2048],src:&[u32;2048])->(u8,u8,u8) {
        let mut col_mask=0u8;
        let mut row_mask=0u8;
        let mut changed_tiles=0u8;
        for band_y in 0..4 {
            let row_base=band_y<<9;
            let mut row_changed=false;
            for col in 0..8 {
                if !Self::tile_matches_full_64(old,src,row_base+(col<<3)) {
                    col_mask|=1<<col;
                    row_changed=true;
                    changed_tiles+=1;
                }
            }
            if row_changed { row_mask|=1<<band_y; }
        }
        (col_mask,row_mask,changed_tiles)
    }

    #[inline]
    fn tile_matches_full_64(old:&[u32;2048],src:&[u32;2048],base:usize)->bool {
        old[base..base+8]==src[base..base+8]
            && ((old[base+64..base+72]==src[base+64..base+72])
                & (old[base+128..base+136]==src[base+128..base+136])
                & (old[base+192..base+200]==src[base+192..base+200])
                & (old[base+256..base+264]==src[base+256..base+264])
                & (old[base+320..base+328]==src[base+320..base+328])
                & (old[base+384..base+392]==src[base+384..base+392])
                & (old[base+448..base+456]==src[base+448..base+456]))
    }

    #[inline]
    fn write_mvs_inner(&mut self, r: Rect, src: &[u32], stride: usize) -> Result<(), Error> {
        if r.w != 8 || r.h != 8 || stride != 8 || (r.x | r.y) & 7 != 0 {
            return self.write_inner(r, src, stride);
        }
        self.g.check(r)?;
        let src: &[u32;64] = src.get(..64).ok_or(Error::Bounds)?
            .try_into().expect("checked complete tile");
        // Geometry guarantees power-of-two block dimensions >=8. An aligned
        // complete 8x8 rectangle is wholly within a single (possibly edge) block.
        let (tile,b,d0)=self.g.mvs_span(r);
        self.working.ok_or(Error::NoTransaction)?;
        let old = &self.draft.entries[tile].block.pixels;
        // Fixed eight-row loop; no variable-width chunks iterator or
        // division in the unchanged-tile path.
        let unchanged = if b.w == 64 {
            Self::matches_mvs_64(old,d0,src)
        } else {
            old[d0..].chunks(b.w).take(8).zip(src.chunks_exact(8))
                .all(|(row,pixels)| &row[..8]==pixels)
        };
        if unchanged {
            return Ok(());
        }
        let sequence=self.draft.sequence;
        self.write_changed_mvs(tile,b,r,d0,src,sequence)
    }

    // Production 64-wide storage blocks dominate aligned MVS writes.
    // A fixed-size checked span allows constant row offsets and eliminates
    // repeated variable-stride bounds arithmetic. No read past the final row.
    const MVS_64_SPAN: usize = 7*64+8;

    #[inline]
    fn matches_mvs_64(old:&[u32],start:usize,src:&[u32;64])->bool {
        let span:&[u32;Self::MVS_64_SPAN]=old[start..start+Self::MVS_64_SPAN]
            .try_into().expect("validated aligned tile span");
        // Keep the first-row exit for changed tiles. On cache hits, let the
        // other seven independent comparisons proceed without a midpoint branch.
        span[0..8]==src[0..8]
            && ((span[64..72]==src[8..16])
                & (span[128..136]==src[16..24])
                & (span[192..200]==src[24..32])
                & (span[256..264]==src[32..40])
                & (span[320..328]==src[40..48])
                & (span[384..392]==src[48..56])
                & (span[448..456]==src[56..64]))
    }

    #[inline]
    fn copy_mvs_64(dst:&mut[u32],start:usize,src:&[u32;64]) {
        let span:&mut[u32;Self::MVS_64_SPAN]=(&mut dst[start..start+Self::MVS_64_SPAN])
            .try_into().expect("validated aligned tile span");
        for y in 0..8 {
            span[y*64..y*64+8].copy_from_slice(&src[y*8..y*8+8]);
        }
    }

    // d0 is a validated, 8x8-aligned tile offset in a 64-wide block.
    // Eight column bands precede the row bands, including clipped bottom blocks.
    #[inline]
    fn mvs_64_bands(d0:usize)->(usize,usize) {
        ((d0 & 63) >> 3, 8 + (d0 >> 9))
    }

    #[inline]
    fn write_changed_mvs(&mut self,tile:usize,b:Rect,r:Rect,d0:usize,src:&[u32;64],sequence:u64)->Result<(),Error> {
        let block = self.writable(tile, b == r)?;
        // Aligned 8x8 changes exactly one column and one row damage band.
        if b.w==64 {
            let (column,row)=Self::mvs_64_bands(d0);
            block.bands[column]=sequence;
            block.bands[row]=sequence;
            Self::copy_mvs_64(&mut block.pixels,d0,src);
        }else{
            block.bands[(r.x-b.x)/8] = sequence;
            block.bands[b.w.div_ceil(8)+(r.y-b.y)/8] = sequence;
            for (row,pixels) in block.pixels[d0..].chunks_mut(b.w).take(8).zip(src.chunks_exact(8)){
                row[..8].copy_from_slice(pixels);
            }
        }
        self.traffic.written_bytes += 256;
        Ok(())
    }

    fn write_inner(&mut self, r: Rect, src: &[u32], stride: usize) -> Result<(), Error> {
        self.g.check(r)?;
        self.working.ok_or(Error::NoTransaction)?;
        if stride < r.w || (r.h - 1).checked_mul(stride).and_then(|n| n.checked_add(r.w))
            .is_none_or(|n| n > src.len()) { return Err(Error::Bounds); }
        for ty in r.y / self.g.th..=(r.y + r.h - 1) / self.g.th {
            for tx in r.x / self.g.tw..=(r.x + r.w - 1) / self.g.tw {
                let tile = ty * self.g.cols + tx;
                let b = self.g.rect(tile);
                let x = r.x.max(b.x);
                let y = r.y.max(b.y);
                let w = (r.x + r.w).min(b.x + b.w) - x;
                let h = (r.y + r.h).min(b.y + b.h) - y;
                let s0 = (y - r.y) * stride + x - r.x;
                let d0 = (y - b.y) * b.w + x - b.x;
                let old = &self.draft.entries[tile].block.pixels;
                if (0..h).all(|row| old[d0 + row*b.w..d0 + row*b.w+w]
                    == src[s0 + row*stride..s0 + row*stride+w]) { continue; }
                let sequence = self.draft.sequence;
                let write = Rect { x, y, w, h };
                let block = self.writable(tile, b == write)?;
                // Full overwrite marks every band; partial COW preserves the
                // preceding versions for bands outside the actual write span.
                block.mark(b, write, sequence);
                for row in 0..h {
                    block.pixels[d0 + row*b.w..d0 + row*b.w+w]
                        .copy_from_slice(&src[s0 + row*stride..s0 + row*stride+w]);
                }
                self.traffic.written_bytes += (w * h * size_of::<u32>()) as u64;
            }
        }
        Ok(())
    }

    /// Reads the current working state (including prior rectangles in this transaction).
    pub fn read_row(&self, x: usize, y: usize, dst: &mut [u32]) -> Result<(), Error> {
        self.g.check(Rect { x, y, w: dst.len(), h: 1 })?;
        self.working.ok_or(Error::NoTransaction)?;
        let v = &self.draft;
        self.trust.check_source(Rect { x, y, w: dst.len(), h: 1 })?;
        let mut pos = 0;
        while pos < dst.len() {
            let tile = y / self.g.th * self.g.cols + (x + pos) / self.g.tw;
            let b = self.g.rect(tile);
            let local = x + pos - b.x;
            let take = (b.w - local).min(dst.len() - pos);
            let start = (y - b.y) * b.w + local;
            dst[pos..pos + take].copy_from_slice(&v.entries[tile].block.pixels[start..start + take]);
            pos += take;
        }
        Ok(())
    }

    /// CopyRect memmove semantics across tile boundaries using the preallocated row.
    pub fn copy_rect(&mut self, src_x: usize, src_y: usize, dst: Rect) -> Result<(), Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.copy_inner(src_x, src_y, dst, false);
        self.trust.record_write(dst, result)
    }

    /// MVS spatial copy: snapshot a small source before any mutation.
    /// A single-block source is located once; cross-block and clipped sources
    /// retain the original read_row path and complete coverage checks.
    pub fn copy_mvs_tile(&mut self, src_x: usize, src_y: usize, dst: Rect) -> Result<(), Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.copy_inner(src_x, src_y, dst, true);
        self.trust.record_write(dst, result)
    }

    fn read_mvs_source(&self, source: Rect, pixels: &mut [u32;64]) -> bool {
        if source.w != 8 || source.h != 8 { return false; }
        let g = self.g;
        let tx = source.x / g.tw;
        let ty = source.y / g.th;
        let tile = ty*g.cols+tx;
        let b = Rect { x:tx*g.tw,y:ty*g.th,w:g.tw.min(g.width-tx*g.tw),h:g.th.min(g.height-ty*g.th) };
        let x = source.x-b.x;
        let y = source.y-b.y;
        if x+8>b.w || y+8>b.h { return false; }
        // Caller already validated the whole source and working transaction.
        let src = &self.draft.entries[tile].block.pixels;
        let start = y*b.w+x;
        for (row, dst) in src[start..].chunks(b.w).take(8).zip(pixels.chunks_exact_mut(8)) {
            dst.copy_from_slice(&row[..8]);
        }
        true
    }

    /// Compare aligned match tiles directly before creating a temporary
    /// snapshot. On a difference, snapshot once before mutation (including
    /// same-block copies) and write without repeating the comparison.
    // Both aligned spans were already validated by Geometry and copy_inner.
    // Fixed row offsets remove per-row variable-stride checks on the common
    // 64-wide storage geometry. Keep the first mismatch cheap.
    #[inline]
    fn matches_mvs_spans_64(src:&[u32],s0:usize,dst:&[u32],d0:usize)->bool {
        let a:&[u32;Self::MVS_64_SPAN]=src[s0..s0+Self::MVS_64_SPAN]
            .try_into().expect("validated source tile span");
        let b:&[u32;Self::MVS_64_SPAN]=dst[d0..d0+Self::MVS_64_SPAN]
            .try_into().expect("validated destination tile span");
        a[0..8]==b[0..8]
            && ((a[64..72]==b[64..72]) & (a[128..136]==b[128..136]) & (a[192..200]==b[192..200]))
            && ((a[256..264]==b[256..264]) & (a[320..328]==b[320..328])
                & (a[384..392]==b[384..392]) & (a[448..456]==b[448..456]))
    }

    #[inline]
    fn snapshot_mvs_64(src:&[u32],start:usize,pixels:&mut[u32;64]) {
        let span:&[u32;Self::MVS_64_SPAN]=src[start..start+Self::MVS_64_SPAN]
            .try_into().expect("validated source tile span");
        for y in 0..8 {
            pixels[y*8..y*8+8].copy_from_slice(&span[y*64..y*64+8]);
        }
    }

    #[inline]
    fn copy_aligned_mvs(&mut self,source:Rect,dst:Rect)->Result<(),Error> {
        let (st,sb,s0)=self.g.mvs_span(source);
        let (dt,db,d0)=self.g.mvs_span(dst);
        self.working.ok_or(Error::NoTransaction)?;
        let v=&self.draft;
        let src=&v.entries[st].block.pixels;
        let old=&v.entries[dt].block.pixels;
        let unchanged=if sb.w==64 && db.w==64 {
            Self::matches_mvs_spans_64(src,s0,old,d0)
        }else{
            (0..8).all(|y|src[s0+y*sb.w..s0+y*sb.w+8]==old[d0+y*db.w..d0+y*db.w+8])
        };
        if unchanged { return Ok(()); }
        let sequence=v.sequence;
        if st==dt && sb.w==64 {
            // Distinct aligned 8x8 spans within the same block never overlap.
            // A first write may move to a different COW block, but writable
            // preserves every source pixel (this cannot be a whole-block write).
            let block=self.writable(dt,false)?;
            let (column,row)=Self::mvs_64_bands(d0);
            block.bands[column]=sequence;
            block.bands[row]=sequence;
            for y in 0..8 {
                let from=s0+y*64;
                block.pixels.copy_within(from..from+8,d0+y*64);
            }
            self.traffic.written_bytes+=256;
            return Ok(());
        }
        let mut pixels=[0u32;64];
        if sb.w==64 {
            Self::snapshot_mvs_64(src,s0,&mut pixels);
        }else{
            for (y,row) in pixels.chunks_exact_mut(8).enumerate() {
                row.copy_from_slice(&src[s0+y*sb.w..s0+y*sb.w+8]);
            }
        }
        self.write_changed_mvs(dt,db,dst,d0,&pixels,sequence)
    }

    fn copy_inner(&mut self, src_x: usize, src_y: usize, dst: Rect, mvs: bool) -> Result<(), Error> {
        self.g.check(dst)?;
        let source = Rect { x: src_x, y: src_y, w: dst.w, h: dst.h };
        self.g.check(source)?;
        self.trust.check_source(source)?;
        if self.working.is_none() { return Err(Error::NoTransaction); }
        if source==dst { return Ok(()); }
        if mvs && dst.w==8 && dst.h==8 && (src_x|src_y|dst.x|dst.y)&7==0 {
            return self.copy_aligned_mvs(source,dst);
        }
        // MVS match tiles are at most 8x8. Snapshot the complete small source
        // before mutation, so overlap is safe and one rectangle write replaces
        // up to eight repeated tile comparisons/COW lookups.
        if dst.w <= 8 && dst.h <= 8 {
            let mut tile = [0u32; 64];
            if !mvs || !self.read_mvs_source(source, &mut tile) {
                for y in 0..dst.h {
                    self.read_row(src_x, src_y + y, &mut tile[y*dst.w..(y+1)*dst.w])?;
                }
            }
            return if mvs { self.write_mvs_inner(dst, &tile, dst.w) }
                else { self.write_inner(dst, &tile, dst.w) };
        }
        let mut row = std::mem::take(&mut self.row);
        let result = (|| {
            for n in 0..dst.h {
                let y = if dst.y > src_y { dst.h - 1 - n } else { n };
                self.read_row(src_x, src_y + y, &mut row[..dst.w])?;
                self.write_rect(Rect { x: dst.x, y: dst.y + y, w: dst.w, h: 1 }, &row[..dst.w], dst.w)?;
            }
            Ok(())
        })();
        self.row = row;
        result
    }

    fn return_table(&mut self, i: usize, committed: bool) {
        let v = &mut self.draft;
        for tile in self.dirty.drain(..) {
            let e = &mut v.entries[tile];
            if committed {
                Arc::get_mut(&mut e.block).expect("exclusive committed block")
                    .committed_version = Some(e.version);
            }
            self.pool[tile][e.slot] = Some(e.block.clone());
        }
        if !committed { v.entries.clear(); }
        *Arc::get_mut(&mut self.versions[i]).expect("exclusive retired table") = std::mem::take(v);
    }

    /// Called ONLY after the entire enclosing protocol update is validated. Before the
    /// initial complete baseline, commit(false) advances private state without publishing.
    /// Once trusted, an invalid update must be aborted and the codec state retired.
    /// Commit a complete wire update. Initial private commits may accumulate coverage;
    /// return zero until the store itself proves a complete baseline.
    // Conservative: any block written during the transaction may need
    // presentation, even if a later write restores its old pixels.
    pub(crate) fn has_working_damage(&self) -> bool { !self.dirty.is_empty() }

    pub fn commit_auto(&mut self) -> Result<u64, Error> {
        let complete = self.trust.complete || self.trust.working.missing == 0;
        let sequence = self.commit(complete)?;
        Ok(if complete { sequence } else { 0 })
    }

    pub fn commit(&mut self, complete_baseline: bool) -> Result<u64, Error> {
        let i = self.working.ok_or(Error::NoTransaction)?;
        self.ensure_live()?;
        self.trust.validate_commit(complete_baseline)?;
        // The selected table was refreshed before writing. All other tables
        // now lag precisely these committed dirty indices. A held table itself
        // is never touched; only its writer-private index changes.
        if let Some(pending)=self.pending_refresh.as_mut(){
            debug_assert!(!pending[i].full && pending[i].indices.is_empty());
            for (j,changes) in pending.iter_mut().enumerate(){
                if j!=i{changes.record(&self.dirty);}
            }
        }
        self.return_table(i, true);
        self.working = None;
        self.current = i;
        self.trust.commit(complete_baseline);
        self.version_stats.commits += 1;
        let sequence = self.versions[i].sequence;
        if complete_baseline {
            // Only a pointer exchange under this lock: renderer callbacks never hold it.
            *self.publication.latest.lock().unwrap() = Some(self.versions[i].clone());
        }
        Ok(sequence)
    }

    pub fn abort(&mut self) -> Result<(), Error> {
        let i = self.working.take().ok_or(Error::NoTransaction)?;
        self.trust.abort();
        self.return_table(i, false);
        self.version_stats.aborts += 1;
        Ok(())
    }
}

impl Drop for Store {
    fn drop(&mut self) {
        // Outstanding leases retain their pixels but no new lease can start.
        *self.publication.latest.lock().unwrap() = None;
    }
}

#[derive(Clone)]
pub struct Reader(Arc<Published>);

impl Reader {
    pub fn acquire(&self) -> Option<Lease> {
        if self.0.leased.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire).is_err() {
            return None;
        }
        let version = self.0.latest.lock().unwrap().clone();
        match version {
            Some(v) if v.entries[0].block.pixels.arena.as_ref().is_none_or(|a| a.alive()) =>
                Some(Lease { version: Some(v), owner: self.0.clone() }),
            _ => {
                self.0.leased.store(false, Ordering::Release);
                None
            }
        }
    }
}

/// Identity of an output after a successful complete apply. No public constructor.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Applied {
    identity: Identity,
    output: u64,
    sequence: u64,
}

pub struct Lease {
    version: Option<Arc<Version>>,
    owner: Arc<Published>,
}

impl Lease {
    /// Losing a shared device invalidates even an already-acquired capture.
    /// The pin guarantees memory lifetime, not validity of its contents.
    pub(crate) fn trusted(&self) -> bool {
        self.version.as_ref().is_some_and(|v| v.entries[0].block.pixels.arena
            .as_ref().is_none_or(|a| a.alive()))
    }

    /// SAFETY: called once by the owner-confined worker with no pending submission.
    /// The C caller must keep this exact capture pinned through the device fence.
    pub(crate) unsafe fn prepare_direct(&self, owner: *mut std::ffi::c_void) -> Option<usize> {
        let version = self.version.as_ref()?;
        let map = version.entries.first()?.block.pixels.arena.as_ref()?;
        if map.owner != owner || !map.alive() { return None; }
        unsafe { map.write_table(version.table, &version.entries) };
        Some(version.table)
    }

    pub fn sequence(&self) -> u64 { self.version.as_ref().unwrap().sequence }

    /// The visitor runs entirely outside the publication lock. Failed applications
    /// return no new token; retry with the last successfully applied token.
    /// The caller must invalidate its token if the target surface changes.
    pub fn apply<E>(&self, previous: Option<Applied>, output: u64,
                    mut visit: impl FnMut(Rect, &[u32]) -> Result<(), E>) -> Result<Applied, E> {
        let v = self.version.as_ref().unwrap();
        let since = previous.filter(|p| p.identity == self.owner.identity && p.output == output
            && p.sequence <= v.sequence).map(|p| p.sequence);
        for (tile, entry) in v.entries.iter().enumerate() {
            if since.is_none_or(|s| entry.version > s) {
                visit(self.owner.geometry.rect(tile), &entry.block.pixels)?;
            }
        }
        Ok(Applied { identity: self.owner.identity, output, sequence: v.sequence })
    }

    /// Crop-limited bounding damage for Android's single Dirty Rect contract.
    /// A missing output baseline needs exactly the crop; a union equal to the
    /// crop cannot grow further. Neither path scans irrelevant tile metadata.
    pub(crate) fn damage_bounds(&self, previous: Option<Applied>, output: u64, crop: Rect)
        -> Result<(Option<Rect>, Applied), Error> {
        self.damage_for_renderer::<false>(previous,output,crop)
    }

    /// A full-crop draw needs proof of change, not a merged upload bounding box.
    pub(crate) fn direct_damage(&self, previous: Option<Applied>, output: u64, crop: Rect)
        -> Result<(Option<Rect>, Applied), Error> {
        self.damage_for_renderer::<true>(previous,output,crop)
    }

    fn damage_for_renderer<const DIRECT:bool>(&self, previous: Option<Applied>, output: u64, crop: Rect)
        -> Result<(Option<Rect>, Applied), Error> {
        let g = self.owner.geometry;
        g.check(crop)?;
        let v = self.version.as_ref().unwrap();
        let token = Applied { identity: self.owner.identity, output, sequence: v.sequence };
        let since = previous.filter(|p| p.identity == token.identity && p.output == output
            && p.sequence <= v.sequence).map(|p| p.sequence);
        let Some(since) = since else { return Ok((Some(crop), token)); };
        if since == v.sequence { return Ok((None, token)); }
        let mut damage: Option<Rect> = None;
        let first_col = crop.x/g.tw;
        let last_col = (crop.x+crop.w-1)/g.tw;
        for ty in crop.y/g.th..=(crop.y+crop.h-1)/g.th {
            // All writes since the acknowledged sequence are represented by
            // the immutable row maximum, even across arbitrarily skipped commits.
            if v.row_versions[ty] <= since { continue; }
            let base = ty*g.cols;
            for tx in first_col..=last_col {
                let tile = base+tx;
                let entry = &v.entries[tile];
                if entry.version <= since { continue; }
                let rect = g.rect(tile);
                let r = entry.block.damage(rect, since).unwrap_or(rect);
                let x = r.x.max(crop.x);
                let y = r.y.max(crop.y);
                let right = (r.x+r.w).min(crop.x+crop.w);
                let bottom = (r.y+r.h).min(crop.y+crop.h);
                if right <= x || bottom <= y { continue; }
                if DIRECT { return Ok((Some(crop), token)); }
                let n = Rect { x, y, w: right-x, h: bottom-y };
                damage = Some(match damage {
                    None => n,
                    Some(d) => {
                        let x = d.x.min(n.x);
                        let y = d.y.min(n.y);
                        Rect { x, y, w: (d.x+d.w).max(n.x+n.w)-x, h: (d.y+d.h).max(n.y+n.h)-y }
                    }
                });
                if damage == Some(crop) { return Ok((damage, token)); }
            }
        }
        Ok((damage, token))
    }

    /// GPU clipped region enumeration. Keep the measured CPU
    /// damage_bounds fast path unchanged until a shared traversal is qualified.
    /// The callback receives absolute clipped rectangles from the immutable
    /// version, including skipped commits. A missing identity forces full seed.
    #[inline(never)]
    pub(crate) fn visit_gpu_damage(&self, previous: Option<Applied>, output: u64, crop: Rect,
                                  mut visit: impl FnMut(Rect)) -> Result<Applied, Error> {
        let g = self.owner.geometry;
        g.check(crop)?;
        let v = self.version.as_ref().unwrap();
        let token = Applied { identity: self.owner.identity, output, sequence: v.sequence };
        let since = previous.filter(|p| p.identity == token.identity && p.output == output
            && p.sequence <= v.sequence).map(|p| p.sequence);
        let Some(since) = since else { visit(crop); return Ok(token); };
        if since == v.sequence { return Ok(token); }
        let crop_right = crop.x + crop.w;
        let crop_bottom = crop.y + crop.h;
        let first_col = crop.x / g.tw;
        let last_col = (crop_right - 1) / g.tw;
        let row_x = first_col * g.tw;
        for ty in crop.y / g.th..=(crop_bottom - 1) / g.th {
            if v.row_versions[ty] <= since { continue; }
            let base = ty * g.cols;
            let y = ty * g.th;
            let h = g.th.min(g.height - y);
            let entries = &v.entries[base + first_col..=base + last_col];
            // Consecutive rectangles with identical vertical extent form one
            // exact horizontal run. Walk the validated row slice instead of
            // recovering row/column by division for every changed tile.
            let mut run: Option<Rect> = None;
            for (offset, entry) in entries.iter().enumerate() {
                if entry.version <= since { continue; }
                let x = row_x + offset * g.tw;
                let tile = Rect { x, y, w: g.tw.min(g.width - x), h };
                let r = entry.block.damage(tile, since).unwrap_or(tile);
                let x = r.x.max(crop.x);
                let y = r.y.max(crop.y);
                let right = (r.x + r.w).min(crop_right);
                let bottom = (r.y + r.h).min(crop_bottom);
                if x < right && y < bottom {
                    let next = Rect { x, y, w: right - x, h: bottom - y };
                    if let Some(last) = run.as_mut() {
                        if last.y == next.y && last.h == next.h && last.x + last.w == next.x {
                            last.w += next.w;
                            continue;
                        }
                    }
                    if let Some(last) = run.replace(next) { visit(last); }
                }
            }
            if let Some(last) = run { visit(last); }
        }
        Ok(token)
    }

    #[cfg(test)]
    /// Reference for differential tests: native output damage only. Keep the original whole-tile visitor for
    /// direct-buffer and reference outputs, whose copy contracts are unchanged.
    pub(crate) fn visit_damage(&self, previous: Option<Applied>, output: u64,
                               mut visit: impl FnMut(Rect)) -> Applied {
        let v = self.version.as_ref().unwrap();
        let since = previous.filter(|p| p.identity == self.owner.identity && p.output == output
            && p.sequence <= v.sequence).map(|p| p.sequence);
        for (tile, entry) in v.entries.iter().enumerate() {
            match since {
                None => visit(self.owner.geometry.rect(tile)),
                Some(s) if entry.version > s => {
                    let rect = self.owner.geometry.rect(tile);
                    // A changed entry always has both changed bands. A full
                    // tile fallback is conservative even if that invariant fails.
                    visit(entry.block.damage(rect, s).unwrap_or(rect));
                }
                _ => {}
            }
        }
        Applied { identity: self.owner.identity, output, sequence: v.sequence }
    }

    /// Visit exact contiguous source spans for a tightly packed BGRA staging
    /// rectangle. Destination offsets are relative to the region, in pixels.
    /// A validated region is covered once; no publication lock or allocation.
    pub(crate) fn visit_gpu_copy_spans(&self, region: Rect,
                                     mut visit: impl FnMut(usize, &[u32])) -> Result<usize, Error> {
        let g = self.owner.geometry;
        g.check(region)?;
        let v = self.version.as_ref().unwrap();
        let right = region.x + region.w;
        let bottom = region.y + region.h;
        let first_col = region.x / g.tw;
        let last_col = (right - 1) / g.tw;
        let first_x = first_col * g.tw;
        let last_x = last_col * g.tw;
        let left_offset = region.x - first_x;
        let first_width = g.tw - left_offset;
        let last_tile_w = g.tw.min(g.width - last_x);
        let last_width = right - last_x;
        let mut copied = 0;
        for ty in region.y / g.th..=(bottom - 1) / g.th {
            let tile_y = ty * g.th;
            let tile_h = g.th.min(g.height - tile_y);
            let top = region.y.max(tile_y);
            let rows = bottom.min(tile_y + tile_h) - top;
            let source_row = top - tile_y;
            let base = ty * g.cols;
            let entries = &v.entries[base + first_col..=base + last_col];
            if first_col == last_col {
                // A single column retains the original contiguous fast path.
                let source = source_row * last_tile_w + left_offset;
                let span = &entries[0].block.pixels[
                    source..source + (rows - 1)*last_tile_w + region.w];
                if region.w == last_tile_w {
                    visit(copied, span);
                    copied += span.len();
                } else {
                    for pixels in span.chunks(last_tile_w) {
                        visit(copied, &pixels[..region.w]);
                        copied += region.w;
                    }
                }
            } else {
                // Destination row-major order keeps writes to mapped staging
                // monotonically adjacent. Only the two edge columns are clipped.
                let first = &entries[0].block.pixels;
                let last = &entries[entries.len()-1].block.pixels;
                let middle = &entries[1..entries.len()-1];
                for row in source_row..source_row+rows {
                    let source = row*g.tw;
                    let start = source + left_offset;
                    visit(copied, &first[start..start+first_width]);
                    copied += first_width;
                    for entry in middle {
                        visit(copied, &entry.block.pixels[source..source+g.tw]);
                        copied += g.tw;
                    }
                    let tail = row*last_tile_w;
                    visit(copied, &last[tail..tail+last_width]);
                    copied += last_width;
                }
            }
        }
        Ok(copied)
    }

    /// Restore the system-expanded dirty rectangle from the immutable version.
    /// Visit only intersecting tiles, including unchanged tiles inside the rect.
    /// No publication lock or extra pixel storage is involved.
    pub(crate) fn apply_region(&self, region: Rect, output: u64,
                              mut visit: impl FnMut(Rect, &[u32])) -> Result<Applied, Error> {
        let g = self.owner.geometry;
        g.check(region)?;
        let v = self.version.as_ref().unwrap();
        let left=region.x/g.tw;
        let right=(region.x+region.w-1)/g.tw;
        for ty in region.y/g.th..=(region.y+region.h-1)/g.th {
            let y=ty*g.th;
            let h=g.th.min(g.height-y);
            let first=ty*g.cols+left;
            let mut x=left*g.tw;
            for entry in &v.entries[first..first+right-left+1] {
                let w=g.tw.min(g.width-x);
                visit(Rect{x,y,w,h}, &entry.block.pixels);
                x+=g.tw;
            }
        }
        Ok(Applied { identity: self.owner.identity, output, sequence: v.sequence })
    }
}

impl Drop for Lease {
    fn drop(&mut self) {
        // Release the old table before allowing the next renderer to claim a lease.
        drop(self.version.take());
        self.owner.leased.store(false, Ordering::Release);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;
    use std::thread;

    fn id() -> Identity { Identity { session: 1, transport: 2, geometry: 3 } }
    fn rect(x: usize, y: usize, w: usize, h: usize) -> Rect { Rect { x, y, w, h } }
    fn store() -> Store { Store::new(id(), 67, 39, 32, 16, PIXEL_BUDGET).unwrap() }
    fn snapshot(lease: &Lease, output: &mut [u32], previous: Option<Applied>, generation: u64) -> Applied {
        let geometry = lease.owner.geometry;
        assert_eq!(output.len(), geometry.width * geometry.height, "snapshot framebuffer size");
        lease.apply(previous, generation, |r, pixels| {
            for y in 0..r.h {
                let dst = (r.y + y)*geometry.width + r.x;
                output[dst..dst+r.w].copy_from_slice(&pixels[y*r.w..(y+1)*r.w]);
            }
            Ok::<_, ()>(())
        }).unwrap()
    }

    #[test]
    fn unified_mapped_slots_match_reference_and_survive_retirement() {
        let uhd = Geometry::new(3840,2160,64,32).unwrap();
        assert_eq!(arena::ceiling(uhd), Some(112*1024*1024));
        let g = Geometry::new(131,49,64,32).unwrap();
        let map = arena::Mapping::mock(g);
        let mut s = Store::allocate(id(),g,g.reservation(true).unwrap(),true,Some(map.clone())).unwrap();
        let r = s.reader();
        let all = rect(0,0,g.width,g.height);
        let first: Vec<_> = (0..g.width*g.height).map(|i| 0xff002233 ^ (i as u32)).collect();
        s.begin().unwrap(); s.write_rect(all,&first,g.width).unwrap(); s.commit(true).unwrap();
        let flight = r.acquire().unwrap();
        assert!(unsafe { flight.prepare_direct(std::ptr::null_mut()) }.is_none());
        let table = unsafe { flight.prepare_direct(map.owner) }.unwrap();
        for k in 1..=40 {
            s.begin().unwrap();
            s.write_rect(rect(63,31,68,18),&vec![k;68*18],68).unwrap();
            if k % 7 == 0 { s.abort().unwrap(); } else { s.commit(true).unwrap(); }
            assert!(r.acquire().is_none());
            for (i,p) in first.iter().enumerate() {
                assert_eq!(map.oracle_pixel(g,table,i%g.width,i/g.width), *p);
            }
        }
        drop(flight);
        let latest = r.acquire().unwrap();
        let index = unsafe { latest.prepare_direct(map.owner) }.unwrap();
        drop(s);
        assert!(r.acquire().is_none());
        assert_eq!(map.oracle_pixel(g,index,130,48), 40);
        assert_eq!(map.oracle_pixel(g,index,62,31), first[31*g.width+62]);
        drop(latest);
        assert_eq!(Arc::strong_count(&map),1);
    }

    #[test]
    fn incremental_refresh_matches_reference_across_abort_dense_and_long_lease() {
        for (tw,th) in [(8,8),(16,16),(16,32),(32,32),(64,64)] {
            let mut reference=Store::new(id(),67,39,tw,th,PIXEL_BUDGET).unwrap();
            let mut candidate=Store::new_with_refresh(id(),67,39,tw,th,PIXEL_BUDGET,true).unwrap();
            let mut seed=123456789u64;
            let mut old_ref=None;
            let mut old_candidate=None;
            let mut a=vec![0;67*39];
            let mut b=a.clone();
            let mut ta=None;
            let mut tb=None;
            let mut saved=Vec::new();
            for s in [&mut reference,&mut candidate] {
                s.begin().unwrap();s.write_rect(rect(0,0,67,39),&[0;67*39],67).unwrap();
                s.commit(false).unwrap();
                s.begin().unwrap();s.commit(true).unwrap();
            }
            for n in 1..=1100u32 {
                reference.begin().unwrap();candidate.begin().unwrap();
                seed=seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                let x=((seed>>32) as usize)%60;let y=((seed>>16) as usize)%32;
                for s in [&mut reference,&mut candidate] {
                    if n%29==0 {s.write_rect(rect(0,0,67,39),&[n;67*39],67).unwrap();}
                    else{
                        s.write_mvs_tile(rect(x,y,8,8),&[n;64],8).unwrap();
                        s.copy_mvs_tile(x,y,rect((x+3)%60,(y+5)%32,8,8)).unwrap();
                    }
                }
                if n%11==0{reference.abort().unwrap();candidate.abort().unwrap();}
                else{assert_eq!(reference.commit(true),candidate.commit(true));}
                assert_eq!(reference.traffic(),candidate.traffic());
                if n==10{
                    let ra=reference.reader().acquire().unwrap();
                    let rb=candidate.reader().acquire().unwrap();
                    ta=Some(snapshot(&ra,&mut a,None,1));tb=Some(snapshot(&rb,&mut b,None,1));
                    assert_eq!(a,b);saved=a.clone();old_ref=Some(ra);old_candidate=Some(rb);
                }else if n==1050{
                    let ra=old_ref.take().unwrap();let rb=old_candidate.take().unwrap();
                    snapshot(&ra,&mut a,None,1);snapshot(&rb,&mut b,None,1);
                    assert_eq!(a,saved);assert_eq!(b,saved);
                }else if old_ref.is_none(){
                    let ra=reference.reader().acquire().unwrap();let rb=candidate.reader().acquire().unwrap();
                    assert_eq!(ra.sequence(),rb.sequence());
                    let mut da=Vec::new();let mut db=Vec::new();
                    assert_eq!(ra.visit_damage(ta,1,|r|da.push(r)),rb.visit_damage(tb,1,|r|db.push(r)));
                    assert_eq!(da,db);
                    ta=Some(snapshot(&ra,&mut a,ta,1));tb=Some(snapshot(&rb,&mut b,tb,1));assert_eq!(a,b);
                    let mut full=vec![0;67*39];snapshot(&rb,&mut full,None,1);assert_eq!(full,b);
                }
            }
            let stats=candidate.version_stats();
            assert!(stats.incremental_refreshes>0&&stats.dense_fallbacks>0);
            assert_eq!(stats.begins,stats.commits+stats.aborts);
            assert_eq!(stats.refreshes,stats.full_refreshes+stats.incremental_refreshes);
            assert_eq!(candidate.reservation_bytes(),Store::required_bytes_with_refresh(67,39,tw,th,true).unwrap());
        }
    }

    #[test]
    fn incremental_refresh_pending_index_is_bounded_and_deduplicated() {
        let mut p=PendingRefresh::new(64).unwrap();
        for _ in 0..1000{p.record(&[0,1,2]);}
        assert_eq!(p.indices.len(),3);
        p.record(&(3..17).collect::<Vec<_>>());
        assert!(p.full&&p.indices.is_empty());
        p.record(&[42]);assert!(p.indices.is_empty());
        p.clear();p.record(&[42,42]);assert_eq!(p.indices,&[42]);
    }

    #[test]
    fn version_refresh_counters_distinguish_seed_scan_replace_and_abort() {
        let mut s = Store::new(id(), 16, 16, 8, 8, PIXEL_BUDGET).unwrap();
        s.begin().unwrap();
        let a = s.version_stats();
        assert_eq!((a.begins,a.refreshes,a.seeded_entries,a.scanned_entries,a.replaced_entries),(1,2,8,0,0));
        s.write_rect(rect(0,0,16,16), &[0;256],16).unwrap();
        s.write_mvs_tile(rect(0,0,8,8), &[1;64],8).unwrap();
        s.commit(true).unwrap();
        s.begin().unwrap();
        let b = s.version_stats().since(a);
        assert_eq!((b.begins,b.commits,b.refreshes,b.scanned_entries,b.replaced_entries,b.seeded_entries),(1,1,2,8,2,0));
        s.abort().unwrap();
        let c = s.version_stats();
        s.begin().unwrap();
        let d = s.version_stats().since(c);
        assert_eq!((d.refreshes,d.seeded_entries,d.scanned_entries,d.replaced_entries),(2,4,4,0));
        s.abort().unwrap();
        let final_stats=s.version_stats();
        assert_eq!(final_stats.begins,final_stats.commits+final_stats.aborts);
    }

    #[test]
    fn private_baseline_abort_and_unchanged_writes() {
        let mut s = store();
        let reader = s.reader();
        assert!(reader.acquire().is_none());
        assert_eq!(s.commit(true), Err(Error::NoTransaction));
        s.begin().unwrap();
        assert_eq!(s.begin(), Err(Error::Busy));
        s.write_rect(rect(0,0,67,39), &[7;67*39], 67).unwrap();
        s.commit(false).unwrap();
        assert!(reader.acquire().is_none());
        s.begin().unwrap();
        s.commit(true).unwrap();
        let lease = reader.acquire().unwrap();
        let mut out = vec![0;67*39];
        let applied = snapshot(&lease, &mut out, None, 1);
        assert!(out.iter().all(|&p| p == 7));
        assert!(reader.acquire().is_none());
        drop(lease);
        let traffic = s.traffic();
        s.begin().unwrap();
        s.write_rect(rect(1,1,2,2), &[7;4], 2).unwrap();
        assert_eq!(s.traffic(), traffic);
        s.write_rect(rect(1,1,2,2), &[9;4], 2).unwrap();
        assert_eq!(s.commit(false), Err(Error::Untrusted));
        s.abort().unwrap();
        let lease = reader.acquire().unwrap();
        assert_eq!(snapshot(&lease, &mut out, Some(applied), 1), applied);
        assert!(out.iter().all(|&p| p == 7));
    }

    #[test]
    fn slow_renderer_never_blocks_writer_and_latest_damage_is_complete() {
        let mut s = store();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39), &[1;67*39],67).unwrap();
        s.commit(true).unwrap();
        let reader = s.reader();
        let initial = reader.acquire().unwrap();
        let mut expected = vec![1;67*39];
        let (ready_tx, ready_rx) = mpsc::channel();
        let (finish_tx, finish_rx) = mpsc::channel();
        let slow = thread::spawn(move || {
            ready_tx.send(()).unwrap();
            finish_rx.recv().unwrap();
            let mut out = vec![0;67*39];
            let applied = snapshot(&initial, &mut out, None, 4);
            assert!(out.iter().all(|&p| p == 1));
            (applied, out)
        });
        ready_rx.recv().unwrap();
        for frame in 2..=120 {
            let x = (frame*13) % 60;
            let y = (frame*7) % 32;
            let value = frame as u32;
            s.begin().unwrap();
            s.write_rect(rect(x,y,7,7), &[value;49],7).unwrap();
            // A second write into the same private tile must not allocate/COW again.
            s.write_rect(rect(x,y,1,1), &[999],1).unwrap();
            for yy in y..y+7 { expected[yy*67+x..yy*67+x+7].fill(value); }
            expected[y*67+x] = 999;
            s.commit(true).unwrap();
            assert!(reader.acquire().is_none());
        }
        finish_tx.send(()).unwrap();
        let (applied, mut out) = slow.join().unwrap();
        let latest = reader.acquire().unwrap();
        snapshot(&latest, &mut out, Some(applied), 4);
        assert_eq!(out, expected);
    }

    #[test]
    fn copyrect_matches_memmove_and_validates_before_writing() {
        let mut s = store();
        let mut expected: Vec<u32> = (0..67*39).collect();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39), &expected,67).unwrap();
        for (sx,sy,dx,dy,w,h) in [(0,0,3,4,60,31),(7,7,0,0,50,25),(0,0,5,0,62,3)] {
            let before = expected.clone();
            for y in 0..h {
                expected[(dy+y)*67+dx..(dy+y)*67+dx+w]
                    .copy_from_slice(&before[(sy+y)*67+sx..(sy+y)*67+sx+w]);
            }
            s.copy_rect(sx,sy,rect(dx,dy,w,h)).unwrap();
        }
        s.commit(true).unwrap();
        for kind in 0..3 {
            s.begin().unwrap();
            let result = match kind {
                0 => s.write_rect(rect(66,38,2,1), &[1,2],2),
                1 => s.write_rect(rect(0,0,2,2), &[1,2,3],2),
                _ => s.copy_rect(66,0,rect(0,0,2,1)),
            };
            assert_eq!(result, Err(Error::Bounds));
            assert_eq!(s.commit(true), Err(Error::Poisoned));
            s.abort().unwrap();
        }
        let mut out = vec![0;67*39];
        snapshot(&s.reader().acquire().unwrap(), &mut out, None, 1);
        assert_eq!(expected,out);
    }

    #[test]
    fn refreshed_tables_release_stale_blocks_across_abort_and_held_lease() {
        let mut s = store();
        let reader = s.reader();
        let mut expected = vec![1u32;67*39];
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39), &expected,67).unwrap();
        s.commit(true).unwrap();
        let old = reader.acquire().unwrap();
        for frame in 2..=180 {
            let x = (frame*7)%60;
            let y = (frame*11)%32;
            s.begin().unwrap();
            s.write_rect(rect(x,y,7,7), &[frame as u32;49],7).unwrap();
            if frame%7==0 {
                s.abort().unwrap();
            } else {
                for yy in y..y+7 { expected[yy*67+x..yy*67+x+7].fill(frame as u32); }
                s.commit(true).unwrap();
            }
        }
        let mut output = vec![0;67*39];
        snapshot(&old,&mut output,None,1);
        assert!(output.iter().all(|&p|p==1));
        drop(old);
        let lease = reader.acquire().unwrap();
        snapshot(&lease,&mut output,None,1);
        assert_eq!(output,expected);
        let mut count=0;
        let applied = lease.apply_region(rect(31,15,2,2),1,|tile,pixels|{
            assert_eq!(pixels.len(),tile.w*tile.h);
            count+=1;
        }).unwrap();
        assert_eq!(count,4);
        assert_eq!(applied,lease.apply(None,1,|_,_|Ok::<_,()>(())).unwrap());
        assert_eq!(lease.apply_region(rect(66,38,2,1),1,|_,_|panic!("out of bounds")),Err(Error::Bounds));
    }

    #[test]
    fn fine_damage_survives_skipped_commits_abort_and_old_lease() {
        let mut s=Store::new(id(),67,39,64,32,PIXEL_BUDGET).unwrap();
        let reader=s.reader();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39),&[1;67*39],67).unwrap();
        s.commit(true).unwrap();
        let first=reader.acquire().unwrap();
        let mut baseline=Vec::new();
        let token=first.visit_damage(None,1,|r|baseline.push(r));
        assert_eq!(baseline.len(),4);
        for (r,v) in [(rect(1,1,1,1),2),(rect(23,17,2,1),3),(rect(64,38,3,1),4)] {
            s.begin().unwrap();
            s.write_rect(r,&[v;3],r.w).unwrap();
            s.commit(true).unwrap();
        }
        s.begin().unwrap();
        s.write_rect(rect(48,8,8,8),&[9;64],8).unwrap();
        s.abort().unwrap();
        // The old immutable lease must still contain its own baseline.
        let mut none=0;
        first.visit_damage(Some(token),1,|_|none+=1);
        assert_eq!(none,0);
        drop(first);
        let latest=reader.acquire().unwrap();
        let mut damage=Vec::new();
        let next=latest.visit_damage(Some(token),1,|r|damage.push(r));
        assert_eq!(damage,vec![rect(0,0,32,24),rect(64,32,3,7)]);
        let mut rebound=0;
        latest.visit_damage(Some(token),2,|_|rebound+=1);
        assert_eq!(rebound,4);
        drop(latest);
        s.begin().unwrap();
        s.write_rect(rect(8,8,1,1),&[5],1).unwrap();
        s.commit(true).unwrap();
        let latest=reader.acquire().unwrap();
        damage.clear();
        latest.visit_damage(Some(next),1,|r|damage.push(r));
        assert_eq!(damage,vec![rect(8,8,8,8)]);
    }

    #[test]
    fn cropped_damage_bounds_match_reference_across_versions_and_outputs() {
        let mut s=Store::new(id(),67,39,32,16,PIXEL_BUDGET).unwrap();
        let reader=s.reader();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39),&[1;67*39],67).unwrap();
        s.commit(true).unwrap();
        let first=reader.acquire().unwrap();
        let token=first.visit_damage(None,1,|_|{});
        drop(first);
        for (r,v) in [(rect(1,1,1,1),2),(rect(31,15,4,4),3),(rect(64,38,3,1),4)] {
            s.begin().unwrap();
            s.write_rect(r,&[v;16],r.w).unwrap();
            s.commit(true).unwrap();
        }
        s.begin().unwrap();
        s.write_rect(rect(48,8,8,8),&[9;64],8).unwrap();
        s.abort().unwrap();
        let latest=reader.acquire().unwrap();
        for crop in [rect(0,0,67,39),rect(7,7,30,20),rect(45,0,12,8),rect(63,31,4,8)] {
            for (prior,output) in [(None,1),(Some(token),1),(Some(token),2)] {
                let mut reference: Option<Rect>=None;
                let expected_token=latest.visit_damage(prior,output,|r|{
                    let x=r.x.max(crop.x);let y=r.y.max(crop.y);
                    let right=(r.x+r.w).min(crop.x+crop.w);
                    let bottom=(r.y+r.h).min(crop.y+crop.h);
                    if right<=x||bottom<=y{return;}
                    let n=rect(x,y,right-x,bottom-y);
                    reference=Some(match reference {
                        None=>n,
                        Some(d)=>{let x=d.x.min(n.x);let y=d.y.min(n.y);
                            rect(x,y,(d.x+d.w).max(n.x+n.w)-x,(d.y+d.h).max(n.y+n.h)-y)}
                    });
                });
                assert_eq!(latest.damage_bounds(prior,output,crop),Ok((reference,expected_token)));
                assert_eq!(latest.direct_damage(prior,output,crop),Ok((reference.map(|_|crop),expected_token)));
                assert_eq!(latest.damage_bounds(Some(expected_token),output,crop),Ok((None,expected_token)));
            }
        }
        assert_eq!(latest.damage_bounds(Some(token),1,rect(66,38,2,1)),Err(Error::Bounds));
    }

    #[test]
    fn incremental_refresh_sparse_rows_match_full_table_oracle(){
        let (w,h)=(257,129);
        let mut s=Store::new_with_refresh(id(),w,h,32,32,PIXEL_BUDGET,true).unwrap();
        s.begin().unwrap();
        s.write_rect(rect(0,0,w,h),&vec![1;w*h],w).unwrap();
        s.commit(true).unwrap();
        let reader=s.reader();
        for n in 0..80usize{
            let held=if n%4==0{reader.acquire()}else{None};
            for step in 0..3usize{
                s.begin().unwrap();
                for j in 0..(n+step)%8{
                    let x=((n*13+j*37+step*7)%w).min(w-1);
                    let y=((n*23+j*31+step*3)%h).min(h-1);
                    s.write_rect(rect(x,y,1,1),&[(2+n*3+step) as u32],1).unwrap();
                }
                if (n+step)%7==0{s.abort().unwrap();}else{s.commit(true).unwrap();}
                let v=&s.versions[s.current];
                for (row,entries) in v.entries.chunks(s.g.cols).enumerate(){
                    assert_eq!(v.row_versions[row],entries.iter().map(|e|e.version).max().unwrap());
                }
            }
            drop(held);
        }
    }

    #[test]
    fn gpu_region_visitor_matches_bounds_and_covers_skipped_commits_in_crop() {
        for incremental in [false, true] {
            let (w,h) = (257,129);
            let mut store = Store::new_with_refresh(id(),w,h,32,32,PIXEL_BUDGET,incremental).unwrap();
            let reader = store.reader();
            let full = rect(0,0,w,h);
            let crop = rect(1,1,255,127);
            store.begin().unwrap();
            store.write_rect(full,&vec![1;w*h],w).unwrap();
            store.commit(true).unwrap();
            let first = reader.acquire().unwrap();
            let mut seed = Vec::new();
            let token = first.visit_gpu_damage(None,9,crop,|r| seed.push(r)).unwrap();
            assert_eq!(seed, vec![crop]);
            drop(first);
            let changes = [rect(1,1,1,1), rect(255,127,1,1), rect(40,96,3,2)];
            for r in changes {
                store.begin().unwrap();
                store.write_rect(r,&vec![2;r.w*r.h],r.w).unwrap();
                store.commit(true).unwrap();
            }
            store.begin().unwrap();
            store.write_rect(rect(1,32,1,1),&[5],1).unwrap();
            store.abort().unwrap();
            store.begin().unwrap();
            store.commit(true).unwrap();
            let latest = reader.acquire().unwrap();
            let mut regions = Vec::new();
            let next = latest.visit_gpu_damage(Some(token),9,crop,|r| regions.push(r)).unwrap();
            assert!(regions.len() >= 2);
            assert!(regions.iter().all(|r| r.x >= crop.x && r.y >= crop.y
                && r.x+r.w <= crop.x+crop.w && r.y+r.h <= crop.y+crop.h));
            for r in changes {
                for y in r.y..r.y+r.h {
                    for x in r.x..r.x+r.w {
                        assert!(regions.iter().any(|v| x >= v.x && x < v.x+v.w && y >= v.y && y < v.y+v.h));
                    }
                }
            }
            assert!(!regions.iter().any(|r| r.x <= 1 && r.x+r.w > 1 && r.y <= 32 && r.y+r.h > 32));
            let bounds = latest.damage_bounds(Some(token),9,crop).unwrap().0.unwrap();
            let left = regions.iter().map(|r| r.x).min().unwrap();
            let top = regions.iter().map(|r| r.y).min().unwrap();
            let right = regions.iter().map(|r| r.x+r.w).max().unwrap();
            let bottom = regions.iter().map(|r| r.y+r.h).max().unwrap();
            assert_eq!(bounds,rect(left,top,right-left,bottom-top));
            let mut none = Vec::new();
            latest.visit_gpu_damage(Some(next),9,crop,|r| none.push(r)).unwrap();
            assert!(none.is_empty());
            let mut stale = Vec::new();
            latest.visit_gpu_damage(Some(next),10,crop,|r| stale.push(r)).unwrap();
            assert_eq!(stale,vec![crop]);
        }
    }

    #[test]
    fn gpu_damage_dense_runs_keep_exact_crop_and_sparse_holes() {
        let (w,h)=(513,129);
        let mut store=Store::new_with_refresh(id(),w,h,64,32,PIXEL_BUDGET,true).unwrap();
        let reader=store.reader();
        let full=rect(0,0,w,h);
        let crop=rect(3,5,w-4,h-6);
        store.begin().unwrap();
        store.write_rect(full,&vec![1;w*h],w).unwrap();
        store.commit(true).unwrap();
        let first=reader.acquire().unwrap();
        let baseline=first.visit_gpu_damage(None,9,crop,|r| assert_eq!(r,crop)).unwrap();
        drop(first);
        store.begin().unwrap();
        store.write_rect(full,&vec![2;w*h],w).unwrap();
        store.commit(true).unwrap();
        let dense=reader.acquire().unwrap();
        let mut runs=Vec::new();
        let next=dense.visit_gpu_damage(Some(baseline),9,crop,|r|runs.push(r)).unwrap();
        assert_eq!(runs,vec![rect(3,5,w-4,27),rect(3,32,w-4,32),
            rect(3,64,w-4,32),rect(3,96,w-4,32)]);
        drop(dense);
        store.begin().unwrap();
        for r in [rect(56,40,8,8),rect(64,40,8,8),rect(192,40,8,8),rect(248,48,8,8),rect(256,56,8,8)] {
            store.write_rect(r,&[3;64],8).unwrap();
        }
        store.commit(true).unwrap();
        let sparse=reader.acquire().unwrap();
        runs.clear();
        sparse.visit_gpu_damage(Some(next),9,crop,|r|runs.push(r)).unwrap();
        // Adjacent equal-height rectangles coalesce; gaps and unequal vertical
        // extents never get filled by the exact-run pass.
        assert_eq!(runs,vec![rect(56,40,16,8),rect(192,40,64,16),rect(256,56,8,8)]);
        // The middle block's band envelope already includes both writes.
        // The coalescer must not extend that envelope into the next tile.
    }

    #[test]
    fn gpu_staging_spans_cover_exact_pixels_without_overlap_or_padding_writes() {
        let mut state = 0xe37a_45c1_u32;
        let mut random = |limit: usize| {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            ((state >> 8) as usize) % limit
        };
        for (tw,th) in [(8,8),(16,32),(64,32),(128,64)] {
            for (w,h) in [(1,1),(259,133),(67,39)] {
                let mut store = Store::new_with_refresh(id(),w,h,tw,th,PIXEL_BUDGET,true).unwrap();
                let reader = store.reader();
                let full = rect(0,0,w,h);
                let pixels: Vec<u32> = (0..w*h).map(|i| 0x7f00_0000 | i as u32).collect();
                store.begin().unwrap();
                store.write_rect(full,&pixels,w).unwrap();
                store.commit(true).unwrap();
                let old = reader.acquire().unwrap();
                // An immutable retained lease must still copy its own version
                // after a newer full replacement has been committed.
                store.begin().unwrap();
                store.write_rect(full,&vec![0xff11_2233;w*h],w).unwrap();
                store.commit(true).unwrap();
                for trial in 0..64 {
                    let x = random(w);
                    let y = random(h);
                    let region = if trial == 0 { full } else {
                        rect(x,y,1+random(w-x),1+random(h-y))
                    };
                    let len = region.w*region.h;
                    let sentinel = 0xdead_beef;
                    let mut target = vec![sentinel;len+2];
                    let mut seen = vec![false;len];
                    let mut next = 0;
                    let copied = old.visit_gpu_copy_spans(region, |offset,span| {
                        // The mapped target is written once in strictly contiguous order.
                        assert_eq!(offset,next);
                        let end = offset+span.len();
                        next = end;
                        assert!(end <= len);
                        assert!(seen[offset..end].iter().all(|&v| !v));
                        seen[offset..end].fill(true);
                        target[offset+1..end+1].copy_from_slice(span);
                    }).unwrap();
                    assert_eq!(copied,len);
                    assert_eq!(next,len);
                    assert!(seen.iter().all(|&v| v));
                    assert_eq!(target[0],sentinel);
                    assert_eq!(target[len+1],sentinel);
                    for row in 0..region.h {
                        let start=(region.y+row)*w+region.x;
                        assert_eq!(&target[1+row*region.w..1+(row+1)*region.w],
                                   &pixels[start..start+region.w]);
                    }
                }
                assert_eq!(old.visit_gpu_copy_spans(rect(w,0,1,1), |_,_| panic!("invalid span")), Err(Error::Bounds));
            }
        }
    }

    #[test]
    fn gpu_row_walk_matches_reference_for_odd_crops_and_skipped_versions() {
        let mut state = 0x54a8_1bd3_u32;
        let mut random = |limit: usize| {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            ((state >> 8) as usize) % limit
        };
        for (tw, th) in [(8, 8), (16, 32), (64, 32), (128, 64)] {
            for incremental in [false, true] {
                let (w, h) = (259, 133);
                let full = rect(0, 0, w, h);
                let mut store = Store::new_with_refresh(id(), w, h, tw, th, PIXEL_BUDGET, incremental).unwrap();
                let reader = store.reader();
                store.begin().unwrap();
                store.write_rect(full, &vec![1; w*h], w).unwrap();
                store.commit(true).unwrap();
                let old = reader.acquire().unwrap();
                let baseline = old.visit_gpu_damage(None, 9, full, |_| {}).unwrap();
                // Retain the old lease while several committed/aborted
                // transactions build newer band versions.
                for step in 0..16 {
                    let x = random(w);
                    let y = random(h);
                    let rw = 1 + random((w-x).min(49));
                    let rh = 1 + random((h-y).min(37));
                    store.begin().unwrap();
                    store.write_rect(rect(x,y,rw,rh), &vec![step+2; rw*rh], rw).unwrap();
                    if step % 5 == 2 { store.abort().unwrap(); }
                    else { store.commit(true).unwrap(); }
                }
                drop(old);
                let lease = reader.acquire().unwrap();
                for trial in 0..64 {
                    let x = random(w);
                    let y = random(h);
                    let crop = if trial == 0 { full } else {
                        rect(x, y, 1+random(w-x), 1+random(h-y))
                    };
                    let mut expected: Vec<Rect> = Vec::new();
                    // Independent whole-table visitor uses Geometry::rect and
                    // no row skip; clip and coalesce its exact output.
                    let reference = lease.visit_damage(Some(baseline), 9, |r| {
                        let x = r.x.max(crop.x);
                        let y = r.y.max(crop.y);
                        let right = (r.x+r.w).min(crop.x+crop.w);
                        let bottom = (r.y+r.h).min(crop.y+crop.h);
                        if x >= right || y >= bottom { return; }
                        let next = rect(x,y,right-x,bottom-y);
                        if let Some(last) = expected.last_mut() {
                            if last.y == next.y && last.h == next.h && last.x+last.w == next.x {
                                last.w += next.w;
                                return;
                            }
                        }
                        expected.push(next);
                    });
                    let mut actual = Vec::new();
                    let token = lease.visit_gpu_damage(Some(baseline), 9, crop, |r| actual.push(r)).unwrap();
                    assert_eq!(token, reference);
                    assert_eq!(actual, expected, "geometry {tw}x{th}, crop {crop:?}");
                }
            }
        }
    }

    #[test]
    fn damage_row_index_preserves_skipped_versions_abort_and_retained_lease() {
        for incremental in [false, true] {
            let (w,h,tw,th)=(257,129,32,32);
            let mut store=Store::new_with_refresh(id(),w,h,tw,th,PIXEL_BUDGET,incremental).unwrap();
            let reader=store.reader();
            let crop=rect(0,0,w,h);
            store.begin().unwrap();
            store.write_rect(crop,&vec![1;w*h],w).unwrap();
            store.commit(true).unwrap();
            let old=reader.acquire().unwrap();
            let token=old.damage_bounds(None,1,crop).unwrap().1;
            assert_eq!(old.version.as_ref().unwrap().row_versions,vec![1;5]);
            for (r,value) in [(rect(1,1,1,1),2),(rect(40,96,1,1),3),
                (rect(256,128,1,1),4)] {
                store.begin().unwrap();
                store.write_rect(r,&[value],1).unwrap();
                store.commit(true).unwrap();
            }
            store.begin().unwrap();
            store.write_rect(rect(1,32,1,1),&[5],1).unwrap();
            store.abort().unwrap();
            // An empty commit must refresh retired metadata without resurrecting aborted damage.
            store.begin().unwrap();
            store.commit(true).unwrap();
            assert_eq!(old.version.as_ref().unwrap().row_versions,vec![1;5]);
            assert_eq!(old.damage_bounds(Some(token),1,crop).unwrap().0,None);
            drop(old);
            let latest=reader.acquire().unwrap();
            let v=latest.version.as_ref().unwrap();
            assert_eq!(v.row_versions,vec![2,1,1,3,4]);
            for (row,entries) in v.entries.chunks(store.g.cols).enumerate(){
                assert_eq!(v.row_versions[row],entries.iter().map(|e|e.version).max().unwrap());
            }
            assert_eq!(latest.damage_bounds(Some(token),1,crop).unwrap().0,Some(crop));
            assert_eq!(latest.damage_bounds(Some(token),1,rect(0,32,w,64)).unwrap().0,None);
            assert_eq!(latest.damage_bounds(Some(token),1,rect(32,96,32,32)).unwrap().0,
                Some(rect(40,96,8,8)));
            assert_eq!(latest.damage_bounds(Some(token),1,rect(256,128,1,1)).unwrap().0,
                Some(rect(256,128,1,1)));
            assert_eq!(latest.damage_bounds(Some(token),2,rect(0,32,w,64)).unwrap().0,
                Some(rect(0,32,w,64)));
            let latest_token=latest.damage_bounds(Some(token),1,crop).unwrap().1;
            drop(latest);
            store.begin().unwrap();
            store.write_rect(rect(1,32,1,1),&[6],1).unwrap();
            store.commit(true).unwrap();
            let latest=reader.acquire().unwrap();
            assert_eq!(latest.damage_bounds(Some(latest_token),1,crop).unwrap().0,
                Some(rect(0,32,8,8)));
        }
    }

    #[test]
    fn cow_reconciles_committed_pixels_and_invalidates_aborts() {
        for incremental in [false,true] {
            let (w,h)=(64,32);
            let whole=rect(0,0,w,h);
            let mut s=Store::new_with_refresh(id(),w,h,w,h,PIXEL_BUDGET,incremental).unwrap();
            let reader=s.reader();
            let mut expected=vec![1;w*h];
            s.begin().unwrap();
            s.write_rect(whole,&expected,w).unwrap();
            s.commit(true).unwrap();
            // Warm the physical slots before exercising partial COW.
            s.begin().unwrap();
            s.write_mvs_tile(rect(0,0,8,8),&[2;64],8).unwrap();
            s.commit(true).unwrap();
            for y in 0..8 {expected[y*w..y*w+8].fill(2);}
            let start=s.traffic().cow_bytes;
            s.begin().unwrap();
            s.write_mvs_tile(rect(8,0,8,8),&[3;64],8).unwrap();
            s.commit(true).unwrap();
            assert_eq!(s.traffic().cow_bytes-start,(w*h*4) as u64);
            for y in 0..8 {expected[y*w+8..y*w+16].fill(3);}
            let old=reader.acquire().unwrap();
            let old_expected=expected.clone();
            // Force abort pollution at a sequence subsequently reused.
            s.begin().unwrap();
            s.write_mvs_tile(rect(16,0,8,8),&[99;64],8).unwrap();
            s.abort().unwrap();
            s.begin().unwrap();
            s.write_mvs_tile(rect(24,0,8,8),&[4;64],8).unwrap();
            s.commit(true).unwrap();
            for y in 0..8 {expected[y*w+24..y*w+32].fill(4);}
            for n in 5..40u32 {
                s.begin().unwrap();
                let x=(n as usize%8)*8;
                let y=(n as usize%4)*8;
                s.write_mvs_tile(rect(x,y,8,8),&[n;64],8).unwrap();
                if n%7==0 {s.abort().unwrap();}
                else {
                    s.commit(true).unwrap();
                    for row in y..y+8 {expected[row*w+x..row*w+x+8].fill(n);}
                }
            }
            let mut output=vec![0;w*h];
            snapshot(&old,&mut output,None,1);
            assert_eq!(output,old_expected);
            drop(old);
            snapshot(&reader.acquire().unwrap(),&mut output,None,1);
            assert_eq!(output,expected);
            // A dense replacement needs no prior pixels at all.
            let before=s.traffic().cow_bytes;
            s.begin().unwrap();
            s.write_rect(whole,&[101;64*32],w).unwrap();
            s.commit(true).unwrap();
            assert_eq!(s.traffic().cow_bytes,before);
        }
    }

    #[test]
    fn exact_slot_reuse_skips_pristine_copy_but_never_reuses_aborted_contents() {
        for incremental in [false,true] {
            let (w,h)=(64,32);
            let tile=rect(0,0,w,h);
            let mut s=Store::new_with_refresh(id(),w,h,w,h,PIXEL_BUDGET,incremental).unwrap();
            s.begin().unwrap();
            s.write_rect(tile,&[0;64*32],w).unwrap();
            s.commit(true).unwrap();
            // All physical slots still have initial version 0, even though
            // trusted framebuffer sequence has advanced to 1.
            let old=s.reader().acquire().unwrap();
            s.begin().unwrap();
            s.write_mvs_tile(rect(0,0,8,8),&[99;64],8).unwrap();
            assert_eq!(s.traffic().cow_bytes,0);
            s.abort().unwrap();
            drop(old);
            s.begin().unwrap();
            s.write_mvs_tile(rect(8,0,8,8),&[7;64],8).unwrap();
            // The first eligible slot was polluted by the aborted write.
            assert_eq!(s.traffic().cow_bytes,(w*h*4) as u64);
            s.commit(true).unwrap();
            let mut output=vec![0;w*h];
            snapshot(&s.reader().acquire().unwrap(),&mut output,None,1);
            for y in 0..h {for x in 0..w {
                assert_eq!(output[y*w+x],if y<8&&(8..16).contains(&x){7}else{0});
            }}
        }
    }

    #[test]
    fn contiguous_cow_preserves_every_pixel_and_never_mutates_held_slot() {
        let (w,h)=(64,32);
        let tile=rect(0,0,w,h);
        for incremental in [false,true] {
            for write in [rect(0,0,8,8),rect(5,7,31,11),rect(56,24,8,8),tile] {
                let mut s=Store::new_with_refresh(id(),w,h,w,h,PIXEL_BUDGET,incremental).unwrap();
                s.begin().unwrap();
                s.write_rect(tile,&[7;64*32],w).unwrap();
                s.commit(true).unwrap();
                let old=s.reader().acquire().unwrap();
                let before=s.traffic().cow_bytes;
                s.begin().unwrap();
                s.write_rect(write,&vec![99;write.w*write.h],write.w).unwrap();
                s.commit(true).unwrap();
                assert_eq!(s.traffic().cow_bytes-before,if write==tile {0} else {(w*h*4) as u64});
                let mut output=vec![0;w*h];
                snapshot(&old,&mut output,None,1);
                assert!(output.iter().all(|&p|p==7));
                drop(old);
                snapshot(&s.reader().acquire().unwrap(),&mut output,None,1);
                for y in 0..h {for x in 0..w {
                    let inside=x>=write.x&&x<write.x+write.w&&y>=write.y&&y<write.y+write.h;
                    assert_eq!(output[y*w+x],if inside {99}else{7});
                }}
            }
        }
    }

    #[test]
    fn mvs_aligned_match_avoids_unchanged_writes_and_preserves_old_lease() {
        let (w,h)=(128,32);
        let mut s=Store::new_with_refresh(id(),w,h,64,32,PIXEL_BUDGET,true).unwrap();
        let mut expected=vec![0;w*h];
        for y in 0..8 {for x in 0..8 {expected[y*w+x]=(y*8+x+1) as u32;}}
        s.begin().unwrap();
        s.write_rect(rect(0,0,w,h),&expected,w).unwrap();
        s.commit(true).unwrap();
        let old=s.reader().acquire().unwrap();
        let before=s.traffic().written_bytes;
        s.begin().unwrap();
        s.copy_mvs_tile(0,0,rect(64,0,8,8)).unwrap();
        assert_eq!(s.traffic().written_bytes-before,256);
        s.copy_mvs_tile(0,0,rect(64,0,8,8)).unwrap();
        s.copy_mvs_tile(0,0,rect(0,0,8,8)).unwrap();
        assert_eq!(s.traffic().written_bytes-before,256);
        s.copy_mvs_tile(64,0,rect(72,0,8,8)).unwrap();
        assert_eq!(s.traffic().written_bytes-before,512);
        s.commit(true).unwrap();
        let mut actual=vec![0;w*h];
        snapshot(&old,&mut actual,None,1);
        assert_eq!(actual,expected);
        drop(old);
        for y in 0..8 {
            for x in 0..8 {let p=expected[y*w+x]; expected[y*w+64+x]=p;expected[y*w+72+x]=p;}
        }
        snapshot(&s.reader().acquire().unwrap(),&mut actual,None,1);
        assert_eq!(actual,expected);
    }

    #[test]
    fn mvs_same_block_copy_first_cow_matches_snapshot_oracle() {
        let (w,h)=(128,32);
        let initial:Vec<u32>=(0..w*h).map(|i| (i as u32).wrapping_mul(7919)).collect();
        let mut fast=Store::new_with_refresh(id(),w,h,64,32,PIXEL_BUDGET,true).unwrap();
        let mut oracle=Store::new_with_refresh(id(),w,h,64,32,PIXEL_BUDGET,true).unwrap();
        for s in [&mut fast,&mut oracle] {
            s.begin().unwrap();
            s.write_rect(rect(0,0,w,h),&initial,w).unwrap();
            s.commit(true).unwrap();
        }
        let old_fast=fast.reader().acquire().unwrap();
        let old_oracle=oracle.reader().acquire().unwrap();
        for frame in 0..4 {
            fast.begin().unwrap();oracle.begin().unwrap();
            let moves=if frame%2==0 {
                [(0,0,8,0),(16,0,8,0),(0,0,0,8),(0,16,0,8),(56,0,64,0)]
            }else{
                [(8,0,0,0),(8,0,16,0),(0,8,0,0),(0,8,0,16),(64,0,56,0)]
            };
            for (sx,sy,dx,dy) in moves {
                let dst=rect(dx,dy,8,8);
                fast.copy_mvs_tile(sx,sy,dst).unwrap();
                oracle.copy_rect(sx,sy,dst).unwrap();
                assert_eq!(fast.traffic(),oracle.traffic());
                // Repeating an already equal copy must not publish another change.
                let before=fast.traffic();
                fast.copy_mvs_tile(sx,sy,dst).unwrap();
                oracle.copy_rect(sx,sy,dst).unwrap();
                assert_eq!(fast.traffic(),before);
                assert_eq!(fast.traffic(),oracle.traffic());
            }
            if frame==1 {
                fast.abort().unwrap();oracle.abort().unwrap();
            }else{
                assert_eq!(fast.commit(true),oracle.commit(true));
            }
        }
        let mut a=vec![0;w*h];let mut b=a.clone();
        let ta=snapshot(&old_fast,&mut a,None,1);
        let tb=snapshot(&old_oracle,&mut b,None,1);
        assert_eq!(a,initial);assert_eq!(a,b);
        drop(old_fast);drop(old_oracle);
        let fa=fast.reader().acquire().unwrap();let fb=oracle.reader().acquire().unwrap();
        let mut da=Vec::new();let mut db=Vec::new();
        assert_eq!(fa.visit_damage(Some(ta),1,|r|da.push(r)),fb.visit_damage(Some(tb),1,|r|db.push(r)));
        assert_eq!(da,db);
        snapshot(&fa,&mut a,Some(ta),1);snapshot(&fb,&mut b,Some(tb),1);
        assert_eq!(a,b);
    }

    #[test]
    fn small_match_copy_preserves_overlap_and_edge_pixels() {
        let mut s=store();
        let mut expected:Vec<u32>=(0..67*39).collect();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39),&expected,67).unwrap();
        for (sx,sy,dx,dy,w,h) in [(28,12,31,15,8,8),(31,15,28,12,8,8),(60,32,64,36,3,3)] {
            let before=expected.clone();
            for y in 0..h {
                expected[(dy+y)*67+dx..(dy+y)*67+dx+w]
                    .copy_from_slice(&before[(sy+y)*67+sx..(sy+y)*67+sx+w]);
            }
            s.copy_rect(sx,sy,rect(dx,dy,w,h)).unwrap();
        }
        s.commit(true).unwrap();
        let mut output=vec![0;67*39];
        snapshot(&s.reader().acquire().unwrap(),&mut output,None,1);
        assert_eq!(output,expected);
    }

    #[test]
    fn mvs_fast_path_full_coverage_and_every_single_hole_have_exact_traffic() {
        for incremental in [false, true] {
            // 32 aligned tiles cover a 64x32 block. One unchanged tile leaves
            // a real hole even when every row and column damage band is dirty.
            for hole in 0..=32 {
                let mut store=Store::new_with_refresh(id(),64,32,64,32,PIXEL_BUDGET,incremental).unwrap();
                let initial:Vec<u32>=(1..=64*32).collect();
                let mut expected=initial.clone();
                store.begin().unwrap();
                store.write_rect(rect(0,0,64,32),&initial,64).unwrap();
                store.commit(true).unwrap();
                let reader=store.reader();
                let held=reader.acquire().unwrap();
                let mut output=vec![0;64*32];
                let previous=snapshot(&held,&mut output,None,1);
                let before=store.traffic();
                store.begin().unwrap();
                for step in 0..32 {
                    // A permutation visits each tile once, independently of wire order.
                    let tile=(step*13+7)%32;
                    let r=rect(tile%8*8,tile/8*8,8,8);
                    let mut pixels=[0;64];
                    for row in 0..8 {
                        let start=(r.y+row)*64+r.x;
                        let span=&mut expected[start..start+8];
                        if tile!=hole { for p in span.iter_mut() { *p^=0x00ff0080; } }
                        pixels[row*8..row*8+8].copy_from_slice(span);
                    }
                    store.write_mvs_tile(r,&pixels,8).unwrap();
                    let after=store.traffic();
                    store.write_mvs_tile(r,&pixels,8).unwrap();
                    assert_eq!(store.traffic(),after);
                }
                assert_eq!(store.commit(true),Ok(2));
                let traffic=store.traffic();
                assert_eq!(traffic.changed_tiles-before.changed_tiles,1);
                assert_eq!(traffic.written_bytes-before.written_bytes,if hole==32 {8192} else {7936});
                // Eager COW baseline. The future coverage experiment must
                // account for any saved bytes separately from pixel identity.
                assert_eq!(traffic.cow_bytes-before.cow_bytes,8192);
                assert_eq!(held.sequence(),1);
                snapshot(&held,&mut output,None,1);
                assert_eq!(output,initial);
                assert!(reader.acquire().is_none());
                drop(held);
                let latest=reader.acquire().unwrap();
                let block=&latest.version.as_ref().unwrap().entries[0].block;
                assert_eq!(block.bands.as_ref(),&[2;12]);
                snapshot(&latest,&mut output,Some(previous),1);
                assert_eq!(output,expected,"hole {hole}, incremental {incremental}");
            }
        }
    }

    #[test]
    fn mvs_fast_path_reads_working_holes_and_rejects_aborted_coverage() {
        for incremental in [false,true] {
            let (w,h)=(67,39);
            let mut store=Store::new_with_refresh(id(),w,h,64,32,PIXEL_BUDGET,incremental).unwrap();
            let initial:Vec<u32>=(1..=(w*h) as u32).collect();
            let mut expected=initial.clone();
            let mut output=vec![0;w*h];
            store.begin().unwrap();
            store.write_rect(rect(0,0,w,h),&initial,w).unwrap();
            store.commit(true).unwrap();
            let reader=store.reader();
            let held=reader.acquire().unwrap();
            let prior=snapshot(&held,&mut output,None,1);
            assert_eq!(store.retire_for_resize(),Err(Error::Busy));

            // A poisoned, fully overwritten block must supply no coverage or
            // pixels when the slot and working sequence are reused.
            store.begin().unwrap();
            for y in (0..32).step_by(8) {
                for x in (0..64).step_by(8) {
                    store.write_mvs_tile(rect(x,y,8,8),&[u32::MAX;64],8).unwrap();
                }
            }
            assert_eq!(store.write_mvs_tile(rect(64,32,8,8),&[0;64],8),Err(Error::Bounds));
            assert_eq!(store.commit(true),Err(Error::Poisoned));
            store.abort().unwrap();

            let before=store.traffic();
            store.begin().unwrap();
            store.write_mvs_tile(rect(8,0,8,8),&[9000;64],8).unwrap();
            for y in 0..8 { expected[y*w+8..y*w+16].fill(9000); }
            // Match reads an untouched source, then an already overwritten one.
            for (sx,dx) in [(0,16),(8,24)] {
                store.copy_mvs_tile(sx,0,rect(dx,8,8,8)).unwrap();
                for y in 0..8 { expected.copy_within(y*w+sx..y*w+sx+8,(y+8)*w+dx); }
            }
            // Overlapping CopyRect straddles changed and inherited pixels.
            store.copy_rect(4,0,rect(5,1,20,9)).unwrap();
            for y in (0..9).rev() { expected.copy_within(y*w+4..y*w+24,(y+1)*w+5); }
            for r in [rect(64,0,3,8),rect(0,32,8,7),rect(64,32,3,7)] {
                store.write_mvs_tile(r,&[8000;64],8).unwrap();
                for y in r.y..r.y+r.h { expected[y*w+r.x..y*w+r.x+r.w].fill(8000); }
            }
            for (y,row) in expected.chunks_exact(w).enumerate() {
                let mut working=[0;67];
                store.read_row(0,y,&mut working).unwrap();
                assert_eq!(working,row);
            }
            assert_eq!(store.commit(true),Ok(2));
            // Bottom right is wholly replaced. Right and bottom inherit
            // clipped rows or columns and have no hidden pitch padding.
            assert_eq!(store.traffic().cow_bytes-before.cow_bytes,4*(64*32+3*32+64*7));
            assert_eq!(store.traffic().changed_tiles-before.changed_tiles,4);
            snapshot(&held,&mut output,None,1);
            assert_eq!(output,initial);
            drop(held);
            let latest=reader.acquire().unwrap();
            snapshot(&latest,&mut output,Some(prior),1);
            assert_eq!(output,expected);
            assert_eq!(latest.damage_bounds(Some(prior),1,rect(48,16,16,16)).unwrap().0,None);
            assert_eq!(latest.damage_bounds(Some(prior),1,rect(65,33,2,6)).unwrap().0,Some(rect(65,33,2,6)));
            drop(latest);
            store.retire_for_resize().unwrap();
            assert!(reader.acquire().is_none());
        }
    }

    #[test]
    fn mvs_fast_path_batch_preserves_holes_versions_and_coverage() {
        for tw in [16,64,128] {
            let mut batch=Store::new(id(),128,32,tw,32,PIXEL_BUDGET).unwrap();
            let mut scalar=Store::new(id(),128,32,tw,32,PIXEL_BUDGET).unwrap();
            for s in [&mut batch,&mut scalar] {
                s.begin().unwrap();
                s.write_rect(rect(0,0,128,32),&[0;4096],128).unwrap();
                s.commit(true).unwrap();
            }
            let old=batch.reader().acquire().unwrap();
            for mask in 0u32..=255 {
                batch.begin().unwrap();
                scalar.begin().unwrap();
                let row=std::array::from_fn(|i|[(mask>>i)&1;64]);
                let y=(mask as usize%4)*8;
                batch.write_mvs_row(64,y,&row).unwrap();
                for (col,tile) in row.iter().enumerate() {
                    scalar.write_mvs_tile(rect(64+8*col,y,8,8),tile,8).unwrap();
                }
                for line in 0..32 {
                    let (mut a,mut b)=([0;128],[0;128]);
                    batch.read_row(0,line,&mut a).unwrap();
                    scalar.read_row(0,line,&mut b).unwrap();
                    assert_eq!(a,b);
                }
                if mask%7==0 {batch.abort().unwrap();scalar.abort().unwrap();}
                else {batch.commit(true).unwrap();scalar.commit(true).unwrap();}
            }
            drop(old);
            batch.begin().unwrap();
            assert!(batch.write_mvs_row(65,0,&[[0;64];8]).is_err());
            assert!(batch.commit(true).is_err());
        }
    }

    #[test]
    fn render_full_mvs_blocks_eliminates_cow_while_preserving_exact_pixels_bands_lease_owned_and_abort() {
        let mut fast=Store::new(id(),128,64,64,32,PIXEL_BUDGET).unwrap();
        let mut scalar=Store::new(id(),128,64,64,32,PIXEL_BUDGET).unwrap();
        let seed:Vec<u32>=(0..128*64).map(|i|0xff00_0000|(i as u32)).collect();
        for s in [&mut fast,&mut scalar] {
            s.begin().unwrap();
            s.write_rect(rect(0,0,128,64),&seed,128).unwrap();
            s.commit(true).unwrap();
        }
        let held_fast=fast.reader().acquire().unwrap();
        let held_scalar=scalar.reader().acquire().unwrap();
        // Test unchanged block, single-tile change, checkerboard, pre-owned block in same tx, full change, and abort rollback.
        for case in 0u32..6 {
            let cow_before_case=fast.traffic().cow_bytes;
            fast.begin().unwrap();
            scalar.begin().unwrap();
            if case==3 {
                // Pre-modify a tile in the same transaction to test the `owned == true` branch.
                let pre=[0xff11_2233u32;64];
                fast.write_mvs_tile(rect(64,0,8,8),&pre,8).unwrap();
                scalar.write_mvs_tile(rect(64,0,8,8),&pre,8).unwrap();
            }
            let mut block=[0u32;2048];
            for y in 0..32 {
                block[y*64..y*64+64].copy_from_slice(&seed[y*128+64..y*128+128]);
            }
            for band_y in 0..4 {
                for col in 0..8 {
                    let mutate=match case {
                        0 => false,
                        1 => band_y==2 && col==5,
                        2 => (band_y+col)%2==0,
                        3 => band_y==1 && col==3,
                        _ => true,
                    };
                    if mutate {
                        let base=band_y*512+col*8;
                        for r in 0..8 {
                            for c in 0..8 {
                                block[base+r*64+c]=0xffaa_0000|(((case as usize)<<12)|(band_y<<8)|(col<<4)|r) as u32;
                            }
                        }
                    }
                    let mut tile=[0u32;64];
                    let base=band_y*512+col*8;
                    for r in 0..8 { tile[r*8..r*8+8].copy_from_slice(&block[base+r*64..base+r*64+8]); }
                    scalar.write_mvs_tile(rect(64+col*8,band_y*8,8,8),&tile,8).unwrap();
                }
            }
            fast.render_full_mvs_blocks(64,0,1,1,&|bx,by,dst|{
                assert_eq!((bx,by),(0,0));
                dst.copy_from_slice(&block);
            }).unwrap();
            for line in 0..64 {
                let (mut a,mut b)=([0;128],[0;128]);
                fast.read_row(0,line,&mut a).unwrap();
                scalar.read_row(0,line,&mut b).unwrap();
                assert_eq!(a,b,"case={case} line={line}");
            }
            if case==5 {
                fast.abort().unwrap();
                scalar.abort().unwrap();
            } else {
                fast.commit(true).unwrap();
                scalar.commit(true).unwrap();
                assert_eq!(fast.traffic().written_bytes,scalar.traffic().written_bytes,"case={case}");
                assert_eq!(fast.traffic().changed_tiles,scalar.traffic().changed_tiles,"case={case}");
                if case!=3 {
                    assert_eq!(fast.traffic().cow_bytes,cow_before_case,"zero COW on full block overwrite case={case}");
                }
            }
        }
        // Held lease still sees original seed pixels untouched.
        let mut seen=vec![0u32;128*64];
        held_fast.apply(None,1,|r,p|{
            for y in 0..r.h { seen[(r.y+y)*128+r.x..(r.y+y)*128+r.x+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]); }
            Ok::<_,()>(())
        }).unwrap();
        assert_eq!(seen,seed);
        drop((held_fast,held_scalar));
    }

    #[test]
    fn mvs_fast_path_matches_generic_pixels_damage_traffic_and_held_lease() {
        for (tw,th) in [(8,8),(16,16),(16,32),(32,64),(64,32),(64,64),(128,128)] {
            let mut fast=Store::new(id(),67,39,tw,th,PIXEL_BUDGET).unwrap();
            let mut slow=Store::new(id(),67,39,tw,th,PIXEL_BUDGET).unwrap();
            let initial:Vec<u32>=(0..67*39).collect();
            for s in [&mut fast,&mut slow] {
                s.begin().unwrap();
                s.write_rect(rect(0,0,67,39),&initial,67).unwrap();
                s.commit(true).unwrap();
            }
            let old_fast=fast.reader().acquire().unwrap();
            let old_slow=slow.reader().acquire().unwrap();
            for frame in 1..=30 {
                fast.begin().unwrap();slow.begin().unwrap();
                for (r,stride) in [(rect(0,0,8,8),8),(rect(8,8,8,8),8),
                    (rect(56,24,8,8),8),(rect(29,13,8,8),8),(rect(64,32,3,7),8),
                    (rect(16,16,8,8),10)] {
                    let pixels=[frame;80];
                    fast.write_mvs_tile(r,&pixels,stride).unwrap();
                    slow.write_rect(r,&pixels,stride).unwrap();
                    let before=fast.traffic();
                    fast.write_mvs_tile(r,&pixels,stride).unwrap();
                    slow.write_rect(r,&pixels,stride).unwrap();
                    assert_eq!(before,fast.traffic());
                }
                for (sx,sy,dst) in [(0,0,rect(8,0,8,8)),(3,3,rect(8,8,8,8)),
                    (29,13,rect(24,8,8,8)),(56,24,rect(64,32,3,7))] {
                    fast.copy_mvs_tile(sx,sy,dst).unwrap();
                    slow.copy_rect(sx,sy,dst).unwrap();
                }
                assert_eq!(fast.traffic(),slow.traffic());
                if frame%7==0{fast.abort().unwrap();slow.abort().unwrap();}
                else{assert_eq!(fast.commit(true),slow.commit(true));}
            }
            let mut a=vec![0;67*39];let mut b=a.clone();
            let ta=snapshot(&old_fast,&mut a,None,1);
            let tb=snapshot(&old_slow,&mut b,None,1);
            assert_eq!(a,initial);assert_eq!(a,b);
            drop(old_fast);drop(old_slow);
            let fa=fast.reader().acquire().unwrap();let fb=slow.reader().acquire().unwrap();
            let mut da=Vec::new();let mut db=Vec::new();
            assert_eq!(fa.visit_damage(Some(ta),1,|r|da.push(r)),fb.visit_damage(Some(tb),1,|r|db.push(r)));
            assert_eq!(da,db);
            snapshot(&fa,&mut a,Some(ta),1);snapshot(&fb,&mut b,Some(tb),1);
            assert_eq!(a,b);
        }
    }

    #[test]
    fn mvs_fixed_stride_matches_and_copies_all_legal_tile_positions() {
        for height in [8,16,24,32,64,128] {
            let initial:Vec<u32>=(0..64*height).map(|n|(n as u32).wrapping_mul(7919)).collect();
            for y in (0..height).step_by(8) {
                for x in (0..64).step_by(8) {
                    let start=y*64+x;
                    assert_eq!(Store::mvs_64_bands(start),(x/8,8+y/8));
                    let original:[u32;64]=std::array::from_fn(|i|initial[start+i/8*64+i%8]);
                    assert!(Store::matches_mvs_64(&initial,start,&original));
                    let mut snapshot=[0;64];
                    Store::snapshot_mvs_64(&initial,start,&mut snapshot);
                    assert_eq!(snapshot,original);
                    // Compare different legal offsets, including the bottom/right edge.
                    let other=(height-8-y)*64+(56-x);
                    let mut paired=initial.clone();
                    Store::copy_mvs_64(&mut paired,other,&original);
                    assert!(Store::matches_mvs_spans_64(&initial,start,&paired,other));
                    for i in 0..64 {
                        let pixel=other+i/8*64+i%8;
                        paired[pixel]^=0xffffffff;
                        assert!(!Store::matches_mvs_spans_64(&initial,start,&paired,other));
                        paired[pixel]^=0xffffffff;
                    }
                    // Independent mismatch in every position, including the last
                    // row of the last legal span, not cumulative mutations.
                    for i in 0..64 {
                        let mut changed=original;
                        changed[i]^=0xffffffff;
                        assert!(!Store::matches_mvs_64(&initial,start,&changed));
                    }
                    let mut changed=original;
                    for i in [0,7,56,63] {
                        changed[i]^=0xffffffff;
                        assert!(!Store::matches_mvs_64(&initial,start,&changed));
                        let mut dst=initial.clone();
                        Store::copy_mvs_64(&mut dst,start,&changed);
                        assert!(Store::matches_mvs_64(&dst,start,&changed));
                        for (i,&pixel) in dst.iter().enumerate() {
                            let (px,py)=(i%64,i/64);
                            let expected=if (x..x+8).contains(&px)&&(y..y+8).contains(&py){
                                changed[(py-y)*8+px-x]
                            }else{initial[i]};
                            assert_eq!(pixel,expected);
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn mvs_fast_path_preserves_private_coverage_bounds_and_poisoning() {
        let mut s=Store::new(id(),16,16,16,16,PIXEL_BUDGET).unwrap();
        let r=rect(0,0,8,8);
        assert_eq!(s.write_mvs_tile(r,&[0;64],8),Err(Error::NoTransaction));
        s.begin().unwrap();
        assert_eq!(s.copy_mvs_tile(0,0,rect(8,0,8,8)),Err(Error::Untrusted));
        assert_eq!(s.commit_auto(),Err(Error::Poisoned));s.abort().unwrap();
        s.begin().unwrap();
        assert_eq!(s.write_mvs_tile(r,&[0;63],8),Err(Error::Bounds));
        assert_eq!(s.commit_auto(),Err(Error::Poisoned));s.abort().unwrap();
        s.begin().unwrap();
        assert_eq!(s.write_mvs_tile(rect(usize::MAX-7,0,8,8),&[0;64],8),Err(Error::Bounds));
        assert_eq!(s.commit_auto(),Err(Error::Poisoned));s.abort().unwrap();
        s.begin().unwrap();
        s.write_mvs_tile(r,&[0;64],8).unwrap();
        s.copy_mvs_tile(0,0,rect(8,0,8,8)).unwrap();
        s.copy_mvs_tile(0,0,rect(0,8,8,8)).unwrap();
        s.copy_mvs_tile(8,0,rect(8,8,8,8)).unwrap();
        assert_eq!(s.traffic(),Traffic::default());
        assert_eq!(s.commit_auto(),Ok(1));
        assert!(s.reader().acquire().is_some());
    }

    #[test]
    fn budget_and_failed_apply_and_retired_output() {
        let bytes = Store::required_bytes(67,39,32,16).unwrap();
        assert!(matches!(Store::new(id(),67,39,32,16,bytes-1),Err(Error::Budget)));
        assert!(matches!(Store::new(id(),0,39,32,16,bytes),Err(Error::Geometry)));
        assert!(matches!(Store::new(id(),16384,16384,32,16,PIXEL_BUDGET),Err(Error::Geometry)));
        // Geometrically valid 4096x4096 still exceeds three-plane budget.
        assert!(matches!(Store::new(id(),4096,4096,32,16,PIXEL_BUDGET),Err(Error::Budget)));
        let mut s = Store::new(id(),67,39,32,16,bytes).unwrap();
        assert_eq!(s.reservation_bytes(),bytes);
        let reader = s.reader();
        s.begin().unwrap();
        s.write_rect(rect(0,0,67,39), &[0;67*39],67).unwrap();
        s.commit(true).unwrap();
        let l = reader.acquire().unwrap();
        let a = l.apply(None,1,|_,_| Ok::<_,()>(())).unwrap();
        drop(l);
        s.begin().unwrap();
        s.write_rect(rect(0,0,1,1),&[17],1).unwrap();
        s.commit(true).unwrap();
        let l = reader.acquire().unwrap();
        assert_eq!(l.apply(Some(a),1,|_,_| Err("failed")),Err("failed"));
        let mut count=0;
        l.apply(Some(a),1,|_,_| {count+=1;Ok::<_,()>(())}).unwrap();
        assert_eq!(count,1);
        count=0;
        l.apply(Some(a),2,|_,_| {count+=1;Ok::<_,()>(())}).unwrap();
        assert_eq!(count,9);
        drop(s);
        assert_eq!(l.sequence(),2);
        drop(l);
        assert!(reader.acquire().is_none());
    }

    #[test]
    fn cow_preserves_full_overwrite_single_hole_held_lease_overlap_copy_and_abort_rollback() {
        let (w, h) = (128, 64);
        let mut s = Store::new(id(), w, h, 64, 32, PIXEL_BUDGET).unwrap();
        let mut oracle = flat::FlatStore::new(id(), w, h, 64, 32, PIXEL_BUDGET).unwrap();
        let reader = s.reader();
        let init: Vec<u32> = (0..w * h).map(|i| 0xff10_0000 | (i as u32)).collect();
        s.begin().unwrap();
        oracle.begin().unwrap();
        s.write_rect(rect(0, 0, w, h), &init, w).unwrap();
        oracle.write_rect(rect(0, 0, w, h), &init, w).unwrap();
        assert_eq!(s.commit(true), Ok(1));
        assert_eq!(oracle.commit(true), Ok(1));

        // 1. Hold old lease while fully overwriting block (0,0) via 32 MVS tiles.
        let held = reader.acquire().unwrap();
        s.begin().unwrap();
        oracle.begin().unwrap();
        for ty in 0..4 {
            for tx in 0..8 {
                let r = rect(tx * 8, ty * 8, 8, 8);
                let fill = [0xff20_0000 | ((ty * 8 + tx) as u32); 64];
                s.write_mvs_tile(r, &fill, 8).unwrap();
                oracle.write_rect(r, &fill, 8).unwrap();
            }
        }
        assert_eq!(s.commit(true), Ok(2));
        assert_eq!(oracle.commit(true), Ok(2));
        let mut snap = vec![0u32; w * h];
        snapshot(&held, &mut snap, None, 1);
        assert_eq!(snap, init);
        drop(held);

        // 2. Partial overwrite + unchanged tile + unaligned & aligned overlapping copy + read_row.
        let held2 = reader.acquire().unwrap();
        let mut snap2 = vec![0u32; w * h];
        snapshot(&held2, &mut snap2, None, 1);
        s.begin().unwrap();
        oracle.begin().unwrap();
        s.write_mvs_tile(rect(0, 0, 8, 8), &[0xff30_0001; 64], 8).unwrap();
        oracle.write_rect(rect(0, 0, 8, 8), &[0xff30_0001; 64], 8).unwrap();
        s.write_mvs_tile(rect(8, 0, 8, 8), &[0xff30_0002; 64], 8).unwrap();
        oracle.write_rect(rect(8, 0, 8, 8), &[0xff30_0002; 64], 8).unwrap();
        s.write_mvs_tile(rect(16, 0, 8, 8), &[0xff20_0002; 64], 8).unwrap();
        oracle.write_rect(rect(16, 0, 8, 8), &[0xff20_0002; 64], 8).unwrap();
        s.copy_mvs_tile(4, 0, rect(12, 0, 8, 8)).unwrap();
        oracle.copy_rect(4, 0, rect(12, 0, 8, 8)).unwrap();
        s.copy_mvs_tile(56, 24, rect(0, 8, 8, 8)).unwrap();
        oracle.copy_rect(56, 24, rect(0, 8, 8, 8)).unwrap();
        let mut row_s = vec![0u32; 64];
        let mut row_o = vec![0u32; 64];
        s.read_row(0, 0, &mut row_s).unwrap();
        oracle.read_row(0, 0, &mut row_o).unwrap();
        assert_eq!(row_s, row_o);
        assert_eq!(s.commit(true), Ok(3));
        assert_eq!(oracle.commit(true), Ok(3));
        snapshot(&held2, &mut snap, None, 1);
        assert_eq!(snap, snap2);
        drop(held2);
        let mut cur_s = vec![0u32; w * h];
        let mut cur_o = vec![0u32; w * h];
        snapshot(&reader.acquire().unwrap(), &mut cur_s, None, 1);
        oracle.reader().acquire().unwrap().apply(None, 1, |r, p, stride| {
            for y in 0..r.h {
                let d = (r.y + y) * w + r.x;
                cur_o[d..d + r.w].copy_from_slice(&p[y * stride..y * stride + r.w]);
            }
            Ok::<_, ()>(())
        }).unwrap();
        assert_eq!(cur_s, cur_o);

        // 3. Abort rollback leaves committed state and subsequent leases clean.
        s.begin().unwrap();
        s.write_mvs_tile(rect(64, 0, 8, 8), &[0xff99_9999; 64], 8).unwrap();
        s.abort().unwrap();
        let mut after_abort = vec![0u32; w * h];
        snapshot(&reader.acquire().unwrap(), &mut after_abort, None, 1);
        assert_eq!(after_abort, cur_o);
    }
}

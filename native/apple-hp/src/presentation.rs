// SPDX-License-Identifier: GPL-3.0-or-later
// Independent Rust boundary for moving authorized HP units to a decoder.
// Generation, codec submission, and actual presentation are separate states.

use crate::{
    access_units::AccessUnit, live::VideoEvent, secure_video::Codec, transport::CancelHandle,
};
use std::{
    collections::VecDeque,
    panic::{catch_unwind, AssertUnwindSafe},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex, MutexGuard,
    },
    time::{Duration, Instant},
};

const MAX_BYTES: usize = 8 * 1024 * 1024;
const MAX_QUEUE: usize = 6;
const MAX_RECEIPTS: usize = 12;
const MAX_AGE: Duration = Duration::from_millis(150);
// Android's render notification is asynchronous; do not spend the transport
// queue's residence budget on a callback. Keep only a bounded receipt window.
const RENDER_WINDOW: Duration = Duration::from_secs(1);
static NEXT_SCOPE: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ticket {
    scope: u64,
    epoch: u64,
    serial: u64,
}

/// One codec and Surface for one queue generation. The platform adapter
/// binds this capability to the configured codec/Surface pair, not to a PTS.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CodecBinding {
    scope: u64,
    epoch: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RenderedFrame {
    binding: CodecBinding,
    ticket: Ticket,
}

#[derive(Clone)]
pub struct DecoderQueue {
    inner: Arc<Inner>,
}

struct Inner {
    state: Mutex<Queue>,
    transition: Mutex<()>,
    authorized_owner: Option<CancelHandle>,
    #[cfg(feature = "android-local-media-test")]
    fixture_committed_epoch: AtomicU64,
}

#[derive(PartialEq, Eq)]
pub struct CodecFormat {
    pub codec: Codec,
    /// The bridge checks complete parameter-set references and hardware
    /// acceptance before configuring an actual MediaCodec or revealing a view.
    pub parameters: [Vec<Vec<u8>>; 3],
}

struct Queue {
    scope: u64,
    epoch: u64,
    serial: u64,
    source_generation: Option<u64>,
    format: Option<Arc<CodecFormat>>,
    waiting_anchor: bool,
    queued: VecDeque<Queued>,
    bytes: usize,
    lease: Option<Leased>,
    submitted: VecDeque<Receipt>,
    rendered: Option<Receipt>,
    codec_bound: bool,
    terminal: bool,
}

struct Queued {
    pts_us: i64,
    sync_candidate: bool,
    since: Instant,
    bytes: Vec<u8>,
}

#[derive(Clone, Copy)]
struct Receipt {
    ticket: Ticket,
    until: Instant,
    released: bool,
}

struct Leased {
    ticket: Ticket,
    unit: Queued,
}

pub struct DecoderUnit {
    pub ticket: Ticket,
    pub pts_us: i64,
    pub sync_candidate: bool,
    pub len: usize,
    pub format: Arc<CodecFormat>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QueueError {
    Unavailable,
    Stale,
    Destination,
    Platform,
    Terminal,
}

impl DecoderQueue {
    pub(crate) fn authorized(owner: CancelHandle) -> Self {
        Self::new(Some(owner))
    }

    /// Non-network and never eligible for live input; only compiled into the
    /// explicitly enabled Android fixture build.
    #[cfg(feature = "android-local-media-test")]
    pub fn new_local_media_fixture() -> Self {
        Self::new(None)
    }

    #[cfg(feature = "android-local-media-test")]
    pub fn offer_local_media_fixture(&self, unit: AccessUnit<'_>, now: Instant) -> bool {
        if self.inner.authorized_owner.is_some() {
            return false;
        }
        self.accept(VideoEvent::AccessUnit(unit), now, now + MAX_AGE)
    }

    #[cfg(feature = "android-local-media-test")]
    pub fn retire_local_media_fixture(&self) {
        if self.inner.authorized_owner.is_none() {
            self.retire();
        }
    }

    fn new(authorized_owner: Option<CancelHandle>) -> Self {
        let scope = NEXT_SCOPE
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
            .ok();
        Self {
            inner: Arc::new(Inner {
                authorized_owner,
                transition: Mutex::new(()),
                #[cfg(feature = "android-local-media-test")]
                fixture_committed_epoch: AtomicU64::new(0),
                state: Mutex::new(Queue {
                    scope: scope.unwrap_or(0),
                    epoch: 1,
                    serial: 0,
                    source_generation: None,
                    format: None,
                    waiting_anchor: true,
                    queued: VecDeque::with_capacity(MAX_QUEUE),
                    bytes: 0,
                    lease: None,
                    submitted: VecDeque::with_capacity(MAX_RECEIPTS),
                    rendered: None,
                    codec_bound: false,
                    terminal: scope.is_none(),
                }),
            }),
        }
    }

    /// Only the media owner can put authorized access units into this queue.
    /// The result says whether there is a current chain, not whether it was
    /// decoded or seen. The same owner uses false to request recovery.
    pub(crate) fn accept(&self, event: VideoEvent<'_>, now: Instant, until: Instant) -> bool {
        let _transition = self.transition();
        let mut q = self.lock();
        let now = now.max(Instant::now());
        q.expire(now);
        if q.terminal || now >= until {
            return false;
        }
        match event {
            VideoEvent::FormatPending(generation) => {
                if q.source_generation.is_none_or(|old| generation >= old) {
                    q.reset();
                    q.source_generation = Some(generation);
                }
            }
            VideoEvent::Discontinuity(_) => q.reset(),
            VideoEvent::AccessUnit(unit) => q.accept(unit, now),
        }
        if Instant::now() >= until {
            q.reset();
            return false;
        }
        !q.terminal && !q.waiting_anchor
    }

    pub(crate) fn waiting_for_anchor(&self, now: Instant) -> bool {
        let _transition = self.transition();
        let mut q = self.lock();
        q.expire(now.max(Instant::now()));
        !q.terminal && q.waiting_anchor
    }

    /// Run on the codec worker between input-slot polls. A busy codec keeps
    /// the same lease and original expiry. Never poll/wait under the gate.
    pub fn borrow(&self, now: Instant) -> Result<DecoderUnit, QueueError> {
        let _transition = self.transition();
        let mut q = self.lock();
        q.expire(now.max(Instant::now()));
        if q.terminal {
            return Err(QueueError::Terminal);
        }
        let format = q.format.clone().ok_or(QueueError::Unavailable)?;
        if q.lease.is_none() {
            let next = q.serial.checked_add(1).ok_or(QueueError::Terminal)?;
            let unit = q.queued.pop_front().ok_or(QueueError::Unavailable)?;
            q.serial = next;
            q.lease = Some(Leased {
                ticket: Ticket {
                    scope: q.scope,
                    epoch: q.epoch,
                    serial: q.serial,
                },
                unit,
            });
        }
        let lease = q.lease.as_ref().ok_or(QueueError::Unavailable)?;
        Ok(DecoderUnit {
            ticket: lease.ticket,
            pts_us: lease.unit.pts_us,
            sync_candidate: lease.unit.sync_candidate,
            len: lease.unit.bytes.len(),
            format,
        })
    }

    /// Register a successfully configured codec and Surface before first
    /// submit. A replacement codec must retire this binding first. The
    /// adapter checks the format and associates its actual instance here.
    pub fn bind_codec(&self, ticket: Ticket, now: Instant) -> Result<CodecBinding, QueueError> {
        let _transition = self.transition();
        let mut q = self.lock();
        q.expire(now.max(Instant::now()));
        q.waiting(ticket)?;
        if q.codec_bound {
            return Err(QueueError::Stale);
        }
        q.codec_bound = true;
        Ok(CodecBinding {
            scope: q.scope,
            epoch: q.epoch,
        })
    }

    /// The destination is an already available slot. Copy does not release
    /// or commit the lease. Only the final platform queue-input primitive is
    /// under the transition and stop gates, with no data lock held. The
    /// callback must be a short synchronous call: no polling, network, UI,
    /// retained byte pointers, or re-entry. On stale the adapter retires the
    /// old slot with its codec; it does not queue it separately.
    pub fn submit_to(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
        dst: &mut [u8],
        commit_slot: impl FnOnce(usize, i64) -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        self.submit_with_copy(
            binding,
            ticket,
            now,
            |bytes| {
                dst.get_mut(..bytes.len())
                    .ok_or(QueueError::Destination)?
                    .copy_from_slice(bytes);
                Ok(())
            },
            commit_slot,
        )
    }

    /// The destination view may be created entirely inside this copy closure
    /// so no borrowed Java direct-buffer view outlives actual submission.
    pub fn submit_with_copy(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
        copy: impl FnOnce(&[u8]) -> Result<(), QueueError>,
        commit: impl FnOnce(usize, i64) -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        self.copy_slot(binding, ticket, now, copy)?;
        self.commit_slot(binding, ticket, now, commit)
    }

    fn copy_slot(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
        copy: impl FnOnce(&[u8]) -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        // The copy is bounded by the 8 MiB pool. No second source copy or
        // uncounted old-generation Arc outlives this data lock.
        let q = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        let unit = q.waiting_bound(binding, ticket)?;
        if now
            .max(Instant::now())
            .saturating_duration_since(unit.since)
            >= MAX_AGE
        {
            return Err(QueueError::Stale);
        }
        if self.cancelled() {
            return Err(QueueError::Terminal);
        }
        copy(&unit.bytes)
    }

    fn commit_slot(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
        commit: impl FnOnce(usize, i64) -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        let _transition = self.transition();
        let _delivery = self
            .inner
            .authorized_owner
            .as_ref()
            .map(CancelHandle::delivery_fence);
        let (n, pts, since) = {
            let mut q = self.lock();
            q.expire(now.max(Instant::now()));
            let unit = q.waiting_bound(binding, ticket)?;
            let (n, pts, since) = (unit.bytes.len(), unit.pts_us, unit.since);
            // Consume before the real platform boundary. A failed call or
            // unwind is ambiguous and must never allow a second submission.
            q.lease = None;
            q.bytes -= n;
            (n, pts, since)
        };
        let now = now.max(Instant::now());
        if now.saturating_duration_since(since) >= MAX_AGE {
            self.lock().reset();
            return Err(QueueError::Stale);
        }
        if !matches!(
            catch_unwind(AssertUnwindSafe(|| commit(n, pts))),
            Ok(Ok(()))
        ) {
            self.lock().reset();
            return Err(QueueError::Platform);
        }
        let mut q = self.lock();
        if q.submitted.len() == MAX_RECEIPTS {
            // Drop bookkeeping only, never a dependency or a decoder buffer.
            q.submitted.pop_front();
        }
        q.submitted.push_back(Receipt {
            ticket,
            until: now + RENDER_WINDOW,
            released: false,
        });
        Ok(())
    }

    /// Atomically release one previously queued output to the bound Surface.
    /// This is still not a render receipt. The platform uses only the actual
    /// releaseOutputBuffer call here and handles absent slots outside.
    pub fn release_to_surface(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
        release: impl FnOnce() -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        self.release_scoped(binding, ticket, None, now, release)
    }

    /// This second Surface release is only for a synthetic, local fixture.
    /// A must still be a genuine pending release in the exact same scope.
    #[cfg(feature = "android-local-media-test")]
    pub fn release_local_fixture_successor(
        &self,
        binding: CodecBinding,
        first: Ticket,
        successor: Ticket,
        now: Instant,
        release: impl FnOnce() -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        if self.inner.authorized_owner.is_some() {
            return Err(QueueError::Stale);
        }
        self.release_scoped(binding, successor, Some(first), now, release)
    }

    fn release_scoped(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        after: Option<Ticket>,
        now: Instant,
        release: impl FnOnce() -> Result<(), QueueError>,
    ) -> Result<(), QueueError> {
        let _transition = self.transition();
        let _delivery = self
            .inner
            .authorized_owner
            .as_ref()
            .map(CancelHandle::delivery_fence);
        {
            let mut q = self.lock();
            let now = now.max(Instant::now());
            q.expire(now);
            if q.terminal {
                return Err(QueueError::Terminal);
            }
            if !q.matches(binding) {
                return Err(QueueError::Stale);
            }
            if let Some(first) = after {
                if q.rendered.is_some()
                    || first.serial >= ticket.serial
                    || q.submitted
                        .iter()
                        .filter(|r| r.released)
                        .map(|r| r.ticket)
                        .ne([first])
                    || !q
                        .submitted
                        .iter()
                        .any(|r| r.ticket == first && r.until > now)
                {
                    return Err(QueueError::Stale);
                }
            }
            let record = q
                .submitted
                .iter_mut()
                .find(|r| r.ticket == ticket && r.until > now && !r.released)
                .ok_or(QueueError::Stale)?;
            record.released = true;
        }
        if !matches!(catch_unwind(AssertUnwindSafe(release)), Ok(Ok(()))) {
            self.lock().reset();
            return Err(QueueError::Platform);
        }
        Ok(())
    }

    /// Only used on the codec owner to decide whether to retire its actual
    /// codec instance. Presentation still requires the separate atomic gate.
    pub fn current_codec(&self, binding: CodecBinding, now: Instant) -> bool {
        let _transition = self.transition();
        let mut q = self.lock();
        q.expire(now.max(Instant::now()));
        q.matches(binding)
    }

    /// An unusable CodecFormat presented to the adapter before any codec was
    /// successfully bound can be marked for the same live recovery path.
    pub fn reject_format(&self, ticket: Ticket, now: Instant) -> bool {
        let _transition = self.transition();
        let mut q = self.lock();
        q.expire(now.max(Instant::now()));
        if q.codec_bound || q.waiting(ticket).is_err() {
            return false;
        }
        q.reset();
        true
    }

    /// The adapter reports a matched *actual* platform callback for its
    /// bound codec/Surface. Calls alone aren't physical display evidence.
    pub fn rendered(
        &self,
        binding: CodecBinding,
        ticket: Ticket,
        now: Instant,
    ) -> Option<RenderedFrame> {
        let _transition = self.transition();
        let mut q = self.lock();
        let now = now.max(Instant::now());
        q.expire(now);
        q.submitted.retain(|r| r.until > now);
        if !q.matches(binding) || q.rendered.is_some_and(|r| ticket.serial <= r.ticket.serial) {
            return None;
        }
        let position = q
            .submitted
            .iter()
            .position(|r| r.ticket == ticket && r.released)?;
        let receipt = q.submitted[position];
        q.submitted.drain(..=position);
        q.rendered = Some(receipt);
        Some(RenderedFrame { binding, ticket })
    }

    /// Final layout, old-input clearing and reveal can be one short local
    /// commit. Never blocks the main thread behind a codec call: false is
    /// also returned if the gates or data are busy. A caller may retry a
    /// still-current receipt on the next main iteration; it must not reveal
    /// on failure. No queue re-entry or I/O inside the committing callback.
    pub fn with_current_on_main(
        &self,
        receipt: RenderedFrame,
        now: Instant,
        commit: impl FnOnce(),
    ) -> bool {
        let Ok(_transition) = self.inner.transition.try_lock() else {
            return false;
        };
        let _delivery = match &self.inner.authorized_owner {
            Some(owner) => match owner.try_delivery_fence() {
                Some(guard) => Some(guard),
                None => return false,
            },
            None => None,
        };
        {
            let Ok(q) = self.inner.state.try_lock() else {
                return false;
            };
            let now = now.max(Instant::now());
            if self.cancelled()
                || !q.matches(receipt.binding)
                || q.expired(now)
                || q.rendered
                    .is_none_or(|r| r.ticket != receipt.ticket || r.until <= now)
            {
                return false;
            }
        }
        commit();
        true
    }

    /// Offline-only two-fact gate. A is a real MediaCodec receipt. The
    /// selected still-current release is independently sampled by Java.
    /// B's release is never converted into a MediaCodec receipt for B.
    #[cfg(feature = "android-local-media-test")]
    pub fn with_current_local_fixture_pair_on_main(
        &self,
        first: RenderedFrame,
        visible: Ticket,
        now: Instant,
        commit: impl FnOnce() -> bool,
    ) -> Result<bool, QueueError> {
        if self.inner.authorized_owner.is_some() {
            return Err(QueueError::Stale);
        }
        let _transition = self
            .inner
            .transition
            .try_lock()
            .map_err(|_| QueueError::Unavailable)?;
        {
            let q = self
                .inner
                .state
                .try_lock()
                .map_err(|_| QueueError::Unavailable)?;
            let now = now.max(Instant::now());
            if q.terminal {
                return Err(QueueError::Terminal);
            }
            if !q.matches(first.binding)
                || q.expired(now)
                || self.inner.fixture_committed_epoch.load(Ordering::Relaxed) == first.binding.epoch
                || q.rendered
                    .is_none_or(|r| r.ticket != first.ticket || r.until <= now)
            {
                return Err(QueueError::Stale);
            }
            match q.submitted.iter().rev().find(|r| r.released) {
                Some(r) if r.ticket == visible && r.until > now => (),
                None if visible == first.ticket => (),
                _ => return Err(QueueError::Stale),
            }
        }
        if commit() {
            // Serialize with the same Surface release, reset and stopping
            // transitions. No shared data lock is held across the UI call.
            self.inner
                .fixture_committed_epoch
                .store(first.binding.epoch, Ordering::Relaxed);
            Ok(true)
        } else {
            Ok(false)
        }
    }

    /// Tell the same live owner that a configured codec/Surface was lost.
    /// A callback from a retired platform instance cannot retire a new one.
    pub fn retire_codec(&self, binding: CodecBinding) -> bool {
        let _transition = self.transition();
        let mut q = self.lock();
        if !q.matches(binding) {
            return false;
        }
        q.reset();
        true
    }

    pub(crate) fn retire(&self) {
        let _transition = self.transition();
        let mut q = self.lock();
        q.reset();
        q.terminal = true;
    }

    fn transition(&self) -> MutexGuard<'_, ()> {
        self.inner
            .transition
            .lock()
            .unwrap_or_else(|e| e.into_inner())
    }

    fn cancelled(&self) -> bool {
        self.inner
            .authorized_owner
            .as_ref()
            .is_some_and(CancelHandle::cancelled)
    }

    /// Mutating access always takes the transition first.
    fn lock(&self) -> MutexGuard<'_, Queue> {
        let mut q = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        if !q.terminal && self.cancelled() {
            q.reset();
            q.terminal = true;
        }
        q
    }
}

impl Queue {
    fn reset(&mut self) {
        match self.epoch.checked_add(1) {
            Some(epoch) => self.epoch = epoch,
            None => self.terminal = true,
        }
        self.waiting_anchor = true;
        self.codec_bound = false;
        self.format = None;
        self.queued.clear();
        self.lease = None;
        self.submitted.clear();
        self.rendered = None;
        self.bytes = 0;
    }

    fn expire(&mut self, now: Instant) {
        if !self.terminal && self.expired(now) {
            self.reset();
        }
    }

    fn expired(&self, now: Instant) -> bool {
        let queued = self.queued.iter();
        let leased = self.lease.iter().map(|l| &l.unit);
        queued
            .chain(leased)
            .any(|u| now.saturating_duration_since(u.since) >= MAX_AGE)
    }

    fn matches(&self, binding: CodecBinding) -> bool {
        !self.terminal
            && self.codec_bound
            && self.scope == binding.scope
            && self.epoch == binding.epoch
    }

    fn waiting_bound(&self, binding: CodecBinding, ticket: Ticket) -> Result<&Queued, QueueError> {
        let unit = self.waiting(ticket)?;
        if !self.matches(binding) {
            return Err(QueueError::Stale);
        }
        Ok(unit)
    }

    fn waiting(&self, ticket: Ticket) -> Result<&Queued, QueueError> {
        if self.terminal {
            return Err(QueueError::Terminal);
        }
        self.lease
            .as_ref()
            .filter(|x| x.ticket == ticket && self.epoch == ticket.epoch)
            .map(|l| &l.unit)
            .ok_or(QueueError::Stale)
    }

    fn accept(&mut self, u: AccessUnit<'_>, now: Instant) {
        if self.source_generation.is_some_and(|old| old > u.generation) {
            return;
        }
        if self.source_generation != Some(u.generation) {
            self.reset();
            self.source_generation = Some(u.generation);
        }
        let n = u.annex_b.len();
        if n == 0
            || n > MAX_BYTES
            || now
                .checked_duration_since(u.first_arrival)
                .is_none_or(|age| age >= MAX_AGE)
        {
            self.reset();
            return;
        }
        let occupied = self.queued.len() + usize::from(self.lease.is_some());
        if occupied >= MAX_QUEUE || n > MAX_BYTES.saturating_sub(self.bytes) {
            self.reset();
        }
        if self.terminal || self.waiting_anchor && !u.sync_candidate {
            return;
        }
        if self.waiting_anchor {
            self.format = Some(Arc::new(CodecFormat {
                codec: u.codec,
                parameters: u.parameters.clone(),
            }));
            self.waiting_anchor = false;
        }
        self.bytes += n;
        self.queued.push_back(Queued {
            bytes: u.annex_b.to_vec(),
            since: u.first_arrival,
            pts_us: u.pts_us,
            sync_candidate: u.sync_candidate,
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    const IDR: &[u8] = &[0, 0, 0, 1, 0x65, 0x80];

    fn offer(
        q: &DecoderQueue,
        generation: u64,
        pts: i64,
        anchor: bool,
        since: Instant,
        now: Instant,
    ) -> bool {
        q.accept(
            VideoEvent::AccessUnit(AccessUnit {
                codec: Codec::Avc,
                generation,
                pts_us: pts,
                sync_candidate: anchor,
                first_arrival: since,
                annex_b: IDR,
                parameters: &[vec![vec![0x67, 1]], vec![vec![0x68, 2]], vec![]],
            }),
            now,
            now + Duration::from_secs(1),
        )
    }

    fn configure(q: &DecoderQueue, g: u64, now: Instant) -> (CodecBinding, Ticket) {
        assert!(offer(q, g, 42, true, now, now));
        let unit = q.borrow(now).unwrap();
        let binding = q.bind_codec(unit.ticket, now).unwrap();
        assert_eq!(q.bind_codec(unit.ticket, now), Err(QueueError::Stale));
        (binding, unit.ticket)
    }

    fn submit(q: &DecoderQueue, binding: CodecBinding, ticket: Ticket, now: Instant) {
        let mut dst = [0; 10];
        q.submit_to(binding, ticket, now, &mut dst, |len, pts| {
            assert_eq!((len, pts), (IDR.len(), 42));
            Ok(())
        })
        .unwrap();
        assert_eq!(&dst[..IDR.len()], IDR);
        assert!(q.rendered(binding, ticket, now).is_none());
        q.release_to_surface(binding, ticket, now, || Ok(()))
            .unwrap();
    }

    #[test]
    fn submit_is_not_render_and_stale_same_session_received_frame_cannot_uncover() {
        let q = DecoderQueue::new(None);
        let now = Instant::now();
        let (a, old) = configure(&q, 1, now);
        assert!(q.rendered(a, old, now).is_none());
        submit(&q, a, old, now);
        let receipt = q.rendered(a, old, now).unwrap();
        q.accept(
            VideoEvent::FormatPending(2),
            now,
            now + Duration::from_secs(1),
        );
        assert!(!q.with_current_on_main(receipt, now, || panic!("stale UI")));
        assert!(q.rendered(a, old, now).is_none());
        let (b, new) = configure(&q, 2, now);
        assert!(!q.retire_codec(a));
        submit(&q, b, new, now);
        let receipt = q.rendered(b, new, now).unwrap();
        let reveal = Cell::new(false);
        {
            let _busy = q.transition();
            assert!(!q.with_current_on_main(receipt, now, || panic!("blocked UI")));
        }
        assert!(q.with_current_on_main(receipt, now, || reveal.set(true)));
        assert!(reveal.get());
    }

    #[test]
    fn cross_queue_codec_and_frame_ids_are_not_interchangeable() {
        let a = DecoderQueue::new(None);
        let b = DecoderQueue::new(None);
        let now = Instant::now();
        let (x, old) = configure(&a, 1, now);
        let (y, new) = configure(&b, 1, now);
        assert_eq!((old.epoch, old.serial), (new.epoch, new.serial));
        assert_ne!(old, new);
        submit(&a, x, old, now);
        submit(&b, y, new, now);
        assert!(b.rendered(x, old, now).is_none());
        assert!(b.rendered(y, old, now).is_none());
        let old_receipt = a.rendered(x, old, now).unwrap();
        assert!(!b.with_current_on_main(old_receipt, now, || panic!("wrong queue")));
        assert!(b.rendered(y, new, now).is_some());
    }

    #[test]
    fn no_platform_submission_after_interleaved_format_expiry_or_cancel() {
        for problem in 0..3 {
            let stop = CancelHandle::default();
            let q = DecoderQueue::authorized(stop.clone());
            let now = Instant::now();
            let (binding, ticket) = configure(&q, 1, now);
            let before_change = now + MAX_AGE / 3;
            assert_eq!(q.borrow(before_change).unwrap().ticket, ticket);
            let mut dst = [0; 8];
            q.copy_slot(binding, ticket, before_change, |bytes| {
                dst[..bytes.len()].copy_from_slice(bytes);
                Ok(())
            })
            .unwrap();
            assert_eq!(&dst[..IDR.len()], IDR);
            let (commit_time, expected) = match problem {
                0 => {
                    q.accept(
                        VideoEvent::FormatPending(2),
                        before_change,
                        now + Duration::from_secs(1),
                    );
                    (before_change, QueueError::Stale)
                }
                1 => (now + MAX_AGE, QueueError::Stale),
                2 => {
                    stop.cancel();
                    (before_change, QueueError::Terminal)
                }
                _ => unreachable!(),
            };
            assert_eq!(
                q.commit_slot(binding, ticket, commit_time, |_, _| panic!(
                    "stale actual submit"
                )),
                Err(expected),
            );
            assert!(q.rendered(binding, ticket, commit_time).is_none());
        }
    }

    #[test]
    fn render_callback_is_bounded_but_not_charged_to_input_slot_residence() {
        let q = DecoderQueue::new(None);
        let now = Instant::now();
        let (binding, t) = configure(&q, 1, now);
        submit(&q, binding, t, now);
        let rendered = q.rendered(binding, t, now + MAX_AGE * 2).unwrap();
        assert!(q.with_current_on_main(rendered, now + MAX_AGE * 2, || {}));
        assert!(!q.with_current_on_main(rendered, now + RENDER_WINDOW * 2, || panic!("expired")));

        let next = now + RENDER_WINDOW * 2;
        let (binding, t) = configure(&q, 2, next);
        submit(&q, binding, t, next);
        assert!(q.rendered(binding, t, next + RENDER_WINDOW).is_none());
    }

    #[cfg(feature = "android-local-media-test")]
    #[test]
    fn fixture_successor_uses_original_deadline_and_cannot_authorize_a_live_queue() {
        let now = Instant::now();
        for local in [true, false] {
            let q = if local {
                DecoderQueue::new_local_media_fixture()
            } else {
                DecoderQueue::authorized(CancelHandle::default())
            };
            let (binding, a) = configure(&q, 1, now);
            submit(&q, binding, a, now);
            assert!(offer(&q, 1, 43, false, now, now));
            let b = q.borrow(now).unwrap().ticket;
            q.submit_to(binding, b, now, &mut [0; 8], |_, _| Ok(()))
                .unwrap();

            if local {
                assert_eq!(
                    q.release_local_fixture_successor(
                        binding,
                        a,
                        b,
                        now + RENDER_WINDOW * 2,
                        || panic!("expired A must not release B")
                    ),
                    Err(QueueError::Stale)
                );
            } else {
                assert_eq!(
                    q.release_local_fixture_successor(binding, a, b, now, || panic!(
                        "no local release authorization for a remote owner"
                    )),
                    Err(QueueError::Stale)
                );
                let first = q.rendered(binding, a, now).unwrap();
                assert_eq!(
                    q.with_current_local_fixture_pair_on_main(first, a, now, || panic!(
                        "no local reveal authorization for a remote owner"
                    )),
                    Err(QueueError::Stale)
                );
            }
        }
    }

    #[test]
    fn oldest_reordered_unit_expires_chain_and_only_new_anchor_can_reopen() {
        let q = DecoderQueue::new(None);
        let now = Instant::now();
        let (binding, leased) = configure(&q, 1, now);
        assert!(offer(&q, 1, 43, false, now - MAX_AGE / 2, now));
        let halfway = now + MAX_AGE / 2;
        assert!(q.waiting_for_anchor(halfway));
        assert_eq!(
            q.submit_to(binding, leased, halfway, &mut [0; 8], |_, _| panic!(
                "dependent stale"
            )),
            Err(QueueError::Stale)
        );
        assert!(!offer(&q, 1, 44, false, halfway, halfway));
        let (new_binding, _) = configure(&q, 1, halfway);
        assert_ne!(binding, new_binding);
    }

    #[test]
    fn platform_failure_or_repeated_commit_cannot_silently_keep_or_replay_the_lease() {
        let q = DecoderQueue::new(None);
        let now = Instant::now();
        let (binding, t) = configure(&q, 1, now);
        assert_eq!(
            q.submit_to(binding, t, now, &mut [0; 8], |_, _| Err(
                QueueError::Platform
            )),
            Err(QueueError::Platform)
        );
        assert!(q.waiting_for_anchor(now));
        assert!(q.rendered(binding, t, now).is_none());
        let (binding, t) = configure(&q, 1, now);
        assert_eq!(
            q.submit_to(binding, t, now, &mut [0; 8], |_, _| panic!(
                "platform unwinds"
            )),
            Err(QueueError::Platform)
        );
        assert!(q.waiting_for_anchor(now));
        assert_eq!(
            q.submit_to(binding, t, now, &mut [0; 8], |_, _| panic!(
                "uncertain write replay"
            )),
            Err(QueueError::Stale)
        );
        let (binding, t) = configure(&q, 1, now);
        submit(&q, binding, t, now);
        assert_eq!(
            q.submit_to(binding, t, now, &mut [0; 8], |_, _| panic!("duplicate")),
            Err(QueueError::Stale)
        );
    }
}

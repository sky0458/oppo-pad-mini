// SPDX-License-Identifier: GPL-3.0-or-later

use apple_hp::{
    presentation::{
        CodecBinding, CodecFormat, DecoderQueue, DecoderUnit, QueueError, RenderedFrame, Ticket,
    },
    secure_video::Codec,
};
use std::{collections::VecDeque, sync::Arc, time::Instant};

const MAX_CORRELATIONS: usize = 12;
const ANNEX_B_START: &[u8] = &[0, 0, 0, 1];

pub(crate) const WAIT: i32 = 0;
pub(crate) const OK: i32 = 1;
pub(crate) const STALE: i32 = -1;
pub(crate) const FAILED: i32 = -2;
pub(crate) const CLOSED: i32 = -3;

pub(crate) fn code(e: QueueError) -> i32 {
    match e {
        QueueError::Unavailable => WAIT,
        QueueError::Stale => STALE,
        QueueError::Terminal => CLOSED,
        QueueError::Destination | QueueError::Platform => FAILED,
    }
}

#[derive(Default)]
pub(crate) struct Decoder {
    next: i64,
    format: Option<(i64, Arc<CodecFormat>)>,
    lease: Option<Lease>,
    codec: Option<Bound>,
    inputs: VecDeque<Submitted>,
    rendered: Option<(i64, RenderedFrame)>,
    #[cfg(feature = "local-media-test")]
    fixture_first: Option<FixtureRelease>,
    #[cfg(feature = "local-media-test")]
    fixture_successor: Option<FixtureRelease>,
}

#[cfg(feature = "local-media-test")]
#[derive(Clone, Copy)]
struct FixtureRelease {
    id: i64,
    pts: i64,
    ticket: Ticket,
}

struct Lease {
    id: i64,
    unit: DecoderUnit,
}

struct Bound {
    id: i64,
    core: CodecBinding,
    last_pts: Option<i64>,
}

struct Submitted {
    id: i64,
    pts: i64,
    ticket: Ticket,
    released: bool,
}

#[repr(C)]
pub(crate) struct Offer {
    pub(crate) lease: i64,
    pub(crate) codec: i64,
    pub(crate) pts: i64,
    pub(crate) len: i64,
    pub(crate) sync: i64,
    pub(crate) mime: i64,
    pub(crate) format: i64,
}

impl Decoder {
    fn fresh_id(&mut self) -> Result<i64, i32> {
        self.next = self.next.checked_add(1).ok_or(CLOSED)?;
        Ok(self.next)
    }

    pub(crate) fn poll(&mut self, queue: &DecoderQueue) -> Result<Offer, i32> {
        let now = Instant::now();
        if self
            .codec
            .as_ref()
            .is_some_and(|old| !queue.current_codec(old.core, now))
        {
            self.clear_binding();
        }
        let unit = queue.borrow(now).map_err(code)?;
        let format = self
            .format
            .as_ref()
            .filter(|(_, old)| Arc::ptr_eq(old, &unit.format) || **old == *unit.format)
            .map(|(key, _)| *key);
        let format = match format {
            Some(key) => key,
            None => self.fresh_id()?,
        };
        self.format = Some((format, unit.format.clone()));
        if self
            .lease
            .as_ref()
            .is_none_or(|old| old.unit.ticket != unit.ticket)
        {
            let id = self.fresh_id()?;
            self.lease = Some(Lease { id, unit });
        }
        let lease = self.lease.as_ref().ok_or(STALE)?;
        let unit = &lease.unit;
        Ok(Offer {
            lease: lease.id,
            codec: self.codec.as_ref().map_or(0, |c| c.id),
            pts: unit.pts_us,
            len: i64::try_from(unit.len).map_err(|_| FAILED)?,
            sync: i64::from(unit.sync_candidate),
            mime: if unit.format.codec == Codec::Avc {
                1
            } else {
                2
            },
            format,
        })
    }

    /// Only during configuration. AVC uses separate SPS/PPS CSD buffers;
    /// HEVC's csd-0 concatenates VPS/SPS/PPS in that order.
    pub(crate) fn csd(&self, lease_id: i64, index: u8, dst: &mut [u8]) -> Result<usize, i32> {
        let lease = self
            .lease
            .as_ref()
            .filter(|a| a.id == lease_id)
            .ok_or(STALE)?;
        let format = &lease.unit.format;
        let sets = match (format.codec, index) {
            (Codec::Avc, 0..=1) => &format.parameters[usize::from(index)..=usize::from(index)],
            (Codec::Hevc, 0) => &format.parameters[..],
            _ => return Ok(0),
        };
        let mut at: usize = 0;
        for item in sets.iter().flatten() {
            let end = at
                .checked_add(ANNEX_B_START.len() + item.len())
                .ok_or(FAILED)?;
            let output = dst.get_mut(at..end).ok_or(FAILED)?;
            let (start, payload) = output.split_at_mut(ANNEX_B_START.len());
            start.copy_from_slice(ANNEX_B_START);
            payload.copy_from_slice(item);
            at = end;
        }
        if at == 0 {
            return Err(FAILED);
        }
        Ok(at)
    }

    pub(crate) fn bind(&mut self, queue: &DecoderQueue, lease_id: i64) -> Result<i64, i32> {
        if self.codec.is_some() {
            return Err(STALE);
        }
        let ticket = self
            .lease
            .as_ref()
            .filter(|a| a.id == lease_id)
            .ok_or(STALE)?
            .unit
            .ticket;
        let id = self.fresh_id()?;
        let core = queue.bind_codec(ticket, Instant::now()).map_err(code)?;
        self.codec = Some(Bound {
            id,
            core,
            last_pts: None,
        });
        Ok(id)
    }

    pub(crate) fn submit(
        &mut self,
        queue: &DecoderQueue,
        binding: i64,
        lease_id: i64,
        copy: impl FnOnce(&[u8]) -> Result<(), QueueError>,
        primitive: impl FnOnce(usize, i64, bool) -> Result<(), QueueError>,
    ) -> Result<(), i32> {
        let active = self
            .codec
            .as_mut()
            .filter(|c| c.id == binding)
            .ok_or(STALE)?;
        let lease = self
            .lease
            .as_ref()
            .filter(|a| a.id == lease_id)
            .ok_or(STALE)?;
        let ticket = lease.unit.ticket;
        let pts = lease.unit.pts_us;
        let sync = lease.unit.sync_candidate;
        // First version accepts the ordered, low-latency stream. Never let
        // a duplicate/reordered PTS alias a different actual output receipt.
        if active.last_pts.is_some_and(|prior| pts <= prior) {
            queue.retire_codec(active.core);
            self.clear_binding();
            return Err(FAILED);
        }
        if let Err(e) = queue.submit_with_copy(active.core, ticket, Instant::now(), copy, |n, p| {
            primitive(n, p, sync)
        }) {
            queue.retire_codec(active.core);
            self.clear_binding();
            return Err(code(e));
        }
        self.lease = None;
        active.last_pts = Some(pts);
        if self.inputs.len() == MAX_CORRELATIONS {
            self.inputs.pop_front();
        }
        self.inputs.push_back(Submitted {
            id: lease_id,
            pts,
            ticket,
            released: false,
        });
        Ok(())
    }

    pub(crate) fn release(
        &mut self,
        queue: &DecoderQueue,
        binding: i64,
        pts: i64,
        primitive: impl FnOnce() -> Result<(), QueueError>,
    ) -> Result<(), i32> {
        let active = self
            .codec
            .as_ref()
            .filter(|a| a.id == binding)
            .ok_or(STALE)?;
        let input = self
            .inputs
            .iter_mut()
            .find(|a| a.pts == pts && !a.released)
            .ok_or(STALE)?;
        queue
            .release_to_surface(active.core, input.ticket, Instant::now(), primitive)
            .map_err(code)?;
        input.released = true;
        Ok(())
    }

    #[cfg(feature = "local-media-test")]
    pub(crate) fn release_fixture(
        &mut self,
        queue: &DecoderQueue,
        binding: i64,
        pts: i64,
        consumed_first: i64,
        primitive: impl FnOnce() -> Result<(), QueueError>,
    ) -> Result<i64, i32> {
        let core = self
            .codec
            .as_ref()
            .filter(|c| c.id == binding)
            .ok_or(STALE)?
            .core;
        let input = self
            .inputs
            .iter_mut()
            .find(|a| a.pts == pts && !a.released)
            .ok_or(STALE)?;
        let candidate = FixtureRelease {
            id: input.id,
            pts,
            ticket: input.ticket,
        };
        match self.fixture_first {
            None if consumed_first == 0 => {
                queue
                    .release_to_surface(core, candidate.ticket, Instant::now(), primitive)
                    .map_err(code)?;
                self.fixture_first = Some(candidate);
            }
            Some(first)
                if consumed_first == first.id
                    && self.fixture_successor.is_none()
                    && self.rendered.is_none()
                    && pts > first.pts
                    && candidate.id > first.id =>
            {
                queue
                    .release_local_fixture_successor(
                        core,
                        first.ticket,
                        candidate.ticket,
                        Instant::now(),
                        primitive,
                    )
                    .map_err(code)?;
                self.fixture_successor = Some(candidate);
            }
            _ => return Err(STALE),
        }
        input.released = true;
        Ok(candidate.id)
    }

    #[cfg(feature = "local-media-test")]
    pub(crate) fn fixture_rendered(
        &mut self,
        queue: &DecoderQueue,
        binding: i64,
        pts: i64,
        actual_release: i64,
    ) -> Result<i64, i32> {
        if self
            .fixture_first
            .is_none_or(|first| first.id != actual_release || first.pts != pts)
        {
            return Err(STALE);
        }
        self.on_rendered(queue, binding, pts)
    }

    #[cfg(feature = "local-media-test")]
    pub(crate) fn fixture_receipt(
        &self,
        binding: i64,
        first_receipt: i64,
        visible_release: i64,
    ) -> Option<(RenderedFrame, Ticket)> {
        let first = self.fixture_first.filter(|r| r.id == first_receipt)?;
        let visible = self.fixture_successor.unwrap_or(first);
        if visible.id != visible_release {
            return None;
        }
        Some((
            self.rendered_receipt(binding, first_receipt)?,
            visible.ticket,
        ))
    }

    pub(crate) fn on_rendered(
        &mut self,
        queue: &DecoderQueue,
        binding: i64,
        pts: i64,
    ) -> Result<i64, i32> {
        let active = self
            .codec
            .as_ref()
            .filter(|a| a.id == binding)
            .ok_or(STALE)?;
        let index = self
            .inputs
            .iter()
            .position(|a| a.pts == pts && a.released)
            .ok_or(STALE)?;
        let input = &self.inputs[index];
        let proof = queue
            .rendered(active.core, input.ticket, Instant::now())
            .ok_or(STALE)?;
        let serial = input.id;
        self.inputs.drain(..=index);
        self.rendered = Some((serial, proof));
        Ok(serial)
    }

    pub(crate) fn rendered_receipt(&self, binding: i64, serial: i64) -> Option<RenderedFrame> {
        self.codec.as_ref().filter(|c| c.id == binding)?;
        self.rendered
            .as_ref()
            .filter(|(s, _)| *s == serial)
            .map(|(_, proof)| *proof)
    }

    pub(crate) fn current(&self, queue: &DecoderQueue, binding: i64) -> bool {
        self.codec
            .as_ref()
            .is_some_and(|c| c.id == binding && queue.current_codec(c.core, Instant::now()))
    }

    pub(crate) fn retire(&mut self, queue: &DecoderQueue, binding: i64) -> bool {
        let Some(old) = &self.codec else {
            return false;
        };
        if old.id != binding {
            return false;
        }
        queue.retire_codec(old.core);
        self.clear_binding();
        true
    }

    pub(crate) fn reject_format(&mut self, queue: &DecoderQueue, lease: i64) -> bool {
        let Some(offer) = self.lease.as_ref().filter(|x| x.id == lease) else {
            return false;
        };
        let changed = queue.reject_format(offer.unit.ticket, Instant::now());
        if changed {
            self.lease = None;
        }
        changed
    }

    fn clear_binding(&mut self) {
        self.codec = None;
        self.lease = None;
        self.inputs.clear();
        self.rendered = None;
        #[cfg(feature = "local-media-test")]
        {
            self.fixture_first = None;
            self.fixture_successor = None;
        }
    }
}

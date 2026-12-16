// SPDX-License-Identifier: GPL-3.0-or-later
// Single-band AVC/HEVC reconstruction adapted from the pinned upstream
// internal/rfb/media/{depacketize,video,rtp}.go. No simulated frames are emitted.

use crate::secure_video::{Codec, VideoPacket};
use std::{
    collections::BTreeMap,
    time::{Duration, Instant},
};

const MAX_UNIT: usize = 4 * 1024 * 1024;
const MAX_PARAMETERS: usize = 64 * 1024;
const MAX_NALS: usize = 256;
const REORDER_ITEMS: usize = 128;
const REORDER_BYTES: usize = 512 * 1024;
const REORDER_TIME: Duration = Duration::from_millis(100);
pub const CLOCK_HZ: i64 = 24_000;
const ANNEX_B: &[u8] = &[0, 0, 0, 1];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DropReason {
    Discontinuity,
    Bounds,
    Malformed,
    IncompleteParameters,
}

pub struct AccessUnit<'a> {
    pub annex_b: &'a [u8],
    pub parameters: &'a [Vec<Vec<u8>>; 3],
    pub codec: Codec,
    pub generation: u64,
    pub pts_us: i64,
    pub first_arrival: Instant,
    /// A complete structural IDR/BLA candidate, not decoding/presentation proof.
    pub sync_candidate: bool,
}

pub enum Assembled<'a> {
    Unit(AccessUnit<'a>),
    Lost(DropReason),
    FormatPending(u64),
}

struct Queued {
    codec: Codec,
    source: u32,
    sequence: u16,
    timestamp: u32,
    last: bool,
    payload: Vec<u8>,
    arrived: Instant,
}

impl Queued {
    fn as_packet(&self) -> VideoPacket<'_> {
        VideoPacket {
            codec: self.codec,
            source: self.source,
            sequence: self.sequence,
            timestamp: self.timestamp,
            last: self.last,
            payload: &self.payload,
        }
    }
}

struct Fragment {
    kind: u8,
    nalu: usize,
}

/// Set up for one negotiated source; a different stream or format must
/// be admitted by the owner as a different running generation.
pub struct Assembler {
    codec: Codec,
    source: u32,
    next: Option<u16>,
    waiting: BTreeMap<u16, Queued>,
    waiting_bytes: usize,
    current: Option<u32>,
    current_since: Option<Instant>,
    retired_timestamp: Option<u32>,
    frame: Vec<u8>,
    fragment: Option<Fragment>,
    nals: usize,
    picture: bool,
    first_slice: bool,
    sync: bool,
    parameters: [Vec<Vec<u8>>; 3],
    staged_parameters: [Vec<Vec<u8>>; 3],
    staged_bytes: usize,
    waiting_for_sync: bool,
    generation: u64,
    timeline: Option<(u32, i64)>,
}

impl Assembler {
    pub fn new(codec: Codec, source: u32) -> Self {
        Self {
            codec,
            source,
            next: None,
            waiting: BTreeMap::new(),
            waiting_bytes: 0,
            current: None,
            current_since: None,
            retired_timestamp: None,
            frame: Vec::new(),
            fragment: None,
            nals: 0,
            picture: false,
            first_slice: false,
            sync: false,
            parameters: std::array::from_fn(|_| Vec::new()),
            staged_parameters: std::array::from_fn(|_| Vec::new()),
            staged_bytes: 0,
            waiting_for_sync: true,
            generation: 1,
            timeline: None,
        }
    }

    /// Consumer runs synchronously on the caller's media owner. Slices never
    /// escape the callback; only out-of-order packets need an extra copy.
    pub fn push(
        &mut self,
        packet: VideoPacket<'_>,
        now: Instant,
        mut output: impl FnMut(Assembled<'_>),
    ) {
        if packet.codec != self.codec || packet.source != self.source {
            return;
        }
        self.expire(now, &mut output);
        let next = self.next.unwrap_or(packet.sequence);
        let forward = packet.sequence.wrapping_sub(next);
        if forward == 0 {
            self.process(packet, now, now, &mut output);
            self.feed_ready(now, &mut output);
        } else if forward < 0x8000 && !self.waiting.contains_key(&packet.sequence) {
            if self.waiting.len() >= REORDER_ITEMS
                || packet.payload.len() > REORDER_BYTES.saturating_sub(self.waiting_bytes)
            {
                self.clear_with_loss(DropReason::Bounds, &mut output);
                self.process(packet, now, now, &mut output);
                return;
            }
            let queued = Queued {
                codec: packet.codec,
                source: packet.source,
                sequence: packet.sequence,
                timestamp: packet.timestamp,
                last: packet.last,
                payload: packet.payload.to_vec(),
                arrived: now,
            };
            self.waiting_bytes += queued.payload.len();
            self.waiting.insert(packet.sequence, queued);
        }
    }

    pub fn tick(&mut self, now: Instant, mut output: impl FnMut(Assembled<'_>)) {
        self.expire(now, &mut output);
    }

    fn expire(&mut self, now: Instant, output: &mut impl FnMut(Assembled<'_>)) {
        if self
            .current_since
            .is_some_and(|start| now.saturating_duration_since(start) >= REORDER_TIME)
        {
            self.drop_current(DropReason::Discontinuity, output);
        }
        let Some(next) = self.next else {
            return;
        };
        if !self
            .waiting
            .values()
            .any(|p| now.saturating_duration_since(p.arrived) >= REORDER_TIME)
        {
            return;
        }
        let oldest_by_sequence = self
            .waiting
            .keys()
            .copied()
            .min_by_key(|p| p.wrapping_sub(next));
        if let Some(nearest) = oldest_by_sequence {
            self.drop_current(DropReason::Discontinuity, output);
            self.next = Some(nearest);
            // Never publish an item whose reorder TTL elapsed. A newer sync
            // packet can immediately start a new dependency chain.
            let mut retired_through = next.wrapping_sub(1);
            self.waiting.retain(|_, p| {
                let within = now.saturating_duration_since(p.arrived) < REORDER_TIME;
                if !within {
                    self.waiting_bytes -= p.payload.len();
                    if p.sequence.wrapping_sub(next).wrapping_add(1)
                        > retired_through.wrapping_sub(next).wrapping_add(1)
                    {
                        retired_through = p.sequence;
                    }
                }
                within
            });
            self.next = self
                .waiting
                .keys()
                .copied()
                .min_by_key(|p| p.wrapping_sub(nearest))
                .or(Some(retired_through.wrapping_add(1)));
            self.feed_ready(now, output);
        }
    }

    fn feed_ready(&mut self, now: Instant, output: &mut impl FnMut(Assembled<'_>)) {
        while let Some(queued) = self.next.and_then(|i| self.waiting.remove(&i)) {
            self.waiting_bytes -= queued.payload.len();
            self.process(queued.as_packet(), queued.arrived, now, output);
        }
    }

    fn clear_with_loss(&mut self, reason: DropReason, output: &mut impl FnMut(Assembled<'_>)) {
        self.waiting.clear();
        self.waiting_bytes = 0;
        self.next = None;
        self.drop_current(reason, output);
    }

    fn drop_current(&mut self, reason: DropReason, output: &mut impl FnMut(Assembled<'_>)) {
        if let Some(current) = self.current {
            self.retired_timestamp = Some(current);
        }
        self.reset_current();
        self.timeline = None;
        self.waiting_for_sync = true;
        self.generation = self.generation.saturating_add(1);
        output(Assembled::Lost(reason));
    }

    fn reset_current(&mut self) {
        self.current = None;
        self.current_since = None;
        self.frame.clear();
        self.fragment = None;
        self.nals = 0;
        self.picture = false;
        self.first_slice = false;
        self.sync = false;
        for sets in &mut self.staged_parameters {
            sets.clear();
        }
        self.staged_bytes = 0;
    }

    fn process(
        &mut self,
        packet: VideoPacket<'_>,
        arrived: Instant,
        now: Instant,
        output: &mut impl FnMut(Assembled<'_>),
    ) {
        self.next = Some(packet.sequence.wrapping_add(1));
        if self.retired_timestamp == Some(packet.timestamp) {
            return;
        }
        if self.current.is_some_and(|ts| ts != packet.timestamp) {
            self.finish(output);
        }
        let start = self
            .current_since
            .map_or(arrived, |prior| prior.min(arrived));
        self.current = Some(packet.timestamp);
        self.current_since = Some(start);
        if now.saturating_duration_since(start) >= REORDER_TIME {
            self.drop_current(DropReason::Discontinuity, output);
            return;
        }
        let result = match self.codec {
            Codec::Avc => self.avc(packet.payload),
            Codec::Hevc => self.hevc(packet.payload),
        };
        if let Err(error) = result {
            self.drop_current(error, output);
        } else if packet.last {
            self.finish(output);
        }
    }

    fn finish(&mut self, output: &mut impl FnMut(Assembled<'_>)) {
        if self.fragment.is_some() || self.picture && !self.first_slice {
            self.drop_current(DropReason::Malformed, output);
            return;
        }
        if let Err(reason) = self.commit_parameters(output) {
            self.drop_current(reason, output);
            return;
        }
        let measured = self
            .current
            .filter(|_| self.picture)
            .zip(self.current_since);
        if let Some((timestamp, first_arrival)) = measured {
            let have_parameters = !self.parameters[0].is_empty()
                && !self.parameters[1].is_empty()
                && (self.codec == Codec::Avc || !self.parameters[2].is_empty());
            if have_parameters && (!self.waiting_for_sync || self.sync) {
                if self.waiting_for_sync {
                    self.waiting_for_sync = false;
                }
                let ticks = match self.timeline {
                    Some((last, ticks)) => ticks + i64::from(timestamp.wrapping_sub(last) as i32),
                    None => 0,
                };
                self.timeline = Some((timestamp, ticks));
                output(Assembled::Unit(AccessUnit {
                    annex_b: &self.frame,
                    parameters: &self.parameters,
                    codec: self.codec,
                    generation: self.generation,
                    pts_us: ticks.saturating_mul(1_000_000) / CLOCK_HZ,
                    first_arrival,
                    sync_candidate: self.sync,
                }));
            }
        }
        self.reset_current();
    }

    fn avc(&mut self, payload: &[u8]) -> Result<(), DropReason> {
        let (&lead, body) = payload.split_first().ok_or(DropReason::Malformed)?;
        let kind = lead & 31;
        match kind {
            1..=23 => {
                self.ensure_no_fragment()?;
                if self.avcc(payload)? {
                    return Ok(());
                }
                self.nal(kind, payload)
            }
            24 | 25 => {
                self.ensure_no_fragment()?;
                self.aggregation(if kind == 25 {
                    body.get(2..).ok_or(DropReason::Malformed)?
                } else {
                    body
                })
            }
            28 | 29 => {
                let (&fu, tail) = body.split_first().ok_or(DropReason::Malformed)?;
                if fu & 0x20 != 0 {
                    return Err(DropReason::Malformed);
                }
                let tail = if kind == 29 {
                    tail.get(2..).ok_or(DropReason::Malformed)?
                } else {
                    tail
                };
                let rebuilt = (lead & 0xe0) | (fu & 0x1f);
                self.fragment(fu & 0x1f, fu, &[rebuilt], tail)
            }
            _ => Err(DropReason::Malformed),
        }
    }

    fn hevc(&mut self, payload: &[u8]) -> Result<(), DropReason> {
        let head = payload.get(..2).ok_or(DropReason::Malformed)?;
        let kind = (head[0] >> 1) & 63;
        match kind {
            0..=47 => {
                self.ensure_no_fragment()?;
                self.nal(kind, payload)
            }
            48 => {
                self.ensure_no_fragment()?;
                self.aggregation(&payload[2..])
            }
            49 => {
                let (&fu, tail) = payload[2..].split_first().ok_or(DropReason::Malformed)?;
                let rebuilt = [(head[0] & 0x81) | ((fu & 0x3f) << 1), head[1]];
                self.fragment(fu & 0x3f, fu, &rebuilt, tail)
            }
            50 => Ok(()), // PACI is not a deliverable picture NAL.
            _ => Err(DropReason::Malformed),
        }
    }

    fn ensure_no_fragment(&self) -> Result<(), DropReason> {
        if self.fragment.is_some() {
            Err(DropReason::Malformed)
        } else {
            Ok(())
        }
    }

    fn aggregation(&mut self, mut remaining: &[u8]) -> Result<(), DropReason> {
        if remaining.is_empty() {
            return Err(DropReason::Malformed);
        }
        while !remaining.is_empty() {
            let next = take_nalu(&mut remaining)?;
            let kind = match self.codec {
                Codec::Avc => next[0] & 31,
                Codec::Hevc => (next[0] >> 1) & 63,
            };
            if self.codec == Codec::Avc && !(1..=23).contains(&kind) && self.avcc(next)? {
                continue;
            }
            self.nal(kind, next)?;
        }
        Ok(())
    }

    fn avcc(&mut self, packet: &[u8]) -> Result<bool, DropReason> {
        for (start, window) in packet.windows(8).enumerate() {
            if &window[4..] != b"avcC" {
                continue;
            }
            let atom =
                u32::from_be_bytes(window[..4].try_into().map_err(|_| DropReason::Malformed)?)
                    as usize;
            if !(15..=MAX_PARAMETERS).contains(&atom) {
                continue;
            }
            let Some(mut records) = packet.get(start + 8..start + atom) else {
                continue;
            };
            if records[0] != 1 {
                continue;
            }
            let sps = records[5] & 31;
            records = &records[6..];
            let mut sets = Vec::with_capacity(2);
            if sps == 0 || !params_avcc(&mut records, sps, 7, &mut sets) {
                continue;
            }
            let Some((&pps, tail)) = records.split_first() else {
                continue;
            };
            records = tail;
            if pps == 0 || !params_avcc(&mut records, pps, 8, &mut sets) {
                continue;
            }
            for (kind, set) in sets {
                self.parameter(kind, set)?;
            }
            return Ok(true);
        }
        Ok(false)
    }

    fn fragment(
        &mut self,
        kind: u8,
        flags: u8,
        header: &[u8],
        data: &[u8],
    ) -> Result<(), DropReason> {
        let start = flags & 128 != 0;
        let end = flags & 64 != 0;
        if data.is_empty() || start && end {
            return Err(DropReason::Malformed);
        }
        if start {
            self.ensure_no_fragment()?;
            self.check_header(kind, header)?;
            self.admit_nal()?;
            self.extend(ANNEX_B)?;
            let nalu = self.frame.len();
            self.extend(header)?;
            self.fragment = Some(Fragment { kind, nalu });
        } else if self.fragment.as_ref().is_none_or(|f| f.kind != kind) {
            return Err(DropReason::Malformed);
        }
        self.extend(data)?;
        if end {
            let part = self.fragment.take().ok_or(DropReason::Malformed)?;
            if Self::parameter_index(self.codec, part.kind).is_some() {
                let size = self.frame.len() - part.nalu;
                if size > MAX_PARAMETERS {
                    return Err(DropReason::Bounds);
                }
                let stored = self.frame[part.nalu..].to_vec();
                self.frame.truncate(part.nalu - ANNEX_B.len());
                self.parameter(part.kind, &stored)?;
            } else {
                let lead_offset = self.header_size();
                let lead = self.frame.get(part.nalu + lead_offset).copied();
                self.classify(part.kind, lead)?;
            }
        }
        Ok(())
    }

    fn nal(&mut self, kind: u8, data: &[u8]) -> Result<(), DropReason> {
        self.check_header(kind, data)?;
        self.admit_nal()?;
        if Self::parameter_index(self.codec, kind).is_some() {
            return self.parameter(kind, data);
        }
        self.classify(kind, data.get(self.header_size()).copied())?;
        self.extend(ANNEX_B)?;
        self.extend(data)
    }

    fn check_header(&self, kind: u8, data: &[u8]) -> Result<(), DropReason> {
        let valid = match self.codec {
            Codec::Avc => !data.is_empty() && (1..=23).contains(&kind) && data[0] & 128 == 0,
            Codec::Hevc => data.len() >= 2 && kind < 48 && data[0] & 128 == 0 && data[1] & 7 != 0,
        };
        if valid {
            Ok(())
        } else {
            Err(DropReason::Malformed)
        }
    }

    fn header_size(&self) -> usize {
        match self.codec {
            Codec::Avc => 1,
            Codec::Hevc => 2,
        }
    }

    fn classify(&mut self, kind: u8, first_payload_byte: Option<u8>) -> Result<(), DropReason> {
        let (vcl, has_slice_header, independent) = match self.codec {
            Codec::Avc => (
                (1..=5).contains(&kind),
                matches!(kind, 1 | 2 | 5),
                kind == 5,
            ),
            // BLA and IDR only; CRA needs explicit leading-picture handling.
            Codec::Hevc => (kind < 32, kind < 32, (16..=20).contains(&kind)),
        };
        if !vcl {
            return Ok(());
        }
        // AVC first_mb_in_slice == 0 is the one-bit unsigned Exp-Golomb
        // value 1; HEVC starts its slice segment header with the same bit.
        let first = if has_slice_header {
            first_payload_byte.ok_or(DropReason::Malformed)? & 0x80 != 0
        } else {
            false
        };
        if self.picture && first {
            // Two distinct picture starts cannot be a single picture AU.
            return Err(DropReason::Malformed);
        }
        if !self.picture {
            self.first_slice = first;
            self.sync = first && independent;
        }
        self.picture = true;
        Ok(())
    }

    fn parameter_index(codec: Codec, kind: u8) -> Option<usize> {
        match (codec, kind) {
            (Codec::Avc, 7) => Some(0),
            (Codec::Avc, 8) => Some(1),
            (Codec::Hevc, 32) => Some(0),
            (Codec::Hevc, 33) => Some(1),
            (Codec::Hevc, 34) => Some(2),
            _ => None,
        }
    }

    fn parameter(&mut self, kind: u8, bytes: &[u8]) -> Result<(), DropReason> {
        let index = Self::parameter_index(self.codec, kind).ok_or(DropReason::Malformed)?;
        let candidates = &mut self.staged_parameters[index];
        if !candidates.iter().any(|s| s == bytes) {
            if candidates.len() == 32
                || bytes.len() > MAX_PARAMETERS.saturating_sub(self.staged_bytes)
            {
                return Err(DropReason::Bounds);
            }
            candidates.push(bytes.to_vec());
            self.staged_bytes += bytes.len();
        }
        Ok(())
    }

    fn commit_parameters(
        &mut self,
        output: &mut impl FnMut(Assembled<'_>),
    ) -> Result<(), DropReason> {
        let required = if self.codec == Codec::Avc { 2 } else { 3 };
        for staged in &mut self.staged_parameters {
            staged.sort();
        }
        let changed = self.parameters[..required]
            .iter()
            .zip(&self.staged_parameters[..required])
            .any(|(active, staged)| !staged.is_empty() && active != staged);
        if !changed {
            return Ok(());
        }

        let complete = self.staged_parameters[..required]
            .iter()
            .all(|sets| !sets.is_empty());
        if !complete {
            // An incremental replacement needs validated CSD IDs and a
            // reference-chain parser; this first route never mixes it with
            // retained older sets to manufacture readiness.
            self.parameters.iter_mut().for_each(Vec::clear);
            return Err(DropReason::IncompleteParameters);
        }
        for (active, staged) in self.parameters.iter_mut().zip(&mut self.staged_parameters) {
            std::mem::swap(active, staged);
        }
        if !self.waiting_for_sync {
            self.generation = self.generation.saturating_add(1);
        }
        self.waiting_for_sync = true;
        self.timeline = None;
        // Retire the decoder generation immediately, even for a CSD-only AU.
        output(Assembled::FormatPending(self.generation));
        Ok(())
    }

    fn admit_nal(&mut self) -> Result<(), DropReason> {
        if self.nals >= MAX_NALS {
            return Err(DropReason::Bounds);
        }
        self.nals += 1;
        Ok(())
    }

    fn extend(&mut self, bytes: &[u8]) -> Result<(), DropReason> {
        if bytes.len() > MAX_UNIT - self.frame.len() {
            return Err(DropReason::Bounds);
        }
        // Reserve exactly the known byte delta. The retained buffer cannot
        // silently double its allowed size during a large keyframe.
        if bytes.len() > self.frame.capacity() - self.frame.len() {
            let min = self.frame.len() + bytes.len();
            let capacity = min.next_power_of_two().min(MAX_UNIT);
            self.frame.reserve_exact(capacity - self.frame.len());
        }
        self.frame.extend_from_slice(bytes);
        Ok(())
    }
}

fn take_nalu<'a>(bytes: &mut &'a [u8]) -> Result<&'a [u8], DropReason> {
    let length = bytes.get(..2).ok_or(DropReason::Malformed)?;
    let len = usize::from(u16::from_be_bytes([length[0], length[1]]));
    if len == 0 {
        return Err(DropReason::Malformed);
    }
    let nalu = bytes.get(2..2 + len).ok_or(DropReason::Malformed)?;
    *bytes = &bytes[2 + len..];
    Ok(nalu)
}

fn params_avcc<'a>(
    bytes: &mut &'a [u8],
    count: u8,
    kind: u8,
    out: &mut Vec<(u8, &'a [u8])>,
) -> bool {
    for _ in 0..count {
        let Ok(set) = take_nalu(bytes) else {
            return false;
        };
        if set[0] & 0x9f != kind {
            return false;
        }
        out.push((kind, set));
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assembled(
        a: &mut Assembler,
        sequence: u16,
        timestamp: u32,
        last: bool,
        data: &[u8],
        at: Instant,
        received: &mut Vec<(Vec<u8>, i64, u64, bool)>,
    ) {
        a.push(
            VideoPacket {
                codec: a.codec,
                source: a.source,
                sequence,
                timestamp,
                last,
                payload: data,
            },
            at,
            |event| {
                if let Assembled::Unit(u) = event {
                    received.push((u.annex_b.to_vec(), u.pts_us, u.generation, u.sync_candidate));
                }
            },
        );
    }

    #[test]
    fn h264_stap_fua_out_of_order_uses_one_anchored_au_and_real_timestamp() {
        let mut a = Assembler::new(Codec::Avc, 7);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            0xfffe,
            0xffff_fff0,
            false,
            &[0x78, 0, 3, 0x67, 1, 2, 0, 2, 0x68, 3],
            now,
            &mut visible,
        );
        assembled(
            &mut a,
            0,
            0xffff_fff0,
            true,
            &[0x7c, 0x45, 8, 7],
            now,
            &mut visible,
        );
        assert!(visible.is_empty());
        assembled(
            &mut a,
            0xffff,
            0xffff_fff0,
            false,
            &[0x7c, 0x85, 0x85, 6],
            now,
            &mut visible,
        );
        assert_eq!(
            visible,
            [(vec![0, 0, 0, 1, 0x65, 0x85, 6, 8, 7], 0, 1, true)]
        );
        assembled(&mut a, 1, 784, true, &[0x41, 0x81], now, &mut visible);
        assert_eq!(visible[1], (vec![0, 0, 0, 1, 0x41, 0x81], 33_333, 1, false));
    }

    #[test]
    fn hevc_cra_does_not_restart_after_gap_but_idr_does() {
        let mut a = Assembler::new(Codec::Hevc, 8);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            1,
            100,
            false,
            &[
                0x60, 1, 0, 3, 0x40, 1, 2, 0, 3, 0x42, 1, 3, 0, 3, 0x44, 1, 4,
            ],
            now,
            &mut visible,
        );
        assembled(&mut a, 2, 100, true, &[0x26, 1, 0xc2], now, &mut visible);
        assert_eq!(visible.len(), 1);
        assembled(&mut a, 4, 900, true, &[0x02, 1, 0xc2], now, &mut visible);
        assert_eq!(visible.len(), 1);
        let later = now + REORDER_TIME;
        let mut loss = false;
        a.tick(later, |event| {
            loss |= matches!(event, Assembled::Lost(DropReason::Discontinuity))
        });
        assert!(loss);
        assembled(&mut a, 3, 900, true, &[0x26, 1, 0xc2], later, &mut visible);
        assembled(&mut a, 5, 1700, true, &[0x2a, 1, 0xc2], later, &mut visible);
        assert_eq!(visible.len(), 1);
        assembled(
            &mut a,
            6,
            2500,
            false,
            &[0x62, 1, 0x93, 0x87],
            later,
            &mut visible,
        );
        assembled(
            &mut a,
            7,
            2500,
            true,
            &[0x62, 1, 0x53, 0x08],
            later,
            &mut visible,
        );
        assert_eq!(visible[1], (vec![0, 0, 0, 1, 0x26, 1, 0x87, 8], 0, 2, true));
    }

    #[test]
    fn malformed_config_does_not_replace_live_parameter_sets() {
        let mut a = Assembler::new(Codec::Avc, 9);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            1,
            44,
            false,
            &[0x78, 0, 2, 0x67, 1, 0, 2, 0x67, 2, 0, 2, 0x68, 3],
            now,
            &mut visible,
        );
        assembled(&mut a, 2, 44, true, &[0x65, 0x81], now, &mut visible);
        assert_eq!(visible.len(), 1);
        assert_eq!(a.parameters[0], [vec![0x67, 1], vec![0x67, 2]]);
        assembled(
            &mut a,
            3,
            844,
            true,
            &[0x78, 0, 2, 0x67, 9, 0, 2, 0x68],
            now,
            &mut visible,
        );
        assert_eq!(a.parameters[0], [vec![0x67, 1], vec![0x67, 2]]);
        assembled(&mut a, 4, 1644, true, &[0x41, 0x81], now, &mut visible);
        assert_eq!(visible.len(), 1);
        assembled(&mut a, 5, 2444, true, &[0x65, 0x81], now, &mut visible);
        assert_eq!(visible[1].1, 0);
        assert_eq!(visible[1].2, 2);
    }
    #[test]
    fn partial_au_expires_even_if_no_reorder_packet_waits() {
        let mut a = Assembler::new(Codec::Avc, 9);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            1,
            44,
            true,
            &[0x78, 0, 2, 0x67, 1, 0, 2, 0x68, 3],
            now,
            &mut visible,
        );
        assembled(
            &mut a,
            2,
            844,
            false,
            &[0x7c, 0x85, 0x80, 1],
            now,
            &mut visible,
        );
        assert!(a.waiting.is_empty());
        let later = now + REORDER_TIME + Duration::from_millis(5);
        let mut loss = false;
        a.tick(later, |event| {
            loss |= matches!(event, Assembled::Lost(DropReason::Discontinuity))
        });
        assert!(loss);
        // Neither a contiguous FU tail nor another full IDR encoded with
        // the retired timestamp can turn the stale unit into an anchor.
        assembled(&mut a, 3, 844, true, &[0x7c, 0x45, 1], later, &mut visible);
        assembled(&mut a, 4, 844, true, &[0x65, 0x80, 2], later, &mut visible);
        assert!(visible.is_empty());
        assembled(&mut a, 5, 1644, true, &[0x65, 0x80, 3], later, &mut visible);
        assert_eq!(visible.len(), 1);
        assert_eq!(visible[0].2, 2);
    }

    #[test]
    fn missing_first_slice_does_not_masquerade_as_an_idr() {
        let mut a = Assembler::new(Codec::Avc, 9);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            1,
            20,
            true,
            &[0x78, 0, 2, 0x67, 1, 0, 2, 0x68, 3],
            now,
            &mut visible,
        );
        assembled(&mut a, 3, 820, true, &[0x65, 0x61], now, &mut visible);
        a.tick(now + REORDER_TIME, |_| {});
        // Second slice of an IDR is a legal NAL, but the first bit is zero.
        assembled(
            &mut a,
            4,
            820,
            true,
            &[0x65, 0x61],
            now + REORDER_TIME,
            &mut visible,
        );
        assert!(visible.is_empty());
        assembled(
            &mut a,
            5,
            1620,
            false,
            &[0x65, 0x80],
            now + REORDER_TIME,
            &mut visible,
        );
        assembled(
            &mut a,
            6,
            1620,
            true,
            &[0x65, 0x61],
            now + REORDER_TIME,
            &mut visible,
        );
        assert_eq!(visible.len(), 1);
        assert_eq!(
            visible[0].0,
            vec![0, 0, 0, 1, 0x65, 0x80, 0, 0, 0, 1, 0x65, 0x61]
        );
    }
    #[test]
    fn csd_only_change_invalidates_before_a_following_keyframe() {
        let mut a = Assembler::new(Codec::Avc, 9);
        let now = Instant::now();
        let mut visible = Vec::new();
        assembled(
            &mut a,
            1,
            44,
            false,
            &[0x78, 0, 2, 0x67, 1, 0, 2, 0x68, 2],
            now,
            &mut visible,
        );
        assembled(&mut a, 2, 44, true, &[0x65, 0x80], now, &mut visible);
        assert_eq!(visible.len(), 1);
        let mut pending = None;
        a.push(
            VideoPacket {
                codec: Codec::Avc,
                source: 9,
                sequence: 3,
                timestamp: 844,
                last: true,
                payload: &[0x78, 0, 2, 0x67, 3, 0, 2, 0x68, 4],
            },
            now,
            |event| match event {
                Assembled::FormatPending(epoch) => pending = Some(epoch),
                Assembled::Unit(_) => panic!("CSD-only AU is not a picture"),
                Assembled::Lost(_) => panic!("complete new snapshot should be retained"),
            },
        );
        assert_eq!(pending, Some(2));
        assembled(&mut a, 4, 1644, true, &[0x41, 0x80], now, &mut visible);
        assert_eq!(visible.len(), 1);
        assembled(&mut a, 5, 2444, true, &[0x65, 0x80], now, &mut visible);
        assert_eq!(visible[1].2, 2);

        let mut lost = false;
        a.push(
            VideoPacket {
                codec: Codec::Avc,
                source: 9,
                sequence: 6,
                timestamp: 3244,
                last: true,
                payload: &[0x67, 9],
            },
            now,
            |event| lost |= matches!(event, Assembled::Lost(DropReason::IncompleteParameters)),
        );
        assert!(lost);
        assert!(a.parameters[0].is_empty() && a.parameters[1].is_empty());
        assembled(&mut a, 7, 4044, true, &[0x65, 0x80], now, &mut visible);
        assert_eq!(visible.len(), 2);
    }
}

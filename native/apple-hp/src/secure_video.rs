// SPDX-License-Identifier: GPL-3.0-or-later
// Based on internal/rfb/media/{srtp,rtp}.go of the pinned upstream project.
// Media packets are authenticated before decryption, replay admission, or
// exposure to the consumer. The caller owns the buffer and the session.

use crate::negotiation::SupportedVideo;
use aes::{
    cipher::{InnerIvInit, KeyInit, KeyIvInit, StreamCipher},
    Aes256,
};
use ctr::Ctr128BE;
use hmac::{Hmac, Mac};
use sha1::Sha1;
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const AUTH_TAG: usize = 10;
const SALT: usize = 14;
const MAX_DATAGRAM: usize = 65_507;
const RR_HEADER: usize = 8;
const SRTP_HEADER: usize = 12;
const MAX_AUTH_SOURCES: usize = 16;
const WINDOW: u64 = 4_096;
const MAX_INDEX: u64 = (1 << 48) - 1;
const MAX_RTCP_INDEX: u32 = 0x7fff_ffff;
type AesCtr = Ctr128BE<Aes256>;
type LegacyMac = Hmac<Sha1>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DatagramError {
    Malformed,
    WrongCodec,
    WrongSource,
    Authentication,
    Replay,
    SourceBudget,
    KeyExpired,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Codec {
    Avc,
    Hevc,
}

pub enum Received<'a> {
    Video(VideoPacket<'a>),
    Feedback(&'a [u8]),
}

pub struct VideoPacket<'a> {
    pub codec: Codec,
    pub sequence: u16,
    pub timestamp: u32,
    pub source: u32,
    pub last: bool,
    pub payload: &'a [u8],
}

pub struct PacketPlane {
    video: Keys,
    feedback: Keys,
    transmit: Keys,
    video_replay: Sources,
    feedback_replay: Sources,
    next_feedback: u32,
    capabilities: SupportedVideo,
    local_source: u32,
    expected_source: Option<u32>,
}

impl PacketPlane {
    pub(crate) fn new(
        inbound: &[u8; 46],
        outbound: &[u8; 46],
        capabilities: SupportedVideo,
        local_source: u32,
        expected_source: Option<u32>,
    ) -> Self {
        Self {
            video: Keys::derive(inbound, 0),
            feedback: Keys::derive(inbound, 3),
            transmit: Keys::derive(outbound, 3),
            video_replay: Sources::new(),
            feedback_replay: Sources::new(),
            next_feedback: 0,
            capabilities,
            local_source,
            expected_source,
        }
    }

    pub fn receive<'a>(&mut self, packet: &'a mut [u8]) -> Result<Received<'a>, DatagramError> {
        if packet.len() > MAX_DATAGRAM
            || packet.len() < SRTP_HEADER + AUTH_TAG
            || packet[0] >> 6 != 2
        {
            return Err(DatagramError::Malformed);
        }
        if (192..=223).contains(&packet[1]) {
            return self.receive_feedback(packet).map(Received::Feedback);
        }
        let (body, tag) = packet.split_at_mut(packet.len() - AUTH_TAG);
        let header = RtpHeader::read(body)?;
        let index = self.video_replay.estimate(header.source, header.sequence)?;
        self.video_replay.check(header.source, index)?;
        let rollover = ((index >> 16) as u32).to_be_bytes();
        if !self.video.authenticates(body, &rollover, tag) {
            return Err(DatagramError::Authentication);
        }
        if self
            .expected_source
            .is_some_and(|source| source != header.source)
        {
            return Err(DatagramError::WrongSource);
        }
        let codec = match body[1] & 127 {
            100 if self.capabilities.hevc => Codec::Hevc,
            123 | 126 if self.capabilities.avc => Codec::Avc,
            _ => return Err(DatagramError::WrongCodec),
        };
        let (head, payload) = body.split_at_mut(header.len);
        self.video.crypt(header.source, index, payload);
        let len = match head[0] & 0x20 != 0 {
            true => {
                let pad = usize::from(*payload.last().ok_or(DatagramError::Malformed)?);
                if pad == 0 || pad > payload.len() {
                    return Err(DatagramError::Malformed);
                }
                payload.len() - pad
            }
            false => payload.len(),
        };
        self.video_replay.accept(header.source, index)?;
        Ok(Received::Video(VideoPacket {
            codec,
            sequence: header.sequence,
            timestamp: header.timestamp,
            source: header.source,
            last: head[1] & 0x80 != 0,
            payload: &payload[..len],
        }))
    }

    fn receive_feedback<'a>(&mut self, packet: &'a mut [u8]) -> Result<&'a [u8], DatagramError> {
        let (body, tag) = packet.split_at_mut(packet.len() - AUTH_TAG);
        if !self.feedback.authenticates(body, &[], tag) {
            return Err(DatagramError::Authentication);
        }
        let (clear, word) = body.split_at_mut(body.len() - 4);
        let word = be_u32(word)?;
        let i = u64::from(word & MAX_RTCP_INDEX);
        let ssrc = be_u32(&clear[4..])?;
        self.feedback_replay.check(ssrc, i)?;
        if word & 0x8000_0000 != 0 {
            self.feedback.crypt(ssrc, i, &mut clear[8..]);
        }
        self.feedback_replay.accept(ssrc, i)?;
        Ok(clear)
    }

    pub fn local_source(&self) -> u32 {
        self.local_source
    }

    /// Encodes one feedback datagram for the connection owner. Uses the
    /// preallocated caller buffer and never recycles the feedback index.
    pub fn protect_feedback(
        &mut self,
        packet: &[u8],
        dst: &mut Vec<u8>,
    ) -> Result<(), DatagramError> {
        if packet.len() < RR_HEADER
            || packet.len() > MAX_DATAGRAM - 4 - AUTH_TAG
            || packet[0] >> 6 != 2
            || !(192..=223).contains(&packet[1])
            || be_u32(&packet[4..])? != self.local_source
        {
            return Err(DatagramError::Malformed);
        }
        if self.next_feedback > MAX_RTCP_INDEX {
            return Err(DatagramError::KeyExpired);
        }
        let index = self.next_feedback;
        dst.clear();
        dst.extend_from_slice(packet);
        self.transmit
            .crypt(self.local_source, u64::from(index), &mut dst[8..]);
        dst.extend_from_slice(&(index | 0x8000_0000).to_be_bytes());
        let tag = self.transmit.tag(dst, &[]);
        dst.extend_from_slice(&tag);
        self.next_feedback += 1;
        Ok(())
    }
}

struct Keys {
    aes: Aes256,
    mac: LegacyMac,
    salt: Zeroizing<[u8; SALT]>,
}

impl Keys {
    fn derive(master: &[u8; 46], label: u8) -> Self {
        let expand = |label, output: &mut [u8]| {
            let mut iv = Zeroizing::new([0_u8; 16]);
            iv[..SALT].copy_from_slice(&master[32..]);
            iv[7] ^= label;
            AesCtr::new(master[..32].into(), (&*iv).into()).apply_keystream(output);
        };
        let mut key = Zeroizing::new([0_u8; 32]);
        let mut mac = Zeroizing::new([0_u8; 20]);
        let mut salt = Zeroizing::new([0_u8; SALT]);
        expand(label, &mut *key);
        expand(label + 1, &mut *mac);
        expand(label + 2, &mut *salt);
        Self {
            aes: Aes256::new((&*key).into()),
            mac: <LegacyMac as Mac>::new_from_slice(&mac[..]).expect("fixed HMAC key"),
            salt,
        }
    }

    fn crypt(&self, source: u32, index: u64, data: &mut [u8]) {
        let mut iv = Zeroizing::new([0_u8; 16]);
        iv[..SALT].copy_from_slice(&*self.salt);
        for (d, s) in iv[4..8].iter_mut().zip(source.to_be_bytes()) {
            *d ^= s;
        }
        for (d, s) in iv[8..].iter_mut().zip((index << 16).to_be_bytes()) {
            *d ^= s;
        }
        AesCtr::from_core(ctr::CtrCore::inner_iv_init(self.aes.clone(), (&*iv).into()))
            .apply_keystream(data);
    }

    fn tag(&self, body: &[u8], tail: &[u8]) -> [u8; AUTH_TAG] {
        let mut mac = self.mac.clone();
        mac.update(body);
        mac.update(tail);
        let mut tag = [0_u8; AUTH_TAG];
        tag.copy_from_slice(&mac.finalize().into_bytes()[..AUTH_TAG]);
        tag
    }

    fn authenticates(&self, body: &[u8], tail: &[u8], expected: &[u8]) -> bool {
        bool::from(self.tag(body, tail).ct_eq(expected))
    }
}

struct RtpHeader {
    len: usize,
    sequence: u16,
    timestamp: u32,
    source: u32,
}

impl RtpHeader {
    fn read(body: &[u8]) -> Result<Self, DatagramError> {
        let mut len = SRTP_HEADER + 4 * usize::from(body[0] & 15);
        if body[0] & 16 != 0 {
            let ext = body.get(len..len + 4).ok_or(DatagramError::Malformed)?;
            len += 4 + 4 * usize::from(u16::from_be_bytes([ext[2], ext[3]]));
        }
        if len > body.len() {
            return Err(DatagramError::Malformed);
        }
        Ok(Self {
            len,
            sequence: u16::from_be_bytes([body[2], body[3]]),
            timestamp: be_u32(&body[4..])?,
            source: be_u32(&body[8..])?,
        })
    }
}

fn be_u32(data: &[u8]) -> Result<u32, DatagramError> {
    Ok(u32::from_be_bytes(
        data.get(..4)
            .ok_or(DatagramError::Malformed)?
            .try_into()
            .map_err(|_| DatagramError::Malformed)?,
    ))
}

struct Sources(Vec<(u32, Replay)>);

impl Sources {
    fn new() -> Self {
        Self(Vec::with_capacity(MAX_AUTH_SOURCES))
    }

    fn estimate(&self, id: u32, sequence: u16) -> Result<u64, DatagramError> {
        if let Some((_, replay)) = self.0.iter().find(|&(s, _)| *s == id) {
            replay.estimate(sequence)
        } else {
            Ok(u64::from(sequence))
        }
    }

    fn check(&self, id: u32, index: u64) -> Result<(), DatagramError> {
        match self.0.iter().find(|&(s, _)| *s == id) {
            Some((_, replay)) => replay.check(index),
            None if self.0.len() >= MAX_AUTH_SOURCES => Err(DatagramError::SourceBudget),
            None => Ok(()),
        }
    }

    fn accept(&mut self, id: u32, index: u64) -> Result<(), DatagramError> {
        if let Some((_, r)) = self.0.iter_mut().find(|(s, _)| *s == id) {
            r.mark(index);
        } else {
            if self.0.len() >= MAX_AUTH_SOURCES {
                return Err(DatagramError::SourceBudget);
            }
            let mut r = Replay {
                highest: index,
                ring: [0; 64],
            };
            r.mark(index);
            self.0.push((id, r));
        }
        Ok(())
    }
}

struct Replay {
    highest: u64,
    ring: [u64; 64],
}

impl Replay {
    fn estimate(&self, sequence: u16) -> Result<u64, DatagramError> {
        let old = i32::from(self.highest as u16);
        let new = i32::from(sequence);
        let mut rollovers = self.highest >> 16;
        if old < 32_768 && new - old > 32_768 && rollovers != 0 {
            rollovers -= 1;
        } else if old >= 32_768 && old - 32_768 > new {
            rollovers += 1;
        }
        let index = (rollovers << 16) | u64::from(sequence);
        if index > MAX_INDEX {
            return Err(DatagramError::KeyExpired);
        }
        Ok(index)
    }

    fn check(&self, i: u64) -> Result<(), DatagramError> {
        if i <= self.highest {
            let (slot, mask) = Self::slot(i);
            if self.highest - i >= WINDOW || self.ring[slot] & mask != 0 {
                return Err(DatagramError::Replay);
            }
        }
        Ok(())
    }

    fn mark(&mut self, i: u64) {
        if i > self.highest {
            if i - self.highest >= WINDOW {
                self.ring.fill(0);
            } else {
                for advanced in self.highest + 1..=i {
                    let (cell, mask) = Self::slot(advanced);
                    self.ring[cell] &= !mask;
                }
            }
            self.highest = i;
        }
        let (cell, mask) = Self::slot(i);
        self.ring[cell] |= mask;
    }

    fn slot(i: u64) -> (usize, u64) {
        (((i % WINDOW) / 64) as usize, 1_u64 << (i % 64))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Synthetic packets generated with OpenSSL AES-CTR and Python HMAC,
    // independently of the Rust implementation.
    const BOUNDARY0: [u8; 25] = [
        0x80, 0xfb, 0xff, 0xff, 0x0, 0x0, 0x3, 0x9, 0x1, 0x2, 0x3, 0x4, 0x64, 0x81, 0xf1, 0x1a,
        0xb7, 0x58, 0x5d, 0x50, 0x2, 0xf, 0xa3, 0x25, 0xff,
    ];
    const BOUNDARY1: [u8; 39] = [
        0xb1, 0xfb, 0x0, 0x0, 0x0, 0x0, 0x3, 0x9, 0x1, 0x2, 0x3, 0x4, 0x0, 0x0, 0x0, 0x2, 0xbe,
        0xde, 0x0, 0x1, 0x0, 0x0, 0x0, 0x0, 0x65, 0xea, 0xf1, 0xfc, 0x3a, 0x6f, 0x75, 0xa2, 0x77,
        0x93, 0x45, 0x85, 0x1f, 0x7a, 0x91,
    ];
    const LATE: [u8; 26] = [
        0x80, 0xfb, 0xff, 0xfe, 0x0, 0x0, 0x3, 0x9, 0x1, 0x2, 0x3, 0x4, 0x6f, 0xaf, 0x86, 0xee,
        0xd5, 0x73, 0xfc, 0x8a, 0xa0, 0x94, 0x6e, 0xf4, 0x66, 0x7c,
    ];
    const HEVC: [u8; 26] = [
        0x80, 0xe4, 0x0, 0x1, 0x0, 0x0, 0x3, 0x9, 0x1, 0x2, 0x3, 0x4, 0x9, 0xa2, 0xe5, 0xfe, 0x28,
        0x36, 0x6a, 0xfc, 0xd5, 0x26, 0x59, 0xb9, 0x94, 0x86,
    ];
    const OTHER: [u8; 41] = [
        0x80, 0xfb, 0x0, 0x7, 0x0, 0x0, 0x3, 0x9, 0x1, 0x2, 0x3, 0x5, 0xc0, 0xa9, 0xf1, 0x7b, 0xa4,
        0xb6, 0x3f, 0x8e, 0xd4, 0xee, 0xb9, 0xc2, 0xc, 0x31, 0x8a, 0x20, 0xe2, 0xb7, 0x3, 0xd5,
        0x18, 0xca, 0x22, 0x2d, 0x21, 0x13, 0x0, 0x8, 0x75,
    ];
    const RTCP0: [u8; 26] = [
        0x80, 0xcc, 0x0, 0x2, 0x1, 0x2, 0x3, 0x4, 0xd8, 0x1f, 0x69, 0xf4, 0x80, 0x0, 0x0, 0x0,
        0xdc, 0x8b, 0x86, 0x4e, 0x50, 0xa7, 0x9c, 0xbc, 0x9a, 0x3b,
    ];
    const RTCP1: [u8; 26] = [
        0x80, 0xcc, 0x0, 0x2, 0x1, 0x2, 0x3, 0x4, 0xfb, 0x36, 0x58, 0xc5, 0x80, 0x0, 0x0, 0x1,
        0xc4, 0x6a, 0x82, 0x6b, 0xb4, 0xc8, 0x3c, 0x6f, 0x4, 0xa1,
    ];
    const RTCP_BODY: [u8; 12] = [
        0x80, 0xcc, 0x0, 0x2, 0x1, 0x2, 0x3, 0x4, 0x44, 0x41, 0x54, 0x41,
    ];

    fn plane() -> PacketPlane {
        let key = std::array::from_fn(|i| i as u8);
        PacketPlane::new(
            &key,
            &key,
            SupportedVideo {
                avc: true,
                hevc: false,
            },
            0x01020304,
            Some(0x01020304),
        )
    }

    fn verify_video(plane: &mut PacketPlane, mut packet: impl AsMut<[u8]>, seq: u16, data: &[u8]) {
        let received = plane.receive(packet.as_mut()).unwrap();
        let Received::Video(video) = received else {
            panic!("wrong packet kind");
        };
        assert_eq!(video.codec, Codec::Avc);
        assert_eq!(video.sequence, seq);
        assert_eq!(video.timestamp, 777);
        assert!(video.last);
        assert_eq!(video.payload, data);
    }

    #[test]
    fn authentication_precedes_mutation_and_retains_wrap_and_reorder() {
        let mut plane = plane();
        let mut tampered = BOUNDARY0;
        tampered[19] ^= 1;
        let original = tampered;
        assert_eq!(
            plane.receive(&mut tampered).err(),
            Some(DatagramError::Authentication)
        );
        assert_eq!(tampered, original);
        verify_video(&mut plane, BOUNDARY0, 65_535, b"one");
        verify_video(&mut plane, BOUNDARY1, 0, b"two");
        verify_video(&mut plane, LATE, 65_534, b"late");
        assert_eq!(
            plane.receive(&mut BOUNDARY0.to_vec()).err(),
            Some(DatagramError::Replay)
        );
        assert_eq!(
            plane.receive(&mut HEVC.to_vec()).err(),
            Some(DatagramError::WrongCodec)
        );
        assert_eq!(
            plane.receive(&mut OTHER.to_vec()).err(),
            Some(DatagramError::WrongSource)
        );
    }

    #[test]
    fn feedback_tags_and_index_match_independent_vectors() {
        let mut plane = plane();
        let mut wire = Vec::new();
        plane.protect_feedback(&RTCP_BODY, &mut wire).unwrap();
        assert_eq!(wire, RTCP0);
        plane.protect_feedback(&RTCP_BODY, &mut wire).unwrap();
        assert_eq!(wire, RTCP1);
        for packet in [RTCP1, RTCP0] {
            let mut buf = packet;
            let Received::Feedback(clean) = plane.receive(&mut buf).unwrap() else {
                panic!("wrong kind");
            };
            assert_eq!(clean, RTCP_BODY);
        }
        assert_eq!(
            plane.receive(&mut RTCP1.to_vec()).err(),
            Some(DatagramError::Replay)
        );
        plane.next_feedback = MAX_RTCP_INDEX + 1;
        assert_eq!(
            plane.protect_feedback(&RTCP_BODY, &mut wire).err(),
            Some(DatagramError::KeyExpired)
        );
    }

    #[test]
    fn replay_window_reuse_clears_only_retired_slots() {
        let mut replay = Replay {
            highest: 0,
            ring: [0; 64],
        };
        replay.mark(0);
        replay.mark(4095);
        assert_eq!(replay.check(0), Err(DatagramError::Replay));
        replay.mark(4096);
        assert_eq!(replay.check(0), Err(DatagramError::Replay));
        assert_eq!(replay.check(4095), Err(DatagramError::Replay));
        assert!(replay.check(4094).is_ok());
        replay.mark(50_000);
        assert!(replay.check(49_999).is_ok());
        assert_eq!(replay.check(4095), Err(DatagramError::Replay));
    }
}

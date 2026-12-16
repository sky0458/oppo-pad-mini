// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from internal/rfb/record.go in nekohasekai/open-screen-sharing.
// This is the legacy Apple control framing, not TLS and not the video SRTP layer.

use crate::admission::{read, Error};
use aes::{
    cipher::{
        block_padding::NoPadding, Block, BlockDecrypt, BlockDecryptMut, BlockEncryptMut, KeyInit,
        KeyIvInit,
    },
    Aes128,
};
use sha1::{Digest, Sha1};
use std::{
    io::{Read, Write},
    ops::Range,
};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const BLOCK: usize = 16;
const CHECKSUM: usize = 20;
const MAX_RECORD: usize = 65_520;
const MAX_BODY: usize = MAX_RECORD - 2 - CHECKSUM;

pub struct RecordKeys {
    key: Zeroizing<[u8; BLOCK]>,
    iv: Zeroizing<[u8; BLOCK]>,
}

impl RecordKeys {
    /// Decodes the initial control rekey rectangle. The connection owner must
    /// be in its authorized key-transition state and check the generation.
    pub fn unwrap(wrap_key: &[u8; BLOCK], body: &[u8; 36]) -> (u32, Self) {
        let cipher = Aes128::new(wrap_key.into());
        let mut key = Zeroizing::new([0_u8; BLOCK]);
        let mut iv = Zeroizing::new([0_u8; BLOCK]);
        key.copy_from_slice(&body[4..20]);
        iv.copy_from_slice(&body[20..]);
        cipher.decrypt_block(Block::<Aes128>::from_mut_slice(&mut *key));
        cipher.decrypt_block(Block::<Aes128>::from_mut_slice(&mut *iv));
        (
            u32::from_be_bytes([body[0], body[1], body[2], body[3]]),
            Self { key, iv },
        )
    }

    pub fn reader(&self) -> RecordReader {
        RecordReader {
            state: State::new(self),
            pending: 0..0,
        }
    }

    pub fn writer(&self) -> RecordWriter {
        RecordWriter {
            state: State::new(self),
        }
    }
}

struct State {
    key: Zeroizing<[u8; BLOCK]>,
    iv: Zeroizing<[u8; BLOCK]>,
    sequence: u32,
    scratch: Zeroizing<Vec<u8>>,
    terminal: bool,
}

impl State {
    fn new(keys: &RecordKeys) -> Self {
        Self {
            key: keys.key.clone(),
            iv: keys.iv.clone(),
            sequence: 0,
            scratch: Zeroizing::new(Vec::new()),
            terminal: false,
        }
    }

    fn ready(&self) -> Result<(), Error> {
        if self.terminal || self.sequence == u32::MAX {
            return Err(Error::InvalidRecord);
        }
        Ok(())
    }

    fn clear_and_resize(&mut self, len: usize) {
        self.scratch.fill(0);
        self.scratch.resize(len, 0);
    }

    fn abandon_on_error<T>(&mut self, result: Result<T, Error>) -> Result<T, Error> {
        if result.is_err() {
            self.terminal = true;
            self.scratch.fill(0);
        }
        result
    }
}

pub struct RecordReader {
    state: State,
    pending: Range<usize>,
}

impl RecordReader {
    /// Returns only fully checked payload. An invalid or partial record makes
    /// this direction terminal and exposes no plaintext to the caller.
    pub fn read_record(&mut self, src: &mut impl Read) -> Result<&[u8], Error> {
        let parsed = self.decode(src);
        let body = self.state.abandon_on_error(parsed)?;
        Ok(&self.state.scratch[body])
    }

    pub(crate) fn has_buffered_plain(&self) -> bool {
        !self.pending.is_empty()
    }

    pub(crate) fn read_plain(
        &mut self,
        src: &mut impl Read,
        data: &mut [u8],
    ) -> Result<usize, Error> {
        if data.is_empty() {
            return Ok(0);
        }
        // Empty framing records are allowed but cannot keep one read alive
        // forever (also bounded by the underlying setup deadline).
        for _ in 0..16 {
            if !self.pending.is_empty() {
                let n = data.len().min(self.pending.len());
                data[..n].copy_from_slice(
                    &self.state.scratch[self.pending.start..self.pending.start + n],
                );
                self.pending.start += n;
                return Ok(n);
            }
            let result = self.decode(src);
            self.pending = self.state.abandon_on_error(result)?;
        }
        self.state.abandon_on_error(Err(Error::InvalidRecord))
    }

    fn decode(&mut self, src: &mut impl Read) -> Result<Range<usize>, Error> {
        let s = &mut self.state;
        s.ready()?;
        let size = usize::from(u16::from_be_bytes(read::<2>(src)?));
        if !(2 * BLOCK..=MAX_RECORD).contains(&size) || size % BLOCK != 0 {
            return Err(Error::InvalidRecord);
        }
        s.clear_and_resize(size);
        src.read_exact(&mut s.scratch)?;
        // CBC continues across records; save the last ciphertext block.
        let mut next_iv = [0_u8; BLOCK];
        next_iv.copy_from_slice(&s.scratch[size - BLOCK..]);
        cbc::Decryptor::<Aes128>::new((&*s.key).into(), (&*s.iv).into())
            .decrypt_padded_mut::<NoPadding>(&mut s.scratch)
            .map_err(|_| Error::InvalidRecord)?;
        let offset = size - CHECKSUM;
        let expected = checksum(s.sequence, &s.scratch[..offset]);
        if !bool::from(expected.ct_eq(&s.scratch[offset..])) {
            return Err(Error::InvalidRecord);
        }
        let len = usize::from(u16::from_be_bytes([s.scratch[0], s.scratch[1]]));
        if 2 + len > offset {
            return Err(Error::InvalidRecord);
        }
        s.iv.copy_from_slice(&next_iv);
        s.sequence += 1;
        Ok(2..2 + len)
    }
}

pub struct RecordWriter {
    state: State,
}

impl RecordWriter {
    /// Writes executable control records only to the caller's existing
    /// transport. A broken partial write is terminal; there is no retry.
    pub fn write_records(&mut self, dst: &mut impl Write, bytes: &[u8]) -> Result<(), Error> {
        let result = self.encode(dst, bytes);
        self.state.abandon_on_error(result)
    }

    fn encode(&mut self, dst: &mut impl Write, bytes: &[u8]) -> Result<(), Error> {
        let s = &mut self.state;
        s.ready()?;
        for body in bytes.chunks(MAX_BODY) {
            s.ready()?;
            let size = (2 + body.len() + CHECKSUM).next_multiple_of(BLOCK);
            let offset = size - CHECKSUM;
            s.clear_and_resize(2 + size);
            s.scratch[..2].copy_from_slice(&(size as u16).to_be_bytes());
            let payload = &mut s.scratch[2..];
            payload[..2].copy_from_slice(&(body.len() as u16).to_be_bytes());
            payload[2..2 + body.len()].copy_from_slice(body);
            let sum = checksum(s.sequence, &payload[..offset]);
            payload[offset..].copy_from_slice(&sum);
            cbc::Encryptor::<Aes128>::new((&*s.key).into(), (&*s.iv).into())
                .encrypt_padded_mut::<NoPadding>(payload, size)
                .map_err(|_| Error::InvalidRecord)?;
            s.iv.copy_from_slice(&payload[size - BLOCK..]);
            dst.write_all(&s.scratch)?;
            s.sequence += 1;
        }
        dst.flush()?;
        Ok(())
    }
}

fn checksum(sequence: u32, body: &[u8]) -> [u8; CHECKSUM] {
    let mut digest = Sha1::new();
    digest.update(sequence.to_be_bytes());
    digest.update(body);
    digest.finalize().into()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn keys() -> RecordKeys {
        RecordKeys {
            key: Zeroizing::new([7_u8; BLOCK]),
            iv: Zeroizing::new([9_u8; BLOCK]),
        }
    }

    #[test]
    fn framing_matches_independent_control_vector() {
        // OpenSSL's fixed synthetic AES and Python hashlib checksum.
        let wrapped = [
            0x00, 0x00, 0x00, 0x03, 0x93, 0x41, 0xd4, 0xe3, 0x75, 0x82, 0x58, 0x46, 0xe4, 0x29,
            0x6b, 0xac, 0xf2, 0x46, 0x48, 0x9a, 0xed, 0x66, 0xf4, 0xf8, 0x5c, 0xa4, 0xc7, 0xd2,
            0x95, 0x5d, 0xe5, 0x3f, 0x47, 0x69, 0x92, 0x93,
        ];
        let wire = [
            0x00, 0x20, 0xb1, 0x11, 0x51, 0xfc, 0xf4, 0xf7, 0x6e, 0xbc, 0xd8, 0x09, 0x0d, 0xae,
            0xfc, 0x47, 0x9a, 0xd0, 0x7f, 0x8a, 0x3b, 0xe2, 0xfc, 0x72, 0x48, 0x72, 0x88, 0xa7,
            0x4f, 0x8d, 0x7f, 0xaa, 0xf6, 0xd1,
        ];
        let (generation, keys) = RecordKeys::unwrap(&[0; 16], &wrapped);
        assert_eq!(generation, 3);
        assert_eq!(
            keys.reader().read_record(&mut wire.as_slice()).unwrap(),
            b"active"
        );
        let mut sent = Vec::new();
        keys.writer().write_records(&mut sent, b"active").unwrap();
        assert_eq!(sent, wire);
    }
    #[test]
    fn multi_record_boundary_and_cbc_chain() {
        let keys = keys();
        let frame = vec![1; MAX_BODY + 53];
        let mut wire = Vec::new();
        keys.writer().write_records(&mut wire, &frame).unwrap();
        let mut src = wire.as_slice();
        let mut reader = keys.reader();
        assert_eq!(reader.read_record(&mut src).unwrap(), &frame[..MAX_BODY]);
        assert_eq!(reader.read_record(&mut src).unwrap(), &frame[MAX_BODY..]);
        assert!(src.is_empty());

        let mut second_record_only = &wire[2 + MAX_RECORD..];
        assert_eq!(
            keys.reader().read_record(&mut second_record_only),
            Err(Error::InvalidRecord)
        );
    }

    #[test]
    fn damaged_or_invalid_record_cannot_resume() {
        let keys = keys();
        let mut wire = Vec::new();
        keys.writer()
            .write_records(&mut wire, b"authorized-control-test")
            .unwrap();
        for (offset, mask) in [(2, 1), (17, 2), (wire.len() - 1, 4)] {
            let mut bad = wire.clone();
            let mut reader = keys.reader();
            bad[offset] ^= mask;
            assert_eq!(
                reader.read_record(&mut bad.as_slice()),
                Err(Error::InvalidRecord)
            );
            assert_eq!(
                reader.read_record(&mut wire.as_slice()),
                Err(Error::InvalidRecord)
            );
        }
        for mut bad in [&[0x00, 0x0f][..], &[0xff, 0xff][..]] {
            assert_eq!(
                keys.reader().read_record(&mut bad),
                Err(Error::InvalidRecord)
            );
        }
        let mut reader = keys.reader();
        assert!(matches!(
            reader.read_record(&mut &wire[..10]),
            Err(Error::Transport(_))
        ));
        assert_eq!(
            reader.read_record(&mut wire.as_slice()),
            Err(Error::InvalidRecord)
        );
    }
}

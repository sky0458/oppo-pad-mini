// SPDX-License-Identifier: GPL-3.0-or-later
// Rust adaptation of the Apple-only wire path in nekohasekai/open-screen-sharing
// at da5b851dc45c7f396a89cafaadcb6fb311c7f26a. See ../UPSTREAM.md.

use crate::srp;
use rand_chacha::ChaCha20Rng;
use rand_core::{OsRng, RngCore, SeedableRng};
use rsa::{
    pkcs1::DecodeRsaPublicKey, pkcs8::DecodePublicKey, traits::PublicKeyParts, Pkcs1v15Encrypt,
    RsaPublicKey,
};
use sha2::{Digest, Sha256};
use std::io::{self, Read, Write};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const APPLE_VERSION: &[u8; 12] = b"RFB 003.889\n";
const APPLE_COMPATIBLE_VERSION: &[u8; 12] = b"RFB 003.888\n";
const SECURITY_APPLE_RSA: u8 = 33;
const SECURITY_APPLE_SRP: u8 = 36;
const MAX_SECURITY_REPLY_SIZE: u32 = 65_536;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    Transport(io::ErrorKind),
    NotApple,
    IncompatibleSecurity,
    InvalidKeyReply,
    PinMismatch,
    InvalidAccount,
    IncompatibleChallenge,
    AuthenticationRejected,
    EntropyUnavailable,
    Cancelled,
    InvalidServerInit,
    MissingHighPerformance,
    NoControlPermission,
    InvalidSessionSelection,
    InvalidRecord,
    UnexpectedControl,
    MediaRejected,
    MediaPortUnconfirmed,
    EndpointNotAllowed,
    AlreadyStarted,
    Deadline,
}

impl From<io::Error> for Error {
    fn from(value: io::Error) -> Self {
        // Do not expose the endpoint, authentication details, or remote strings.
        Self::Transport(value.kind())
    }
}

/// SHA-256 of the exact DER bytes independently enrolled for the intended host.
/// Construction is not evidence of the fingerprint's provenance. This module has
/// no network-based pin enrollment, persistence, or replacement.
pub struct EnrolledKey([u8; 32]);

impl EnrolledKey {
    pub fn from_independently_verified_sha256(fingerprint: [u8; 32]) -> Self {
        Self(fingerprint)
    }
}

/// The exact advertised key matched a locally enrolled pin. The server's SRP
/// proof and the system's session permission are still required. This is not
/// proof of possession of the RSA private key and does not open media or input.
pub struct PinnedPeer<T> {
    io: T,
    advertised_der: Box<[u8]>,
}

impl<T> PinnedPeer<T> {
    /// Abandon the incomplete negotiation. This never sends account data.
    pub fn abort(self) {
        drop(self.io);
    }

    pub fn advertised_key_der(&self) -> &[u8] {
        &self.advertised_der
    }
}

/// The peer's SRP proof and final authentication result were both checked.
/// The app must still obtain control permission and process any session choice.
pub struct Authenticated<'secret, T> {
    pub(crate) io: T,
    pub(crate) wrap_key: Zeroizing<[u8; 16]>,
    pub(crate) username: &'secret str,
    pub(crate) password: &'secret [u8],
}

impl<T> Authenticated<'_, T> {
    pub fn abort(self) {
        drop(self.io);
        drop(self.wrap_key);
    }
}

impl<T: Read + Write> PinnedPeer<T> {
    /// Continue on the same pinned transport. No alternate authentication mode
    /// or reconnect is available. Call from the connection worker, never UI.
    /// The caller owns and is responsible for erasing the borrowed password.
    pub fn authenticate_account<'secret>(
        self,
        username: &'secret str,
        password: &'secret [u8],
        mut cancelled: impl FnMut() -> bool,
    ) -> Result<Authenticated<'secret, T>, Error> {
        let Self {
            mut io,
            advertised_der,
        } = self;
        check_cancelled(&mut cancelled)?;
        if username.is_empty()
            || username.len() > 63
            || username.as_bytes().contains(&0)
            || password.is_empty()
            || password.len() > 1024
        {
            return Err(Error::InvalidAccount);
        }
        // This crate invokes public encryption only. No RSA private keys or
        // private decryption operations are supported by the client.
        const MAX_DER_BYTES: usize = 2048;
        if advertised_der.len() > MAX_DER_BYTES {
            return Err(Error::InvalidKeyReply);
        }
        let rsa = RsaPublicKey::from_public_key_der(&advertised_der)
            .or_else(|_| RsaPublicKey::from_pkcs1_der(&advertised_der))
            .map_err(|_| Error::InvalidKeyReply)?;
        if !(2048..=4096).contains(&rsa.n().bits()) {
            return Err(Error::InvalidKeyReply);
        }
        let mut seed = Zeroizing::new([0_u8; 32]);
        OsRng
            .try_fill_bytes(&mut *seed)
            .map_err(|_| Error::EntropyUnavailable)?;
        let mut rng = ChaCha20Rng::from_seed(*seed);
        let identity = Zeroizing::new(srp_identity(username));
        let encrypted = rsa
            .encrypt(&mut rng, Pkcs1v15Encrypt, &identity)
            .map_err(|_| Error::InvalidKeyReply)?;
        let mut account = Vec::with_capacity(2 + encrypted.len() + 384);
        account.extend_from_slice(&(encrypted.len() as u16).to_be_bytes());
        account.extend_from_slice(&encrypted);
        account.resize(account.len() + 384, 0);
        check_cancelled(&mut cancelled)?;
        send_rsa_body(&mut io, &account)?;

        let challenge = read_sized(&mut io)?;
        let challenge = srp::Challenge::parse(rsa_payload(&challenge)?)?;
        check_cancelled(&mut cancelled)?;
        let mut ephemeral = Zeroizing::new([0_u8; 64]);
        let mut nonce = [0_u8; 16];
        OsRng
            .try_fill_bytes(&mut *ephemeral)
            .map_err(|_| Error::EntropyUnavailable)?;
        OsRng
            .try_fill_bytes(&mut nonce)
            .map_err(|_| Error::EntropyUnavailable)?;
        let exchange = challenge.answer(password, &ephemeral, &nonce)?;
        check_cancelled(&mut cancelled)?;
        let payload = &exchange.client_message;
        let mut proof = Zeroizing::new(Vec::with_capacity((payload.len() + 6).max(1068)));
        proof.extend_from_slice(&((payload.len() + 4) as u16).to_be_bytes());
        proof.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        proof.extend_from_slice(payload);
        let padded_len = proof.len().max(1068);
        proof.resize(padded_len, 0);
        send_rsa_body(&mut io, &proof)?;

        let verification = read_sized(&mut io)?;
        let wrap_key = exchange.verify(rsa_payload(&verification)?)?;
        if u32::from_be_bytes(read::<4>(&mut io)?) != 0 {
            return Err(Error::AuthenticationRejected);
        }
        check_cancelled(&mut cancelled)?;
        Ok(Authenticated {
            io,
            wrap_key,
            username,
            password,
        })
    }
}

pub(crate) fn check_cancelled(cancelled: &mut impl FnMut() -> bool) -> Result<(), Error> {
    if cancelled() {
        Err(Error::Cancelled)
    } else {
        Ok(())
    }
}

fn srp_identity(username: &str) -> Vec<u8> {
    let mut identity = Vec::with_capacity(11 + username.len());
    identity.extend_from_slice(&((username.len() + 7) as u32).to_be_bytes());
    identity.extend_from_slice(&[0, 0, 0, username.len() as u8]);
    identity.extend_from_slice(username.as_bytes());
    identity.extend_from_slice(&[0, 0, 0]);
    identity
}

fn send_rsa_body(io: &mut impl Write, body: &[u8]) -> Result<(), Error> {
    let mut request = Zeroizing::new(Vec::with_capacity(12 + body.len()));
    request.extend_from_slice(&((8 + body.len()) as u32).to_be_bytes());
    request.extend_from_slice(&[1, 0, b'R', b'S', b'A', b'1', 0, 2]);
    request.extend_from_slice(body);
    io.write_all(&request)?;
    io.flush()?;
    Ok(())
}

fn rsa_payload(reply: &[u8]) -> Result<&[u8], Error> {
    let len = reply.get(4..6).ok_or(Error::AuthenticationRejected)?;
    let len = usize::from(u16::from_be_bytes([len[0], len[1]]));
    // An empty envelope never succeeds, even if followed by a zero result.
    reply.get(10..6 + len).ok_or(Error::AuthenticationRejected)
}

/// The production prefix of a strict Apple native session. Takes one already
/// connected transport and never resolves, discovers, or retries another host.
/// Set bounded handshake deadlines on the transport before calling. Errors
/// drop the owned transport; this function cannot fall back to VNC.
pub fn verify_advertised_key<T: Read + Write>(
    mut io: T,
    enrolled: &EnrolledKey,
) -> Result<PinnedPeer<T>, Error> {
    let banner = read::<12>(&mut io)?;
    if &banner != APPLE_VERSION && &banner != APPLE_COMPATIBLE_VERSION {
        return Err(Error::NotApple);
    }
    io.write_all(APPLE_VERSION)?;
    io.flush()?;

    let count = usize::from(read::<1>(&mut io)?[0]);
    let mut offered = [0; u8::MAX as usize];
    io.read_exact(&mut offered[..count])?;
    if !offered[..count].contains(&SECURITY_APPLE_RSA)
        || !offered[..count].contains(&SECURITY_APPLE_SRP)
    {
        return Err(Error::IncompatibleSecurity);
    }

    // The Apple RSA selector travels with the key request, not on its own.
    let request = [
        SECURITY_APPLE_RSA,
        0,
        0,
        0,
        10,
        1,
        0,
        b'R',
        b'S',
        b'A',
        b'1',
        0,
        0,
        0,
        0,
    ];
    io.write_all(&request)?;
    io.flush()?;
    let body = read_sized(&mut io)?;
    let der_len = body.get(4..6).ok_or(Error::InvalidKeyReply)?;
    let der_len = usize::from(u16::from_be_bytes([der_len[0], der_len[1]]));
    let der = body.get(6..6 + der_len).ok_or(Error::InvalidKeyReply)?;
    if der.is_empty() {
        return Err(Error::InvalidKeyReply);
    }
    let actual = Sha256::digest(der);
    if !bool::from(actual.as_slice().ct_eq(&enrolled.0)) {
        return Err(Error::PinMismatch);
    }
    Ok(PinnedPeer {
        io,
        advertised_der: der.into(),
    })
}

pub(crate) fn read<const N: usize>(io: &mut impl Read) -> Result<[u8; N], Error> {
    let mut bytes = [0; N];
    io.read_exact(&mut bytes)?;
    Ok(bytes)
}

fn read_sized(io: &mut impl Read) -> Result<Vec<u8>, Error> {
    let size = u32::from_be_bytes(read::<4>(io)?);
    if size > MAX_SECURITY_REPLY_SIZE {
        return Err(Error::InvalidKeyReply);
    }
    let mut bytes = vec![0; size as usize];
    io.read_exact(&mut bytes)?;
    Ok(bytes)
}

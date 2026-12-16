// SPDX-License-Identifier: GPL-3.0-or-later
//! Tests run against an owned local stream pair with artificial server bytes.
//! No server availability, account login, media, or device compatibility is asserted.

#![cfg(unix)]

use apple_hp::admission::{verify_advertised_key, EnrolledKey, Error};
use sha2::{Digest, Sha256};
use std::{
    io::{Read, Write},
    os::unix::net::UnixStream,
    thread,
    time::Duration,
};

const APPLE_889: &[u8; 12] = b"RFB 003.889\n";
const KEY_REQUEST: [u8; 15] = [33, 0, 0, 0, 10, 1, 0, b'R', b'S', b'A', b'1', 0, 0, 0, 0];
const ENROLLED_BYTES: &[u8] = b"artificial DER bytes; no key material";

fn pin(bytes: &[u8]) -> EnrolledKey {
    EnrolledKey::from_independently_verified_sha256(Sha256::digest(bytes).into())
}

fn peer_pair(
    server: impl FnOnce(UnixStream) + Send + 'static,
) -> (UnixStream, thread::JoinHandle<()>) {
    let (client, peer) = UnixStream::pair().unwrap();
    for socket in [&client, &peer] {
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        socket
            .set_write_timeout(Some(Duration::from_secs(2)))
            .unwrap();
    }
    (client, thread::spawn(move || server(peer)))
}

fn exactly(socket: &mut UnixStream, expected: &[u8]) {
    let mut read = vec![0_u8; expected.len()];
    socket.read_exact(&mut read).unwrap();
    assert_eq!(read, expected);
}

fn assert_closed(mut socket: UnixStream) {
    let mut remaining = Vec::new();
    socket.read_to_end(&mut remaining).unwrap();
    assert!(
        remaining.is_empty(),
        "client sent unexpected bytes after refusal"
    );
}

fn key_request(socket: &mut UnixStream) {
    socket.write_all(b"RFB 0").unwrap();
    socket.write_all(b"03.888\n").unwrap();
    exactly(socket, APPLE_889);
    socket.write_all(&[4, 1, 35, 36, 33]).unwrap();
    exactly(socket, &KEY_REQUEST);
}

fn key_reply(socket: &mut UnixStream, bytes: &[u8]) {
    socket
        .write_all(&(6_u32 + bytes.len() as u32).to_be_bytes())
        .unwrap();
    socket.write_all(&[0, 0, 0, 0]).unwrap();
    socket
        .write_all(&(bytes.len() as u16).to_be_bytes())
        .unwrap();
    socket.write_all(bytes).unwrap();
}

#[test]
fn ordinary_rfb_is_refused_before_the_client_banner() {
    let (client, peer) = peer_pair(|mut s| {
        s.write_all(b"RFB 003.008\n").unwrap();
        assert_closed(s);
    });
    assert!(matches!(
        verify_advertised_key(client, &pin(ENROLLED_BYTES)),
        Err(Error::NotApple)
    ));
    peer.join().unwrap();
}

#[test]
fn rsa_without_srp_is_refused_before_a_key_request() {
    let (client, peer) = peer_pair(|mut s| {
        s.write_all(APPLE_889).unwrap();
        exactly(&mut s, APPLE_889);
        s.write_all(&[3, 33, 35, 30]).unwrap();
        assert_closed(s);
    });
    assert!(matches!(
        verify_advertised_key(client, &pin(ENROLLED_BYTES)),
        Err(Error::IncompatibleSecurity)
    ));
    peer.join().unwrap();
}

#[test]
fn exact_pin_admits_only_the_next_state() {
    let (client, peer) = peer_pair(|mut s| {
        key_request(&mut s);
        key_reply(&mut s, ENROLLED_BYTES);
        assert_closed(s);
    });
    let pending = verify_advertised_key(client, &pin(ENROLLED_BYTES)).unwrap();
    assert_eq!(pending.advertised_key_der(), ENROLLED_BYTES);
    pending.abort();
    peer.join().unwrap();
}

#[test]
fn different_pin_never_leaks_account_data() {
    let (client, peer) = peer_pair(|mut s| {
        key_request(&mut s);
        key_reply(&mut s, b"not the enrolled DER");
        assert_closed(s);
    });
    assert!(matches!(
        verify_advertised_key(client, &pin(ENROLLED_BYTES)),
        Err(Error::PinMismatch)
    ));
    peer.join().unwrap();
}

#[test]
fn oversized_and_truncated_key_replies_fail_before_further_writes() {
    for oversized in [false, true] {
        let (client, peer) = peer_pair(move |mut s| {
            key_request(&mut s);
            if oversized {
                s.write_all(&65_537_u32.to_be_bytes()).unwrap();
            } else {
                s.write_all(&7_u32.to_be_bytes()).unwrap();
                s.write_all(&[0, 0, 0, 0, 0, 2, 99]).unwrap();
            }
            assert_closed(s);
        });
        assert!(matches!(
            verify_advertised_key(client, &pin(ENROLLED_BYTES)),
            Err(Error::InvalidKeyReply)
        ));
        peer.join().unwrap();
    }
}

#[test]
fn pinned_but_malformed_key_fails_before_identity() {
    let (client, peer) = peer_pair(|mut s| {
        key_request(&mut s);
        key_reply(&mut s, ENROLLED_BYTES);
        assert_closed(s);
    });
    let pending = verify_advertised_key(client, &pin(ENROLLED_BYTES)).unwrap();
    assert!(matches!(
        pending.authenticate_account("fixture", b"fictional password", || false),
        Err(Error::InvalidKeyReply)
    ));
    peer.join().unwrap();
}

#[test]
fn cancellation_before_authentication_never_sends_identity() {
    let (client, peer) = peer_pair(|mut s| {
        key_request(&mut s);
        key_reply(&mut s, ENROLLED_BYTES);
        assert_closed(s);
    });
    let pending = verify_advertised_key(client, &pin(ENROLLED_BYTES)).unwrap();
    assert!(matches!(
        pending.authenticate_account("fixture", b"fictional password", || true),
        Err(Error::Cancelled)
    ));
    peer.join().unwrap();
}

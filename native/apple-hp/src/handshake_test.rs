// SPDX-License-Identifier: GPL-3.0-or-later
//! Fictional server fixture using server-side SRP arithmetic to exercise
//! admission, authentication and system-use permission on one local stream.

use crate::{
    admission::{verify_advertised_key, EnrolledKey, Error},
    groups,
};
use rsa::{pkcs1::EncodeRsaPublicKey, BigUint, RsaPublicKey};
use sha2::{Digest, Sha256, Sha512};
use std::{
    io::{Read, Write},
    os::unix::net::UnixStream,
    thread,
    time::Duration,
};

const ACCOUNT: &str = "fixture";
const PASSWORD: &[u8] = b"fictional account pass";
const SALT: &[u8] = b"fixture-salt";
const MODULUS: &[u8] = &groups::N2048;
const WIDTH: usize = 256;

#[derive(Clone, Copy)]
enum Outcome {
    Granted,
    WrongProof,
    Refused,
}

#[test]
fn one_stream_needs_both_server_proof_and_final_result_before_control() {
    for outcome in [Outcome::Granted, Outcome::WrongProof, Outcome::Refused] {
        let (client, server) = UnixStream::pair().unwrap();
        for conn in [&client, &server] {
            conn.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            conn.set_write_timeout(Some(Duration::from_secs(3)))
                .unwrap();
        }
        // Fixture requires a mathematical public RSA representative, no
        // private key or credential-bearing server ever exists.
        let fake_n = BigUint::from_bytes_be(&[0xc9; WIDTH]);
        let rsa = RsaPublicKey::new(fake_n, BigUint::from(65_537_u32)).unwrap();
        let der = rsa.to_pkcs1_der().unwrap();
        let pin =
            EnrolledKey::from_independently_verified_sha256(Sha256::digest(der.as_bytes()).into());
        let service = thread::spawn(move || serve(server, der.as_bytes(), outcome));

        let pending = verify_advertised_key(client, &pin).unwrap();
        let finish = pending
            .authenticate_account(ACCOUNT, PASSWORD, || false)
            .and_then(|auth| {
                auth.initialize_control("Fixture only", |_| panic!("no choice offered"), || false)
            });
        match outcome {
            Outcome::Granted => {
                let granted = finish.unwrap();
                assert_eq!(granted.initial_size(), (1280, 720));
                granted.abort();
            }
            Outcome::WrongProof | Outcome::Refused => {
                assert_eq!(finish.err(), Some(Error::AuthenticationRejected))
            }
        }
        service.join().unwrap();
    }
}

fn serve(mut conn: UnixStream, der: &[u8], outcome: Outcome) {
    conn.write_all(b"RFB 003.889\n").unwrap();
    assert_eq!(&fixed::<12>(&mut conn), b"RFB 003.889\n");
    conn.write_all(&[2, 33, 36]).unwrap();
    assert_eq!(
        fixed::<15>(&mut conn),
        [33, 0, 0, 0, 10, 1, 0, b'R', b'S', b'A', b'1', 0, 0, 0, 0]
    );
    let mut advertised = vec![0_u8; 6];
    advertised[4..6].copy_from_slice(&(der.len() as u16).to_be_bytes());
    advertised.extend_from_slice(der);
    write_sized(&mut conn, &advertised);
    let identity = read_sized(&mut conn);
    assert_eq!(&identity[..10], &[1, 0, b'R', b'S', b'A', b'1', 0, 2, 1, 0]);
    assert_eq!(identity.len(), 8 + 2 + WIDTH + 384);
    assert!(identity[10 + WIDTH..].iter().all(|x| *x == 0));

    let n = BigUint::from_bytes_be(MODULUS);
    let g = BigUint::from(2_u8);
    let b = BigUint::from_bytes_be(&[9; 64]);
    let mut pwd_key = [0_u8; 128];
    pbkdf2::pbkdf2_hmac::<Sha512>(PASSWORD, SALT, 7, &mut pwd_key);
    let x = number(&[SALT, &hash(&[b":", &pwd_key])]);
    let v = g.modpow(&x, &n);
    let k = number(&[MODULUS, &pad(&g)]);
    let b_pub = pad(&((k * &v + g.modpow(&b, &n)) % &n));
    let mut challenge = vec![0, 1, 0];
    challenge.extend_from_slice(MODULUS);
    challenge.extend_from_slice(&[0, 1, 2, SALT.len() as u8]);
    challenge.extend_from_slice(SALT);
    challenge.extend_from_slice(&(WIDTH as u16).to_be_bytes());
    challenge.extend_from_slice(&b_pub);
    challenge.extend_from_slice(&7_u64.to_be_bytes());
    challenge.extend_from_slice(&[0, 0]);
    wrapped(&mut conn, &challenge);

    let response = read_sized(&mut conn);
    assert_eq!(&response[..8], &[1, 0, b'R', b'S', b'A', b'1', 0, 2]);
    let response = &response[14..];
    assert_eq!(&response[..2], &[1, 0]);
    let a_pub = &response[2..2 + WIDTH];
    let proof = &response[3 + WIDTH..3 + WIDTH + 64];
    let u = number(&[a_pub, &b_pub]);
    let z = (BigUint::from_bytes_be(a_pub) * v.modpow(&u, &n)).modpow(&b, &n);
    let session = hash(&[&pad(&z)]);
    let mixed: Vec<_> = hash(&[MODULUS])
        .iter()
        .zip(hash(&[&pad(&g)]))
        .map(|(a, b)| a ^ b)
        .collect();
    let expected = hash(&[&mixed, &hash(&[]), SALT, a_pub, &b_pub, &session]);
    assert_eq!(proof, &expected);
    let mut peer_proof = vec![64];
    peer_proof.extend_from_slice(&hash(&[a_pub, &expected, &session]));
    if matches!(outcome, Outcome::WrongProof) {
        peer_proof[1] ^= 0x80;
    }
    wrapped(&mut conn, &peer_proof);
    if !matches!(outcome, Outcome::WrongProof) {
        let security_result = u32::from(matches!(outcome, Outcome::Refused));
        conn.write_all(&security_result.to_be_bytes()).unwrap();
    }

    if matches!(outcome, Outcome::Granted) {
        assert_eq!(fixed::<1>(&mut conn), [0xc1]);
        let mut prelude = [0_u8; 46];
        prelude[0..2].copy_from_slice(&1280_u16.to_be_bytes());
        prelude[2..4].copy_from_slice(&720_u16.to_be_bytes());
        prelude[20..24].copy_from_slice(&22_u32.to_be_bytes());
        prelude[29] = 2;
        prelude[33] = 0x0c;
        conn.write_all(&prelude).unwrap();
    }
    let mut trailing = Vec::new();
    conn.read_to_end(&mut trailing).unwrap();
    assert!(trailing.is_empty());
}

fn hash(parts: &[&[u8]]) -> [u8; 64] {
    let mut sha = Sha512::new();
    for part in parts {
        sha.update(part);
    }
    sha.finalize().into()
}

fn number(parts: &[&[u8]]) -> BigUint {
    BigUint::from_bytes_be(&hash(parts))
}

fn pad(value: &BigUint) -> [u8; WIDTH] {
    let mut b = [0; WIDTH];
    let v = value.to_bytes_be();
    b[WIDTH - v.len()..].copy_from_slice(&v);
    b
}

fn fixed<const N: usize>(conn: &mut UnixStream) -> [u8; N] {
    let mut b = [0; N];
    conn.read_exact(&mut b).unwrap();
    b
}

fn read_sized(conn: &mut UnixStream) -> Vec<u8> {
    let mut b = vec![0; u32::from_be_bytes(fixed::<4>(conn)) as usize];
    conn.read_exact(&mut b).unwrap();
    b
}

fn write_sized(conn: &mut UnixStream, content: &[u8]) {
    conn.write_all(&(content.len() as u32).to_be_bytes())
        .unwrap();
    conn.write_all(content).unwrap();
}

fn wrapped(conn: &mut UnixStream, content: &[u8]) {
    let mut body = vec![0_u8; 10];
    body[4..6].copy_from_slice(&((content.len() + 4) as u16).to_be_bytes());
    body[6..10].copy_from_slice(&(content.len() as u32).to_be_bytes());
    body.extend_from_slice(content);
    write_sized(conn, &body);
}

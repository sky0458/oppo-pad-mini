// SPDX-License-Identifier: GPL-3.0-or-later
// Rust adaptation of the client proofs in nekohasekai/open-screen-sharing
// internal/rfb/security_apple.go at da5b851dc45c7f396a89cafaadcb6fb311c7f26a.
// Uses audited primitive libraries; the protocol transcript follows that pin.

use crate::{admission::Error, groups};
use crypto_bigint::{
    modular::runtime_mod::{DynResidue, DynResidueParams},
    Encoding, U2048, U4096, U512,
};
use sha2::{Digest, Sha256, Sha512};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const MAX_ROUNDS: u32 = 1_000_000;
const MAX_OPTIONS: usize = 256;

pub(super) struct Challenge<'a> {
    modulus: &'a [u8],
    g: u8,
    public_b: &'a [u8],
    salt: &'a [u8],
    rounds: u32,
    options: &'a [u8],
}

pub(super) struct Exchange {
    pub(super) client_message: Zeroizing<Vec<u8>>,
    expected: Zeroizing<[u8; 64]>,
    wrap_key: Zeroizing<[u8; 16]>,
}

impl<'a> Challenge<'a> {
    pub(super) fn parse(mut fields: &'a [u8]) -> Result<Self, Error> {
        let _leading = take(&mut fields, 1)?;
        let modulus = sized(&mut fields, 2)?;
        let generator = sized(&mut fields, 2)?;
        let salt = sized(&mut fields, 1)?;
        let public_b = sized(&mut fields, 2)?;
        let rounds: [u8; 8] = take(&mut fields, 8)?
            .try_into()
            .map_err(|_| Error::IncompatibleChallenge)?;
        let rounds =
            u32::try_from(u64::from_be_bytes(rounds)).map_err(|_| Error::IncompatibleChallenge)?;
        let options = sized(&mut fields, 2)?;
        let g = match (modulus, generator) {
            (m, [2]) if m == groups::N2048 => 2,
            (m, [5]) if m == groups::N3072 || m == groups::N4096 => 5,
            _ => return Err(Error::IncompatibleChallenge),
        };
        if salt.is_empty()
            || public_b.is_empty()
            || public_b.len() > modulus.len()
            || !(1..=MAX_ROUNDS).contains(&rounds)
            || options.len() > MAX_OPTIONS
        {
            return Err(Error::IncompatibleChallenge);
        }
        Ok(Self {
            modulus,
            g,
            public_b,
            salt,
            rounds,
            options,
        })
    }

    pub(super) fn answer(
        &self,
        password: &[u8],
        ephemeral: &[u8; 64],
        nonce: &[u8; 16],
    ) -> Result<Exchange, Error> {
        let n = int4096(self.modulus);
        let b_pub = int4096(self.public_b);
        // Reject zero/modulus, out-of-field and trivial boundary values before
        // doing any password work. The modulus itself is from a fixed allowlist.
        if b_pub <= U4096::ONE
            || b_pub >= n.wrapping_sub(&U4096::ONE)
            || bool::from(ephemeral.ct_eq(&[0_u8; 64]))
        {
            return Err(Error::IncompatibleChallenge);
        }
        let params = DynResidueParams::new(&n);
        let g_int = U4096::from_u64(u64::from(self.g));
        let g = DynResidue::new(&g_int, params);
        let a = Zeroizing::new(U512::from_be_slice(ephemeral));
        let a_pub = g.pow_bounded_exp(&a, 512).retrieve().to_be_bytes();
        let b_pub_bytes = b_pub.to_be_bytes();
        let g_bytes = g_int.to_be_bytes();
        let start = g_bytes.len() - self.modulus.len();
        let (a_pub, b_pub_bytes, g_bytes) =
            (&a_pub[start..], &b_pub_bytes[start..], &g_bytes[start..]);

        let k = int4096(&hash(&[self.modulus, g_bytes]));
        let u = U512::from_be_slice(&hash(&[a_pub, b_pub_bytes]));
        if bool::from(u.ct_eq(&U512::ZERO)) {
            return Err(Error::AuthenticationRejected);
        }

        let mut pwd_key = Zeroizing::new([0_u8; 128]);
        pbkdf2::pbkdf2_hmac::<Sha512>(password, self.salt, self.rounds, &mut *pwd_key);
        let inner = Zeroizing::new(hash(&[b":", &*pwd_key]));
        let x_digest = Zeroizing::new(hash(&[self.salt, &*inner]));
        let x = Zeroizing::new(U512::from_be_slice(&*x_digest));
        let kgx = DynResidue::new(&k, params).mul(&g.pow_bounded_exp(&x, 512));
        let base = Zeroizing::new(DynResidue::new(&b_pub, params).sub(&kgx));
        if bool::from(base.retrieve().ct_eq(&U4096::ZERO)) {
            return Err(Error::AuthenticationRejected);
        }
        let wide_u: U2048 = u.resize();
        let wide_x: Zeroizing<U2048> = Zeroizing::new(x.resize());
        let wide_a: Zeroizing<U2048> = Zeroizing::new(a.resize());
        // 512 x 512 bits plus 512 bits needs at most 1025 bits.
        let exponent = Zeroizing::new(wide_u.wrapping_mul(&wide_x).wrapping_add(&wide_a));
        let premaster = Zeroizing::new(
            base.pow_bounded_exp(&exponent, 1025)
                .retrieve()
                .to_be_bytes(),
        );
        let key = Zeroizing::new(hash(&[&premaster[start..]]));
        let mut group_digest = hash(&[self.modulus]);
        for (a, b) in group_digest.iter_mut().zip(hash(&[g_bytes])) {
            *a ^= b;
        }
        let proof = Zeroizing::new(hash(&[
            &group_digest,
            &hash(&[]),
            self.salt,
            a_pub,
            b_pub_bytes,
            &*key,
        ]));
        let expected = Zeroizing::new(hash(&[a_pub, &*proof, &*key]));
        let wrap_digest = Zeroizing::new(<[u8; 32]>::from(Sha256::digest(&key[..])));
        let mut wrap_key = Zeroizing::new([0_u8; 16]);
        wrap_key.copy_from_slice(&wrap_digest[..16]);

        let mut client_message =
            Zeroizing::new(Vec::with_capacity(a_pub.len() + self.options.len() + 86));
        client_message.extend_from_slice(&(a_pub.len() as u16).to_be_bytes());
        client_message.extend_from_slice(a_pub);
        client_message.push(64);
        client_message.extend_from_slice(&*proof);
        client_message.extend_from_slice(&(self.options.len() as u16).to_be_bytes());
        client_message.extend_from_slice(self.options);
        client_message.push(16);
        client_message.extend_from_slice(nonce);
        Ok(Exchange {
            client_message,
            expected,
            wrap_key,
        })
    }
}

impl Exchange {
    pub(super) fn verify(self, mut reply: &[u8]) -> Result<Zeroizing<[u8; 16]>, Error> {
        let proof = sized(&mut reply, 1).map_err(|_| Error::AuthenticationRejected)?;
        if !bool::from(proof.ct_eq(&*self.expected)) {
            return Err(Error::AuthenticationRejected);
        }
        Ok(self.wrap_key)
    }
}

fn take<'a>(bytes: &mut &'a [u8], n: usize) -> Result<&'a [u8], Error> {
    let (first, rest) = bytes
        .split_at_checked(n)
        .ok_or(Error::IncompatibleChallenge)?;
    *bytes = rest;
    Ok(first)
}

fn sized<'a>(bytes: &mut &'a [u8], n: usize) -> Result<&'a [u8], Error> {
    let len = match take(bytes, n)? {
        [a] => usize::from(*a),
        [a, b] => usize::from(u16::from_be_bytes([*a, *b])),
        _ => return Err(Error::IncompatibleChallenge),
    };
    take(bytes, len)
}

fn int4096(input: &[u8]) -> U4096 {
    let mut b = [0_u8; 512];
    b[512 - input.len()..].copy_from_slice(input);
    U4096::from_be_slice(&b)
}

fn hash(parts: &[&[u8]]) -> [u8; 64] {
    let mut hash = Sha512::new();
    for bytes in parts {
        hash.update(bytes);
    }
    hash.finalize().into()
}

#[cfg(test)]
mod tests {
    use super::*;

    // Generated independently with Python hashlib and the server-side SRP
    // equation, on a fictional password, parameters and fixed ephemeral test
    // values. This is a transcript-conformance fixture, not a Mac capture.
    const SALT: &[u8] = "SRP fixture only!".as_bytes();
    const TEST_B: [u8; 256] = [
        0x5a, 0xe6, 0x3c, 0x50, 0x57, 0xb5, 0x07, 0x0c, 0x3a, 0x0d, 0xe6, 0x33, 0x4b, 0x49, 0x2a,
        0x3a, 0xe6, 0x02, 0xde, 0x8c, 0xe2, 0xa0, 0x04, 0x7c, 0x14, 0x68, 0xfe, 0x91, 0xcf, 0x24,
        0xcd, 0x92, 0xd6, 0xf0, 0x0b, 0xc1, 0xd8, 0xcd, 0x56, 0xa7, 0x20, 0xae, 0xcf, 0x18, 0xe1,
        0xc0, 0xff, 0xaf, 0x45, 0x01, 0xd0, 0xc6, 0x15, 0xff, 0xc4, 0x6c, 0x79, 0x75, 0xcf, 0xde,
        0x5a, 0xf4, 0x66, 0x13, 0xbe, 0x85, 0x01, 0xd3, 0xb9, 0x27, 0xc5, 0x3c, 0x1d, 0xbe, 0xbf,
        0x9e, 0xb7, 0xab, 0xe9, 0x24, 0x08, 0xa5, 0x2b, 0xbb, 0xbc, 0x19, 0x19, 0x1e, 0x64, 0xef,
        0x84, 0x3a, 0x7b, 0x7c, 0x6b, 0x6d, 0xd8, 0x07, 0x0b, 0x61, 0x18, 0x86, 0xf7, 0xab, 0x20,
        0x58, 0x1a, 0x35, 0xc1, 0xd9, 0xd5, 0xcc, 0x6c, 0xd6, 0x8d, 0xb9, 0x02, 0x74, 0xa6, 0x11,
        0x23, 0x8b, 0xc9, 0x59, 0x47, 0xe4, 0x56, 0xd3, 0x96, 0xbe, 0x05, 0xab, 0xec, 0xc3, 0xfe,
        0x1c, 0x29, 0x6d, 0xac, 0x96, 0x6b, 0x67, 0x80, 0xca, 0x67, 0xcc, 0x41, 0xc0, 0xf9, 0x5c,
        0x6b, 0xa9, 0xef, 0xa9, 0x0c, 0x70, 0x04, 0xad, 0x23, 0x6d, 0xe8, 0x0a, 0xe9, 0x47, 0x80,
        0x0e, 0x2d, 0x5b, 0x60, 0x8e, 0x15, 0xdd, 0xa3, 0x10, 0xa1, 0x3e, 0x26, 0xc3, 0x8f, 0x42,
        0x1a, 0x6f, 0x16, 0x2b, 0xfa, 0x41, 0xf7, 0x84, 0xf4, 0x2f, 0x83, 0x37, 0x7d, 0x55, 0x16,
        0xef, 0xca, 0x5e, 0x03, 0xb3, 0x0f, 0xdd, 0x5c, 0x37, 0x40, 0x62, 0xa8, 0x67, 0xc6, 0x8a,
        0x34, 0x5d, 0x7b, 0x70, 0xef, 0xf0, 0x9e, 0x55, 0xa4, 0x96, 0xb4, 0xd0, 0x0c, 0xba, 0x86,
        0xd2, 0x27, 0xc6, 0xf3, 0x76, 0xd8, 0x9d, 0xe5, 0x65, 0x7e, 0x35, 0x50, 0x34, 0x37, 0x2d,
        0x00, 0xfa, 0x1e, 0x17, 0x4d, 0x52, 0x10, 0x9f, 0x98, 0xe8, 0x9a, 0x82, 0xba, 0x7d, 0x46,
        0x8b,
    ];
    const CLIENT_MESSAGE_SHA256: [u8; 32] = [
        0x7b, 0xf2, 0x0b, 0xc0, 0xa6, 0x52, 0x9c, 0x7f, 0x1f, 0x63, 0xec, 0xbe, 0x11, 0x0f, 0x25,
        0x2e, 0x03, 0x07, 0x17, 0xc9, 0xff, 0x2e, 0x66, 0xb2, 0x7d, 0xf3, 0x81, 0x30, 0x8d, 0x99,
        0x5d, 0x96,
    ];
    const SERVER_PROOF: [u8; 64] = [
        0x11, 0x63, 0x9e, 0x7f, 0xbf, 0x63, 0x10, 0xdf, 0x1d, 0x34, 0x9e, 0xe4, 0x22, 0xe4, 0x18,
        0xd4, 0xa6, 0x18, 0x88, 0x21, 0x6f, 0xf6, 0x91, 0xaa, 0xd5, 0xe2, 0xe1, 0x73, 0x9f, 0xff,
        0x02, 0xd3, 0x02, 0x00, 0x7b, 0x60, 0x9b, 0xc5, 0xe3, 0xe1, 0x5d, 0x9f, 0xc4, 0x79, 0xb5,
        0x29, 0x93, 0x5e, 0xbe, 0x48, 0x05, 0xf2, 0xe7, 0xb2, 0xec, 0xfe, 0xc8, 0x14, 0x97, 0x8c,
        0x42, 0x36, 0x44, 0x83,
    ];
    const WRAP_KEY: [u8; 16] = [
        0x91, 0x62, 0xcf, 0xad, 0x93, 0x8b, 0xb8, 0x7d, 0x3a, 0x53, 0x7b, 0x48, 0xb2, 0xcb, 0x1f,
        0xa2,
    ];

    fn wire(modulus: &[u8], generator: u8, server_public: &[u8], rounds: u64) -> Vec<u8> {
        let mut wire = vec![0];
        wire.extend_from_slice(&(modulus.len() as u16).to_be_bytes());
        wire.extend_from_slice(modulus);
        wire.extend_from_slice(&[0, 1, generator, SALT.len() as u8]);
        wire.extend_from_slice(SALT);
        wire.extend_from_slice(&(server_public.len() as u16).to_be_bytes());
        wire.extend_from_slice(server_public);
        wire.extend_from_slice(&rounds.to_be_bytes());
        wire.extend_from_slice(&[0, 7]);
        wire.extend_from_slice(b"fixture");
        wire
    }

    fn answer(wire: &[u8]) -> Result<Exchange, Error> {
        Challenge::parse(wire)?.answer(
            b"an entirely fictional test account password",
            &std::array::from_fn(|i| (i + 1) as u8),
            &std::array::from_fn(|i| i as u8),
        )
    }

    #[test]
    fn transcript_matches_independent_server_and_wrong_proof_is_terminal() {
        let challenge = wire(&groups::N2048, 2, &TEST_B, 7);
        let answer1 = answer(&challenge).unwrap();
        assert_eq!(
            <[u8; 32]>::from(Sha256::digest(&*answer1.client_message)),
            CLIENT_MESSAGE_SHA256
        );
        let mut reply = vec![64];
        reply.extend_from_slice(&SERVER_PROOF);
        assert_eq!(*answer1.verify(&reply).unwrap(), WRAP_KEY);

        reply[7] ^= 1;
        assert!(matches!(
            answer(&challenge).unwrap().verify(&reply),
            Err(Error::AuthenticationRejected)
        ));
        assert!(matches!(
            answer(&challenge).unwrap().verify(&reply[..40]),
            Err(Error::AuthenticationRejected)
        ));
    }

    #[test]
    fn unknown_group_cost_and_degenerate_public_values_are_rejected() {
        let mut unrecognized = groups::N2048;
        unrecognized[211] ^= 2;
        for bad in [
            wire(&unrecognized, 2, &TEST_B, 7),
            wire(&groups::N2048, 5, &TEST_B, 7),
            wire(&groups::N2048, 2, &TEST_B, 0),
            wire(&groups::N2048, 2, &TEST_B, u64::MAX),
            wire(&groups::N2048, 2, &[0], 7),
            wire(&groups::N2048, 2, &groups::N2048, 7),
        ] {
            assert!(matches!(answer(&bad), Err(Error::IncompatibleChallenge)));
        }
    }
}

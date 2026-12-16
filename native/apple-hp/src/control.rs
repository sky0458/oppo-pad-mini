// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from handshake.go and session.go in pinned nekohasekai/open-screen-sharing.
// Only permissions and negotiated HP capability reach this control boundary.

use crate::admission::{check_cancelled, read, Authenticated, Error};
use aes::{
    cipher::{Block, BlockEncrypt, KeyInit},
    Aes128,
};
use std::io::{Read, Write};
use zeroize::Zeroizing;

const FLAG_OBSERVE_ONLY: u32 = 1;
const FLAG_CONTROL: u32 = 2;
const FLAG_SESSION_CHOICE: u32 = 4;
const FLAG_CAPTURE_DENIED: u32 = 8;
const CLIENT_VIRTUAL_DISPLAY: u8 = 0x1d;
const CLIENT_AUTO_UPDATE: u8 = 0x09;
const CLIENT_MEDIA_STREAM: u8 = 0x1c;
const MAX_SERVER_NAME: u32 = 1 << 20;
const MAX_SESSION_REPLY: usize = u16::MAX as usize;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionChoice {
    SharedConsole,
    OwnSession,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionOffer {
    pub shared_console: bool,
    pub own_session: bool,
}

/// The authenticated server granted control and supports native HP. This is
/// not yet an encrypted ready session: no media, legacy pixels, or input send
/// method is exposed here.
pub struct ControlGranted<T> {
    pub(crate) io: T,
    pub(crate) wrap_key: Zeroizing<[u8; 16]>,
    pub(crate) initial_size: (u16, u16),
    pub(crate) auto_probe: bool,
}

impl<T> ControlGranted<T> {
    pub fn initial_size(&self) -> (u16, u16) {
        self.initial_size
    }

    pub fn abort(self) {
        drop(self.io);
        drop(self.wrap_key);
    }
}

impl<T: Read + Write> Authenticated<'_, T> {
    /// The chooser must reflect an explicit action by the user; a normal
    /// operating system approval may still follow. A missing decision aborts.
    /// Executes on a connection owner; never from a rendering or UI callback.
    pub fn initialize_control(
        self,
        client_label: &str,
        choose: impl FnOnce(SessionOffer) -> Option<SessionChoice>,
        mut cancelled: impl FnMut() -> bool,
    ) -> Result<ControlGranted<T>, Error> {
        let Self {
            mut io,
            wrap_key,
            username,
            password,
        } = self;
        check_cancelled(&mut cancelled)?;
        if client_label.len() > 63 || client_label.as_bytes().contains(&0) {
            return Err(Error::InvalidAccount);
        }
        io.write_all(&[0xc1])?;
        io.flush()?;
        let initial = parse_server_init(&mut io)?;
        check_cancelled(&mut cancelled)?;

        if initial.flags & (FLAG_OBSERVE_ONLY | FLAG_CAPTURE_DENIED) != 0 {
            return Err(Error::NoControlPermission);
        }
        if initial.flags & FLAG_SESSION_CHOICE != 0 {
            let flags = parse_session_prompt(&mut io)?;
            let offered = SessionOffer {
                shared_console: flags & 3 != 0,
                own_session: flags & 0xc == 4,
            };
            if !offered.shared_console && !offered.own_session {
                return Err(Error::NoControlPermission);
            }
            check_cancelled(&mut cancelled)?;
            let choice = choose(offered).ok_or(Error::Cancelled)?;
            check_cancelled(&mut cancelled)?;
            let body = selection_payload(Selection {
                choice,
                offered,
                flags,
                client_label,
                username,
                password,
                wrap_key: &wrap_key,
            })?;
            io.write_all(&(body.len() as u16).to_be_bytes())?;
            io.write_all(&body)?;
            io.flush()?;
            read_system_decision(&mut io)?;
        } else if initial.flags & FLAG_CONTROL == 0 {
            return Err(Error::NoControlPermission);
        }
        check_cancelled(&mut cancelled)?;
        Ok(ControlGranted {
            io,
            wrap_key,
            initial_size: initial.dimensions,
            auto_probe: initial.auto_probe,
        })
    }
}

struct ServerInit {
    dimensions: (u16, u16),
    flags: u32,
    auto_probe: bool,
}

fn parse_server_init(io: &mut impl Read) -> Result<ServerInit, Error> {
    let head = read::<24>(io)?;
    let width = u16::from_be_bytes([head[0], head[1]]);
    let height = u16::from_be_bytes([head[2], head[3]]);
    let len = u32::from_be_bytes([head[20], head[21], head[22], head[23]]);
    if width == 0 || height == 0 || !(22..=MAX_SERVER_NAME).contains(&len) {
        return Err(Error::InvalidServerInit);
    }
    let extension = read::<22>(io)?;
    if extension[..2] != [0, 0] {
        return Err(Error::MissingHighPerformance);
    }
    let bit = |message: u8| extension[6 + usize::from(message / 8)] & (0x80 >> (message % 8)) != 0;
    if !bit(CLIENT_MEDIA_STREAM) || !bit(CLIENT_VIRTUAL_DISPLAY) {
        return Err(Error::MissingHighPerformance);
    }
    let flags = u32::from_be_bytes([extension[2], extension[3], extension[4], extension[5]]);
    discard(io, (len - 22) as usize)?;
    Ok(ServerInit {
        dimensions: (width, height),
        flags,
        auto_probe: bit(CLIENT_AUTO_UPDATE),
    })
}

fn parse_session_prompt(io: &mut impl Read) -> Result<u32, Error> {
    let len = usize::from(u16::from_be_bytes(read::<2>(io)?));
    if len < 11 {
        return Err(Error::InvalidSessionSelection);
    }
    let header = read::<10>(io)?;
    // The remote console user name is deliberately neither retained nor shown.
    discard(io, len - header.len())?;
    Ok(u32::from_be_bytes([
        header[2], header[3], header[4], header[5],
    ]))
}

struct Selection<'a> {
    choice: SessionChoice,
    offered: SessionOffer,
    flags: u32,
    client_label: &'a str,
    username: &'a str,
    password: &'a [u8],
    wrap_key: &'a [u8; 16],
}

fn selection_payload(choice: Selection<'_>) -> Result<Zeroizing<Vec<u8>>, Error> {
    let mut body = match choice.choice {
        SessionChoice::SharedConsole if choice.offered.shared_console => {
            let mut body = Zeroizing::new(vec![0_u8; 72]);
            body[1] = 1;
            body[6] = u8::from(choice.flags & 2 != 0);
            body
        }
        SessionChoice::OwnSession if choice.offered.own_session => {
            if choice.password.len() > 63 || choice.password.contains(&0) {
                return Err(Error::InvalidAccount);
            }
            let mut body = Zeroizing::new(vec![0_u8; 200]);
            body[1] = 2;
            body[6] = 2;
            let creds = &mut body[72..];
            creds[..choice.username.len()].copy_from_slice(choice.username.as_bytes());
            creds[64..64 + choice.password.len()].copy_from_slice(choice.password);
            let cipher = Aes128::new(choice.wrap_key.into());
            for chunk in creds.chunks_exact_mut(16) {
                let mut block = Zeroizing::new(
                    <[u8; 16]>::try_from(&*chunk).map_err(|_| Error::InvalidSessionSelection)?,
                );
                cipher.encrypt_block(Block::<Aes128>::from_mut_slice(&mut *block));
                chunk.copy_from_slice(&*block);
            }
            body
        }
        _ => return Err(Error::InvalidSessionSelection),
    };
    body[8..8 + choice.client_label.len()].copy_from_slice(choice.client_label.as_bytes());
    Ok(body)
}

fn read_system_decision(io: &mut impl Read) -> Result<(), Error> {
    let size = usize::from(u16::from_be_bytes(read::<2>(io)?));
    if !(80..=MAX_SESSION_REPLY).contains(&size) {
        return Err(Error::InvalidSessionSelection);
    }
    let head = read::<3>(io)?;
    discard(io, size - head.len())?;
    if head[2] != 0 {
        return Err(Error::NoControlPermission);
    }
    Ok(())
}

pub(crate) fn discard(io: &mut impl Read, mut size: usize) -> Result<(), Error> {
    let mut scratch = [0_u8; 512];
    while size != 0 {
        let chunk = size.min(scratch.len());
        io.read_exact(&mut scratch[..chunk])?;
        size -= chunk;
    }
    Ok(())
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use aes::cipher::BlockDecrypt;
    use std::{cell::Cell, io, os::unix::net::UnixStream, thread, time::Duration};

    fn pair(
        server: impl FnOnce(UnixStream) + Send + 'static,
    ) -> (Authenticated<'static, UnixStream>, thread::JoinHandle<()>) {
        let (io, peer) = UnixStream::pair().unwrap();
        for conn in [&io, &peer] {
            conn.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            conn.set_write_timeout(Some(Duration::from_secs(2)))
                .unwrap();
        }
        // Exercise only the post-authentication input boundary under test.
        let auth = Authenticated {
            io,
            wrap_key: Zeroizing::new([7; 16]),
            username: "fixture",
            password: b"fictional password",
        };
        (auth, thread::spawn(move || server(peer)))
    }

    fn init(peer: &mut UnixStream, flags: u32, hp: bool) {
        assert_eq!(read::<1>(peer).unwrap(), [0xc1]);
        let mut sample = [0_u8; 46];
        sample[0..2].copy_from_slice(&1280_u16.to_be_bytes());
        sample[2..4].copy_from_slice(&720_u16.to_be_bytes());
        sample[20..24].copy_from_slice(&22_u32.to_be_bytes());
        sample[26..30].copy_from_slice(&flags.to_be_bytes());
        if hp {
            sample[33] = 0x0c;
        }
        peer.write_all(&sample).unwrap();
    }

    fn prompt(peer: &mut UnixStream, flags: u32) {
        let mut b = [0_u8; 13];
        b[1] = 11;
        b[4..8].copy_from_slice(&flags.to_be_bytes());
        peer.write_all(&b).unwrap();
    }

    fn decision(peer: &mut UnixStream, value: u8) {
        let mut approval = [0_u8; 82];
        approval[1] = 80;
        approval[4] = value;
        peer.write_all(&approval).unwrap();
    }

    fn closed(mut peer: UnixStream) {
        let mut bytes = Vec::new();
        assert_eq!(
            peer.read_to_end(&mut bytes).map_err(|e| e.kind()),
            Ok::<_, io::ErrorKind>(0)
        );
    }

    #[test]
    fn choice_is_restricted_and_successful_system_decision_precedes_grant() {
        let (auth, peer) = pair(|mut p| {
            init(&mut p, FLAG_SESSION_CHOICE, true);
            prompt(&mut p, 4);
            assert_eq!(read::<2>(&mut p).unwrap(), [0, 200]);
            let mut reply = read::<200>(&mut p).unwrap();
            assert_eq!(reply[6], 2);
            assert_eq!(&reply[8..11], b"Pad");
            let aes = Aes128::new((&[7; 16]).into());
            for block in reply[72..].chunks_exact_mut(16) {
                aes.decrypt_block(Block::<Aes128>::from_mut_slice(block));
            }
            assert_eq!(&reply[72..79], b"fixture");
            assert_eq!(&reply[136..154], b"fictional password");
            decision(&mut p, 0);
            closed(p);
        });
        let accepted = auth
            .initialize_control(
                "Pad",
                |offered| {
                    assert!(!offered.shared_console && offered.own_session);
                    Some(SessionChoice::OwnSession)
                },
                || false,
            )
            .unwrap();
        assert_eq!(accepted.initial_size(), (1280, 720));
        accepted.abort();
        peer.join().unwrap();
    }

    #[test]
    fn refusal_cannot_open_control() {
        let (auth, peer) = pair(|mut p| {
            init(&mut p, FLAG_SESSION_CHOICE, true);
            prompt(&mut p, 1);
            assert_eq!(read::<2>(&mut p).unwrap(), [0, 72]);
            let reply = read::<72>(&mut p).unwrap();
            assert_eq!(reply[6], 0);
            decision(&mut p, 1);
            closed(p);
        });
        assert!(matches!(
            auth.initialize_control("Pad", |_| Some(SessionChoice::SharedConsole), || false),
            Err(Error::NoControlPermission)
        ));
        peer.join().unwrap();
    }

    #[test]
    fn cancel_or_invalid_choice_never_sends_selection() {
        for cancel in [false, true] {
            let (auth, peer) = pair(|mut p| {
                init(&mut p, FLAG_SESSION_CHOICE, true);
                prompt(&mut p, 1);
                closed(p);
            });
            let abort = Cell::new(false);
            let result = auth.initialize_control(
                "Pad",
                |_| {
                    abort.set(cancel);
                    Some(SessionChoice::OwnSession)
                },
                || abort.get(),
            );
            let expected = if cancel {
                Error::Cancelled
            } else {
                Error::InvalidSessionSelection
            };
            assert_eq!(result.err(), Some(expected));
            peer.join().unwrap();
        }
    }

    #[test]
    fn capture_denial_and_absent_hp_capability_do_not_use_a_fallback() {
        for (flags, hp, expected) in [
            (FLAG_CONTROL, false, Error::MissingHighPerformance),
            (FLAG_OBSERVE_ONLY, true, Error::NoControlPermission),
            (FLAG_CAPTURE_DENIED, true, Error::NoControlPermission),
            (0, true, Error::NoControlPermission),
        ] {
            let (auth, peer) = pair(move |mut p| {
                init(&mut p, flags, hp);
                closed(p);
            });
            let got =
                auth.initialize_control("Pad", |_| panic!("must not offer a session"), || false);
            assert_eq!(got.err(), Some(expected));
            peer.join().unwrap();
        }
    }
}

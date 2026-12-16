// SPDX-License-Identifier: GPL-3.0-or-later
// Native-HP-only start order adapted from pinned nekohasekai/open-screen-sharing:
// internal/rfb/client.go, encoding.go, messages.go and mediastream.go.

use crate::{
    admission::{read, Error},
    control::{discard, ControlGranted},
    records::{RecordKeys, RecordReader, RecordWriter},
};
use std::{
    collections::VecDeque,
    io::{self, Read, Write},
};

const SET_ENCRYPTION_1: [u8; 12] = [0x12, 0, 0, 1, 0, 1, 0, 1, 0, 0, 0, 1];
const SET_ENCRYPTION_2: [u8; 8] = [0x12, 0, 0, 2, 0, 1, 0, 0];
const MEDIA_RECT: i32 = 1010;
const REKEY_RECT: i32 = 1103;
const MAX_RECTS: u16 = 256;
const MAX_EARLY_MEDIA: usize = 4;
const MAX_EARLY_BYTES: usize = 96 * 1024;
const MAX_START_MESSAGES: usize = 64;
const MINIMAL_REQUEST: [u8; 10] = [3, 0, 0, 0, 0, 0, 0, 1, 0, 1];

/// A verified and authorized control channel after the Apple record switch.
/// No ordinary display or input API is exposed by this intermediate stage.
pub struct ProtectedControl<T> {
    io: Option<T>,
    reader: RecordReader,
    writer: RecordWriter,
    initial_key_generation: u32,
    early: VecDeque<Box<[u8]>>,
    progress: Rectangles,
    terminal: bool,
}

impl<T: Read + Write> ControlGranted<T> {
    /// Establish a first, single virtual display at 1280×720, 30 Hz, SDR.
    /// The worker must use the bounded owned transport shown in transport.rs.
    pub fn protect_initial_control(self) -> Result<ProtectedControl<T>, Error> {
        let ControlGranted {
            mut io,
            wrap_key,
            auto_probe,
            ..
        } = self;
        io.write_all(&start_messages(auto_probe))?;
        io.flush()?;

        let mut early = VecDeque::new();
        let mut total = 0;
        let mut progress = Rectangles::default();
        for _ in 0..MAX_START_MESSAGES {
            match next_event(&mut io, &mut progress)? {
                Event::Metadata => (),
                Event::Media(body) => {
                    // Only the ports announcement may precede the first offer.
                    // No UDP is opened from this unauthenticated control metadata.
                    if body.get(2..4) != Some(&[0, 1]) {
                        return Err(Error::UnexpectedControl);
                    }
                    total += body.len();
                    if early.len() >= MAX_EARLY_MEDIA || total > MAX_EARLY_BYTES {
                        return Err(Error::UnexpectedControl);
                    }
                    early.push_back(body);
                }
                Event::Rekey(body) => {
                    let (initial_key_generation, keys) = RecordKeys::unwrap(&wrap_key, &body);
                    io.write_all(&SET_ENCRYPTION_2)?;
                    io.flush()?;
                    return Ok(ProtectedControl {
                        io: Some(io),
                        reader: keys.reader(),
                        writer: keys.writer(),
                        initial_key_generation,
                        early,
                        progress,
                        terminal: false,
                    });
                }
            }
        }
        Err(Error::UnexpectedControl)
    }
}

impl<T: Read + Write> ProtectedControl<T> {
    /// Read one Apple HP media control rectangle, not media datagrams.
    /// Before returning any early rectangles the record transition has completed.
    /// Any unsupported message/rekey or withdrawn permission is terminal.
    pub fn next_media_control(&mut self) -> Result<Box<[u8]>, Error> {
        self.next_media_event().map(|(body, _)| body)
    }

    pub(crate) fn next_media_event(&mut self) -> Result<(Box<[u8]>, bool), Error> {
        if self.terminal {
            return Err(Error::UnexpectedControl);
        }
        if let Some(early) = self.early.pop_front() {
            return Ok((early, false));
        }
        let result = self.receive();
        if result.is_err() {
            self.terminal = true;
            let _ = self.io.take();
            self.early.clear();
        }
        result.map(|body| (body, true))
    }

    fn receive(&mut self) -> Result<Box<[u8]>, Error> {
        let mut stream = RecordStream {
            socket: self.io.as_mut().ok_or(Error::UnexpectedControl)?,
            records: &mut self.reader,
        };
        for _ in 0..MAX_START_MESSAGES {
            match next_event(&mut stream, &mut self.progress)? {
                Event::Media(body) => return Ok(body),
                Event::Metadata => (),
                Event::Rekey(_) => return Err(Error::InvalidRecord),
            }
        }
        Err(Error::UnexpectedControl)
    }

    pub(crate) fn send_media_offer(&mut self, offer: &[u8]) -> Result<(), Error> {
        if offer.first() != Some(&0x1c) || self.terminal {
            return Err(Error::UnexpectedControl);
        }
        let io = self.io.as_mut().ok_or(Error::UnexpectedControl)?;
        let result = self.writer.write_records(io, offer);
        if result.is_err() {
            self.terminal = true;
            let _ = self.io.take();
            self.early.clear();
        }
        result
    }

    pub fn initial_key_generation(&self) -> u32 {
        self.initial_key_generation
    }

    pub fn abort(self) {
        drop(self.io);
        drop(self.writer);
    }
}

impl ProtectedControl<crate::transport::OwnedTcp> {
    pub(crate) fn authorized_socket(&self) -> Result<&crate::transport::OwnedTcp, Error> {
        self.io.as_ref().ok_or(Error::UnexpectedControl)
    }

    pub(crate) fn watch_control(mut self) -> Result<(), Error> {
        let stop = self.authorized_socket()?.stop_handle();
        while !stop.cancelled() {
            let io = self.io.as_mut().ok_or(Error::UnexpectedControl)?;
            // Idle runtime control stays cancellable. If a peer starts a
            // message, the transport budgets its completion from its first byte.
            io.start_next_control_message(
                self.reader.has_buffered_plain()
                    || self.progress.left != 0
                    || self.progress.until_end,
            )?;
            let mut stream = RecordStream {
                socket: io,
                records: &mut self.reader,
            };
            match next_event(&mut stream, &mut self.progress)? {
                Event::Metadata => (),
                // Re-negotiation is not implemented for the initial single
                // running generation. Never continue using retired metadata.
                Event::Media(_) | Event::Rekey(_) => return Err(Error::UnexpectedControl),
            };
        }
        Err(Error::Cancelled)
    }
}

struct RecordStream<'a, T> {
    socket: &'a mut T,
    records: &'a mut RecordReader,
}

impl<T: Read> Read for RecordStream<'_, T> {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        self.records
            .read_plain(self.socket, data)
            .map_err(|err| match err {
                Error::Transport(kind) => kind.into(),
                _ => io::ErrorKind::InvalidData.into(),
            })
    }
}

#[derive(Default)]
struct Rectangles {
    left: u16,
    until_end: bool,
}

enum Event {
    Metadata,
    Media(Box<[u8]>),
    Rekey([u8; 36]),
}

fn next_event(io: &mut impl Read, frame: &mut Rectangles) -> Result<Event, Error> {
    if frame.left == 0 {
        if frame.until_end {
            return Err(Error::UnexpectedControl);
        }
        match read::<1>(io)?[0] {
            0 => {
                let [_, hi, lo] = read::<3>(io)?;
                let count = u16::from_be_bytes([hi, lo]);
                frame.until_end = count == u16::MAX;
                if count == 0 {
                    return Ok(Event::Metadata);
                }
                if !frame.until_end && count > MAX_RECTS {
                    return Err(Error::UnexpectedControl);
                }
                frame.left = count.min(MAX_RECTS);
            }
            2 => return Ok(Event::Metadata),
            0x14 => {
                let _ = read::<1>(io)?;
                let len = usize::from(u16::from_be_bytes(read::<2>(io)?));
                if len < 4 {
                    return Err(Error::UnexpectedControl);
                }
                let status = read::<4>(io)?;
                match u16::from_be_bytes([status[2], status[3]]) {
                    1 | 7 | 10 | 17 => return Err(Error::NoControlPermission),
                    2 | 3 => return Err(Error::UnexpectedControl), // clipboard not negotiated
                    _ => discard(io, len - status.len())?,
                }
                return Ok(Event::Metadata);
            }
            _ => return Err(Error::UnexpectedControl),
        }
    }
    frame.left -= 1;
    let head = read::<12>(io)?;
    match i32::from_be_bytes([head[8], head[9], head[10], head[11]]) {
        MEDIA_RECT => {
            let len = u16::from_be_bytes(read::<2>(io)?);
            if len < 8 {
                return Err(Error::UnexpectedControl);
            }
            let mut media = vec![0; 2 + usize::from(len)];
            media[..2].copy_from_slice(&len.to_be_bytes());
            io.read_exact(&mut media[2..])?;
            if media[2..4] == [0, 3] {
                return Err(Error::MediaRejected);
            }
            Ok(Event::Media(media.into_boxed_slice()))
        }
        REKEY_RECT => Ok(Event::Rekey(read::<36>(io)?)),
        -224 => {
            frame.left = 0;
            frame.until_end = false;
            Ok(Event::Metadata)
        }
        // 1×1 control priming is never a drawable framebuffer.
        0 if head[..8] == [0, 0, 0, 0, 0, 1, 0, 1] => {
            discard(io, 4)?;
            Ok(Event::Metadata)
        }
        -223 | 1100 => Ok(Event::Metadata),
        1101 => {
            let info = read::<10>(io)?;
            let displays = u16::from_be_bytes([info[8], info[9]]);
            if displays > 25 {
                return Err(Error::UnexpectedControl);
            }
            discard(io, usize::from(displays) * 0x1c)?;
            Ok(Event::Metadata)
        }
        1102 | 1105 | 1110 => {
            let len = u16::from_be_bytes(read::<2>(io)?);
            discard(io, usize::from(len))?;
            Ok(Event::Metadata)
        }
        _ => Err(Error::UnexpectedControl),
    }
}

pub(crate) fn start_messages(auto_probe: bool) -> Vec<u8> {
    let mut prelude = [0_u8; 66];
    prelude[0] = 0x21;
    prelude[3] = 62;
    prelude[5] = 1;
    for (chunk, word) in prelude[6..34]
        .chunks_exact_mut(4)
        .zip([2_u32, 6, 1, 0, 26, 6, 2])
    {
        chunk.copy_from_slice(&word.to_be_bytes());
    }
    for (offset, value) in [(34, 0xb0), (36, 0x0c), (37, 0x03), (38, 0x90), (44, 0x40)] {
        prelude[offset] = value;
    }
    let mut wire = Vec::with_capacity(384);
    wire.extend_from_slice(&prelude);
    // Choose control, never exclusive takeover.
    wire.extend_from_slice(&[0x0a, 0, 0, 1]);
    wire.extend_from_slice(&SET_ENCRYPTION_1);
    wire.extend_from_slice(&[
        0, 0, 0, 0, 32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 16, 8, 0, 0, 0, 0,
    ]);
    wire.extend_from_slice(&virtual_display());
    let encodings = [MEDIA_RECT, 1100, -223, 1101, 1105, 1110, -224];
    wire.extend_from_slice(&[2, 0, 0, encodings.len() as u8]);
    for encoding in encodings {
        wire.extend_from_slice(&encoding.to_be_bytes());
    }
    wire.extend_from_slice(&MINIMAL_REQUEST);
    if auto_probe {
        const INTERVAL_US: u32 = 1_000_000;
        wire.extend_from_slice(&[0x09, 0, 0, 1]);
        wire.extend_from_slice(&INTERVAL_US.to_be_bytes());
        wire.extend_from_slice(&[0, 0, 0, 0, 0, 1, 0, 1]);
    }
    wire
}

fn virtual_display() -> [u8; 196] {
    const W: u32 = 1280;
    const H: u32 = 720;
    let mut m = [0; 196];
    m[..12].copy_from_slice(&[0x1d, 0, 0, 192, 0, 1, 0, 1, 0, 0, 0, 0]);
    let d = &mut m[12..];
    d[..2].copy_from_slice(&184_u16.to_be_bytes());
    for (offset, value) in [
        (122, 1),
        (126, 4),
        (130, (W as f32 / 132.0 * 25.4).to_bits()),
        (134, (H as f32 / 132.0 * 25.4).to_bits()),
        (138, W),
        (142, H),
        (150, 7),
        (156, W),
        (160, H),
        (164, W),
        (168, H),
    ] {
        d[offset..offset + 4].copy_from_slice(&value.to_be_bytes());
    }
    d[154..156].copy_from_slice(&1_u16.to_be_bytes());
    d[172..180].copy_from_slice(&30.0_f64.to_be_bytes());
    m
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{cell::RefCell, io::Cursor, rc::Rc};
    use zeroize::Zeroizing;

    type SocketLog = Rc<RefCell<Vec<u8>>>;

    struct Script {
        contents: Cursor<Vec<u8>>,
        log: SocketLog,
    }

    impl Read for Script {
        fn read(&mut self, dst: &mut [u8]) -> io::Result<usize> {
            self.contents.read(dst)
        }
    }

    impl Write for Script {
        fn write(&mut self, src: &[u8]) -> io::Result<usize> {
            self.log.borrow_mut().extend_from_slice(src);
            Ok(src.len())
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    // Synthetic prelude with a fixture rekey blob. This is not
    // channel traffic from a Mac; record tests separately check CBC against
    // independently generated bytes.
    const REKEY: [u8; 36] = [
        0, 0, 0, 3, 0x3d, 0x4e, 0xa1, 0xf2, 0x18, 0xbf, 0xa8, 0x10, 0x2a, 0x6b, 0x32, 0xf4, 0x54,
        0xc7, 0x09, 0x12, 0xf9, 0x0e, 0xfb, 0x54, 0xc0, 0x9b, 0x65, 0x8b, 0x9f, 0xb1, 0xa2, 0x22,
        0x5a, 0x05, 0x8a, 0xab,
    ];

    fn preauthorised(contents: Vec<u8>, auto_probe: bool) -> (ControlGranted<Script>, SocketLog) {
        let log = SocketLog::default();
        let io = Script {
            contents: Cursor::new(contents),
            log: log.clone(),
        };
        let control = ControlGranted {
            io,
            wrap_key: Zeroizing::new([0; 16]),
            initial_size: (1280, 720),
            auto_probe,
        };
        (control, log)
    }

    fn rectangle(dst: &mut Vec<u8>, encoding: i32, payload: &[u8]) {
        dst.extend_from_slice(&[0; 8]);
        dst.extend_from_slice(&encoding.to_be_bytes());
        dst.extend_from_slice(payload);
    }

    #[test]
    fn early_media_stays_buffered_until_native_record_ack() {
        let mut wire = vec![0, 0, 0, 3]; // three rectangles in one framebuffer container
        let early = [0, 8, 0, 1, 0, 0, 0, 0, 0, 0];
        let next = [0, 8, 0, 2, 0, 0, 0, 0, 0, 8];
        rectangle(&mut wire, MEDIA_RECT, &early);
        rectangle(&mut wire, REKEY_RECT, &REKEY);
        let (_, crypto) = RecordKeys::unwrap(&[0; 16], &REKEY);
        let mut remaining = Vec::new();
        rectangle(&mut remaining, MEDIA_RECT, &next);
        crypto
            .writer()
            .write_records(&mut wire, &remaining)
            .unwrap();

        let (control, output) = preauthorised(wire, true);
        let mut protected = control.protect_initial_control().unwrap();
        assert_eq!(protected.initial_key_generation(), 3);
        {
            let output = output.borrow();
            assert_eq!(&output[0..4], &[0x21, 0, 0, 62]);
            assert_eq!(&output[66..70], &[0x0a, 0, 0, 1]);
            assert_eq!(&output[70..82], &SET_ENCRYPTION_1);
            assert_eq!(&output[output.len() - 8..], &SET_ENCRYPTION_2);
            assert_eq!(
                &output[output.len() - 24..output.len() - 8],
                &[0x09, 0, 0, 1, 0, 15, 66, 64, 0, 0, 0, 0, 0, 1, 0, 1]
            );
            let enc = 102 + 196;
            let count = usize::from(output[enc + 3]);
            let listed: Vec<_> = output[enc + 4..enc + 4 + 4 * count]
                .chunks_exact(4)
                .map(|b| i32::from_be_bytes(b.try_into().unwrap()))
                .collect();
            assert_eq!(listed, [MEDIA_RECT, 1100, -223, 1101, 1105, 1110, -224]);
        }
        assert_eq!(&*protected.next_media_control().unwrap(), early);
        assert_eq!(&*protected.next_media_control().unwrap(), next);
        protected.abort();
    }

    #[test]
    fn complete_media_offer_stays_inside_protected_records() {
        use crate::negotiation::{
            tests::{fixture_answer, ports},
            SupportedVideo,
        };
        let mut peer = vec![0, 0, 0, 4];
        rectangle(&mut peer, MEDIA_RECT, &ports());
        rectangle(&mut peer, REKEY_RECT, &REKEY);
        let (_, crypto) = RecordKeys::unwrap(&[0; 16], &REKEY);
        let mut protected = Vec::new();
        rectangle(&mut protected, MEDIA_RECT, &fixture_answer(1, true));
        rectangle(&mut protected, MEDIA_RECT, &ports());
        crypto
            .writer()
            .write_records(&mut peer, &protected)
            .unwrap();

        let (control, output) = preauthorised(peer, false);
        let negotiated = control
            .protect_initial_control()
            .unwrap()
            .negotiate_video(SupportedVideo {
                avc: true,
                hevc: true,
            })
            .unwrap();
        assert_eq!(negotiated.proposed_video_port(), 6000);
        assert_eq!(negotiated.answer().declared_size, Some((1280, 720)));
        let output = output.borrow();
        let start = start_messages(false).len() + SET_ENCRYPTION_2.len();
        let mut encrypted = &output[start..];
        let mut decrypt = crypto.reader();
        let sent = decrypt.read_record(&mut encrypted).unwrap();
        assert_eq!(sent[0], 0x1c);
        assert_eq!(
            sent.len() - 4,
            usize::from(u16::from_be_bytes([sent[2], sent[3]]))
        );
        assert!(encrypted.is_empty());
        let (control, port, packet_plane) = negotiated.into_packet_plane().unwrap();
        assert_eq!(port.port(), 6000);
        assert_ne!(packet_plane.local_source(), 0);
        control.abort();
    }

    #[test]
    fn plaintext_port_is_only_a_hint_and_cannot_activate_packet_plane() {
        use crate::negotiation::{
            tests::{fixture_answer, ports},
            SupportedVideo,
        };
        let mut peer = vec![0, 0, 0, 3];
        rectangle(&mut peer, MEDIA_RECT, &ports());
        rectangle(&mut peer, REKEY_RECT, &REKEY);
        let (_, crypto) = RecordKeys::unwrap(&[0; 16], &REKEY);
        let mut protected = Vec::new();
        rectangle(&mut protected, MEDIA_RECT, &fixture_answer(1, true));
        crypto
            .writer()
            .write_records(&mut peer, &protected)
            .unwrap();
        let (control, _) = preauthorised(peer, false);
        let negotiated =
            control
                .protect_initial_control()
                .unwrap()
                .negotiate_video(SupportedVideo {
                    avc: true,
                    hevc: false,
                });
        assert!(matches!(negotiated, Err(Error::MediaPortUnconfirmed)));
    }

    #[test]
    fn wrong_record_before_or_after_switch_is_terminal_and_no_late_write() {
        let mut ordinary = vec![0, 0, 0, 1];
        ordinary.extend_from_slice(&[0, 0, 0, 0, 0, 2, 0, 2, 0, 0, 0, 0]);
        let (control, output) = preauthorised(ordinary, false);
        assert_eq!(
            control.protect_initial_control().err(),
            Some(Error::UnexpectedControl)
        );
        assert!(!output.borrow().ends_with(&SET_ENCRYPTION_2));

        let mut peer = vec![0, 0, 0, 2];
        rectangle(&mut peer, REKEY_RECT, &REKEY);
        let (_, crypto) = RecordKeys::unwrap(&[0; 16], &REKEY);
        let mut remaining = Vec::new();
        rectangle(&mut remaining, REKEY_RECT, &REKEY);
        crypto
            .writer()
            .write_records(&mut peer, &remaining)
            .unwrap();

        let (control, _) = preauthorised(peer, true);
        let mut protected = control.protect_initial_control().unwrap();
        assert_eq!(
            protected.next_media_control().err(),
            Some(Error::InvalidRecord)
        );
        assert!(protected.io.is_none());
        assert_eq!(
            protected.next_media_control().err(),
            Some(Error::UnexpectedControl)
        );
    }
}

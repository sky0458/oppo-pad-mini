// SPDX-License-Identifier: GPL-3.0-or-later
// Owner of the authorized live control/UDP pair. This does not expose any
// input API, start Android rendering, or claim that pictures are visible.

use crate::{
    access_units::{AccessUnit, Assembled, Assembler, DropReason},
    admission::Error,
    control_records::ProtectedControl,
    negotiation::{ConfirmedVideoPort, NegotiatedVideo},
    secure_video::{Codec, PacketPlane, Received},
    transport::{CancelHandle, OwnedTcp},
};
use std::{
    io,
    net::{SocketAddr, UdpSocket},
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const RECEIVE_POLL: Duration = Duration::from_millis(25);
const FEEDBACK_EVERY: Duration = Duration::from_secs(1);
const NO_AUTHENTICATED_MEDIA: Duration = Duration::from_secs(30);
const MAX_RECOVERY: Duration = Duration::from_secs(4);
const KEYFRAME_INTERVAL: Duration = Duration::from_millis(250);
const MAX_UDP_BUFFER: usize = 65_508;

pub enum VideoEvent<'a> {
    AccessUnit(AccessUnit<'a>),
    Discontinuity(DropReason),
    FormatPending(u64),
}

/// The network worker that owns the current media generation, for use on a
/// dedicated Rust thread. Decoder delivery must be nonblocking; the callback's
/// borrowed bytes may not outlive the callback.
pub struct LiveVideo {
    udp: UdpSocket,
    packets: PacketPlane,
    control: ControlGuard,
    setup_deadline: Instant,
    announced_source: Option<u32>,
}

struct ControlGuard {
    stop: CancelHandle,
    worker: Option<JoinHandle<Result<(), Error>>>,
}

impl ControlGuard {
    fn spawn(control: ProtectedControl<OwnedTcp>, stop: CancelHandle) -> Result<Self, Error> {
        let worker_stop = stop.clone();
        let worker = thread::Builder::new()
            .name("apple-hp-control".into())
            .spawn(move || {
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    control.watch_control()
                }))
                .unwrap_or(Err(Error::UnexpectedControl));
                // Includes system revocation, errors, and cancellation.
                let result = if worker_stop.cancelled() {
                    Err(Error::Cancelled)
                } else {
                    result
                };
                worker_stop.cancel();
                result
            })?;
        Ok(Self {
            stop,
            worker: Some(worker),
        })
    }

    fn retire(&mut self) -> Result<(), Error> {
        self.stop.cancel();
        if let Some(worker) = self.worker.take() {
            return worker.join().unwrap_or(Err(Error::UnexpectedControl));
        }
        Ok(())
    }
}

impl Drop for ControlGuard {
    fn drop(&mut self) {
        let _ = self.retire();
    }
}

impl NegotiatedVideo<OwnedTcp> {
    /// Connects one video leg to the same authenticated host, using only the
    /// protected-confirmed port. No address discovery, alternate endpoint, or
    /// audio leg. Do not call before the user's verified pin and normal system
    /// permission have admitted this connection.
    pub fn open_live_video(self) -> Result<LiveVideo, Error> {
        let announced_source = self.answer().expected_ssrc;
        let (control, port, packets) = self.into_packet_plane()?;
        let owner = control.authorized_socket()?;
        let (local, peer) = owner.addresses()?;
        let stop = owner.stop_handle();
        let setup_deadline = owner.original_deadline();
        if stop.cancelled() || Instant::now() >= setup_deadline {
            return Err(Error::Cancelled);
        }
        let udp = video_socket(local, peer, &port)?;
        let control = ControlGuard::spawn(control, stop)?;
        Ok(LiveVideo {
            udp,
            packets,
            control,
            setup_deadline,
            announced_source,
        })
    }
}

fn video_socket(
    local: SocketAddr,
    peer: SocketAddr,
    port: &ConfirmedVideoPort,
) -> Result<UdpSocket, Error> {
    let mut target = peer;
    target.set_port(port.port());
    let mut bind = local;
    bind.set_port(0);
    let udp = UdpSocket::bind(bind)?;
    udp.connect(target)?;
    udp.set_read_timeout(Some(RECEIVE_POLL))?;
    udp.set_write_timeout(Some(RECEIVE_POLL))?;
    Ok(udp)
}

impl LiveVideo {
    pub fn run(self, mut sink: impl FnMut(VideoEvent<'_>)) -> Result<(), Error> {
        let Self {
            udp,
            mut packets,
            mut control,
            setup_deadline,
            announced_source,
        } = self;
        let result = receive_loop(
            &udp,
            &mut packets,
            &control.stop,
            setup_deadline,
            announced_source,
            &mut sink,
        );
        // The socket is retired and the control worker has actually stopped
        // before the caller receives any terminal/retired signal.
        drop(udp);
        let control_result = control.retire();
        match (result, control_result) {
            (Err(Error::Cancelled), Err(e)) if e != Error::Cancelled => Err(e),
            (result, _) => result,
        }
    }
}

fn receive_loop(
    socket: &UdpSocket,
    packets: &mut PacketPlane,
    stop: &CancelHandle,
    deadline: Instant,
    announced_source: Option<u32>,
    sink: &mut impl FnMut(VideoEvent<'_>),
) -> Result<(), Error> {
    let mut buffer = vec![0_u8; MAX_UDP_BUFFER];
    let mut outgoing = Vec::with_capacity(32);
    let mut assembler = None;
    let mut progress = VideoProgress::default();
    let mut accepted_source = announced_source;
    let mut tentative: Option<(u32, Codec, Instant)> = None;
    let mut last_media = Instant::now();
    let mut next_report = last_media;
    let mut next_keyframe = last_media;
    loop {
        if stop.cancelled() {
            return Err(Error::Cancelled);
        }
        let now = Instant::now();
        if progress.expired(now, deadline, last_media, MAX_RECOVERY) {
            return Err(Error::Deadline);
        }
        if now >= next_report {
            let report = receiver_report(packets.local_source());
            feedback(socket, packets, &report, &mut outgoing)?;
            next_report = now + FEEDBACK_EVERY;
        }
        if progress.waiting_for_anchor() && now >= next_keyframe {
            // Apple reduced-size RTCP is not negotiated. Send the entire
            // RR + legacy FIR compound under one SRTCP index, never bare PLI.
            let picture = keyframe_request(packets.local_source());
            feedback(socket, packets, &picture, &mut outgoing)?;
            next_keyframe = now + KEYFRAME_INTERVAL;
        }
        let incoming = socket.recv(&mut buffer);
        let now = Instant::now();
        if progress.expired(now, deadline, last_media, MAX_RECOVERY) {
            return Err(Error::Deadline);
        }
        match incoming {
            Ok(n) if n < MAX_UDP_BUFFER => {
                let current = Instant::now();
                match packets.receive(&mut buffer[..n]) {
                    Ok(Received::Video(packet))
                        if accepted_source.is_none_or(|id| id == packet.source) =>
                    {
                        let source = packet.source;
                        let codec = packet.codec;
                        if stream_codec_changed(
                            progress.started,
                            tentative.map(|(_, c, _)| c),
                            codec,
                        ) {
                            return Err(Error::MediaRejected);
                        }
                        if tentative.is_some_and(|(prior, prior_codec, started)| {
                            (prior != source || prior_codec != codec)
                                && current.saturating_duration_since(started)
                                    >= Duration::from_millis(120)
                        }) && !progress.started
                        {
                            assembler = None;
                            tentative = None;
                        }
                        if tentative.is_none() {
                            tentative = Some((source, codec, current));
                        }
                        if tentative.is_some_and(|(prior, prior_codec, _)| {
                            prior == source && prior_codec == codec
                        }) {
                            let a = assembler.get_or_insert_with(|| Assembler::new(codec, source));
                            let prior_media = last_media;
                            let mut delivered = false;
                            let mut expired = false;
                            a.push(packet, current, |event| {
                                let at = Instant::now();
                                if progress.expired(at, deadline, prior_media, MAX_RECOVERY) {
                                    expired = true;
                                } else {
                                    delivered |= deliver(event, at, stop, sink, &mut progress);
                                }
                            });
                            if expired {
                                return Err(Error::Deadline);
                            }
                            if delivered {
                                accepted_source = Some(source);
                            }
                            last_media = current;
                        }
                    }
                    Ok(Received::Feedback(packet)) if valid_rtcp(packet) => {
                        // A checked, authenticated compound can maintain
                        // transport liveness, never enable input or rendering.
                        last_media = current;
                    }
                    Ok(_) => (),
                    // Untrusted datagram failures do not end an authenticated
                    // connection or advance its timers.
                    Err(_) => (),
                }
            }
            Ok(_) => (),
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::TimedOut
                        | io::ErrorKind::WouldBlock
                        | io::ErrorKind::Interrupted
                ) => {}
            Err(e) => return Err(e.into()),
        }
        if let Some(a) = &mut assembler {
            let now = Instant::now();
            if progress.expired(now, deadline, last_media, MAX_RECOVERY) {
                return Err(Error::Deadline);
            }
            let mut expired = false;
            a.tick(now, |event| {
                let at = Instant::now();
                if progress.expired(at, deadline, last_media, MAX_RECOVERY) {
                    expired = true;
                } else {
                    let _ = deliver(event, at, stop, sink, &mut progress);
                }
            });
            if expired {
                return Err(Error::Deadline);
            }
        }
    }
}

fn stream_codec_changed(started: bool, current: Option<Codec>, incoming: Codec) -> bool {
    started && current.is_some_and(|current| current != incoming)
}

#[derive(Default)]
struct VideoProgress {
    started: bool,
    recovery_since: Option<Instant>,
}

impl VideoProgress {
    fn waiting_for_anchor(&self) -> bool {
        !self.started || self.recovery_since.is_some()
    }

    fn invalidate(&mut self, now: Instant) {
        if self.started {
            // Later reset or traffic may not move this absolute recovery bound.
            self.recovery_since.get_or_insert(now);
        }
    }

    fn observe_access_unit(&mut self, sync_candidate: bool) -> bool {
        if self.waiting_for_anchor() && !sync_candidate {
            return false;
        }
        self.started = true;
        self.recovery_since = None;
        true
    }

    fn expired(
        &self,
        now: Instant,
        setup: Instant,
        last_media: Instant,
        recovery: Duration,
    ) -> bool {
        if !self.started {
            return now >= setup;
        }
        now.saturating_duration_since(last_media) >= NO_AUTHENTICATED_MEDIA
            || self
                .recovery_since
                .is_some_and(|lost| now.saturating_duration_since(lost) >= recovery)
    }
}

fn deliver(
    event: Assembled<'_>,
    at: Instant,
    stop: &CancelHandle,
    sink: &mut impl FnMut(VideoEvent<'_>),
    progress: &mut VideoProgress,
) -> bool {
    if stop.cancelled() {
        return false;
    }
    match event {
        Assembled::FormatPending(epoch) => {
            progress.invalidate(at);
            sink(VideoEvent::FormatPending(epoch));
        }
        Assembled::Lost(reason) => {
            progress.invalidate(at);
            sink(VideoEvent::Discontinuity(reason));
        }
        Assembled::Unit(unit) if progress.observe_access_unit(unit.sync_candidate) => {
            sink(VideoEvent::AccessUnit(unit));
            return true;
        }
        Assembled::Unit(_) => (),
    }
    false
}

fn feedback(
    socket: &UdpSocket,
    packets: &mut PacketPlane,
    report: &[u8],
    buffer: &mut Vec<u8>,
) -> Result<(), Error> {
    packets
        .protect_feedback(report, buffer)
        .map_err(|_| Error::MediaRejected)?;
    if socket.send(buffer)? != buffer.len() {
        return Err(Error::MediaRejected);
    }
    Ok(())
}

fn receiver_report(source: u32) -> [u8; 8] {
    let mut bytes = [0x80, 201, 0, 1, 0, 0, 0, 0];
    bytes[4..8].copy_from_slice(&source.to_be_bytes());
    bytes
}

fn keyframe_request(source: u32) -> [u8; 16] {
    let mut bytes = [0_u8; 16];
    bytes[..8].copy_from_slice(&receiver_report(source));
    bytes[8..12].copy_from_slice(&[0x80, 192, 0, 1]);
    bytes[12..].copy_from_slice(&source.to_be_bytes());
    bytes
}

fn valid_rtcp(mut packet: &[u8]) -> bool {
    let mut parts = 0;
    while let Some(h) = packet.get(..4) {
        parts += 1;
        let n = 4 * (1 + usize::from(u16::from_be_bytes([h[2], h[3]])));
        if h[0] >> 6 != 2 || !(192..=223).contains(&h[1]) || n > packet.len() || parts > 16 {
            return false;
        }
        packet = &packet[n..];
    }
    packet.is_empty() && parts > 0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::negotiation::SupportedVideo;

    // OpenSSL AES-256-CTR and Python HMAC over a fictional RTP STAP-A:
    // SPS, PPS and a structurally marked IDR. It is not a decodable fixture.
    const ENCRYPTED_AU: [u8; 36] = [
        0x80, 0xfb, 0x0, 0xa, 0x0, 0x0, 0x3, 0xe8, 0x1, 0x2, 0x3, 0x4, 0xa6, 0x8, 0xcd, 0x3, 0x53,
        0xcd, 0x24, 0x90, 0xa3, 0x2c, 0x45, 0x3b, 0xcd, 0xf1, 0xf9, 0xef, 0xcd, 0x3c, 0xc8, 0x95,
        0xb1, 0x49, 0x67, 0xc4,
    ];

    #[test]
    fn actual_loopback_udp_owns_feedback_and_reports_only_authenticated_au() {
        let client = UdpSocket::bind("127.0.0.1:0").unwrap();
        let peer = UdpSocket::bind("127.0.0.1:0").unwrap();
        client.connect(peer.local_addr().unwrap()).unwrap();
        peer.connect(client.local_addr().unwrap()).unwrap();
        client.set_read_timeout(Some(RECEIVE_POLL)).unwrap();
        peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let key: [u8; 46] = std::array::from_fn(|i| i as u8);
        let codec = SupportedVideo {
            avc: true,
            hevc: false,
        };
        let mut packets = PacketPlane::new(&key, &key, codec, 11, Some(0x01020304));
        let service = thread::spawn(move || {
            let mut datagram = [0; 64];
            let n = peer.recv(&mut datagram).unwrap();
            let mut remote = PacketPlane::new(&key, &key, codec, 0x01020304, None);
            let Received::Feedback(decoded) = remote.receive(&mut datagram[..n]).unwrap() else {
                panic!("expected authenticated feedback");
            };
            assert_eq!(decoded, receiver_report(11));
            let mut corrupt = ENCRYPTED_AU;
            corrupt[19] ^= 0x40;
            peer.send(&corrupt).unwrap();
            peer.send(&ENCRYPTED_AU).unwrap();
        });
        let stop = CancelHandle::default();
        let mut consumed = 0;
        let result = receive_loop(
            &client,
            &mut packets,
            &stop,
            Instant::now() + Duration::from_secs(2),
            Some(0x01020304),
            &mut |event| {
                if let VideoEvent::AccessUnit(unit) = event {
                    consumed += 1;
                    assert_eq!(unit.annex_b, &[0, 0, 0, 1, 0x65, 0x80, 0xff]);
                    assert!(unit.sync_candidate);
                    stop.cancel();
                }
            },
        );
        assert_eq!(result, Err(Error::Cancelled));
        assert_eq!(consumed, 1);
        service.join().unwrap();
    }

    #[test]
    fn rtcp_parser_rejects_bad_compound_and_trailing_bytes() {
        let report = receiver_report(7);
        let mut compound = keyframe_request(7).to_vec();
        assert_eq!(&compound[..8], &report);
        assert_eq!(&compound[8..], &[0x80, 192, 0, 1, 0, 0, 0, 7]);
        assert!(valid_rtcp(&compound));
        assert!(!valid_rtcp(&compound[8..15]));
        compound.push(0);
        assert!(!valid_rtcp(&compound));
        assert!(!valid_rtcp(&[]));
    }
    #[test]
    fn protected_control_revocation_cancels_and_retires_same_owned_session() {
        use crate::{control::ControlGranted, records::RecordKeys};
        use std::{
            io::{Read, Write},
            net::{TcpListener, TcpStream},
        };
        use zeroize::Zeroizing;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let caller = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (mut peer, _) = listener.accept().unwrap();
        peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let stop = CancelHandle::default();
        let io = OwnedTcp::install(
            caller,
            stop.clone(),
            Instant::now() + Duration::from_secs(2),
        )
        .unwrap();
        let grant = ControlGranted {
            io,
            wrap_key: Zeroizing::new([0; 16]),
            initial_size: (1280, 720),
            auto_probe: false,
        };
        let wrap = [0_u8; 36];
        let peer_worker = thread::spawn(move || {
            // Deliver a single rekey then a protected System Observe-Only
            // event for this local approved control generation.
            peer.write_all(&[0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 79])
                .unwrap();
            peer.write_all(&wrap).unwrap();
            let (_, keys) = RecordKeys::unwrap(&[0; 16], &wrap);
            keys.writer()
                .write_records(&mut peer, &[0x14, 0, 0, 4, 0, 0, 0, 10])
                .unwrap();
            let mut closed = Vec::new();
            peer.read_to_end(&mut closed).unwrap();
            assert!(closed.ends_with(&[0x12, 0, 0, 2, 0, 1, 0, 0]));
        });

        let protected = grant.protect_initial_control().unwrap();
        let mut guard = ControlGuard::spawn(protected, stop.clone()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        while !stop.cancelled() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(1));
        }
        assert!(stop.cancelled());
        assert_eq!(guard.retire(), Err(Error::NoControlPermission));
        peer_worker.join().unwrap();
    }
    #[test]
    fn packet_liveness_cannot_extend_discontinuous_picture_recovery() {
        let t = Instant::now();
        let mut progress = VideoProgress::default();
        assert!(!progress.observe_access_unit(false));
        assert!(progress.observe_access_unit(true));
        let initial = t + Duration::from_millis(10);
        progress.invalidate(initial);
        progress.invalidate(initial + MAX_RECOVERY / 2);
        assert!(!progress.observe_access_unit(false));
        let t2 = initial + MAX_RECOVERY;
        assert!(progress.expired(t2, t + Duration::from_secs(45), t2, MAX_RECOVERY));
        assert!(progress.observe_access_unit(true));
        assert!(!progress.expired(t2, t + Duration::from_secs(45), t2, MAX_RECOVERY));
    }
    #[test]
    fn composed_live_path_only_opens_protected_confirmed_same_peer_video() {
        use crate::{
            control::ControlGranted,
            control_records::start_messages,
            negotiation::tests::{fixture_answer, ports},
            records::RecordKeys,
        };
        use std::{
            io::{Read, Write},
            net::{TcpListener, TcpStream},
        };
        use zeroize::Zeroizing;

        for protected_confirmation in [true, false] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let caller = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
            let (mut peer, _) = listener.accept().unwrap();
            peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let receiver = UdpSocket::bind("127.0.0.1:0").unwrap();
            receiver
                .set_read_timeout(Some(Duration::from_millis(300)))
                .unwrap();
            let port = receiver.local_addr().unwrap().port();
            let stop = CancelHandle::default();
            let io =
                OwnedTcp::install(caller, stop, Instant::now() + Duration::from_secs(2)).unwrap();
            let grant = ControlGranted {
                io,
                wrap_key: Zeroizing::new([0; 16]),
                initial_size: (1280, 720),
                auto_probe: false,
            };
            let peer_worker = thread::spawn(move || {
                let expected = start_messages(false);
                let mut prelude = vec![0_u8; expected.len()];
                peer.read_exact(&mut prelude).unwrap();
                assert_eq!(prelude, expected);
                let mut early_ports = ports();
                early_ports[16..18].copy_from_slice(&port.to_be_bytes());
                let mut early = vec![0, 0, 0, 2];
                let mut rect = |code: i32, bytes: &[u8]| {
                    early.extend_from_slice(&[0; 8]);
                    early.extend_from_slice(&code.to_be_bytes());
                    early.extend_from_slice(bytes);
                };
                rect(1010, &early_ports);
                let wrap = [0_u8; 36];
                rect(1103, &wrap);
                peer.write_all(&early).unwrap();
                let mut ack = [0_u8; 8];
                peer.read_exact(&mut ack).unwrap();
                assert_eq!(ack, [0x12, 0, 0, 2, 0, 1, 0, 0]);
                let (_, keys) = RecordKeys::unwrap(&[0; 16], &wrap);
                let mut reader = keys.reader();
                let offer = reader.read_record(&mut peer).unwrap();
                assert_eq!(offer[0], 0x1c);
                let mut writer = keys.writer();
                let mut response = vec![0, 0, 0, 1 + u8::from(protected_confirmation)];
                response.extend_from_slice(&[0; 8]);
                response.extend_from_slice(&1010_i32.to_be_bytes());
                response.extend_from_slice(&fixture_answer(1, true));
                if protected_confirmation {
                    response.extend_from_slice(&[0; 8]);
                    response.extend_from_slice(&1010_i32.to_be_bytes());
                    response.extend_from_slice(&early_ports);
                }
                writer.write_records(&mut peer, &response).unwrap();

                let mut datagram = [0_u8; 64];
                if protected_confirmation {
                    let (size, addr) = receiver.recv_from(&mut datagram).unwrap();
                    assert_eq!(addr.ip(), peer.peer_addr().unwrap().ip());
                    assert!(size >= 22 && datagram[1] == 201);
                    writer
                        .write_records(&mut peer, &[0x14, 0, 0, 4, 0, 0, 0, 10])
                        .unwrap();
                } else {
                    peer.shutdown(std::net::Shutdown::Write).unwrap();
                    assert!(receiver.recv_from(&mut datagram).is_err());
                }
                let mut unexpected = Vec::new();
                peer.read_to_end(&mut unexpected).unwrap();
                assert!(unexpected.is_empty());
            });

            let setup = grant.protect_initial_control().unwrap();
            let negotiation = setup.negotiate_video(SupportedVideo {
                avc: true,
                hevc: false,
            });
            if protected_confirmation {
                let live = negotiation.unwrap().open_live_video().unwrap();
                assert_eq!(
                    live.run(|_| panic!("no media should be produced before revocation")),
                    Err(Error::NoControlPermission)
                );
            } else {
                assert!(matches!(negotiation, Err(Error::MediaPortUnconfirmed)));
            }
            peer_worker.join().unwrap();
        }
    }
    #[test]
    fn expired_times_are_checked_before_a_new_candidate_or_codec() {
        let start = Instant::now();
        let mut progress = VideoProgress::default();
        let deadline = start + Duration::from_millis(5);
        let late = deadline + Duration::from_millis(1);
        assert!(progress.expired(late, deadline, late, MAX_RECOVERY));
        assert!(progress.observe_access_unit(true));
        progress.invalidate(late);
        let delayed = late + MAX_RECOVERY;
        assert!(progress.expired(delayed, deadline, delayed, MAX_RECOVERY));
        assert!(stream_codec_changed(true, Some(Codec::Avc), Codec::Hevc));
        assert!(!stream_codec_changed(false, Some(Codec::Avc), Codec::Hevc));
        assert!(!stream_codec_changed(true, Some(Codec::Avc), Codec::Avc));
    }
}

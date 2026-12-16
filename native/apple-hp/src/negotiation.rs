// SPDX-License-Identifier: GPL-3.0-or-later
// Apple HP media control adapted from pinned nekohasekai/open-screen-sharing:
// internal/rfb/media/{offer,reply,protobuf}.go. Only one SDR video leg is negotiated.

use crate::{admission::Error, control_records::ProtectedControl, secure_video::PacketPlane};
use flate2::{bufread::ZlibDecoder, write::ZlibEncoder, Compression};
use plist::{
    stream::{BinaryReader, Event},
    Dictionary, Value,
};
use rand_core::{OsRng, RngCore};
use std::{
    fmt::Write as _,
    io::{Cursor, Read, Write},
    time::{SystemTime, UNIX_EPOCH},
};
use zeroize::Zeroizing;

const MEDIA_BLOB: &str = "avcMediaStreamNegotiatorMediaBlob";
const MAX_INFLATED: u64 = 256 * 1024;
const VIDEO_KEY_LEN: usize = 46;
const H264_FEATURES: &[u8] =
    b"FLS;MS:-1;LF:-1;LTR;CABAC;POS:0;EOD:1;HTS:2;RR:3;SW:4;AR:16/9,5/8;XR:16/9,5/8;";
const HEVC_FEATURES: &[u8] =
    b"FLS;LF:-1;POS:5;EOD:1;HTS:2;RR:3;POSE:4;SW:0;AR:16/9,5/8;XR:16/9,5/8;";

#[derive(Clone, Copy)]
pub struct SupportedVideo {
    pub avc: bool,
    pub hevc: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct VideoAnswer {
    pub expected_ssrc: Option<u32>,
    pub declared_size: Option<(u16, u16)>,
    pub reference_feedback: bool,
}

pub struct NegotiatedVideo<T> {
    control: ProtectedControl<T>,
    secrets: VideoSecrets,
    capabilities: SupportedVideo,
    answer: VideoAnswer,
    video_port: u16,
    protected_port_confirmed: bool,
}

impl<T: Read + Write> NegotiatedVideo<T> {
    pub fn answer(&self) -> VideoAnswer {
        self.answer
    }

    pub fn proposed_video_port(&self) -> u16 {
        self.video_port
    }

    pub fn capabilities(&self) -> SupportedVideo {
        self.capabilities
    }

    /// Move these one-time media keys into a packet codec. No second writer
    /// can be constructed from the same key/index pair. The caller must keep
    /// the control owner alive and establish the authorized UDP path separately.
    pub fn into_packet_plane(
        self,
    ) -> Result<(ProtectedControl<T>, ConfirmedVideoPort, PacketPlane), Error> {
        if !self.protected_port_confirmed {
            return Err(Error::MediaPortUnconfirmed);
        }
        let Self {
            control,
            secrets,
            capabilities,
            answer,
            video_port,
            ..
        } = self;
        let packets = PacketPlane::new(
            &secrets.inbound,
            &secrets.outbound,
            capabilities,
            secrets.source_id,
            answer.expected_ssrc,
        );
        Ok((control, ConfirmedVideoPort(video_port), packets))
    }

    pub fn abort(self) {
        self.control.abort();
        drop(self.secrets);
    }
}

/// Port advertised on the authorized control connection and confirmed in
/// protected records. Use it only with that same connection's endpoint.
pub struct ConfirmedVideoPort(u16);

impl ConfirmedVideoPort {
    pub fn port(&self) -> u16 {
        self.0
    }
}

struct VideoSecrets {
    outbound: Zeroizing<[u8; VIDEO_KEY_LEN]>,
    inbound: Zeroizing<[u8; VIDEO_KEY_LEN]>,
    source_id: u32,
}

struct Offer {
    wire: Zeroizing<Vec<u8>>,
    secrets: VideoSecrets,
}

impl<T: Read + Write> ProtectedControl<T> {
    /// Performs only the media control exchange after the encrypted-record
    /// transition. This does not open UDP, claim a decoded picture, or make
    /// input available. The audio compatibility descriptor is receive-only
    /// on the remote side; the client never opens an audio leg.
    pub fn negotiate_video(mut self, codecs: SupportedVideo) -> Result<NegotiatedVideo<T>, Error> {
        let (ports, mut protected_port_confirmed) = self.next_media_event()?;
        let video_port = parse_ports(&ports)?;
        let Offer { wire, secrets } = make_offer(codecs)?;
        self.send_media_offer(&wire)?;
        let mut answer = None;
        for _ in 0..6 {
            if protected_port_confirmed && answer.is_some() {
                break;
            }
            let (response, protected) = match self.next_media_event() {
                Err(Error::Transport(
                    std::io::ErrorKind::TimedOut
                    | std::io::ErrorKind::WouldBlock
                    | std::io::ErrorKind::UnexpectedEof,
                )) if !protected_port_confirmed && answer.is_some() => {
                    return Err(Error::MediaPortUnconfirmed);
                }
                result => result?,
            };
            if response.get(2..4) == Some(&[0, 1]) {
                // Same port may be repeated on either side of the answer.
                // Its first protected confirmation is the actionable one.
                if parse_ports(&response)? != video_port {
                    return Err(Error::MediaRejected);
                }
                protected_port_confirmed |= protected;
                continue;
            }
            if !protected || answer.is_some() {
                return Err(Error::MediaRejected);
            }
            answer = Some(parse_answer(&response)?);
        }
        if !protected_port_confirmed {
            return Err(Error::MediaPortUnconfirmed);
        }
        let answer = answer.ok_or(Error::MediaRejected)?;
        Ok(NegotiatedVideo {
            control: self,
            secrets,
            capabilities: codecs,
            answer,
            video_port,
            protected_port_confirmed,
        })
    }
}

fn make_offer(codecs: SupportedVideo) -> Result<Offer, Error> {
    if !codecs.avc && !codecs.hevc {
        return Err(Error::MediaRejected);
    }
    let mut session_id = random::<16>()?;
    uuid_bits(&mut session_id);
    let mut audio_call = random::<16>()?;
    uuid_bits(&mut audio_call);
    let mut video_call = random::<16>()?;
    uuid_bits(&mut video_call);
    let inactive_send = Zeroizing::new(random::<VIDEO_KEY_LEN>()?);
    let inactive_receive = Zeroizing::new(random::<VIDEO_KEY_LEN>()?);
    let secrets = VideoSecrets {
        outbound: Zeroizing::new(random::<VIDEO_KEY_LEN>()?),
        inbound: Zeroizing::new(random::<VIDEO_KEY_LEN>()?),
        source_id: u32::from_be_bytes(random::<4>()?).max(1),
    };
    let audio_source = u64::from(u32::from_be_bytes(random::<4>()?).max(1));
    let created = ntp(SystemTime::now())?;
    let audio = compressed_plist(
        4,
        uuid_text(audio_call),
        &audio_descriptor(audio_source, created),
    )?;
    let video = compressed_plist(
        7,
        uuid_text(video_call),
        &video_descriptor(codecs, secrets.source_id, created),
    )?;

    let mut wire = Zeroizing::new(vec![0_u8; 128]);
    wire[0] = 0x1c;
    wire[4..6].copy_from_slice(&3_u16.to_be_bytes());
    wire[6..10].copy_from_slice(&4_u32.to_be_bytes()); // no embedded cursor, 30 Hz profile
    wire[10..12].copy_from_slice(&checked_len(audio.len())?);
    wire[12..14].copy_from_slice(&checked_len(video.len())?);
    wire[20..36].copy_from_slice(&session_id);
    wire[36..82].copy_from_slice(&*inactive_send);
    wire[82..128].copy_from_slice(&*inactive_receive);
    wire.extend_from_slice(&audio);
    wire.extend_from_slice(&*secrets.outbound);
    wire.extend_from_slice(&*secrets.inbound);
    wire.extend_from_slice(&video);
    let len = checked_len(wire.len() - 4)?;
    wire[2..4].copy_from_slice(&len);
    Ok(Offer { wire, secrets })
}

fn checked_len(len: usize) -> Result<[u8; 2], Error> {
    Ok(u16::try_from(len)
        .map_err(|_| Error::MediaRejected)?
        .to_be_bytes())
}

fn random<const N: usize>() -> Result<[u8; N], Error> {
    let mut bytes = [0_u8; N];
    OsRng
        .try_fill_bytes(&mut bytes)
        .map_err(|_| Error::EntropyUnavailable)?;
    Ok(bytes)
}

fn ntp(now: SystemTime) -> Result<u64, Error> {
    let t = now
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::MediaRejected)?;
    Ok(((t.as_secs() + 2_208_988_800) << 32)
        | ((u64::from(t.subsec_nanos()) << 32) / 1_000_000_000))
}

fn uuid_bits(bytes: &mut [u8; 16]) {
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
}

fn uuid_text(bytes: [u8; 16]) -> String {
    let mut text = String::with_capacity(36);
    for (i, b) in bytes.into_iter().enumerate() {
        if matches!(i, 4 | 6 | 8 | 10) {
            text.push('-');
        }
        let _ = write!(text, "{b:02X}");
    }
    text
}

fn compressed_plist(mode: i64, call: String, blob: &[u8]) -> Result<Vec<u8>, Error> {
    let mut zlib = ZlibEncoder::new(Vec::new(), Compression::default());
    zlib.write_all(blob)?;
    let compressed = zlib.finish()?;
    let mut endpoint = Vec::new();
    numbers(&mut endpoint, &[(1, 0), (2, 1)]);
    // Upstream's known wire compatibility profile, not local device metadata.
    bytes(&mut endpoint, 3, b"Mac14,3");
    bytes(&mut endpoint, 4, b"2215.5.1");
    bytes(&mut endpoint, 5, b"25G72");
    let mut values = Dictionary::new();
    values.insert(
        "avcMediaStreamOptionRemoteEndpointInfo".into(),
        Value::Data(endpoint),
    );
    values.insert(
        "avcMediaStreamNegotiatorMode".into(),
        Value::Integer(mode.into()),
    );
    values.insert(MEDIA_BLOB.into(), Value::Data(compressed));
    values.insert("avcMediaStreamOptionCallID".into(), Value::String(call));
    let mut out = Vec::new();
    Value::Dictionary(values)
        .to_writer_binary(&mut out)
        .map_err(|_| Error::MediaRejected)?;
    Ok(out)
}

fn audio_descriptor(source: u64, created: u64) -> Vec<u8> {
    let mut stream = Vec::new();
    numbers(
        &mut stream,
        &[(1, source), (2, 0), (3, 0), (4, 0x5e7f), (5, 0), (6, 0)],
    );
    let mut blob = Vec::new();
    numbers(&mut blob, &[(1, 1), (2, 1)]);
    bytes(&mut blob, 3, &stream);
    tail(&mut blob, created);
    blob
}

fn video_descriptor(codecs: SupportedVideo, source: u32, created: u64) -> Vec<u8> {
    let mut stream = Vec::new();
    numbers(&mut stream, &[(1, u64::from(source)), (2, 0)]);
    for (supported, pt, features, ps) in [
        (codecs.avc, 123, H264_FEATURES, 1),
        (codecs.hevc, 100, HEVC_FEATURES, 14),
    ] {
        if !supported {
            continue;
        }
        let mut payload = Vec::new();
        numbers(&mut payload, &[(1, pt)]);
        for operation in [1, 2] {
            let mut rule = Vec::new();
            numbers(&mut rule, &[(1, 1), (2, operation), (3, 0xc3c3), (4, 0)]);
            bytes(&mut payload, 2, &rule);
        }
        bytes(&mut payload, 3, features);
        numbers(&mut payload, &[(4, ps)]);
        bytes(&mut stream, 3, &payload);
    }
    numbers(&mut stream, &[(6, 1), (7, 1), (8, 3), (9, 1), (12, 1)]);
    let mut blob = Vec::new();
    numbers(&mut blob, &[(1, 1), (2, 1)]);
    bytes(&mut blob, 5, &stream);
    tail(&mut blob, created);
    blob
}

fn tail(out: &mut Vec<u8>, created: u64) {
    bytes(out, 6, b"Viceroy 1.7.0");
    numbers(out, &[(8, 0)]);
    for (a, b, c) in [
        (4074, 0, 16384),
        (0, 20_000_000, 98_304),
        (0, 40_000_000, 12_288),
        (0, 100_000_000, 1_048_576),
        (0, 6_000_000, 131_072),
        (1, 299, 0),
        (16, 4100, 0),
        (0, 12_000_000, 262_144),
        (4, 6500, 0),
        (0, 75_000_000, 524_288),
    ] {
        let mut rule = Vec::new();
        numbers(&mut rule, &[(1, a), (2, b)]);
        if c != 0 {
            numbers(&mut rule, &[(3, c)]);
        }
        bytes(out, 9, &rule);
    }
    numbers(out, &[(13, created), (14, 2), (16, 0), (18, 1)]);
}

fn varint(out: &mut Vec<u8>, mut value: u64) {
    while value >= 128 {
        out.push((value as u8 & 127) | 128);
        value >>= 7;
    }
    out.push(value as u8);
}

fn numbers(out: &mut Vec<u8>, values: &[(u64, u64)]) {
    for (n, v) in values {
        varint(out, n << 3);
        varint(out, *v);
    }
}

fn bytes(out: &mut Vec<u8>, tag: u64, value: &[u8]) {
    varint(out, (tag << 3) | 2);
    varint(out, value.len() as u64);
    out.extend_from_slice(value);
}

fn body(wire: &[u8], kind: u16, min: usize) -> Result<&[u8], Error> {
    if wire.len() < min + 2 {
        return Err(Error::MediaRejected);
    }
    let len = usize::from(u16::from_be_bytes([wire[0], wire[1]]));
    let tag = u16::from_be_bytes([wire[2], wire[3]]);
    if tag != kind || len + 2 != wire.len() {
        return Err(Error::MediaRejected);
    }
    Ok(&wire[2..])
}

fn parse_ports(wire: &[u8]) -> Result<u16, Error> {
    let packet = body(wire, 1, 26)?;
    let port = u16::from_be_bytes([packet[14], packet[15]]);
    let flags = u32::from_be_bytes(
        packet[16..20]
            .try_into()
            .map_err(|_| Error::MediaRejected)?,
    );
    let video2 = u32::from_be_bytes(
        packet[22..26]
            .try_into()
            .map_err(|_| Error::MediaRejected)?,
    );
    if port == 0 || flags & 3 != 1 || video2 & 1 != 0 {
        return Err(Error::MediaRejected);
    }
    Ok(port)
}

fn parse_answer(wire: &[u8]) -> Result<VideoAnswer, Error> {
    let packet = body(wire, 2, 18)?;
    let len = |n| usize::from(u16::from_be_bytes([packet[n], packet[n + 1]]));
    let audio = len(8);
    let video = len(10);
    if len(12) != 0 || video == 0 || 18 + audio + video != packet.len() {
        return Err(Error::MediaRejected);
    }
    let bytes = &packet[18 + audio..];
    let mut decompressed = Vec::new();
    if bytes.starts_with(b"bplist00") {
        let b = plist_blob(bytes)?;
        inflate(&b, &mut decompressed)?;
    } else {
        inflate(bytes, &mut decompressed)?;
    }
    let mut message = decompressed.as_slice();
    let mut stream = None;
    while let Some((name, field)) = field(&mut message)? {
        if let (5, Field::Bytes(data)) = (name, field) {
            if stream.replace(data).is_some() {
                return Err(Error::MediaRejected);
            }
        }
    }
    let mut stream = stream.ok_or(Error::MediaRejected)?;
    let mut values = [None; 8];
    while let Some((n, v)) = field(&mut stream)? {
        if let Field::Number(v) = v {
            if matches!(n, 1 | 4 | 5 | 6 | 7) && values[n as usize].replace(v).is_some() {
                return Err(Error::MediaRejected);
            }
        }
    }
    if values[6].unwrap_or(1) != 1 {
        return Err(Error::MediaRejected);
    }
    let declared_size = match (values[4].unwrap_or(0), values[5].unwrap_or(0)) {
        (0, 0) => None, // must later be checked against the real codec format
        (1280, 720) => Some((1280, 720)),
        _ => return Err(Error::MediaRejected),
    };
    let expected_ssrc = match values[1].unwrap_or(0) {
        0 => None,
        id => Some(u32::try_from(id).map_err(|_| Error::MediaRejected)?),
    };
    Ok(VideoAnswer {
        expected_ssrc,
        declared_size,
        reference_feedback: values[7].unwrap_or(0) != 0,
    })
}

fn plist_blob(bytes: &[u8]) -> Result<Vec<u8>, Error> {
    // Do not materialize an arbitrary recursively referenced plist graph.
    // bplist trailer's object count is checked before the streaming parser's
    // offset-table allocation. Consume only a small flat dictionary.
    let n = bytes.len().checked_sub(24).ok_or(Error::MediaRejected)?;
    let objects = u64::from_be_bytes(
        bytes[n..n + 8]
            .try_into()
            .map_err(|_| Error::MediaRejected)?,
    );
    if !(1..=64).contains(&objects) {
        return Err(Error::MediaRejected);
    }
    let mut reader = BinaryReader::new(Cursor::new(bytes));
    let count = match reader.next() {
        Some(Ok(Event::StartDictionary(Some(n @ 1..=24)))) => n,
        _ => return Err(Error::MediaRejected),
    };
    let mut blob = None;
    for _ in 0..count {
        let key = match reader.next() {
            Some(Ok(Event::String(s))) => s,
            _ => return Err(Error::MediaRejected),
        };
        let value = reader
            .next()
            .ok_or(Error::MediaRejected)?
            .map_err(|_| Error::MediaRejected)?;
        match value {
            Event::Data(b) if key == MEDIA_BLOB && blob.is_none() => blob = Some(b.into_owned()),
            Event::Data(_) | Event::Boolean(_) | Event::String(_) | Event::Integer(_)
                if key != MEDIA_BLOB => {}
            _ => return Err(Error::MediaRejected),
        }
    }
    if !matches!(reader.next(), Some(Ok(Event::EndCollection))) || reader.next().is_some() {
        return Err(Error::MediaRejected);
    }
    blob.ok_or(Error::MediaRejected)
}

fn inflate(bytes: &[u8], out: &mut Vec<u8>) -> Result<(), Error> {
    let mut decoder = ZlibDecoder::new(bytes);
    (&mut decoder)
        .take(MAX_INFLATED + 1)
        .read_to_end(out)
        .map_err(|_| Error::MediaRejected)?;
    if out.len() as u64 > MAX_INFLATED || decoder.total_in() != bytes.len() as u64 {
        return Err(Error::MediaRejected);
    }
    Ok(())
}

enum Field<'a> {
    Number(u64),
    Bytes(&'a [u8]),
    Fixed,
}

fn field<'a>(input: &mut &'a [u8]) -> Result<Option<(u64, Field<'a>)>, Error> {
    if input.is_empty() {
        return Ok(None);
    }
    let tag = integer(input)?;
    let name = tag >> 3;
    if name == 0 || name >= (1 << 29) {
        return Err(Error::MediaRejected);
    }
    let value = match tag & 7 {
        0 => Field::Number(integer(input)?),
        1 => {
            take(input, 8)?;
            Field::Fixed
        }
        2 => {
            let len = usize::try_from(integer(input)?).map_err(|_| Error::MediaRejected)?;
            Field::Bytes(take(input, len)?)
        }
        5 => {
            take(input, 4)?;
            Field::Fixed
        }
        _ => return Err(Error::MediaRejected),
    };
    Ok(Some((name, value)))
}

fn take<'a>(input: &mut &'a [u8], size: usize) -> Result<&'a [u8], Error> {
    let (first, rest) = input.split_at_checked(size).ok_or(Error::MediaRejected)?;
    *input = rest;
    Ok(first)
}

fn integer(input: &mut &[u8]) -> Result<u64, Error> {
    let mut value = 0;
    for shift in (0..=63).step_by(7) {
        let b = u64::from(take(input, 1)?[0]);
        if shift == 63 && b > 1 {
            return Err(Error::MediaRejected);
        }
        value |= (b & 127) << shift;
        if b < 128 {
            return Ok(value);
        }
    }
    Err(Error::MediaRejected)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub(crate) fn ports() -> Vec<u8> {
        let mut b = vec![0; 28];
        b[1] = 26;
        b[3] = 1;
        b[16..18].copy_from_slice(&6000_u16.to_be_bytes());
        b[21] = 1;
        b
    }

    pub(crate) fn fixture_answer(tiles: u64, as_plist: bool) -> Vec<u8> {
        let mut stream = Vec::new();
        numbers(
            &mut stream,
            &[(1, 400), (4, 1280), (5, 720), (6, tiles), (7, 1)],
        );
        let mut descriptor = Vec::new();
        bytes(&mut descriptor, 5, &stream);
        let data = if as_plist {
            compressed_plist(7, "FIXTURE".into(), &descriptor).unwrap()
        } else {
            let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
            encoder.write_all(&descriptor).unwrap();
            encoder.finish().unwrap()
        };
        let mut b = vec![0; 20];
        b[3] = 2;
        b[12..14].copy_from_slice(&(data.len() as u16).to_be_bytes());
        b[0..2].copy_from_slice(&((18 + data.len()) as u16).to_be_bytes());
        b.extend_from_slice(&data);
        b
    }

    #[test]
    fn rejects_extra_legs_hdr_and_invalid_priming() {
        let mut b = ports();
        assert_eq!(parse_ports(&b), Ok(6000));
        b[21] = 3;
        assert_eq!(parse_ports(&b), Err(Error::MediaRejected));
        b[21] = 1;
        b[27] = 1;
        assert_eq!(parse_ports(&b), Err(Error::MediaRejected));
        assert_eq!(parse_ports(&b[..10]), Err(Error::MediaRejected));
    }

    #[test]
    fn accepts_either_answer_container_but_requires_one_sdr_tile() {
        for plist in [false, true] {
            assert_eq!(
                parse_answer(&fixture_answer(1, plist)).unwrap(),
                VideoAnswer {
                    expected_ssrc: Some(400),
                    declared_size: Some((1280, 720)),
                    reference_feedback: true,
                }
            );
            assert_eq!(
                parse_answer(&fixture_answer(4, plist)),
                Err(Error::MediaRejected)
            );
        }
    }

    #[test]
    fn excludes_nested_answer_and_decompression_beyond_budget() {
        let mut invalid = Dictionary::new();
        invalid.insert(MEDIA_BLOB.into(), Value::Array(vec![Value::Data(vec![1])]));
        let mut binary = Vec::new();
        Value::Dictionary(invalid)
            .to_writer_binary(&mut binary)
            .unwrap();
        assert_eq!(plist_blob(&binary), Err(Error::MediaRejected));

        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder
            .write_all(&vec![0; MAX_INFLATED as usize + 1])
            .unwrap();
        let packed = encoder.finish().unwrap();
        assert_eq!(inflate(&packed, &mut Vec::new()), Err(Error::MediaRejected));
    }

    #[test]
    fn offer_pins_one_video_description_and_no_audio_sending_mode() {
        let offer = make_offer(SupportedVideo {
            avc: true,
            hevc: false,
        })
        .unwrap();
        let b = &offer.wire;
        assert_eq!(&b[..2], &[0x1c, 0]);
        assert_eq!(b.len() - 4, usize::from(u16::from_be_bytes([b[2], b[3]])));
        assert_eq!(b[9], 4);
        let len = |n| usize::from(u16::from_be_bytes([b[n], b[n + 1]]));
        let first = Value::from_reader(Cursor::new(&b[128..128 + len(10)])).unwrap();
        let d = first.as_dictionary().unwrap();
        assert_eq!(
            d.get("avcMediaStreamNegotiatorMode")
                .unwrap()
                .as_signed_integer(),
            Some(4)
        );
        let second = 128 + len(10) + 2 * VIDEO_KEY_LEN;
        let video = Value::from_reader(Cursor::new(&b[second..second + len(12)])).unwrap();
        let d = video.as_dictionary().unwrap();
        assert_eq!(
            d.get("avcMediaStreamNegotiatorMode")
                .unwrap()
                .as_signed_integer(),
            Some(7)
        );
        let packed = d.get(MEDIA_BLOB).unwrap().as_data().unwrap();
        let mut raw = Vec::new();
        inflate(packed, &mut raw).unwrap();
        assert!(raw.windows(H264_FEATURES.len()).any(|x| x == H264_FEATURES));
        assert!(!raw.windows(HEVC_FEATURES.len()).any(|x| x == HEVC_FEATURES));
    }
}

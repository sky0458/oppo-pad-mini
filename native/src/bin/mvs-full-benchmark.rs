//! Standalone pure-Full and large-rectangle dense Full Type 5 MVS benchmark.
//! Keeps native-cache-packet-compare.rs and its mixed Full/Partial scenes untouched.
use mvs_idct_prototype::{
    mvs::{DIRECT, HASHED, packet::Decoder},
    pixel_store::{Identity, PIXEL_BUDGET, Rect, Store, Traffic},
};
use std::time::Instant;

const W: usize = 3840;
const H: usize = 2160;
const CODEC: usize = 32 * 1024 * 1024;

#[cfg(target_os = "linux")]
fn cpu_ns() -> u128 {
    #[repr(C)]
    struct Timespec { sec: std::os::raw::c_long, nsec: std::os::raw::c_long }
    extern "C" { fn clock_gettime(id: std::os::raw::c_int, ts: *mut Timespec) -> std::os::raw::c_int; }
    let mut t = Timespec { sec: 0, nsec: 0 };
    // SAFETY: Linux thread clock and writable timespec; benchmark only.
    assert_eq!(unsafe { clock_gettime(3, &mut t) }, 0);
    t.sec as u128 * 1_000_000_000 + t.nsec as u128
}
#[cfg(not(target_os = "linux"))]
fn cpu_ns() -> u128 { 0 }

struct Bits { data: Vec<u8>, n: usize }
impl Bits {
    fn new() -> Self { Self { data: Vec::new(), n: 0 } }
    fn put(&mut self, v: usize, bits: usize) {
        for i in (0..bits).rev() {
            if self.n % 8 == 0 { self.data.push(0); }
            let k = self.n / 8;
            self.data[k] |= (((v >> i) & 1) as u8) << (7 - self.n % 8);
            self.n += 1;
        }
    }
    fn put_dc(&mut self, value: i32) {
        if value == 0 { self.put(0, 2); return; }
        let sign = usize::from(value < 0);
        let mag = value.unsigned_abs() as usize;
        if mag == 1 {
            self.put(0b010 | sign, 3);
        } else if mag <= 3 {
            self.put(0b1000 | ((mag - 2) << 1) | sign, 4);
        } else if mag <= 7 {
            self.put(0b110000 | ((mag - 4) << 1) | sign, 6);
        } else {
            let n = (mag + 16) >> 3;
            for _ in 0..n { self.put(1, 1); }
            self.put(0, 1);
            self.put((mag + 16) & 7, 3);
            self.put(sign, 1);
        }
    }
    fn put_ac_rice(&mut self, near: bool, value: i32) {
        assert!(value.abs() >= 2);
        let sign = usize::from(value < 0);
        let mag = value.unsigned_abs() as usize;
        self.put(1, 1); // Rice prefix
        if near {
            if mag <= 17 {
                let rem = mag - 2;
                let n = rem >> 2;
                for _ in 0..n { self.put(1, 1); }
                self.put(0, 1);
                self.put(rem & 3, 2);
            } else {
                let rem = mag - 18;
                let n = 4 + (rem >> 3);
                for _ in 0..n { self.put(1, 1); }
                self.put(0, 1);
                self.put(rem & 7, 3);
            }
        } else if mag <= 3 {
            self.put(0, 1);
            self.put(mag - 2, 1);
        } else if mag <= 7 {
            self.put(0b10, 2);
            self.put(mag - 4, 2);
        } else {
            let n = (mag + 8) >> 3;
            for _ in 0..n { self.put(1, 1); }
            self.put(0, 1);
            self.put((mag + 8) & 7, 3);
        }
        self.put(sign, 1);
    }
    fn put_skip(&mut self, run: usize) {
        assert!(run >= 3);
        self.put(0b0011, 4);
        if run <= 5 {
            self.put(run - 3, 2);
        } else {
            self.put(3, 2);
            let mut left = run - 6;
            loop {
                let chunk = left.min(7);
                self.put(chunk, 3);
                left -= chunk;
                if chunk < 7 { break; }
            }
        }
    }
    fn marker(mut self, m: &[u8]) -> Vec<u8> {
        for &b in m { self.put(b as usize, 8); }
        self.data
    }
}

struct Frame { r: Rect, p: Vec<u8> }

fn full_short_or_long(long: bool, n: usize, tiles: usize) -> Vec<u8> {
    let mut head = Bits::new();
    let mut body = Bits::new();
    head.put(0, 1);
    for i in 0..tiles {
        head.put(5, 3);
        head.put(0, 1);
        body.put(0, 1); // new DCT block
        body.put(1, 1); // reuse chroma DC
        body.put(0, 1); // threshold t1
        body.put(if (i + n) % 3 == 0 { 3 } else { 2 }, 3);
        for j in 0..if long { 16 } else { 4 } {
            body.put(if (i + j + n) % 3 == 0 { 0 } else if (i + j + n) % 2 == 0 { 2 } else { 3 }, 3);
        }
        body.put(2, 4); // EOB
    }
    let head = head.marker(b"m");
    let body = body.marker(b"m");
    let off = 6 + head.len();
    let mut p = vec![0, 15, 6, (off >> 16) as u8, (off >> 8) as u8, off as u8];
    p.extend(head);
    p.extend(body);
    p
}

/// Realistic dense Full Type 5 video packet: mix of DC deltas (chroma + luma),
/// near/far Rice AC, short AC runs, short/long skips, alternating thresholds and EOB.
fn full_rice_packet(n: usize, tiles: usize) -> Vec<u8> {
    mixed_packet(n, tiles, "pure")
}

// Keep the DCT stream and number of interruptions constant for grouped vs
// scattered packets. A 3840-wide block row contains 480 * 4 logical tiles.
fn mixed_packet(n: usize, tiles: usize, scene: &str) -> Vec<u8> {
    let mut head = Bits::new();
    let mut body = Bits::new();
    head.put(0, 1);
    let mut rng = (0x51a7_29c3u32).wrapping_add((n as u32).wrapping_mul(0x9e37_79b9));
    let mut next = || -> u32 {
        rng = rng.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        rng >> 16
    };
    let mut has_dct = false;
    let row = W / 8 * 4;
    for i in 0..tiles {
        let middle = i % row == 959 && i / row < H / 32;
        let other = match scene {
            "mixed-group" if i < H / 32 => Some(0),
            "mixed-spread" if i % row == 0 && i / row < H / 32 => Some(0),
            "mixed-middle" if middle => Some(0),
            "mixed-previous" if middle => Some(1),
            "mixed-above" if middle => Some(2),
            "mixed-solid" if middle => Some(4),
            "mixed-frequent" if i % 64 == 63 => Some(1),
            _ => None,
        };
        if let Some(kind) = other {
            head.put(kind << 1, 4);
            if kind == 4 { body.put(1, 2); }
            continue;
        }
        head.put(5, 3);
        head.put(0, 1);
        let repeat = has_dct && (next() & 31) == 0;
        has_dct = true;
        if repeat {
            body.put(1, 1); // repeat previous Full DCT tile
            continue;
        }
        body.put(0, 1);
        let reuse_chroma = (next() & 3) != 0;
        body.put(usize::from(reuse_chroma), 1);
        body.put((next() & 1) as usize, 1); // alternate t1=15 / t2=6
        if !reuse_chroma {
            let cb = ((next() % 11) as i32) - 5;
            let cr = ((next() % 11) as i32) - 5;
            body.put_dc(cb);
            body.put_dc(cr);
        }
        let luma_dc = ((next() % 29) as i32) - 14;
        body.put_dc(luma_dc);
        let mut pos = 1usize;
        let target_len = 8 + ((next() as usize) % 24);
        while pos < target_len && pos < 60 {
            let r = next() & 15;
            if r < 4 {
                let mag = 2 + ((next() as i32) % 14);
                let signed = if (next() & 1) != 0 { -mag } else { mag };
                body.put_ac_rice(pos <= 5, signed);
                pos += 1;
            } else if r == 4 && pos + 6 < 62 {
                let skip = 3 + ((next() as usize) % 5);
                body.put_skip(skip);
                pos += skip;
            } else {
                let sym = match r & 3 { 0 => 0, 1 => 2, 2 => 3, _ => 0 };
                body.put(sym, 3);
                pos += 1;
            }
        }
        body.put(2, 4); // EOB
    }
    let head = head.marker(b"m");
    let body = body.marker(b"m");
    let off = 6 + head.len();
    let mut p = vec![0, 15, 6, (off >> 16) as u8, (off >> 8) as u8, off as u8];
    p.extend(head);
    p.extend(body);
    p
}

fn scene_frames(scene: &str) -> (usize, Vec<Frame>) {
    match scene {
        "full-short" | "full-long" => {
            let warm = 64;
            let count = 512;
            let frames = (0..warm + count).map(|n| {
                let r = Rect { x: (n % 15) * 256, y: (n / 15 % 16) * 128, w: 256, h: 128 };
                Frame { r, p: full_short_or_long(scene == "full-long", n, r.w * r.h / 64) }
            }).collect();
            (warm, frames)
        }
        "full-rice" => {
            let warm = 64;
            let count = 512;
            let frames = (0..warm + count).map(|n| {
                let r = Rect { x: (n % 15) * 256, y: (n / 15 % 16) * 128, w: 256, h: 128 };
                Frame { r, p: full_rice_packet(n, r.w * r.h / 64) }
            }).collect();
            (warm, frames)
        }
        "full-large-hd" => {
            let warm = 4;
            let count = 24;
            let r = Rect { x: 0, y: 0, w: 1920, h: 1080 };
            let frames = (0..warm + count).map(|n| Frame { r, p: full_rice_packet(n, r.w * r.h / 64) }).collect();
            (warm, frames)
        }
        "full-large-4k" | "mixed-group" | "mixed-spread" | "mixed-middle"
        | "mixed-previous" | "mixed-above" | "mixed-solid" | "mixed-frequent" => {
            let warm = 2;
            let count = 12;
            let r = Rect { x: 0, y: 0, w: W, h: H };
            let frames = (0..warm + count).map(|n| Frame { r, p: mixed_packet(n, r.w * r.h / 64, scene) }).collect();
            (warm, frames)
        }
        _ => panic!("unknown scene {scene}"),
    }
}

fn init<const M: u8, const B: bool, const C: bool, const E: bool, const K: bool>(optimized: bool)
    -> (Decoder<M, false, B, C, E, K>, Store) {
    let d = Decoder::<M, false, B, C, E, K>::new_candidate(W, H, CODEC, optimized).unwrap();
    let mut s = Store::new_with_refresh(Identity { session: 1, transport: 1, geometry: 1 }, W, H, 64, 32, PIXEL_BUDGET, true).unwrap();
    s.begin().unwrap();
    s.write_rect(Rect { x: 0, y: 0, w: W, h: H }, &vec![0xff102030; W * H], W).unwrap();
    s.commit(true).unwrap();
    (d, s)
}

fn checksum(s: &Store) -> u64 {
    let mut pixels = vec![0u32; W * H];
    s.reader().acquire().unwrap().apply(None, 1, |r, p| {
        for y in 0..r.h {
            let at = (r.y + y) * W + r.x;
            pixels[at..at + r.w].copy_from_slice(&p[y * r.w..(y + 1) * r.w]);
        }
        Ok::<_, ()>(())
    }).unwrap();
    pixels.iter().fold(0xcbf29ce484222325u64, |v, &p| (v ^ u64::from(p)).wrapping_mul(0x100000001b3))
}

struct ResultRow {
    cpu: u128,
    wall: u128,
    p50: u128,
    p95: u128,
    p99: u128,
    crc: u64,
    decoded: u64,
    dct: u64,
    traffic: Traffic,
}

fn q(v: &[u128], p: usize) -> u128 {
    let mut s = v.to_vec();
    s.sort_unstable();
    s[(s.len() * p).div_ceil(100) - 1]
}

fn run<const M: u8, const B: bool, const C: bool, const E: bool, const K: bool>(
    optimized: bool, warm: usize, frames: &[Frame]) -> ResultRow {
    let (mut d, mut s) = init::<M, B, C, E, K>(optimized);
    for f in &frames[..warm] {
        s.begin().unwrap();
        d.decode(&f.p, f.r, &mut s).unwrap();
        s.commit(true).unwrap();
    }
    let stats = d.stats();
    let traffic = s.traffic();
    let mut tails = Vec::with_capacity(frames.len() - warm);
    let cpu = cpu_ns();
    let wall = Instant::now();
    for f in &frames[warm..] {
        let start = Instant::now();
        s.begin().unwrap();
        d.decode(&f.p, f.r, &mut s).unwrap();
        s.commit(true).unwrap();
        tails.push(start.elapsed().as_nanos());
    }
    let elapsed = wall.elapsed().as_nanos();
    let cpu = cpu_ns() - cpu;
    let after = d.stats();
    let t = s.traffic();
    ResultRow {
        cpu, wall: elapsed,
        p50: q(&tails, 50), p95: q(&tails, 95), p99: q(&tails, 99),
        crc: checksum(&s),
        decoded: after.decoded - stats.decoded,
        dct: after.dct - stats.dct,
        traffic: Traffic {
            cow_bytes: t.cow_bytes - traffic.cow_bytes,
            written_bytes: t.written_bytes - traffic.written_bytes,
            changed_tiles: t.changed_tiles - traffic.changed_tiles,
        },
    }
}

const ALL_SCENES: [&str; 5] = ["full-short", "full-long", "full-rice", "full-large-hd", "full-large-4k"];

fn main() {
    let args: Vec<_> = std::env::args().collect();
    match args.get(1).map(String::as_str) {
        Some("--verify" | "--verify-mixed") => {
            let mixed = ["mixed-group", "mixed-spread", "mixed-middle", "mixed-previous",
                "mixed-above", "mixed-solid", "mixed-frequent"];
            let base = if args[1] == "--verify" { &ALL_SCENES[..] } else { &[] };
            for &scene in base.iter().chain(&mixed) {
                let (warm, frames) = scene_frames(scene);
                let sample_n = (warm + 4).min(frames.len());
                let slice = &frames[..sample_n];
                let scalar = run::<DIRECT, false, false, false, false>(false, 0, slice);
                let tuned = run::<HASHED, true, true, true, true>(true, 0, slice);
                assert_eq!(scalar.crc, tuned.crc, "{scene}: pixel mismatch");
                assert_eq!(scalar.traffic.written_bytes, tuned.traffic.written_bytes, "{scene}: written_bytes mismatch");
                assert_eq!(scalar.traffic.changed_tiles, tuned.traffic.changed_tiles, "{scene}: changed_tiles mismatch");
                assert!(tuned.traffic.cow_bytes <= scalar.traffic.cow_bytes, "{scene}: cow_bytes regressed");
                if scene.starts_with("mixed-") {
                    assert!(tuned.traffic.cow_bytes <= 2 * 1024 * 1024 * sample_n as u64,
                        "{scene}: mixed Full exceeded 2 MiB COW per frame");
                }
                assert_eq!((scalar.decoded, scalar.dct), (tuned.decoded, tuned.dct), "{scene}: tile counts");
                println!("verify scene={scene} packets={sample_n} dct={} crc={:016x} PASS", tuned.dct, tuned.crc);
            }
        }
        Some("--production") => {
            let scene = args.get(2).expect("scene");
            let (warm, frames) = scene_frames(scene);
            let r = run::<HASHED, true, true, true, true>(true, warm, &frames);
            println!("{},{},{},{},{},{:016x},{},{},{},{},{}",
                r.cpu, r.wall, r.p50, r.p95, r.p99, r.crc,
                r.decoded, r.dct, r.traffic.written_bytes, r.traffic.cow_bytes, r.traffic.changed_tiles);
        }
        Some("--compare") | None => {
            let trials: usize = args.get(2).map_or("6", String::as_str).parse().unwrap();
            println!("scene,trial,entropy,packets,dct_tiles,cpu_ns,wall_ns,p50_ns,p95_ns,p99_ns,write_bytes,cow_bytes,crc,correct");
            for scene in ALL_SCENES {
                let (warm, frames) = scene_frames(scene);
                let packets = frames.len() - warm;
                let reference = run::<HASHED, true, true, false, true>(true, warm, &frames);
                let warm_cand = run::<HASHED, true, true, true, true>(true, warm, &frames);
                assert_eq!(reference.crc, warm_cand.crc, "{scene}: crc");
                assert_eq!(reference.traffic.written_bytes, warm_cand.traffic.written_bytes, "{scene}: written_bytes");
                assert_eq!(reference.traffic.changed_tiles, warm_cand.traffic.changed_tiles, "{scene}: changed_tiles");
                assert!(warm_cand.traffic.cow_bytes <= reference.traffic.cow_bytes, "{scene}: cow_bytes");
                let mut wall_ratios = Vec::with_capacity(trials);
                let mut p95_ratios = Vec::with_capacity(trials);
                let mut p99_ratios = Vec::with_capacity(trials);
                for trial in 1..=trials {
                    let mut pair = [None, None];
                    for entropy in [trial % 2 == 0, trial % 2 != 0] {
                        let r = if entropy {
                            run::<HASHED, true, true, true, true>(true, warm, &frames)
                        } else {
                            run::<HASHED, true, true, false, true>(true, warm, &frames)
                        };
                        assert_eq!(r.crc, reference.crc);
                        assert_eq!(r.traffic.written_bytes, reference.traffic.written_bytes);
                        assert_eq!(r.traffic.changed_tiles, reference.traffic.changed_tiles);
                        assert!(r.traffic.cow_bytes <= reference.traffic.cow_bytes);
                        assert_eq!((r.decoded, r.dct), (reference.decoded, reference.dct));
                        println!("{scene},{trial},{entropy},{packets},{},{},{},{},{},{},{},{},{:016x},PASS",
                            r.dct, r.cpu, r.wall, r.p50, r.p95, r.p99,
                            r.traffic.written_bytes, r.traffic.cow_bytes, r.crc);
                        pair[usize::from(entropy)] = Some(r);
                    }
                    let base = pair[0].as_ref().unwrap();
                    let cand = pair[1].as_ref().unwrap();
                    wall_ratios.push(cand.wall as f64 / base.wall as f64);
                    p95_ratios.push(cand.p95 as f64 / base.p95 as f64);
                    p99_ratios.push(cand.p99 as f64 / base.p99 as f64);
                }
                wall_ratios.sort_by(f64::total_cmp);
                p95_ratios.sort_by(f64::total_cmp);
                p99_ratios.sort_by(f64::total_cmp);
                let mid = trials / 2;
                eprintln!("SUMMARY {scene:14} wall_ratio={:.4} p95_ratio={:.4} p99_ratio={:.4}",
                    wall_ratios[mid], p95_ratios[mid], p99_ratios[mid]);
            }
        }
        _ => panic!("usage: --verify | --production <scene> | --compare [trials]"),
    }
}

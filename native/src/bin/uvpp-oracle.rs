//! Write deterministic native scalar reference vectors for the real GPU oracle.
use mvs_idct_prototype::mvs::decode_task::{DecodeTask, MAX_TASKS};
use mvs_idct_prototype::mvs::render::{Quant, CHROMA, LUMA};
use std::io::{self, Write};

fn main() -> io::Result<()> {
    let mut out = io::BufWriter::new(io::stdout().lock());
    let mut seed = 0xd8feaba9u32;
    let mut next = || {
        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        (seed >> 16) as i16
    };
    for round in 0..8 {
        let mut quant = Quant::default();
        let mut table = [2u8; 129];
        table[1..65].copy_from_slice(&LUMA);
        table[65..].copy_from_slice(&CHROMA);
        if round >= 4 {
            for b in &mut table[1..] { *b = next() as u8; }
        }
        assert!(quant.update(&table));
        out.write_all(&table[1..])?;
        let mut reference = [0u32; MAX_TASKS * 64];
        for i in 0..MAX_TASKS {
            let mut coeff = [0i16; 192];
            let extent = [1, 2, 16, 64][round % 4];
            for c in &mut coeff[..extent] {
                let v = next();
                *c = if round < 4 { v % 256 } else { v };
            }
            coeff[64] = next();
            coeff[128] = next();
            let task = DecodeTask { slot: (i/32) as u32, tile: (i%32) as u8,
                luma: coeff[..64].try_into().unwrap(), cb:coeff[64], cr:coeff[128] };
            let words = task.encode().unwrap();
            for word in words { out.write_all(&word.to_le_bytes())?; }
            let pixels = quant.render(&coeff, false);
            assert_eq!(task.render_cpu(&quant, extent), Some(pixels));
            for y in 0..8 {
                let start = words[0] as usize + y*64;
                reference[start..start+8].copy_from_slice(&pixels[y*8..y*8+8]);
            }
        }
        for word in reference { out.write_all(&word.to_le_bytes())?; }
    }
    out.flush()
}

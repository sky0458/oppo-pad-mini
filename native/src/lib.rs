/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from the repository's MvsIdct.java, itself adapted from
 * noVNC-ARD (ard/decoders/mvs-idct.js), commit
 * d699293635083c9e0c30c8f9480993865653772a.
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
#![deny(unsafe_op_in_unsafe_fn)]

pub mod pixels;
pub mod pixel_store;
pub mod mvs;
mod frame_ffi;
mod parallel;
#[cfg(target_arch = "aarch64")]
mod neon_idct;
#[cfg(target_arch = "x86_64")]
mod sse_idct;

/// Direct vectorized IDCT for callers that already excluded flat DC-only blocks.
#[inline]
pub(crate) fn idct_non_dc(block: &[i32; 64]) -> [i32; 64] {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on Android AArch64; Linux AArch64 checks the feature.
        if std::arch::is_aarch64_feature_detected!("neon") {
            return unsafe { neon_idct::idct(block) };
        }
    }
    #[cfg(target_arch = "x86_64")]
    {
        // SAFETY: runtime-checked SSE4.1 with scalar fallback.
        if std::arch::is_x86_feature_detected!("sse4.1") {
            return unsafe { sse_idct::idct(block) };
        }
    }
    idct(block)
}

/// Dense blocks use the vectorized integer transform; sparse DC stays scalar.
pub fn idct_optimized(block: &[i32; 64]) -> [i32; 64] {
    #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
    {
        if block[1..].iter().any(|&v| v != 0) {
            return idct_non_dc(block);
        }
    }
    idct(block)
}


use std::num::Wrapping as W;

#[inline(always)]
fn range_limit(value: i32) -> i32 {
    (((value << 22) >> 22) + 128).clamp(0, 255)
}

// Java int arithmetic wraps even in debug builds. Preserve that contract.
fn transform(input: [W<i32>; 8], shift: usize) -> [W<i32>; 8] {
    let [a, b, c, d, e, f, g, h] = input;
    let z1 = (c + g) * W(4433);
    let t2 = z1 - g * W(15137);
    let t3 = z1 + c * W(6270);
    let t0 = (a + e) << 13usize;
    let t1 = (a - e) << 13usize;
    let t10 = t0 + t3;
    let t13 = t0 - t3;
    let t11 = t1 + t2;
    let t12 = t1 - t2;

    let z1 = (h + b) * W(-7373);
    let z2 = (f + d) * W(-20995);
    let z5 = (h + d + f + b) * W(9633);
    let z3 = (h + d) * W(-16069) + z5;
    let z4 = (f + b) * W(-3196) + z5;
    let t0 = h * W(2446) + z1 + z3;
    let t1 = f * W(16819) + z2 + z4;
    let t2 = d * W(25172) + z2 + z3;
    let t3 = b * W(12299) + z1 + z4;
    let round = W(1 << (shift - 1));
    [t10 + t3, t11 + t2, t12 + t1, t13 + t0,
     t13 - t0, t12 - t1, t11 - t2, t10 - t3].map(|x| (x + round) >> shift)
}

/// Bit-exact scalar inverse transform for natural-order dequantized coefficients.
/// This is a CPU-kernel prototype, not a complete MVS state machine.
pub fn idct(block: &[i32; 64]) -> [i32; 64] {
    let mut workspace = [W(0); 64];
    for column in 0..8 {
        let values: [W<i32>; 8] = std::array::from_fn(|row| W(block[row * 8 + column]));
        let result = if values[1..].iter().all(|x| x.0 == 0) {
            [values[0] << 2usize; 8]
        } else {
            transform(values, 11)
        };
        for (row, value) in result.into_iter().enumerate() {
            workspace[row * 8 + column] = value;
        }
    }
    let mut output = [0; 64];
    for (row, values) in workspace.chunks_exact(8).enumerate() {
        let values: [W<i32>; 8] = values.try_into().expect("fixed row size");
        let result = if values[1..].iter().all(|x| x.0 == 0) {
            [((values[0] << 13usize) + W(1 << 17)) >> 18usize; 8]
        } else {
            transform(values, 18)
        };
        for (column, value) in result.into_iter().enumerate() {
            output[row * 8 + column] = range_limit(value.0);
        }
    }
    output
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zero_and_dc_blocks() {
        assert_eq!(idct(&[0; 64]), [128; 64]);
        let mut block = [0; 64];
        block[0] = 80;
        assert_eq!(idct(&block), [138; 64]);
        block[0] = -80;
        assert_eq!(idct(&block), [118; 64]);
        for dc in [0, 1, -1, 80, -80, 4096, -4096, i32::MAX, i32::MIN] {
            block[0] = dc;
            assert_eq!(idct_non_dc(&block), idct(&block), "dc={dc}");
        }
        for v in -2048..=2048 {
            let expected = match v & 1023 {
                x @ 0..=127 => x + 128,
                128..=511 => 255,
                512..=895 => 0,
                x => x - 896,
            };
            assert_eq!(range_limit(v), expected, "v={v}");
        }
    }

    #[test]
    fn extreme_coefficients_never_panic_or_emit_out_of_range_samples() {
        let block = std::array::from_fn(|i| if i % 2 == 0 { i32::MAX } else { i32::MIN });
        assert!(idct(&block).iter().all(|v| (0..=255).contains(v)));
    }
}

#[cfg(test)]
mod optimized_tests {
    use super::*;
    #[test]
    fn vector_path_matches_wrapping_reference() {
        let mut seed = 0x184u32;
        for i in 0..4096 {
            let mut block = [0i32;64];
            for (j, v) in block.iter_mut().enumerate() {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                if i % 4 == 0 && j != 0 || i % 4 == 1 && j % 8 > 1 { continue; }
                *v = if i % 4 == 2 { (seed % 8193) as i32 - 4096 } else { seed as i32 };
            }
            assert_eq!(idct_optimized(&block), idct(&block), "block {i}");
        }
    }
}

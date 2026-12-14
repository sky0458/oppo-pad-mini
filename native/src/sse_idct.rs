//! MPL-2.0: SSE4.1 vectorized derivative of MvsIdct.java and the scalar implementation.
//! Original Copyright (c) 2026 Peet, Inc.; modifications (c) 2026 oppo-pad-mini contributors.
use std::arch::x86_64::*;

#[target_feature(enable = "sse4.1")]
unsafe fn transform<const SHIFT: i32>(v: [__m128i; 8], round: __m128i) -> [__m128i; 8] {
    // SAFETY: caller establishes SSE4.1 availability; operations are register-only.
    unsafe {
        let [a, b, c, d, e, f, g, h] = v;
        let z1 = _mm_mullo_epi32(_mm_add_epi32(c, g), _mm_set1_epi32(4433));
        let t2 = _mm_sub_epi32(z1, _mm_mullo_epi32(g, _mm_set1_epi32(15137)));
        let t3 = _mm_add_epi32(z1, _mm_mullo_epi32(c, _mm_set1_epi32(6270)));
        let t0 = _mm_slli_epi32::<13>(_mm_add_epi32(a, e));
        let t1 = _mm_slli_epi32::<13>(_mm_sub_epi32(a, e));
        let t10 = _mm_add_epi32(t0, t3);
        let t13 = _mm_sub_epi32(t0, t3);
        let t11 = _mm_add_epi32(t1, t2);
        let t12 = _mm_sub_epi32(t1, t2);

        let z1 = _mm_mullo_epi32(_mm_add_epi32(h, b), _mm_set1_epi32(-7373));
        let z2 = _mm_mullo_epi32(_mm_add_epi32(f, d), _mm_set1_epi32(-20995));
        let hd = _mm_add_epi32(h, d);
        let fb = _mm_add_epi32(f, b);
        let z5 = _mm_mullo_epi32(_mm_add_epi32(hd, fb), _mm_set1_epi32(9633));
        let z3 = _mm_add_epi32(_mm_mullo_epi32(hd, _mm_set1_epi32(-16069)), z5);
        let z4 = _mm_add_epi32(_mm_mullo_epi32(fb, _mm_set1_epi32(-3196)), z5);
        let t0 = _mm_add_epi32(_mm_mullo_epi32(h, _mm_set1_epi32(2446)), _mm_add_epi32(z1, z3));
        let t1 = _mm_add_epi32(_mm_mullo_epi32(f, _mm_set1_epi32(16819)), _mm_add_epi32(z2, z4));
        let t2 = _mm_add_epi32(_mm_mullo_epi32(d, _mm_set1_epi32(25172)), _mm_add_epi32(z2, z3));
        let t3 = _mm_add_epi32(_mm_mullo_epi32(b, _mm_set1_epi32(12299)), _mm_add_epi32(z1, z4));
        [
            _mm_add_epi32(t10, t3), _mm_add_epi32(t11, t2), _mm_add_epi32(t12, t1), _mm_add_epi32(t13, t0),
            _mm_sub_epi32(t13, t0), _mm_sub_epi32(t12, t1), _mm_sub_epi32(t11, t2), _mm_sub_epi32(t10, t3),
        ]
        .map(|x| _mm_srai_epi32::<SHIFT>(_mm_add_epi32(x, round)))
    }
}

/// Transpose four rows into four columns in SSE registers.
#[target_feature(enable = "sse4.1")]
unsafe fn transpose4(v: [__m128i; 4]) -> [__m128i; 4] {
    // SAFETY: SSE4.1 availability is established by the caller; only register operations.
    unsafe {
        let [a, b, c, d] = v;
        let ab0 = _mm_unpacklo_epi32(a, b);
        let ab1 = _mm_unpackhi_epi32(a, b);
        let cd0 = _mm_unpacklo_epi32(c, d);
        let cd1 = _mm_unpackhi_epi32(c, d);
        [
            _mm_unpacklo_epi64(ab0, cd0),
            _mm_unpackhi_epi64(ab0, cd0),
            _mm_unpacklo_epi64(ab1, cd1),
            _mm_unpackhi_epi64(ab1, cd1),
        ]
    }
}

/// Bit-exact Java wrapping range-limit: clamp(sign_extend(value & 1023) + 128, 0, 255).
#[target_feature(enable = "sse4.1")]
unsafe fn range4(v: __m128i) -> __m128i {
    // SAFETY: SSE4.1 availability is established by the caller; register-only ops.
    unsafe {
        let signed = _mm_srai_epi32::<22>(_mm_slli_epi32::<22>(v));
        _mm_min_epi32(
            _mm_set1_epi32(255),
            _mm_max_epi32(_mm_setzero_si128(), _mm_add_epi32(signed, _mm_set1_epi32(128))),
        )
    }
}

#[target_feature(enable = "sse4.1")]
unsafe fn column_pass(v: [__m128i; 8]) -> [__m128i; 8] {
    // SAFETY: caller establishes SSE4.1 availability. Input is eight rows of four columns.
    unsafe {
        let ac = v[1..].iter().copied().fold(_mm_setzero_si128(), |a, b| _mm_or_si128(a, b));
        let dc = _mm_slli_epi32::<2>(v[0]);
        if _mm_testz_si128(ac, ac) != 0 {
            return [dc; 8];
        }
        let flat = _mm_cmpeq_epi32(ac, _mm_setzero_si128());
        transform::<11>(v, _mm_set1_epi32(1 << 10)).map(|x| _mm_blendv_epi8(x, dc, flat))
    }
}

#[target_feature(enable = "sse4.1")]
pub unsafe fn idct(block: &[i32; 64]) -> [i32; 64] {
    let mut out = [0i32; 64];
    // SAFETY: four-lane loads/stores at offsets 0,4,...,60 stay within 64-element arrays.
    unsafe {
        let left = column_pass(std::array::from_fn(|row| {
            _mm_loadu_si128(block.as_ptr().add(row * 8).cast::<__m128i>())
        }));
        let right = column_pass(std::array::from_fn(|row| {
            _mm_loadu_si128(block.as_ptr().add(row * 8 + 4).cast::<__m128i>())
        }));
        let round = _mm_set1_epi32(1 << 17);
        for row in [0, 4] {
            let [a, b, c, d] = transpose4([left[row], left[row + 1], left[row + 2], left[row + 3]]);
            let [e, f, g, h] = transpose4([right[row], right[row + 1], right[row + 2], right[row + 3]]);
            let result = transform::<18>([a, b, c, d, e, f, g, h], round).map(|x| range4(x));
            let lo = transpose4([result[0], result[1], result[2], result[3]]);
            let hi = transpose4([result[4], result[5], result[6], result[7]]);
            for i in 0..4 {
                let offset = (row + i) * 8;
                _mm_storeu_si128(out.as_mut_ptr().add(offset).cast::<__m128i>(), lo[i]);
                _mm_storeu_si128(out.as_mut_ptr().add(offset + 4).cast::<__m128i>(), hi[i]);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sse_idct_matches_scalar_for_dc_sparse_and_extreme_wrapping_blocks() {
        if !std::arch::is_x86_feature_detected!("sse4.1") {
            return;
        }
        for dc in [0, 1, -1, 80, -80, 4096, -4096, i32::MAX, i32::MIN] {
            let mut block = [0i32; 64];
            block[0] = dc;
            // SAFETY: SSE4.1 availability checked above.
            assert_eq!(unsafe { idct(&block) }, crate::idct(&block), "dc={dc}");
        }
        let mut seed = 0x51a7_29c3u32;
        for i in 0..2048 {
            let mut block = [0i32; 64];
            for (j, v) in block.iter_mut().enumerate() {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                if i % 4 == 0 && j >= 15 { continue; }
                if i % 4 == 1 && j % 8 > 2 { continue; }
                *v = if i % 4 == 2 { (seed % 8193) as i32 - 4096 } else { seed as i32 };
            }
            // SAFETY: SSE4.1 availability checked above.
            assert_eq!(unsafe { idct(&block) }, crate::idct(&block), "block={i}");
        }
    }
}

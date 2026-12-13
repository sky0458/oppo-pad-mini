//! MPL-2.0: vectorized derivative of MvsIdct.java and the scalar implementation.
//! Original Copyright (c) 2026 Peet, Inc.; modifications (c) 2026 oppo-pad-mini contributors.
use std::arch::aarch64::*;

#[target_feature(enable = "neon")]
unsafe fn transform(v: [int32x4_t; 8], shift: int32x4_t, round: int32x4_t) -> [int32x4_t; 8] {
    // SAFETY: caller establishes NEON availability; operations are register-only.
    unsafe {
    let [a,b,c,d,e,f,g,h] = v;
    let z1 = vmulq_n_s32(vaddq_s32(c,g),4433);
    let t2 = vsubq_s32(z1,vmulq_n_s32(g,15137));
    let t3 = vaddq_s32(z1,vmulq_n_s32(c,6270));
    let t0 = vshlq_n_s32::<13>(vaddq_s32(a,e));
    let t1 = vshlq_n_s32::<13>(vsubq_s32(a,e));
    let t10 = vaddq_s32(t0,t3);
    let t13 = vsubq_s32(t0,t3);
    let t11 = vaddq_s32(t1,t2);
    let t12 = vsubq_s32(t1,t2);
    let z1 = vmulq_n_s32(vaddq_s32(h,b),-7373);
    let z2 = vmulq_n_s32(vaddq_s32(f,d),-20995);
    let z5 = vmulq_n_s32(vaddq_s32(vaddq_s32(h,d),vaddq_s32(f,b)),9633);
    let z3 = vaddq_s32(vmulq_n_s32(vaddq_s32(h,d),-16069),z5);
    let z4 = vaddq_s32(vmulq_n_s32(vaddq_s32(f,b),-3196),z5);
    let t0 = vaddq_s32(vmulq_n_s32(h,2446),vaddq_s32(z1,z3));
    let t1 = vaddq_s32(vmulq_n_s32(f,16819),vaddq_s32(z2,z4));
    let t2 = vaddq_s32(vmulq_n_s32(d,25172),vaddq_s32(z2,z3));
    let t3 = vaddq_s32(vmulq_n_s32(b,12299),vaddq_s32(z1,z4));
    [vaddq_s32(t10,t3), vaddq_s32(t11,t2), vaddq_s32(t12,t1), vaddq_s32(t13,t0),
     vsubq_s32(t13,t0), vsubq_s32(t12,t1), vsubq_s32(t11,t2), vsubq_s32(t10,t3)]
        .map(|x| vshlq_s32(vaddq_s32(x,round),shift))
    }
}

/// Transpose four rows into four columns without spilling a scalar matrix.
#[target_feature(enable = "neon")]
unsafe fn transpose4(v: [int32x4_t;4]) -> [int32x4_t;4] {
    // SAFETY: NEON availability is established by the caller; only register operations.
    unsafe {
        let [a,b,c,d]=v;
        let ab0=vtrn1q_s32(a,b);
        let ab1=vtrn2q_s32(a,b);
        let cd0=vtrn1q_s32(c,d);
        let cd1=vtrn2q_s32(c,d);
        [
            vreinterpretq_s32_s64(vtrn1q_s64(vreinterpretq_s64_s32(ab0),vreinterpretq_s64_s32(cd0))),
            vreinterpretq_s32_s64(vtrn1q_s64(vreinterpretq_s64_s32(ab1),vreinterpretq_s64_s32(cd1))),
            vreinterpretq_s32_s64(vtrn2q_s64(vreinterpretq_s64_s32(ab0),vreinterpretq_s64_s32(cd0))),
            vreinterpretq_s32_s64(vtrn2q_s64(vreinterpretq_s64_s32(ab1),vreinterpretq_s64_s32(cd1))),
        ]
    }
}

/// The reference table is clamp(sign_extend(value & 1023) + 128, 0, 255).
/// Sign extension (not an ordinary signed clamp of the input) preserves the
/// Java wrapping range-limit contract for every possible i32 coefficient.
#[target_feature(enable = "neon")]
unsafe fn range4(v:int32x4_t)->int32x4_t {
    // SAFETY: NEON availability is established by the caller; all lanes use defined shifts.
    unsafe {
        let signed=vshrq_n_s32::<22>(vshlq_n_s32::<22>(v));
        vminq_s32(vdupq_n_s32(255),vmaxq_s32(vdupq_n_s32(0),vaddq_s32(signed,vdupq_n_s32(128))))
    }
}

#[target_feature(enable = "neon")]
unsafe fn column_pass(v:[int32x4_t;8])->[int32x4_t;8] {
    // SAFETY: caller establishes NEON availability. Input is eight rows of four columns.
    unsafe {
        let ac=v[1..].iter().copied().fold(vdupq_n_s32(0),|a,b|vorrq_s32(a,b));
        let dc=vshlq_n_s32::<2>(v[0]);
        // Horizontal detail may leave all vertical AC coefficients zero in
        // one four-column group. Unsigned reduction also catches i32::MIN.
        if vmaxvq_u32(vreinterpretq_u32_s32(ac))==0 { return [dc;8]; }
        let flat=vceqq_s32(ac,vdupq_n_s32(0));
        transform(v,vdupq_n_s32(-11),vdupq_n_s32(1<<10)).map(|x|vbslq_s32(flat,dc,x))
    }
}

/// Emit each range-limited eight-pixel row in two NEON registers, without
/// materializing an intermediate plane. The consumer is monomorphized.
#[inline]
#[target_feature(enable = "neon")]
pub(crate) unsafe fn idct_halves(halves:[[int32x4_t;8];2], mut emit:impl FnMut(usize,int32x4_t,int32x4_t)) {
    // SAFETY: caller establishes NEON availability and provides the left
    // and right four columns of the natural-order block.
    unsafe {
        let [left,right]=halves.map(|v|column_pass(v));
        for row in [0,4] {
            let [a,b,c,d]=transpose4([left[row],left[row+1],left[row+2],left[row+3]]);
            let [e,f,g,h]=transpose4([right[row],right[row+1],right[row+2],right[row+3]]);
            let result=transform([a,b,c,d,e,f,g,h],vdupq_n_s32(-18),vdupq_n_s32(1<<17)).map(|x|range4(x));
            let lo=transpose4([result[0],result[1],result[2],result[3]]);
            let hi=transpose4([result[4],result[5],result[6],result[7]]);
            for i in 0..4 {
                emit((row+i)*8,lo[i],hi[i]);
            }
        }
    }
}

#[target_feature(enable = "neon")]
pub unsafe fn idct(block: &[i32;64]) -> [i32;64] {
    let mut out=[0i32;64];
    // SAFETY: four-lane loads at offsets 0,4,...,60 stay within block.
    // idct_halves emits complete rows at 0,8,...,56.
    unsafe {
        let halves=std::array::from_fn(|side|std::array::from_fn(|row|
            vld1q_s32(block.as_ptr().add(row*8+side*4))));
        idct_halves(halves,|offset,lo,hi|{
            vst1q_s32(out.as_mut_ptr().add(offset),lo);
            vst1q_s32(out.as_mut_ptr().add(offset+4),hi);
        });
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn vertical_dc_groups_and_single_ac_lanes_match_wrapping_reference() {
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        let mut block=[0;64];
        block[..8].copy_from_slice(&[i32::MAX,-9,0,21,i32::MIN,-1,100,2]);
        assert_eq!(crate::idct_optimized(&block),crate::idct(&block));
        for index in 8..64 {
            for value in [1,-1,i32::MIN,i32::MAX,0x4000] {
                block[index]=value;
                assert_eq!(crate::idct_optimized(&block),crate::idct(&block),"lane {index} AC {value}");
            }
            block[index]=0;
        }
    }

    #[test]
    fn vector_range_and_transpose_match_scalar_for_every_residue() {
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        // SAFETY: complete four-element arrays and verified NEON support.
        unsafe {
            for base in [0i32,i32::MIN,i32::MAX-1023,-1024] {
                for i in (0..1024).step_by(4) {
                    let values=std::array::from_fn::<_,4,_>(|j|base.wrapping_add(i+j as i32));
                    let mut actual=[0;4];
                    vst1q_s32(actual.as_mut_ptr(),range4(vld1q_s32(values.as_ptr())));
                    assert_eq!(actual,values.map(crate::range_limit));
                }
            }
            let rows:[[i32;4];4]=std::array::from_fn(|r|std::array::from_fn(|c|(r*4+c) as i32));
            let vectors=rows.map(|r|vld1q_s32(r.as_ptr()));
            let columns=transpose4(vectors);
            for (c,v) in columns.into_iter().enumerate() {
                let mut actual=[0;4];vst1q_s32(actual.as_mut_ptr(),v);
                assert_eq!(actual,std::array::from_fn(|r|rows[r][c]));
            }
        }
    }
}

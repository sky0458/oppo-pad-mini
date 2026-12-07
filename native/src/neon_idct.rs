//! MPL-2.0: vectorized derivative of MvsIdct.java and the scalar implementation.
//! Original Copyright (c) 2026 Peet, Inc.; modifications (c) 2026 oppo-pad-mini contributors.
use std::arch::aarch64::*;
use crate::range_limit;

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

#[target_feature(enable = "neon")]
pub unsafe fn idct(block: &[i32;64]) -> [i32;64] {
    // SAFETY: 8x8 fixed arrays; groups of four lanes are fully in bounds.
    // All signed arithmetic uses the same wrapping behavior as Java int.
    unsafe {
        let mut ws = [0i32;64];
        for col in [0,4] {
            let v = std::array::from_fn(|r| vld1q_s32(block.as_ptr().add(r*8+col)));
            let ac = v[1..].iter().copied().fold(vdupq_n_s32(0), |a,b| vorrq_s32(a,b));
            let flat = vceqq_s32(ac,vdupq_n_s32(0));
            let dc = vshlq_n_s32::<2>(v[0]);
            // Preserve the scalar DC shortcut even on extreme overflowing inputs.
            let result = transform(v,vdupq_n_s32(-11),vdupq_n_s32(1<<10));
            for (r,x) in result.into_iter().enumerate() {
                vst1q_s32(ws.as_mut_ptr().add(r*8+col),vbslq_s32(flat,dc,x));
            }
        }
        let mut transposed = [0i32;64];
        for r in 0..8 {
            for c in 0..8 { transposed[c*8+r] = ws[r*8+c]; }
        }
        let mut out = [0i32;64];
        for row in [0,4] {
            let v = std::array::from_fn(|c| vld1q_s32(transposed.as_ptr().add(c*8+row)));
            let result = transform(v,vdupq_n_s32(-18),vdupq_n_s32(1<<17));
            for (c,x) in result.into_iter().enumerate() {
                let mut lanes = [0;4];
                vst1q_s32(lanes.as_mut_ptr(),x);
                for (i,value) in lanes.into_iter().enumerate() { out[(row+i)*8+c] = range_limit(value); }
            }
        }
        out
    }
}

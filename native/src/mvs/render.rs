/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-tables.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
//! Dequantization, integer IDCT and fixed-point YCbCr conversion.
use crate::{idct,idct_optimized,range_limit};

const ZIGZAG:[usize;64]=[0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63];
pub const LUMA:[u8;64]=[16, 11, 11, 14, 24, 22, 24, 33, 11, 12, 11, 11, 26, 18, 19, 23, 13, 13, 14, 24, 20, 21, 22, 28, 13, 17, 14, 21, 23, 25, 34, 34, 17, 22, 18, 25, 31, 32, 34, 44, 24, 20, 17, 27, 35, 40, 44, 54, 30, 35, 28, 30, 34, 44, 54, 64, 35, 30, 33, 38, 45, 55, 65, 75];
pub const CHROMA:[u8;64]=[19, 19, 24, 47, 76, 99, 99, 99, 19, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99, 47, 66, 99, 99, 99, 99, 99, 99, 76, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99];

#[derive(Clone)]
pub struct Quant {
    luma:[u8;64],
    chroma:[u8;64],
    generation:u32,
}
impl Default for Quant{
    fn default()->Self{Self{luma:LUMA,chroma:CHROMA,generation:1}}
}
impl Quant{
    pub fn generation(&self)->u32{self.generation}
    pub fn update(&mut self,packet:&[u8])->bool{
        if packet.len()!=129||packet[0]!=2{return false;}
        self.luma.copy_from_slice(&packet[1..65]);
        self.chroma.copy_from_slice(&packet[65..129]);
        self.generation=self.generation.wrapping_add(1).max(1);
        true
    }
    pub fn render(&self,coeff:&[i16;192],optimized:bool)->[u32;64]{
        let y=plane(&coeff[..64],&self.luma,optimized);
        let cb=plane(&coeff[64..128],&self.chroma,optimized);
        let cr=plane(&coeff[128..],&self.chroma,optimized);
        if let (Some(y),Some(cb),Some(cr))=(y.flat,cb.flat,cr.flat){
            return [argb(y,cb,cr);64];
        }
        #[cfg(target_arch="aarch64")]
        if optimized&&std::arch::is_aarch64_feature_detected!("neon"){
            // SAFETY: initialized fixed-size planes; NEON feature checked.
            return unsafe{color_neon(&y,&cb,&cr)};
        }
        std::array::from_fn(|i|argb(y.at(i),cb.at(i),cr.at(i)))
    }
}
struct Plane{flat:Option<i32>,values:[i32;64]}
impl Plane{
    fn at(&self,i:usize)->i32{self.flat.unwrap_or(self.values[i])}
    #[cfg(target_arch="aarch64")]
    fn materialize(&self)->[i32;64]{match self.flat{Some(v)=>[v;64],None=>self.values}}
}
fn plane(coeff:&[i16],quant:&[u8;64],optimized:bool)->Plane{
    let dc=i32::from(coeff[0])*i32::from(quant[0]);
    if coeff[1..].iter().all(|&v|v==0){
        // Match Java idctFlat including arithmetic wrapping and range-limit table.
        let sample=range_limit(dc.wrapping_add(4)>>3);
        return Plane{flat:Some(sample),values:[0;64]};
    }
    let mut dq=[0;64];
    for (i,&v) in coeff.iter().enumerate(){
        let n=ZIGZAG[i];
        dq[n]=i32::from(v)*i32::from(quant[n]);
    }
    Plane{flat:None,values:if optimized{idct_optimized(&dq)}else{idct(&dq)}}
}
#[inline]
pub fn argb(y:i32,cb:i32,cr:i32)->u32{
    let cb=cb-128;
    let cr=cr-128;
    let r=(y+((91881*cr+32768)>>16)).clamp(0,255) as u32;
    let g=(y+((-22554*cb+32768-46802*cr)>>16)).clamp(0,255) as u32;
    let b=(y+((116130*cb+32768)>>16)).clamp(0,255) as u32;
    0xff000000|r<<16|g<<8|b
}

#[cfg(target_arch="aarch64")]
#[target_feature(enable="neon")]
unsafe fn color_neon(y:&Plane,cb:&Plane,cr:&Plane)->[u32;64]{
    use std::arch::aarch64::*;
    // SAFETY: complete groups of four i32 lanes in fixed arrays; no aliasing.
    unsafe{
        let y=y.materialize();
        let cb=cb.materialize();
        let cr=cr.materialize();
        let mut out=[0u32;64];
        let zero=vdupq_n_s32(0);
        let max=vdupq_n_s32(255);
        let round=vdupq_n_s32(32768);
        let bias=vdupq_n_s32(128);
        let alpha=vdupq_n_u32(0xff000000);
        for i in (0..64).step_by(4){
            let y=vld1q_s32(y.as_ptr().add(i));
            let cb=vsubq_s32(vld1q_s32(cb.as_ptr().add(i)),bias);
            let cr=vsubq_s32(vld1q_s32(cr.as_ptr().add(i)),bias);
            let r=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(round,cr,91881)));
            let g=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(vmlaq_n_s32(round,cb,-22554),cr,-46802)));
            let b=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(round,cb,116130)));
            let clamp=|v|vreinterpretq_u32_s32(vminq_s32(max,vmaxq_s32(zero,v)));
            let packed=vorrq_u32(alpha,vorrq_u32(vshlq_n_u32::<16>(clamp(r)),
                vorrq_u32(vshlq_n_u32::<8>(clamp(g)),clamp(b))));
            vst1q_u32(out.as_mut_ptr().add(i),packed);
        }
        out
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn scalar_and_optimized_render_match(){
        let mut q=Quant::default();
        assert_eq!(q.render(&[0;192],true),[0xff808080;64]);
        let mut seed=7u32;
        for i in 0..2048{
            let mut coeff=[0;192];
            for (j,v) in coeff.iter_mut().enumerate(){
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                if i%4==0&&j%64!=0||i%4==1&&j%64>5{continue;}
                *v=seed as i16;
            }
            if i%32==0{
                let mut packet=[0u8;129];
                packet[0]=2;
                for (j,v) in packet[1..].iter_mut().enumerate(){*v=(seed as usize+j*73)as u8;}
                assert!(q.update(&packet));
            }
            assert_eq!(q.render(&coeff,false),q.render(&coeff,true));
        }
        assert!(!q.update(&[0;129]));
    }
}

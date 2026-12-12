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
    /// Cache entries contain 64 luma, 15 Cr and 20 Cb coefficients. All omitted
    /// coefficients are zero, so scan and dequantize only the stored prefix.
    pub fn render_packed(&self,entry:&[i8;99],optimized:bool)->[u32;64]{
        self.render_packed_with::<false>(entry,optimized)
    }

    pub(crate) fn render_packed_with<const COLOR:bool>(&self,entry:&[i8;99],optimized:bool)->[u32;64]{
        let y=plane_packed(&entry[..64],&self.luma,optimized);
        let cb=plane_packed(&entry[79..],&self.chroma,optimized);
        let cr=plane_packed(&entry[64..79],&self.chroma,optimized);
        finish_packed::<COLOR>(&y,&cb,&cr,optimized)
    }

    /// Only Full DCT uses chroma DC exclusively. The packet caller establishes
    /// that invariant via full_coeff; the public generic render remains reference.
    pub(crate) fn render_full_with<const COLOR:bool>(&self,coeff:&[i16;192],optimized:bool)->[u32;64]{
        debug_assert!(coeff[65..128].iter().chain(&coeff[129..]).all(|&v|v==0));
        let y=plane(&coeff[..64],&self.luma,optimized);
        let cb_dc=i32::from(coeff[64])*i32::from(self.chroma[0]);
        let cr_dc=i32::from(coeff[128])*i32::from(self.chroma[0]);
        if COLOR{
            // Full DCT has two scalar chroma samples, never spatial chroma
            // planes. Do not construct two zero-filled 64-lane Plane values
            // or rediscover their flatness in the generic packed renderer.
            let cb=flat_sample(cb_dc);
            let cr=flat_sample(cr_dc);
            if let Some(y)=y.flat{return [argb(y,cb,cr);64];}
            #[cfg(target_arch="aarch64")]
            if optimized&&std::arch::is_aarch64_feature_detected!("neon"){
                // SAFETY: checked NEON; non-flat luma is a complete plane.
                return unsafe{color_neon_flat_chroma(&y.values,cb,cr)};
            }
            return color_scalar_flat_chroma(&y.values,cb,cr);
        }
        let cb=flat(cb_dc);
        let cr=flat(cr_dc);
        finish_packed::<false>(&y,&cb,&cr,optimized)
    }

    /// The Partial decoder retains complete i16 coefficients, including
    /// chroma values outside the lossy cache representation. Prefixes omit
    /// only untouched zero AC values, not coefficients outside cache limits.
    pub(crate) fn render_partial_with<const COLOR:bool>(&self,coeff:&[i16;192],extent:[usize;3],optimized:bool)->[u32;64]{
        debug_assert!(extent.iter().all(|&n|(1..=64).contains(&n)));
        debug_assert!((0..3).all(|p|coeff[p*64+extent[p]..(p+1)*64].iter().all(|&v|v==0)));
        let y=plane(&coeff[..extent[0]],&self.luma,optimized);
        let cb=plane(&coeff[64..64+extent[1]],&self.chroma,optimized);
        let cr=plane(&coeff[128..128+extent[2]],&self.chroma,optimized);
        finish_packed::<COLOR>(&y,&cb,&cr,optimized)
    }

    pub(crate) fn render_with<const COLOR:bool>(&self,coeff:&[i16;192],optimized:bool)->[u32;64]{
        if !COLOR{return self.render(coeff,optimized);}
        let y=plane(&coeff[..64],&self.luma,optimized);
        let cb=plane(&coeff[64..128],&self.chroma,optimized);
        let cr=plane(&coeff[128..],&self.chroma,optimized);
        finish_packed::<COLOR>(&y,&cb,&cr,optimized)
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
fn flat_sample(dc:i32)->i32{
    range_limit(dc.wrapping_add(4)>>3)
}
#[inline]
fn flat(dc:i32)->Plane{
    Plane{flat:Some(flat_sample(dc)),values:[0;64]}
}

fn plane_packed(coeff:&[i8],quant:&[u8;64],optimized:bool)->Plane{
    let dc=i32::from(coeff[0])*i32::from(quant[0]);
    if coeff[1..].iter().all(|&v|v==0){return flat(dc);}
    let mut dq=[0;64];
    for (&v,&n) in coeff.iter().zip(&ZIGZAG){
        dq[n]=i32::from(v)*i32::from(quant[n]);
    }
    Plane{flat:None,values:if optimized{idct_optimized(&dq)}else{idct(&dq)}}
}

fn finish_packed<const COLOR:bool>(y:&Plane,cb:&Plane,cr:&Plane,optimized:bool)->[u32;64]{
    if let (Some(y),Some(cb),Some(cr))=(y.flat,cb.flat,cr.flat){
        return [argb(y,cb,cr);64];
    }
    #[cfg(target_arch="aarch64")]
    if optimized&&std::arch::is_aarch64_feature_detected!("neon"){
        // All-flat is handled above; both-flat chroma leaves non-flat luma.
        if COLOR{
            if let (Some(cb),Some(cr))=(cb.flat,cr.flat){
                // SAFETY: checked NEON feature and complete fixed-size luma.
                return unsafe{color_neon_flat_chroma(&y.values,cb,cr)};
            }
        }
        // SAFETY: same fixed arrays and checked feature as reference.
        return unsafe{color_neon(y,cb,cr)};
    }
    #[cfg(not(target_arch="aarch64"))]
    let _=optimized;
    if COLOR{return color_scalar(y,cb,cr);}
    std::array::from_fn(|i|argb(y.at(i),cb.at(i),cr.at(i)))
}

/// Match the NEON flat-chroma optimization in the scalar fallback. For
/// non-flat chroma select each plane once, outside the pixel loop. This
/// gives the compiler fixed contiguous arrays without per-pixel Option tests.
fn color_scalar(y:&Plane,cb:&Plane,cr:&Plane)->[u32;64]{
    if let (Some(cb),Some(cr))=(cb.flat,cr.flat){
        // All-flat is normally handled by finish_packed; retain exactness
        // even if this helper is called independently.
        if let Some(y)=y.flat{return [argb(y,cb,cr);64];}
        return color_scalar_flat_chroma(&y.values,cb,cr);
    }
    let yf;let cbf;let crf;
    let y=match y.flat{Some(v)=>{yf=[v;64];&yf},None=>&y.values};
    let cb=match cb.flat{Some(v)=>{cbf=[v;64];&cbf},None=>&cb.values};
    let cr=match cr.flat{Some(v)=>{crf=[v;64];&crf},None=>&cr.values};
    std::array::from_fn(|i|argb(y[i],cb[i],cr[i]))
}

#[inline]
fn color_scalar_flat_chroma(y:&[i32;64],cb:i32,cr:i32)->[u32;64]{
    let cb=cb-128;let cr=cr-128;
    let r=(91881*cr+32768)>>16;
    let g=(-22554*cb+32768-46802*cr)>>16;
    let b=(116130*cb+32768)>>16;
    y.map(|v|pack_offsets(v,r,g,b))
}

#[inline]
fn pack_offsets(y:i32,r:i32,g:i32,b:i32)->u32{
    0xff000000|((y+r).clamp(0,255) as u32)<<16
        |((y+g).clamp(0,255) as u32)<<8|(y+b).clamp(0,255) as u32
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

/// Full DCT and some partial/cache renders have one Cb and Cr sample per
/// tile. Hoist exact signed contributions once instead of materializing
/// chroma planes and repeating chroma multiplies per four pixels.
#[cfg(target_arch="aarch64")]
#[target_feature(enable="neon")]
unsafe fn color_neon_flat_chroma(y:&[i32;64],cb:i32,cr:i32)->[u32;64]{
    use std::arch::aarch64::*;
    // Plane values are range-limited 0..255. Products fit i32; preserve
    // exact signed rounding and final channel clamp from argb.
    let cb=cb-128;let cr=cr-128;
    unsafe{
        let r_offset=vdupq_n_s32((91881*cr+32768)>>16);
        let g_offset=vdupq_n_s32((-22554*cb+32768-46802*cr)>>16);
        let b_offset=vdupq_n_s32((116130*cb+32768)>>16);
        let zero=vdupq_n_s32(0);let max=vdupq_n_s32(255);
        let alpha=vdupq_n_u32(0xff000000);
        let mut out=[0u32;64];
        for i in (0..64).step_by(4){
            // SAFETY: complete four-lane groups in fixed arrays.
            let v=vld1q_s32(y.as_ptr().add(i));
            let clamp=|offset|vreinterpretq_u32_s32(vminq_s32(max,vmaxq_s32(zero,vaddq_s32(v,offset))));
            let packed=vorrq_u32(alpha,vorrq_u32(vshlq_n_u32::<16>(clamp(r_offset)),
                vorrq_u32(vshlq_n_u32::<8>(clamp(g_offset)),clamp(b_offset))));
            vst1q_u32(out.as_mut_ptr().add(i),packed);
        }
        out
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[cfg(target_arch="aarch64")]
    #[test]
    fn color_candidate_all_chroma_values_and_luma_clamp(){
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        // Exhaust all 256^3 valid YCbCr triples in four 64-lane batches.
        for cb in 0..=255{
            for cr in 0..=255{
                for base in [0,64,128,192]{
                    let y=std::array::from_fn(|i|base+i as i32);
                    let expected:[u32;64]=std::array::from_fn(|i|argb(y[i],cb,cr));
                    // SAFETY: NEON checked above, y is complete and in range.
                    let actual=unsafe{color_neon_flat_chroma(&y,cb,cr)};
                    assert_eq!(actual,expected);
                }
            }
        }
    }

    #[test]
    fn scalar_color_modes_exact_for_all_chroma_and_mixed_planes(){
        let y=Plane{flat:None,values:std::array::from_fn(|i|((i*73+19)&255) as i32)};
        for cb in 0..=255 {
            for cr in 0..=255 {
                let a=Plane{flat:Some(cb),values:[0;64]};
                let b=Plane{flat:Some(cr),values:[0;64]};
                assert_eq!(color_scalar(&y,&a,&b),std::array::from_fn(|i|argb(y.values[i],cb,cr)));
            }
        }
        for mask in 0..8 {
            let plane=|bit,offset|Plane{flat:if mask&bit!=0{Some(offset)}else{None},
                values:std::array::from_fn(|i|((i*31+offset as usize)&255) as i32)};
            let y=plane(1,17);let cb=plane(2,129);let cr=plane(4,239);
            assert_eq!(color_scalar(&y,&cb,&cr),std::array::from_fn(|i|argb(y.at(i),cb.at(i),cr.at(i))));
        }
    }

    #[test]
    fn color_candidate_render_modes_exact(){
        let mut q=Quant::default();let mut seed=0x7e58ac93u32;
        for i in 0..4096{
            let mut coeff=[0i16;192];
            for (j,v) in coeff.iter_mut().enumerate(){
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let plane=j/64;
                let flat=i&(1<<plane)!=0;
                if !flat||j%64==0{*v=seed as i16;}
            }
            if i%32==0{
                let mut p=[0u8;129];p[0]=2;
                for (j,v) in p[1..].iter_mut().enumerate(){*v=(seed as usize+j*37)as u8;}
                assert!(q.update(&p));
            }
            assert_eq!(q.render_with::<true>(&coeff,true),q.render(&coeff,false));
            coeff[65..128].fill(0);coeff[129..].fill(0);
            assert_eq!(q.render_full_with::<true>(&coeff,true),q.render(&coeff,false));
            assert_eq!(q.render_full_with::<true>(&coeff,false),q.render(&coeff,false));
            let mut entry=[0i8;99];
            for j in 0..64{entry[j]=coeff[j] as i8;}
            for j in 0..15{entry[64+j]=coeff[128+j] as i8;}
            for j in 0..20{entry[79+j]=coeff[64+j] as i8;}
            assert_eq!(q.render_packed_with::<true>(&entry,true),q.render_packed(&entry,false));
        }
    }

    #[test]
    fn compute_candidate_packed_and_full_exact(){
        let mut q=Quant::default();let mut seed=0x9e3779b9u32;
        for i in 0..8192{
            let mut entry=[0i8;99];
            for (j,v) in entry.iter_mut().enumerate(){
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let dc=j==0||j==64||j==79;
                if i%4==0&&!dc||i%4==1&&!dc&&j%7!=0{continue;}
                *v=(seed>>24) as i8;
            }
            if i%32==0{
                let mut p=[0u8;129];p[0]=2;
                for (j,v) in p[1..].iter_mut().enumerate(){*v=match i%128{0=>0,32=>255,_=>(seed as usize+j*73)as u8};}
                assert!(q.update(&p));
            }
            let mut coeff=[0i16;192];
            for j in 0..64{coeff[j]=i16::from(entry[j]);}
            for j in 0..15{coeff[128+j]=i16::from(entry[64+j]);}
            for j in 0..20{coeff[64+j]=i16::from(entry[79+j]);}
            let expected=q.render(&coeff,false);
            assert_eq!(q.render_packed(&entry,false),expected);
            assert_eq!(q.render_packed(&entry,true),expected);
            // Full DCT chroma DC can occupy the full signed i16 range.
            coeff[65..128].fill(0);coeff[129..].fill(0);
            coeff[64]=seed as i16;coeff[128]=(seed>>16)as i16;
            coeff[0]=(seed.rotate_left(11))as i16;
            assert_eq!(q.render_full_with::<false>(&coeff,true),q.render(&coeff,false));
        }
    }
    #[test]
    fn full_scalar_chroma_exact_for_short_long_and_extreme_quant(){
        let mut q=Quant::default();let mut seed=0x8963d41au32;
        for generation in 0..16{
            let mut packet=[0u8;129];packet[0]=2;
            for (i,v) in packet[1..].iter_mut().enumerate(){
                *v=match generation{0=>0,1=>255,_=>(i*37+generation*53) as u8};
            }
            assert!(q.update(&packet));
            for extent in 1..=64{
                for variant in 0..16{
                    let mut coeff=[0i16;192];
                    for v in &mut coeff[..extent]{
                        seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                        *v=seed as i16;
                    }
                    coeff[64]=match variant%4{0=>i16::MIN,1=>i16::MAX,_=>(seed>>16) as i16};
                    coeff[128]=match variant%4{0=>i16::MAX,1=>i16::MIN,_=>seed.rotate_left(13) as i16};
                    let expected=q.render(&coeff,false);
                    assert_eq!(q.render_full_with::<true>(&coeff,false),expected);
                    assert_eq!(q.render_full_with::<true>(&coeff,true),expected);
                }
            }
        }
    }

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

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
use crate::{idct,idct_non_dc,range_limit};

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
    pub(crate) fn packed_tables(&self, out:&mut [u32]) {
        for (i, table) in [&self.luma, &self.chroma].into_iter().enumerate() {
            for (j, bytes) in table.chunks_exact(4).enumerate() {
                out[i*16+j] = u32::from_le_bytes(bytes.try_into().unwrap());
            }
        }
    }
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
    #[cfg_attr(not(test), allow(dead_code))]
    pub(crate) fn render_full_with<const COLOR:bool>(&self,coeff:&[i16;192],optimized:bool)->[u32;64]{
        self.render_full_extent::<COLOR>(coeff,64,optimized)
    }

    pub(crate) fn render_full_extent<const COLOR:bool>(&self,coeff:&[i16;192],extent:usize,optimized:bool)->[u32;64]{
        debug_assert!((1..=64).contains(&extent));
        debug_assert!(coeff[extent..64].iter().all(|&v|v==0));
        debug_assert!(coeff[65..128].iter().chain(&coeff[129..]).all(|&v|v==0));
        #[cfg(target_arch="aarch64")]
        if COLOR&&optimized&&std::arch::is_aarch64_feature_detected!("neon"){
            // SAFETY: feature checked, Full DCT chroma AC is parser-proven zero.
            return unsafe{self.render_full_neon(coeff,extent)};
        }
        let y=plane(&coeff[..extent],&self.luma,optimized);
        let cb=flat(i32::from(coeff[64])*i32::from(self.chroma[0]));
        let cr=flat(i32::from(coeff[128])*i32::from(self.chroma[0]));
        finish_packed::<COLOR>(&y,&cb,&cr,optimized)
    }

    /// The full tile already guarantees DC-only chroma. Keep the IDCT rows
    /// in NEON registers until their final packed BGRA store.
    #[cfg(target_arch="aarch64")]
    #[target_feature(enable="neon")]
    unsafe fn render_full_neon(&self,coeff:&[i16;192],extent:usize)->[u32;64]{
        let cb=range_limit((i32::from(coeff[64])*i32::from(self.chroma[0])).wrapping_add(4)>>3);
        let cr=range_limit((i32::from(coeff[128])*i32::from(self.chroma[0])).wrapping_add(4)>>3);
        // Preserve the distinct scalar all-DC contract, including wrapping.
        if extent<=1 || (extent==64 && coeff[1..64].iter().all(|&v|v==0)){
            let dc=i32::from(coeff[0])*i32::from(self.luma[0]);
            return [argb(range_limit(dc.wrapping_add(4)>>3),cb,cr);64];
        }
        let mut out=[0u32;64];
        // SAFETY: NEON checked at dispatch, complete luma and quantization
        // tables. Each range-limited output row fits exactly in the tile.
        unsafe{
            let luma:&[i16;64]=(&coeff[..64]).try_into().unwrap();
            let halves=full_luma_neon(luma,&self.luma,extent);
            let chroma=FlatChromaNeon::new(cb,cr);
            crate::neon_idct::idct_halves(halves,|i,lo,hi|chroma.store(&mut out,i,lo,hi));
        }
        out.map(u32::from_le)
    }

    /// Direct Full DCT rendering into a caller-owned strided 2D block buffer
    /// (e.g. a 64x32 canonical block), avoiding intermediate `[u32; 64]` copies.
    #[inline]
    pub(crate) fn render_full_strided<const COLOR:bool>(
        &self, coeff:&[i16;64], cb_dc:i16, cr_dc:i16, extent:usize,
        optimized:bool, dst:&mut [u32], dst_offset:usize, dst_stride:usize
    ){
        debug_assert!((1..=64).contains(&extent));
        debug_assert!(coeff[extent..64].iter().all(|&v|v==0));
        debug_assert!(dst_offset+7*dst_stride+8<=dst.len());
        #[cfg(all(target_arch="aarch64",target_endian="little"))]
        if COLOR&&optimized&&std::arch::is_aarch64_feature_detected!("neon"){
            // SAFETY: feature checked and destination bounds validated.
            unsafe{self.render_full_neon_strided(coeff,cb_dc,cr_dc,extent,dst,dst_offset,dst_stride);}
            return;
        }
        let y=plane(&coeff[..extent],&self.luma,optimized);
        let cb=flat(i32::from(cb_dc)*i32::from(self.chroma[0]));
        let cr=flat(i32::from(cr_dc)*i32::from(self.chroma[0]));
        let tile=finish_packed::<COLOR>(&y,&cb,&cr,optimized);
        for r in 0..8 {
            let at=dst_offset+r*dst_stride;
            dst[at..at+8].copy_from_slice(&tile[r*8..r*8+8]);
        }
    }

    #[cfg(all(target_arch="aarch64",target_endian="little"))]
    #[target_feature(enable="neon")]
    unsafe fn render_full_neon_strided(
        &self, coeff:&[i16;64], cb_dc:i16, cr_dc:i16, extent:usize,
        dst:&mut [u32], dst_offset:usize, dst_stride:usize
    ){
        let cb=range_limit((i32::from(cb_dc)*i32::from(self.chroma[0])).wrapping_add(4)>>3);
        let cr=range_limit((i32::from(cr_dc)*i32::from(self.chroma[0])).wrapping_add(4)>>3);
        if extent<=1 || (extent==64 && coeff[1..64].iter().all(|&v|v==0)){
            let dc=i32::from(coeff[0])*i32::from(self.luma[0]);
            let pixel=argb(range_limit(dc.wrapping_add(4)>>3),cb,cr);
            for r in 0..8 {
                let at=dst_offset+r*dst_stride;
                dst[at..at+8].fill(pixel);
            }
            return;
        }
        // SAFETY: NEON checked at dispatch; every emitted row stays within dst.
        unsafe{
            let halves=full_luma_neon(coeff,&self.luma,extent);
            let chroma=FlatChromaNeon::new(cb,cr);
            crate::neon_idct::idct_halves(halves,|i,lo,hi|{
                chroma.store_row(dst,dst_offset+(i>>3)*dst_stride,lo,hi);
            });
        }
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
    Plane{flat:None,values:if optimized{idct_non_dc(&dq)}else{idct(&dq)}}
}
#[inline]
fn flat(dc:i32)->Plane{
    Plane{flat:Some(range_limit(dc.wrapping_add(4)>>3)),values:[0;64]}
}

fn plane_packed(coeff:&[i8],quant:&[u8;64],optimized:bool)->Plane{
    let dc=i32::from(coeff[0])*i32::from(quant[0]);
    if coeff[1..].iter().all(|&v|v==0){return flat(dc);}
    let mut dq=[0;64];
    for (&v,&n) in coeff.iter().zip(&ZIGZAG){
        dq[n]=i32::from(v)*i32::from(quant[n]);
    }
    Plane{flat:None,values:if optimized{idct_non_dc(&dq)}else{idct(&dq)}}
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
        let cb=cb-128;let cr=cr-128;
        let r=(91881*cr+32768)>>16;
        let g=(-22554*cb+32768-46802*cr)>>16;
        let b=(116130*cb+32768)>>16;
        // All-flat is normally handled by finish_packed; retain exactness
        // even if this helper is called independently.
        if let Some(y)=y.flat{return [pack_offsets(y,r,g,b);64];}
        return y.values.map(|v|pack_offsets(v,r,g,b));
    }
    let yf;let cbf;let crf;
    let y=match y.flat{Some(v)=>{yf=[v;64];&yf},None=>&y.values};
    let cb=match cb.flat{Some(v)=>{cbf=[v;64];&cbf},None=>&cb.values};
    let cr=match cr.flat{Some(v)=>{crf=[v;64];&crf},None=>&cr.values};
    std::array::from_fn(|i|argb(y[i],cb[i],cr[i]))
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
    // SAFETY: NEON feature checked by caller, complete four-lane loads
    // and eight-pixel stores in distinct fixed-size arrays.
    unsafe{
        let y=y.materialize();
        let cb=cb.materialize();
        let cr=cr.materialize();
        debug_assert!(y.iter().chain(&cb).chain(&cr).all(|v|(0..=255).contains(v)));
        let mut out=[0u32;64];
        let round=vdupq_n_s32(32768);
        let bias=vdupq_n_s32(128);
        let alpha=vdup_n_u8(255);
        // Keep the existing signed fixed-point products and arithmetic shifts.
        // Each result is within -256..511 before channel clamping.
        let channels=|i:usize|{
            let y=vld1q_s32(y.as_ptr().add(i));
            let cb=vsubq_s32(vld1q_s32(cb.as_ptr().add(i)),bias);
            let cr=vsubq_s32(vld1q_s32(cr.as_ptr().add(i)),bias);
            let r=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(round,cr,91881)));
            let g=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(vmlaq_n_s32(round,cb,-22554),cr,-46802)));
            let b=vaddq_s32(y,vshrq_n_s32::<16>(vmlaq_n_s32(round,cb,116130)));
            (r,g,b)
        };
        let saturate8=|lo,hi|vqmovun_s16(vcombine_s16(vmovn_s32(lo),vmovn_s32(hi)));
        for i in (0..64).step_by(8){
            let (r0,g0,b0)=channels(i);
            let (r1,g1,b1)=channels(i+4);
            let r=saturate8(r0,r1);
            let g=saturate8(g0,g1);
            let b=saturate8(b0,b1);
            vst4_u8(out.as_mut_ptr().add(i).cast::<u8>(),uint8x8x4_t(b,g,r,alpha));
        }
        // BGRA bytes form the native ARGB u32 value on little-endian Android.
        out.map(u32::from_le)
    }
}

/// Shared flat-chroma offsets and eight-pixel BGRA store for materialized
/// and fused IDCT rows. Values are range-limited to 0..255 before packing.
#[cfg(target_arch="aarch64")]
struct FlatChromaNeon {
    r:std::arch::aarch64::int16x8_t,
    g:std::arch::aarch64::int16x8_t,
    b:std::arch::aarch64::int16x8_t,
    alpha:std::arch::aarch64::uint8x8_t,
}

#[cfg(target_arch="aarch64")]
impl FlatChromaNeon{
    #[inline]
    #[target_feature(enable="neon")]
    unsafe fn new(cb:i32,cr:i32)->Self{
        use std::arch::aarch64::*;
        debug_assert!((0..=255).contains(&cb)&&(0..=255).contains(&cr));
        let cb=cb-128;let cr=cr-128;
        // SAFETY: feature checked by caller; bounded signed chroma offsets.
        unsafe{
            Self{
                r:vdupq_n_s16(((91881*cr+32768)>>16) as i16),
                g:vdupq_n_s16(((-22554*cb+32768-46802*cr)>>16) as i16),
                b:vdupq_n_s16(((116130*cb+32768)>>16) as i16),
                alpha:vdup_n_u8(255),
            }
        }
    }

    #[inline]
    #[target_feature(enable="neon")]
    unsafe fn store(&self,out:&mut [u32;64],offset:usize,
                    lo:std::arch::aarch64::int32x4_t,hi:std::arch::aarch64::int32x4_t){
        use std::arch::aarch64::*;
        // Both callers emit complete range-limited rows at 0,8,...,56.
        // Chroma contributions fit i16, so final unsigned saturation is exact.
        debug_assert!(offset<=56&&offset%8==0);
        // SAFETY: caller establishes NEON and a complete row within out.
        unsafe{
            let luma=vcombine_s16(vmovn_s32(lo),vmovn_s32(hi));
            let r=vqmovun_s16(vaddq_s16(luma,self.r));
            let g=vqmovun_s16(vaddq_s16(luma,self.g));
            let b=vqmovun_s16(vaddq_s16(luma,self.b));
            vst4_u8(out.as_mut_ptr().add(offset).cast::<u8>(),uint8x8x4_t(b,g,r,self.alpha));
        }
    }

    #[inline]
    #[target_feature(enable="neon")]
    unsafe fn store_row(&self,out:&mut [u32],offset:usize,
                        lo:std::arch::aarch64::int32x4_t,hi:std::arch::aarch64::int32x4_t){
        use std::arch::aarch64::*;
        debug_assert!(offset+8<=out.len());
        // SAFETY: caller establishes NEON and at least 8 writable u32s at offset.
        unsafe{
            let luma=vcombine_s16(vmovn_s32(lo),vmovn_s32(hi));
            let r=vqmovun_s16(vaddq_s16(luma,self.r));
            let g=vqmovun_s16(vaddq_s16(luma,self.g));
            let b=vqmovun_s16(vaddq_s16(luma,self.b));
            vst4_u8(out.as_mut_ptr().add(offset).cast::<u8>(),uint8x8x4_t(b,g,r,self.alpha));
        }
    }
}

/// Full DCT and some partial/cache renders have one Cb and Cr sample per tile.
#[cfg(target_arch="aarch64")]
#[target_feature(enable="neon")]
unsafe fn color_neon_flat_chroma(y:&[i32;64],cb:i32,cr:i32)->[u32;64]{
    use std::arch::aarch64::*;
    debug_assert!(y.iter().all(|v|(0..=255).contains(v)));
    let mut out=[0u32;64];
    // SAFETY: NEON checked by caller; every load and store is a complete row.
    unsafe{
        let chroma=FlatChromaNeon::new(cb,cr);
        for i in (0..64).step_by(8){
            chroma.store(&mut out,i,vld1q_s32(y.as_ptr().add(i)),vld1q_s32(y.as_ptr().add(i+4)));
        }
    }
    out.map(u32::from_le)
}

/// Invert the wire order at compile time. Keep both bytes of each signed
/// coefficient together, with the same byte order as the input.
#[cfg(target_arch="aarch64")]
const FULL_LUMA_INDEX:[[u8;16];8]={
    let mut index=[[0;16];8];
    let mut i=0;
    while i<64{
        let n=ZIGZAG[i];
        index[n/8][2*(n%8)]=(2*i) as u8;
        index[n/8][2*(n%8)+1]=(2*i+1) as u8;
        i+=1;
    }
    index
};

#[cfg(target_arch="aarch64")]
#[inline]
#[target_feature(enable="neon")]
unsafe fn full_luma_neon(coeff:&[i16;64],quant:&[u8;64],extent:usize)
    ->[[std::arch::aarch64::int32x4_t;8];2]{
    use std::arch::aarch64::*;
    // SAFETY: NEON checked at dispatch. Each table spans 32 of the 64 luma
    // coefficients. Rows read exactly 16 index bytes and eight quantizers.
    unsafe{
        let p=coeff.as_ptr().cast::<u8>();
        let first=uint8x16x4_t(vld1q_u8(p),vld1q_u8(p.add(16)),
                              vld1q_u8(p.add(32)),vld1q_u8(p.add(48)));
        let mut halves=[[vdupq_n_s32(0);8];2];
        if extent<=32 {
            // coeff[32..64] are zero; out-of-range TBL indices yield zero.
            for (row,indices) in FULL_LUMA_INDEX.iter().enumerate(){
                let index=vld1q_u8(indices.as_ptr());
                let values=vreinterpretq_s16_u8(vqtbl4q_u8(first,index));
                let q=vreinterpretq_s16_u16(vmovl_u8(vld1_u8(quant.as_ptr().add(8*row))));
                halves[0][row]=vmull_s16(vget_low_s16(values),vget_low_s16(q));
                halves[1][row]=vmull_high_s16(values,q);
            }
            return halves;
        }
        let last=uint8x16x4_t(vld1q_u8(p.add(64)),vld1q_u8(p.add(80)),
                             vld1q_u8(p.add(96)),vld1q_u8(p.add(112)));
        for (row,indices) in FULL_LUMA_INDEX.iter().enumerate(){
            let index=vld1q_u8(indices.as_ptr());
            // TBX preserves the first lookup where index-64 wraps above 63.
            let lo=vqtbl4q_u8(first,index);
            let values=vreinterpretq_s16_u8(vqtbx4q_u8(lo,last,vsubq_u8(index,vdupq_n_u8(64))));
            let q=vreinterpretq_s16_u16(vmovl_u8(vld1_u8(quant.as_ptr().add(8*row))));
            halves[0][row]=vmull_s16(vget_low_s16(values),vget_low_s16(q));
            halves[1][row]=vmull_high_s16(values,q);
        }
        halves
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

    #[cfg(target_arch="aarch64")]
    #[test]
    fn general_neon_color_matches_all_ycbcr_triples(){
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        // For each Y lane, offset permutations span every possible Cb/Cr
        // pair while also exercising distinct neighboring chroma samples.
        for base in [0,64,128,192]{
            let y=Plane{flat:None,values:std::array::from_fn(|i|base+i as i32)};
            for cb0 in 0..=255{
                let cb=Plane{flat:None,values:std::array::from_fn(|i|(cb0+73*i as i32)&255)};
                for cr0 in 0..=255{
                    let cr=Plane{flat:None,values:std::array::from_fn(|i|(cr0+151*i as i32)&255)};
                    let expected:[u32;64]=std::array::from_fn(|i|argb(y.at(i),cb.at(i),cr.at(i)));
                    // SAFETY: feature checked; every lane is in range.
                    assert_eq!(unsafe{color_neon(&y,&cb,&cr)},expected);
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
    #[cfg(target_arch="aarch64")]
    #[test]
    fn color_candidate_full_luma_matches_before_idct_and_clamping(){
        use std::arch::aarch64::*;
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        // Final pixel saturation can hide a misordered byte or a narrow
        // product. Exercise every i16 bit pattern and rotate the quantizers.
        for batch in 0..1024{
            let mut coeff=[i16::MIN;192];
            for (i,v) in coeff[..64].iter_mut().enumerate(){
                *v=((batch*64+i) as i16).wrapping_mul(1973);
            }
            let quant=std::array::from_fn(|i|(batch+73*i) as u8);
            let mut expected=[0i32;64];
            for (i,&n) in ZIGZAG.iter().enumerate(){
                expected[n]=i32::from(coeff[i])*i32::from(quant[n]);
            }
            let mut actual=[0i32;64];
            // SAFETY: feature checked and each store writes four lanes
            // within the corresponding eight-element row.
            let luma:&[i16;64]=(&coeff[..64]).try_into().unwrap();
            unsafe{
                for (side,rows) in full_luma_neon(luma,&quant,64).into_iter().enumerate(){
                    for (row,v) in rows.into_iter().enumerate(){
                        vst1q_s32(actual.as_mut_ptr().add(8*row+4*side),v);
                    }
                }
            }
            assert_eq!(actual,expected,"batch {batch}");
            // Also verify the <=32 extent fast path when coeff[32..64] are zero.
            coeff[32..64].fill(0);
            expected.fill(0);
            for (i,&n) in ZIGZAG[..32].iter().enumerate(){
                expected[n]=i32::from(coeff[i])*i32::from(quant[n]);
            }
            let luma:&[i16;64]=(&coeff[..64]).try_into().unwrap();
            unsafe{
                for (side,rows) in full_luma_neon(luma,&quant,32).into_iter().enumerate(){
                    for (row,v) in rows.into_iter().enumerate(){
                        vst1q_s32(actual.as_mut_ptr().add(8*row+4*side),v);
                    }
                }
            }
            assert_eq!(actual,expected,"batch {batch} extent<=32");
        }
    }

    #[cfg(target_arch="aarch64")]
    #[test]
    fn fused_full_rows_match_reference_for_every_ac_position_and_quant_extreme(){
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        let mut q=Quant::default();
        for quant in [0,1,16,255]{
            let mut packet=[quant;129];packet[0]=2;
            assert!(q.update(&packet));
            for dc in [i16::MIN,-1,0,1,i16::MAX]{
                let mut coeff=[0i16;192];
                coeff[0]=dc;coeff[64]=dc.wrapping_neg();coeff[128]=dc;
                assert_eq!(q.render_full_extent::<true>(&coeff,1,true),q.render(&coeff,false));
                for j in 1..64{
                    for value in [i16::MIN,-1,1,i16::MAX]{
                        coeff[j]=value;
                        assert_eq!(q.render_full_extent::<true>(&coeff,j+1,true),q.render(&coeff,false),
                            "quant {quant} dc {dc} ac {j} value {value}");
                        assert_eq!(q.render_full_with::<true>(&coeff,true),q.render(&coeff,false),
                            "quant {quant} dc {dc} ac {j} value {value} full");
                    }
                    coeff[j]=0;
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

    #[test]
    fn strided_full_render_matches_reference_across_extents_and_positions(){
        let q=Quant::default();
        let mut block=[0xdead_beefu32;2048];
        for (idx,&extent) in [1usize,2,10,11,32,33,64].iter().enumerate(){
            let mut coeff192=[0i16;192];
            coeff192[0]=(idx as i16)*31-70;
            coeff192[64]=(idx as i16)*7-20;
            coeff192[128]=15-(idx as i16)*9;
            for k in 1..extent{
                coeff192[k]=if k%3==0 {((k*17) as i16)-100} else {(k*5) as i16};
            }
            let expected=q.render(&coeff192,false);
            let luma:[i16;64]=coeff192[..64].try_into().unwrap();
            let bx=idx%8;let by=idx%4;
            let offset=by*512+bx*8;
            q.render_full_strided::<true>(&luma,coeff192[64],coeff192[128],extent,true,&mut block,offset,64);
            for r in 0..8{
                assert_eq!(&block[offset+r*64..offset+r*64+8],&expected[r*8..r*8+8],
                    "extent={extent} row={r}");
            }
        }
    }
}

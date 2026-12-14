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
//! Rice and canonical JPEG K.5 AC decoding, matching Java wrap and run-limit semantics.
use super::bits::{Bits,Error};

const COUNTS:[u8;16]=[0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125];
const VALUES:[u8;162]=[0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07, 0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08, 0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0, 0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8, 0xF9, 0xFA];

const fn lookup()->[u16;256]{
    let mut table=[0;256];
    let mut code=0usize;
    let mut index=0;
    let mut len=1;
    while len<=16{
        let mut n=0;
        while n<COUNTS[len-1] as usize{
            if len<=8{
                let base=(code+n)<<(8-len);
                let mut i=0;
                while i<1<<(8-len){
                    table[base+i]=((len as u16)<<8)|VALUES[index+n] as u16;
                    i+=1;
                }
            }
            n+=1;
        }
        index+=n;
        code=(code+n)<<1;
        len+=1;
    }
    table
}
const LOOKUP:[u16;256]=lookup();

// All canonical codes longer than 8 bits start with 0xfb..=0xff.
// Bounded 5 * 256 * 2 = 2560 bytes of immutable binary data; no heap.
const fn long_lookup()->[u16;1280]{
    let mut table=[0;1280];let mut code=0usize;let mut index=0;let mut len=1;
    while len<=16{
        let mut n=0;
        while n<COUNTS[len-1] as usize{
            if len>8{
                let base=((code+n)<<(16-len))-0xfb00;
                let mut i=0;
                while i<1<<(16-len){
                    table[base+i]=((len as u16)<<8)|VALUES[index+n] as u16;i+=1;
                }
            }
            n+=1;
        }
        index+=n;code=(code+n)<<1;len+=1;
    }
    table
}
static LONG_LOOKUP:[u16;1280]=long_lookup();

#[inline]
pub fn symbol_fast(bs:&mut Bits<'_>)->Result<u8,Error>{
    if let Ok(prefix)=bs.peek(8){
        let hit=LOOKUP[prefix as usize];
        if hit!=0{bs.consume_buffered(u32::from(hit>>8))?;return Ok(hit as u8);}
        if prefix>=0xfb{
            if let Ok(word)=bs.peek(16){
                let hit=LONG_LOOKUP[word as usize-0xfb00];
                if hit!=0{bs.consume_buffered(u32::from(hit>>8))?;return Ok(hit as u8);}
            }
        }
    }
    // A failed peek consumes no bits. Preserve canonical error/consumption
    // behavior on truncated and invalid prefixes.
    symbol(bs)
}

pub fn symbol(bs:&mut Bits<'_>)->Result<u8,Error>{
    if bs.remaining()>=8{
        let hit=LOOKUP[bs.peek(8)? as usize];
        if hit!=0{
            bs.read(u32::from(hit>>8))?;
            return Ok(hit as u8);
        }
    }
    // Long codes and short final slices: canonical fallback consumes exact bits.
    let mut code=0usize;
    let mut first=0usize;
    let mut index=0usize;
    for count in COUNTS{
        code=(code<<1)|bs.bit()? as usize;
        let n=usize::from(count);
        if code>=first && code-first<n{return Ok(VALUES[index+code-first]);}
        index+=n;
        first=(first+n)<<1;
    }
    Err(Error::InvalidCode)
}

pub fn huffman_ac(bs:&mut Bits<'_>,coeff:&mut[i16;64],limit:usize)->Result<(),Error>{
    huffman_ac_with::<false>(bs,coeff,limit)
}
pub(crate) fn huffman_ac_with<const FAST:bool>(bs:&mut Bits<'_>,coeff:&mut[i16;64],limit:usize)->Result<(),Error>{
    huffman_ac_inner::<FAST,false>(bs,coeff,limit).map(|_|())
}
/// Exact written prefix (including DC) for a freshly zeroed AC plane.
/// Runs may cross the nominal limit; preserve the original clamped index.
pub(crate) fn huffman_ac_extent<const FAST:bool>(bs:&mut Bits<'_>,coeff:&mut[i16;64],limit:usize)->Result<usize,Error>{
    huffman_ac_inner::<FAST,true>(bs,coeff,limit)
}
#[inline]
fn huffman_ac_inner<const FAST:bool,const TRACK:bool>(bs:&mut Bits<'_>,coeff:&mut[i16;64],limit:usize)->Result<usize,Error>{
    let mut k=0;
    let mut extent=1;
    while k<limit.min(64){
        let sym=if FAST{symbol_fast(bs)?}else{symbol(bs)?};
        let run=usize::from(sym>>4);
        let n=u32::from(sym&15);
        if n==0{
            if run!=15{break;}
            k+=16;
            continue;
        }
        k+=run;
        let raw=bs.read(n)? as i32;
        let value=if raw<1<<(n-1){raw-(1<<n)+1}else{raw};
        let pos=(k+1).min(63);
        coeff[pos]=value as i16;
        if TRACK{extent=pos+1;}
        k+=1;
    }
    Ok(extent)
}

fn signed(bs:&mut Bits<'_>,mag:i32)->Result<i32,Error>{
    Ok(if bs.bit()?!=0{-mag}else{mag})
}
pub fn dc(bs:&mut Bits<'_>)->Result<i32,Error>{
    let n=bs.unary_ones(8200)? as i32;
    let mag=match n{
        0=>{if bs.bit()?==0{return Ok(0);}1},
        1=>2+bs.read(1)? as i32,
        2=>4+bs.read(2)? as i32,
        _=>(n<<3|bs.read(3)? as i32)-16,
    };
    signed(bs,mag)
}
pub fn ac_rice(bs:&mut Bits<'_>,near:bool)->Result<i32,Error>{
    let n=bs.unary_ones(8200)? as i32;
    let mag=if near{
        if n<=3{2+(n<<2)+bs.read(2)? as i32}
        else{18+((n-4)<<3)+bs.read(3)? as i32}
    }else{
        match n{
            0=>2+bs.read(1)? as i32,
            1=>4+bs.read(2)? as i32,
            _=>(n<<3|bs.read(3)? as i32)-8,
        }
    };
    signed(bs,mag)
}
pub fn quant_step(pos:usize,threshold:usize)->i32{
    if threshold>14{
        if pos<=5||pos<threshold{2}else{8}
    }else if pos<threshold{8}else{16}
}
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Ac{Value(i32),End,Skip(usize)}
pub fn ac(bs:&mut Bits<'_>,pos:usize,threshold:usize)->Result<Ac,Error>{
    if bs.bit()?!=0{return Ok(Ac::Value(ac_rice(bs,pos<=5)?*quant_step(pos,threshold)));}
    let prefix=bs.read(2)?;
    ac_short(bs,prefix,pos,threshold)
}
#[inline]
fn ac_short(bs:&mut Bits<'_>,prefix:u32,pos:usize,threshold:usize)->Result<Ac,Error>{
    Ok(match prefix{
        0=>Ac::Value(0),
        1=>{
            if bs.bit()?==0{Ac::End}else{
                let ext=bs.read(2)? as usize;
                if ext<3{Ac::Skip(ext+3)}else{
                    let mut run=6;
                    loop{
                        let chunk=bs.read(3)? as usize;
                        run+=chunk;
                        if chunk<7||run+pos>=64{break;}
                    }
                    Ac::Skip(run)
                }
            }
        },
        2=>Ac::Value(quant_step(pos,threshold)),
        _=>Ac::Value(-quant_step(pos,threshold)),
    })
}

/// Eight-bit DC Rice table covering |dc| <= 15 (n <= 3). A zero bit length
/// hands larger values and short buffer tails to the buffered/reference path.
#[derive(Clone,Copy)]
#[repr(C)]
struct DcEntry { bits:u8, value:i8 }

const fn dc_table()->[DcEntry;256] {
    let mut table=[DcEntry{bits:0,value:0};256];
    let mut word=0usize;
    while word<256 {
        let (bits,value)=if (word&0xc0)==0 {
            (2,0)
        } else if (word&0xc0)==0x40 {
            (3,if (word&0x20)!=0{-1}else{1})
        } else if (word&0xc0)==0x80 {
            let mag=2+((word>>5)&1) as i8;
            (4,if (word&0x10)!=0{-mag}else{mag})
        } else if (word&0xe0)==0xc0 {
            let mag=4+((word>>3)&3) as i8;
            (6,if (word&0x04)!=0{-mag}else{mag})
        } else if (word&0xf0)==0xe0 {
            let mag=8+((word>>1)&7) as i8;
            (8,if (word&0x01)!=0{-mag}else{mag})
        } else {
            (0,0)
        };
        table[word]=DcEntry{bits,value};
        word+=1;
    }
    table
}
const DC_TABLE:[DcEntry;256]=dc_table();

#[inline]
pub(crate) fn dc_fast(bs:&mut Bits<'_>)->Result<i32,Error>{
    if bs.ensure_buffered(8) {
        let word=bs.word();
        let hit=DC_TABLE[(word>>56) as usize];
        if hit.bits!=0 {
            bs.drop_buffered(u32::from(hit.bits));
            return Ok(i32::from(hit.value));
        }
        if bs.ensure_buffered(16) {
            let word=bs.word();
            let n=word.leading_ones();
            if n<=11 {
                let extra=((word>>(60-n))&7) as i32;
                let sign=((word>>(59-n))&1) as i32;
                let mag=((n as i32)<<3|extra)-16;
                bs.drop_buffered(n+5);
                return Ok(if sign!=0{-mag}else{mag});
            }
        }
    }
    dc(bs)
}

/// Compact 256-entry table for 9-bit Full AC prefixes whose leading bit is 0
/// (1 KiB). Prefixes starting with 1 enter the buffered Rice path directly.
/// meta: bits 0..4 = bits consumed (0 = long skip fallback),
///       bits 4..7 = position advance (0..=6), bit 7 = EOB after v0.
#[derive(Clone,Copy)]
#[repr(C)]
struct AcEntry { meta:u8, v0:i8, v1:i8, v2:i8 }

const fn full_ac_table()->[AcEntry;256] {
    let mut table=[AcEntry{meta:0,v0:0,v1:0,v2:0};256];
    let mut word=0usize;
    while word<256 {
        let s0=(word>>6)&7;
        let entry=if s0==1 {
            // 001... : EOB (0010) or Skip (0011 xx)
            if (word&0x20)==0 {
                AcEntry{meta:0x80|4,v0:0,v1:0,v2:0}
            } else {
                let ext=(word>>3)&3;
                if ext<3 {
                    AcEntry{meta:((ext as u8+3)<<4)|6,v0:0,v1:0,v2:0}
                } else {
                    AcEntry{meta:0,v0:0,v1:0,v2:0}
                }
            }
        } else {
            let v0:i8=match s0 { 0=>0, 2=>1, _=>-1 };
            let s1=(word>>3)&7;
            if s1==1 {
                if (word&4)==0 {
                    AcEntry{meta:0x80|(1<<4)|7,v0,v1:0,v2:0}
                } else {
                    let ext=word&3;
                    if ext<3 {
                        AcEntry{meta:((ext as u8+4)<<4)|9,v0,v1:0,v2:0}
                    } else {
                        AcEntry{meta:(1<<4)|3,v0,v1:0,v2:0}
                    }
                }
            } else if s1==0||s1==2||s1==3 {
                let v1:i8=match s1 { 0=>0, 2=>1, _=>-1 };
                let s2=word&7;
                if s2==0||s2==2||s2==3 {
                    let v2:i8=match s2 { 0=>0, 2=>1, _=>-1 };
                    AcEntry{meta:(3<<4)|9,v0,v1,v2}
                } else {
                    AcEntry{meta:(2<<4)|6,v0,v1,v2:0}
                }
            } else {
                AcEntry{meta:(1<<4)|3,v0,v1:0,v2:0}
            }
        };
        table[word]=entry;
        word+=1;
    }
    table
}
const FULL_AC_TABLE:[AcEntry;256]=full_ac_table();

/// Fast Full AC decoder for a freshly zeroed `coeff[1..64]`. Returns the exact
/// non-zero prefix extent (`1..=64`) so downstream renderers skip zero tails.
#[inline]
pub(crate) fn full_ac_fast(bs:&mut Bits<'_>,threshold:usize,coeff:&mut [i16;64])->Result<usize,Error>{
    debug_assert!(coeff[1..64].iter().all(|&v|v==0));
    let (low,high)=if threshold>14{(2i32,8i32)}else{(8i32,16i32)};
    let mut pos=1usize;
    let mut extent=1usize;
    let (mut word,mut avail)=bs.snapshot();
    while pos<64 {
        if avail<16 {
            bs.restore(word,avail);
            bs.refill();
            (word,avail)=bs.snapshot();
        }
        if avail>=9 {
            if (word as i64)>=0 {
                if pos<=61 {
                    let hit=FULL_AC_TABLE[(word>>55) as usize];
                    let bits=u32::from(hit.meta&15);
                    if bits!=0 {
                        word<<=bits;
                        avail-=bits;
                        if hit.v0!=0 {
                            let s=if pos<threshold{low}else{high};
                            coeff[pos]=(i32::from(hit.v0)*s) as i16;
                            extent=pos+1;
                        }
                        if hit.meta>=0x80 {
                            bs.restore(word,avail);
                            return Ok(extent);
                        }
                        if hit.v1!=0 {
                            let s=if pos+1<threshold{low}else{high};
                            coeff[pos+1]=(i32::from(hit.v1)*s) as i16;
                            extent=pos+2;
                        }
                        if hit.v2!=0 {
                            let s=if pos+2<threshold{low}else{high};
                            coeff[pos+2]=(i32::from(hit.v2)*s) as i16;
                            extent=pos+3;
                        }
                        pos+=usize::from((hit.meta>>4)&7);
                        continue;
                    }
                }
            } else {
                // Leading '1': Rice-coded AC magnitude >= 2.
                let after=word<<1;
                let n=after.leading_ones();
                if n<=10 {
                    let (mag,sign,total)=if pos<=5 {
                        if n<=3 {
                            (2+((n as i32)<<2)+((after>>(61-n))&3) as i32,
                             ((after>>(60-n))&1) as i32,n+5)
                        } else {
                            (18+(((n as i32)-4)<<3)+((after>>(60-n))&7) as i32,
                             ((after>>(59-n))&1) as i32,n+6)
                        }
                    } else if n==0 {
                        (2+((after>>62)&1) as i32,((after>>61)&1) as i32,4)
                    } else if n==1 {
                        (4+((after>>60)&3) as i32,((after>>59)&1) as i32,6)
                    } else {
                        ((((n as i32)<<3)|((after>>(60-n))&7) as i32)-8,
                         ((after>>(59-n))&1) as i32,n+6)
                    };
                    if total<=avail {
                        word<<=total;
                        avail-=total;
                        let signed_val=if sign!=0{-mag}else{mag};
                        let s=if pos<threshold{low}else{high};
                        coeff[pos]=(signed_val*s) as i16;
                        extent=pos+1;
                        pos+=1;
                        continue;
                    }
                }
            }
        }
        bs.restore(word,avail);
        match ac_fast(bs,pos,threshold)? {
            Ac::End=>return Ok(extent),
            Ac::Skip(n)=>pos+=n,
            Ac::Value(v)=>{
                let written=v as i16;
                coeff[pos]=written;
                if written!=0 { extent=pos+1; }
                pos+=1;
            }
        }
        (word,avail)=bs.snapshot();
    }
    bs.restore(word,avail);
    Ok(extent)
}

/// Full AC: one buffered prefix lookup for zero, signed quant step,
/// skip/EOB and Rice. A short final slice uses the bit-exact reference.
#[inline]
pub fn ac_fast(bs:&mut Bits<'_>,pos:usize,threshold:usize)->Result<Ac,Error>{
    if let Ok(prefix)=bs.peek(3){
        if prefix>=4{
            bs.consume_buffered(1)?;
            return Ok(Ac::Value(ac_rice(bs,pos<=5)?*quant_step(pos,threshold)));
        }
        bs.consume_buffered(3)?;
        return ac_short(bs,prefix,pos,threshold);
    }
    ac(bs,pos,threshold)
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn entropy_candidate_all_prefixes_offsets_and_truncation(){
        assert_eq!(std::mem::size_of_val(&LONG_LOOKUP),2560);
        for word in 0..=65535u32{
            // Every 16-bit prefix and every bit alignment, plus short tails.
            for offset in 0..8{
                let raw=(word<<(16-offset)).to_be_bytes();
                for len in [2,3,4]{
                    let mut a=Bits::new(&raw[..len]);let mut b=Bits::new(&raw[..len]);
                    a.read(offset).unwrap();b.read(offset).unwrap();
                    assert_eq!(symbol(&mut a),symbol_fast(&mut b),"prefix {word:x} offset {offset} len {len}");
                    assert_eq!(a.remaining(),b.remaining());
                }
            }
        }
        for word in 0..=255u8{
            for offset in 0..8{
                for pos in [1,5,6,14,15,63]{
                    for threshold in [0,6,14,15,63,255]{
                        let bytes=[word];let mut a=Bits::new(&bytes);let mut b=Bits::new(&bytes);
                        a.read(offset).unwrap();b.read(offset).unwrap();
                        assert_eq!(ac(&mut a,pos,threshold),ac_fast(&mut b,pos,threshold));
                        assert_eq!(a.remaining(),b.remaining());
                    }
                }
            }
        }
    }
    #[test]
    fn every_canonical_code_and_suffix(){
        let mut code=0u32;
        let mut index=0;
        for (i,count) in COUNTS.into_iter().enumerate(){
            let len=i+1;
            for n in 0..u32::from(count){
                let bytes=((code+n)<<(32-len)).to_be_bytes();
                let mut bs=Bits::new(&bytes);
                assert_eq!(symbol(&mut bs).unwrap(),VALUES[index]);
                assert_eq!(bs.remaining(),32-len);
                index+=1;
            }
            code=(code+u32::from(count))<<1;
        }
        assert_eq!(index,162);
        assert_eq!(symbol(&mut Bits::new(&[255,255])),Err(Error::InvalidCode));
    }
    #[test]
    fn entropy_candidate_dc_fast_matches_reference_across_prefixes_offsets_truncation_and_long_runs(){
        assert_eq!(std::mem::size_of_val(&DC_TABLE),512);
        assert_eq!(std::mem::size_of_val(&FULL_AC_TABLE),1024);
        for word in 0..=65535u32 {
            for offset in 0..8u32 {
                let raw=(word<<(16-offset)).to_be_bytes();
                for len in [1usize,2,3,4] {
                    let mut a=Bits::new(&raw[..len]);let mut b=Bits::new(&raw[..len]);
                    if a.read(offset).is_err() { continue; }
                    b.read(offset).unwrap();
                    assert_eq!(dc(&mut a),dc_fast(&mut b),"word {word:x} offset {offset} len {len}");
                    assert_eq!(a.remaining(),b.remaining());
                }
            }
        }
        // Long unary runs including n=11, n=12, and >8200 InvalidCode boundary.
        for ones in [0usize,1,2,3,4,10,11,12,13,31,64,8200,8201] {
            let mut bytes=vec![0u8;ones/8+4];
            for i in 0..ones { bytes[i/8]|=1<<(7-i%8); }
            // Set extra+sign bits after zero terminator.
            let tail=ones+1;
            for k in 0..4 {
                if k%2==0 { bytes[(tail+k)/8]|=1<<(7-(tail+k)%8); }
            }
            for offset in 0..8u32 {
                let mut shifted=vec![0u8;bytes.len()+2];
                for i in 0..bytes.len()*8 {
                    let bit=(bytes[i/8]>>(7-i%8))&1;
                    let dst=i+offset as usize;
                    shifted[dst/8]|=bit<<(7-dst%8);
                }
                let mut a=Bits::new(&shifted);let mut b=Bits::new(&shifted);
                a.read(offset).unwrap();b.read(offset).unwrap();
                assert_eq!(dc(&mut a),dc_fast(&mut b),"ones {ones} offset {offset}");
                assert_eq!(a.remaining(),b.remaining());
            }
        }
    }
    #[test]
    fn entropy_candidate_full_ac_fast_matches_reference_for_rice_skips_extreme_wrap_and_tails(){
        fn check_stream(bytes:&[u8],offset:u32,threshold:usize){
            let mut a=Bits::new(bytes);let mut b=Bits::new(bytes);
            if a.read(offset).is_err(){return;}
            b.read(offset).unwrap();
            let mut ea=[0i16;64];ea[0]=-77;
            let mut eb=ea;
            let ra=(||->Result<usize,Error>{
                let mut pos=1;let mut ext=1;
                while pos<64 {
                    match ac(&mut a,pos,threshold)? {
                        Ac::End=>break,Ac::Skip(n)=>pos+=n,
                        Ac::Value(v)=>{let w=v as i16;ea[pos]=w;if w!=0{ext=pos+1;}pos+=1;}
                    }
                }
                Ok(ext)
            })();
            let rb=full_ac_fast(&mut b,threshold,&mut eb);
            assert_eq!((rb,eb,b.remaining()),(ra,ea,a.remaining()),
                "threshold {threshold} offset {offset} len {}",bytes.len());
        }
        // Exhaustive 16-bit prefix space across near/far and threshold boundaries.
        for word in 0..=65535u32 {
            let mut buf=[0u8;8];
            buf[..2].copy_from_slice(&(word as u16).to_be_bytes());
            buf[2]=0x20; // EOB after prefix
            for threshold in [0usize,6,14,15,63] {
                check_stream(&buf,word&7,threshold);
            }
        }
        // Extreme Rice value wrapping to 0 in i16: near=false, threshold=0 -> step=16,
        // need mag = 4096 -> n=513 (513*8 - 8 = 4096) with extra=0, sign=0 -> 4096*16 = 65536 -> 0i16!
        let mut wrap=vec![0u8;80];
        // Leading '1' + 513 ones + '0' + 3 extra '0' + sign '0' + EOB '0010'
        for i in 0..514 { wrap[i/8]|=1<<(7-i%8); }
        let eob_pos=514+1+3+1;
        wrap[(eob_pos+2)/8]|=1<<(7-(eob_pos+2)%8);
        for offset in 0..8u32 {
            let mut shifted=vec![0u8;wrap.len()+2];
            for i in 0..wrap.len()*8 {
                let bit=(wrap[i/8]>>(7-i%8))&1;
                let dst=i+offset as usize;
                shifted[dst/8]|=bit<<(7-dst%8);
            }
            check_stream(&shifted,offset,0);
            check_stream(&shifted,offset,15);
        }
        // Positions 61, 62, 63 boundary via long skips followed by every 8-bit tail.
        for skip_prefix in [0x3fu8,0x20] {
            let mut bytes=[0u8;16];
            // Skip 60 positions (pos 1 -> 61) using 0011_11 + 7*7 + 5 = 6+54 = 60.
            bytes[0]=skip_prefix;
            for b in 0..=255u8 {
                bytes[1]=b;bytes[2]=0x20;
                check_stream(&bytes,0,15);
                check_stream(&bytes[..3],0,6);
            }
        }
    }
    #[test]
    fn dc_zero_and_signed_and_eob(){
        assert_eq!(dc(&mut Bits::new(&[0])).unwrap(),0);
        assert_eq!(dc(&mut Bits::new(&[0b01000000])).unwrap(),1);
        assert_eq!(dc(&mut Bits::new(&[0b01100000])).unwrap(),-1);
        let mut coeff=[0;64];
        huffman_ac(&mut Bits::new(&[0b10100000]),&mut coeff,64).unwrap();
        assert_eq!(coeff,[0;64]);
    }
}

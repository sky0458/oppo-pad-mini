/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 * Adapted from MvsFullUpdateDecoder, MvsPartialUpdateDecoder, MvsTileBaseline
 * and MvsTileCache in this repository, based on noVNC-ARD
 * commit d699293635083c9e0c30c8f9480993865653772a.
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini.
 */
//! Stateful MVS packet decoder. A packet writes only to an open caller-owned
//! transaction. Any failure permanently retires the decoder for this transport.
use super::{bits::{Bits,Error as BitError},entropy::{self,Ac},render::{self,Quant},
    state::{Cache,Descriptor,Slab,ENTRY,FIXED_BYTES}};
use crate::pixel_store::{Rect,Store,flat::FlatStore};
use super::profile::{Profile,Stage,WORDS};

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Error{Bits(BitError),Invalid,Bounds,Budget,Retired,Pixels(crate::pixel_store::Error)}
impl From<BitError> for Error{fn from(e:BitError)->Self{Self::Bits(e)}}
impl From<crate::pixel_store::Error> for Error{fn from(e:crate::pixel_store::Error)->Self{Self::Pixels(e)}}

pub trait Surface{
    // Only the concrete Store guarantees disjoint worker destinations and a
    // synchronous join. Reference surfaces always use the scalar tile path.
    fn block_store(&mut self)->Option<&mut Store>{None}
    fn write(&mut self,r:Rect,pixels:&[u32],stride:usize)->Result<(),Error>;
    fn copy(&mut self,x:usize,y:usize,dst:Rect)->Result<(),Error>;
}
impl Surface for Store{
    fn block_store(&mut self)->Option<&mut Store>{Some(self)}
    fn write(&mut self,r:Rect,p:&[u32],stride:usize)->Result<(),Error>{Ok(self.write_mvs_tile(r,p,stride)?)}
    fn copy(&mut self,x:usize,y:usize,dst:Rect)->Result<(),Error>{Ok(self.copy_mvs_tile(x,y,dst)?)}
}
impl Surface for FlatStore{
    fn write(&mut self,r:Rect,p:&[u32],stride:usize)->Result<(),Error>{Ok(self.write_rect(r,p,stride)?)}
    fn copy(&mut self,x:usize,y:usize,dst:Rect)->Result<(),Error>{Ok(self.copy_rect(x,y,dst)?)}
}
#[derive(Clone,Copy,Debug,Default,PartialEq,Eq)]
pub struct Outcome{
    pub decoded:usize,pub changed:usize,pub dct:usize,pub changed_pixels:u64,pub quant:bool,
    pub full_types:[u64;8],pub partial_types:[u64;4],
}
#[derive(Clone,Copy,Debug,Default,PartialEq,Eq)]
pub struct Stats{
    pub full:u64,pub partial:u64,pub quant:u64,pub decoded:u64,pub changed:u64,pub dct:u64,
    pub full_types:[u64;8],pub partial_types:[u64;4],
    pub cache_slots:usize,pub cache_refs:u64,pub cache_hits:u64,pub cache_misses:u64,pub state_bytes:usize,
    pub slab_count:usize,pub slab_bytes:usize,pub quant_generation:u32,pub peak_state_bytes:usize,
    pub attempts:u64,pub payload_bytes:u64,pub failures:u64,pub invalid_cache_refs:u64,
}
const MAX_STRIP_BLOCKS:usize=60;
const MAX_STRIP_ROWS:usize=2; // 2 * 32 = 64 pixel rows per batch (120 blocks = 3840 tiles)

#[derive(Clone,Copy)]
struct FullItem {
    coeff:[i16;64],
    slot:u32,
    cb:i16,
    cr:i16,
    threshold:u8,
    extent:u8,
    source:u16,
    match_slot:u32,
    match_x:u16,
    match_y:u16,
}

impl FullItem {
    const NO_MATCH: u16 = u16::MAX;
    const EMPTY: Self = Self {
        coeff:[0;64], slot:0, cb:0, cr:0, threshold:0, extent:0, source:0,
        match_slot:u32::MAX, match_x:0, match_y:Self::NO_MATCH,
    };

    fn match_at(&mut self, reference: Option<usize>, x: usize, y: usize) {
        self.match_slot = reference.map_or(u32::MAX, |slot| slot as u32);
        self.match_x = x as u16;
        self.match_y = y as u16;
    }

    fn write_descriptor(&self, descriptor: &mut Descriptor, frame: u32, layout: u32) {
        if self.extent != 0 {
            descriptor.write_full_dct(frame, layout, self.threshold, &self.coeff, self.cb, self.cr);
        } else {
            descriptor.begin_full(frame, layout);
            if self.match_y != Self::NO_MATCH {
                let reference = (self.match_slot != u32::MAX).then_some(self.match_slot as usize);
                descriptor.record_match(reference, self.match_x as usize, self.match_y as usize);
            }
        }
    }
}

#[derive(Default)]
struct FullStripScratch {
    items:Vec<FullItem>,
    pixels:Vec<[u32;64]>,
}

impl FullStripScratch {
    fn bytes(&self)->usize {
        self.items.capacity()*std::mem::size_of::<FullItem>() + self.pixels.capacity()*256
    }

    #[inline(never)]
    fn ensure(&mut self,tiles:usize,limit:usize)->bool {
        if self.items.len()>=tiles { return self.bytes()<=limit; }
        // Free a smaller strip before allocating its replacement, never charge
        // transient double storage or crowd out the mandatory coefficient cache.
        *self=Self::default();
        if tiles*(std::mem::size_of::<FullItem>()+256)>limit { return false; }
        let mut next=Self::default();
        if next.items.try_reserve_exact(tiles).is_err()
            || next.pixels.try_reserve_exact(tiles).is_err() || next.bytes()>limit { return false; }
        next.items.resize(tiles,FullItem::EMPTY);
        next.pixels.resize(tiles,[0;64]);
        *self=next;
        true
    }
}

#[derive(Default)]
struct FullStripBuffers {
    render: FullStripScratch,
    parse: FullStripScratch,
}

impl FullStripBuffers {
    fn bytes(&self) -> usize { self.render.bytes() + self.parse.bytes() }

    fn ensure(&mut self, tiles: usize, limit: usize, may_overlap: bool) -> bool {
        if self.render.items.len() < tiles {
            self.parse = FullStripScratch::default();
        }
        if !self.render.ensure(tiles, limit) {
            *self = Self::default();
            return false;
        }
        let remaining = limit - self.render.bytes();
        if !may_overlap || !self.parse.ensure(tiles, remaining) {
            self.parse = FullStripScratch::default();
        }
        true
    }
}

pub struct Decoder<const MODE:u8=0,const ATTR:bool=false,const BORROW:bool=false,const COMPUTE:bool=false,const ENTROPY:bool=false,const COLOR:bool=false>{
    width:usize,height:usize,layout:u32,frame:u32,slabs:[Option<Slab>;64],
    slab_bytes:usize,cache:Cache<MODE,ATTR,COMPUTE,COLOR>,quant:Quant,optimized:bool,budget:usize,retired:bool,
    stats:Stats,profile:Profile,strip:FullStripBuffers,
}
impl Decoder<0,false>{
    pub fn new(width:usize,height:usize,budget:usize,optimized:bool)->Result<Self,Error>{
        Self::new_candidate(width,height,budget,optimized)
    }
}
impl<const MODE:u8,const ATTR:bool,const BORROW:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool> Decoder<MODE,ATTR,BORROW,COMPUTE,ENTROPY,COLOR>{
    pub fn new_candidate(width:usize,height:usize,budget:usize,optimized:bool)->Result<Self,Error>{
        if !matches!(MODE,0|1|2|4|255){return Err(Error::Invalid);}
        Self::geometry(width,height)?;
        if budget<FIXED_BYTES{return Err(Error::Budget);}
        Ok(Self{width,height,layout:1,frame:0,slabs:std::array::from_fn(|_|None),
            slab_bytes:0,cache:Cache::default(),quant:Quant::default(),optimized,budget,retired:false,
            stats:Stats{peak_state_bytes:FIXED_BYTES,..Stats::default()},profile:Profile::default(),
            strip:FullStripBuffers::default()})
    }
    fn geometry(w:usize,h:usize)->Result<(),Error>{
        if w==0||h==0||w>16_384||h>16_384||w.checked_mul(h).is_none_or(|n|n>16_777_216){
            return Err(Error::Bounds);
        }
        Ok(())
    }
    pub fn retired(&self)->bool{self.retired}
    pub fn retire(&mut self){self.retired=true;}
    pub fn generation(&self)->u32{self.quant.generation()}
    pub(crate) fn enable_profile(&mut self,enabled:bool){self.profile.enable(enabled);}
    pub(crate) fn profile_stats(&self)->[u64;WORDS]{self.profile.snapshot()}
    pub fn stats(&self)->Stats{
        Stats{cache_slots:self.cache.populated(),cache_refs:self.cache.refs,cache_hits:self.cache.hits,
            cache_misses:self.cache.misses,state_bytes:self.state_bytes(),
            slab_count:self.slabs.iter().filter(|s|s.is_some()).count(),slab_bytes:self.slab_bytes,
            quant_generation:self.quant.generation(),invalid_cache_refs:self.cache.invalid_refs,..self.stats}
    }
    fn state_bytes(&self)->usize{FIXED_BYTES+self.slab_bytes+self.cache.bytes()+self.strip.bytes()}
    fn cache_budget(&mut self)->usize{
        let available=self.budget-FIXED_BYTES-self.slab_bytes;
        let reserve=self.cache.bytes().max(Cache::<MODE,ATTR,COMPUTE,COLOR>::coefficient_budget());
        // A new alignment slab can consume space previously available to the
        // optional strip. Keep enough room for the next coefficient insertion.
        if self.strip.bytes()>available.saturating_sub(reserve){
            self.strip=FullStripBuffers::default();
        }
        available-self.strip.bytes()
    }
    pub fn layout_changed(&mut self)->Result<(),Error>{
        if self.retired{return Err(Error::Retired);}
        self.layout=self.layout.wrapping_add(1);
        if self.layout==0{self.clear_slabs();self.layout=1;}
        Ok(())
    }
    pub fn resize(&mut self,w:usize,h:usize)->Result<(),Error>{
        if self.retired{return Err(Error::Retired);}
        Self::geometry(w,h)?;
        self.width=w;self.height=h;self.clear_slabs();self.layout_changed()
    }
    fn clear_slabs(&mut self){self.slabs=std::array::from_fn(|_|None);self.slab_bytes=0;}
    fn slab_key(r:Rect)->usize{(r.y&7)*8+(r.x&7)}
    fn ensure_slab(&mut self,r:Rect)->Result<usize,Error>{
        let key=Self::slab_key(r);
        if self.slabs[key].is_none(){
            if self.slabs.iter().filter(|s|s.is_some()).count()>=16{return Err(Error::Invalid);}
            let required=Slab::required(r.x&7,r.y&7,self.width,self.height);
            if required>self.budget.saturating_sub(self.state_bytes()){self.strip=FullStripBuffers::default();}
            if required>self.budget.saturating_sub(self.state_bytes()){return Err(Error::Budget);}
            let slab=Slab::new(r.x&7,r.y&7,self.width,self.height)?;
            if slab.bytes()>self.budget.saturating_sub(self.state_bytes()){return Err(Error::Budget);}
            self.slab_bytes+=slab.bytes();self.slabs[key]=Some(slab);
        }
        Ok(key)
    }
    fn check_rect(&self,r:Rect)->Result<(),Error>{
        if r.w==0||r.h==0||r.x>=self.width||r.y>=self.height||r.w>self.width-r.x||r.h>self.height-r.y{
            return Err(Error::Bounds);
        }
        Ok(())
    }
    pub fn decode(&mut self,data:&[u8],rect:Rect,target:&mut impl Surface)->Result<Outcome,Error>{
        if self.retired{return Err(Error::Retired);}
        self.stats.attempts+=1;
        self.stats.payload_bytes+=data.len() as u64;
        let sample=self.profile.start_packet(data.first().copied());
        let result=if sample.is_some(){self.decode_inner::<true>(data,rect,target)}
            else{self.decode_inner::<false>(data,rect,target)};
        self.profile.finish_packet(sample);
        self.stats.peak_state_bytes=self.stats.peak_state_bytes.max(self.state_bytes());
        match result{
            Ok(o)=>{
                self.stats.decoded+=o.decoded as u64;self.stats.changed+=o.changed as u64;self.stats.dct+=o.dct as u64;
                if o.quant{self.stats.quant+=1;}else if data[0]==0{self.stats.full+=1;}else{self.stats.partial+=1;}
                for (d,s) in self.stats.full_types.iter_mut().zip(o.full_types){*d+=s;}
                for (d,s) in self.stats.partial_types.iter_mut().zip(o.partial_types){*d+=s;}
                Ok(o)
            }
            Err(e)=>{self.stats.failures+=1;self.retired=true;Err(e)}
        }
    }
    fn decode_inner<const SAMPLED:bool>(&mut self,data:&[u8],r:Rect,target:&mut impl Surface)->Result<Outcome,Error>{
        let kind=*data.first().ok_or(Error::Invalid)?;
        if kind==2{
            let previous=self.quant.generation();
            if !self.quant.update(data){return Err(Error::Invalid);}
            if self.quant.generation()<=previous{self.cache.invalidate_render();}
            return Ok(Outcome{quant:true,..Outcome::default()});
        }
        self.check_rect(r)?;
        let cap=(r.w*r.h*4+65536).clamp(256*1024,16*1024*1024);
        if data.len()>cap{return Err(Error::Invalid);}
        if kind==0{
            if data.len()<8{return Err(Error::Invalid);}
            self.frame=self.frame.wrapping_add(1);
            if self.frame==0{self.clear_slabs();self.frame=1;}
            let key=self.ensure_slab(r)?;
            let budget=self.cache_budget();
            full::<SAMPLED,MODE,ATTR,BORROW,COMPUTE,ENTROPY,COLOR>(data,r,self.width,self.height,self.layout,self.frame,
                self.slabs[key].as_mut().unwrap(),&self.quant,&mut self.cache,budget,self.optimized,target,&mut self.profile,&mut self.strip)
        }else if kind==1{
            if data.len()<6{return Err(Error::Invalid);}
            let budget=self.cache_budget();
            partial::<SAMPLED,MODE,ATTR,BORROW,COMPUTE,ENTROPY,COLOR>(data,r,self.width,self.height,self.layout,self.slabs[Self::slab_key(r)].as_ref(),
                &self.quant,&mut self.cache,budget,self.optimized,target,&mut self.profile)
        }else{Err(Error::Invalid)}
    }
}
#[inline]
#[cfg(test)]
fn tile(r:Rect,cols:usize,index:usize)->Rect{
    let x=r.x+(index%cols)*8;let y=r.y+(index/cols)*8;
    Rect{x,y,w:8.min(r.x+r.w-x),h:8.min(r.y+r.h-y)}
}
/// Row-major Partial cursor. Dense updates advance by addition; only a
/// skipped zero run needs to jump using the validated logical tile index.
struct PartialTiles {
    left:usize,right:usize,bottom:usize,x:usize,y:usize,
}
impl PartialTiles {
    fn new(r:Rect)->Self{
        Self{left:r.x,right:r.x+r.w,bottom:r.y+r.h,x:r.x,y:r.y}
    }

    #[inline]
    fn next(&mut self,r:Rect,cols:usize,at:usize,skipped:usize)->Rect{
        if skipped!=0{
            self.x=r.x+(at%cols)*8;
            self.y=r.y+(at/cols)*8;
        }
        let d=Rect{x:self.x,y:self.y,w:8.min(self.right-self.x),h:8.min(self.bottom-self.y)};
        self.x+=8;
        if self.x>=self.right{
            self.x=self.left;
            self.y+=8;
        }
        d
    }
}
fn clipped_copy(target:&mut impl Surface,x:usize,y:usize,dst:Rect,w:usize,h:usize)->Result<(),Error>{
    if x>=w||y>=h{return Err(Error::Invalid);}
    let clipped=Rect{w:dst.w.min(w-x),h:dst.h.min(h-y),..dst};
    target.copy(x,y,clipped)
}
fn run_length(bs:&mut Bits<'_>)->Result<usize,Error>{
    if bs.bit()?==0{return Ok(1);}
    extended_run_length(bs)
}
#[inline]
fn extended_run_length(bs:&mut Bits<'_>)->Result<usize,Error>{
    let v=bs.read(4)? as usize;
    if v<15{return Ok(v+2);}
    let a=bs.read(8)? as usize;
    if a&128==0{return Ok(a+17);}
    let b=bs.read(8)? as usize;
    if b&128==0{return Ok(((b<<7)|(a&127))+17);}
    let c=bs.read(8)? as usize;
    Ok(((c<<14)|((b&127)<<7)|(a&127))+17)
}
/// Full run header: common singleton encodes kind and length in four
/// bits. On a truncated header the reference still consumes the valid
/// kind bits before returning its original error.
#[inline]
fn full_run(bs:&mut Bits<'_>)->Result<(usize,usize),Error>{
    if let Ok(prefix)=bs.peek(4){
        bs.consume_buffered(4)?;
        let count=if prefix&1==0{1}else{extended_run_length(bs)?};
        return Ok(((prefix>>1) as usize,count));
    }
    let kind=bs.read(3)? as usize;
    Ok((kind,run_length(bs)?))
}

/// Partial cache index includes a one-bit next-slot flag. Absolute
/// references can be consumed in one checked read; preserve short-tail
/// and relative reference semantics.
#[inline]
fn partial_cache_index(bs:&mut Bits<'_>,next:impl FnOnce()->usize)->Result<usize,Error>{
    if let Ok(prefix)=bs.peek(17){
        if prefix&0x10000==0{
            bs.consume_buffered(17)?;
            return Ok(prefix as usize);
        }
        bs.consume_buffered(1)?;
        return Ok(next());
    }
    if bs.bit()?!=0{Ok(next())}else{Ok(bs.read(16)? as usize)}
}

/// A checked Full rectangle lies entirely in its matching phase slab.
/// Walk its tiles and descriptor slots by row, without per-tile division
/// or a second geometry lookup. Only the caller's validated tile count
/// may be consumed; clipped right/bottom tiles remain exact.
struct FullTiles {
    x:usize,y:usize,left:usize,right:usize,bottom:usize,
    slot:usize,row_slot:usize,stride:usize,
}
impl FullTiles {
    fn new(r:Rect,slab:&Slab)->Result<Self,Error>{
        let slot=slab.slot(r.x,r.y).ok_or(Error::Bounds)?;
        // Check the opposite corner's phase-aligned descriptor as well.
        let last_x=r.x+(r.w-1)/8*8;
        let last_y=r.y+(r.h-1)/8*8;
        slab.slot(last_x,last_y).ok_or(Error::Bounds)?;
        Ok(Self{x:r.x,y:r.y,left:r.x,right:r.x+r.w,bottom:r.y+r.h,
            slot,row_slot:slot,stride:slab.row_stride()})
    }
    #[inline]
    fn next(&mut self)->(Rect,usize){
        let tile=Rect{x:self.x,y:self.y,w:8.min(self.right-self.x),
            h:8.min(self.bottom-self.y)};
        let slot=self.slot;
        self.x+=8;
        if self.x>=self.right{
            self.x=self.left;self.y+=8;
            self.row_slot+=self.stride;self.slot=self.row_slot;
        }else{self.slot+=1;}
        (tile,slot)
    }
}
fn color20(bs:&mut Bits<'_>)->Result<u32,Error>{
    let y=bs.read(8)? as i32;let cb=(bs.read(6)?<<2) as i32;let cr=(bs.read(6)?<<2) as i32;
    Ok(render::argb(y,cb,cr))
}
fn bitmap(bs:&mut Bits<'_>,a:u32,b:u32)->Result<[u32;64],Error>{
    let mut pixels=[a;64];let selector=bs.read(8)?;
    for row in 0..8{
        if selector>>(7-row)&1!=0{continue;}
        let bits=bs.read(8)?;
        for col in 0..8{if bits>>(7-col)&1==0{pixels[row*8+col]=b;}}
    }
    Ok(pixels)
}
fn full_coeff<const ENTROPY:bool>(bs:&mut Bits<'_>,t1:u8,t2:u8,previous:&[i16;192])->Result<(u8,[i16;192]),Error>{
    let dc_mode=bs.bit()?;
    let threshold=if bs.bit()?!=0{t2}else{t1};
    let mut coeff=[0i16;192];
    for offset in [64,128]{
        let old=i32::from(previous[offset]);
        coeff[offset]=if dc_mode==0{
            let d=if ENTROPY{entropy::dc_fast(bs)?}else{entropy::dc(bs)?};
            ((old/2-d)*2) as i16
        }else{previous[offset]};
    }
    let y_dc=if ENTROPY{entropy::dc_fast(bs)?}else{entropy::dc(bs)?};
    coeff[0]=(i32::from(previous[0])-y_dc) as i16;
    full_ac::<ENTROPY>(bs,threshold,(&mut coeff[..64]).try_into().unwrap())?;
    Ok((threshold,coeff))
}

// The tuned Full DCT route owns a single packet-local coefficient array.
// Chroma AC is always zero; only the previous three DC values survive a
// new block. Decode errors retire the packet, so no partial array escapes.
fn full_coeff_update<const ENTROPY:bool>(bs:&mut Bits<'_>,t1:u8,t2:u8,coeff:&mut [i16;192])->Result<(u8,usize),Error>{
    debug_assert!(coeff[65..128].iter().chain(&coeff[129..]).all(|&v|v==0));
    let (dc_mode,threshold)=if ENTROPY && bs.ensure_buffered(2) {
        let bits=(bs.word()>>62) as u32;
        bs.drop_buffered(2);
        (bits>>1,if bits&1!=0{t2}else{t1})
    }else{
        let dc_mode=bs.bit()?;
        let threshold=if bs.bit()?!=0{t2}else{t1};
        (dc_mode,threshold)
    };
    if dc_mode==0{
        for offset in [64,128]{
            let old=i32::from(coeff[offset]);
            let d=if ENTROPY{entropy::dc_fast(bs)?}else{entropy::dc(bs)?};
            coeff[offset]=((old/2-d)*2) as i16;
        }
    }
    let y_dc=if ENTROPY{entropy::dc_fast(bs)?}else{entropy::dc(bs)?};
    coeff[0]=(i32::from(coeff[0])-y_dc) as i16;
    coeff[1..64].fill(0);
    let extent=full_ac::<ENTROPY>(bs,threshold,(&mut coeff[..64]).try_into().unwrap())?;
    Ok((threshold,extent))
}

#[inline]
fn full_ac<const ENTROPY:bool>(bs:&mut Bits<'_>,threshold:u8,coeff:&mut [i16;64])->Result<usize,Error>{
    if ENTROPY { return Ok(entropy::full_ac_fast(bs,threshold as usize,coeff)?); }
    let mut pos=1;
    let mut extent=1;
    while pos<64{
        match entropy::ac(bs,pos,threshold as usize)?{
            Ac::End=>break,
            Ac::Skip(n)=>pos+=n,
            Ac::Value(v)=>{
                let written=v as i16;
                coeff[pos]=written;
                if written!=0{extent=pos+1;}
                pos+=1;
            }
        }
    }
    Ok(extent)
}
// Packet-local DCT state is initialized only when a Full DCT tile arrives.
// Cache-only, match and bitmap packets do not need to clear these arrays.
struct FullDctState{
    previous:Option<usize>,
    coefficients:[i16;192],
    pixels:[u32;64],
}
impl FullDctState{
    fn new()->Self{Self{previous:None,coefficients:[0;192],pixels:[0;64]}}

    // Keep coefficient decode and rendering outside the common tile dispatch.
    // SAMPLED remains a compile-time constant; no timing calls on the normal path.
    #[inline(never)]
    #[allow(clippy::too_many_arguments)]
    fn decode<const SAMPLED:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool>(
        &mut self,body:&mut Bits<'_>,t1:u8,t2:u8,slab:&mut Slab,slot:usize,
        quant:&Quant,optimized:bool,profile:&mut Profile,sampled:bool)->Result<(),Error>{
        let sampled=SAMPLED&&sampled;
        if body.bit()?!=0{
            let prev=self.previous.ok_or(Error::Invalid)?;
            let desc=slab.descriptors[prev];slab.descriptors[slot]=desc;
        }else{
            let (threshold,extent)=if COMPUTE{
                profile.measure(sampled,Stage::FullCoefficients,||full_coeff_update::<ENTROPY>(body,t1,t2,&mut self.coefficients))?
            }else{
                let (threshold,coeff)=profile.measure(sampled,Stage::FullCoefficients,||full_coeff::<ENTROPY>(body,t1,t2,&self.coefficients))?;
                self.coefficients=coeff;(threshold,64)
            };
            slab.descriptors[slot].record_dct(threshold,&self.coefficients);
            self.pixels=profile.measure(sampled,Stage::FullRender,||{
                if COMPUTE{quant.render_full_extent::<COLOR>(&self.coefficients,extent,optimized)}
                else{quant.render_with::<COLOR>(&self.coefficients,optimized)}
            });
        }
        self.previous=Some(slot);
        Ok(())
    }
}

/// Parse one Full Type 5 tile directly into `dst`, keeping only scalar DC
/// predictors live across tiles (no intermediate 128B coefficient copies and
/// no single-threaded descriptor slab writes).
#[inline]
fn parse_full_item_direct(
    body:&mut Bits<'_>,t1:u8,t2:u8,slot:usize,
    has_prev:&mut bool,y_dc:&mut i16,cb_dc:&mut i16,cr_dc:&mut i16,
    prev_item:&FullItem,dst:&mut FullItem,
)->Result<(),Error>{
    let repeat=if body.ensure_buffered(1) {
        let bit=(body.word()>>63)!=0;
        body.drop_buffered(1);
        bit
    } else {
        body.bit()?!=0
    };
    if repeat {
        if !*has_prev { return Err(Error::Invalid); }
        *dst=FullItem{slot:slot as u32,source:RENDER_DCT,..*prev_item};
        return Ok(());
    }
    let (dc_mode,threshold)=if body.ensure_buffered(2) {
        let bits=(body.word()>>62) as u32;
        body.drop_buffered(2);
        (bits>>1,if bits&1!=0{t2}else{t1})
    } else {
        let dc_mode=body.bit()?;
        let threshold=if body.bit()?!=0{t2}else{t1};
        (dc_mode,threshold)
    };
    if dc_mode==0 {
        let d_cb=entropy::dc_fast(body)?;
        *cb_dc=((i32::from(*cb_dc)/2-d_cb)*2) as i16;
        let d_cr=entropy::dc_fast(body)?;
        *cr_dc=((i32::from(*cr_dc)/2-d_cr)*2) as i16;
    }
    let d_y=entropy::dc_fast(body)?;
    *y_dc=(i32::from(*y_dc)-d_y) as i16;
    dst.coeff=[0;64];
    dst.coeff[0]=*y_dc;
    dst.slot=slot as u32;
    dst.source=RENDER_DCT;
    dst.cb=*cb_dc;
    dst.cr=*cr_dc;
    dst.threshold=threshold;
    if body.ensure_buffered(4) && body.word()>>60==2 {
        body.drop_buffered(4);
        dst.extent=1;
    } else {
        dst.extent=entropy::full_ac_fast(body,threshold as usize,&mut dst.coeff)? as u8;
    }
    *has_prev=true;
    Ok(())
}

// Full packets use a bounded strip of commands. Only the reader advances the
// bitstreams, spatial references, predictors and coefficient cache. Workers see
// immutable commands, even if a cache line was replaced later in the strip.
const RENDER_DCT: u16 = u16::MAX;

impl FullStripScratch {
    // A match can refer to a not-yet-rendered tile. Resolve its source once.
    // The tile keeps its coefficients for subsequent Type 5 repeat commands.
    fn resolve(&mut self, index: usize, quant: &Quant) -> u16 {
        let item = &mut self.items[index];
        if item.source == RENDER_DCT {
            quant.render_full_strided::<true>(&item.coeff, item.cb, item.cr,
                item.extent as usize, true, &mut self.pixels[index], 0, 8);
            item.source = index as u16;
        }
        item.source
    }

    #[inline]
    fn render(&self, index: usize, quant: &Quant, dst: &mut [u32], offset: usize, stride: usize) {
        let item = &self.items[index];
        if item.source == RENDER_DCT {
            quant.render_full_strided::<true>(&item.coeff, item.cb, item.cr,
                item.extent as usize, true, dst, offset, stride);
        } else {
            let src = &self.pixels[item.source as usize];
            for row in 0..8 {
                let at = offset + row * stride;
                dst[at..at+8].copy_from_slice(&src[row*8..row*8+8]);
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn publish(&self, target: &mut Store, quant: &Quant, slab: &mut Slab,
               frame: u32, layout: u32, area: Rect, cols: usize, during: impl FnOnce()) -> Result<bool, Error> {
        let descriptors = slab.descriptors.as_mut_ptr() as usize;
        let len = slab.descriptors.len();
        let render = |index: usize, dst: &mut [u32], offset: usize, stride: usize| {
            let item = &self.items[index];
            let slot = item.slot as usize;
            assert!(slot < len);
            // SAFETY: FullTiles assigns one validated descriptor per tile.
            // The next strip only parses commands. It never accesses the
            // slab or Store while this strip owns its disjoint worker slots.
            unsafe { item.write_descriptor(&mut *((descriptors as *mut Descriptor).add(slot)), frame, layout); }
            self.render(index, quant, dst, offset, stride);
        };
        if area.y % 32 == 0 && area.h % 32 == 0 {
            let encode = |words:&mut [u32], slots:&[u32; super::decode_task::BLOCKS]| {
                use super::decode_task::{DecodeTask, QUANT_WORDS, TASK_WORDS};
                let blocks=cols/8;
                quant.packed_tables(&mut words[..QUANT_WORDS]);
                for (index,out) in words[QUANT_WORDS..].chunks_exact_mut(TASK_WORDS).enumerate() {
                    let block=index/32;
                    let by=block/blocks;
                    let bx=block%blocks;
                    let tile=index%32;
                    let item=&self.items[(by*4+tile/8)*cols+bx*8+tile%8];
                    // Cache, bitmap, Match and previously materialized sources
                    // belong to NEON. Predictors have already advanced in order.
                    if item.source!=RENDER_DCT || item.extent==0 {return false;}
                    let task=DecodeTask{slot:slots[block],tile:tile as u8,luma:&item.coeff,
                        cb:item.cb,cr:item.cr};
                    let Some(encoded)=task.encode() else {return false;};
                    out.copy_from_slice(&encoded);
                }
                // Only disjoint descriptor ownership is transferred. CPU
                // fallback may overwrite these exact same descriptors.
                for block in 0..slots.len() {
                    for tile in 0..32 {
                        let i=(block/blocks*4+tile/8)*cols+block%blocks*8+tile%8;
                        let item=&self.items[i];
                        let slot=item.slot as usize;
                        assert!(slot<len);
                        // SAFETY: these descriptors belong only to checked-out
                        // GPU jobs. No background workers have started yet.
                        unsafe {item.write_descriptor(&mut *((descriptors as *mut Descriptor).add(slot)),frame,layout);}
                    }
                }
                true
            };
            return Ok(target.render_full_mvs_blocks_with(area.x, area.y, cols/8, area.h/32, &|bx, by, dst| {
                for band in 0..4 {
                    let first = (by*4 + band)*cols + bx*8;
                    for col in 0..8 {
                        render(first+col, dst, band*512+col*8, 64);
                    }
                }
            }, during, Some(&encode))?);
        }
        // Partial block rows preserve untouched pixels and bands.
        for row in 0..area.h.div_ceil(8) {
            let height = 8.min(area.h - row*8);
            let y = area.y + row*8;
            for col in (0..cols).step_by(8) {
                let x = area.x + col*8;
                let mut group = [[0; 64]; 8];
                for (i, dst) in group.iter_mut().enumerate() {
                    render(row*cols+col+i, dst, 0, 8);
                }
                if height == 8 {
                    target.write_mvs_row(x, y, &group)?;
                } else {
                    for (i, tile) in group.iter().enumerate() {
                        target.write(Rect { x:x+i*8, y, w:8, h:height }, tile, 8)?;
                    }
                }
            }
        }
        during();
        Ok(false)
    }
}

struct ParsedStrip {
    area: Rect,
    tiles: usize,
    dct: usize,
}

impl ParsedStrip {
    fn aligned(&self) -> bool { self.area.y % 32 == 0 && self.area.h % 32 == 0 }
}

enum ExternalMatch<'a> {
    Committed(&'a Store),
    Preceding(&'a FullStripScratch, usize),
}

impl ExternalMatch<'_> {
    fn load(&self, x: usize, y: usize, back: usize, quant: &Quant, dst: &mut [u32;64]) -> Result<(), Error> {
        match self {
            Self::Committed(store) => {
                for (row, pixels) in dst.chunks_exact_mut(8).enumerate() {
                    store.read_row(x, y + row, pixels)?;
                }
            }
            Self::Preceding(strip, count) => {
                let index = count.checked_sub(back).ok_or(Error::Invalid)?;
                strip.render(index, quant, dst, 0, 8);
            }
        }
        Ok(())
    }
}

/// Only the reader advances these streams, predictors, and cache references.
struct FullStripReader<'a> {
    head: Bits<'a>,
    body: Bits<'a>,
    thresholds: [u8;2],
    tiles: FullTiles,
    cols: usize,
    at: usize,
    kind: usize,
    run: usize,
    previous: Option<(Rect, usize)>,
    last_dct: FullItem,
    has_dct: bool,
    y_dc: i16,
    cb_dc: i16,
    cr_dc: i16,
    solid: u32,
    foreground: u32,
    background: u32,
    outcome: Outcome,
}

impl<'a> FullStripReader<'a> {
    fn new(data: &'a [u8], r: Rect, slab: &Slab) -> Result<Self, Error> {
        let offset = (usize::from(data[3])<<16) | (usize::from(data[4])<<8) | usize::from(data[5]);
        if !(6..=data.len()).contains(&offset) { return Err(Error::Invalid); }
        let mut head = Bits::new(&data[6..offset]);
        head.bit()?;
        let cols = r.w/8;
        let decoded = cols*r.h.div_ceil(8);
        Ok(Self {
            head, body:Bits::new(&data[offset..]), thresholds:[data[1],data[2]],
            tiles:FullTiles::new(r, slab)?, cols, at:0, kind:0, run:0,
            previous:None, last_dct:FullItem::EMPTY, has_dct:false, y_dc:0, cb_dc:0, cr_dc:0,
            solid:0xff000000, foreground:0xffffffff, background:0xffb5d5fe,
            outcome:Outcome { decoded, changed:decoded, changed_pixels:(r.w*r.h) as u64,
                ..Outcome::default() },
        })
    }

    fn next<const MODE:u8,const ATTR:bool,const BORROW:bool,const COMPUTE:bool,const COLOR:bool>(
        &mut self, strip: &mut FullStripScratch, external: ExternalMatch<'_>, quant: &Quant,
        cache: &mut Cache<MODE,ATTR,COMPUTE,COLOR>, budget: usize,
    ) -> Result<Option<ParsedStrip>, Error> {
        if self.at == self.outcome.decoded { return Ok(None); }
        let y = self.tiles.y;
        let remaining = self.tiles.bottom-y;
        let height = if y%32 != 0 {
            remaining.min(32-y%32)
        } else if remaining < 32 {
            remaining
        } else {
            (remaining/32).min(MAX_STRIP_ROWS)*32
        };
        let size = self.cols*height.div_ceil(8);
        let area = Rect{x:self.tiles.left, y, w:self.cols*8, h:height};
        let mut pos = 0;
        let mut prev_dct = None;
        let mut dct_count = 0;
        let mut scratch = [0u32;64];
        while pos < size {
            if self.run == 0 {
                (self.kind,self.run) = full_run(&mut self.head)?;
                let remaining = self.outcome.decoded-self.at-pos;
                if self.run > remaining { return Err(Error::Invalid); }
                if self.kind == 5 && self.run == 1 && remaining >= 8 && self.head.peek(28)==Ok(0x0aaa_aaaa) {
                    self.head.drop_buffered(28);
                    self.run = 8;
                }
            }
            let take = self.run.min(size-pos);
            self.run -= take;
            self.outcome.full_types[self.kind] += take as u64;
            if self.kind == 5 {
                dct_count += take;
                for i in pos..pos+take {
                    let (d,slot) = self.tiles.next();
                    let (before, rest) = strip.items.split_at_mut(i);
                    let prev = match prev_dct { Some(index) => &before[index], None => &self.last_dct };
                    parse_full_item_direct(&mut self.body, self.thresholds[0], self.thresholds[1], slot,
                        &mut self.has_dct, &mut self.y_dc, &mut self.cb_dc, &mut self.cr_dc, prev, &mut rest[0])?;
                    prev_dct = Some(i);
                    self.previous = Some((d,slot));
                }
            } else {
                for i in pos..pos+take {
                    let (d,slot) = self.tiles.next();
                    let mut source = i as u16;
                    strip.items[i].match_y = FullItem::NO_MATCH;
                    match self.kind {
                        0 => strip.pixels[i].fill(0xffffffff),
                        1 | 2 => {
                            let (x,y,reference,span) = if self.kind == 1 {
                                let (src,ref_slot) = self.previous.ok_or(Error::Invalid)?;
                                (src.x,src.y,Some(ref_slot),1)
                            } else {
                                let sy = d.y.checked_sub(8).ok_or(Error::Invalid)?;
                                (d.x,sy,slot.checked_sub(self.tiles.stride),self.cols)
                            };
                            strip.items[i].match_at(reference, x, y);
                            if i >= span {
                                source = strip.resolve(i-span,quant);
                            } else {
                                external.load(x,y,span-i,quant,&mut strip.pixels[i])?;
                            }
                        }
                        3 => strip.pixels[i] = bitmap(&mut self.body,0xffffffff,0xff000000)?,
                        4 => {
                            let two = self.body.bit()? != 0;
                            let reuse = self.body.bit()? != 0;
                            if two {
                                if !reuse {
                                    self.foreground=color20(&mut self.body)?;
                                    self.background=color20(&mut self.body)?;
                                }
                                strip.pixels[i] = bitmap(&mut self.body,self.foreground,self.background)?;
                            } else {
                                if !reuse { self.solid=color20(&mut self.body)?; }
                                strip.pixels[i].fill(self.solid);
                            }
                        }
                        6 | 7 => {
                            let idx = if self.kind == 7 { cache.next() } else { self.body.read(16)? as usize };
                            strip.pixels[i] = if BORROW {
                                *cache.load_borrowed(idx,quant,true,budget,&mut scratch)?
                            } else {
                                cache.load(idx,quant,true,budget)?
                            };
                        }
                        _ => return Err(Error::Invalid),
                    }
                    let item = &mut strip.items[i];
                    item.slot = slot as u32;
                    item.source = source;
                    item.extent = 0;
                    self.previous = Some((d,slot));
                }
            }
            pos += take;
        }
        if let Some(index) = prev_dct { self.last_dct = strip.items[index]; }
        self.outcome.dct += dct_count;
        self.at += size;
        Ok(Some(ParsedStrip{area, tiles:size, dct:dct_count}))
    }

    fn finish(mut self) -> Result<Outcome, Error> {
        self.head.marker(b"m")?;
        self.body.marker(b"m")?;
        Ok(self.outcome)
    }
}

#[inline(never)]
#[allow(clippy::too_many_arguments)]
fn full_dense<const MODE:u8,const ATTR:bool,const BORROW:bool,const COMPUTE:bool,const COLOR:bool>(
    data:&[u8], r:Rect, layout:u32, frame:u32, slab:&mut Slab, quant:&Quant,
    cache:&mut Cache<MODE,ATTR,COMPUTE,COLOR>, budget:usize,
    target:&mut Store, profile:&mut Profile, buffers:&mut FullStripBuffers,
) -> Result<Outcome,Error> {
    let mut input = FullStripReader::new(data, r, slab)?;
    let (mut current, mut next) = (&mut buffers.render, &mut buffers.parse);
    let mut parsed = input.next::<MODE,ATTR,BORROW,COMPUTE,COLOR>(
        current, ExternalMatch::Committed(target), quant, cache, budget)?;
    while let Some(strip) = parsed {
        let overlap = strip.aligned() && !next.items.is_empty() && input.at < input.outcome.decoded;
        let mut following = Ok(None);
        let parallel = current.publish(target, quant, slab, frame, layout, strip.area, input.cols, || {
            if overlap {
                following = input.next::<MODE,ATTR,BORROW,COMPUTE,COLOR>(
                    next, ExternalMatch::Preceding(current, strip.tiles), quant, cache, budget);
            }
        })?;
        if strip.aligned() { profile.blocks(strip.tiles,strip.dct); }
        if overlap {
            profile.strip_pair(parallel);
            parsed = following?;
            std::mem::swap(&mut current, &mut next);
        } else {
            parsed = input.next::<MODE,ATTR,BORROW,COMPUTE,COLOR>(
                current, ExternalMatch::Committed(target), quant, cache, budget)?;
        }
    }
    input.finish()
}

#[allow(clippy::too_many_arguments)]
fn full<const SAMPLED:bool,const MODE:u8,const ATTR:bool,const BORROW:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool>(data:&[u8],r:Rect,w:usize,h:usize,layout:u32,frame:u32,slab:&mut Slab,
        quant:&Quant,cache:&mut Cache<MODE,ATTR,COMPUTE,COLOR>,budget:usize,optimized:bool,target:&mut impl Surface,
        profile:&mut Profile,strip:&mut FullStripBuffers)->Result<Outcome,Error>{
    let cols=r.w.div_ceil(8);let total=cols*r.h.div_ceil(8);
    let mut budget=budget;
    if COMPUTE && ENTROPY && COLOR && optimized && total>=4096 {
        profile.large_full_tiles+=total as u64;
        // Packet profiling cannot route a large frame back to scalar decoding.
        if r.x%64==0 && r.y%8==0 && r.w%64==0 && r.w/64<=MAX_STRIP_BLOCKS {
            if let Some(store)=target.block_store() {
                let available=budget+strip.bytes();
                let reserve=cache.bytes().max(Cache::<MODE,ATTR,COMPUTE,COLOR>::coefficient_budget());
                let tiles=cols*r.h.div_ceil(8).min(MAX_STRIP_ROWS*4);
                let overlap = r.h > MAX_STRIP_ROWS * 32 && crate::parallel::worker_count() > 0;
                if strip.ensure(tiles,available.saturating_sub(reserve),overlap) {
                    return full_dense::<MODE,ATTR,BORROW,COMPUTE,COLOR>(data,r,layout,frame,slab,quant,
                        cache,available-strip.bytes(),store,profile,strip);
                }
                budget=available-strip.bytes();
            }
        }
    }
    let offset=(usize::from(data[3])<<16)|(usize::from(data[4])<<8)|usize::from(data[5]);
    if offset<6||offset>data.len(){return Err(Error::Invalid);}
    let mut head=Bits::new(&data[6..offset]);let mut body=Bits::new(&data[offset..]);
    head.bit()?;
    let mut o=Outcome{decoded:total,changed:total,changed_pixels:(r.w*r.h) as u64,..Outcome::default()};
    let mut tiles=FullTiles::new(r,slab)?;
    let mut at=0;let mut previous:Option<(Rect,usize)>=None;
    let mut dct_state:Option<FullDctState>=None;
    let mut cache_scratch=[0u32;64];
    let mut solid=0xff000000;let mut a=0xffffffff;let mut b=0xffb5d5fe;
    while at<total{
        let (kind,count)=full_run(&mut head)?;
        if count>total-at{return Err(Error::Invalid);}
        o.full_types[kind]+=count as u64;
        for _ in 0..count{
            let sampled=SAMPLED&&profile.tile(at);
            let (d,slot)=tiles.next();
            slab.descriptors[slot].begin_full(frame,layout);
            match kind{
                0=>profile.measure(sampled,Stage::StoreWrite,||target.write(d,&[0xffffffff;64],8))?,
                1=>{
                    let (src,ref_slot)=previous.ok_or(Error::Invalid)?;
                    slab.descriptors[slot].record_match(Some(ref_slot),src.x,src.y);
                    profile.measure(sampled,Stage::StoreCopy,||clipped_copy(target,src.x,src.y,d,w,h))?;
                }
                2=>{
                    let sy=d.y.checked_sub(8).ok_or(Error::Invalid)?;
                    let ref_slot=slab.slot(d.x,sy);
                    slab.descriptors[slot].record_match(ref_slot,d.x,sy);
                    profile.measure(sampled,Stage::StoreCopy,||clipped_copy(target,d.x,sy,d,w,h))?;
                }
                3=>{
                    let pixels=bitmap(&mut body,0xffffffff,0xff000000)?;
                    profile.measure(sampled,Stage::StoreWrite,||target.write(d,&pixels,8))?;
                }
                4=>{
                    let two=body.bit()?!=0;let reuse=body.bit()?!=0;
                    let pixels=if !two{if !reuse{solid=color20(&mut body)?;}[solid;64]}
                    else{if !reuse{a=color20(&mut body)?;b=color20(&mut body)?;}bitmap(&mut body,a,b)?};
                    profile.measure(sampled,Stage::StoreWrite,||target.write(d,&pixels,8))?;
                }
                5=>{
                    let state=dct_state.get_or_insert_with(FullDctState::new);
                    state.decode::<SAMPLED,COMPUTE,ENTROPY,COLOR>(&mut body,data[1],data[2],slab,slot,quant,optimized,profile,sampled)?;
                    o.dct+=1;
                    profile.measure(sampled,Stage::StoreWrite,||target.write(d,&state.pixels,8))?;
                }
                6|7=>{
                    let idx=if kind==7{cache.next()}else{body.read(16)? as usize};
                    if BORROW{
                                                let pixels=profile.measure(sampled,Stage::CacheLoad,{
                            let scratch=&mut cache_scratch;let cache=&mut *cache;
                            move ||cache.load_borrowed(idx,quant,optimized,budget,scratch)
                        })?;
                        profile.measure(sampled,Stage::StoreWrite,||target.write(d,pixels,8))?;
                    }else{
                        let pixels=profile.measure(sampled,Stage::CacheLoad,||cache.load(idx,quant,optimized,budget))?;
                        profile.measure(sampled,Stage::StoreWrite,||target.write(d,&pixels,8))?;
                    }
                }
                _=>return Err(Error::Invalid),
            }
            previous=Some((d,slot));at+=1;
        }
    }
    head.marker(b"m")?;body.marker(b"m")?;
    Ok(o)
}
fn delta<const ENTROPY:bool>(bs:&mut Bits<'_>,prev:i8,width:u32,near_high:bool)->Result<i8,Error>{
    if prev==0{
        if near_high{return Ok(if bs.bit()?==0{0}else if bs.bit()?!=0{-1}else{1});}
        return Ok(if ENTROPY{entropy::dc_fast(bs)?}else{entropy::dc(bs)?} as i8);
    }
    let delta=bs.read(width)? as i32;
    Ok((i32::from(prev)+if prev>=0{delta}else{-delta}) as i8)
}
fn chroma_dc(bs:&mut Bits<'_>,base:i8)->Result<i16,Error>{
    let bit=bs.bit()? as i32;
    if base!=0{return Ok(((i32::from(base)+if base>=0{bit}else{-bit}) as i8) as i16);}
    Ok(if bit==0{0}else if bs.bit()?!=0{-1}else{1})
}
struct PartialCoefficients{
    values:[i16;192],
    entry:[i8;ENTRY],
    // Y, Cb, Cr valid prefixes, each includes DC.
    extent:[usize;3],
}
fn partial_coeff<const ENTROPY:bool,const PREFIX:bool>(bs:&mut Bits<'_>,d:&Descriptor,cr_limit:usize,cb_limit:usize)
    ->Result<PartialCoefficients,Error>{
    let mut c=[0i16;192];let mut entry=[0i8;ENTRY];
    c[0]=i16::from(d.y[0]);entry[0]=d.y[0];
    let count=bs.read(6)? as usize;let end=count+1;let threshold=usize::from(d.threshold);
    let mut desc_pos=1;let mut entry_pos=1;
    for pos in 1..end.min(threshold){
        let prev=d.y.get(desc_pos).copied().unwrap_or(0);desc_pos+=1;
        let v=delta::<ENTROPY>(bs,prev,if threshold<15{3}else{1},threshold>=15)?;
        c[pos]=i16::from(v);if entry_pos<64{entry[entry_pos]=v;entry_pos+=1;}
    }
    if count>=threshold{
        for pos in threshold..end{
            let prev=d.y.get(desc_pos).copied().unwrap_or(0);desc_pos+=1;
            let v=delta::<ENTROPY>(bs,prev,if threshold<15{4}else{3},false)?;
            c[pos]=i16::from(v);if entry_pos<64{entry[entry_pos]=v;entry_pos+=1;}
        }
    }
    c[128]=chroma_dc(bs,d.cr)?;
    let cr=partial_chroma_ac::<ENTROPY,PREFIX>(bs,(&mut c[128..192]).try_into().unwrap(),cr_limit)?;
    for i in 0..15{entry[64+i]=c[128+i] as i8;}
    c[64]=chroma_dc(bs,d.cb)?;
    let cb=partial_chroma_ac::<ENTROPY,PREFIX>(bs,(&mut c[64..128]).try_into().unwrap(),cb_limit)?;
    for i in 0..20{entry[79+i]=c[64+i] as i8;}
    Ok(PartialCoefficients{values:c,entry,extent:if PREFIX{[end,cb,cr]}else{[64;3]}})
}
#[inline]
fn partial_chroma_ac<const ENTROPY:bool,const PREFIX:bool>(bs:&mut Bits<'_>,coeff:&mut[i16;64],limit:usize)->Result<usize,Error>{
    if PREFIX{Ok(entropy::huffman_ac_extent::<ENTROPY>(bs,coeff,limit)?)}
    else{entropy::huffman_ac_with::<ENTROPY>(bs,coeff,limit)?;Ok(64)}
}
// Keep large coefficient and pixel temporaries off the cache-hit dispatch.
#[inline(never)]
#[allow(clippy::too_many_arguments)]
fn partial_dct<const SAMPLED:bool,const MODE:u8,const ATTR:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool>(
    bs:&mut Bits<'_>,data:&[u8],desc:&Descriptor,d:Rect,quant:&Quant,
    cache:&mut Cache<MODE,ATTR,COMPUTE,COLOR>,budget:usize,optimized:bool,
    target:&mut impl Surface,profile:&mut Profile,sampled:bool)->Result<(),Error>{
    let sampled=SAMPLED&&sampled;
    let coeff=profile.measure(sampled,Stage::PartialCoefficients,||partial_coeff::<ENTROPY,COMPUTE>(bs,desc,usize::from(data[1]).min(64),usize::from(data[2]).min(64)))?;
    let pixels=profile.measure(sampled,Stage::PartialRender,||if COMPUTE{
        quant.render_partial_with::<COLOR>(&coeff.values,coeff.extent,optimized)
    }else{quant.render_with::<COLOR>(&coeff.values,optimized)});
    profile.measure(sampled,Stage::CacheInsert,||cache.insert(coeff.entry,budget))?;
    profile.measure(sampled,Stage::StoreWrite,||target.write(d,&pixels,8))
}

#[allow(clippy::too_many_arguments)]
fn partial<const SAMPLED:bool,const MODE:u8,const ATTR:bool,const BORROW:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool>(data:&[u8],r:Rect,w:usize,h:usize,layout:u32,slab:Option<&Slab>,
        quant:&Quant,cache:&mut Cache<MODE,ATTR,COMPUTE,COLOR>,budget:usize,optimized:bool,target:&mut impl Surface,
        profile:&mut Profile)->Result<Outcome,Error>{
    let mut bs=Bits::new(&data[3..]);let cols=r.w.div_ceil(8);let total=cols*r.h.div_ceil(8);
    let mut o=Outcome{decoded:total,..Outcome::default()};
    let mut cache_scratch=[0u32;64];
    let mut tiles=PartialTiles::new(r);
    let mut at=0;
    while at<total{
        let (skipped,kind)=bs.partial_type(total-at)?;
        at+=skipped;o.partial_types[0]+=skipped as u64;
        if at==total{break;}
        let kind=kind as usize;o.partial_types[kind]+=1;
        let sampled=SAMPLED&&profile.tile(at);
        let d=tiles.next(r,cols,at,skipped);at+=1;
        let changed=match kind{
            0=>false,
            1=>{
                let s=slab.ok_or(Error::Invalid)?;
                let slot=s.slot(d.x,d.y).ok_or(Error::Invalid)?;
                let desc=&s.descriptors[slot];if !desc.dct(layout){return Err(Error::Invalid);}
                partial_dct::<SAMPLED,MODE,ATTR,COMPUTE,ENTROPY,COLOR>(&mut bs,data,desc,d,quant,cache,budget,optimized,target,profile,sampled)?;
                o.dct+=1;true
            }
            2=>{
                let s=slab.ok_or(Error::Invalid)?;
                let slot=s.slot(d.x,d.y).ok_or(Error::Invalid)?;
                let desc=&s.descriptors[slot];if !desc.matched(layout){return Err(Error::Invalid);}
                if s.descriptors.get(desc.reference as usize).is_some_and(|other|other.frame==desc.frame){
                    profile.measure(sampled,Stage::StoreCopy,||clipped_copy(target,usize::from(desc.match_x),usize::from(desc.match_y),d,w,h))?;true
                }else{false}
            }
            3=>{
                let idx=partial_cache_index(&mut bs,||cache.next())?;
                if BORROW{
                                        let pixels=profile.measure(sampled,Stage::CacheLoad,{
                        let scratch=&mut cache_scratch;let cache=&mut *cache;
                        move ||cache.load_borrowed(idx,quant,optimized,budget,scratch)
                    })?;
                    profile.measure(sampled,Stage::StoreWrite,||target.write(d,pixels,8))?;
                }else{
                    let pixels=profile.measure(sampled,Stage::CacheLoad,||cache.load(idx,quant,optimized,budget))?;
                    profile.measure(sampled,Stage::StoreWrite,||target.write(d,&pixels,8))?;
                }
                true
            }
            _=>return Err(Error::Invalid),
        };
        if changed{o.changed+=1;o.changed_pixels+=(d.w*d.h) as u64;}
    }
    bs.marker(b"mvs")?;
    Ok(o)
}

#[cfg(test)]
mod cache_policy_tests{
    use super::*;
    use super::super::state::{DIRECT,HASHED,TWO_WAY,FOUR_WAY,UNCACHED};
    struct Target{pixels:[u32;512]}
    impl Surface for Target{
        fn write(&mut self,r:Rect,p:&[u32],stride:usize)->Result<(),Error>{
            for y in 0..r.h{
                let at=(r.y+y)*32+r.x;
                self.pixels[at..at+r.w].copy_from_slice(&p[y*stride..y*stride+r.w]);
            }Ok(())
        }
        fn copy(&mut self,x:usize,y:usize,r:Rect)->Result<(),Error>{
            let mut tile=[0;64];for j in 0..r.h{tile[j*8..j*8+r.w].copy_from_slice(&self.pixels[(y+j)*32+x..(y+j)*32+x+r.w]);}
            self.write(r,&tile,8)
        }
    }
    fn hex(s:&str)->Vec<u8>{s.as_bytes().chunks_exact(2).map(|b|u8::from_str_radix(std::str::from_utf8(b).unwrap(),16).unwrap()).collect()}
    fn compare<const MODE:u8,const BORROW:bool,const COMPUTE:bool,const ENTROPY:bool,const COLOR:bool>(){
        let mut reference=Decoder::new(32,16,32*1024*1024,false).unwrap();
        let mut candidate=Decoder::<MODE,true,BORROW,COMPUTE,ENTROPY,COLOR>::new_candidate(32,16,32*1024*1024,true).unwrap();
        let mut a=Target{pixels:[0;512]};let mut b=Target{pixels:[0;512]};
        let rect=Rect{x:0,y:0,w:32,h:16};
        let packets=[
            hex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4"),
            hex("01141400050d6008b38aff97a474c4f092d4d36bb398"),
            hex("010e13c00025c9014a1b5d9cc0")];
        for i in 0..60{
            if i%5==0{
                let mut q=[(i+1) as u8;129];q[0]=2;
                assert_eq!(reference.decode(&q,rect,&mut a),candidate.decode(&q,rect,&mut b));
            }
            for packet in &packets{
                let expected=reference.decode(packet,rect,&mut a).unwrap();
                assert_eq!(candidate.decode(packet,rect,&mut b),Ok(expected));
                assert_eq!(a.pixels,b.pixels);
            }
        }
        let sa=reference.stats();let sb=candidate.stats();
        assert_eq!(sa.cache_refs,sb.cache_refs);assert!(sb.cache_refs>0);
        assert_eq!(sa.cache_slots,sb.cache_slots);assert_eq!(sa.invalid_cache_refs,sb.invalid_cache_refs);
        assert_eq!(sb.cache_refs,sb.cache_hits+sb.cache_misses);
        assert_eq!(reference.decode(&[1,0,0,255,255,255],rect,&mut a),
                   candidate.decode(&[1,0,0,255,255,255],rect,&mut b));
        assert!(candidate.retired());assert!(reference.retired());
    }
    #[test]
    fn entropy_candidate_full_ac_matches_scalar_at_all_bit_offsets(){
        fn compare(data:&[u8],offset:u32,threshold:u8){
            let mut a=Bits::new(data);let mut b=Bits::new(data);
            a.read(offset).unwrap();b.read(offset).unwrap();
            let mut expected=[0i16;64];expected[0]=-103;
            let mut actual=expected;
            let reference=full_ac::<false>(&mut a,threshold,&mut expected);
            let candidate=full_ac::<true>(&mut b,threshold,&mut actual);
            assert_eq!((candidate,actual,b.remaining()),(reference,expected,a.remaining()));
        }
        for offset in 0..8 {
            for word in 0..512u32 {
                let mut bytes=[0u8;32];
                bytes[..2].copy_from_slice(&((word<<(7-offset)) as u16).to_be_bytes());
                for threshold in [0,5,6,14,15,63,255] {
                    compare(&bytes,offset,threshold);
                    compare(&bytes[..2],offset,threshold);
                }
                let mut seed=word.wrapping_add(1);
                for byte in &mut bytes[2..] {
                    seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    *byte=(seed>>24) as u8;
                }
                compare(&bytes[..1+word as usize%32],offset,word as u8);
            }
            compare(&[0xff;1100],offset,6);
        }
    }
    #[test]
    fn reused_full_coefficients_match_reference_with_truncated_and_complete_streams(){
        fn check<const E:bool>(){
            let mut rng=0x84b79c31u32;
            let mut previous=[0i16;192];
            for n in 0..8192{
                let mut bytes=[0u8;32];
                for b in &mut bytes{
                    rng=rng.wrapping_mul(1664525).wrapping_add(1013904223);
                    *b=(rng>>24) as u8;
                }
                let len=n%33;
                previous[0]=(rng>>16) as i16;
                previous[64]=rng as i16;
                previous[128]=rng.rotate_left(9) as i16;
                // Every stale luma AC must be discarded, including after EOB.
                previous[1..64].fill((rng as i16)|1);
                let mut actual=previous;
                let mut a=Bits::new(&bytes[..len]);let mut b=Bits::new(&bytes[..len]);
                let expected=full_coeff::<E>(&mut a,15,6,&previous);
                let got=full_coeff_update::<E>(&mut b,15,6,&mut actual);
                assert_eq!(got.map(|v|v.0),expected.as_ref().map(|v|v.0).map_err(|e|*e));
                assert_eq!(a.remaining(),b.remaining());
                if let Ok((_,expected))=expected{
                    let (_,extent)=got.unwrap();
                    assert_eq!(actual,expected);
                    assert!((1..=64).contains(&extent));
                    assert!(actual[extent..64].iter().all(|&v|v==0));
                    assert!(extent==1||actual[extent-1]!=0);
                }
            }
        }
        check::<false>();check::<true>();
    }
    #[test]
    fn partial_prefix_matches_full_coefficients_and_pixels(){
        fn check<const E:bool>(){
            let mut rng=0xa75f9831u32;
            let quant=Quant::default();
            let mut complete=0;
            for n in 0..8192{
                let mut bytes=[0u8;128];
                let mut desc=Descriptor::default();
                for b in &mut bytes{
                    rng=rng.wrapping_mul(1664525).wrapping_add(1013904223);
                    *b=(rng>>24) as u8;
                }
                for (i,v) in desc.y.iter_mut().enumerate(){*v=bytes[i] as i8;}
                desc.threshold=[0,1,6,14,15,63,64,255][n%8];
                desc.cb=bytes[64] as i8;desc.cr=bytes[65] as i8;
                let len=n%129;
                let cr=[0,1,15,20,63,64][n%6];
                let cb=[64,63,20,15,1,0][n%6];
                let mut a=Bits::new(&bytes[..len]);let mut b=Bits::new(&bytes[..len]);
                let expected=partial_coeff::<E,false>(&mut a,&desc,cr,cb);
                let actual=partial_coeff::<E,true>(&mut b,&desc,cr,cb);
                assert_eq!(a.remaining(),b.remaining());
                match(expected,actual){
                    (Ok(x),Ok(y))=>{
                        complete+=1;
                        assert_eq!(x.values,y.values);assert_eq!(x.entry,y.entry);
                        for p in 0..3{
                            assert!((1..=64).contains(&y.extent[p]));
                            assert!(y.values[p*64+y.extent[p]..(p+1)*64].iter().all(|&v|v==0));
                        }
                        let pixels=quant.render(&x.values,false);
                        assert_eq!(quant.render_partial_with::<false>(&y.values,y.extent,false),pixels);
                        assert_eq!(quant.render_partial_with::<true>(&y.values,y.extent,true),pixels);
                    }
                    (Err(x),Err(y))=>assert_eq!(x,y),
                    _=>panic!("partial prefix changed acceptance"),
                }
            }
            assert!(complete>100);
            // Three ZRLs then a 9-bit amplitude at position 49: outside
            // the cached chroma prefix and i8 range, but not the live render.
            let mut bits=Vec::new();let mut count=0;
            let mut put=|value:u32,width:usize|{
                for i in (0..width).rev(){
                    if count%8==0{bits.push(0u8);}
                    bits[count/8]|=(((value>>i)&1) as u8)<<(7-count%8);
                    count+=1;
                }
            };
            put(0,6);put(0,1);
            for _ in 0..3{put(0x7f9,11);}
            put(0xff82,16);put(511,9);put(0xa,4);
            put(0,1);put(0xa,4);
            let mut desc=Descriptor::default();desc.threshold=6;
            let x=partial_coeff::<E,false>(&mut Bits::new(&bits),&desc,64,64).unwrap();
            let y=partial_coeff::<E,true>(&mut Bits::new(&bits),&desc,64,64).unwrap();
            assert_eq!(y.extent,[1,1,50]);assert_eq!(y.values[128+49],511);
            assert_eq!(x.values,y.values);assert_eq!(x.entry,y.entry);
            assert_eq!(quant.render_partial_with::<true>(&y.values,y.extent,true),quant.render(&x.values,false));
        }
        check::<false>();check::<true>();
    }
    #[test]
    fn full_tile_cursor_matches_reference_for_all_phases_and_edges(){
        let (w,h)=(67,39);
        for px in 0..8 {
            for py in 0..8 {
                let slab=Slab::new(px,py,w,h).unwrap();
                for x in (px..w).step_by(8){
                    for y in (py..h).step_by(8){
                        for (rw,rh) in [(1,1),(9,13),(w-x,h-y)]{
                            let r=Rect{x,y,w:rw.min(w-x),h:rh.min(h-y)};
                            let mut cursor=FullTiles::new(r,&slab).unwrap();
                            let cols=r.w.div_ceil(8);
                            for i in 0..cols*r.h.div_ceil(8){
                                let expected=tile(r,cols,i);
                                assert_eq!(cursor.next(),(expected,slab.slot(expected.x,expected.y).unwrap()));
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn partial_tile_cursor_matches_reference_with_skipped_runs(){
        for x in 0..8{
            for y in 0..8{
                for (w,h) in [(1,1),(8,8),(9,13),(64,32),(67,39),(256,128)]{
                    let r=Rect{x,y,w,h};
                    let cols=r.w.div_ceil(8);
                    let total=cols*r.h.div_ceil(8);
                    for pattern in 0..5{
                        let mut cursor=PartialTiles::new(r);
                        let mut at=0;
                        while at<total{
                            let skipped=match pattern{
                                0=>0,1=>at%3,2=>cols,3=>1,_=>(at*17+3)%23,
                            }.min(total-at);
                            at+=skipped;
                            if at==total{break;}
                            assert_eq!(cursor.next(r,cols,at,skipped),tile(r,cols,at));
                            at+=1;
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn partial_header_and_index_match_reference_and_preserve_remaining_bits(){
        // Exercise a buffered absolute index that still requires cache validation.
        let mut fast=Bits::new(&[0xdf,0xff,0xe0,0]);
        fast.peek(19).unwrap();
        assert_eq!(fast.partial_type(1),Ok((0,3)));
        assert_eq!(partial_cache_index(&mut fast,||37),Ok(u16::MAX as usize));
        assert_eq!(fast.remaining(),13);
        for first in 0..=255u8{
            let bytes=[first,0xa5,0x01,0x7e,0x55,0,0,0xff];
            for len in 0..=bytes.len(){
                for offset in 0..=(len*8).min(23){
                    for max in [0usize,1,2,7,32]{
                        for prefill in [false,true]{
                            let mut a=Bits::new(&bytes[..len]);
                            let mut b=Bits::new(&bytes[..len]);
                            a.read(offset as u32).unwrap();
                            b.read(offset as u32).unwrap();
                            if prefill{
                                assert_eq!(a.peek(31),b.peek(31));
                            }
                            let expected=(||->Result<(usize,u32,Option<usize>),Error>{
                                let skipped=a.zero_tiles(max);
                                if skipped==max{return Ok((skipped,0,None));}
                                let kind=a.read(2)?;
                                let index=if kind==3{
                                    Some(if a.bit()?!=0{37}else{a.read(16)? as usize})
                                }else{None};
                                Ok((skipped,kind,index))
                            })();
                            let actual=(||->Result<(usize,u32,Option<usize>),Error>{
                                let (skipped,kind)=b.partial_type(max)?;
                                let index=if kind==3{
                                    Some(partial_cache_index(&mut b,||37)?)
                                }else{None};
                                Ok((skipped,kind,index))
                            })();
                            assert_eq!(actual,expected);
                            assert_eq!(a.remaining(),b.remaining());
                            while a.remaining()>0{
                                let n=a.remaining().min(31) as u32;
                                assert_eq!(a.read(n),b.read(n));
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn combined_headers_preserve_reference_bits_and_errors(){
        for word in 0..=255u8{
            let bytes=[word,0xa5,0x01,0x7e,0x55];
            for len in 0..=bytes.len(){
                for offset in 0..=(len*8).min(7){
                    let mut a=Bits::new(&bytes[..len]);let mut b=Bits::new(&bytes[..len]);
                    a.read(offset as u32).unwrap();b.read(offset as u32).unwrap();
                    let expected: Result<(usize,usize),Error> = a.read(3)
                        .map_err(Error::from)
                        .and_then(|kind|run_length(&mut a).map(|n|(kind as usize,n)));
                    assert_eq!(full_run(&mut b),expected);
                    assert_eq!(a.remaining(),b.remaining());
                    let mut a=Bits::new(&bytes[..len]);let mut b=Bits::new(&bytes[..len]);
                    a.read(offset as u32).unwrap();b.read(offset as u32).unwrap();
                    let expected: Result<usize,Error> = a.bit()
                        .and_then(|flag|if flag!=0{Ok(37)}else{a.read(16).map(|n|n as usize)})
                        .map_err(Error::from);
                    assert_eq!(partial_cache_index(&mut b,||37),expected);
                    assert_eq!(a.remaining(),b.remaining());
                }
            }
        }
    }

    #[test]
    fn cache_policy_packet_reference_pixels_and_retirement(){
        compare::<DIRECT,false,false,false,false>();compare::<HASHED,false,false,false,false>();compare::<TWO_WAY,false,false,false,false>();compare::<FOUR_WAY,false,false,false,false>();compare::<UNCACHED,false,false,false,false>();
        compare::<DIRECT,true,false,false,false>();compare::<HASHED,true,false,false,false>();compare::<TWO_WAY,true,false,false,false>();compare::<FOUR_WAY,true,false,false,false>();compare::<UNCACHED,true,false,false,false>();
    }
    #[test]
    fn color_candidate_packet_reference_pixels_and_retirement(){
        compare::<DIRECT,false,false,false,true>();compare::<DIRECT,true,true,true,true>();
        compare::<HASHED,true,true,true,true>();compare::<FOUR_WAY,true,true,true,true>();
        compare::<UNCACHED,true,true,true,true>();
    }
    #[test]
    fn entropy_candidate_packet_reference_pixels_and_retirement(){
        compare::<DIRECT,false,false,true,false>();compare::<DIRECT,true,true,true,false>();
        compare::<HASHED,true,true,true,false>();compare::<FOUR_WAY,true,true,true,false>();
        compare::<UNCACHED,true,true,true,false>();
    }
    #[test]
    fn compute_candidate_packet_reference_pixels_and_retirement(){
        compare::<DIRECT,false,true,false,false>();compare::<DIRECT,true,true,false,false>();compare::<HASHED,true,true,false,false>();
        compare::<TWO_WAY,true,true,false,false>();compare::<FOUR_WAY,true,true,false,false>();compare::<UNCACHED,true,true,false,false>();
    }

    struct Writer{bytes:Vec<u8>,cur:u8,used:u8}
    impl Writer{
        fn new()->Self{Self{bytes:Vec::new(),cur:0,used:0}}
        fn bits(&mut self,val:u32,n:u32){
            for i in (0..n).rev(){
                self.cur=(self.cur<<1)|(((val>>i)&1) as u8);
                self.used+=1;
                if self.used==8{self.bytes.push(self.cur);self.cur=0;self.used=0;}
            }
        }
        fn marker(mut self)->Vec<u8>{
            self.bits(u32::from(b'm'),8);
            if self.used>0{self.cur<<=8-self.used;self.bytes.push(self.cur);}
            self.bytes
        }
    }
    fn push_run(w:&mut Writer,kind:u32,count:usize){
        assert!(count>=1);
        if count==1{w.bits(kind,3);w.bits(0,1);}
        else if count<=16{w.bits(kind,3);w.bits(1,1);w.bits((count-2) as u32,4);}
        else if count<=144{w.bits(kind,3);w.bits(1,1);w.bits(15,4);w.bits((count-17) as u32,8);}
        else{
            let v=count-17;
            w.bits(kind,3);w.bits(1,1);w.bits(15,4);
            w.bits(((v&127)|128) as u32,8);
            w.bits(((v>>7)&127) as u32,8);
        }
    }

    #[test]
    fn mixed_strips_keep_external_and_cross_strip_matches_clipped_tail_and_abort() {
        let (w,h)=(1152,288);
        let r=Rect{x:64,y:8,w:1024,h:267};
        let id=crate::pixel_store::Identity{session:1,transport:1,geometry:1};
        let store=|| Store::new(id,w,h,64,32,crate::pixel_store::PIXEL_BUDGET).unwrap();
        let (mut scalar,mut fast)=(store(),store());
        let mut reference=Decoder::<DIRECT,false,false,false,false,false>::new_candidate(w,h,32*1024*1024,false).unwrap();
        let mut decoder=Decoder::<HASHED,false,true,true,true,true>::new_candidate(w,h,32*1024*1024,true).unwrap();
        decoder.enable_profile(true);
        let source: Vec<_>=(0..w*h).map(|i|0xff000000|i as u32).collect();
        for dest in [&mut scalar,&mut fast] {
            dest.begin().unwrap();
            dest.write_rect(Rect{x:0,y:0,w,h},&source,w).unwrap();
        }
        let mut head=Writer::new();
        head.bits(0,1);
        for i in 0..128*34 {
            let kind=match i%128 { 0 if i>0=>1, 3|11=>0, 6|7=>1, _=>2 };
            push_run(&mut head,kind,1);
        }
        let header=head.marker();
        let offset=6+header.len();
        let mut packet=vec![0,12,24,0,(offset>>8) as u8,offset as u8];
        packet.extend(header);
        packet.push(b'm');
        assert_eq!(reference.decode(&packet,r,&mut scalar).unwrap(),
                   decoder.decode(&packet,r,&mut fast).unwrap());
        let profile=decoder.profile_stats();
        assert_eq!(profile[10],1);
        assert_eq!(&profile[52..56],&[4352,3584,3584,4]);
        let (mut a,mut b)=(vec![0;w],vec![0;w]);
        for y in 0..h {
            scalar.read_row(0,y,&mut a).unwrap();
            fast.read_row(0,y,&mut b).unwrap();
            assert_eq!(a,b,"row {y}");
        }
        scalar.commit(true).unwrap();
        fast.commit(true).unwrap();
        let reader=fast.reader();
        let held=reader.acquire().unwrap();
        fast.begin().unwrap();
        fast.write_rect(Rect{x:64,y:0,w:8,h:8},&[0;64],8).unwrap();
        *packet.last_mut().unwrap()^=0x80;
        assert!(decoder.decode(&packet,r,&mut fast).is_err());
        assert!(decoder.retired());
        fast.abort().unwrap();
        assert!(reader.acquire().is_none());
        held.apply(None,1,|rect,pixels| {
            if rect.x==64 && rect.y==0 {assert_eq!(pixels[0],source[64]);}
            Ok::<_,()>(())
        }).unwrap();
        let sequence=held.sequence();
        drop(held);
        assert_eq!(reader.acquire().unwrap().sequence(),sequence);
    }

    #[test]
    fn new_alignment_slab_reclaims_strip_space_before_coefficient_cache_is_needed(){
        let (w,h)=(1024,384);
        let coefficient=Cache::<HASHED,false,true,true>::coefficient_budget();
        let budget=FIXED_BYTES+Slab::required(0,0,w,h)+Slab::required(1,0,w,h)+coefficient;
        let id=crate::pixel_store::Identity{session:1,transport:1,geometry:1};
        let mut store=Store::new(id,w,h,64,32,crate::pixel_store::PIXEL_BUDGET).unwrap();
        let mut decoder=Decoder::<HASHED,false,true,true,true,true>::new_candidate(w,h,budget,true).unwrap();
        let white=|count|{
            let mut head=Writer::new();
            head.bits(0,1);
            push_run(&mut head,0,count);
            let header=head.marker();
            let mut packet=vec![0,12,24,0,0,(6+header.len()) as u8];
            packet.extend(header);
            packet.push(b'm');
            packet
        };
        store.begin().unwrap();
        decoder.decode(&white((w/8)*(h/8)),Rect{x:0,y:0,w,h},&mut store).unwrap();
        store.commit(true).unwrap();
        assert_ne!(decoder.strip.bytes(),0);
        store.begin().unwrap();
        decoder.decode(&white(1),Rect{x:1,y:0,w:8,h:8},&mut store).unwrap();
        assert_eq!(decoder.strip.bytes(),0);
        assert_eq!(decoder.cache_budget(),coefficient);
        assert_eq!(decoder.stats().slab_count,2);
        store.commit(true).unwrap();
    }

    #[test]
    fn full_dense_matches_reference_across_all_eight_tile_types_including_next_slot_cache(){
        // First seed 8 cache entries using the proven valid Full+Partial fixture pair.
        let (w,h)=(1024usize,512usize); // 128 x 64 = 8192 tiles (>= 4096 -> enters full_dense)
        let id=crate::pixel_store::Identity{session:1,transport:1,geometry:1};
        let mut s_ref=Store::new(id,w,h,64,32,crate::pixel_store::PIXEL_BUDGET).unwrap();
        let mut s_fast=Store::new(id,w,h,64,32,crate::pixel_store::PIXEL_BUDGET).unwrap();
        let mut d_ref=Decoder::<DIRECT,false,false,false,false,false>::new_candidate(w,h,32*1024*1024,false).unwrap();
        let mut d_fast=Decoder::<HASHED,false,true,true,true,true>::new_candidate(w,h,32*1024*1024,true).unwrap();
        let seed_full=hex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
        let seed_partial=hex("01141400050d6008b38aff97a474c4f092d4d36bb398");
        let seed_r=Rect{x:0,y:0,w:32,h:16};
        for _ in 0..8{
            s_ref.begin().unwrap();d_ref.decode(&seed_full,seed_r,&mut s_ref).unwrap();d_ref.decode(&seed_partial,seed_r,&mut s_ref).unwrap();s_ref.commit(false).unwrap();
            s_fast.begin().unwrap();d_fast.decode(&seed_full,seed_r,&mut s_fast).unwrap();d_fast.decode(&seed_partial,seed_r,&mut s_fast).unwrap();s_fast.commit(false).unwrap();
        }
        assert!(d_fast.stats().cache_slots>=8);

        // Build a 1024x512 (8192 tiles) Full packet containing ALL 8 tile kinds (0..=7):
        // - Strip 0 (512 tiles = 1 full 64x32 block row) + 136 tiles: Type 5 DCT (last tile thresh=0)
        // - Kind 0 (white x3), Kind 1 (match left x2), Kind 2 (match up x2),
        //   Kind 3 (mono bitmap x1), Kind 4 (solid + 2-color bitmap x2),
        //   Kind 6 (explicit cache ref slot 1), Kind 7 (next-slot cache ref -> slots 2, 3, 4!),
        // - Aligned 8-tile Type 5 row (count=8, thresh=1 -> exercises while count>=8),
        // - Next 64x32 strip starting with repeat=1 on tile 0 (checks last_threshold sync),
        // - Remaining tiles filled with Type 5 + trailing Kind 6 and Kind 7.
        let mut head=Writer::new();
        let mut body=Writer::new();
        head.bits(0,1); // header leading bit
        let write_dct=|body:&mut Writer,repeat:bool,thresh:u32,dc_diff:u32|{
            if repeat{body.bits(1,1);return;}
            body.bits(0,1); // non-repeat
            body.bits(0,1); // dc_mode=0 (update cb,cr)
            body.bits(thresh,1);
            body.bits(0,2); // d_cb = 0 (2-bit code 00)
            body.bits(0,2); // d_cr = 0 (2-bit code 00)
            if dc_diff==0{body.bits(0,2);}else{body.bits(0b010,3);} // d_y = 0 (00) or +1 (010)
            body.bits(0b0010,4); // EOB
        };
        let mut tiles_written=0usize;
        // 1) Full 64x32 block row (128 * 4 = 512 tiles) + 136 extra tiles of Type 5 (last has thresh=0)
        push_run(&mut head,5,648);
        for i in 0..648{write_dct(&mut body,i%17==16,if i==647{0}else{(i&1) as u32},(i%3) as u32);}
        tiles_written+=648;
        // 2) Kinds 0,1,2,3,4,6,7,7,7,0,0 (16 tiles -> col 24, x=192, aligned to 64px)
        push_run(&mut head,0,3); tiles_written+=3;
        push_run(&mut head,1,2); tiles_written+=2;
        push_run(&mut head,2,2); tiles_written+=2;
        push_run(&mut head,3,1); body.bits(0xfe,8); body.bits(0xaa,8); tiles_written+=1;
        push_run(&mut head,4,2);
        body.bits(0,1); body.bits(0,1); body.bits(0x40,8); body.bits(0x20,6); body.bits(0x20,6); // solid
        body.bits(1,1); body.bits(0,1); body.bits(0x50,8); body.bits(0x10,6); body.bits(0x30,6);
        body.bits(0x20,8); body.bits(0x20,6); body.bits(0x20,6); body.bits(0xff,8); // 2-color bitmap
        tiles_written+=2;
        push_run(&mut head,6,1); body.bits(1,16); tiles_written+=1; // explicit slot 1
        push_run(&mut head,7,3); tiles_written+=3; // next-slot cache refs: 2, 3, 4!
        push_run(&mut head,0,2); tiles_written+=2; // total now 664 (row 5, col 24 -> 24%8==0)
        // 3) Aligned 8-tile Type 5 row (count=8) with thresh=1, then pad to row 8 (y=64 -> tile 1024)
        push_run(&mut head,5,8);
        for _ in 0..8{write_dct(&mut body,false,1,1);}
        tiles_written+=8;
        let to_strip=1024-tiles_written;
        push_run(&mut head,0,to_strip); tiles_written+=to_strip;
        // 4) Strip at y=64 starting with repeat=1 on tile 0 (tests last_threshold/last_extent sync!),
        //    followed by remaining Type 5 tiles and a trailing Kind 6 + Kind 7!
        let remaining=8192-tiles_written;
        push_run(&mut head,5,remaining-2);
        write_dct(&mut body,true,0,0); // repeat of previous aligned 8-tile row!
        for i in 1..(remaining-2){write_dct(&mut body,i%13==0,(i&1) as u32,(i%2) as u32);}
        push_run(&mut head,6,1); body.bits(2,16);
        push_run(&mut head,7,1);
        let h_bytes=head.marker();
        let b_bytes=body.marker();
        let offset=6+h_bytes.len();
        let mut pkt=vec![0u8,12,24,((offset>>16)&0xff) as u8,((offset>>8)&0xff) as u8,(offset&0xff) as u8];
        pkt.extend_from_slice(&h_bytes);
        pkt.extend_from_slice(&b_bytes);

        let full_r=Rect{x:0,y:0,w,h};
        s_ref.begin().unwrap();
        let o_ref=d_ref.decode(&pkt,full_r,&mut s_ref).unwrap();
        s_fast.begin().unwrap();
        let o_fast=d_fast.decode(&pkt,full_r,&mut s_fast).unwrap();
        assert_eq!(o_fast.decoded,o_ref.decoded);
        assert_eq!(o_fast.dct,o_ref.dct);
        assert_eq!(o_fast.full_types,o_ref.full_types);
        assert_eq!(o_fast.full_types[7],4);
        assert_eq!(&d_fast.profile_stats()[52..56],&[8192,8192,2048,8]);
        assert_eq!(d_fast.stats().cache_refs,d_ref.stats().cache_refs);
        assert_eq!(s_fast.traffic().written_bytes,s_ref.traffic().written_bytes);
        // Verify descriptor threshold at (0, 64) matches reference (must be 24 from aligned row, not 12).
        let slot_ref=d_ref.slabs[0].as_ref().unwrap().slot(0,64).unwrap();
        let slot_fast=d_fast.slabs[0].as_ref().unwrap().slot(0,64).unwrap();
        assert_eq!(d_fast.slabs[0].as_ref().unwrap().descriptors[slot_fast].threshold,
                   d_ref.slabs[0].as_ref().unwrap().descriptors[slot_ref].threshold);
        assert_eq!(d_fast.slabs[0].as_ref().unwrap().descriptors[slot_fast].threshold,24);
        let (mut ra,mut rb)=(vec![0u32;w],vec![0u32;w]);
        for y in 0..h{
            s_ref.read_row(0,y,&mut ra).unwrap();
            s_fast.read_row(0,y,&mut rb).unwrap();
            assert_eq!(rb,ra,"row {y} mismatch");
        }
        s_ref.commit(true).unwrap();
        s_fast.commit(true).unwrap();
    }
}

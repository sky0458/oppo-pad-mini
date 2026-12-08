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
//! Transport-scoped state: compact phase slabs, mandatory coefficient ring,
//! optional rendered cache. Allocations are bounded and reader-owned.
use super::packet::Error;
use super::render::Quant;
use std::mem::size_of;

const SLOTS:usize=65_000;
const RENDER_SLOTS:usize=16_384;
pub const ENTRY:usize=99;
const DCT:u8=1;
const MATCH:u8=2;
const NO_SLOT:u32=u32::MAX;
pub const FIXED_BYTES:usize=16*1024;

fn allocate<T:Clone>(n:usize,value:T)->Result<Vec<T>,Error>{
    let mut v=Vec::new();
    v.try_reserve_exact(n).map_err(|_|Error::Budget)?;
    v.resize(n,value);
    Ok(v)
}

#[derive(Clone,Copy)]
#[repr(C)]
pub struct Descriptor {
    pub y:[i8;64],
    pub frame:u32,
    pub layout:u32,
    pub reference:u32,
    pub match_x:u16,
    pub match_y:u16,
    pub threshold:u8,
    pub cb:i8,
    pub cr:i8,
    flags:u8,
}
impl Default for Descriptor {
    fn default()->Self{Self{y:[0;64],frame:0,layout:0,reference:NO_SLOT,
        match_x:0,match_y:0,threshold:0,cb:0,cr:0,flags:0}}
}
impl Descriptor {
    pub fn begin_full(&mut self,frame:u32,layout:u32){
        self.frame=frame;self.layout=layout;self.reference=NO_SLOT;self.flags&=!MATCH;
        // Preserve DCT descriptor semantics of the Java reference.
    }
    pub fn record_match(&mut self,slot:Option<usize>,x:usize,y:usize){
        self.reference=slot.map_or(NO_SLOT,|i|i as u32);
        self.match_x=x as u16;self.match_y=y as u16;self.flags|=MATCH;
    }
    pub fn record_dct(&mut self,threshold:u8,coeff:&[i16;192]){
        self.threshold=threshold;
        for (dst,&v) in self.y.iter_mut().zip(&coeff[..64]){*dst=v as i8;}
        self.cb=coeff[64] as i8;self.cr=coeff[128] as i8;self.flags|=DCT;
    }
    pub fn valid(&self,layout:u32)->bool{self.frame!=0&&self.layout==layout}
    pub fn dct(&self,layout:u32)->bool{self.valid(layout)&&self.flags&DCT!=0}
    pub fn matched(&self,layout:u32)->bool{self.valid(layout)&&self.flags&MATCH!=0&&self.reference!=NO_SLOT}
}

pub struct Slab {
    px:usize,py:usize,cols:usize,rows:usize,
    pub descriptors:Vec<Descriptor>,
}
impl Slab {
    fn geometry(px:usize,py:usize,w:usize,h:usize)->(usize,usize){
        (w.saturating_sub(px).div_ceil(8),h.saturating_sub(py).div_ceil(8))
    }
    pub fn required(px:usize,py:usize,w:usize,h:usize)->usize{
        let (cols,rows)=Self::geometry(px,py,w,h);
        cols*rows*size_of::<Descriptor>()
    }
    pub fn new(px:usize,py:usize,w:usize,h:usize)->Result<Self,Error>{
        let (cols,rows)=Self::geometry(px,py,w,h);
        Ok(Self{px,py,cols,rows,descriptors:allocate(cols*rows,Descriptor::default())?})
    }
    pub fn bytes(&self)->usize{self.descriptors.capacity()*size_of::<Descriptor>()}
    #[inline]
    pub fn slot(&self,x:usize,y:usize)->Option<usize>{
        let col=x.checked_sub(self.px)?/8;let row=y.checked_sub(self.py)?/8;
        (col<self.cols&&row<self.rows).then_some(row*self.cols+col)
    }
}
#[derive(Clone,Copy)]
struct RenderLine{slot:u32,generation:u32,pixels:[u32;64]}
impl Default for RenderLine{
    fn default()->Self{Self{slot:0,generation:0,pixels:[0;64]}}
}
#[derive(Default)]
pub struct Cache{
    coeff:Vec<[i8;ENTRY]>,
    render:Vec<RenderLine>,
    write:usize,last:usize,inserts:u64,
    pub refs:u64,pub hits:u64,pub misses:u64,pub invalid_refs:u64,
}
impl Cache{
    pub fn bytes(&self)->usize{
        self.coeff.capacity()*ENTRY+self.render.capacity()*size_of::<RenderLine>()
    }
    pub fn populated(&self)->usize{self.inserts.min((SLOTS-1) as u64) as usize}
    pub fn next(&self)->usize{if self.last>=SLOTS-1{1}else{self.last+1}}
    pub fn invalidate_render(&mut self){for line in &mut self.render{line.slot=0;}}
    pub fn insert(&mut self,entry:[i8;ENTRY],budget:usize)->Result<(),Error>{
        if self.coeff.is_empty(){
            if SLOTS*ENTRY>budget.saturating_sub(self.bytes()){return Err(Error::Budget);}
            self.coeff=allocate(SLOTS,[0;ENTRY])?;
        }
        self.write=if self.write>=SLOTS-1{1}else{self.write+1};
        self.inserts=self.inserts.saturating_add(1);
        self.coeff[self.write]=entry;
        if let Some(line)=self.render.get_mut(self.write&(RENDER_SLOTS-1)){
            if line.slot==self.write as u32{line.slot=0;}
        }
        Ok(())
    }
    pub fn load(&mut self,idx:usize,quant:&Quant,optimized:bool,budget:usize)->Result<[u32;64],Error>{
        if idx==0||idx>=SLOTS||idx>self.populated()||self.coeff.is_empty(){
            self.invalid_refs+=1;return Err(Error::Invalid);
        }
        self.refs+=1;
        // Render cache is optional. Never consume the mandatory coefficient budget.
        if self.render.is_empty()&&RENDER_SLOTS*size_of::<RenderLine>()<=budget.saturating_sub(self.bytes()){
            if let Ok(v)=allocate(RENDER_SLOTS,RenderLine::default()){self.render=v;}
        }
        let line=idx&(RENDER_SLOTS-1);
        self.last=idx;
        if let Some(hit)=self.render.get(line){
            if hit.slot==idx as u32&&hit.generation==quant.generation(){
                self.hits+=1;return Ok(hit.pixels);
            }
        }
        self.misses+=1;
        let entry=&self.coeff[idx];
        let mut coeff=[0i16;192];
        for i in 0..64{coeff[i]=i16::from(entry[i]);}
        for i in 0..15{coeff[128+i]=i16::from(entry[64+i]);}
        for i in 0..20{coeff[64+i]=i16::from(entry[79+i]);}
        let pixels=quant.render(&coeff,optimized);
        if let Some(target)=self.render.get_mut(line){
            *target=RenderLine{slot:idx as u32,generation:quant.generation(),pixels};
        }
        Ok(pixels)
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn ring_wrap_and_quant_generation_and_budget(){
        let mut c=Cache::default();
        let mut q=Quant::default();
        assert_eq!(c.load(1,&q,true,32*1024*1024),Err(Error::Invalid));
        assert_eq!(c.insert([0;ENTRY],1),Err(Error::Budget));
        let budget=32*1024*1024;
        for _ in 0..SLOTS-1{c.insert([0;ENTRY],budget).unwrap();}
        assert_eq!(c.populated(),SLOTS-1);
        assert_eq!(c.load(SLOTS-1,&q,true,budget).unwrap(),[0xff808080;64]);
        assert_eq!(c.next(),1);
        c.load(SLOTS-1,&q,true,budget).unwrap();assert_eq!(c.hits,1);
        let mut entry=[0;ENTRY];entry[0]=10;
        c.insert(entry,budget).unwrap();
        let p=c.load(1,&q,true,budget).unwrap();
        assert_eq!(p,[0xff949494;64]);
        let mut packet=[1;129];packet[0]=2;assert!(q.update(&packet));
        assert_ne!(c.load(1,&q,true,budget).unwrap(),p);
        assert!(c.bytes()<=budget);
    }
}

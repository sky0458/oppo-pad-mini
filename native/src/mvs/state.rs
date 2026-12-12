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
    pub(crate) fn row_stride(&self)->usize{self.cols}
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
/// Compile-time render policies; mode 0 remains the production reference.
pub const DIRECT:u8=0;
pub const HASHED:u8=1;
pub const TWO_WAY:u8=2;
pub const FOUR_WAY:u8=4;
pub const UNCACHED:u8=255;
#[derive(Clone,Copy,Debug,Default,PartialEq,Eq)]
pub struct CacheAttribution{
    pub empty:u64,pub other_tag:u64,pub stale_quant:u64,pub unavailable:u64,
    pub overwrite_invalidations:u64,pub wrap_invalidations:u64,
}
#[derive(Default)]
pub struct Cache<const MODE:u8=0,const ATTR:bool=false,const COMPUTE:bool=false,const COLOR:bool=false>{
    coeff:Vec<[i8;ENTRY]>,
    render:Vec<RenderLine>,
    write:usize,last:usize,inserts:u64,
    pub hits:u64,pub misses:u64,pub invalid_refs:u64,
    causes:CacheAttribution,replacement:u32,
}
impl<const MODE:u8,const ATTR:bool,const COMPUTE:bool,const COLOR:bool> Cache<MODE,ATTR,COMPUTE,COLOR>{
    #[inline]
    fn ways()->usize{match MODE{TWO_WAY=>2,FOUR_WAY=>4,_=>1}}
    #[inline]
    fn set(idx:usize)->usize{
        let ways=Self::ways();
        let key=if MODE==HASHED{idx^(idx>>14)}else{idx};
        (key&(RENDER_SLOTS/ways-1))*ways
    }
    /// Valid references are partitioned into hits and misses. Invalid
    /// references never contribute; derive the total only at observation.
    pub fn refs(&self)->u64{self.hits.wrapping_add(self.misses)}
    pub fn attribution(&self)->CacheAttribution{self.causes}
    pub fn render_bytes(&self)->usize{self.render.capacity()*size_of::<RenderLine>()}
    pub fn render_entries(&self)->usize{self.render.len()}
    pub fn coefficient_budget()->usize{SLOTS*ENTRY}
    pub fn render_budget()->usize{RENDER_SLOTS*size_of::<RenderLine>()}
    /// Only called on a candidate miss in a full current-generation set.
    /// No per-set replacement allocation; deterministic high-bit LCG choice.
    fn victim(&mut self)->usize{
        self.replacement=self.replacement.wrapping_mul(1664525).wrapping_add(1013904223);
        ((self.replacement>>24) as usize)&(Self::ways()-1)
    }
    pub fn bytes(&self)->usize{
        self.coeff.capacity()*ENTRY+self.render.capacity()*size_of::<RenderLine>()
    }
    pub fn populated(&self)->usize{self.inserts.min((SLOTS-1) as u64) as usize}
    pub fn next(&self)->usize{if self.last>=SLOTS-1{1}else{self.last+1}}
    pub fn invalidate_render(&mut self){
        for line in &mut self.render{
            if ATTR&&line.slot!=0{self.causes.wrap_invalidations+=1;}
            line.slot=0;
        }
    }
    pub fn insert(&mut self,entry:[i8;ENTRY],budget:usize)->Result<(),Error>{
        if self.coeff.is_empty(){
            if SLOTS*ENTRY>budget.saturating_sub(self.bytes()){return Err(Error::Budget);}
            self.coeff=allocate(SLOTS,[0;ENTRY])?;
        }
        self.write=if self.write>=SLOTS-1{1}else{self.write+1};
        self.inserts=self.inserts.saturating_add(1);
        self.coeff[self.write]=entry;
        if MODE==DIRECT || MODE==HASHED{
            if let Some(line)=self.render.get_mut(Self::set(self.write)){
                if line.slot==self.write as u32{
                    line.slot=0;
                    if ATTR{self.causes.overwrite_invalidations+=1;}
                }
            }
        }else if MODE!=UNCACHED{
            let start=Self::set(self.write);
            if let Some(lines)=self.render.get_mut(start..start+Self::ways()){
                for line in lines{
                    if line.slot==self.write as u32{
                        line.slot=0;
                        if ATTR{self.causes.overwrite_invalidations+=1;}
                    }
                }
            }
        }
        Ok(())
    }
    pub fn load(&mut self,idx:usize,quant:&Quant,optimized:bool,budget:usize)->Result<[u32;64],Error>{
        if idx==0||idx>=SLOTS||idx>self.populated()||self.coeff.is_empty(){
            self.invalid_refs+=1;return Err(Error::Invalid);
        }
        // Render cache is optional. Never consume the mandatory coefficient budget.
        if MODE!=UNCACHED&&self.render.is_empty()&&Self::render_budget()<=budget.saturating_sub(self.bytes()){
            if let Ok(v)=allocate(RENDER_SLOTS,RenderLine::default()){
                // Charge actual capacity even on allocators that over-reserve.
                if v.capacity()*size_of::<RenderLine>()<=Self::render_budget(){self.render=v;}
            }
        }
        self.last=idx;
        let generation=quant.generation();
        let line=if MODE==DIRECT {
            let line=idx&(RENDER_SLOTS-1);
            if let Some(hit)=self.render.get(line){
                if hit.slot==idx as u32&&hit.generation==generation{
                    self.hits+=1;return Ok(hit.pixels);
                }
                if ATTR{
                    if hit.slot==0{self.causes.empty+=1;}
                    else if hit.slot==idx as u32{self.causes.stale_quant+=1;}
                    else{self.causes.other_tag+=1;}
                }
            }else if ATTR{self.causes.unavailable+=1;}
            line
        }else{
            let start=Self::set(idx);
            if let Some(lines)=self.render.get(start..start+Self::ways()){
                let mut same=None;let mut vacant=None;
                for (i,hit) in lines.iter().enumerate(){
                    if hit.slot==idx as u32{
                        if hit.generation==generation{
                            self.hits+=1;return Ok(hit.pixels);
                        }
                        same=Some(i);
                    }
                    if vacant.is_none()&&(hit.slot==0||hit.generation!=generation){vacant=Some(i);}
                }
                if ATTR{
                    if same.is_some(){self.causes.stale_quant+=1;}
                    else if lines.iter().any(|v|v.slot==0){self.causes.empty+=1;}
                    else{self.causes.other_tag+=1;}
                }
                // Replace an existing stale matching tag before reusing another
                // slot, so each logical slot has at most one rendered copy.
                start+match same.or(vacant){Some(i)=>i,None=>self.victim()}
            }else{
                if ATTR{self.causes.unavailable+=1;}
                start
            }
        };
        self.misses+=1;
        let entry=&self.coeff[idx];
        let pixels=if COMPUTE{quant.render_packed_with::<COLOR>(entry,optimized)}else{
            let mut coeff=[0i16;192];
            for i in 0..64{coeff[i]=i16::from(entry[i]);}
            for i in 0..15{coeff[128+i]=i16::from(entry[64+i]);}
            for i in 0..20{coeff[64+i]=i16::from(entry[79+i]);}
            quant.render_with::<COLOR>(&coeff,optimized)
        };
        if let Some(target)=self.render.get_mut(line){
            *target=RenderLine{slot:idx as u32,generation:quant.generation(),pixels};
        }
        Ok(pixels)
    }

    /// A cache hit or cached miss lends the stored pixels for one write.
    /// No mutation of Cache or scratch is possible until the borrow ends.
    #[inline]
    pub fn load_borrowed<'a>(&'a mut self,idx:usize,quant:&Quant,optimized:bool,budget:usize,
                            scratch:&'a mut [u32;64])->Result<&'a [u32;64],Error>{
        // Valid nonzero cache tags are installed only after coefficient
        // validation, and every overwrite invalidates its matching tag.
        // A matching generation therefore proves a valid reference without
        // entering allocation, miss rendering, or generic replacement code.
        if (MODE==DIRECT || MODE==HASHED) && idx!=0 && idx<SLOTS {
            let line=Self::set(idx);
            if self.render.get(line).is_some_and(|hit|
                hit.slot==idx as u32 && hit.generation==quant.generation()) {
                self.hits+=1;
                self.last=idx;
                return Ok(&self.render[line].pixels);
            }
        }
        match self.resolve(idx,quant,optimized,budget,scratch)?{
            Some(line)=>Ok(&self.render[line].pixels),
            None=>Ok(scratch),
        }
    }
    // Keep the much larger validated allocation/miss path out of the
    // borrowed single-way hit path. Dense misses are not assumed cold.
    // The value-returning reference remains available for differential tests.
    #[inline(never)]
    fn resolve(&mut self,idx:usize,quant:&Quant,optimized:bool,budget:usize,scratch:&mut [u32;64])->Result<Option<usize>,Error>{
        if idx==0||idx>=SLOTS||idx>self.populated()||self.coeff.is_empty(){
            self.invalid_refs+=1;return Err(Error::Invalid);
        }
        // Render cache is optional. Never consume the mandatory coefficient budget.
        if MODE!=UNCACHED&&self.render.is_empty()&&Self::render_budget()<=budget.saturating_sub(self.bytes()){
            if let Ok(v)=allocate(RENDER_SLOTS,RenderLine::default()){
                // Charge actual capacity even on allocators that over-reserve.
                if v.capacity()*size_of::<RenderLine>()<=Self::render_budget(){self.render=v;}
            }
        }
        self.last=idx;
        let generation=quant.generation();
        // Only load_borrowed calls this resolver. For valid single-way
        // references its fast path has already excluded a hit, and the only
        // intervening mutation can allocate an empty render table. Rechecking
        // a tag here is redundant. Retain attribution for diagnostic modes.
        let line=if MODE==DIRECT || MODE==HASHED {
            let line=Self::set(idx);
            debug_assert!(!self.render.get(line).is_some_and(|hit|
                hit.slot==idx as u32&&hit.generation==generation));
            if ATTR{
                if let Some(hit)=self.render.get(line){
                    if hit.slot==0{self.causes.empty+=1;}
                    else if hit.slot==idx as u32{self.causes.stale_quant+=1;}
                    else{self.causes.other_tag+=1;}
                }else{self.causes.unavailable+=1;}
            }
            line
        }else{
            let start=Self::set(idx);
            if let Some(lines)=self.render.get(start..start+Self::ways()){
                let mut same=None;let mut vacant=None;
                for (i,hit) in lines.iter().enumerate(){
                    if hit.slot==idx as u32{
                        if hit.generation==generation{
                            self.hits+=1;return Ok(Some(start+i));
                        }
                        same=Some(i);
                    }
                    if vacant.is_none()&&(hit.slot==0||hit.generation!=generation){vacant=Some(i);}
                }
                if ATTR{
                    if same.is_some(){self.causes.stale_quant+=1;}
                    else if lines.iter().any(|v|v.slot==0){self.causes.empty+=1;}
                    else{self.causes.other_tag+=1;}
                }
                // Replace an existing stale matching tag before reusing another
                // slot, so each logical slot has at most one rendered copy.
                start+match same.or(vacant){Some(i)=>i,None=>self.victim()}
            }else{
                if ATTR{self.causes.unavailable+=1;}
                start
            }
        };
        self.misses+=1;
        let entry=&self.coeff[idx];
        if let Some(target)=self.render.get_mut(line){
            // Write directly into the selected cache line rather than assemble
            // a second RenderLine. Publish its tag after the complete render.
            target.pixels=Self::render_entry(entry,quant,optimized);
            target.slot=idx as u32;
            target.generation=generation;
            Ok(Some(line))
        }else{
            *scratch=Self::render_entry(entry,quant,optimized);
            Ok(None)
        }
    }

    #[inline]
    fn render_entry(entry:&[i8;ENTRY],quant:&Quant,optimized:bool)->[u32;64]{
        if COMPUTE{quant.render_packed_with::<COLOR>(entry,optimized)}else{
            let mut coeff=[0i16;192];
            for i in 0..64{coeff[i]=i16::from(entry[i]);}
            for i in 0..15{coeff[128+i]=i16::from(entry[64+i]);}
            for i in 0..20{coeff[64+i]=i16::from(entry[79+i]);}
            quant.render_with::<COLOR>(&coeff,optimized)
        }
    }

}
#[cfg(test)]
mod tests{
    use super::*;
    fn differential<const MODE:u8>(){
        let mut c=Cache::<MODE,true>::default();
        let mut oracle=Cache::<UNCACHED,false>::default();
        let mut q=Quant::default();
        let budget=Cache::<MODE,true>::coefficient_budget()+Cache::<MODE,true>::render_budget();
        for i in 1..SLOTS{
            let mut entry=[0;ENTRY];entry[0]=(i%47) as i8-23;entry[1]=(i%7) as i8;
            entry[64]=(i%13) as i8;entry[79]=(i%17) as i8;
            c.insert(entry,budget).unwrap();oracle.insert(entry,budget).unwrap();
        }
        let mut seed=0x12345678u32;
        for i in 0..2048{
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            let idx=if i%3==0{1+(i%4)*16384}else if i%3==1{c.next()}else{1+(seed as usize%(SLOTS-1))};
            assert_eq!(c.next(),oracle.next());
            assert_eq!(c.load(idx,&q,true,budget),oracle.load(idx,&q,false,budget));
            if i%17==0{
                let mut entry=[0;ENTRY];entry[0]=i as i8;
                c.insert(entry,budget).unwrap();oracle.insert(entry,budget).unwrap();
            }
            if i%113==0{
                let mut packet=[(i%255) as u8;129];packet[0]=2;assert!(q.update(&packet));
            }
            if i%127==0{c.invalidate_render();oracle.invalidate_render();}
        }
        // Explicitly exercise cache generation wrap handling and exact overwritten tag.
        c.load(1,&q,true,budget).unwrap();c.invalidate_render();
        assert_eq!(c.load(1,&q,true,budget),oracle.load(1,&q,false,budget));
        assert_eq!(c.load(0,&q,true,budget),Err(Error::Invalid));
        assert_eq!(c.load(SLOTS,&q,true,budget),Err(Error::Invalid));
        assert_eq!(c.refs(),c.hits+c.misses);
        let s=c.attribution();assert_eq!(c.misses,s.empty+s.other_tag+s.stale_quant+s.unavailable);
        assert!(c.bytes()<=budget);
        assert_eq!(c.render_entries(),if MODE==UNCACHED{0}else{RENDER_SLOTS});
    }

    #[test]
    fn single_way_borrowed_resolver_preserves_attribution_and_budget(){
        fn check<const M:u8>(){
            let mut cache=Cache::<M,true,true,true>::default();
            let mut oracle=Cache::<M,true,true,true>::default();
            let mut q=Quant::default();
            let minimum=Cache::<M,true,true,true>::coefficient_budget();
            let full=minimum+Cache::<M,true,true,true>::render_budget();
            let mut scratch=[0;64];
            for i in 1..SLOTS{
                let mut entry=[0i8;ENTRY];entry[0]=(i%47) as i8-23;
                entry[1]=(i%13) as i8;entry[79]=(i%19) as i8;
                cache.insert(entry,minimum).unwrap();oracle.insert(entry,minimum).unwrap();
            }
            let mut seed=0x26d15c11u32;
            for i in 0..4096{
                let budget=if i<8{minimum}else{full};
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let idx=match i%5{0=>1,1=>16385,2=>32769,3=>cache.next(),_=>1+seed as usize%(SLOTS-1)};
                assert_eq!(*cache.load_borrowed(idx,&q,true,budget,&mut scratch).unwrap(),
                           oracle.load(idx,&q,true,budget).unwrap());
                assert_eq!(cache.next(),oracle.next());
                assert_eq!((cache.refs(),cache.hits,cache.misses,cache.attribution()),
                           (oracle.refs(),oracle.hits,oracle.misses,oracle.attribution()));
                if i%127==0{
                    let mut p=[i as u8;129];p[0]=2;assert!(q.update(&p));
                }
                if i%11==0{
                    let mut entry=[0;ENTRY];entry[0]=seed as i8;
                    cache.insert(entry,budget).unwrap();oracle.insert(entry,budget).unwrap();
                }
            }
            for idx in [0,SLOTS,usize::MAX]{
                assert_eq!(cache.load_borrowed(idx,&q,true,full,&mut scratch),Err(Error::Invalid));
                assert_eq!(oracle.load(idx,&q,true,full),Err(Error::Invalid));
            }
            assert_eq!(cache.invalid_refs,oracle.invalid_refs);
            assert!(cache.bytes()<=full);
        }
        check::<DIRECT>();check::<HASHED>();
    }

    #[test]
    fn reference_total_counts_only_valid_loads_across_borrowed_and_value_routes(){
        let mut c=Cache::<HASHED,true,true,true>::default();
        let mut q=Quant::default();
        let budget=Cache::<HASHED,true,true,true>::coefficient_budget()
            +Cache::<HASHED,true,true,true>::render_budget();
        let mut scratch=[0;64];
        assert_eq!(c.load_borrowed(1,&q,true,budget,&mut scratch),Err(Error::Invalid));
        c.insert([0;ENTRY],budget).unwrap();
        c.load_borrowed(1,&q,true,budget,&mut scratch).unwrap();
        c.load(1,&q,true,budget).unwrap();
        let mut packet=[8;129];packet[0]=2;assert!(q.update(&packet));
        c.load(1,&q,true,budget).unwrap();
        c.load_borrowed(1,&q,true,budget,&mut scratch).unwrap();
        assert_eq!(c.load(2,&q,true,budget),Err(Error::Invalid));
        assert_eq!((c.refs(),c.hits,c.misses,c.invalid_refs),(4,2,2,2));
        let a=c.attribution();
        assert_eq!(a.empty+a.stale_quant+a.other_tag+a.unavailable,2);
    }

    #[test]
    fn cache_policy_borrowed_hit_miss_and_uncached_storage(){
        fn check<const M:u8>(budget:usize){
            let mut c=Cache::<M,true>::default();let mut reference=Cache::<M,true>::default();
            let mut q=Quant::default();let mut scratch=[0;64];
            for i in 0..8{
                let mut entry=[0;ENTRY];entry[0]=i*3;
                c.insert(entry,budget).unwrap();reference.insert(entry,budget).unwrap();
            }
            for i in 0..64{
                let idx=1+i%8;
                let expected=reference.load(idx,&q,true,budget).unwrap();
                let got=c.load_borrowed(idx,&q,true,budget,&mut scratch).unwrap();
                assert_eq!(*got,expected);
                if i%11==0{let mut p=[(i+1) as u8;129];p[0]=2;assert!(q.update(&p));}
            }
            assert_eq!((c.refs(),c.hits,c.misses,c.attribution()),(reference.refs(),reference.hits,reference.misses,reference.attribution()));
            assert_eq!(c.load_borrowed(0,&q,true,budget,&mut scratch),Err(Error::Invalid));
            assert!(c.bytes()<=budget);
        }
        let base=Cache::<DIRECT,false>::coefficient_budget();
        let full=base+Cache::<DIRECT,false>::render_budget();
        check::<DIRECT>(full);check::<HASHED>(full);check::<TWO_WAY>(full);
        check::<FOUR_WAY>(full);check::<UNCACHED>(full);check::<DIRECT>(base);
    }

    #[test]
    fn borrowed_production_hash_hits_preserve_ring_quant_and_invalid_refs(){
        let mut cache=Cache::<HASHED,false,true,true>::default();
        let mut reference=Cache::<HASHED,false,true,true>::default();
        let mut q=Quant::default();
        let budget=32*1024*1024;
        let mut scratch=[0;64];
        for i in 1..SLOTS {
            let mut entry=[0;ENTRY];entry[0]=(i%47) as i8-23;
            cache.insert(entry,budget).unwrap();
            reference.insert(entry,budget).unwrap();
        }
        for i in 0..128 {
            let idx=1+(i%4)*16384;
            assert_eq!(*cache.load_borrowed(idx,&q,true,budget,&mut scratch).unwrap(),
                reference.load(idx,&q,true,budget).unwrap());
            assert_eq!(cache.next(),reference.next());
        }
        assert_eq!(cache.hits,124);
        let mut entry=[0;ENTRY];entry[0]=10;
        cache.insert(entry,budget).unwrap();reference.insert(entry,budget).unwrap();
        assert_eq!(*cache.load_borrowed(1,&q,true,budget,&mut scratch).unwrap(),
            reference.load(1,&q,true,budget).unwrap());
        let mut p=[1;129];p[0]=2;assert!(q.update(&p));
        assert_eq!(*cache.load_borrowed(1,&q,true,budget,&mut scratch).unwrap(),
            reference.load(1,&q,true,budget).unwrap());
        for idx in [0,SLOTS,usize::MAX] {
            assert_eq!(cache.load_borrowed(idx,&q,true,budget,&mut scratch),Err(Error::Invalid));
            assert_eq!(reference.load(idx,&q,true,budget),Err(Error::Invalid));
        }
        assert_eq!((cache.refs(),cache.hits,cache.misses,cache.invalid_refs),
            (reference.refs(),reference.hits,reference.misses,reference.invalid_refs));
        assert!(cache.bytes()<=budget);
    }

    #[test]
    fn cache_policy_exact_ring_quant_and_budget(){
        differential::<DIRECT>();differential::<HASHED>();differential::<TWO_WAY>();
        differential::<FOUR_WAY>();differential::<UNCACHED>();
    }

    #[test]
    fn cache_policy_same_budget_conflicts_and_overwrite(){
        fn check<const MODE:u8>()->(u64,CacheAttribution){
            let mut c=Cache::<MODE,true>::default();let q=Quant::default();
            let budget=Cache::<MODE,true>::coefficient_budget()+Cache::<MODE,true>::render_budget();
            for _ in 1..SLOTS{c.insert([0;ENTRY],budget).unwrap();}
            for i in 0..128{c.load(1+(i%2)*16384,&q,true,budget).unwrap();}
            let hit=c.hits;
            c.load(1,&q,true,budget).unwrap();
            let mut entry=[0;ENTRY];entry[0]=10;c.insert(entry,budget).unwrap();
            assert_eq!(c.load(1,&q,true,budget).unwrap(),[0xff949494;64]);
            assert_eq!(c.attribution().overwrite_invalidations,1);
            assert!(c.bytes()<=budget);
            (hit,c.attribution())
        }
        assert_eq!(check::<DIRECT>().0,0);
        assert_eq!(check::<HASHED>().0,126);
        assert_eq!(check::<TWO_WAY>().0,126);
        assert_eq!(check::<FOUR_WAY>().0,126);
        let mut c=Cache::<TWO_WAY,true>::default();let q=Quant::default();
        let budget=Cache::<TWO_WAY,true>::coefficient_budget();
        c.insert([0;ENTRY],budget).unwrap();
        assert_eq!(c.load(1,&q,true,budget).unwrap(),[0xff808080;64]);
        assert_eq!(c.render_entries(),0);assert_eq!(c.attribution().unavailable,1);
        assert_eq!(c.bytes(),budget);
    }

    #[test]
    fn ring_wrap_and_quant_generation_and_budget(){
        let mut c=Cache::<DIRECT,false>::default();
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

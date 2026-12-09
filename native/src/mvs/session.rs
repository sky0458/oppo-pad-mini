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
//! Integrates MVS state and versioned pixels into one native transactional
//! session. This is a host-testable data-plane candidate, not an Android JNI API.
use super::packet::{Decoder,Error,Outcome,Stats};
use crate::pixel_store::{Identity,Rect,Store,Reader,Traffic,PIXEL_BUDGET};
use super::profile::WORDS;

pub struct Session{
    pixels:Option<Store>,codec:Decoder,open:bool,retired:bool,retired_traffic:Traffic,incremental:bool,
}
impl Session{
    pub fn new(identity:Identity,w:usize,h:usize,tw:usize,th:usize,pixel_budget:usize,
               codec_budget:usize,optimized:bool)->Result<Self,Error>{
        Self::new_with_refresh(identity,w,h,tw,th,pixel_budget,codec_budget,optimized,false)
    }
    pub fn new_with_refresh(identity:Identity,w:usize,h:usize,tw:usize,th:usize,pixel_budget:usize,
               codec_budget:usize,optimized:bool,incremental:bool)->Result<Self,Error>{
        let pixels=Store::new_with_refresh(identity,w,h,tw,th,pixel_budget.min(PIXEL_BUDGET),incremental)?;
        let codec=Decoder::new(w,h,codec_budget,optimized)?;
        Ok(Self{pixels:Some(pixels),codec,open:false,retired:false,retired_traffic:Traffic::default(),incremental})
    }
    pub fn reader(&self)->Reader{self.pixels.as_ref().expect("active geometry").reader()}
    pub fn stats(&self)->Stats{self.codec.stats()}
    pub(crate) fn enable_profile(&mut self,enabled:bool){self.codec.enable_profile(enabled);}
    fn traffic(&self)->Traffic{
        let current=self.pixels.as_ref().map_or_else(Traffic::default,Store::traffic);
        Traffic{
            cow_bytes:self.retired_traffic.cow_bytes.saturating_add(current.cow_bytes),
            written_bytes:self.retired_traffic.written_bytes.saturating_add(current.written_bytes),
            changed_tiles:self.retired_traffic.changed_tiles.saturating_add(current.changed_tiles),
        }
    }
    pub(crate) fn profile_stats(&self)->[u64;WORDS]{
        let mut values=self.codec.profile_stats();
        let t=self.traffic();
        values[4..7].copy_from_slice(&[t.written_bytes,t.cow_bytes,t.changed_tiles]);
        values
    }
    pub(crate) fn incremental_refresh(&self)->bool{self.incremental}
    pub(crate) fn store_stats(&self)->Option<[u64;16]>{self.pixels.as_ref().map(Store::diagnostic_snapshot)}
    pub fn pixel_bytes(&self)->usize{self.pixels.as_ref().map_or(0,Store::reservation_bytes)}
    pub fn is_retired(&self)->bool{self.retired}
    pub fn begin(&mut self)->Result<(),Error>{
        if self.retired{return Err(Error::Retired);}
        self.pixels.as_mut().ok_or(Error::Retired)?.begin()?;self.open=true;Ok(())
    }
    pub fn packet(&mut self,r:Rect,packet:&[u8])->Result<Outcome,Error>{
        if !self.open||self.retired{return Err(Error::Retired);}
        let result=self.codec.decode(packet,r,self.pixels.as_mut().ok_or(Error::Retired)?);
        if result.is_err(){self.fail();}
        result
    }
    pub fn raw(&mut self,r:Rect,pixels:&[u32],stride:usize)->Result<(),Error>{
        if !self.open||self.retired{return Err(Error::Retired);}
        let result=self.pixels.as_mut().ok_or(Error::Retired)?.write_rect(r,pixels,stride).map_err(Error::from);
        if result.is_err(){self.fail();}
        result
    }
    pub fn copy_rect(&mut self,x:usize,y:usize,dst:Rect)->Result<(),Error>{
        if !self.open||self.retired{return Err(Error::Retired);}
        let result=self.pixels.as_mut().ok_or(Error::Retired)?.copy_rect(x,y,dst).map_err(Error::from);
        if result.is_err(){self.fail();}
        result
    }
    pub fn commit_auto(&mut self)->Result<u64,Error>{
        if !self.open||self.retired{return Err(Error::Retired);}
        let result=self.pixels.as_mut().ok_or(Error::Retired)?.commit_auto().map_err(Error::from);
        if result.is_ok(){self.open=false;}else{self.fail();}
        result
    }
    pub fn commit(&mut self,complete_baseline:bool)->Result<u64,Error>{
        if !self.open||self.retired{return Err(Error::Retired);}
        let result=self.pixels.as_mut().ok_or(Error::Retired)?.commit(complete_baseline).map_err(Error::from);
        if result.is_ok(){self.open=false;}else{self.fail();}
        result
    }
    /// Resize discards the old geometry's private writes without discarding transport
    /// codec state. A busy lease leaves all state untouched; no second Store is allocated.
    pub fn resize(&mut self,identity:Identity,w:usize,h:usize,tw:usize,th:usize,
                  pixel_budget:usize)->Result<(),Error>{
        if self.retired{return Err(Error::Retired);}
        if Store::required_bytes_with_refresh(w,h,tw,th,self.incremental)?>pixel_budget.min(PIXEL_BUDGET){return Err(Error::Budget);}
        self.pixels.as_ref().ok_or(Error::Retired)?.retire_for_resize()?;
        self.retired_traffic=self.traffic();
        drop(self.pixels.take());
        let result=(||{
            self.codec.resize(w,h)?;
            let mut next=Store::new_with_refresh(identity,w,h,tw,th,pixel_budget,self.incremental)?;
            if self.open{next.begin()?;}
            self.pixels=Some(next);
            Ok(())
        })();
        if result.is_err(){self.fail();}
        result
    }
    /// A failed enclosing update also retires mutated protocol state, even when
    /// its preceding MVS rectangles were individually valid.
    pub fn abort(&mut self){self.fail();}
    fn fail(&mut self){
        if self.open{if let Some(p)=self.pixels.as_mut(){let _=p.abort();}self.open=false;}
        self.codec.retire();self.retired=true;
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    fn hex(s:&str)->Vec<u8>{s.as_bytes().chunks_exact(2).map(|b|u8::from_str_radix(std::str::from_utf8(b).unwrap(),16).unwrap()).collect()}
    fn create()->Session{Session::new(Identity{session:1,transport:2,geometry:3},32,16,16,16,PIXEL_BUDGET,32*1024*1024,true).unwrap()}
    #[test]
    fn resize_fences_old_readers_and_preserves_quant_state(){
        let mut s=create();let reader=s.reader();
        s.begin().unwrap();
        let mut quant=[1u8;129];quant[0]=2;
        s.packet(Rect{x:0,y:0,w:0,h:0},&quant).unwrap();
        s.raw(Rect{x:0,y:0,w:32,h:16},&[7;512],32).unwrap();
        s.commit_auto().unwrap();
        let before=s.profile_stats();assert_eq!(before[4],2048);
        let old=reader.acquire().unwrap();
        let next=Identity{session:1,transport:2,geometry:4};
        s.begin().unwrap();
        assert_eq!(s.resize(next,16,16,16,16,PIXEL_BUDGET),Err(Error::Pixels(crate::pixel_store::Error::Busy)));
        drop(old);
        s.resize(next,16,16,16,16,PIXEL_BUDGET).unwrap();
        assert_eq!(s.stats().quant,1);
        assert_eq!(s.profile_stats()[4],before[4]);
        assert!(reader.acquire().is_none());
        assert!(s.reader().acquire().is_none());
        s.raw(Rect{x:0,y:0,w:16,h:16},&[9;256],16).unwrap();
        assert_eq!(s.commit_auto().unwrap(),1);
        assert_eq!(s.profile_stats()[4],before[4]+1024);
        let lease=s.reader().acquire().unwrap();
        lease.apply(None,1,|_,p|{assert!(p.iter().all(|&v|v==9));Ok::<_,()>(())}).unwrap();
    }
    #[test]
    fn golden_full_partial_cache_and_bad_update_preserves_old_lease(){
        let r=Rect{x:0,y:0,w:32,h:16};
        let mut s=create();let reader=s.reader();
        s.begin().unwrap();
        let full=hex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
        let o=s.packet(r,&full).unwrap();assert_eq!(o.decoded,8);assert_eq!(o.changed,8);
        assert!(reader.acquire().is_none());
        s.commit(true).unwrap();
        let old=reader.acquire().unwrap();
        let mut original=[0;512];
        old.apply(None,1,|r,p|{for y in 0..r.h{original[(r.y+y)*32+r.x..(r.y+y)*32+r.x+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);}Ok::<_,()>(())}).unwrap();
        s.begin().unwrap();
        let p=hex("01141400050d6008b38aff97a474c4f092d4d36bb398");
        assert_eq!(s.packet(r,&p).unwrap().changed,2);
        s.commit(true).unwrap();
        s.begin().unwrap();
        let p=hex("010e13c00025c9014a1b5d9cc0");
        assert_eq!(s.packet(r,&p).unwrap().changed,5);
        s.commit(true).unwrap();
        let mut old_again=[0;512];
        old.apply(None,1,|r,p|{for y in 0..r.h{old_again[(r.y+y)*32+r.x..(r.y+y)*32+r.x+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);}Ok::<_,()>(())}).unwrap();
        assert_eq!(old_again,original);drop(old);
        let seq=reader.acquire().unwrap().sequence();assert_eq!(seq,3);
        s.begin().unwrap();
        s.raw(Rect{x:0,y:0,w:1,h:1},&[42],1).unwrap();
        assert!(s.packet(r,&[1,0,0,255,255,255]).is_err());
        assert!(s.commit(true).is_err());
        assert_eq!(reader.acquire().unwrap().sequence(),seq);
        assert!(s.begin().is_err());
    }
}

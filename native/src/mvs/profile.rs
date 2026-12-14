//! Opt-in stratified wall-clock samples; no timers on unsampled tiles.
use std::time::Instant;

pub(crate) const WORDS:usize=58;
const PACKET_STRIDE:u64=32;
const TILE_STRIDE:usize=128;

#[derive(Clone,Copy)]
#[repr(usize)]
pub(crate) enum Stage{Full,Partial,Quant,Invalid,Coefficients,Render,CacheLoad,CacheInsert,StoreWrite,StoreCopy,
    FullCoefficients,FullRender,PartialCoefficients,PartialRender}
#[derive(Clone,Copy,Default)]
struct Sample{count:u64,nanos:u64,max:u64}
impl Sample{
    fn add(&mut self,ns:u64){
        self.count+=1;
        self.nanos=self.nanos.saturating_add(ns);
        self.max=self.max.max(ns);
    }
}
fn nanos(t:Instant)->u64{t.elapsed().as_nanos().min(u64::MAX as u128) as u64}
#[derive(Default)]
pub(crate) struct Profile{
    pub(crate) large_full_tiles:u64,
    block_tiles:u64, mixed_tiles:u64, block_batches:u64, overlap_pairs:u64, inline_pairs:u64,
    enabled:bool,seen:[u64;4],phase:usize,selected_tiles:u64,stages:[Sample;14],
}
impl Profile{
    pub(crate) fn blocks(&mut self,tiles:usize,dct:usize){
        self.block_tiles+=tiles as u64;
        if dct!=tiles{self.mixed_tiles+=tiles as u64;}
        self.block_batches+=1;
    }
    pub(crate) fn strip_pair(&mut self, parallel:bool){
        if parallel{self.overlap_pairs+=1;}else{self.inline_pairs+=1;}
    }
    pub(crate) fn enable(&mut self,enabled:bool){self.enabled=enabled;}
    pub(crate) fn start_packet(&mut self,kind:Option<u8>)->Option<(Stage,Instant)>{
        if !self.enabled{return None;}
        let stage=match kind{Some(0)=>Stage::Full,Some(1)=>Stage::Partial,Some(2)=>Stage::Quant,_=>Stage::Invalid};
        let i=stage as usize;
        let n=self.seen[i];self.seen[i]+=1;
        if n%PACKET_STRIDE!=0{return None;}
        self.phase=(n/PACKET_STRIDE) as usize%TILE_STRIDE;
        Some((stage,Instant::now()))
    }
    pub(crate) fn finish_packet(&mut self,sample:Option<(Stage,Instant)>){
        if let Some((stage,t))=sample{self.stages[stage as usize].add(nanos(t));}
    }
    #[inline(always)]
    pub(crate) fn tile(&mut self,index:usize)->bool{
        if index%TILE_STRIDE!=self.phase{return false;}
        self.selected_tiles+=1;true
    }
    #[inline(always)]
    pub(crate) fn measure<T>(&mut self,selected:bool,stage:Stage,f:impl FnOnce()->T)->T{
        if !selected{return f();}
        let started=Instant::now();let result=f();
        let ns=nanos(started);
        self.stages[stage as usize].add(ns);
        // Reuse the exact same observation in the legacy aggregate.
        match stage {
            Stage::FullCoefficients|Stage::PartialCoefficients=>self.stages[Stage::Coefficients as usize].add(ns),
            Stage::FullRender|Stage::PartialRender=>self.stages[Stage::Render as usize].add(ns),
            _=>{}
        }
        result
    }
    pub(crate) fn snapshot(&self)->[u64;WORDS]{
        let mut values=[0;WORDS];
        values[0]=1;values[1]=u64::from(self.enabled);
        values[2]=PACKET_STRIDE;values[3]=TILE_STRIDE as u64;
        // [4..7] are transport-wide Store traffic, filled by Session.
        values[52..56].copy_from_slice(&[self.large_full_tiles,self.block_tiles,self.mixed_tiles,self.block_batches]);
        values[56..58].copy_from_slice(&[self.overlap_pairs,self.inline_pairs]);
        values[7]=self.seen.iter().sum();values[8]=self.selected_tiles;
        values[9]=self.stages[..4].iter().map(|s|s.count).sum();
        for (i,s) in self.stages.iter().enumerate(){
            let at=10+i*3;
            values[at..at+3].copy_from_slice(&[s.count,s.nanos,s.max]);
        }
        values
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn separate_tile_samples_reconstruct_both_legacy_totals(){
        let mut p=Profile::default();
        for stage in [Stage::FullCoefficients,Stage::PartialCoefficients,Stage::FullRender,Stage::PartialRender] {
            p.measure(false,stage,||());
            p.measure(true,stage,||());
        }
        let v=p.snapshot();
        for (sum,full,partial) in [(22,40,46),(25,43,49)] {
            assert_eq!((v[sum],v[full],v[partial]),(2,1,1));
            assert_eq!(v[sum+1],v[full+1]+v[partial+1]);
            assert_eq!(v[sum+2],v[full+2].max(v[partial+2]));
        }
    }
    #[test]
    fn disabled_samples_nothing_and_each_packet_kind_has_independent_phase(){
        let mut p=Profile::default();
        assert!(p.start_packet(Some(0)).is_none());
        p.enable(true);
        for _ in 0..2{
            for kind in [0,1,2,3]{
                let sample=p.start_packet(Some(kind));
                if sample.is_some(){
                    assert!(p.tile(0));assert!(!p.tile(1));
                    assert_eq!(p.measure(true,Stage::StoreWrite,||7),7);
                }
                p.finish_packet(sample);
            }
        }
        let v=p.snapshot();
        assert_eq!((v[1],v[7],v[8],v[9]),(1,8,4,4));
        assert_eq!(v[10],1);assert_eq!(v[13],1);assert_eq!(v[34],4);
        p.enable(false);
        assert!(p.start_packet(Some(1)).is_none());
        assert_eq!(p.snapshot()[7],8);
    }
}

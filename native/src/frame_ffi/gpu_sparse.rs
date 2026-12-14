//! Versioned CPU-side sparse GPU batch bridge. A capture binds its exact
//! crop, grid, layout and immutable version until renderer-proven retirement.
use super::*;
#[path = "../../vulkan/sparse_damage.rs"]
mod sparse_damage;
#[path = "../../vulkan/sparse_batch.rs"]
mod sparse_batch;
use sparse_batch::{CaptureKey, Chunk, Transaction};
use sparse_damage::Planner;

const MAX_CHUNKS: usize = crate::pixel_store::MAX_STAGING_REGIONS;
const _: () = assert!(MAX_CHUNKS==sparse_batch::MAX_CHUNKS);
const PLAN_FIELDS: usize = 9;
const BATCH_FIELDS: usize = 2;
fn valid_capacity(crop: Rect, tiled: bool, capacity: u32) -> bool {
    capacity <= 16 * 1024 * 1024 || (capacity == sparse_batch::MAX_STAGING && tiled
        && matches!((crop.w, crop.h), (3840, 2160) | (2160, 3840)))
}

pub(super) struct State {
    key: CaptureKey,
    crop: Rect,
    tiled: bool,
    transaction: Transaction,
}

impl State {
    fn matches(&self, capture: u64, epoch: u64, target: u64) -> bool {
        self.key == CaptureKey { capture, epoch, target }
    }
}

/// SAFETY: out provides exactly nine writable i64 fields, not retained.
/// [base, target, planned bytes, region count, bounding bytes, tile width,
/// tile height, packed crop phase, disjoint source damage bytes].
/// Layout 0 is transfer, 1 is tiled compute.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_plan_v4(id:u64,epoch:u64,base:u64,
    x:u32,y:u32,w:u32,h:u32,region_cost:u32,layout:u32,out:*mut i64,out_len:usize)->i64{
    boundary(||{
        if out.is_null()||!out.is_aligned()||out_len!=PLAN_FIELDS||epoch==0||layout>1{return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Some(crop)=surface_crop(&c,x,y,w,h) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||held.plan.is_some()||held.gpu.is_some()
            ||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        let target=held.pin.lease.sequence();
        if target==0||target>i64::MAX as u64||base>target{return INVALID;}
        let prior=match c.owner.gpu_applied.lock(){
            Ok(v)=>*v,
            Err(_)=>return FAILED,
        };
        let previous=prior.filter(|p|base!=0&&p.sequence==base&&p.crop==crop&&p.output==c.output
            &&p.epoch==epoch&&p.identity==c.identity);
        let forced_same_version_rebuild=previous.is_none()&&base!=0&&target==base
            &&prior.is_some_and(|p|p.sequence==base&&p.crop==crop&&p.epoch==epoch
                &&p.identity==c.identity&&p.output!=c.output);
        if previous.is_none()&&base!=0&&target<=base&&!forced_same_version_rebuild{return INVALID;}
        let Ok(mut state)=c.owner.gpu_sparse.lock() else{return FAILED;};
        if state.is_some(){return INVALID;}
        let planner=if layout==1 { Planner::new_compute(w,h,region_cost) }
            else { Planner::new(w,h,region_cost) };
        let Some(mut planner)=planner else{return INVALID;};
        let mut valid=true;
        // The Lease visitor emits pairwise disjoint clipped tile damage
        // (possibly conservative within each tile), before planner merging.
        let mut source_bytes=0u64;
        let Ok(token)=held.pin.lease.visit_gpu_damage(previous.map(|p|p.token),epoch,crop,|r|{
            source_bytes+=(r.w as u64)*(r.h as u64)*4;
            valid &= planner.add(sparse_damage::Rect {
                x:(r.x-crop.x) as u32, y:(r.y-crop.y) as u32, w:r.w as u32, h:r.h as u32,
            });
        }) else{return FAILED;};
        if !valid{return FAILED;}
        let plan=planner.finish();
        let planned_bytes=plan.bytes();
        // Fail closed if coverage accounting contradicts the bounded plan.
        if source_bytes>planned_bytes||planned_bytes>plan.bounding_bytes(){return FAILED;}
        let damage=plan.bounding_rect().map(|r|Rect{
            x:crop.x+r.x as usize,y:crop.y+r.y as usize,w:r.w as usize,h:r.h as usize,
        });
        let kind=if previous.is_none(){2}else if damage.is_some(){1}else{0};
        if kind==2&&damage!=Some(crop){return FAILED;}
        let Ok(grid)=held.pin.lease.gpu_tile_grid(crop) else{return FAILED;};
        let values=[if previous.is_some(){base as i64}else{0},target as i64,
            planned_bytes as i64,plan.regions().len() as i64,plan.bounding_bytes() as i64,
            i64::from(grid[0]),i64::from(grid[1]),i64::from(grid[2]),source_bytes as i64];
        let key=CaptureKey{capture:id,epoch,target};
        let Some(transaction)=Transaction::new(key,plan) else{return FAILED;};
        let baseline=GpuBaseline{identity:c.identity,crop,output:c.output,epoch,sequence:target,token};
        *state=Some(State{key,crop,tiled:layout==1,transaction});
        held.gpu=Some(GpuPlan{baseline,previous,damage,rows:0,confirmed:false,sparse:true});
        unsafe{std::ptr::copy_nonoverlapping(values.as_ptr(),out,PLAN_FIELDS);}
        kind
    })
}

/// SAFETY: caller provides 32 writable Chunk descriptors and two writable
/// u32 fields [bytes, final_batch], with no aliases and no retained pointers.
/// Zero means no further upload; negative means reject, never a partial plan.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_peek_v4(id:u64,epoch:u64,target:u64,capacity:u32,
    out:*mut Chunk,out_len:usize,meta:*mut u32,meta_len:usize)->i64{
    boundary(||{
        if out.is_null()||!out.is_aligned()||out_len!=MAX_CHUNKS
            ||meta.is_null()||!meta.is_aligned()||meta_len!=BATCH_FIELDS{return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||!held.gpu.is_some_and(|p|p.sparse&&!p.confirmed)
            ||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        let Ok(state)=c.owner.gpu_sparse.lock() else{return FAILED;};
        let Some(state)=state.as_ref().filter(|s|s.matches(id,epoch,target)) else{return INVALID;};
        if !valid_capacity(state.crop,state.tiled,capacity){return INVALID;}
        let Ok(batch)=state.transaction.preview(capacity) else{return INVALID;};
        let Some(batch)=batch else{
            unsafe{std::ptr::copy_nonoverlapping([0u32,0].as_ptr(),meta,BATCH_FIELDS);}
            return 0;
        };
        let chunks=batch.chunks();
        let values=[batch.bytes(),u32::from(batch.is_final())];
        unsafe{
            std::ptr::copy_nonoverlapping(chunks.as_ptr(),out,chunks.len());
            std::ptr::copy_nonoverlapping(values.as_ptr(),meta,BATCH_FIELDS);
        }
        chunks.len() as i64
    })
}

/// SAFETY: input descriptors are readable and disjoint from dst; dst owns
/// exactly len writable mapped bytes, exclusive and disjoint from the Store.
/// The worker must not submit any batch if the exact copied count is rejected.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_copy_v4(id:u64,epoch:u64,target:u64,capacity:u32,
    input:*const Chunk,count:usize,dst:*mut u32,len:usize,format:u32)->i64{
    boundary(||{
        if !cfg!(target_endian="little")||input.is_null()||!input.is_aligned()
            ||count==0||count>MAX_CHUNKS||dst.is_null()||!dst.is_aligned()
            ||len==0||len>capacity as usize||format>2{return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||!held.gpu.is_some_and(|p|p.sparse&&!p.confirmed)
            ||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        let Ok(mut state)=c.owner.gpu_sparse.lock() else{return FAILED;};
        let Some(state)=state.as_mut().filter(|s|s.matches(id,epoch,target)) else{return INVALID;};
        // A capture is either linear Transfer or tiled Compute for its entire
        // lifetime. Wrong encodings fail before any destination byte is written.
        if state.tiled!=(format==2)||!valid_capacity(state.crop,state.tiled,capacity){return INVALID;}
        let Ok(Some(batch))=state.transaction.preview(capacity) else{return INVALID;};
        let input=unsafe{std::slice::from_raw_parts(input,count)};
        if batch.bytes() as usize!=len||batch.chunks()!=input{return INVALID;}
        let copied=if state.tiled{
            let mut regions=[Rect{x:0,y:0,w:0,h:0};MAX_CHUNKS];
            for (region,chunk) in regions.iter_mut().zip(batch.chunks()){
                *region=source_region(state,chunk);
            }
            // SAFETY: validated preview bounds a contiguous, exclusive stage.
            // The batch helper splits only this slice and joins before return.
            let stage=unsafe{std::slice::from_raw_parts_mut(dst,len/4)};
            match held.pin.lease.copy_gpu_tiled_batch(&regions[..count],stage){
                Ok(n)=>n as u64*4, Err(_)=>return FAILED,
            }
        }else{
            let mut copied=0u64;
            for chunk in batch.chunks(){
                let region=source_region(state,chunk);
                let expected=(region.w * region.h * 4) as u64;
                let destination=unsafe{dst.add(chunk.offset as usize/4)};
                let Ok(bytes)=(unsafe{copy_gpu_pixels(&c,&held.pin.lease,region,destination,format)}) else{return FAILED;};
                if bytes!=expected{return FAILED;}
                copied+=bytes;
            }
            copied
        };
        if copied!=len as u64||state.transaction.accept(&batch,copied as u32).is_err(){return FAILED;}
        copied as i64
    })
}

fn source_region(state:&State, chunk:&Chunk)->Rect{
    Rect{x:state.crop.x+chunk.x as usize,y:state.crop.y+chunk.y as usize,
        w:chunk.width as usize,h:chunk.height as usize}
}

/// CPU-copy completion is necessary but never sufficient: the renderer must
/// also supply the actual committed/submitted texture version, as in v1.
#[no_mangle]
pub extern "C" fn evnc_frame_gpu_ack_v4(id:u64,epoch:u64,committed:u64,submitted:u64)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        let Some(mut plan)=held.gpu.filter(|p|p.sparse&&!p.confirmed&&p.baseline.epoch==epoch) else{return INVALID;};
        let Ok(state)=c.owner.gpu_sparse.lock() else{return FAILED;};
        let Some(state)=state.as_ref().filter(|s|s.matches(id,epoch,plan.baseline.sequence)) else{return INVALID;};
        if !state.transaction.complete(){return INVALID;}
        let expected=if plan.damage.is_some(){plan.baseline.sequence}else{
            let Some(previous)=plan.previous else{return INVALID;};
            previous.sequence
        };
        if committed!=expected||submitted!=expected{return INVALID;}
        plan.confirmed=true;held.gpu=Some(plan);held.attempted=true;
        0
    })
}

/// Called by the sole capture retirement path even after aborted/short copy.
/// A rejected final proof invalidates the texture baseline in the caller.
pub(super) fn finish(c:&Capture,id:u64)->bool{
    let Ok(mut state)=c.owner.gpu_sparse.lock() else{return false;};
    state.take().is_some_and(|s|s.key.capture==id&&s.transaction.complete())
}

#[test]
fn wide_payload_requires_uhd_compute_and_exact_metadata_reservation() {
    let crop=Rect{x:0,y:0,w:3840,h:2160};
    let wide=sparse_batch::MAX_STAGING;
    assert!(valid_capacity(crop,true,wide));
    assert!(valid_capacity(Rect{w:2160,h:3840,..crop},true,wide));
    assert!(!valid_capacity(crop,false,wide));
    assert!(!valid_capacity(Rect{w:3839,..crop},true,wide));
    assert!(!valid_capacity(crop,true,wide+4));
    assert!(!valid_capacity(crop,true,wide-4));
    assert!(valid_capacity(crop,false,16<<20));
}

#[cfg(test)]
pub(super) fn fixture(){
    const W:u32=128;
    const H:u32=96;
    const CW:u32=126;
    const CH:u32=94;
    let needed=evnc_frame_required(W,H,32,32,0);
    let id=evnc_frame_create(11,12,1,W,H,32,32,0,needed as usize,16*1024*1024,0) as u64;
    assert!(id>0);
    let raw=vec![0x33u8;(W*H*4) as usize];
    assert_eq!(evnc_frame_begin(id),0);
    assert_eq!(unsafe{evnc_frame_raw(id,0,0,W,H,4,raw.as_ptr(),raw.len())},0);
    assert_eq!(evnc_frame_commit_auto(id),1);
    let cap=evnc_frame_acquire(id,7) as u64;
    let mut plan=[0i64;PLAN_FIELDS];
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,0,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},2);
    assert_eq!(plan,[0,1,i64::from(CW*CH*4),1,i64::from(CW*CH*4),32,32,65537,i64::from(CW*CH*4)]);
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,1,1),INVALID);
    assert_eq!(evnc_frame_gpu_ack(cap,9,1,1),INVALID);
    let mut surface=[0i32;4];
    assert_eq!(unsafe{evnc_frame_surface_plan(cap,1,1,CW,CH,surface.as_mut_ptr())},INVALID);
    let mut output=vec![0u32;(CW*CH) as usize];
    let mut staging=vec![0u32;1024];
    assert_eq!(unsafe{evnc_frame_gpu_copy_region(cap,1,1,1,1,1,staging.as_mut_ptr(),4,0)},INVALID);
    let mut chunks=[Chunk::default();MAX_CHUNKS];
    let mut meta=[0u32;BATCH_FIELDS];
    let n=unsafe{evnc_frame_gpu_peek_v4(cap,9,1,4096,chunks.as_mut_ptr(),MAX_CHUNKS,meta.as_mut_ptr(),BATCH_FIELDS)};
    assert_eq!(n,1);
    let first=chunks[0];
    chunks[0].offset=4;
    assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,1,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize,0)},INVALID);
    chunks[0]=first;
    assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,1,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize,2)},INVALID);
    assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,10,1,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize,0)},INVALID);
    assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,1,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize-4,0)},INVALID);
    copy_all(cap,1,&mut output,&mut staging);
    assert!(output.iter().all(|&p|p==0xff333333));
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,1,2),INVALID);
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,1,1),0);
    assert_eq!(evnc_frame_finish(cap,1),0);

    for (x,y,colour) in [(2,2,0x66u8),(125,93,0x77u8)]{
        assert_eq!(evnc_frame_begin(id),0);
        let raw=[colour;4];
        assert_eq!(unsafe{evnc_frame_raw(id,x,y,1,1,4,raw.as_ptr(),raw.len())},0);
        assert!(evnc_frame_commit_auto(id)>0);
    }
    let cap=evnc_frame_acquire(id,7) as u64;
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,1,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},1);
    assert_eq!(plan[1],3);
    assert_eq!(plan[3],2);
    assert!(plan[2]<plan[4]);
    assert!(plan[8]>0 && plan[8]<=plan[2]);
    copy_all(cap,3,&mut output,&mut staging);
    for y in 0..CH{
        for x in 0..CW{
            let expected=match (x,y){(1,1)=>0xff666666,(124,92)=>0xff777777,_=>0xff333333};
            assert_eq!(output[(y*CW+x) as usize],expected);
        }
    }
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,3,3),0);
    assert_eq!(evnc_frame_finish(cap,1),0);

    let cap=evnc_frame_acquire(id,7) as u64;
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,3,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},0);
    assert_eq!(plan,[3,3,0,0,0,32,32,65537,0]);
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,3,3),0);
    assert_eq!(evnc_frame_finish(cap,1),0);

    // Forced local snapshot rebuild on a static frame bumps output token (7 -> 8)
    // while sequence stays at 3; must re-seed cleanly instead of failing Vulkan.
    let cap=evnc_frame_acquire(id,8) as u64;
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,10,3,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},INVALID);
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,3,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},2);
    assert_eq!(plan[0],0);
    assert_eq!(plan[1],3);
    copy_all(cap,3,&mut output,&mut staging);
    assert_eq!(evnc_frame_gpu_ack_v4(cap,9,3,3),0);
    assert_eq!(evnc_frame_finish(cap,1),0);
    assert_eq!(evnc_frame_begin(id),0);
    assert_eq!(unsafe{evnc_frame_raw(id,3,3,1,1,4,[0x55u8;4].as_ptr(),4)},0);
    assert_eq!(evnc_frame_commit_auto(id),4);
    let cap=evnc_frame_acquire(id,8) as u64;
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,3,1,1,CW,CH,0,0,plan.as_mut_ptr(),PLAN_FIELDS)},1);
    assert_eq!(evnc_frame_finish(cap,1),INVALID);
    let cap=evnc_frame_acquire(id,8) as u64;
    assert_eq!(unsafe{evnc_frame_gpu_plan_v4(cap,9,0,1,1,CW,CH,0,1,plan.as_mut_ptr(),PLAN_FIELDS)},2);
    let n=unsafe{evnc_frame_gpu_peek_v4(cap,9,4,4096,chunks.as_mut_ptr(),MAX_CHUNKS,meta.as_mut_ptr(),BATCH_FIELDS)};
    assert_eq!(n,1);
    staging.fill(0xdead_beef);
    for wrong in [0,1,3] {
        assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,4,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize,wrong)},INVALID);
        assert!(staging.iter().all(|&p|p==0xdead_beef));
    }
    assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,4,4096,chunks.as_ptr(),1,staging.as_mut_ptr(),meta[0] as usize,2)},meta[0] as i64);
    assert_eq!(evnc_frame_finish(cap,0),0);
    assert_eq!(evnc_frame_close(id),0);
}

#[cfg(test)]
fn copy_all(cap:u64,target:u64,output:&mut [u32],staging:&mut [u32]){
    const WIDTH:usize=126;
    let mut chunks=[Chunk::default();MAX_CHUNKS];
    let mut meta=[0u32;BATCH_FIELDS];
    let capacity=(staging.len()*4) as u32;
    loop{
        let n=unsafe{evnc_frame_gpu_peek_v4(cap,9,target,capacity,chunks.as_mut_ptr(),MAX_CHUNKS,meta.as_mut_ptr(),BATCH_FIELDS)};
        assert!(n>=0);
        if n==0{break;}
        let bytes=meta[0] as usize;
        assert_eq!(unsafe{evnc_frame_gpu_copy_v4(cap,9,target,capacity,chunks.as_ptr(),n as usize,staging.as_mut_ptr(),bytes,0)},bytes as i64);
        for chunk in &chunks[..n as usize]{
            for row in 0..chunk.height as usize{
                let src=chunk.offset as usize/4+row*chunk.width as usize;
                let dst=(chunk.y as usize+row)*WIDTH+chunk.x as usize;
                output[dst..dst+chunk.width as usize].copy_from_slice(&staging[src..src+chunk.width as usize]);
            }
        }
    }
}

//! Packet-sized C ABI for the native session candidate. Integer handles never
//! encode addresses. The registry is held only for admission/lookup, never decode
//! or presentation. One owner (including retired leases) is admitted at a time.
use crate::mvs::session::Session;
use crate::pixel_store::{Applied, Identity, Lease, Reader, Rect, Store, PIXEL_BUDGET};
use crate::pixels::{self,Format};
use std::sync::{Arc,Weak,Mutex,OnceLock,atomic::{AtomicBool,Ordering}};
use std::panic::{catch_unwind,AssertUnwindSafe};

mod gpu_sparse;

const RAW_BYTES:usize=256*1024;
const RAW_PIXELS:usize=RAW_BYTES/2;
const MAX_PACKET:usize=16*1024*1024;
const MAX_CODEC:usize=64*1024*1024;
const FIXED:usize=16*1024;
const INVALID:i64=-1;
const FAILED:i64=-2;

struct Writer{session:Session,scratch:Vec<u32>}
struct Geometry {
    identity:Identity,reader:Reader,width:usize,height:usize,output_stride:usize,arena_owner:usize,
}
struct Owner{
    writer:Mutex<Writer>,geometry:Mutex<Geometry>,applied:Mutex<Option<Applied>>,
    closed:AtomicBool,admission:Arc<()>,
    gpu_applied:Mutex<Option<GpuBaseline>>,
    // One reusable, fixed-size transaction slot; no per-frame allocation.
    gpu_sparse:Mutex<Option<gpu_sparse::State>>,
}
#[derive(Clone,Copy)]
struct SurfacePlan{crop:Rect,damage:Option<Rect>,token:Applied}
#[derive(Clone,Copy)]
struct GpuBaseline{identity:Identity,crop:Rect,output:u64,epoch:u64,sequence:u64,token:Applied}
#[derive(Clone,Copy)]
struct GpuPlan{baseline:GpuBaseline,previous:Option<GpuBaseline>,damage:Option<Rect>,rows:usize,confirmed:bool,sparse:bool}
struct Held{pin:Arc<GraphicsPin>,applied:Option<Applied>,attempted:bool,finished:bool,plan:Option<SurfacePlan>,gpu:Option<GpuPlan>}
struct Capture{owner:Arc<Owner>,held:Mutex<Held>,identity:Identity,output:u64,width:usize,height:usize,output_stride:usize}
struct GraphicsPin{lease:Lease,_admission:Arc<()>}
#[derive(Default)]
struct Registry{
    next:u64,
    owner:Option<(u64,Arc<Owner>)>,
    reserved:Weak<()>,
    capture:Option<(u64,Arc<Capture>)>,
    creating:bool,
}
impl Registry{
    fn id(&mut self)->Option<u64>{
        let n=self.next.checked_add(1)?;
        if n>i64::MAX as u64{return None;}
        self.next=n;Some(n)
    }
}
fn registry()->&'static Mutex<Registry>{
    static REG:OnceLock<Mutex<Registry>>=OnceLock::new();
    REG.get_or_init(||Mutex::new(Registry::default()))
}
fn owner(id:u64)->Option<Arc<Owner>>{
    registry().lock().ok()?.owner.as_ref().filter(|(n,_)|*n==id).map(|(_,v)|v.clone())
}
fn capture(id:u64)->Option<Arc<Capture>>{
    registry().lock().ok()?.capture.as_ref().filter(|(n,_)|*n==id).map(|(_,v)|v.clone())
}
fn boundary(f:impl FnOnce()->i64)->i64{
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(FAILED)
}
fn writer(id:u64,f:impl FnOnce(&mut Writer)->i64)->i64{
    let Some(o)=owner(id) else{return INVALID;};
    let Ok(mut w)=o.writer.lock() else{return FAILED;};
    if o.closed.load(Ordering::Acquire)||w.session.is_retired(){return FAILED;}
    f(&mut w)
}
fn status<T>(v:Result<T,crate::mvs::packet::Error>)->i64{if v.is_ok(){0}else{FAILED}}
fn rect(x:u32,y:u32,w:u32,h:u32)->Rect{Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize}}

// The creation guard clears the reservation-in-progress even on allocation failure/panic.
struct Creating;
impl Drop for Creating{
    fn drop(&mut self){if let Ok(mut r)=registry().lock(){r.creating=false;}}
}

#[no_mangle]
pub extern "C" fn evnc_frame_required(w:u32,h:u32,tw:u32,th:u32,stride:u32)->i64{
    evnc_frame_required_mode(w,h,tw,th,stride,0)
}
#[no_mangle]
pub extern "C" fn evnc_frame_required_mode(w:u32,h:u32,tw:u32,th:u32,stride:u32,incremental:i32)->i64{
    boundary(||required(w as usize,h as usize,tw as usize,th as usize,stride as usize,incremental!=0,Store::debug_mapping_requested())
        .map_or(INVALID,|n|n as i64))
}
#[no_mangle]
pub extern "C" fn evnc_frame_required_uvpp(w:u32,h:u32,tw:u32,th:u32,stride:u32,incremental:i32)->i64{
    boundary(||{
        if (tw,th,stride)!=(64,32,0){return INVALID;}
        required(w as usize,h as usize,tw as usize,th as usize,stride as usize,incremental!=0,true)
            .map_or(INVALID,|n| n as i64)
    })
}
fn required(w:usize,h:usize,tw:usize,th:usize,stride:usize,incremental:bool,prefer_mapping:bool)->Option<usize>{
    if stride!=0&&(stride<w.checked_mul(4)?||stride%4!=0){return None;}
    let pixels=Store::required_bytes_with_backing(w,h,tw,th,incremental,prefer_mapping).ok()?;
    // Zero stride is exclusively the Android system-owned NativeWindow target.
    // No application-owned full output allocation exists in this mode.
    pixels.checked_add(stride.checked_mul(h)?)?.checked_add(RAW_PIXELS*4+FIXED)
}
// The transport stores its request even when this generation can only afford the heap.
// Reserve packet/stride scratch once, then let the Store choose mapped or heap within the remainder.
fn geometry_store_budget(w:usize,h:usize,tw:usize,th:usize,stride:usize,incremental:bool,budget:usize)->Option<usize>{
    let minimum=required(w,h,tw,th,stride,incremental,false)?;
    let limit=budget.min(PIXEL_BUDGET);
    if minimum>limit{return None;}
    limit.checked_sub(stride.checked_mul(h)?.checked_add(RAW_PIXELS*4+FIXED)?)
}
#[no_mangle]
pub extern "C" fn evnc_frame_create(session:u64,transport:u64,geometry:u64,w:u32,h:u32,
    tw:u32,th:u32,stride:u32,pixel_budget:usize,codec_budget:usize,optimized:i32)->i64{
    evnc_frame_create_mode(session,transport,geometry,w,h,tw,th,stride,pixel_budget,codec_budget,optimized,0)
}
#[no_mangle]
pub extern "C" fn evnc_frame_create_mode(session:u64,transport:u64,geometry:u64,w:u32,h:u32,
    tw:u32,th:u32,stride:u32,pixel_budget:usize,codec_budget:usize,optimized:i32,incremental:i32)->i64{
    evnc_frame_create_codec(session,transport,geometry,w,h,tw,th,stride,pixel_budget,codec_budget,optimized,incremental,0)
}
/// Codec extension v2 adds hashed mode 2; previous IDs and entry points unchanged.
#[no_mangle]
pub extern "C" fn evnc_frame_create_codec(session:u64,transport:u64,geometry:u64,w:u32,h:u32,
    tw:u32,th:u32,stride:u32,pixel_budget:usize,codec_budget:usize,optimized:i32,incremental:i32,policy:i32)->i64{
    create(session,transport,geometry,w,h,tw,th,stride,pixel_budget,codec_budget,optimized,incremental,policy,
        Store::debug_mapping_requested())
}
#[no_mangle]
pub extern "C" fn evnc_frame_create_uvpp(session:u64,transport:u64,geometry:u64,w:u32,h:u32,
    tw:u32,th:u32,stride:u32,pixel_budget:usize,codec_budget:usize,incremental:i32,policy:i32)->i64{
    if (tw,th,stride)!=(64,32,0){return INVALID;}
    create(session,transport,geometry,w,h,tw,th,stride,pixel_budget,codec_budget,1,incremental,policy,true)
}
#[allow(clippy::too_many_arguments)]
fn create(session:u64,transport:u64,geometry:u64,w:u32,h:u32,tw:u32,th:u32,stride:u32,pixel_budget:usize,
    codec_budget:usize,optimized:i32,incremental:i32,policy:i32,prefer_mapping:bool)->i64{
    boundary(||{
        let (w,h,tw,th,stride)=(w as usize,h as usize,tw as usize,th as usize,stride as usize);
        let incremental=incremental!=0;
        let Some(store_budget)=geometry_store_budget(w,h,tw,th,stride,incremental,pixel_budget) else{return INVALID;};
        if session==0||transport==0||geometry==0||codec_budget>MAX_CODEC||!matches!(policy,0|1|2){return INVALID;}
        {
            let Ok(mut r)=registry().lock() else{return FAILED;};
            if r.creating||r.reserved.strong_count()!=0||r.owner.is_some()||r.capture.is_some(){return FAILED;}
            r.creating=true;
        }
        let _guard=Creating;
        let Ok(s)=Session::new_with_backing(Identity{session,transport,geometry},w,h,tw,th,store_budget,codec_budget,optimized!=0,incremental,policy,prefer_mapping)
            else{return FAILED;};
        let mut scratch=Vec::new();
        if scratch.try_reserve_exact(RAW_PIXELS).is_err(){return FAILED;}
        scratch.resize(RAW_PIXELS,0);
        let reader=s.reader();
        let arena_owner=s.arena_owner();
        let o=Arc::new(Owner{writer:Mutex::new(Writer{session:s,scratch}),
            geometry:Mutex::new(Geometry{identity:Identity{session,transport,geometry},reader,
                width:w,height:h,output_stride:stride,arena_owner}),
            applied:Mutex::new(None),closed:AtomicBool::new(false),admission:Arc::new(()),gpu_applied:Mutex::new(None),
            gpu_sparse:Mutex::new(None)});
        let Ok(mut r)=registry().lock() else{return FAILED;};
        let Some(id)=r.id() else{return FAILED;};
        r.reserved=Arc::downgrade(&o.admission);
        r.owner=Some((id,o));
        id as i64
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_codec_policy(id:u64)->i64{
    boundary(||{
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(w)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire){return INVALID;}
        i64::from(w.session.codec_policy())
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_arena_bytes(id:u64)->i64{
    boundary(||{
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(w)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire){return INVALID;}
        w.session.arena_bytes() as i64
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_arena_admission(id:u64)->i64{
    boundary(||writer(id,|w|i64::from(w.session.arena_admission())))
}

/// Guard cold attachment against the selected arena belonging to a different geometry.
/// Never contend with a reader holding the geometry mutex through a resize.
#[no_mangle]
pub extern "C" fn evnc_frame_gpu_arena_matches(transport:u64,geometry:u64,arena:usize)->i32{
    let result=boundary(||{
        let Some(o)=registry().lock().ok().and_then(|r|r.owner.as_ref().map(|(_,o)|o.clone())) else{return 0;};
        let Ok(g)=o.geometry.try_lock() else{return 0;};
        i64::from(!o.closed.load(Ordering::Acquire)&&g.identity.transport==transport
            &&g.identity.geometry==geometry&&g.arena_owner==arena)
    });
    i32::from(result==1)
}
/// Returns 1 for a live lease (retryable), 0 on success, negative on fatal rejection.
#[no_mangle]
pub extern "C" fn evnc_frame_resize(id:u64,generation:u64,w:u32,h:u32,tw:u32,th:u32,stride:u32,budget:usize)->i64{
    boundary(||{
        let (w,h,tw,th,stride)=(w as usize,h as usize,tw as usize,th as usize,stride as usize);
        let Some(o)=owner(id) else{return INVALID;};
        // Lock order: geometry -> writer -> applied. Registry lookup has already ended.
        let Ok(mut g)=o.geometry.lock() else{return FAILED;};
        let Ok(mut writer)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire)||generation<=g.identity.geometry{return INVALID;}
        let incremental=writer.session.incremental_refresh();
        let Some(store_budget)=geometry_store_budget(w,h,tw,th,stride,incremental,budget) else{return INVALID;};
        let identity=Identity{geometry:generation,..g.identity};
        match writer.session.resize(identity,w,h,tw,th,store_budget){
            Ok(())=>{
                *g=Geometry{identity,reader:writer.session.reader(),width:w,height:h,output_stride:stride,
                    arena_owner:writer.session.arena_owner()};
                let Ok(mut applied)=o.applied.lock() else{return FAILED;};
                *applied=None;
                0
            }
            Err(crate::mvs::packet::Error::Pixels(crate::pixel_store::Error::Busy))=>1,
            Err(_)=>FAILED,
        }
    })
}
/// Geometry statistics: v1 16-word prefix or v2 26 words with dispatch counters.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_store_stats(id:u64,out:*mut i64,len:usize)->i64{
    boundary(||{
        if out.is_null()||!matches!(len,16|26){return INVALID;}
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(w)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire){return INVALID;}
        let Some(values)=w.session.store_stats() else{return INVALID;};
        for (i,n) in values.iter().take(len).enumerate(){
            // SAFETY: caller provides len writable i64 values for this call.
            unsafe{out.add(i).write(if len==16 && i==0 {1}else{(*n).min(i64::MAX as u64) as i64});}
        }
        0
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_begin(id:u64)->i64{
    boundary(||writer(id,|w|status(w.session.begin())))
}
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_packet(id:u64,x:u32,y:u32,w:u32,h:u32,p:*const u8,n:usize)->i64{
    boundary(||{
        if p.is_null()||n==0||n>MAX_PACKET{return INVALID;}
        // SAFETY: caller supplies a readable direct buffer of n bytes, never retained.
        let bytes=unsafe{std::slice::from_raw_parts(p,n)};
        writer(id,|s|s.session.packet(rect(x,y,w,h),bytes).ok()
            .and_then(|v|i64::try_from(v.changed_pixels).ok()).unwrap_or(FAILED))
    })
}
/// Reader-owned diagnostic snapshot, including a retired decoder after a failed packet.
    /// SAFETY: caller provides 32 writable i64 values. No pointer retained.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_mvs_stats(id:u64,out:*mut i64,len:usize)->i64{
    boundary(||{
        if out.is_null()||len!=32{return INVALID;}
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(w)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire){return INVALID;}
        let s=w.session.stats();
        let mut v=[0u64;32];
        v[..20].copy_from_slice(&[1,s.full,s.partial,s.quant,s.decoded,s.changed,s.dct,
            s.cache_slots as u64,s.cache_refs,s.cache_hits,s.cache_misses,s.state_bytes as u64,
            s.slab_count as u64,s.slab_bytes as u64,s.quant_generation as u64,s.peak_state_bytes as u64,
            s.attempts,s.payload_bytes,s.failures,s.invalid_cache_refs]);
        v[20..28].copy_from_slice(&s.full_types);
        v[28..32].copy_from_slice(&s.partial_types);
        for (i,n) in v.iter().enumerate(){
            unsafe{out.add(i).write((*n).min(i64::MAX as u64) as i64);}
        }
        0
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_profile_enable(id:u64,enabled:i32)->i64{
    boundary(||writer(id,|w|{w.session.enable_profile(enabled!=0);0}))
}
/// SAFETY: out is writable for len i64 values. No pointer retained.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_profile_stats(id:u64,out:*mut i64,len:usize)->i64{
    boundary(||{
        if out.is_null()||!matches!(len,40|52|56|58){return INVALID;}
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(w)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire){return INVALID;}
        for (i,n) in w.session.profile_stats().iter().take(len).enumerate(){
            unsafe{out.add(i).write((*n).min(i64::MAX as u64) as i64);}
        }
        0
    })
}
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_raw(id:u64,x:u32,y:u32,w:u32,h:u32,format:u32,p:*const u8,n:usize)->i64{
    boundary(||{
        // 5 = ARD big-endian RGB555 (two wire bytes), 2/4 = negotiated RFB.
        let stride=match format{2|5=>2,4=>4,_=>return INVALID};
        let Some(count)=(w as usize).checked_mul(h as usize) else{return INVALID;};
        if p.is_null()||count==0||n>RAW_BYTES||count>RAW_PIXELS
            ||count.checked_mul(stride)!=Some(n){return INVALID;}
        // SAFETY: caller supplies a readable direct buffer for this synchronous operation.
        let bytes=unsafe{std::slice::from_raw_parts(p,n)};
        writer(id,|s|{
            let scratch=&mut s.scratch[..count];
            match format {
                2=>pixels::convert(Format::Rgb565,bytes,scratch),
                4=>pixels::convert(Format::Rgb888,bytes,scratch),
                _=>for (b,d) in bytes.chunks_exact(2).zip(scratch.iter_mut()) {
                    let v=u32::from(u16::from_be_bytes([b[0],b[1]]));
                    let expand=|n:u32| (n<<3)|(n>>2);
                    *d=0xff000000|(expand((v>>10)&31)<<16)|(expand((v>>5)&31)<<8)|expand(v&31);
                }
            }
            status(s.session.raw(rect(x,y,w,h),scratch,w as usize))
        })
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_copy(id:u64,sx:u32,sy:u32,x:u32,y:u32,w:u32,h:u32)->i64{
    boundary(||writer(id,|s|status(s.session.copy_rect(sx as usize,sy as usize,rect(x,y,w,h)))))
}
#[no_mangle]
pub extern "C" fn evnc_frame_commit(id:u64,complete:i32)->i64{
    boundary(||writer(id,|s|s.session.commit(complete!=0).ok()
        .and_then(|v|i64::try_from(v).ok()).unwrap_or(FAILED)))
}
#[no_mangle]
pub extern "C" fn evnc_frame_commit_auto(id:u64)->i64{
    boundary(||writer(id,|s|s.session.commit_auto().ok()
        .and_then(|v|i64::try_from(v).ok()).unwrap_or(FAILED)))
}
#[no_mangle]
pub extern "C" fn evnc_frame_commit_auto_damage(id:u64)->i64{
    boundary(||writer(id,|s|s.session.commit_auto_damage().ok()
        .and_then(|(seq,changed)|i64::try_from(seq).ok()
            .and_then(|v|v.checked_mul(2)).map(|v|v|i64::from(changed)))
        .unwrap_or(FAILED)))
}
#[no_mangle]
pub extern "C" fn evnc_frame_abort(id:u64)->i64{
    boundary(||writer(id,|s|{s.session.abort();0}))
}
#[no_mangle]
pub extern "C" fn evnc_frame_close(id:u64)->i64{
    boundary(||{
        let removed={
            let Ok(mut r)=registry().lock() else{return FAILED;};
            if !r.owner.as_ref().is_some_and(|(n,_)|*n==id){return INVALID;}
            let (_,o)=r.owner.take().unwrap();
            o.closed.store(true,Ordering::Release);
            o
        };
        // Destruction and outstanding writer drain occur outside registry lock.
        drop(removed);0
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_acquire(id:u64,output:u64)->i64{
    boundary(||{
        if output==0{return INVALID;}
        let Some(o)=owner(id) else{return INVALID;};
        let Ok(g)=o.geometry.lock() else{return FAILED;};
        let Some(lease)=g.reader.acquire() else{return 0;};
        let (width,height,output_stride)=(g.width,g.height,g.output_stride);
        let Ok(mut r)=registry().lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire)||!r.owner.as_ref().is_some_and(|(n,_)|*n==id)
            ||r.capture.is_some(){return 0;}
        let Some(n)=r.id() else{return FAILED;};
        r.capture=Some((n,Arc::new(Capture{owner:o.clone(),held:Mutex::new(Held{pin:Arc::new(GraphicsPin{lease,_admission:o.admission.clone()}),applied:None,attempted:false,finished:false,plan:None,gpu:None}),identity:g.identity,output,width,height,output_stride})));
        n as i64
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_sequence(id:u64)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(h)=c.held.lock() else{return FAILED;};
        i64::try_from(h.pin.lease.sequence()).unwrap_or(FAILED)
    })
}
#[inline]
fn rgba(p:u32)->u32{(p&0xff00ff00)|((p&0xff)<<16)|((p>>16)&0xff)}

// The system buffer may be uninitialized. Store through raw pointers, never
// construct &mut [u32] from that memory. ARM64 Android guarantees ASIMD.
#[inline]
unsafe fn rgba_row(src:&[u32], dst:*mut u32){
    #[cfg(all(target_arch="aarch64",target_endian="little",target_feature="neon"))]
    unsafe{rgba_row_neon(src,dst);}
    #[cfg(not(all(target_arch="aarch64",target_endian="little",target_feature="neon")))]
    unsafe{rgba_row_scalar(src,dst);}
}
#[inline]
unsafe fn rgba_row_scalar(src:&[u32],dst:*mut u32){
    for (i,&s) in src.iter().enumerate(){unsafe{dst.add(i).write(rgba(s));}}
}
#[cfg(all(target_arch="aarch64",target_endian="little"))]
#[inline]
#[target_feature(enable="neon")]
unsafe fn rgba_row_neon(src:&[u32],dst:*mut u32){
    use std::arch::aarch64::*;
    // Four BGRA pixels in memory -> four RGBA pixels. Same alpha and green.
    let order=[2u8,1,0,3,6,5,4,7,10,9,8,11,14,13,12,15];
    let groups=src.len()/4;
    unsafe{
        let indices=vld1q_u8(order.as_ptr());
        // Tile rows are usually 32/64 pixels. Issue four independent table
        // lookups per iteration so loads, shuffles and stores can overlap.
        // The remaining complete vectors and scalar tail retain exact bounds.
        let wide=groups/4*4;
        for i in (0..wide).step_by(4){
            let from=src.as_ptr().add(i*4);
            let to=dst.add(i*4);
            let a=vld1q_u8(from.cast());
            let b=vld1q_u8(from.add(4).cast());
            let c=vld1q_u8(from.add(8).cast());
            let d=vld1q_u8(from.add(12).cast());
            vst1q_u8(to.cast(),vqtbl1q_u8(a,indices));
            vst1q_u8(to.add(4).cast(),vqtbl1q_u8(b,indices));
            vst1q_u8(to.add(8).cast(),vqtbl1q_u8(c,indices));
            vst1q_u8(to.add(12).cast(),vqtbl1q_u8(d,indices));
        }
        for i in wide..groups{
            let pixels=vld1q_u8(src.as_ptr().add(i*4).cast());
            vst1q_u8(dst.add(i*4).cast(),vqtbl1q_u8(pixels,indices));
        }
        rgba_row_scalar(&src[groups*4..],dst.add(groups*4));
    }
}
/// Output format 0 = native u32 ARGB; 1 = little-endian RGBA bytes for Android Bitmap.
/// SAFETY: caller supplies exclusive writable initialized memory for len bytes. No alias with
/// native store; output belongs to caller and must not be concurrently rendered/mutated.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_apply(id:u64,p:*mut u32,len:usize,stride:usize,format:i32)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let o=&c.owner;
        let Some(needed)=stride.checked_mul(c.height) else{return INVALID;};
        if c.output_stride==0||p.is_null()||!p.is_aligned()||stride%4!=0||stride<c.width*4
            ||stride>c.output_stride||needed>len||needed>PIXEL_BUDGET||!(0..=1).contains(&format){
            return INVALID;
        }
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.attempted||held.finished||held.gpu.is_some()||!held.pin.lease.trusted(){return INVALID;}
        held.attempted=true;
        let previous=match o.applied.lock(){Ok(v)=>*v,Err(_)=>return FAILED};
        // SAFETY: pointer alignment, size and stride validated; JNI owns the destination.
        let dst=unsafe{std::slice::from_raw_parts_mut(p,needed/4)};
        let mut bytes=0u64;
        let stride=stride/4;
        let applied=held.pin.lease.apply(previous,c.output,|r,src|{
            for y in 0..r.h{
                let start=(r.y+y)*stride+r.x;
                let target=&mut dst[start..start+r.w];
                let source=&src[y*r.w..(y+1)*r.w];
                if format==0{target.copy_from_slice(source);}
                else{for (d,&s) in target.iter_mut().zip(source){*d=rgba(s);}}
            }
            bytes+=(r.w*r.h*4) as u64;
            Ok::<_,()>(())
        }).expect("infallible checked pixel copy");
        held.applied=Some(applied);
        bytes as i64
    })
}
// NativeWindow buffers are managed by Android. Each lock returns a dirty rectangle
// which may expand the requested damage; every pixel in that expanded region is restored.
fn intersection(a:Rect,b:Rect)->Option<Rect>{
    let x=a.x.max(b.x);let y=a.y.max(b.y);
    let r=(a.x+a.w).min(b.x+b.w);let d=(a.y+a.h).min(b.y+b.h);
    if r<=x||d<=y{None}else{Some(Rect{x,y,w:r-x,h:d-y})}
}
// Caller has validated the output crop, region, pointer, alignment, stride
// and length. The immutable tile storage is tightly packed. Only the
// intersection may be written; destination padding is never touched.
#[inline]
unsafe fn copy_surface_tile(tile:Rect,src:&[u32],expanded:Rect,crop:Rect,
                            dst:*mut u32,stride:usize)->u64{
    let Some(r)=intersection(tile,expanded) else{return 0;};
    let first=(r.y-tile.y)*tile.w+r.x-tile.x;
    let to=(r.y-crop.y)*stride+r.x-crop.x;
    if r.w==tile.w {
        // The common interior tile has contiguous source rows. Take one
        // bounded slice for the entire span, not a bounds check for each row.
        let rows=&src[first..first+r.w*r.h];
        if stride==r.w {
            unsafe{rgba_row(rows,dst.add(to));}
        }else{
            for (y,row) in rows.chunks_exact(r.w).enumerate(){
                unsafe{rgba_row(row,dst.add(to+y*stride));}
            }
        }
    }else{
        // Partial first/last tile columns retain exact clipping.
        for y in 0..r.h{
            let from=first+y*tile.w;
            unsafe{rgba_row(&src[from..from+r.w],dst.add(to+y*stride));}
        }
    }
    (r.w*r.h*4) as u64
}
fn surface_crop(c:&Capture,x:u32,y:u32,w:u32,h:u32)->Option<Rect>{
    let r=rect(x,y,w,h);
    if c.output_stride!=0||r.w==0||r.h==0||r.x>=c.width||r.y>=c.height
        ||r.w>c.width-r.x||r.h>c.height-r.y{None}else{Some(r)}
}
fn surface_damage(c:&Capture,h:&mut Held,crop:Rect)->Result<SurfacePlan,i64>{
    if let Some(plan)=h.plan.filter(|plan|plan.crop==crop){return Ok(plan);}
    let previous=*c.owner.applied.lock().map_err(|_|FAILED)?;
    let (damage,token)=h.pin.lease.damage_bounds(previous,c.output,crop).map_err(|_|FAILED)?;
    let plan=SurfacePlan{crop,damage,token};
    h.plan=Some(plan);
    Ok(plan)
}
/// SAFETY: caller provides four writable int32 values. Damage is crop-relative.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_surface_plan(id:u64,x:u32,y:u32,w:u32,h:u32,out:*mut i32)->i64{
    boundary(||{
        if out.is_null(){return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Some(crop)=surface_crop(&c,x,y,w,h) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.attempted||held.finished||held.gpu.is_some()||!held.pin.lease.trusted(){return INVALID;}
        let Ok(plan)=surface_damage(&c,&mut held,crop) else{return FAILED;};
        let damage=plan.damage;
        let values=damage.map_or([0;4],|d|[(d.x-crop.x) as i32,(d.y-crop.y) as i32,
            (d.x+d.w-crop.x) as i32,(d.y+d.h-crop.y) as i32]);
        unsafe{std::ptr::copy_nonoverlapping(values.as_ptr(),out,4);}
        if damage.is_some(){1}else{0}
    })
}
/// SAFETY: caller owns an exclusive Android buffer for len bytes, with RGBA8888
/// pixels. No Java or Native pointers are retained. A zero-area call acknowledges
/// a version with no changes inside the output crop without posting a fake frame.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_surface_apply(id:u64,x:u32,y:u32,w:u32,h:u32,
    left:u32,top:u32,right:u32,bottom:u32,p:*mut u32,len:usize,stride:usize)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let Some(crop)=surface_crop(&c,x,y,w,h) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.attempted||held.finished||held.gpu.is_some()||!held.pin.lease.trusted(){return INVALID;}
        let Ok(plan)=surface_damage(&c,&mut held,crop) else{return FAILED;};
        if plan.damage.is_none()&&left==right&&top==bottom{
            held.attempted=true;
            held.applied=Some(plan.token);
            return 0;
        }
        let (l,t,r,b)=(left as usize,top as usize,right as usize,bottom as usize);
        if l>=r||t>=b||r>crop.w||b>crop.h||p.is_null()||!p.is_aligned()
            ||stride%4!=0||stride<crop.w*4{return INVALID;}
        let Some(needed)=stride.checked_mul(crop.h) else{return INVALID;};
        // Separate system buffer bound, including stride padding; no app allocation.
        if needed>len||needed>72*1024*1024{return INVALID;}
        let expanded=Rect{x:crop.x+l,y:crop.y+t,w:r-l,h:b-t};
        if plan.damage.is_some_and(|d|intersection(d,expanded)!=Some(d)){return INVALID;}
        held.attempted=true;
        // A newly dequeued system buffer can be uninitialized. Write through the
        // validated raw pointer; never construct a reference to its uninitialized pixels.
        let stride=stride/4;
        let mut bytes=0u64;
        let applied=held.pin.lease.apply_region(expanded,c.output,|tile,src|{
            // SAFETY: crop, expanded region, stride, alignment and total
            // length validated; source and system buffer cannot alias.
            bytes+=unsafe{copy_surface_tile(tile,src,expanded,crop,p,stride)};
        });
        let Ok(applied)=applied else{return FAILED;};
        held.applied=Some(applied);
        bytes as i64
    })
}

/// GPU-only crop damage. Returns 2 seed, 1 delta, 0 unchanged, or error.
/// Output is [base, target, crop-relative left, top, right, bottom].
/// SAFETY: out provides six writable i64 values and is not retained.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_plan(id:u64,epoch:u64,base:u64,
    x:u32,y:u32,w:u32,h:u32,out:*mut i64)->i64{
    unsafe{gpu_plan::<false>(id,epoch,base,x,y,w,h,out)}
}
/// Same exact identity and no-change proof; changed frames sample the whole crop.
/// SAFETY: out provides six writable i64 values and is not retained.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_plan_direct(id:u64,epoch:u64,base:u64,
    x:u32,y:u32,w:u32,h:u32,out:*mut i64)->i64{
    unsafe{gpu_plan::<true>(id,epoch,base,x,y,w,h,out)}
}
#[allow(clippy::too_many_arguments)]
unsafe fn gpu_plan<const DIRECT:bool>(id:u64,epoch:u64,base:u64,x:u32,y:u32,w:u32,h:u32,out:*mut i64)->i64{
    boundary(||{
        if out.is_null()||epoch==0{return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Some(crop)=surface_crop(&c,x,y,w,h) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||held.plan.is_some()||held.gpu.is_some()||!held.pin.lease.trusted()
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
        // A mismatched baseline may require retiring the texture first, unless
        // the caller explicitly bumped output token to re-seed the same version.
        if previous.is_none()&&base!=0&&target<=base&&!forced_same_version_rebuild{return INVALID;}
        let prior_token=previous.map(|p|p.token);
        let bounds=if DIRECT{held.pin.lease.direct_damage(prior_token,epoch,crop)}
            else{held.pin.lease.damage_bounds(prior_token,epoch,crop)};
        let Ok((damage,token))=bounds else{return FAILED;};
        let baseline=GpuBaseline{identity:c.identity,crop,output:c.output,epoch,sequence:target,token};
        let values=damage.map_or([base as i64,target as i64,0,0,0,0],|r|
            [if previous.is_some(){base as i64}else{0},target as i64,
             (r.x-crop.x) as i64,(r.y-crop.y) as i64,
             (r.x+r.w-crop.x) as i64,(r.y+r.h-crop.y) as i64]);
        held.gpu=Some(GpuPlan{baseline,previous,damage,rows:0,confirmed:false,sparse:false});
        unsafe{std::ptr::copy_nonoverlapping(values.as_ptr(),out,6);}
        if previous.is_none(){2}else if damage.is_some(){1}else{0}
    })
}
/// Keep the immutable version and its allocation ticket, not the transport
/// writer or capture metadata, through Java cancellation.
/// SAFETY: out is writable and owner is the current exclusive WSI allocation.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_snapshot(id:u64,epoch:u64,owner:*mut std::ffi::c_void,
    out:*mut *const std::ffi::c_void)->i64 {
    boundary(|| {
        if out.is_null() || owner.is_null() { return INVALID; }
        let Some(c)=capture(id) else {return INVALID;};
        let Ok(mut h)=c.held.lock() else {return FAILED;};
        let Some(mut plan)=h.gpu else {return INVALID;};
        let Some(damage)=plan.damage else {return INVALID;};
        if h.finished || h.attempted || plan.sparse || plan.confirmed || plan.rows!=0
            || plan.baseline.epoch!=epoch || c.owner.closed.load(Ordering::Acquire) {return INVALID;}
        let Some(index)=(unsafe { h.pin.lease.prepare_direct(owner) }) else {return INVALID;};
        plan.rows=damage.h;
        h.gpu=Some(plan);
        unsafe { out.write(Arc::into_raw(h.pin.clone()).cast()) };
        index as i64
    })
}

/// SAFETY: ptr is exactly one outstanding reference from evnc_frame_gpu_snapshot.
/// It is never passed to Java, nor interpreted by the Vulkan library.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_unpin(ptr:*const std::ffi::c_void) {
    if !ptr.is_null() { unsafe { drop(Arc::from_raw(ptr.cast::<GraphicsPin>())) } }
}

/// Exclusive renderer acknowledges only the actual committed/queued version.
/// The unchanged path retains the prior real texture version.
#[no_mangle]
pub extern "C" fn evnc_frame_gpu_ack(id:u64,epoch:u64,committed:u64,submitted:u64)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.finished||held.attempted||!held.pin.lease.trusted()||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        let Some(mut plan)=held.gpu else{return INVALID;};
        if plan.sparse||plan.baseline.epoch!=epoch||plan.confirmed{return INVALID;}
        let expected=if let Some(damage)=plan.damage{
            if plan.rows!=damage.h{return INVALID;}
            plan.baseline.sequence
        }else{
            let Some(previous)=plan.previous else{return INVALID;};
            previous.sequence
        };
        if committed!=expected||submitted!=expected{return INVALID;}
        plan.confirmed=true;held.gpu=Some(plan);held.attempted=true;
        0
    })
}

/* GPU staging ABI: read-only immutable capture; no token or lease retirement.
 * A later producer may only acknowledge after independently proving that the
 * complete version reached its output. No changes to the CPU copy contract. */
/// SAFETY: destination is exclusive mapped writable memory, disjoint from
/// the store, for at least len bytes. No reference to uninitialized memory.
/// Format 0 = BGRA bytes (native little-endian ARGB); 1 = RGBA bytes.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_gpu_copy_region(id:u64,sequence:u64,x:u32,y:u32,w:u32,h:u32,
    dst:*mut u32,len:usize,format:u32)->i64{
    boundary(||{
        if !cfg!(target_endian="little")||dst.is_null()||!dst.is_aligned()
            ||format>1||sequence==0{return INVALID;}
        let Some(c)=capture(id) else{return INVALID;};
        let Some(region)=surface_crop(&c,x,y,w,h) else{return INVALID;};
        let Some(bytes)=region.w.checked_mul(region.h).and_then(|n|n.checked_mul(4)) else{return INVALID;};
        if bytes>len||len>16*1024*1024{return INVALID;}
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.attempted||held.finished||!held.pin.lease.trusted()||held.pin.lease.sequence()!=sequence
            ||c.owner.closed.load(Ordering::Acquire){return INVALID;}
        if let Some(plan)=held.gpu{
            let Some(damage)=plan.damage else{return INVALID;};
            if plan.sparse||plan.confirmed||region.x!=damage.x||region.w!=damage.w
                ||region.y!=damage.y+plan.rows||region.h>damage.h-plan.rows{return INVALID;}
        }
        let Ok(copied)=(unsafe{copy_gpu_pixels(&c,&held.pin.lease,region,dst,format)}) else{return FAILED;};
        if copied!=bytes as u64{return FAILED;}
        if let Some(plan)=held.gpu.as_mut(){plan.rows+=region.h;}
        bytes as i64
    })
}

/// SAFETY: region is validated and dst is an exclusive tightly packed
/// allocation for region.w * region.h u32 pixels. Format is 0 or 1.
unsafe fn copy_gpu_pixels(c:&Capture,lease:&Lease,region:Rect,dst:*mut u32,format:u32)->Result<u64,i64>{
    if format==0 {
        let pixels=lease.visit_gpu_copy_spans(region,|offset,src|{
            // SAFETY: the validated immutable span is within the exclusive
            // tightly packed mapped region; source and destination cannot
            // alias. Do not form a reference to uninitialized mapped bytes.
            unsafe{std::ptr::copy_nonoverlapping(src.as_ptr(),dst.add(offset),src.len());}
        }).map_err(|_|FAILED)?;
        return Ok(pixels as u64*4);
    }
    let mut copied=0u64;
    lease.apply_region(region,c.output,|tile,src|{
        // SAFETY: existing RGBA transfer path; validated source, destination
        // geometry, independent exclusive mapped storage and exact stride.
        copied+=unsafe{copy_surface_tile(tile,src,region,region,dst,region.w)};
    }).map_err(|_|FAILED)?;
    Ok(copied)
}

// The optional GPU retirement proof must not bloat the CPU finish path.
#[inline(never)]
fn finish_gpu(c:&Capture,plan:GpuPlan,applied:i32,id:u64,trusted:bool)->i64{
    // GPU acknowledgement never certifies a CPU output buffer.
    let Ok(mut cpu)=c.owner.applied.lock() else{return FAILED;};
    *cpu=None;
    let Ok(mut gpu)=c.owner.gpu_applied.lock() else{return FAILED;};
    let sparse_proof=!plan.sparse||gpu_sparse::finish(c,id);
    let confirmed=applied!=0&&trusted&&plan.confirmed&&sparse_proof&&!c.owner.closed.load(Ordering::Acquire);
    *gpu=if confirmed{
        if plan.damage.is_some(){Some(plan.baseline)}else{plan.previous}
    }else{None};
    if applied!=0&&!confirmed{INVALID}else{0}
}

#[no_mangle]
pub extern "C" fn evnc_frame_finish(id:u64,applied:i32)->i64{
    boundary(||{
        let c={
            let Ok(mut r)=registry().lock() else{return FAILED;};
            if !r.capture.as_ref().is_some_and(|(n,_)|*n==id){return INVALID;}
            r.capture.take().unwrap().1
        };
        let Ok(mut h)=c.held.lock() else{return FAILED;};
        h.finished=true;
        if let Some(plan)=h.gpu{
            return finish_gpu(&c,plan,applied,id,h.pin.lease.trusted());
        }
        if applied!=0{
            let Ok(mut previous)=c.owner.applied.lock() else{return FAILED;};
            if !h.pin.lease.trusted(){*previous=None;return INVALID;}
            if let Some(token)=h.applied{
                *previous=Some(token);
            }else{
                if h.plan.is_some(){*previous=None;}
                return INVALID;
            }
        }else if h.plan.is_some(){
            // After a planned Android surface operation we cannot prove the
            // system buffer remains intact (lock validation/copy/post may fail).
            // Force a full crop restore on the next lease, even if the caller
            // reuses its output token. A direct-buffer discard is different.
            let Ok(mut previous)=c.owner.applied.lock() else{return FAILED;};
            *previous=None;
        }
        0
    })
}

#[cfg(test)]
mod surface_tests {
    use super::*;
    #[test]
    fn surface_row_conversion_matches_scalar_for_all_alignment_and_tail_lengths(){
        let mut seed=9u32;
        let mut input=[0u32;137];
        for p in &mut input{seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);*p=seed;}
        for offset in 0..4{
            for len in 0..=129{
                let mut output=[0x12345678u32;137];
                unsafe{rgba_row(&input[offset..offset+len],output.as_mut_ptr().add(offset));}
                for i in 0..output.len(){
                    let expected=if i>=offset&&i<offset+len{rgba(input[i])}else{0x12345678};
                    assert_eq!(output[i],expected,"offset={offset} len={len} index={i}");
                }
            }
        }
    }

    // Independent per-pixel reference verifies full source rows, clipped
    // edges, disjoint tiles, contiguous destination and padded stride.
    #[test]
    fn surface_tile_copy_matches_reference_with_clipping_and_padding(){
        let mut seed=123u32;
        for tw in [8usize,31,32,63,64]{
            let tile=Rect{x:7,y:9,w:tw,h:17};
            let src:Vec<u32>=(0..tw*17).map(|_|{
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);seed
            }).collect();
            for crop in [tile,Rect{x:3,y:4,w:tw+12,h:25},
                Rect{x:8,y:10,w:tw-2,h:15}]{
                for region in [crop,Rect{x:crop.x,y:crop.y,w:crop.w,h:1},
                    Rect{x:crop.x+1,y:crop.y+1,w:crop.w-2,h:crop.h-2},
                    Rect{x:crop.x+crop.w-1,y:crop.y+crop.h-1,w:1,h:1}]{
                    for padding in [0usize,1,7]{
                        let stride=crop.w+padding;
                        let mut actual=vec![0x12345678u32;stride*crop.h+2];
                        let mut expected=actual.clone();
                        let mut count=0;
                        for y in region.y..region.y+region.h{
                            for x in region.x..region.x+region.w{
                                if x>=tile.x&&x<tile.x+tile.w&&y>=tile.y&&y<tile.y+tile.h{
                                    expected[1+(y-crop.y)*stride+x-crop.x]=rgba(src[(y-tile.y)*tw+x-tile.x]);
                                    count+=4;
                                }
                            }
                        }
                        let bytes=unsafe{copy_surface_tile(tile,&src,region,crop,actual.as_mut_ptr().add(1),stride)};
                        assert_eq!(bytes,count);
                        assert_eq!(actual,expected,"tile={tw} crop={crop:?} region={region:?} stride={stride}");
                    }
                }
            }
        }
    }

    #[test]
    fn system_output_damage_and_expansion_preserve_pixels() {
        let w=64;let h=64;let required=evnc_frame_required(w,h,32,32,0);
        assert!(required>0);
        assert_eq!(evnc_frame_required(w,h,32,32,w*4)-required,(w*h*4) as i64);
        let id=evnc_frame_create(9,9,1,w,h,32,32,0,required as usize,16*1024*1024,0) as u64;
        assert!(id>0);
        let raw=vec![0x21u8;(w*h*4) as usize];
        assert_eq!(evnc_frame_begin(id),0);
        assert_eq!(unsafe{evnc_frame_raw(id,0,0,w,h,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),1);
        let cap=evnc_frame_acquire(id,1) as u64;
        let mut damage=[0;4];
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,64,64]);
        let mut output=vec![0u32;(w*h) as usize];
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,0,0,w,h,0,0,w,h,output.as_mut_ptr(),output.len()*4,(w*4) as usize)},(w*h*4) as i64);
        assert_eq!(evnc_frame_finish(cap,1),0);
        assert_eq!(evnc_frame_begin(id),0);
        let raw=[0u8,0,0xff,0];
        assert_eq!(unsafe{evnc_frame_raw(id,1,1,1,1,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),2);
        let cap=evnc_frame_acquire(id,1) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,8,8]);
        // A repeated plan uses the same immutable capture and crop.
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,8,8]);
        // Android may expand the dirty region. Restore unchanged pixels there too.
        output.fill(0);
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,0,0,w,h,0,0,w,h,output.as_mut_ptr(),output.len()*4,(w*4) as usize)},(w*h*4) as i64);
        assert_eq!(output[0],0xff212121);
        assert_eq!(output[65],0xff0000ff);
        assert_eq!(evnc_frame_finish(cap,1),0);
        // New crop/output identity forces a full baseline of the crop, not the old window.
        let cap=evnc_frame_acquire(id,2) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,32,32,32,32,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,32,32]);
        // Changing crop invalidates the cached plan rather than reusing its coordinates.
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,64,64]);
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,32,32,32,32,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,32,32]);
        let mut cropped=vec![0u32;40*32];
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,32,32,32,32,0,0,32,32,cropped.as_mut_ptr(),cropped.len()*4,40*4)},4096);
        assert_eq!(cropped[0],0xff212121);
        assert_eq!(cropped[32],0); // stride padding untouched
        assert_eq!(evnc_frame_finish(cap,1),0);
        // Update outside the output crop: logical apply without a new physical post.
        assert_eq!(evnc_frame_begin(id),0);
        let raw=[0xffu8,0,0,0];
        assert_eq!(unsafe{evnc_frame_raw(id,1,1,1,1,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),3);
        let cap=evnc_frame_acquire(id,2) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,32,32,32,32,damage.as_mut_ptr())},0);
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,32,32,32,32,0,0,0,0,std::ptr::null_mut(),0,0)},0);
        assert_eq!(evnc_frame_finish(cap,1),0);
        // A failure after planning must invalidate even a same-output history.
        assert_eq!(evnc_frame_begin(id),0);
        assert_eq!(unsafe{evnc_frame_raw(id,33,33,1,1,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),4);
        let cap=evnc_frame_acquire(id,2) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,32,32,32,32,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,8,8]);
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,32,32,32,32,0,0,1,1,cropped.as_mut_ptr(),cropped.len()*4,40*4)},INVALID);
        assert_eq!(evnc_frame_finish(cap,0),0);
        let cap=evnc_frame_acquire(id,2) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,32,32,32,32,damage.as_mut_ptr())},1);
        assert_eq!(damage,[0,0,32,32]);
        cropped.fill(0);
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,32,32,32,32,0,0,32,32,cropped.as_mut_ptr(),cropped.len()*4,40*4)},4096);
        assert_eq!(cropped[0],0xff212121);
        assert_eq!(cropped[32],0);
        assert_eq!(evnc_frame_finish(cap,1),0);
        // Restore the full output then move a block through 24 committed
        // updates. Skip two publications each time, never drop wire updates.
        // Compare every accepted output to the deterministic pixel oracle.
        let mut oracle=vec![0x212121u32;(w*h) as usize];
        let cap=evnc_frame_acquire(id,3) as u64;
        assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
        assert_eq!(unsafe{evnc_frame_surface_apply(cap,0,0,w,h,0,0,w,h,output.as_mut_ptr(),output.len()*4,(w*4) as usize)},(w*h*4) as i64);
        assert_eq!(evnc_frame_finish(cap,1),0);
        for (dst,&p) in oracle.iter_mut().zip(output.iter()){*dst=p;}
        for frame in 0..24u32{
            let x=(frame*13)%(w-7);let y=(frame*11)%(h-7);
            let raw=vec![0x40u8+frame as u8;8*8*4];
            assert_eq!(evnc_frame_begin(id),0);
            if frame>0{
                let px=((frame-1)*13)%(w-7);let py=((frame-1)*11)%(h-7);
                let erase=[0x21u8;8*8*4];
                assert_eq!(unsafe{evnc_frame_raw(id,px,py,8,8,4,erase.as_ptr(),erase.len())},0);
                for yy in py..py+8{for xx in px..px+8{
                    oracle[(yy*w+xx) as usize]=0xff212121;
                }}
            }
            assert_eq!(unsafe{evnc_frame_raw(id,x,y,8,8,4,raw.as_ptr(),raw.len())},0);
            let packed=evnc_frame_commit_auto_damage(id);
            assert_eq!(packed,((5+frame as i64)*2)|1);
            let c=0x40+frame;
            for yy in y..y+8{for xx in x..x+8{
                oracle[(yy*w+xx) as usize]=0xff000000|c<<16|c<<8|c;
            }}
            if frame%3!=2{continue;}
            let cap=evnc_frame_acquire(id,3) as u64;
            assert_eq!(unsafe{evnc_frame_surface_plan(cap,0,0,w,h,damage.as_mut_ptr())},1);
            assert!(unsafe{evnc_frame_surface_apply(cap,0,0,w,h,damage[0] as u32,damage[1] as u32,
                damage[2] as u32,damage[3] as u32,output.as_mut_ptr(),output.len()*4,(w*4) as usize)}>0);
            assert_eq!(output,oracle,"skipped-commit damage at frame {frame}");
            assert_eq!(evnc_frame_finish(cap,1),0);
        }
        assert_eq!(evnc_frame_begin(id),0);
        assert_eq!(evnc_frame_commit_auto_damage(id),58);
        assert_eq!(evnc_frame_close(id),0);
        // The registry is process-global: exercise the GPU geometry case
        // in this same serial fixture, not in a competing test owner.
        let id=evnc_frame_create(9,10,1,w,h,32,32,0,required as usize,16*1024*1024,0) as u64;
        assert!(id>0);
        let raw=vec![0x33u8;(w*h*4) as usize];
        assert_eq!(evnc_frame_begin(id),0);
        assert_eq!(unsafe{evnc_frame_raw(id,0,0,w,h,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),1);
        let cap=evnc_frame_acquire(id,7) as u64;
        let mut plan=[0i64;6];
        assert_eq!(unsafe{evnc_frame_gpu_plan(cap,9,0,0,0,w,h,plan.as_mut_ptr())},2);
        assert_eq!(unsafe{evnc_frame_gpu_copy_region(cap,1,0,0,w,h,output.as_mut_ptr(),output.len()*4,0)},(w*h*4) as i64);
        assert_eq!(evnc_frame_gpu_ack(cap,9,1,1),0);
        assert_eq!(evnc_frame_finish(cap,1),0);
        assert_eq!(evnc_frame_resize(id,2,w,h,32,32,0,required as usize),0);
        assert_eq!(evnc_frame_begin(id),0);
        assert_eq!(unsafe{evnc_frame_raw(id,0,0,w,h,4,raw.as_ptr(),raw.len())},0);
        assert_eq!(evnc_frame_commit_auto(id),1);
        let cap=evnc_frame_acquire(id,7) as u64;
        // Same crop, epoch, output and sequence do not prove the new geometry.
        assert_eq!(unsafe{evnc_frame_gpu_plan(cap,9,1,0,0,w,h,plan.as_mut_ptr())},INVALID);
        assert_eq!(unsafe{evnc_frame_gpu_plan(cap,9,0,0,0,w,h,plan.as_mut_ptr())},2);
        assert_eq!(plan,[0,1,0,0,w as i64,h as i64]);
        assert_eq!(evnc_frame_finish(cap,0),0);
        assert_eq!(evnc_frame_close(id),0);
        // All registry fixtures run serially in the same test.
        gpu_sparse::fixture();
    }
}

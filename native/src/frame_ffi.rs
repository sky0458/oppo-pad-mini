//! Packet-sized C ABI for the native session candidate. Integer handles never
//! encode addresses. The registry is held only for admission/lookup, never decode
//! or presentation. One owner (including retired leases) is admitted at a time.
use crate::mvs::session::Session;
use crate::pixel_store::{Applied, Identity, Lease, Reader, Rect, Store, PIXEL_BUDGET};
use crate::pixels::{self,Format};
use std::sync::{Arc,Weak,Mutex,OnceLock,atomic::{AtomicBool,Ordering}};
use std::panic::{catch_unwind,AssertUnwindSafe};

const RAW_BYTES:usize=256*1024;
const RAW_PIXELS:usize=RAW_BYTES/2;
const MAX_PACKET:usize=16*1024*1024;
const MAX_CODEC:usize=64*1024*1024;
const FIXED:usize=16*1024;
const INVALID:i64=-1;
const FAILED:i64=-2;

struct Writer{session:Session,scratch:Vec<u32>}
struct Geometry {
    identity:Identity,reader:Reader,width:usize,height:usize,output_stride:usize,
}
struct Owner{
    writer:Mutex<Writer>,geometry:Mutex<Geometry>,applied:Mutex<Option<Applied>>,
    closed:AtomicBool,
}
struct Held{lease:Lease,applied:Option<Applied>,attempted:bool,finished:bool}
struct Capture{owner:Arc<Owner>,held:Mutex<Held>,output:u64,width:usize,height:usize,output_stride:usize}
#[derive(Default)]
struct Registry{
    next:u64,
    owner:Option<(u64,Arc<Owner>)>,
    reserved:Weak<Owner>,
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
    boundary(||required(w as usize,h as usize,tw as usize,th as usize,stride as usize)
        .map_or(INVALID,|n|n as i64))
}
fn required(w:usize,h:usize,tw:usize,th:usize,stride:usize)->Option<usize>{
    if stride<w.checked_mul(4)?||stride%4!=0{return None;}
    let pixels=Store::required_bytes(w,h,tw,th).ok()?;
    pixels.checked_add(stride.checked_mul(h)?)?.checked_add(RAW_PIXELS*4+FIXED)
}
#[no_mangle]
pub extern "C" fn evnc_frame_create(session:u64,transport:u64,geometry:u64,w:u32,h:u32,
    tw:u32,th:u32,stride:u32,pixel_budget:usize,codec_budget:usize,optimized:i32)->i64{
    boundary(||{
        let (w,h,tw,th,stride)=(w as usize,h as usize,tw as usize,th as usize,stride as usize);
        let Some(bytes)=required(w,h,tw,th,stride) else{return INVALID;};
        if session==0||transport==0||geometry==0||bytes>pixel_budget.min(PIXEL_BUDGET)
            ||codec_budget>MAX_CODEC{return INVALID;}
        {
            let Ok(mut r)=registry().lock() else{return FAILED;};
            if r.creating||r.reserved.strong_count()!=0||r.owner.is_some()||r.capture.is_some(){return FAILED;}
            r.creating=true;
        }
        let _guard=Creating;
        let store_budget=Store::required_bytes(w,h,tw,th).expect("validated reservation");
        let Ok(s)=Session::new(Identity{session,transport,geometry},w,h,tw,th,store_budget,codec_budget,optimized!=0)
            else{return FAILED;};
        let mut scratch=Vec::new();
        if scratch.try_reserve_exact(RAW_PIXELS).is_err(){return FAILED;}
        scratch.resize(RAW_PIXELS,0);
        let reader=s.reader();
        let o=Arc::new(Owner{writer:Mutex::new(Writer{session:s,scratch}),
            geometry:Mutex::new(Geometry{identity:Identity{session,transport,geometry},reader,
                width:w,height:h,output_stride:stride}),
            applied:Mutex::new(None),closed:AtomicBool::new(false)});
        let Ok(mut r)=registry().lock() else{return FAILED;};
        let Some(id)=r.id() else{return FAILED;};
        r.reserved=Arc::downgrade(&o);
        r.owner=Some((id,o));
        id as i64
    })
}
/// Returns 1 for a live lease (retryable), 0 on success, negative on fatal rejection.
#[no_mangle]
pub extern "C" fn evnc_frame_resize(id:u64,generation:u64,w:u32,h:u32,tw:u32,th:u32,stride:u32,budget:usize)->i64{
    boundary(||{
        let (w,h,tw,th,stride)=(w as usize,h as usize,tw as usize,th as usize,stride as usize);
        let Some(bytes)=required(w,h,tw,th,stride) else{return INVALID;};
        if bytes>budget.min(PIXEL_BUDGET){return INVALID;}
        let Some(o)=owner(id) else{return INVALID;};
        // Lock order: geometry -> writer -> applied. Registry lookup has already ended.
        let Ok(mut g)=o.geometry.lock() else{return FAILED;};
        let Ok(mut writer)=o.writer.lock() else{return FAILED;};
        if o.closed.load(Ordering::Acquire)||generation<=g.identity.geometry{return INVALID;}
        let identity=Identity{geometry:generation,..g.identity};
        let Ok(store_budget)=Store::required_bytes(w,h,tw,th) else{return INVALID;};
        match writer.session.resize(identity,w,h,tw,th,store_budget){
            Ok(())=>{
                *g=Geometry{identity,reader:writer.session.reader(),width:w,height:h,output_stride:stride};
                let Ok(mut applied)=o.applied.lock() else{return FAILED;};
                *applied=None;
                0
            }
            Err(crate::mvs::packet::Error::Pixels(crate::pixel_store::Error::Busy))=>1,
            Err(_)=>FAILED,
        }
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
        r.capture=Some((n,Arc::new(Capture{owner:o.clone(),held:Mutex::new(Held{lease,applied:None,attempted:false,finished:false}),output,width,height,output_stride})));
        n as i64
    })
}
#[no_mangle]
pub extern "C" fn evnc_frame_sequence(id:u64)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let Ok(h)=c.held.lock() else{return FAILED;};
        i64::try_from(h.lease.sequence()).unwrap_or(FAILED)
    })
}
#[inline]
fn rgba(p:u32)->u32{(p&0xff00ff00)|((p&0xff)<<16)|((p>>16)&0xff)}
/// Output format 0 = native u32 ARGB; 1 = little-endian RGBA bytes for Android Bitmap.
/// SAFETY: caller supplies exclusive writable initialized memory for len bytes. No alias with
/// native store; output belongs to caller and must not be concurrently rendered/mutated.
#[no_mangle]
pub unsafe extern "C" fn evnc_frame_apply(id:u64,p:*mut u32,len:usize,stride:usize,format:i32)->i64{
    boundary(||{
        let Some(c)=capture(id) else{return INVALID;};
        let o=&c.owner;
        let Some(needed)=stride.checked_mul(c.height) else{return INVALID;};
        if p.is_null()||!p.is_aligned()||stride%4!=0||stride<c.width*4
            ||stride>c.output_stride||needed>len||needed>PIXEL_BUDGET||!(0..=1).contains(&format){
            return INVALID;
        }
        let Ok(mut held)=c.held.lock() else{return FAILED;};
        if held.attempted||held.finished{return INVALID;}
        held.attempted=true;
        let previous=match o.applied.lock(){Ok(v)=>*v,Err(_)=>return FAILED};
        // SAFETY: pointer alignment, size and stride validated; JNI owns the destination.
        let dst=unsafe{std::slice::from_raw_parts_mut(p,needed/4)};
        let mut bytes=0u64;
        let stride=stride/4;
        let applied=held.lease.apply(previous,c.output,|r,src|{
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
        if applied!=0{
            let Some(token)=h.applied else{return INVALID;};
            let Ok(mut previous)=c.owner.applied.lock() else{return FAILED;};
            *previous=Some(token);
        }
        0
    })
}

//! Host/target ownership competition. Synthetic update workload; no claim of Android FPS.
use mvs_idct_prototype::pixel_store::{flat::{FlatStore,FlatReader,FlatLease},Applied,Identity,Lease,Reader,Rect,Store,Traffic,PIXEL_BUDGET};
use std::time::Instant;

const W:usize=3840;
const H:usize=2160;
enum Engine{Tiles(Store),Flat(FlatStore)}
enum View{Tiles(Reader),Flat(FlatReader)}
enum Frame{Tiles(Lease),Flat(FlatLease)}
impl Engine{
    fn new(kind:&str,tw:usize,th:usize)->Self{
        let id=Identity{session:1,transport:2,geometry:3};
        if kind=="tiles"{Self::Tiles(Store::new(id,W,H,tw,th,PIXEL_BUDGET).unwrap())}
        else{Self::Flat(FlatStore::new(id,W,H,tw,th,PIXEL_BUDGET).unwrap())}
    }
    fn begin(&mut self){match self{Self::Tiles(s)=>s.begin(),Self::Flat(s)=>s.begin()}.unwrap();}
    fn write(&mut self,r:Rect,p:&[u32]){match self{Self::Tiles(s)=>s.write_rect(r,p,r.w),Self::Flat(s)=>s.write_rect(r,p,r.w)}.unwrap();}
    fn commit(&mut self){match self{Self::Tiles(s)=>s.commit(true),Self::Flat(s)=>s.commit(true)}.unwrap();}
    fn reader(&self)->View{match self{Self::Tiles(s)=>View::Tiles(s.reader()),Self::Flat(s)=>View::Flat(s.reader())}}
    fn traffic(&self)->Traffic{match self{Self::Tiles(s)=>s.traffic(),Self::Flat(s)=>s.traffic()}}
    fn bytes(&self)->usize{match self{Self::Tiles(s)=>s.reservation_bytes(),Self::Flat(s)=>s.reservation_bytes()}}
}
impl View{
    fn acquire(&self)->Frame{match self{Self::Tiles(r)=>Frame::Tiles(r.acquire().unwrap()),Self::Flat(r)=>Frame::Flat(r.acquire().unwrap())}}
}
impl Frame{
    fn apply(&self,previous:Option<Applied>,output:&mut[u32],copied:&mut u64)->Applied{
        let mut visit=|r:Rect,p:&[u32],stride:usize|{
            for y in 0..r.h{
                let d=(r.y+y)*W+r.x;
                output[d..d+r.w].copy_from_slice(&p[y*stride..y*stride+r.w]);
            }
            *copied+=(r.w*r.h*4) as u64;
            Ok::<_,()>(())
        };
        match self{
            Self::Tiles(l)=>l.apply(previous,1,|r,p|visit(r,p,r.w)),
            Self::Flat(l)=>l.apply(previous,1,visit),
        }.unwrap()
    }
}
fn rects(scene:&str,frame:usize)->Vec<Rect>{
    if scene=="dense"{return vec![Rect{x:0,y:0,w:W,h:H}];}
    let count=if scene=="sparse"{4}else{128};
    (0..count).map(|i|Rect{x:(i*137+frame*19)%(W-64),y:(i*73+frame*11)%(H-32),w:64,h:32}).collect()
}
fn percentile(v:&mut [u128],p:usize)->f64{
    v.sort_unstable();
    v[(v.len()*p).div_ceil(100).saturating_sub(1)] as f64/1e6
}
fn run(kind:&str,tw:usize,th:usize,scene:&str,trial:usize,frames:usize){
    let mut store=Engine::new(kind,tw,th);
    let reader=store.reader();
    let mut output=vec![0;W*H];
    let mut expected=vec![0;W*H];
    let mut copied=0;
    let mut applied=None;
    let mut input=vec![0xff000000;W*H];
    store.begin();
    store.write(Rect{x:0,y:0,w:W,h:H},&input);
    store.commit();
    expected.copy_from_slice(&input);
    applied=Some(reader.acquire().apply(applied,&mut output,&mut copied));
    let mut lease=Some(reader.acquire());
    let mut writes=Vec::with_capacity(frames);
    let mut presents=Vec::with_capacity(frames);
    let baseline=store.traffic();
    copied=0;
    for frame in 1..=frames{
        let rects=rects(scene,frame);
        let color=0xff000000u32 | ((frame as u32).wrapping_mul(0x00135791)&0x00ffffff);
        for r in &rects{
            for y in r.y..r.y+r.h{expected[y*W+r.x..y*W+r.x+r.w].fill(color);}
        }
        // Workload generation excluded from writer time.
        input.fill(color);
        let now=Instant::now();
        store.begin();
        for r in rects{store.write(r,&input[..r.w*r.h]);}
        store.commit();
        writes.push(now.elapsed().as_nanos());
        // Hold an older lease for three commits; then present the latest committed state.
        if frame%3==0{
            let now=Instant::now();
            applied=Some(lease.take().unwrap().apply(applied,&mut output,&mut copied));
            lease=Some(reader.acquire());
            presents.push(now.elapsed().as_nanos());
        }
    }
    drop(lease);
    applied=Some(reader.acquire().apply(applied,&mut output,&mut copied));
    assert!(applied.is_some());
    assert_eq!(output,expected,"latest frame reconstruction");
    let crc=output.iter().fold(0xcbf29ce484222325u64,|h,&v|(h^u64::from(v)).wrapping_mul(0x100000001b3));
    let t=store.traffic();
    println!("{kind},{tw}x{th},{scene},{trial},{frames},{:.3},{:.3},{:.3},{:.3},{},{},{},{},{crc:016x},PASS",
        percentile(&mut writes,50),percentile(&mut writes,95),percentile(&mut writes,99),
        percentile(&mut presents,95),t.cow_bytes-baseline.cow_bytes,t.written_bytes-baseline.written_bytes,
        copied,store.bytes());
}
fn main(){
    let args:Vec<_>=std::env::args().collect();
    let trials=args.get(1).map(|v|v.parse::<usize>().unwrap()).unwrap_or(5);
    let frames=args.get(2).map(|v|v.parse::<usize>().unwrap()).unwrap_or(60);
    assert!(trials>0&&frames>=3);
    println!("store,tile,scene,trial,updates,writer_p50_ms,writer_p95_ms,writer_p99_ms,apply_p95_ms,reconcile_bytes,write_bytes,delivery_bytes,reserved_bytes,checksum,correct");
    for trial in 1..=trials{
        for (tw,th) in [(32,32),(64,64),(128,32),(128,128)]{
            for scene in ["sparse","fragmented","dense"]{
                let kinds=if trial%2==0{["flat","tiles"]}else{["tiles","flat"]};
                for kind in kinds{run(kind,tw,th,scene,trial,frames);}
            }
        }
    }
}

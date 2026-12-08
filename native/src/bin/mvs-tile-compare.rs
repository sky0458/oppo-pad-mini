//! Synthetic 4K tile workloads. Same-process generic vs candidate; no Android claim.
use mvs_idct_prototype::pixel_store::{Applied,Identity,Rect,Store,Traffic,PIXEL_BUDGET};
use std::time::Instant;
const W:usize=3840;const H:usize=2160;
#[derive(Clone,Copy)]
enum Op { Write(Rect,[u32;64]), Copy(usize,usize,Rect) }
fn ops(scene:&str,frame:usize)->Vec<Op>{
    let count=match scene {"text"=>512,"spatial"=>4096,"dense"=>W*H/64,_=>unreachable!()};
    (0..count).map(|n|{
        let (x,y)=if scene=="dense"{(n%(W/8)*8,n/(W/8)*8)}
            else{((n*137+frame*11)%(W/8)*8,(n*73+frame*7)%(H/8)*8)};
        let r=Rect{x,y,w:8,h:8};
        if scene=="spatial"&&n%4!=0 {
            Op::Copy((x+W-3)%(W-7),(y+H-5)%(H-7),r)
        }else{
            let v=0xff000000|(((n+frame*119) as u32).wrapping_mul(0x135791)&0xffffff);
            Op::Write(r,[v;64])
        }
    }).collect()
}
fn present(lease:&mvs_idct_prototype::pixel_store::Lease,prior:Option<Applied>,out:&mut[u32])->Applied{
    lease.apply(prior,1,|r,p|{
        for y in 0..r.h{
            let d=(r.y+y)*W+r.x;
            out[d..d+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);
        }
        Ok::<_,()>(())
    }).unwrap()
}
fn q(values:&[u128],p:usize)->f64 {
    let mut v=values.to_vec();v.sort_unstable();v[(v.len()*p).div_ceil(100)-1] as f64/1e6
}
struct ResultRow{writer:Vec<u128>,apply:Vec<u128>,traffic:Traffic,reserved:usize,checksum:u64}
fn run(fast:bool,scene:&str,frames:usize)->ResultRow{
    let mut s=Store::new(Identity{session:1,transport:1,geometry:1},W,H,64,64,PIXEL_BUDGET).unwrap();
    let reader=s.reader();let mut out=vec![0;W*H];let initial:Vec<u32>=(0..W*H).map(|i|0xff000000|i as u32).collect();
    s.begin().unwrap();s.write_rect(Rect{x:0,y:0,w:W,h:H},&initial,W).unwrap();s.commit(true).unwrap();
    drop(initial);
    let mut applied=Some(present(&reader.acquire().unwrap(),None,&mut out));
    let mut held=Some(reader.acquire().unwrap());
    let mut writer=Vec::new();let mut apply=Vec::new();let start=s.traffic();
    for frame in 1..=frames{
        let operations=ops(scene,frame);
        let now=Instant::now();s.begin().unwrap();
        for op in operations.iter(){
            match op{
                Op::Write(r,p)=>if fast{s.write_mvs_tile(*r,p,8)}else{s.write_rect(*r,p,8)},
                Op::Copy(x,y,r)=>if fast{s.copy_mvs_tile(*x,*y,*r)}else{s.copy_rect(*x,*y,*r)},
            }.unwrap();
        }
        s.commit(true).unwrap();writer.push(now.elapsed().as_nanos());
        if frame%3==0{
            let now=Instant::now();applied=Some(present(&held.take().unwrap(),applied,&mut out));
            held=Some(reader.acquire().unwrap());apply.push(now.elapsed().as_nanos());
        }
    }
    drop(held);present(&reader.acquire().unwrap(),applied,&mut out);
    let t=s.traffic();
    ResultRow{writer,apply,traffic:Traffic{cow_bytes:t.cow_bytes-start.cow_bytes,written_bytes:t.written_bytes-start.written_bytes,changed_tiles:t.changed_tiles-start.changed_tiles},
        reserved:s.reservation_bytes(),checksum:out.iter().fold(0xcbf29ce484222325u64,|h,&v|(h^u64::from(v)).wrapping_mul(0x100000001b3))}
}
fn print(scene:&str,trial:usize,fast:bool,r:&ResultRow){
    println!("{scene},{trial},{fast},{:.3},{:.3},{:.3},{:.3},{},{},{},{},{:016x},PASS",
        q(&r.writer,50),q(&r.writer,95),q(&r.writer,99),q(&r.apply,95),r.traffic.written_bytes,r.traffic.cow_bytes,
        r.traffic.changed_tiles,r.reserved,r.checksum);
}
fn main(){
    let args:Vec<_>=std::env::args().collect();
    let trials:usize=args[1].parse().unwrap();let frames:usize=args[2].parse().unwrap();
    assert!(trials>=5&&frames>=6&&frames%3==0);
    println!("scene,trial,fast,writer_p50_ms,writer_p95_ms,writer_p99_ms,apply_p95_ms,write_bytes,cow_bytes,changed_blocks,reserved_bytes,checksum,correct");
    for scene in ["text","spatial","dense"]{
        let baseline=run(false,scene,frames);let candidate=run(true,scene,frames);
        assert_eq!(baseline.checksum,candidate.checksum);assert_eq!(baseline.traffic,candidate.traffic);
        for trial in 1..=trials{
            let first=trial%2==0;
            let a=run(first,scene,frames);let b=run(!first,scene,frames);
            assert_eq!(a.checksum,baseline.checksum);assert_eq!(a.checksum,b.checksum);
            assert_eq!(a.traffic,b.traffic);assert_eq!(a.reserved,b.reserved);
            print(scene,trial,first,&a);print(scene,trial,!first,&b);
        }
    }
}

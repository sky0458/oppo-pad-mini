//! Same packed coefficients, exact generic rendering vs prefix specialization.
//! Synthetic CPU-only kernel comparison; final hash includes every tile.
use mvs_idct_prototype::mvs::render::Quant;
use std::{hint::black_box,time::Instant};
const N:usize=65536;const WARM:usize=4096;const BATCH:usize=64;
#[cfg(target_os="linux")]
fn cpu_ns()->u128{
    #[repr(C)] struct Timespec{sec:std::os::raw::c_long,nsec:std::os::raw::c_long}
    extern "C"{fn clock_gettime(id:std::os::raw::c_int,ts:*mut Timespec)->std::os::raw::c_int;}
    let mut t=Timespec{sec:0,nsec:0};
    // SAFETY: Linux thread clock and writable timespec, benchmark only.
    assert_eq!(unsafe{clock_gettime(3,&mut t)},0);
    t.sec as u128*1_000_000_000+t.nsec as u128
}
#[cfg(not(target_os="linux"))]
fn cpu_ns()->u128{0}
fn entries(scene:&str)->Vec<[i8;99]>{
    let mut seed=123456789u32;
    (0..N+WARM).map(|i|{
        let mut e=[0;99];
        for (j,v) in e.iter_mut().enumerate(){
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            let dc=j==0||j==64||j==79;
            let sparse=match scene{"flat"=>true,"sparse"=>j%7!=0,"dense"=>false,
                "mixed"=>i%3==0||i%3==1&&j%7!=0,_=>unreachable!()};
            if dc||!sparse{*v=(seed>>24) as i8;}
        }
        e
    }).collect()
}
#[inline]
fn render<const C:bool>(q:&Quant,e:&[i8;99])->[u32;64]{
    if C{q.render_packed(e,true)}else{
        let mut coeff=[0i16;192];
        for i in 0..64{coeff[i]=i16::from(e[i]);}
        for i in 0..15{coeff[128+i]=i16::from(e[64+i]);}
        for i in 0..20{coeff[64+i]=i16::from(e[79+i]);}
        q.render(&coeff,true)
    }
}
fn batch<const C:bool>(q:&Quant,entries:&[[i8;99]],hash:&mut u64){
    for e in entries{for p in black_box(render::<C>(q,black_box(e))){
        *hash=(*hash^u64::from(p)).wrapping_mul(0x100000001b3);
    }}
}
struct Row{cpu:u128,wall:u128,hash:u64,tails:Vec<u128>}
fn run<const C:bool>(entries:&[[i8;99]])->Row{
    let q=Quant::default();let mut hash=0xcbf29ce484222325;
    batch::<C>(&q,&entries[..WARM],&mut hash);
    let mut tails=Vec::with_capacity(N/BATCH);
    let cpu=cpu_ns();let start=Instant::now();
    for b in entries[WARM..].chunks_exact(BATCH){
        let t=Instant::now();batch::<C>(&q,b,&mut hash);tails.push(t.elapsed().as_nanos());
    }
    Row{cpu:cpu_ns()-cpu,wall:start.elapsed().as_nanos(),hash,tails}
}
fn q(v:&[u128],p:usize)->u128{let mut s=v.to_vec();s.sort_unstable();s[(s.len()*p).div_ceil(100)-1]}
fn main(){
    let trials:usize=std::env::args().nth(1).unwrap_or("5".into()).parse().unwrap();assert!(trials>=5);
    println!("scene,trial,compute,tiles,cpu_ns,wall_ns,batch_samples,batch_tiles,batch_p50_ns,batch_p95_ns,batch_p99_ns,hash,correct");
    for scene in ["flat","sparse","dense","mixed"]{
        let entries=entries(scene);let baseline=run::<false>(&entries);let warm=run::<true>(&entries);
        assert_eq!(baseline.hash,warm.hash);
        for trial in 1..=trials{
            for compute in [trial%2==0,trial%2!=0]{
                let x=if compute{run::<true>(&entries)}else{run::<false>(&entries)};
                assert_eq!(x.hash,baseline.hash);
                println!("{scene},{trial},{compute},{N},{},{},{},{BATCH},{},{},{},{:016x},PASS",
                    x.cpu,x.wall,x.tails.len(),q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),x.hash);
            }
        }
    }
}

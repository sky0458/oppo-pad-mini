//! Synthetic logical cache reference traces, not captured ARD traffic.
//! CPU totals and per-batch wall tails, separate exact attribution replay.
use mvs_idct_prototype::mvs::{Cache,CacheAttribution,DIRECT,HASHED,TWO_WAY,FOUR_WAY,UNCACHED,ENTRY,render::Quant};
use std::{hint::black_box,time::Instant};
const SLOTS:usize=64999;
const BATCH:usize=64;
const BATCHES:usize=1024;
const WARM:usize=4096;
#[cfg(target_os="linux")]
fn cpu_ns()->u128{
    #[repr(C)] struct Timespec{sec:std::os::raw::c_long,nsec:std::os::raw::c_long}
    extern "C"{fn clock_gettime(id:std::os::raw::c_int,ts:*mut Timespec)->std::os::raw::c_int;}
    let mut ts=Timespec{sec:0,nsec:0};
    // SAFETY: Linux CLOCK_THREAD_CPUTIME_ID=3, writable correctly laid-out timespec.
    assert_eq!(unsafe{clock_gettime(3,&mut ts)},0);
    ts.sec as u128*1_000_000_000+ts.nsec as u128
}
#[cfg(not(target_os="linux"))]
fn cpu_ns()->u128{0}
#[derive(Clone,Copy)]
enum Op{Read(usize),Insert([i8;ENTRY]),Quant(u8)}
fn entry(i:usize)->[i8;ENTRY]{
    let mut e=[0;ENTRY];e[0]=(i%47)as i8-23;e[1]=(i%7)as i8;
    e[64]=(i%13)as i8;e[79]=(i%17)as i8;e
}
fn trace(scene:&str)->Vec<Op>{
    let mut seed=0x9e3779b9u32;
    (0..WARM+BATCH*BATCHES).map(|i|{
        seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let v=seed as usize;
        match scene{
            "hot"=>Op::Read(1+v%1024),
            "conflict"=>Op::Read(1+(i%4)*16384),
            "scan"=>Op::Read(1+i%24000),
            "mixed" if i%257==0=>Op::Quant((i%251+1)as u8),
            "mixed" if i%11==0=>Op::Insert(entry(i+SLOTS)),
            "mixed"=>Op::Read(if i%5!=0{1+v%2048+(i%3)*16384}else{1+v%SLOTS}),
            "overwrite" if i%2==0=>Op::Insert(entry(i+SLOTS)),
            "overwrite"=>Op::Read(1+(i/2)%SLOTS),
            _=>panic!("scene"),
        }
    }).collect()
}
#[derive(Debug)]
struct ResultRow{cpu:u128,wall:u128,tails:Vec<u128>,hits:u64,misses:u64,refs:u64,bytes:usize,entries:usize,crc:u64,causes:CacheAttribution}
fn execute<const M:u8,const A:bool>(c:&mut Cache<M,A>,q:&mut Quant,ops:&[Op],budget:usize,crc:&mut u64){
    for op in ops{
        match *op{
            Op::Read(idx)=>{
                let p=black_box(c.load(idx,q,true,budget).unwrap());
                // Consume all pixels, not merely one channel or the final tile.
                for x in p{*crc=(*crc^u64::from(x)).wrapping_mul(0x100000001b3);}
            }
            Op::Insert(e)=>c.insert(e,budget).unwrap(),
            Op::Quant(v)=>{let mut p=[v;129];p[0]=2;assert!(q.update(&p));}
        }
    }
}
fn run<const M:u8,const A:bool>(ops:&[Op])->ResultRow{
    let mut c=Cache::<M,A>::default();let mut q=Quant::default();
    let budget=Cache::<M,A>::coefficient_budget()+Cache::<M,A>::render_budget();
    for i in 1..=SLOTS{c.insert(entry(i),budget).unwrap();}
    let mut crc=0xcbf29ce484222325;
    execute(&mut c,&mut q,&ops[..WARM],budget,&mut crc);
    let (hits,misses,refs)=(c.hits,c.misses,c.refs());
    let mut tails=Vec::with_capacity(BATCHES);
    let cpu=cpu_ns();let wall=Instant::now();
    for batch in ops[WARM..].chunks_exact(BATCH){
        let start=Instant::now();execute(&mut c,&mut q,batch,budget,&mut crc);tails.push(start.elapsed().as_nanos());
    }
    let elapsed=wall.elapsed().as_nanos();let cpu=cpu_ns()-cpu;
    assert_eq!(c.refs()-refs,c.hits-hits+c.misses-misses);
    assert!(c.bytes()<=budget);
    ResultRow{cpu,wall:elapsed,tails,hits:c.hits-hits,misses:c.misses-misses,refs:c.refs()-refs,
        bytes:c.bytes(),entries:c.render_entries(),crc,causes:c.attribution()}
}
fn dispatch<const A:bool>(mode:u8,ops:&[Op])->ResultRow{
    match mode{DIRECT=>run::<DIRECT,A>(ops),HASHED=>run::<HASHED,A>(ops),
        TWO_WAY=>run::<TWO_WAY,A>(ops),FOUR_WAY=>run::<FOUR_WAY,A>(ops),
        UNCACHED=>run::<UNCACHED,A>(ops),_=>unreachable!()}
}
fn q(v:&[u128],p:usize)->u128{let mut s=v.to_vec();s.sort_unstable();s[(s.len()*p).div_ceil(100)-1]}
fn main(){
    let trials:usize=std::env::args().nth(1).unwrap_or("5".into()).parse().unwrap();assert!(trials>=5);
    println!("scene,trial,candidate,mode,refs,hits,misses,entries,cache_bytes,cpu_ns,wall_ns,batch_samples,batch_ops,batch_p50_ns,batch_p95_ns,batch_p99_ns,crc,attr_empty,attr_other_tag,attr_stale_quant,attr_unavailable,attr_overwrite,attr_wrap,correct");
    for scene in ["hot","conflict","scan","mixed","overwrite"]{
        let ops=trace(scene);let oracle=dispatch::<false>(UNCACHED,&ops);
        for candidate in [HASHED,TWO_WAY,FOUR_WAY,UNCACHED]{
            let baseline=dispatch::<false>(DIRECT,&ops);
            let warm=dispatch::<false>(candidate,&ops);
            assert_eq!(baseline.crc,oracle.crc);assert_eq!(warm.crc,oracle.crc);
            let attribution=[dispatch::<true>(DIRECT,&ops),dispatch::<true>(candidate,&ops)];
            for (a,b) in attribution.iter().zip([&baseline,&warm]){
                assert_eq!((a.crc,a.refs,a.hits,a.misses),(b.crc,b.refs,b.hits,b.misses));
            }
            for trial in 1..=trials{
                let modes=if trial%2==0{[candidate,DIRECT]}else{[DIRECT,candidate]};
                for mode in modes{
                    let result=dispatch::<false>(mode,&ops);
                    let a=attribution[usize::from(mode!=DIRECT)].causes;
                    assert_eq!(result.crc,oracle.crc);
                    assert_eq!(result.refs,oracle.refs);
                    println!("{scene},{trial},{candidate},{mode},{},{},{},{},{},{},{},{},{BATCH},{},{},{},{:016x},{},{},{},{},{},{},PASS",
                        result.refs,result.hits,result.misses,result.entries,result.bytes,result.cpu,result.wall,
                        result.tails.len(),q(&result.tails,50),q(&result.tails,95),q(&result.tails,99),result.crc,
                        a.empty,a.other_tag,a.stale_quant,a.unavailable,a.overwrite_invalidations,a.wrap_invalidations);
                }
            }
        }
    }
}

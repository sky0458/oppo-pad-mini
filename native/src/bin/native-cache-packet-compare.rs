//! Real decoder + 4K incremental Store, synthetic legal cache-heavy MVS packets.
//! No JNI, Surface or network claim. Separate per-version verification.
use mvs_idct_prototype::{mvs::{DIRECT,HASHED,TWO_WAY,FOUR_WAY,UNCACHED,packet::Decoder},
    pixel_store::{Applied,Identity,Rect,Store,Traffic,PIXEL_BUDGET}};
use std::time::Instant;
const W:usize=3840;const H:usize=2160;
const CODEC:usize=32*1024*1024;
const PACKETS:usize=1024;const WARM:usize=128;const SEED:usize=49153;
#[cfg(target_os="linux")]
fn cpu_ns()->u128{
    #[repr(C)] struct Timespec{sec:std::os::raw::c_long,nsec:std::os::raw::c_long}
    extern "C"{fn clock_gettime(id:std::os::raw::c_int,ts:*mut Timespec)->std::os::raw::c_int;}
    let mut t=Timespec{sec:0,nsec:0};
    // SAFETY: Linux thread clock and writable timespec; benchmark only.
    assert_eq!(unsafe{clock_gettime(3,&mut t)},0);
    t.sec as u128*1_000_000_000+t.nsec as u128
}
#[cfg(not(target_os="linux"))]
fn cpu_ns()->u128{0}
fn hex(s:&str)->Vec<u8>{s.as_bytes().chunks_exact(2).map(|b|u8::from_str_radix(std::str::from_utf8(b).unwrap(),16).unwrap()).collect()}
struct Bits{data:Vec<u8>,n:usize}
impl Bits{
    fn new()->Self{Self{data:Vec::new(),n:0}}
    fn put(&mut self,v:usize,bits:usize){for i in (0..bits).rev(){
        if self.n%8==0{self.data.push(0);}
        let k=self.n/8;self.data[k]|=(((v>>i)&1)as u8)<<(7-self.n%8);self.n+=1;
    }}
    fn marker(mut self,m:&[u8])->Vec<u8>{for &b in m{self.put(b as usize,8);}self.data}
}
fn packet(full:bool,refs:&[usize])->Vec<u8>{
    if full{
        let mut head=Bits::new();let mut body=Bits::new();head.put(0,1);
        for &idx in refs{head.put(6,3);head.put(0,1);body.put(idx,16);}
        let head=head.marker(b"m");let body=body.marker(b"m");
        let off=6+head.len();let mut p=vec![0,15,6,(off>>16)as u8,(off>>8)as u8,off as u8];
        p.extend(head);p.extend(body);p
    }else{
        let mut b=Bits::new();for &idx in refs{b.put(3,2);b.put(0,1);b.put(idx,16);}
        let mut p=vec![1,20,20];p.extend(b.marker(b"mvs"));p
    }
}
// DCT-heavy legal protocol pair. Each Full tile supplies its descriptor,
// chroma DC zero, varied signed luma DC/AC, and an explicit EOB.
// Partial uses a zero luma AC count and either EOB or legal 16-bit
// Huffman code ff82 (run=0,size=9), followed by amplitude and EOB.
fn dct_packet(full:bool,long:bool,n:usize,tiles:usize)->Vec<u8>{
    if full{
        let mut head=Bits::new();let mut body=Bits::new();head.put(0,1);
        for i in 0..tiles{
            head.put(5,3);head.put(0,1);
            body.put(0,1);body.put(1,1);body.put(0,1);
            body.put(if (i+n)%3==0{3}else{2},3);
            for j in 0..if long{16}else{4}{
                body.put(if (i+j+n)%3==0{0}else if (i+j+n)%2==0{2}else{3},3);
            }
            body.put(2,4); // 0010 = End
        }
        let head=head.marker(b"m");let body=body.marker(b"m");
        let off=6+head.len();let mut p=vec![0,15,6,(off>>16)as u8,(off>>8)as u8,off as u8];
        p.extend(head);p.extend(body);p
    }else{
        let mut b=Bits::new();
        for i in 0..tiles{
            b.put(1,2);b.put(0,6);
            for chroma in 0..2{
                b.put(0,1);
                if long{b.put(0xff82,16);b.put(256+((i+n+chroma)%256),9);}
                b.put(0xa,4);
            }
        }
        let mut p=vec![1,20,20];p.extend(b.marker(b"mvs"));p
    }
}
struct Frame{r:Rect,p:Vec<u8>}
fn trace(scene:&str)->Vec<Frame>{
    let mut seed=0x93d76521u32;
    (0..WARM+PACKETS).map(|n|{
        if scene=="match" {
            let r=Rect{x:(n%15)*256,y:(n/15%16)*128,w:256,h:128};
            let mut head=Bits::new();let mut body=Bits::new();
            head.put(0,1);head.put(4,3);head.put(0,1);
            body.put(0,1);body.put(0,1);
            body.put(if (n/240)%2==0 {32}else{224},8);body.put(32,6);body.put(32,6);
            for _ in 1..r.w*r.h/64 {head.put(1,3);head.put(0,1);}
            let head=head.marker(b"m");let body=body.marker(b"m");
            let off=6+head.len();let mut p=vec![0,15,6,(off>>16)as u8,(off>>8)as u8,off as u8];
            p.extend(head);p.extend(body);
            return Frame{r,p};
        }
        if scene=="dct-short"||scene=="dct-long"{
            let i=n/2;let r=Rect{x:(i%15)*256,y:(i/15%16)*128,w:256,h:128};
            return Frame{r,p:dct_packet(n%2==0,scene=="dct-long",i,r.w*r.h/64)};
        }
        if scene=="dct"{
            let p=if n%2==0{hex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4")}
                else{hex("01141400050d6008b38aff97a474c4f092d4d36bb398")};
            // Keep each full/partial pair on the same descriptor rectangle.
            let i=n/2;return Frame{r:Rect{x:(i%120)*32,y:(i/120%135)*16,w:32,h:16},p};
        }
        let (w,h)=if scene=="dense"{(256,128)}else{(64,32)};
        let refs:Vec<usize>=(0..w*h/64).map(|i|{
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            match scene{
                "hot"=>1+(seed as usize%512),
                "conflict"=>1+((i+n)%4)*16384,
                "mixed"=>if i%5==0{1+(seed as usize%SEED)}else{1+seed as usize%512+((i+n)%3)*16384},
                "dense"=>1+(seed as usize%SEED),_=>unreachable!(),
            }
        }).collect();
        let x=if scene=="hot"{(n%8)*w}else{((n*137)%(W/w))*w};
        let y=if scene=="hot"{(n/8%8)*h}else{((n*73)%(H/h))*h};
        Frame{r:Rect{x,y,w,h},p:packet(n%2==0,&refs)}
    }).collect()
}
fn init<const M:u8,const B:bool,const C:bool,const E:bool,const K:bool>(optimized:bool)->(Decoder<M,false,B,C,E,K>,Store){
    let mut d=Decoder::<M,false,B,C,E,K>::new_candidate(W,H,CODEC,optimized).unwrap();
    let mut s=Store::new_with_refresh(Identity{session:1,transport:1,geometry:1},W,H,64,32,PIXEL_BUDGET,true).unwrap();
    s.begin().unwrap();s.write_rect(Rect{x:0,y:0,w:W,h:H},&vec![0;W*H],W).unwrap();
    let r=Rect{x:0,y:0,w:32,h:16};
    let full=hex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
    let partial=hex("01141400050d6008b38aff97a474c4f092d4d36bb398");
    // Populate legal coefficient indices via the existing verified Full/Partial
    // fixture pair; no fabricated ring or reliance on repeated partial history.
    let mut n=0;
    while d.stats().cache_slots<SEED{
        d.decode(&full,r,&mut s).unwrap();d.decode(&partial,r,&mut s).unwrap();
        n+=1;assert!(n<SEED*2);
    }
    s.commit(true).unwrap();(d,s)
}
fn apply(s:&Store,prior:Option<Applied>,out:&mut[u32])->Applied{
    s.reader().acquire().unwrap().apply(prior,1,|r,p|{
        for y in 0..r.h{let at=(r.y+y)*W+r.x;out[at..at+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);}
        Ok::<_,()>(())
    }).unwrap()
}
fn update<const M:u8,const B:bool,const C:bool,const E:bool,const K:bool>(d:&mut Decoder<M,false,B,C,E,K>,s:&mut Store,f:&Frame){
    s.begin().unwrap();d.decode(&f.p,f.r,s).unwrap();s.commit(true).unwrap();
}
fn verify<const M:u8,const B:bool,const C:bool,const E:bool,const K:bool>(frames:&[Frame]){
    let (mut a,mut sa)=init::<DIRECT,false,false,false,false>(false);
    let (mut b,mut sb)=init::<M,B,C,E,K>(true);
    let mut pa=vec![0;W*H];let mut pb=vec![0;W*H];let mut old_pixels=vec![0;W*H];
    let mut aa=Some(apply(&sa,None,&mut pa));let mut ab=Some(apply(&sb,None,&mut pb));assert_eq!(pa,pb);
    for f in frames.iter().take(32){
        let old=sb.reader().acquire().unwrap();let seq=old.sequence();
        update(&mut a,&mut sa,f);update(&mut b,&mut sb,f);
        assert_eq!(old.sequence(),seq);
        old.apply(None,1,|r,p|{for y in 0..r.h{let at=(r.y+y)*W+r.x;old_pixels[at..at+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);}Ok::<_,()>(())}).unwrap();
        assert_eq!(old_pixels,pb);drop(old);
        aa=Some(apply(&sa,aa,&mut pa));ab=Some(apply(&sb,ab,&mut pb));assert_eq!(pa,pb);
        assert_eq!(sa.traffic(),sb.traffic());assert_eq!(a.stats().cache_refs,b.stats().cache_refs);
    }
}
struct Row{cpu:u128,wall:u128,tails:Vec<u128>,hits:u64,misses:u64,traffic:Traffic,bytes:usize,crc:u64,dct:u64,decoded:u64}
fn run<const M:u8,const B:bool,const C:bool,const E:bool,const K:bool>(frames:&[Frame])->Row{
    let (mut d,mut s)=init::<M,B,C,E,K>(true);
    for f in &frames[..WARM]{update(&mut d,&mut s,f);}
    let stats=d.stats();let traffic=s.traffic();let mut tails=Vec::with_capacity(PACKETS);
    let cpu=cpu_ns();let wall=Instant::now();
    for f in &frames[WARM..]{let start=Instant::now();update(&mut d,&mut s,f);tails.push(start.elapsed().as_nanos());}
    let elapsed=wall.elapsed().as_nanos();let cpu=cpu_ns()-cpu;
    let after=d.stats();let t=s.traffic();let mut pixels=vec![0;W*H];apply(&s,None,&mut pixels);
    let crc=pixels.iter().fold(0xcbf29ce484222325u64,|v,&p|(v^u64::from(p)).wrapping_mul(0x100000001b3));
    Row{cpu,wall:elapsed,tails,hits:after.cache_hits-stats.cache_hits,misses:after.cache_misses-stats.cache_misses,
        traffic:Traffic{cow_bytes:t.cow_bytes-traffic.cow_bytes,written_bytes:t.written_bytes-traffic.written_bytes,changed_tiles:t.changed_tiles-traffic.changed_tiles},
        bytes:after.state_bytes,crc,dct:after.dct-stats.dct,decoded:after.decoded-stats.decoded}
}
fn dispatch(mode:u8,borrow:bool,frames:&[Frame])->Row{
    match (mode,borrow){
        (DIRECT,false)=>run::<DIRECT,false,false,false,false>(frames),(DIRECT,true)=>run::<DIRECT,true,false,false,false>(frames),
        (HASHED,false)=>run::<HASHED,false,false,false,false>(frames),(HASHED,true)=>run::<HASHED,true,false,false,false>(frames),
        (TWO_WAY,true)=>run::<TWO_WAY,true,false,false,false>(frames),(FOUR_WAY,true)=>run::<FOUR_WAY,true,false,false,false>(frames),
        _=>unreachable!(),
    }
}
fn q(v:&[u128],p:usize)->u128{let mut s=v.to_vec();s.sort_unstable();s[(s.len()*p).div_ceil(100)-1]}
fn main(){
    let args:Vec<_>=std::env::args().collect();
    if args.get(1).is_some_and(|s|s=="--release-breakdown"){
        // Diagnostic-only timing. The three extra clock boundaries per
        // packet are never used for the release gate itself.
        let frames=trace(args.get(2).expect("scene"));
        let (mut d,mut s)=init::<HASHED,true,true,true,true>(true);
        for f in &frames[..WARM]{update(&mut d,&mut s,f);}
        let mut begin=0;let mut decode=0;let mut commit=0;
        let mut kind_cpu=[Vec::with_capacity(PACKETS),Vec::with_capacity(PACKETS)];
        let mut kind_wall=[Vec::with_capacity(PACKETS),Vec::with_capacity(PACKETS)];
        for f in &frames[WARM..]{
            let start=Instant::now();
            let a=cpu_ns();s.begin().unwrap();
            let b=cpu_ns();d.decode(&f.p,f.r,&mut s).unwrap();
            let c=cpu_ns();s.commit(true).unwrap();
            let e=cpu_ns();
            let wall=start.elapsed().as_nanos();
            begin+=b-a;decode+=c-b;commit+=e-c;
            // All release traces contain only Full (0) or Partial (1).
            let kind=usize::from(f.p[0]);
            kind_cpu[kind].push(e-a);kind_wall[kind].push(wall);
        }
        print!("packets={} begin_cpu_ns={} decode_cpu_ns={} commit_cpu_ns={}",PACKETS,begin,decode,commit);
        for (kind,label) in ["full","partial"].iter().enumerate(){
            let c=&kind_cpu[kind];let w=&kind_wall[kind];
            if !c.is_empty(){
                print!(" {}_n={} {}_cpu_p95_ns={} {}_cpu_p99_ns={} {}_wall_p95_ns={} {}_wall_p99_ns={}",
                    label,c.len(),label,q(c,95),label,q(c,99),label,q(w,95),label,q(w,99));
            }
        }
        println!();
        return;
    }
    if args.get(1).is_some_and(|s|s=="--release-pair"){
        // Production TUNED_HASHED policy, same driver against each release.
        let scene=args.get(2).expect("scene");
        let frames=trace(scene);
        let x=run::<HASHED,true,true,true,true>(&frames);
        println!("{},{},{},{},{:016x},{},{},{},{},{},{},{}",x.cpu,x.wall,
            q(&x.tails,95),q(&x.tails,99),x.crc,x.hits,x.misses,PACKETS,x.decoded,x.traffic.written_bytes,
            x.traffic.cow_bytes,x.traffic.changed_tiles);
        return;
    }
    if args.get(1).is_some_and(|s|s=="--verify"){
        let frames=trace("mixed");
        verify::<DIRECT,true,false,false,false>(&frames);verify::<HASHED,false,false,false,false>(&frames);verify::<HASHED,true,false,false,false>(&frames);
        verify::<TWO_WAY,true,false,false,false>(&frames);verify::<FOUR_WAY,true,false,false,false>(&frames);verify::<UNCACHED,true,false,false,false>(&frames);
        println!("PASS 4K cache packet per-version pixel and held lease differential");return;
    }
    if args.get(1).is_some_and(|s|s=="--joint"){joint_compare();return;}
    if args.get(1).is_some_and(|s|s=="--color"){color_compare();return;}
    if args.get(1).is_some_and(|s|s=="--entropy"){entropy_compare();return;}
    if args.get(1).is_some_and(|s|s=="--compute"){
        compute_compare();return;
    }
    let trials:usize=args.get(1).map_or("5",String::as_str).parse().unwrap();assert!(trials>=5);
    println!("scene,trial,candidate_mode,candidate_borrow,mode,borrow,packets,cpu_ns,wall_ns,writer_p50_ns,writer_p95_ns,writer_p99_ns,hits,misses,write_bytes,cow_bytes,changed_blocks,codec_bytes,crc,correct");
    for scene in ["hot","conflict","mixed","dense"]{
        let frames=trace(scene);let reference=dispatch(DIRECT,false,&frames);
        for (candidate,borrow) in [(DIRECT,true),(HASHED,false),(HASHED,true),(TWO_WAY,true),(FOUR_WAY,true)]{
            let warm=dispatch(candidate,borrow,&frames);assert_eq!(warm.crc,reference.crc);
            for trial in 1..=trials{
                let modes=if trial%2==0{[(candidate,borrow),(DIRECT,false)]}else{[(DIRECT,false),(candidate,borrow)]};
                for (mode,b) in modes{
                    let x=dispatch(mode,b,&frames);
                    assert_eq!(x.crc,reference.crc);assert_eq!(x.traffic,reference.traffic);
                    assert_eq!(x.hits+x.misses,reference.hits+reference.misses);assert!(x.bytes<=CODEC);
                    println!("{scene},{trial},{candidate},{borrow},{mode},{b},{PACKETS},{},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                        x.cpu,x.wall,q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),x.hits,x.misses,
                        x.traffic.written_bytes,x.traffic.cow_bytes,x.traffic.changed_tiles,x.bytes,x.crc);
                }
            }
        }
    }
}

fn compute_compare(){
    println!("scene,trial,compute,packets,cpu_ns,wall_ns,writer_p50_ns,writer_p95_ns,writer_p99_ns,hits,misses,write_bytes,cow_bytes,changed_blocks,codec_bytes,crc,correct");
    for scene in ["mixed","dense","dct"]{
        let frames=trace(scene);
        verify::<DIRECT,true,true,false,false>(&frames);
        let reference=run::<DIRECT,true,false,false,false>(&frames);
        let warm=run::<DIRECT,true,true,false,false>(&frames);
        assert_eq!(reference.crc,warm.crc);
        for trial in 1..=5{
            for compute in [trial%2==0,trial%2!=0]{
                let x=if compute{run::<DIRECT,true,true,false,false>(&frames)}else{run::<DIRECT,true,false,false,false>(&frames)};
                assert_eq!(x.crc,reference.crc);assert_eq!(x.traffic,reference.traffic);
                assert_eq!((x.hits,x.misses,x.bytes),(reference.hits,reference.misses,reference.bytes));
                println!("{scene},{trial},{compute},{PACKETS},{},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                    x.cpu,x.wall,q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),x.hits,x.misses,
                    x.traffic.written_bytes,x.traffic.cow_bytes,x.traffic.changed_tiles,x.bytes,x.crc);
            }
        }
    }
}

fn entropy_compare(){
    println!("scene,trial,entropy,packets,dct_tiles,decoded_tiles,cpu_ns,wall_ns,writer_p50_ns,writer_p95_ns,writer_p99_ns,write_bytes,cow_bytes,codec_bytes,crc,correct");
    for scene in ["dct-short","dct-long"]{
        let frames=trace(scene);
        verify::<DIRECT,true,true,true,false>(&frames);
        let reference=run::<DIRECT,true,true,false,false>(&frames);
        let warm=run::<DIRECT,true,true,true,false>(&frames);
        assert_eq!(reference.crc,warm.crc);
        for trial in 1..=5{
            for entropy in [trial%2==0,trial%2!=0]{
                let x=if entropy{run::<DIRECT,true,true,true,false>(&frames)}else{run::<DIRECT,true,true,false,false>(&frames)};
                assert_eq!(x.crc,reference.crc);assert_eq!(x.traffic,reference.traffic);
                assert_eq!((x.hits,x.misses,x.bytes,x.dct,x.decoded),(reference.hits,reference.misses,reference.bytes,reference.dct,reference.decoded));
                assert_eq!(x.dct,x.decoded);assert_eq!(x.dct,(PACKETS*512) as u64);
                println!("{scene},{trial},{entropy},{PACKETS},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                    x.dct,x.decoded,x.cpu,x.wall,q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),
                    x.traffic.written_bytes,x.traffic.cow_bytes,x.bytes,x.crc);
            }
        }
    }
}

fn color_compare(){
    #[cfg(not(target_arch="aarch64"))]
    panic!("color comparison requires AArch64");
    #[cfg(target_arch="aarch64")]
    {
        assert!(std::arch::is_aarch64_feature_detected!("neon"));
        println!("scene,trial,color,packets,dct_tiles,decoded_tiles,cpu_ns,wall_ns,writer_p50_ns,writer_p95_ns,writer_p99_ns,write_bytes,cow_bytes,codec_bytes,crc,correct");
        for scene in ["dct-short","dct-long","mixed","dense","hot"]{
            let frames=trace(scene);
            verify::<DIRECT,true,true,true,true>(&frames);
            let reference=run::<DIRECT,true,true,true,false>(&frames);
            let warm=run::<DIRECT,true,true,true,true>(&frames);
            assert_eq!(reference.crc,warm.crc);
            for trial in 1..=5{
                for color in [trial%2==0,trial%2!=0]{
                    let x=if color{run::<DIRECT,true,true,true,true>(&frames)}else{run::<DIRECT,true,true,true,false>(&frames)};
                    assert_eq!(x.crc,reference.crc);assert_eq!(x.traffic,reference.traffic);
                    assert_eq!((x.hits,x.misses,x.bytes,x.dct,x.decoded),(reference.hits,reference.misses,reference.bytes,reference.dct,reference.decoded));
                    println!("{scene},{trial},{color},{PACKETS},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                        x.dct,x.decoded,x.cpu,x.wall,q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),
                        x.traffic.written_bytes,x.traffic.cow_bytes,x.bytes,x.crc);
                }
            }
        }
    }
}

fn joint_run(mode:u8,frames:&[Frame])->Row{
    match mode{
        0=>run::<DIRECT,false,false,false,false>(frames),
        1=>run::<DIRECT,true,true,true,true>(frames),
        2=>run::<HASHED,true,true,true,true>(frames),
        3=>run::<FOUR_WAY,true,true,true,true>(frames),
        _=>unreachable!(),
    }
}
fn joint_compare(){
    println!("scene,trial,candidate,mode,packets,cpu_ns,wall_ns,writer_p50_ns,writer_p95_ns,writer_p99_ns,hits,misses,dct_tiles,write_bytes,cow_bytes,codec_bytes,crc,correct");
    for scene in ["hot","conflict","mixed","dense","dct-short","dct-long"]{
        let frames=trace(scene);
        verify::<DIRECT,true,true,true,true>(&frames);
        verify::<HASHED,true,true,true,true>(&frames);
        verify::<FOUR_WAY,true,true,true,true>(&frames);
        let reference=joint_run(0,&frames);
        for candidate in [1,2,3]{
            let warm=joint_run(candidate,&frames);assert_eq!(warm.crc,reference.crc);
            for trial in 1..=5{
                let modes=if trial%2==0{[candidate,0]}else{[0,candidate]};
                for mode in modes{
                    let x=joint_run(mode,&frames);
                    assert_eq!(x.crc,reference.crc);assert_eq!(x.traffic,reference.traffic);
                    assert_eq!((x.hits+x.misses,x.dct,x.decoded),(reference.hits+reference.misses,reference.dct,reference.decoded));
                    assert!(x.bytes<=CODEC);
                    println!("{scene},{trial},{candidate},{mode},{PACKETS},{},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                        x.cpu,x.wall,q(&x.tails,50),q(&x.tails,95),q(&x.tails,99),x.hits,x.misses,x.dct,
                        x.traffic.written_bytes,x.traffic.cow_bytes,x.bytes,x.crc);
                }
            }
        }
    }
}

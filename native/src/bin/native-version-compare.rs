//! C-2B-1: bounded real two-thread Store experiment. No Android FPS claim.
//! Correctness mode verifies every acquired version against an independent flat oracle.
//! Performance mode excludes oracle work from both writer and presenter timing.
use mvs_idct_prototype::pixel_store::{Applied, Identity, Lease, Rect, Store, Traffic, VersionStats, PIXEL_BUDGET};
use std::sync::{Barrier, atomic::{AtomicBool, AtomicU64, Ordering}};
use std::thread;
use std::time::{Duration, Instant};

const LAYOUTS: [(usize, usize); 8] = [(64,64),(32,64),(64,32),(32,32),(16,32),(32,16),(16,16),(8,8)];
const SCENES: [&str; 3] = ["clustered_text","fragmented","mixed_spatial"];

#[derive(Clone, Copy)]
enum Op { Write(Rect, u32), Copy(usize, usize, Rect) }

fn ops(scene: &str, seq: u64, w: usize, h: usize) -> Vec<Op> {
    let cols=w/8; let rows=h/8;
    let count=match scene {"clustered_text"|"static"=>32,"fragmented"=>256,
        "dense"=>cols*rows,"mixed_spatial" if seq%8==0=>4096,"mixed_spatial"=>512,_=>panic!("unknown scene")};
    (0..count).map(|i| {
        let s=seq as usize;
        let (x,y)=if scene=="dense" {(i%cols,i/cols)}
        else if scene=="static" {(i%cols,i/cols)}
        else if scene=="clustered_text" {
            ((s*5+i%16)%cols,(s*3+i/16)%rows)
        } else if scene=="mixed_spatial" && seq%8==0 {
            ((s*3+i%cols)%cols,(s*5+i/cols)%rows)
        } else {
            ((i*137+s*11)%cols,(i*73+s*7)%rows)
        };
        let r=Rect{x:x*8,y:y*8,w:8,h:8};
        if scene=="mixed_spatial" && seq%8!=0 && i%4!=0 {
            Op::Copy((r.x+w-3)%(w-7),(r.y+h-5)%(h-7),r)
        } else {
            let color=if scene=="static"{0xff445566}else{0xff000000|((seq as u32).wrapping_mul(0x135791).wrapping_add(i as u32)&0xffffff)};
            Op::Write(r,color)
        }
    }).collect()
}

fn oracle(out: &mut [u32], scene: &str, seq: u64, w: usize, h: usize) {
    for op in ops(scene,seq,w,h) {
        match op {
            Op::Write(r,c)=>for y in r.y..r.y+r.h {out[y*w+r.x..y*w+r.x+r.w].fill(c);},
            Op::Copy(x,y,r)=>{
                let mut tile=[0;64];
                for row in 0..8 {tile[row*8..row*8+8].copy_from_slice(&out[(y+row)*w+x..(y+row)*w+x+8]);}
                for row in 0..8 {out[(r.y+row)*w+r.x..(r.y+row)*w+r.x+8].copy_from_slice(&tile[row*8..row*8+8]);}
            }
        }
    }
}
fn present(lease: &Lease, previous: Option<Applied>, out: &mut [u32], width: usize, bytes: &mut u64) -> Applied {
    lease.apply(previous,1,|r,p|{
        for y in 0..r.h {
            let d=(r.y+y)*width+r.x;
            out[d..d+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);
        }
        *bytes+=(r.w*r.h*4) as u64;
        Ok::<_,()>(())
    }).unwrap()
}
fn checksum(p: &[u32]) -> u64 {
    p.iter().fold(0xcbf29ce484222325u64,|h,&v|(h^u64::from(v)).wrapping_mul(0x100000001b3))
}
fn q(v: &[u128], p: usize) -> f64 {
    if v.is_empty(){return -1.0;}
    let mut sorted=v.to_vec();sorted.sort_unstable();
    sorted[(sorted.len()*p).div_ceil(100)-1] as f64/1e6
}
fn pace(start: Instant, rate: u32, n: u64) {
    if rate==0{return;}
    let due=Duration::from_nanos(n.saturating_mul(1_000_000_000)/u64::from(rate));
    if let Some(remaining)=due.checked_sub(start.elapsed()){thread::sleep(remaining);}
}
struct Finish<'a>(&'a AtomicBool);
impl Drop for Finish<'_>{fn drop(&mut self){self.0.store(true,Ordering::Release);}}
struct Presentation {
    samples:Vec<u128>, acquire:Vec<u128>, bytes:u64, overlapped:u64, last:u64, checksum:u64,
}
struct Run {
    writer:Vec<u128>, begin:Vec<u128>, commit:Vec<u128>, elapsed:u128,
    stats:VersionStats, traffic:Traffic, reserved:usize, presenter:Presentation,
}
#[derive(Clone, Copy)]
struct Config {
    width:usize,height:usize,frames:u64,writer_rate:u32,presenter_rate:u32,verify:bool,incremental:bool,
}

fn run(scene: &str, tw:usize, th:usize, c:Config) -> Run {
    let (w,h)=(c.width,c.height);
    let mut s=Store::new_with_refresh(Identity{session:1,transport:1,geometry:1},w,h,tw,th,PIXEL_BUDGET,c.incremental).unwrap();
    let initial:Vec<u32>=(0..w*h).map(|i|0xff000000|i as u32).collect();
    s.begin().unwrap();s.write_rect(Rect{x:0,y:0,w,h},&initial,w).unwrap();
    assert_eq!(s.commit(true),Ok(1));
    let reader=s.reader();
    let initial_lease=reader.acquire().unwrap();
    let start_stats=s.version_stats();let start_traffic=s.traffic();
    let barrier=Barrier::new(2);
    let done=AtomicBool::new(false);
    let committed=AtomicU64::new(1);
    let mut writer=Vec::with_capacity(c.frames as usize);
    let mut begin=Vec::with_capacity(c.frames as usize);
    let mut commit=Vec::with_capacity(c.frames as usize);
    let (elapsed,presenter)=thread::scope(|scope|{
        let barrier=&barrier;let done=&done;let committed=&committed;
        let initial_ref=&initial;
        let task=scope.spawn(move ||{
            let mut out=vec![0;w*h];
            let mut expected=if c.verify{initial_ref.to_vec()}else{Vec::new()};
            let mut bytes=0;
            let mut previous=Some(present(&initial_lease,None,&mut out,w,&mut bytes));
            assert_eq!(out.as_slice(),initial_ref.as_slice());
            bytes=0;
            let mut last=initial_lease.sequence();
            let mut held=Some(initial_lease);
            let mut samples=Vec::with_capacity(c.frames as usize);
            let mut acquire=Vec::with_capacity(c.frames as usize);
            let mut overlapped=0;
            barrier.wait();
            let start=Instant::now();
            let mut tick=0;
            loop {
                drop(held.take());
                let at=Instant::now();
                let lease=reader.acquire().expect("single presenter on live Store");
                let acquired=at.elapsed().as_nanos();
                let seq=lease.sequence();
                assert!(seq>=last);
                if seq>last {
                    let before=committed.load(Ordering::Acquire);
                    let at=Instant::now();
                    previous=Some(present(&lease,previous,&mut out,w,&mut bytes));
                    samples.push(at.elapsed().as_nanos());acquire.push(acquired);
                    if committed.load(Ordering::Acquire)>before {overlapped+=1;}
                    if c.verify {
                        for n in last+1..=seq{oracle(&mut expected,scene,n,w,h);}
                        assert_eq!(out,expected,"mixed/incorrect version {seq}, layout {tw}x{th}");
                    }
                    last=seq;
                }
                held=Some(lease);
                if done.load(Ordering::Acquire) && last>=committed.load(Ordering::Acquire){break;}
                tick+=1;
                if c.presenter_rate==0 {thread::sleep(Duration::from_micros(100));}
                else {pace(start,c.presenter_rate,tick);}
            }
            drop(held);
            // Final flat reference replay, outside all measured presenter operations.
            if !c.verify {
                expected=initial_ref.to_vec();
                for n in 2..=last{oracle(&mut expected,scene,n,w,h);}
                assert_eq!(out,expected,"incorrect final version");
            }
            Presentation{samples,acquire,bytes,overlapped,last,checksum:checksum(&out)}
        });
        barrier.wait();
        let start=Instant::now();
        {
            let _finish=Finish(done);
            for seq in 2..=c.frames+1 {
                let operations=ops(scene,seq,w,h);
                let t=Instant::now();
                s.begin().unwrap();begin.push(t.elapsed().as_nanos());
                for op in operations {
                    match op {Op::Write(r,color)=>s.write_mvs_tile(r,&[color;64],8),
                        Op::Copy(x,y,r)=>s.copy_mvs_tile(x,y,r)}.unwrap();
                }
                let ct=Instant::now();
                assert_eq!(s.commit(true),Ok(seq));
                commit.push(ct.elapsed().as_nanos());writer.push(t.elapsed().as_nanos());
                committed.store(seq,Ordering::Release);
                pace(start,c.writer_rate,seq-1);
            }
        }
        let elapsed=start.elapsed().as_nanos();
        (elapsed,task.join().unwrap())
    });
    assert_eq!(presenter.last,c.frames+1);
    assert!(!presenter.samples.is_empty());
    let traffic=s.traffic();
    Run{writer,begin,commit,elapsed,stats:s.version_stats().since(start_stats),
        traffic:Traffic{cow_bytes:traffic.cow_bytes-start_traffic.cow_bytes,
            written_bytes:traffic.written_bytes-start_traffic.written_bytes,
            changed_tiles:traffic.changed_tiles-start_traffic.changed_tiles},
        reserved:s.reservation_bytes(),presenter}
}
fn print(scene:&str,trial:usize,tw:usize,th:usize,c:Config,r:&Run){
    let p=&r.presenter;let s=r.stats;
    assert_eq!(s.begins,c.frames);assert_eq!(s.commits,c.frames);assert_eq!(s.aborts,0);
    println!("{scene},{trial},{tw},{th},{},{},{},{},{:.3},{:.3},{:.3},{:.3},{:.3},{:.3},{:.3},{:.3},{:.3},{},{},{},{},{},{},{},{},{},{},{},{:016x},PASS",
        c.writer_rate,c.presenter_rate,r.writer.len(),p.samples.len(),
        c.frames as f64*1e9/r.elapsed as f64,q(&r.writer,50),q(&r.writer,95),q(&r.writer,99),
        q(&r.begin,95),q(&r.commit,95),q(&p.samples,95),q(&p.samples,99),q(&p.acquire,95),
        p.overlapped,p.bytes,s.refreshes,s.scanned_entries,s.replaced_entries,s.seeded_entries,
        (s.replaced_entries+s.seeded_entries)*Store::version_entry_bytes() as u64,
        r.traffic.written_bytes,r.traffic.cow_bytes,r.traffic.changed_tiles,r.reserved,p.checksum);
}
fn budget(){
    println!("tile_width,tile_height,incremental,blocks,reserved_bytes,budget_bytes,eligible");
    for (tw,th) in LAYOUTS{
        for incremental in [false,true]{
            let bytes=Store::required_bytes_with_refresh(3840,2160,tw,th,incremental).unwrap();
            println!("{tw},{th},{incremental},{},{bytes},{PIXEL_BUDGET},{}",3840usize.div_ceil(tw)*2160usize.div_ceil(th),bytes<=PIXEL_BUDGET);
        }
    }
}
fn verify(){
    for (tw,th) in LAYOUTS{
        for scene in SCENES {
            for incremental in [false,true]{
                let c=Config{width:127,height:79,frames:80,writer_rate:0,presenter_rate:0,verify:true,incremental};
                run(scene,tw,th,c);
            }
        }
    }
    println!("PASS concurrent per-acquired-version flat oracle (8 layouts, 3 scenes, 2 refresh modes)");
}
fn main(){
    let args:Vec<_>=std::env::args().collect();
    match args.get(1).map(String::as_str){
        Some("--budget")=>budget(),
        Some("--verify")=>verify(),
        Some("--compare")=>{
            assert_eq!(args.len(),6,"--compare trials frames writer_rate presenter_rate (0=saturated)");
            let trials:usize=args[2].parse().unwrap();
            let c=Config{width:3840,height:2160,frames:args[3].parse().unwrap(),
                writer_rate:args[4].parse().unwrap(),presenter_rate:args[5].parse().unwrap(),verify:false,incremental:false};
            assert!(trials>=5&&c.frames>=24);
            println!("scene,trial,tile_width,tile_height,writer_rate,presenter_rate,writer_samples,presenter_samples,commits_per_s,writer_p50_ms,writer_p95_ms,writer_p99_ms,begin_p95_ms,commit_p95_ms,presenter_p95_ms,presenter_p99_ms,acquire_p95_ms,presenter_intervals_with_commit,presenter_copied_bytes,refreshes,scanned_entries,replaced_entries,seeded_entries,estimated_entry_update_bytes,store_written_bytes,cow_bytes,changed_blocks,reserved_bytes,checksum,correct");
            for scene in SCENES {
                let reference=run(scene,64,64,c);
                let warm=run(scene,32,32,c);
                assert_eq!(warm.presenter.checksum,reference.presenter.checksum);
                for trial in 1..=trials{
                    let sizes=if trial%2==0{[32,64]}else{[64,32]};
                    for size in sizes{
                        let result=run(scene,size,size,c);
                        assert_eq!(result.presenter.checksum,reference.presenter.checksum);
                        print(scene,trial,size,size,c,&result);
                    }
                }
            }
        }
        Some("--refresh-compare")=>{
            assert_eq!(args.len(),6,"--refresh-compare trials frames writer_rate presenter_rate");
            let trials:usize=args[2].parse().unwrap();
            let c=Config{width:3840,height:2160,frames:args[3].parse().unwrap(),
                writer_rate:args[4].parse().unwrap(),presenter_rate:args[5].parse().unwrap(),verify:false,incremental:false};
            assert!(trials>=5&&c.frames>=24);
            println!("scene,trial,tile_width,tile_height,incremental,writer_samples,presenter_samples,writer_p95_ms,writer_p99_ms,begin_p95_ms,commit_p95_ms,presenter_p95_ms,presenter_p99_ms,scanned_entries,replaced_entries,seeded_entries,full_refreshes,incremental_refreshes,dense_fallbacks,store_written_bytes,cow_bytes,reserved_bytes,checksum,correct");
            for scene in SCENES {
                for (tw,th) in [(64,64),(32,32)] {
                    let reference=run(scene,tw,th,c);
                    let warm=run(scene,tw,th,Config{incremental:true,..c});
                    assert_eq!(reference.presenter.checksum,warm.presenter.checksum);
                    for trial in 1..=trials{
                        for incremental in [trial%2==0,trial%2!=0]{
                            let r=run(scene,tw,th,Config{incremental,..c});
                            assert_eq!(reference.presenter.checksum,r.presenter.checksum);
                            // COW bytes now depend on which committed physical slot
                            // the concurrently scheduled presenter leaves reusable.
                            // Logical writer traffic must still match exactly.
                            assert_eq!(reference.traffic.written_bytes,r.traffic.written_bytes);
                            assert_eq!(reference.traffic.changed_tiles,r.traffic.changed_tiles);
                            for traffic in [reference.traffic,r.traffic] {
                                assert!(traffic.cow_bytes<=traffic.changed_tiles*(tw*th*4) as u64);
                            }
                            let s=r.stats;let p=&r.presenter;
                            println!("{scene},{trial},{tw},{th},{incremental},{},{},{:.3},{:.3},{:.3},{:.3},{:.3},{:.3},{},{},{},{},{},{},{},{},{},{:016x},PASS",
                                r.writer.len(),p.samples.len(),q(&r.writer,95),q(&r.writer,99),q(&r.begin,95),q(&r.commit,95),q(&p.samples,95),q(&p.samples,99),
                                s.scanned_entries,s.replaced_entries,s.seeded_entries,s.full_refreshes,s.incremental_refreshes,s.dense_fallbacks,
                                r.traffic.written_bytes,r.traffic.cow_bytes,r.reserved,p.checksum);
                        }
                    }
                }
            }
        }
        Some("--layout-compare")=>{
            assert!((6..=7).contains(&args.len()),"--layout-compare trials frames writer_rate presenter_rate [scene]");
            let scenes:Vec<&str>=if let Some(scene)=args.get(6) {
                assert!(["clustered_text","fragmented","mixed_spatial","dense","static"].contains(&scene.as_str()));
                vec![scene.as_str()]
            }else{SCENES.to_vec()};
            let trials:usize=args[2].parse().unwrap();
            let c=Config{width:3840,height:2160,frames:args[3].parse().unwrap(),
                writer_rate:args[4].parse().unwrap(),presenter_rate:args[5].parse().unwrap(),verify:false,incremental:false};
            assert!(trials>=5&&c.frames>=24);
            println!("candidate_width,candidate_height,incremental,scene,trial,tile_width,tile_height,writer_rate,presenter_rate,writer_samples,presenter_samples,commits_per_s,writer_p50_ms,writer_p95_ms,writer_p99_ms,begin_p95_ms,commit_p95_ms,presenter_p95_ms,presenter_p99_ms,acquire_p95_ms,presenter_intervals_with_commit,presenter_copied_bytes,refreshes,scanned_entries,replaced_entries,seeded_entries,estimated_entry_update_bytes,store_written_bytes,cow_bytes,changed_blocks,reserved_bytes,checksum,correct");
            for scene in scenes{
                let reference=run(scene,64,64,c);
                for (tw,th) in LAYOUTS {
                    if Store::required_bytes_with_refresh(3840,2160,tw,th,true).unwrap()>PIXEL_BUDGET{continue;}
                    let warm=run(scene,tw,th,Config{incremental:true,..c});
                    assert_eq!(warm.presenter.checksum,reference.presenter.checksum);
                    for trial in 1..=trials{
                        for incremental in [trial%2==0,trial%2!=0]{
                            let (w,h)=if incremental{(tw,th)}else{(64,64)};
                            let cfg=Config{incremental,..c};
                            let result=run(scene,w,h,cfg);
                            assert_eq!(reference.presenter.checksum,result.presenter.checksum);
                            print!("{tw},{th},{incremental},");
                            print(scene,trial,w,h,cfg,&result);
                        }
                    }
                }
            }
        }
        _=>panic!("--budget | --verify | --compare | --refresh-compare | --layout-compare (trials frames writer_rate presenter_rate)"),
    }
}

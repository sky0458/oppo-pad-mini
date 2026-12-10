use mvs_idct_prototype::{mvs::session::Session,pixel_store::{Identity,Rect,PIXEL_BUDGET}};
use std::io::{self,BufRead};
fn hex(s:&str)->Vec<u8>{s.as_bytes().chunks_exact(2).map(|b|u8::from_str_radix(std::str::from_utf8(b).unwrap(),16).unwrap()).collect()}
fn main(){
    let mut session=None::<Session>;
    let mut geometry=0u64;
    let mut w=0usize;
    let mut h=0usize;
    for line in io::stdin().lock().lines(){
        let line=line.unwrap();
        let mut t=line.split_whitespace();
        let kind=t.next().unwrap();
        if kind=="INIT"{
            w=t.next().unwrap().parse().unwrap();h=t.next().unwrap().parse().unwrap();
            geometry+=1;
            let seeded=t.next().unwrap()=="1";
            let mut s=Session::new(Identity{session:1,transport:geometry,geometry},w,h,32,32,PIXEL_BUDGET,64*1024*1024,true).unwrap();
            // Test harness supplies an initial Raw zero baseline; packet engine itself
            // never creates a second canonical framebuffer.
            if seeded {
                s.begin().unwrap();
                let zeros=vec![0;w*h];
                s.raw(Rect{x:0,y:0,w,h},&zeros,w).unwrap();s.commit(true).unwrap();
            }
            session=Some(s);
            continue;
        }
        let r=Rect{x:t.next().unwrap().parse().unwrap(),y:t.next().unwrap().parse().unwrap(),
            w:t.next().unwrap().parse().unwrap(),h:t.next().unwrap().parse().unwrap()};
        let p=hex(t.next().unwrap());
        let s=session.as_mut().unwrap();
        s.begin().unwrap();
        let outcome=s.packet(r,&p).unwrap();
        s.commit(true).unwrap();
        let l=s.reader().acquire().unwrap();
        let mut out=vec![0;w*h];
        l.apply(None,1,|r,p|{
            for y in 0..r.h{let i=(r.y+y)*w+r.x;out[i..i+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]);}
            Ok::<_,()>(())
        }).unwrap();
        print!("{} {}",outcome.decoded,outcome.changed);
        for pixel in out{print!(" {pixel:08x}");}
        println!();
    }
}

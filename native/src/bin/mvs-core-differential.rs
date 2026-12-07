use mvs_idct_prototype::mvs::{bits::Bits,entropy,render::Quant};
use std::io::{self,BufRead};
fn bytes(s:&str)->Vec<u8>{
    s.as_bytes().chunks_exact(2).map(|p|u8::from_str_radix(std::str::from_utf8(p).unwrap(),16).unwrap()).collect()
}
fn main(){
    let mut q=Quant::default();
    for line in io::stdin().lock().lines(){
        let line=line.unwrap();
        let mut tokens=line.split_whitespace();
        match tokens.next().unwrap(){
            "Q"=>{assert!(q.update(&bytes(tokens.next().unwrap())));println!("Q {}",q.generation());},
            "R"=>{
                let mut coeff=[0i16;192];
                for v in &mut coeff{*v=tokens.next().unwrap().parse().unwrap();}
                let pixels=q.render(&coeff,true);
                println!("{}",pixels.iter().map(|v|format!("{v:08x}")).collect::<Vec<_>>().join(" "));
            },
            "H"=>{
                let data=bytes(tokens.next().unwrap());
                let mut b=Bits::new(&data);
                let s=entropy::symbol(&mut b).unwrap();
                println!("H {s} {}",b.remaining());
            },
            "D"=>{
                let data=bytes(tokens.next().unwrap());
                let mut b=Bits::new(&data);
                let v=entropy::dc(&mut b).unwrap();
                println!("D {v} {}",b.remaining());
            },
            _=>panic!("unknown command"),
        }
    }
}

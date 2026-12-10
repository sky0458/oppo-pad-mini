/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-tables.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
//! Bounded MSB-first 64-bit reservoir; no allocation or speculative out-of-slice load.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error { Width, Truncated, Marker, Padding, InvalidCode }

pub struct Bits<'a> {
    data: &'a [u8],
    next: usize,
    word: u64,
    available: u32,
}

impl<'a> Bits<'a> {
    pub fn new(data: &'a [u8]) -> Self { Self {data,next:0,word:0,available:0} }
    pub fn remaining(&self) -> usize { (self.data.len()-self.next)*8+self.available as usize }

    #[inline]
    fn refill(&mut self) {
        let tail=&self.data[self.next..];
        if tail.len()>=4 {
            let v=u32::from_be_bytes(tail[..4].try_into().unwrap());
            self.word|=u64::from(v)<<(32-self.available);
            self.available+=32;
            self.next+=4;
        } else {
            for &b in tail {
                self.word|=u64::from(b)<<(56-self.available);
                self.available+=8;
                self.next+=1;
            }
        }
    }

    #[inline]
    pub fn peek(&mut self,n:u32)->Result<u32,Error>{
        if n>31{return Err(Error::Width);}
        if n==0{return Ok(0);}
        if self.available<n {
            if self.remaining()<n as usize{return Err(Error::Truncated);}
            self.refill();
        }
        Ok((self.word>>(64-n)) as u32)
    }

    #[inline]
    pub fn read(&mut self,n:u32)->Result<u32,Error>{
        let value=self.peek(n)?;
        self.word<<=n;
        self.available-=n;
        Ok(value)
    }

    /// Consume bits already made available by a successful peek. Unlike read,
    /// this does not extract the same prefix again or refill the reservoir.
    /// Invalid callers leave the reservoir unchanged.
    #[inline]
    pub(crate) fn consume_buffered(&mut self,n:u32)->Result<(),Error>{
        if n>31{return Err(Error::Width);}
        if n>self.available{return Err(Error::Truncated);}
        self.word<<=n;
        self.available-=n;
        Ok(())
    }

    #[inline]
    pub fn bit(&mut self)->Result<u32,Error>{self.read(1)}

    /// Consumes a unary prefix and its zero terminator, using leading_ones rather than bit loops.
    pub fn unary_ones(&mut self,max:u32)->Result<u32,Error>{
        let mut total=0;
        loop{
            if self.available==0{
                if self.next==self.data.len(){return Err(Error::Truncated);}
                self.refill();
            }
            let run=self.word.leading_ones().min(self.available);
            if run>max-total{return Err(Error::InvalidCode);}
            total+=run;
            if run<self.available{
                self.word<<=run+1;
                self.available-=run+1;
                return Ok(total);
            }
            self.word=0;
            self.available=0;
        }
    }

    /// Consume only a validated run of zero two-bit tile types; stop before a nonzero type.
    pub fn zero_tiles(&mut self,max:usize)->usize{
        let mut skipped=0;
        while skipped<max{
            if self.available<2{
                if self.remaining()<2{break;}
                self.refill();
            }
            let run=(self.word.leading_zeros().min(self.available)/2) as usize;
            let take=run.min(max-skipped);
            if take==0{break;}
            self.word<<=take*2;
            self.available-=(take*2) as u32;
            skipped+=take;
            if self.available>=2{break;}
        }
        skipped
    }

    pub fn marker(&mut self,expected:&[u8])->Result<(),Error>{
        let mut matched=true;
        for &v in expected{matched &= self.read(8)?==u32::from(v);}
        if !matched{return Err(Error::Marker);}
        let pad=(self.remaining()%8) as u32;
        if self.read(pad)?!=0{return Err(Error::Padding);}
        if self.remaining()>24{return Err(Error::Padding);}
        while self.remaining()!=0{
            if self.read(8)?!=0{return Err(Error::Padding);}
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn all_offsets_and_widths_match_independent_bit_loop(){
        let data:Vec<u8>=(0..151).map(|n|(n*73+11)as u8).collect();
        for len in 0..=data.len(){
            for offset in 0..(len*8).min(37){
                for width in 0..=31u32{
                    let mut b=Bits::new(&data[..len]);
                    for i in 0..offset{
                        assert_eq!(b.bit().unwrap(),u32::from((data[i/8]>>(7-i%8))&1));
                    }
                    let before=b.remaining();
                    if offset+width as usize>len*8{
                        assert_eq!(b.read(width),Err(Error::Truncated));
                        assert_eq!(before,b.remaining());
                    }else{
                        let expected=(offset..offset+width as usize).fold(0u32,|v,i|(v<<1)|u32::from((data[i/8]>>(7-i%8))&1));
                        assert_eq!(b.peek(width).unwrap(),expected);
                        assert_eq!(b.remaining(),before);
                        assert_eq!(b.read(width).unwrap(),expected);
                        assert_eq!(b.remaining(),before-width as usize);
                    }
                }
            }
        }
    }
    #[test]
    fn buffered_consumption_matches_read_and_rejects_invalid_width(){
        let data=[0x5b,0x97,0x83,0x61,0x4e,0xaa];
        for offset in 0..8 {
            for width in 0..=31 {
                let mut a=Bits::new(&data);let mut b=Bits::new(&data);
                a.read(offset).unwrap();b.read(offset).unwrap();
                assert_eq!(a.peek(width),b.read(width));
                a.consume_buffered(width).unwrap();
                assert_eq!(a.remaining(),b.remaining());
                while a.remaining()>0 {assert_eq!(a.bit(),b.bit());}
            }
        }
        let mut b=Bits::new(&data);
        assert_eq!(b.consume_buffered(1),Err(Error::Truncated));
        assert_eq!(b.consume_buffered(32),Err(Error::Width));
        assert_eq!(b.remaining(),48);
    }

    #[test]
    fn unary_and_skip_runs_at_boundaries(){
        let mut b=Bits::new(&[255;1030]);
        assert_eq!(b.unary_ones(8200),Err(Error::InvalidCode));
        let mut b=Bits::new(&[255,255,0x80]);
        assert_eq!(b.unary_ones(32).unwrap(),17);
        assert_eq!(b.remaining(),6);
        let mut b=Bits::new(&[0,0,0,0,0,0,0,1,0x6d,0x76,0x73]);
        assert_eq!(b.zero_tiles(100),31);
        assert_eq!(b.read(2).unwrap(),1);
        b.marker(b"mvs").unwrap();
        assert_eq!(b.remaining(),0);
        let mut b=Bits::new(&[0x6d,0,0,0,0]);
        assert_eq!(b.marker(b"m"),Err(Error::Padding));
        let mut b=Bits::new(&[0x6c]);
        assert_eq!(b.marker(b"m"),Err(Error::Marker));
        let mut b=Bits::new(b"xv");
        assert_eq!(b.marker(b"mvs"),Err(Error::Truncated));
    }
}

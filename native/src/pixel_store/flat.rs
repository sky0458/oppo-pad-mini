//! Contiguous version-slot competitor. Reconcile only stale tiles, lazily on partial
//! writes and at commit; dense full tile writes bypass synchronization.
use super::*;

struct Plane {
    sequence: u64,
    pixels: Vec<u32>,
    stamps: Vec<u64>,
}

struct FlatPublished {
    latest: Mutex<Option<Arc<Plane>>>,
    leased: AtomicBool,
    g: Geometry,
    identity: Identity,
}

pub struct FlatStore {
    g: Geometry,
    publication: Arc<FlatPublished>,
    planes: [Arc<Plane>; SLOTS],
    current: usize,
    working: Option<usize>,
    dirty: Vec<bool>,
    row: Vec<u32>,
    trust: Trust,
    reservation: usize,
    traffic: Traffic,
}

// MAX is reserved for a slot invalidated by abort.
const INVALID: u64 = u64::MAX;

impl FlatStore {
    pub fn new(identity: Identity, width: usize, height: usize, tw: usize, th: usize,
               budget: usize) -> Result<Self, Error> {
        let g = Geometry::new(width, height, tw, th)?;
        let reservation = width.checked_mul(height).and_then(|n| n.checked_mul(4*SLOTS))
            .and_then(|n| n.checked_add(g.count()*(SLOTS*8+1)))
            .and_then(|n| n.checked_add(width*4+4096+Trust::bytes(g))).ok_or(Error::Budget)?;
        if reservation > budget.min(PIXEL_BUDGET) { return Err(Error::Budget); }
        let make = || -> Result<Arc<Plane>,Error> {
            let mut pixels = capacity(width*height)?;
            pixels.resize(width*height,0);
            let mut stamps = capacity(g.count())?;
            stamps.resize(g.count(),0);
            Ok(Arc::new(Plane {sequence:0,pixels,stamps}))
        };
        let mut dirty = capacity(g.count())?;
        dirty.resize(g.count(),false);
        let mut row = capacity(width)?;
        row.resize(width,0);
        Ok(Self { g, publication:Arc::new(FlatPublished {latest:Mutex::new(None),
            leased:AtomicBool::new(false),g,identity}), planes:[make()?,make()?,make()?],
            current:0,working:None,dirty,row,trust:Trust::new(g)?,reservation,traffic:Traffic::default() })
    }

    pub fn reservation_bytes(&self) -> usize {self.reservation}
    pub fn traffic(&self) -> Traffic {self.traffic}
    pub fn reader(&self) -> FlatReader { FlatReader(self.publication.clone()) }

    pub fn begin(&mut self) -> Result<(),Error> {
        if self.working.is_some() { return Err(Error::Busy); }
        let sequence = self.planes[self.current].sequence;
        if sequence >= INVALID-1 { return Err(Error::Sequence); }
        let i = (0..SLOTS).find(|&i| i != self.current && Arc::strong_count(&self.planes[i]) == 1)
            .ok_or(Error::Busy)?;
        Arc::get_mut(&mut self.planes[i]).expect("exclusive free plane").sequence = sequence+1;
        self.dirty.fill(false);
        self.working=Some(i);
        self.trust.begin();
        Ok(())
    }

    fn pair(&mut self,i:usize) -> (&Plane,&mut Plane) {
        let current=self.current;
        let (src,dst)=if current<i {
            let (a,b)=self.planes.split_at_mut(i);
            (&a[current],&mut b[0])
        } else {
            let (a,b)=self.planes.split_at_mut(current);
            (&b[0],&mut a[i])
        };
        (src,Arc::get_mut(dst).expect("exclusive working plane"))
    }

    fn synchronize(src:&Plane,dst:&mut Plane,g:Geometry,tile:usize) -> u64 {
        if src.stamps[tile]==dst.stamps[tile] {return 0;}
        let b=g.rect(tile);
        for y in b.y..b.y+b.h {
            let start=y*g.width+b.x;
            dst.pixels[start..start+b.w].copy_from_slice(&src.pixels[start..start+b.w]);
        }
        dst.stamps[tile]=src.stamps[tile];
        (b.w*b.h*4) as u64
    }

    pub fn write_rect(&mut self,r:Rect,src:&[u32],stride:usize) -> Result<(),Error> {
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.write_inner(r,src,stride);
        self.trust.record_write(r,result)
    }

    fn write_inner(&mut self,r:Rect,src:&[u32],stride:usize) -> Result<(),Error> {
        let g=self.g;
        g.check(r)?;
        let i=self.working.ok_or(Error::NoTransaction)?;
        if stride<r.w || (r.h-1).checked_mul(stride).and_then(|n|n.checked_add(r.w))
            .is_none_or(|n|n>src.len()) {return Err(Error::Bounds);}
        for ty in r.y/g.th..=(r.y+r.h-1)/g.th {
            for tx in r.x/g.tw..=(r.x+r.w-1)/g.tw {
                let tile=ty*g.cols+tx;
                let b=g.rect(tile);
                let x=r.x.max(b.x);
                let y=r.y.max(b.y);
                let w=(r.x+r.w).min(b.x+b.w)-x;
                let h=(r.y+r.h).min(b.y+b.h)-y;
                let s0=(y-r.y)*stride+x-r.x;
                let d0=y*g.width+x;
                let first=!self.dirty[tile];
                let old=if first {&self.planes[self.current]} else {&self.planes[i]};
                if (0..h).all(|row|old.pixels[d0+row*g.width..d0+row*g.width+w]
                    ==src[s0+row*stride..s0+row*stride+w]) {continue;}
                let (current,target)=self.pair(i);
                let copied=if first && (w!=b.w || h!=b.h) {
                    Self::synchronize(current,target,g,tile)
                } else {0};
                for row in 0..h {
                    target.pixels[d0+row*g.width..d0+row*g.width+w]
                        .copy_from_slice(&src[s0+row*stride..s0+row*stride+w]);
                }
                target.stamps[tile]=target.sequence;
                self.dirty[tile]=true;
                self.traffic.cow_bytes+=copied;
                self.traffic.written_bytes+=(w*h*4) as u64;
                self.traffic.changed_tiles+=u64::from(first);
            }
        }
        Ok(())
    }

    pub fn read_row(&self,x:usize,y:usize,dst:&mut[u32]) -> Result<(),Error> {
        self.g.check(Rect{x,y,w:dst.len(),h:1})?;
        let i=self.working.ok_or(Error::NoTransaction)?;
        self.trust.check_source(Rect{x,y,w:dst.len(),h:1})?;
        let g=self.g;
        let mut pos=0;
        while pos<dst.len() {
            let tile=y/g.th*g.cols+(x+pos)/g.tw;
            let b=g.rect(tile);
            let take=(b.x+b.w-x-pos).min(dst.len()-pos);
            let start=y*g.width+x+pos;
            let v=if self.dirty[tile] {&self.planes[i]} else {&self.planes[self.current]};
            dst[pos..pos+take].copy_from_slice(&v.pixels[start..start+take]);
            pos+=take;
        }
        Ok(())
    }

    pub fn copy_rect(&mut self,sx:usize,sy:usize,dst:Rect)->Result<(),Error>{
        if self.working.is_none() { return Err(Error::NoTransaction); }
        self.trust.usable()?;
        let result = self.copy_inner(sx,sy,dst);
        self.trust.record_write(dst,result)
    }

    fn copy_inner(&mut self,sx:usize,sy:usize,dst:Rect)->Result<(),Error>{
        self.g.check(dst)?;
        let source=Rect{x:sx,y:sy,w:dst.w,h:dst.h};
        self.g.check(source)?;
        self.trust.check_source(source)?;
        if self.working.is_none(){return Err(Error::NoTransaction);}
        let mut row=std::mem::take(&mut self.row);
        let result=(||{
            for n in 0..dst.h{
                let y=if dst.y>sy {dst.h-1-n}else{n};
                self.read_row(sx,sy+y,&mut row[..dst.w])?;
                self.write_rect(Rect{x:dst.x,y:dst.y+y,w:dst.w,h:1},&row[..dst.w],dst.w)?;
            }
            Ok(())
        })();
        self.row=row;
        result
    }

    pub fn commit(&mut self,complete_baseline:bool)->Result<u64,Error>{
        let i=self.working.ok_or(Error::NoTransaction)?;
        self.trust.validate_commit(complete_baseline)?;
        let g=self.g;
        // Copy only stale untouched tiles; do not clone the whole plane at begin.
        let current=self.current;
        let (src,dst)=if current<i {
            let (a,b)=self.planes.split_at_mut(i);
            (&a[current],&mut b[0])
        } else {
            let (a,b)=self.planes.split_at_mut(current);
            (&b[0],&mut a[i])
        };
        let dst=Arc::get_mut(dst).expect("exclusive working plane");
        let mut copied=0;
        for (tile,dirty) in self.dirty.iter().enumerate(){
            if !dirty {copied+=Self::synchronize(src,dst,g,tile);}
        }
        self.traffic.cow_bytes+=copied;
        let sequence=dst.sequence;
        self.current=i;
        self.working=None;
        self.trust.commit(complete_baseline);
        if complete_baseline{
            *self.publication.latest.lock().unwrap()=Some(self.planes[i].clone());
        }
        Ok(sequence)
    }

    pub fn abort(&mut self)->Result<(),Error>{
        let i=self.working.take().ok_or(Error::NoTransaction)?;
        self.trust.abort();
        let p=Arc::get_mut(&mut self.planes[i]).expect("exclusive aborted plane");
        // Sequence can be reused after abort; invalidate dirty slot contents.
        for (tile,dirty) in self.dirty.iter().enumerate(){
            if *dirty {p.stamps[tile]=INVALID;}
        }
        Ok(())
    }
}

impl Drop for FlatStore{
    fn drop(&mut self){*self.publication.latest.lock().unwrap()=None;}
}

#[derive(Clone)]
pub struct FlatReader(Arc<FlatPublished>);

impl FlatReader{
    pub fn acquire(&self)->Option<FlatLease>{
        if self.0.leased.compare_exchange(false,true,Ordering::AcqRel,Ordering::Acquire).is_err(){return None;}
        let version=self.0.latest.lock().unwrap().clone();
        match version{
            Some(v)=>Some(FlatLease{version:Some(v),owner:self.0.clone()}),
            None=>{self.0.leased.store(false,Ordering::Release);None}
        }
    }
}

pub struct FlatLease{
    version:Option<Arc<Plane>>,
    owner:Arc<FlatPublished>,
}
impl FlatLease{
    pub fn sequence(&self)->u64{self.version.as_ref().unwrap().sequence}
    /// Visitor gets the source plane stride, so the consumer does not need to pack a tile.
    pub fn apply<E>(&self,previous:Option<Applied>,output:u64,
                    mut visit:impl FnMut(Rect,&[u32],usize)->Result<(),E>)->Result<Applied,E>{
        let v=self.version.as_ref().unwrap();
        let g=self.owner.g;
        let since=previous.filter(|p|p.identity==self.owner.identity && p.output==output
            && p.sequence<=v.sequence).map(|p|p.sequence);
        for (tile,&stamp) in v.stamps.iter().enumerate(){
            if since.is_none_or(|s|stamp>s){
                let b=g.rect(tile);
                let start=b.y*g.width+b.x;
                let end=start+(b.h-1)*g.width+b.w;
                visit(b,&v.pixels[start..end],g.width)?;
            }
        }
        Ok(Applied{identity:self.owner.identity,output,sequence:v.sequence})
    }
}
impl Drop for FlatLease{
    fn drop(&mut self){drop(self.version.take());self.owner.leased.store(false,Ordering::Release);}
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn partial_baseline_coverage_is_transactional_in_both_layouts() {
        let id=Identity{session:1,transport:2,geometry:3};
        let mut a=Store::new(id,17,9,8,8,PIXEL_BUDGET).unwrap();
        let mut b=FlatStore::new(id,17,9,8,8,PIXEL_BUDGET).unwrap();
        let top=Rect{x:0,y:0,w:17,h:4};
        let missing=Rect{x:0,y:4,w:17,h:4};
        let bottom=Rect{x:0,y:8,w:17,h:1};
        a.begin().unwrap();b.begin().unwrap();
        assert_eq!(a.commit(true),Err(Error::Untrusted));
        assert_eq!(b.commit(true),Err(Error::Untrusted));
        a.write_rect(top,&[0;68],17).unwrap();b.write_rect(top,&[0;68],17).unwrap();
        a.commit(false).unwrap();b.commit(false).unwrap();
        assert!(a.reader().acquire().is_none());assert!(b.reader().acquire().is_none());
        a.begin().unwrap();b.begin().unwrap();
        assert_eq!(a.copy_rect(0,4,missing),Err(Error::Untrusted));
        assert_eq!(b.copy_rect(0,4,missing),Err(Error::Untrusted));
        assert_eq!(a.commit(true),Err(Error::Poisoned));assert_eq!(b.commit(true),Err(Error::Poisoned));
        a.abort().unwrap();b.abort().unwrap();
        a.begin().unwrap();b.begin().unwrap();
        a.copy_rect(0,0,missing).unwrap();b.copy_rect(0,0,missing).unwrap();
        a.write_rect(bottom,&[5;17],17).unwrap();b.write_rect(bottom,&[5;17],17).unwrap();
        a.abort().unwrap();b.abort().unwrap();
        a.begin().unwrap();b.begin().unwrap();
        assert_eq!(a.commit(true),Err(Error::Untrusted));assert_eq!(b.commit(true),Err(Error::Untrusted));
        a.copy_rect(0,0,missing).unwrap();b.copy_rect(0,0,missing).unwrap();
        a.write_rect(bottom,&[5;17],17).unwrap();b.write_rect(bottom,&[5;17],17).unwrap();
        a.commit(true).unwrap();b.commit(true).unwrap();
        let mut ao=[0;153];let mut bo=[0;153];
        a.reader().acquire().unwrap().apply(None,1,|r,p|{
            for y in 0..r.h { ao[(r.y+y)*17+r.x..(r.y+y)*17+r.x+r.w].copy_from_slice(&p[y*r.w..(y+1)*r.w]); }
            Ok::<_,()>(())
        }).unwrap();
        b.reader().acquire().unwrap().apply(None,1,|r,p,stride|{
            for y in 0..r.h { bo[(r.y+y)*17+r.x..(r.y+y)*17+r.x+r.w].copy_from_slice(&p[y*stride..y*stride+r.w]); }
            Ok::<_,()>(())
        }).unwrap();
        assert_eq!(ao,bo);assert_eq!(&ao[..136],&[0;136]);assert_eq!(&ao[136..],&[5;17]);
    }

    #[test]
    fn differential_with_retained_old_lease_abort_and_overlap(){
        let id=Identity{session:7,transport:8,geometry:9};
        let (w,h)=(137,69);
        let mut a=Store::new(id,w,h,32,16,PIXEL_BUDGET).unwrap();
        let mut b=FlatStore::new(id,w,h,32,16,PIXEL_BUDGET).unwrap();
        let (ar,br)=(a.reader(),b.reader());
        let baseline=Rect{x:0,y:0,w,h};
        a.begin().unwrap();b.begin().unwrap();
        a.write_rect(baseline,&vec![0;w*h],w).unwrap();b.write_rect(baseline,&vec![0;w*h],w).unwrap();
        a.commit(true).unwrap();b.commit(true).unwrap();
        let (mut aa,mut ba)=(None,None);
        let (mut ao,mut bo)=(vec![0;w*h],vec![0;w*h]);
        let mut held_a=None;
        let mut held_b=None;
        let mut rng=3u32;
        for frame in 1..180{
            a.begin().unwrap();b.begin().unwrap();
            for _ in 0..9{
                rng=rng.wrapping_mul(1664525).wrapping_add(1013904223);
                let r=Rect{x:rng as usize%100,y:(rng>>12) as usize%40,w:31,h:23};
                let src=vec![rng; r.w*r.h];
                a.write_rect(r,&src,r.w).unwrap();b.write_rect(r,&src,r.w).unwrap();
            }
            let r=Rect{x:15,y:13,w:90,h:45};
            a.copy_rect(0,0,r).unwrap();b.copy_rect(0,0,r).unwrap();
            if frame%13==0{
                a.abort().unwrap();b.abort().unwrap();continue;
            }
            assert_eq!(a.commit(true),b.commit(true));
            if frame%7==1{
                held_a=ar.acquire();held_b=br.acquire();
            }
            if frame%7==0{
                if let (Some(x),Some(y))=(held_a.take(),held_b.take()){
                    assert_eq!(x.sequence(),y.sequence());
                    aa=Some(x.apply(aa,1,|r,p|{
                        for row in 0..r.h {ao[(r.y+row)*w+r.x..(r.y+row)*w+r.x+r.w]
                            .copy_from_slice(&p[row*r.w..row*r.w+r.w]);}
                        Ok::<_,()>(())
                    }).unwrap());
                    ba=Some(y.apply(ba,1,|r,p,stride|{
                        for row in 0..r.h {bo[(r.y+row)*w+r.x..(r.y+row)*w+r.x+r.w]
                            .copy_from_slice(&p[row*stride..row*stride+r.w]);}
                        Ok::<_,()>(())
                    }).unwrap());
                    assert_eq!(ao,bo);
                    assert_eq!(aa,ba);
                }
            }
        }
        drop(held_a);drop(held_b);
        let a=ar.acquire().unwrap();let b=br.acquire().unwrap();
        a.apply(None,2,|r,p|{
            for row in 0..r.h{ao[(r.y+row)*w+r.x..(r.y+row)*w+r.x+r.w].copy_from_slice(&p[row*r.w..row*r.w+r.w]);}
            Ok::<_,()>(())
        }).unwrap();
        b.apply(None,2,|r,p,stride|{
            for row in 0..r.h{bo[(r.y+row)*w+r.x..(r.y+row)*w+r.x+r.w].copy_from_slice(&p[row*stride..row*stride+r.w]);}
            Ok::<_,()>(())
        }).unwrap();
        assert_eq!(ao,bo);
    }
}

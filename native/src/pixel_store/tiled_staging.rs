//! Exact Tile-major spans of an immutable Store Lease for Compute staging.
//! No allocation, publication lock, new owner, or pixel conversion on the walk.
use super::*;

impl Lease {
    /// Exact grid and crop phase for the renderer's batch metadata.
    /// Geometry belongs to the same immutable Lease that supplies the pixels.
    pub(crate) fn gpu_tile_grid(&self, crop: Rect) -> Result<[u32;3], Error> {
        let g = self.owner.geometry;
        g.check(crop)?;
        Ok([g.tw as u32, g.th as u32,
            ((crop.x & (g.tw-1)) | ((crop.y & (g.th-1)) << 16)) as u32])
    }

    /// Pack each clipped canonical block in row-major order within that block,
    /// then advance to the next block (row of blocks, then column of blocks).
    /// Offsets are relative to this rectangle and are monotonically contiguous.
    pub(crate) fn visit_gpu_tiled_spans(&self, region: Rect,
                             mut visit: impl FnMut(usize, &[u32])) -> Result<usize, Error> {
        let g = self.owner.geometry;
        g.check(region)?;
        let v = self.version.as_ref().unwrap();
        let right = region.x + region.w;
        let bottom = region.y + region.h;
        let left = region.x >> g.tw_shift;
        let last = (right - 1) >> g.tw_shift;
        let mut copied = 0;
        for ty in region.y >> g.th_shift..=(bottom - 1) >> g.th_shift {
            let tile_y = ty * g.th;
            let top = region.y.max(tile_y);
            let rows = bottom.min(tile_y + g.th) - top;
            let source_row = top - tile_y;
            let base = ty * g.cols;
            let mut tile_x = left * g.tw;
            for entry in &v.entries[base + left..=base + last] {
                let tile_w = g.tw.min(g.width - tile_x);
                let x = region.x.max(tile_x);
                let width = right.min(tile_x + tile_w) - x;
                let start = source_row * tile_w + x - tile_x;
                let pixels = &entry.block.pixels[start..start + (rows - 1)*tile_w + width];
                if width == tile_w {
                    // A full-width block (even clipped top/bottom) is one span.
                    visit(copied, pixels);
                    copied += pixels.len();
                } else {
                    for row in pixels.chunks(tile_w) {
                        visit(copied, &row[..width]);
                        copied += width;
                    }
                }
                tile_x += g.tw;
            }
        }
        Ok(copied)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn rect(x:usize,y:usize,w:usize,h:usize)->Rect { Rect{x,y,w,h} }

    fn colour(x:usize,y:usize)->u32 {
        // Full 32-bit pattern, including nonopaque alpha.
        ((y*16_384+x) as u32).wrapping_mul(0x9e37_79b1).wrapping_add(0xa547_1c2d)
    }

    fn seed(w:usize,h:usize,tw:usize,th:usize)->(Store,Reader) {
        let identity=Identity{session:1,transport:2,geometry:3};
        let mut store=Store::new(identity,w,h,tw,th,PIXEL_BUDGET).unwrap();
        let reader=store.reader();
        let pixels:Vec<u32>=(0..w*h).map(|i|colour(i%w,i/w)).collect();
        store.begin().unwrap();
        store.write_rect(rect(0,0,w,h),&pixels,w).unwrap();
        store.commit(true).unwrap();
        (store,reader)
    }

    // Mirror the validated shader's inverse addressing using *relative* region
    // coordinates and crop phase. The visitor never calls this formula.
    fn shader_index(x:usize,y:usize,region:Rect,crop:Rect,tw:usize,th:usize)->usize {
        let ox=((crop.x&(tw-1))+(region.x-crop.x))&(tw-1);
        let oy=((crop.y&(th-1))+(region.y-crop.y))&(th-1);
        let tx=(x+ox)&!(tw-1);
        let ty=(y+oy)&!(th-1);
        let left=tx.saturating_sub(ox);
        let top=ty.saturating_sub(oy);
        let right=region.w.min(tx+tw-ox);
        let bottom=region.h.min(ty+th-oy);
        top*region.w+(bottom-top)*left+(y-top)*(right-left)+x-left
    }

    fn check(lease:&Lease,region:Rect,crop:Rect,tw:usize,th:usize)->usize {
        let len=region.w*region.h;
        let guard=0xdead_beefu32;
        let mut target=vec![guard;len+2];
        let mut next=0;
        let mut spans=0;
        let copied=lease.visit_gpu_tiled_spans(region,|offset,src|{
            assert_eq!(offset,next);
            assert!(!src.is_empty()&&offset+src.len()<=len);
            target[offset+1..offset+1+src.len()].copy_from_slice(src);
            next+=src.len();
            spans+=1;
        }).unwrap();
        assert_eq!((copied,next),(len,len));
        assert_eq!((target[0],target[len+1]),(guard,guard));
        for y in 0..region.h {
            for x in 0..region.w {
                let at=shader_index(x,y,region,crop,tw,th);
                assert!(at<len);
                assert_eq!(target[1+at],colour(region.x+x,region.y+y));
            }
        }
        spans
    }

    #[test]
    fn tiled_spans_match_shader_addressing_for_retained_versions_and_clipped_regions() {
        let mut state=0x17d3_9b21u32;
        let mut random=|limit:usize|{
            state=state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            ((state>>8) as usize)%limit
        };
        for (tw,th) in [(8,8),(16,32),(64,32),(128,64),(32,128)] {
            for (w,h) in [(1,1),(67,39),(259,133)] {
                let (mut store,reader)=seed(w,h,tw,th);
                let old=reader.acquire().unwrap();
                // Retain the old immutable lease across two newer commits.
                for replacement in [0xff11_2233,0x0022_3344] {
                    store.begin().unwrap();
                    store.write_rect(rect(0,0,w,h),&vec![replacement;w*h],w).unwrap();
                    store.commit(true).unwrap();
                }
                check(&old,rect(0,0,w,h),rect(0,0,w,h),tw,th);
                for _ in 0..64 {
                    let cx=random(w);
                    let cy=random(h);
                    let crop=rect(cx,cy,1+random(w-cx),1+random(h-cy));
                    let x=crop.x+random(crop.w);
                    let y=crop.y+random(crop.h);
                    let region=rect(x,y,1+random(crop.x+crop.w-x),1+random(crop.y+crop.h-y));
                    check(&old,region,crop,tw,th);
                }
                for invalid in [rect(w,0,1,1),rect(0,h,1,1),rect(0,0,0,1),
                                rect(0,0,1,0),rect(0,0,usize::MAX,1)] {
                    assert_eq!(old.visit_gpu_tiled_spans(invalid,|_,_|panic!("invalid region wrote")),
                               Err(Error::Bounds));
                }
                drop(old);
                let latest=reader.acquire().unwrap();
                assert_eq!(latest.visit_gpu_tiled_spans(rect(0,0,w,h),|_,src|
                    assert!(src.iter().all(|&p|p==0x0022_3344))).unwrap(),w*h);
            }
        }
    }

    #[test]
    fn full_4k_tiles_and_staging_splits_preserve_exact_count_and_shader_mapping() {
        let (w,h,tw,th)=(3840,2160,64,32);
        let (_store,reader)=seed(w,h,tw,th);
        let lease=reader.acquire().unwrap();
        let full=rect(0,0,w,h);
        let mut tiled_spans=0;
        assert_eq!(lease.visit_gpu_tiled_spans(full,|_,_|tiled_spans+=1).unwrap(),w*h);
        assert_eq!(tiled_spans,w.div_ceil(tw)*h.div_ceil(th));
        let mut row_spans=0;
        assert_eq!(lease.visit_gpu_copy_spans(full,|_,_|row_spans+=1).unwrap(),w*h);
        assert_eq!(row_spans,h*w.div_ceil(tw));
        // 16MiB staging minus existing 1024-byte metadata tail. Splits need
        // not coincide with a tile row; all offsets restart at each batch.
        let max_rows=((16*1024*1024-1024)/4)/w;
        let mut y=0;
        let mut batches=0;
        while y<h {
            let rows=max_rows.min(h-y);
            check(&lease,rect(0,y,w,rows),full,tw,th);
            batches+=1;
            y+=rows;
        }
        assert_eq!(batches,2);
    }
}

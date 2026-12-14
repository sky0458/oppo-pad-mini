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

    /// Pack clipped blocks contiguously, row of blocks then column of blocks.
    /// Precompute the two column edges once per region; the interior loop
    /// only slices contiguous rows. Offsets are relative to this region.
    #[inline(never)]
    pub(crate) fn visit_gpu_tiled_spans(&self, region: Rect,
                             mut visit: impl FnMut(usize, &[u32])) -> Result<usize, Error> {
        let g = self.owner.geometry;
        g.check(region)?;
        let v = self.version.as_ref().unwrap();
        let right = region.x + region.w;
        let bottom = region.y + region.h;
        let first = region.x >> g.tw_shift;
        let last = (right - 1) >> g.tw_shift;
        let left_offset = region.x & (g.tw - 1);
        let last_width = right - last * g.tw;
        let last_tile_w = g.tw.min(g.width - last * g.tw);
        let first_full = left_offset == 0;
        let last_full = last_tile_w == g.tw && last_width == g.tw;
        let mut copied = 0;
        for ty in region.y >> g.th_shift..=(bottom - 1) >> g.th_shift {
            let tile_y = ty * g.th;
            let top = region.y.max(tile_y);
            let rows = bottom.min(tile_y + g.th) - top;
            let source_row = top - tile_y;
            let base = ty * g.cols;
            let entries = &v.entries[base + first..=base + last];
            // Single-column crops may end in a short physical edge tile.
            if first == last {
                visit_edge(&entries[0].block.pixels, last_tile_w, left_offset,
                           region.w, source_row, rows, &mut copied, &mut visit);
                continue;
            }
            let start = source_row * g.tw;
            let span_len = rows * g.tw;
            let end = start + span_len;
            if !first_full {
                let first_width = g.tw - left_offset;
                visit_edge(&entries[0].block.pixels, g.tw, left_offset,
                           first_width, source_row, rows, &mut copied, &mut visit);
            }
            let inner_start = usize::from(!first_full);
            let inner_end = entries.len() - usize::from(!last_full);
            let interior = &entries[inner_start..inner_end];
            // Resolve the next block's slice pointer before copying the current
            // block so out-of-order cores overlap the Arc->Box pointer chase
            // with the contiguous staging memcpy.
            if let Some((head, tail)) = interior.split_first() {
                let mut cur = &head.block.pixels[start..end];
                for next_entry in tail {
                    let next = &next_entry.block.pixels[start..end];
                    visit(copied, cur);
                    copied += span_len;
                    cur = next;
                }
                visit(copied, cur);
                copied += span_len;
            }
            if !last_full {
                visit_edge(&entries[entries.len()-1].block.pixels, last_tile_w, 0,
                           last_width, source_row, rows, &mut copied, &mut visit);
            }
        }
        Ok(copied)
    }

    #[cfg(test)]
    /// Original per-region parallel threshold, retained only for paired host evidence.
    /// Parallel tile-row copy into an exclusive staging destination for large
    /// tiled Compute uploads (>= 4 MiB). Byte-for-byte identical to
    /// `visit_gpu_tiled_spans`, falling back inline for small regions or <4-core hosts.
    pub(crate) fn copy_gpu_tiled_parallel(&self, region: Rect, dst: &mut [u32]) -> Result<usize, Error> {
        let g = self.owner.geometry;
        g.check(region)?;
        let expected = region.w.checked_mul(region.h).ok_or(Error::Bounds)?;
        if dst.len() < expected { return Err(Error::Bounds); }
        let ty_start = region.y >> g.th_shift;
        let ty_end = (region.y + region.h - 1) >> g.th_shift;
        let tile_rows = ty_end - ty_start + 1;
        if expected < 1_048_576 || tile_rows < 8 {
            return self.copy_staging_region(region, &mut dst[..expected]);
        }
        if crate::parallel::worker_count() == 0 {
            self.owner.staging_dispatch.unavailable();
            return self.copy_staging_region(region, &mut dst[..expected]);
        }
        let bottom = region.y + region.h;
        let dst_ptr = dst.as_mut_ptr() as usize;
        let failed = std::sync::atomic::AtomicBool::new(false);
        crate::parallel::measured(tile_rows, 4, &|r_start, r_end| {
            let sub_top = region.y.max((ty_start + r_start) * g.th);
            let sub_bottom = bottom.min((ty_start + r_end) * g.th);
            let sub = Rect { x: region.x, y: sub_top, w: region.w, h: sub_bottom - sub_top };
            let dst_offset = (sub_top - region.y) * region.w;
            let sub_len = sub.w * sub.h;
            // SAFETY: tile-row bands are strictly disjoint in `dst[..expected]`.
            let slice = unsafe {
                std::slice::from_raw_parts_mut((dst_ptr as *mut u32).add(dst_offset), sub_len)
            };
            if self.copy_staging_region(sub, slice) != Ok(sub_len) {
                failed.store(true, std::sync::atomic::Ordering::Relaxed);
            }
        }, || (), &self.owner.staging_dispatch);
        if failed.load(std::sync::atomic::Ordering::Relaxed) {
            return Err(Error::Bounds);
        }
        Ok(expected)
    }

    /// A sparse Compute submission can contain many ~1 MiB regions, even
    /// when its total is an expensive 20+ MiB. Plan one bounded worker dispatch,
    /// not a separate team per large region (or serial copies for all of them).
    /// Keep the shader's packed layout: split only between tile rows.
    pub(crate) fn copy_gpu_tiled_batch(&self, regions: &[Rect], dst: &mut [u32]) -> Result<usize, Error> {
        let g = self.owner.geometry;
        let plan = StagingWork::new(g, regions, dst.len())?;
        let total = dst.len();
        if total < PARALLEL_WORDS {
            return self.copy_staging_span(regions, &plan, 0, dst);
        }
        if crate::parallel::worker_count() == 0 {
            self.owner.staging_dispatch.unavailable();
            return self.copy_staging_span(regions, &plan, 0, dst);
        }
        let (ends, count) = plan.shards(g, regions, total);
        let address = dst.as_mut_ptr() as usize;
        let failed = AtomicBool::new(false);
        crate::parallel::measured(count, 1, &|from, to| {
            for job in from..to {
                let start = ends[job];
                let len = ends[job + 1] - start;
                // SAFETY: strict non-overlap in the bounded plan; all workers
                // join before this stack or the exclusive mapped stage expires.
                let output = unsafe { std::slice::from_raw_parts_mut((address as *mut u32).add(start), len) };
                if self.copy_staging_span(regions, &plan, start, output) != Ok(len) {
                    failed.store(true, Ordering::Relaxed);
                }
            }
        }, || (), &self.owner.staging_dispatch);
        if failed.load(Ordering::Relaxed) { Err(Error::Bounds) } else { Ok(total) }
    }

    fn copy_staging_span(&self, regions: &[Rect], plan: &StagingWork, start: usize,
                        mut dst: &mut [u32]) -> Result<usize, Error> {
        let total = dst.len();
        let mut pos = start;
        let first = plan.ends[..regions.len()].partition_point(|&end| end <= pos);
        for i in first..regions.len() {
            if dst.is_empty() { break; }
            let r = regions[i];
            let region_start = if i == 0 { 0 } else { plan.ends[i - 1] };
            let len = (plan.ends[i] - pos).min(dst.len());
            let (output, rest) = dst.split_at_mut(len);
            let sub = Rect { y: r.y + (pos - region_start) / r.w, h: len / r.w, ..r };
            // Boundaries are whole tile rows, not arbitrary packed word offsets.
            if self.copy_staging_region(sub, output)? != len { return Err(Error::Bounds); }
            pos += len;
            dst = rest;
        }
        if dst.is_empty() { Ok(total) } else { Err(Error::Bounds) }
    }

    fn copy_staging_region(&self, region: Rect, dst: &mut [u32]) -> Result<usize, Error> {
        let g = self.owner.geometry;
        if (region.x | region.w) & (g.tw - 1) != 0 {
            return self.visit_gpu_tiled_spans(region, |offset, src| {
                dst[offset..offset + src.len()].copy_from_slice(src);
            });
        }
        // Dense aligned damage packs complete tile columns in one walk.
        // The final physical tile row can be shorter than the grid height.
        let entries = &self.version.as_ref().unwrap().entries;
        let first = region.x >> g.tw_shift;
        let cols = region.w >> g.tw_shift;
        let bottom = region.y + region.h;
        let mut remaining = dst;
        for ty in (region.y >> g.th_shift)..=((bottom - 1) >> g.th_shift) {
            let tile_y = ty * g.th;
            let top = region.y.max(tile_y);
            let rows = bottom.min(tile_y + g.th) - top;
            let start = (top - tile_y) * g.tw;
            let count = rows * g.tw;
            let base = ty * g.cols + first;
            let (packed, rest) = remaining.split_at_mut(count * cols);
            for (output, entry) in packed.chunks_exact_mut(count).zip(&entries[base..base+cols]) {
                output.copy_from_slice(&entry.block.pixels[start..start+count]);
            }
            remaining = rest;
        }
        Ok(region.w * region.h)
    }
}

// Match the fixed native batch capacity. A large stage builds at most
// eight byte-balanced work ranges, irrespective of its height or region count.
pub(crate) const MAX_STAGING_REGIONS: usize = 32;
const SHARDS: usize = 8;
const PARALLEL_WORDS: usize = 4 * 1024 * 1024 / size_of::<u32>();

struct StagingWork { ends: [usize; MAX_STAGING_REGIONS] }

impl StagingWork {
    fn new(geometry: Geometry, regions: &[Rect], words: usize) -> Result<Self, Error> {
        if regions.is_empty() || regions.len() > MAX_STAGING_REGIONS { return Err(Error::Bounds); }
        let mut ends = [0; MAX_STAGING_REGIONS];
        let mut end = 0usize;
        for (dst, &r) in ends.iter_mut().zip(regions) {
            geometry.check(r)?;
            end = end.checked_add(r.w * r.h).ok_or(Error::Bounds)?;
            *dst = end;
        }
        if end != words { return Err(Error::Bounds); }
        Ok(Self { ends })
    }

    fn shards(&self, g: Geometry, regions: &[Rect], total: usize) -> ([usize; SHARDS + 1], usize) {
        let mut cut = [0; SHARDS + 1];
        let mut n = 0;
        for s in 1..SHARDS {
            let ideal = total / SHARDS * s;
            let i = self.ends[..regions.len()].partition_point(|&end| end <= ideal);
            let base = if i == 0 { 0 } else { self.ends[i - 1] };
            let r = regions[i];
            let row = (ideal - base).div_ceil(r.w);
            let y = (r.y + row).div_ceil(g.th) * g.th;
            let end = base + (y - r.y).min(r.h) * r.w;
            if end > cut[n] && end < total {
                n += 1;
                cut[n] = end;
            }
        }
        cut[n + 1] = total;
        (cut, n + 1)
    }
}

#[inline]
fn visit_edge(pixels: &[u32], tile_w: usize, x: usize, width: usize,
              source_row: usize, rows: usize, copied: &mut usize,
              visit: &mut impl FnMut(usize, &[u32])) {
    let start = source_row * tile_w + x;
    let span = &pixels[start..start + (rows - 1)*tile_w + width];
    if width == tile_w {
        visit(*copied, span);
        *copied += span.len();
    } else {
        for row in span.chunks(tile_w) {
            visit(*copied, &row[..width]);
            *copied += width;
        }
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
        // Preserve the metadata tail in both the one-batch and split paths.
        for (mib,expected) in [(16,2),(32,1)] {
            let max_rows=((mib*1024*1024-1024)/4)/w;
            let mut y=0;
            let mut batches=0;
            while y<h {
                let rows=max_rows.min(h-y);
                check(&lease,rect(0,y,w,rows),full,tw,th);
                batches+=1;
                y+=rows;
            }
            assert_eq!(batches,expected);
        }
        // Verify parallel tile-row copy is byte-identical to sequential tiled spans
        // across both full 4K and odd clipped multi-row crops.
        for region in [full, rect(13, 19, 3811, 2117), rect(0, 0, 2048, 1024)] {
            let len = region.w * region.h;
            let mut seq = vec![0u32; len];
            let mut par = vec![0u32; len];
            assert_eq!(lease.visit_gpu_tiled_spans(region, |off, src| {
                seq[off..off + src.len()].copy_from_slice(src);
            }).unwrap(), len);
            assert_eq!(lease.copy_gpu_tiled_parallel(region, &mut par).unwrap(), len);
            assert_eq!(par, seq, "region={region:?}");
        }
    }

    #[test]
    fn sparse_compute_batch_exact_for_odd_crops_edges_and_balanced_splits() {
        let (w,h,tw,th)=(1921,1203,64,32);
        let (store,reader)=seed(w,h,tw,th);
        let lease=reader.acquire().unwrap();
        let regions=[rect(3,7,693,619),rect(701,7,1219,619),rect(0,641,640,500),rect(640,643,1281,560)];
        let words=regions.iter().map(|r| r.w*r.h).sum::<usize>();
        assert!(words>PARALLEL_WORDS);
        let mut input=vec![0xfacefeed;words+4];
        let mut expected=vec![0;words];
        let mut offset=0;
        for &region in &regions {
            lease.visit_gpu_tiled_spans(region, |at,span|
                expected[offset+at..offset+at+span.len()].copy_from_slice(span)).unwrap();
            offset+=region.w*region.h;
        }
        let plan=StagingWork::new(lease.owner.geometry,&regions,words).unwrap();
        let (ends,n)=plan.shards(lease.owner.geometry,&regions,words);
        assert!(n>1 && ends[n]==words && ends[..=n].windows(2).all(|v|v[0]<v[1]));
        for &at in &ends[1..n] {
            let r=plan.ends[..regions.len()].partition_point(|&end|end<=at);
            let start=if r==0 {0}else{plan.ends[r-1]};
            if at!=start {
                assert_eq!((at-start)%regions[r].w,0);
                assert_eq!((regions[r].y+(at-start)/regions[r].w)%th,0);
            }
        }
        assert_eq!(lease.copy_gpu_tiled_batch(&regions,&mut input[2..words+2]),Ok(words));
        assert_eq!(&input[2..words+2],expected);
        let stats = store.diagnostic_snapshot();
        assert_eq!(stats[0], 2);
        assert_eq!(stats[16..21], [0; 5]);
        assert_eq!(stats[21], 1);
        assert!(stats[22] + stats[23] <= 1);
        assert_eq!([input[0],input[1],input[words+2],input[words+3]],[0xfacefeed;4]);
        let invalid=[rect(1,3,7,11),rect(w-1,h-1,2,2)];
        let mut unchanged=[42;81];
        assert_eq!(lease.copy_gpu_tiled_batch(&invalid,&mut unchanged),Err(Error::Bounds));
        assert_eq!(unchanged,[42;81]);
        assert_eq!(lease.copy_gpu_tiled_batch(&regions,&mut input),Err(Error::Bounds));
        assert_eq!(store.diagnostic_snapshot()[21..], stats[21..]);
    }

    #[test]
    #[ignore = "explicit release-mode multi-region staging diagnostic"]
    fn staging_batch_paired_host_diagnostic() {
        use std::hint::black_box;
        use std::time::Instant;
        let (w,h,tw,th)=(3840,2160,64,32);
        let (_store,reader)=seed(w,h,tw,th);
        let lease=reader.acquire().unwrap();
        let many:Vec<_>=(0..27).map(|i|rect(i%5*768,i/5*320,768,240)).collect();
        for (name,regions) in [("4k-seed",&[rect(0,0,w,h)][..]),("4k-27-regions",&many[..])] {
            let words=regions.iter().map(|r|r.w*r.h).sum::<usize>();
            let mut baseline=vec![0;words];
            let mut candidate=vec![0;words];
            let previous=|buffer:&mut[u32]|{
                let mut output=buffer;
                for &r in regions {
                    let (dest,rest)=output.split_at_mut(r.w*r.h);
                    lease.copy_gpu_tiled_parallel(r,dest).unwrap();
                    output=rest;
                }
            };
            previous(&mut baseline);
            lease.copy_gpu_tiled_batch(regions,&mut candidate).unwrap();
            assert_eq!(baseline,candidate);
            for i in 0..25 {
                let mut ns=[0;2];
                for order in if i%2==0{[0,1]}else{[1,0]} {
                    let start=Instant::now();
                    if order==0 {
                        previous(black_box(&mut baseline));
                    }else{
                        lease.copy_gpu_tiled_batch(regions,black_box(&mut candidate)).unwrap();
                    }
                    ns[order]=start.elapsed().as_nanos();
                }
                println!("staging_batch scene={name} trial={} bytes={} workers={} prior_ns={} batch_ns={}",
                    i+1,words*4,crate::parallel::worker_count(),ns[0],ns[1]);
            }
        }
    }

    // Non-gating fixed-count host evidence. Pixel generation, verification,
    // and allocation are outside timed sections. Not Android mapped-memory
    // bandwidth; never promote a candidate based on this test alone.
    #[test]
    #[ignore = "explicit release-mode staging diagnostic"]
    fn staging_copy_paired_host_diagnostic() {
        use std::hint::black_box;
        use std::time::Instant;
        let (w,h,tw,th)=(3840,2160,64,32);
        let (_store,reader)=seed(w,h,tw,th);
        let lease=reader.acquire().unwrap();
        for region in [rect(0,0,3840,1092),rect(7,11,1901,971),
                       rect(64,32,2048,1024),rect(5,7,63,29)] {
            let count=region.w*region.h;
            let mut row=vec![0u32;count];
            let mut tile=vec![0u32;count];
            let mut row_copy=||{
                lease.visit_gpu_copy_spans(region,|at,src|
                    row[at..at+src.len()].copy_from_slice(src)).unwrap()
            };
            let mut tile_copy=||{
                lease.visit_gpu_tiled_spans(region,|at,src|
                    tile[at..at+src.len()].copy_from_slice(src)).unwrap()
            };
            // One untimed warmup and exact oracle.
            assert_eq!(row_copy(),count);
            assert_eq!(tile_copy(),count);
            drop(row_copy);drop(tile_copy);
            for y in 0..region.h {
                for x in 0..region.w {
                    assert_eq!(row[y*region.w+x],colour(region.x+x,region.y+y));
                    assert_eq!(tile[shader_index(x,y,region,region,tw,th)],
                               row[y*region.w+x]);
                }
            }
            for trial in 0..20 {
                let mut times=[0u128;2];
                for layout in if trial%2==0{[0,1]}else{[1,0]} {
                    let start=Instant::now();
                    if layout==0 {
                        assert_eq!(lease.visit_gpu_copy_spans(region,|at,src|
                            row[at..at+src.len()].copy_from_slice(src)).unwrap(),count);
                        black_box(&row);
                    }else{
                        assert_eq!(lease.visit_gpu_tiled_spans(region,|at,src|
                            tile[at..at+src.len()].copy_from_slice(src)).unwrap(),count);
                        black_box(&tile);
                    }
                    times[layout]=start.elapsed().as_nanos();
                }
                println!("staging_pair region={},{},{}x{} trial={} bytes={} row_ns={} tile_ns={}",
                         region.x,region.y,region.w,region.h,trial+1,count*4,times[0],times[1]);
            }
        }
    }

}

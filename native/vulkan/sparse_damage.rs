//! Isolated GPU damage planner. No renderer/Lease authority and no pixels.
//! The input must contain every changed rectangle, already clipped to the crop.
//! Merging may upload unchanged pixels; it must never omit a changed pixel.
const MAX_REGIONS: usize = 32;
const MAX_PIXELS: u64 = 16_777_216;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Rect {
    pub x: u32,
    pub y: u32,
    pub w: u32,
    pub h: u32,
}

impl Rect {
    fn valid(self, width: u32, height: u32) -> bool {
        self.w != 0 && self.h != 0
            && self.x.checked_add(self.w).is_some_and(|r| r <= width)
            && self.y.checked_add(self.h).is_some_and(|b| b <= height)
    }

    fn right(self) -> u32 { self.x + self.w }
    fn bottom(self) -> u32 { self.y + self.h }
    // Planner admission bounds the entire crop to MAX_PIXELS. Every
    // rectangle and union lies inside it; even two areas fit in u32.
    fn area(self) -> u32 { self.w * self.h }
    fn bytes(self) -> u64 { u64::from(self.area()) * 4 }

    fn overlaps(self, other: Self) -> bool {
        self.x < other.right() && other.x < self.right()
            && self.y < other.bottom() && other.y < self.bottom()
    }

    fn union(self, other: Self) -> Self {
        let x = self.x.min(other.x);
        let y = self.y.min(other.y);
        Self {
            x, y,
            w: self.right().max(other.right()) - x,
            h: self.bottom().max(other.bottom()) - y,
        }
    }

    fn merge_extra_pixels(self, other: Self) -> u32 {
        self.union(other).area().saturating_sub(self.area() + other.area())
    }
}

#[derive(Debug)]
pub struct Plan {
    regions: [Rect; MAX_REGIONS],
    len: usize,
    bounds: Option<Rect>,
}

impl Plan {
    pub fn regions(&self) -> &[Rect] { &self.regions[..self.len] }

    pub fn bytes(&self) -> u64 {
        self.regions().iter().map(|r| r.bytes()).sum()
    }

    pub fn bounding_bytes(&self) -> u64 {
        self.bounds.map_or(0, Rect::bytes)
    }

    pub fn bounding_rect(&self) -> Option<Rect> { self.bounds }
}

/// An alternative cover for fragmented Compute damage. Keep the tight
/// bounds of each horizontal band. Clipping at every band boundary makes
/// the emitted rectangles pairwise disjoint even for overlapping input.
struct DamageBands {
    bands: [Rect; MAX_REGIONS],
    rows: u32,
}

impl DamageBands {
    fn new(height: u32) -> Self {
        Self { bands: [Rect::default(); MAX_REGIONS],
            rows: height.div_ceil(MAX_REGIONS as u32) }
    }

    fn add(&mut self, r: Rect) {
        let mut y = r.y;
        let mut index = y / self.rows;
        while y < r.bottom() {
            let bottom = r.bottom().min((index + 1) * self.rows);
            let clipped = Rect { y, h: bottom - y, ..r };
            let band = &mut self.bands[index as usize];
            *band = if band.w == 0 { clipped } else { band.union(clipped) };
            y = bottom;
            index += 1;
        }
    }

    fn select(self, plan: &mut Plan, cost: u64) {
        let mut bytes = 0;
        let mut count = 0;
        for band in &self.bands {
            if band.w != 0 {
                bytes += band.bytes();
                count += 1;
            }
        }
        let original = plan.bytes();
        if bytes < original && bytes + count * cost < original + plan.len as u64 * cost {
            plan.len = 0;
            for band in self.bands {
                if band.w != 0 {
                    plan.regions[plan.len] = band;
                    plan.len += 1;
                }
            }
        }
    }
}

/// Alternative covers for fragmented Compute damage, 4x8, 8x4 and 32x1 = 32
/// disjoint spatial cells, isolating opposite horizontal edges (e.g. left
/// sidebar + right scrollbar/clock) that a 1x32 horizontal band merges wide.
struct DamageGrid<const COLUMNS:u32> {
    cells: [Rect; MAX_REGIONS],
    cell_w: u32,
    cell_h: u32,
}

impl<const COLUMNS:u32> DamageGrid<COLUMNS> {
    const COLS: u32 = COLUMNS;
    const ROWS: u32 = MAX_REGIONS as u32 / COLUMNS;

    fn new(width: u32, height: u32) -> Self {
        Self {
            cells: [Rect::default(); MAX_REGIONS],
            cell_w: width.div_ceil(Self::COLS),
            cell_h: height.div_ceil(Self::ROWS),
        }
    }

    fn add(&mut self, r: Rect) {
        let mut y = r.y;
        let mut ry = y / self.cell_h;
        while y < r.bottom() {
            let bottom = r.bottom().min((ry + 1) * self.cell_h);
            let mut x = r.x;
            let mut cx = x / self.cell_w;
            while x < r.right() {
                let right = r.right().min((cx + 1) * self.cell_w);
                let clipped = Rect { x, y, w: right - x, h: bottom - y };
                let cell = &mut self.cells[(ry * Self::COLS + cx) as usize];
                *cell = if cell.w == 0 { clipped } else { cell.union(clipped) };
                x = right;
                cx += 1;
            }
            y = bottom;
            ry += 1;
        }
    }

    fn select(self, plan: &mut Plan, cost: u64) {
        let mut bytes = 0;
        let mut count = 0;
        for cell in &self.cells {
            if cell.w != 0 {
                bytes += cell.bytes();
                count += 1;
            }
        }
        let original = plan.bytes();
        let split_cost = cost.max(256);
        if bytes < original
            && bytes + count * cost < original + plan.len as u64 * cost
            && bytes + count * split_cost < original + plan.len as u64 * split_cost {
            plan.len = 0;
            for cell in self.cells {
                if cell.w != 0 {
                    plan.regions[plan.len] = cell;
                    plan.len += 1;
                }
            }
        }
    }
}

/// Fixed memory. Compute tracks alternative band and grid covers only under pressure.
/// Region cost is a caller-provided byte-equivalent heuristic, not a measured
/// driver time. Every accepted rectangle contributes to the canonical bounds.
/// The output is pairwise disjoint, deterministic for a given input order and
/// never more expensive in this cost model than one bounding rectangle.
pub struct Planner {
    width: u32,
    height: u32,
    region_cost: u64,
    compute: bool,
    bands: Option<DamageBands>,
    grid: Option<(DamageGrid<4>, DamageGrid<8>, DamageGrid<32>)>,
    plan: Plan,
}

impl Planner {
    pub fn new(width: u32, height: u32, region_cost_bytes: u32) -> Option<Self> {
        let pixels = u64::from(width) * u64::from(height);
        if pixels == 0 || pixels > MAX_PIXELS { return None; }
        Some(Self {
            width, height,
            region_cost: u64::from(region_cost_bytes),
            compute: false, bands: None, grid: None,
            plan: Plan { regions: [Rect::default(); MAX_REGIONS], len: 0, bounds: None },
        })
    }

    pub fn new_compute(width: u32, height: u32, region_cost_bytes: u32) -> Option<Self> {
        let mut planner = Self::new(width, height, region_cost_bytes)?;
        planner.compute = true;
        Some(planner)
    }

    /// Invalid input is rejected before any state is modified.
    /// The caller must abort the whole transaction on false.
    pub fn add(&mut self, rect: Rect) -> bool {
        if !rect.valid(self.width, self.height) { return false; }
        self.plan.bounds = Some(self.plan.bounds.map_or(rect, |r| r.union(rect)));
        if let Some(bands) = &mut self.bands { bands.add(rect); }
        if let Some((tall,wide,columns)) = &mut self.grid {
            tall.add(rect);
            wide.add(rect);
            columns.add(rect);
        }
        let mut candidate = self.coalesce(rect);
        if self.plan.len == MAX_REGIONS {
            // Start only at the first forced merge. The existing 32 regions
            // already cover the entire prefix. Never revisit the Lease.
            if self.compute && self.bands.is_none() {
                let mut bands = DamageBands::new(self.height);
                let mut tall = DamageGrid::new(self.width, self.height);
                let mut wide = DamageGrid::new(self.width, self.height);
                let mut columns = DamageGrid::new(self.width, self.height);
                for &r in self.plan.regions() {
                    bands.add(r);
                    tall.add(r);
                    wide.add(r);
                    columns.add(r);
                }
                bands.add(candidate);
                tall.add(candidate);
                wide.add(candidate);
                columns.add(candidate);
                self.bands = Some(bands);
                self.grid = Some((tall,wide,columns));
            }
            // Capacity pressure: merge with the least additional upload bytes.
            // This is an intentionally bounded streaming heuristic, not a
            // globally optimal partition. Recheck overlaps after expansion.
            let index = (0..self.plan.len)
                .min_by_key(|&i| candidate.merge_extra_pixels(self.plan.regions[i]))
                .expect("nonempty full region array");
            candidate = candidate.union(self.remove(index));
            candidate = self.coalesce(candidate);
        }
        self.plan.regions[self.plan.len] = candidate;
        self.plan.len += 1;
        true
    }

    fn remove(&mut self, index: usize) -> Rect {
        let old = self.plan.regions[index];
        self.plan.len -= 1;
        self.plan.regions[index] = self.plan.regions[self.plan.len];
        old
    }

    fn coalesce(&mut self, mut candidate: Rect) -> Rect {
        let mut index = 0;
        let mut area = candidate.area();
        // Extra bytes are always a multiple of four, so flooring the byte
        // threshold preserves the original comparison even for odd costs.
        let cost_pixels = (self.region_cost / 4) as u32;
        while index < self.plan.len {
            let other = self.plan.regions[index];
            // With a zero byte-equivalent threshold, a strict gap in either
            // axis precludes both overlap and an exact rectangular union.
            if cost_pixels == 0 && (other.bottom() < candidate.y || other.y > candidate.bottom()
                || other.right() < candidate.x || other.x > candidate.right()) {
                index += 1;
                continue;
            }
            let merged = candidate.union(other);
            let merged_area = merged.area();
            if candidate.overlaps(other)
                || merged_area.saturating_sub(area + other.area()) <= cost_pixels {
                self.remove(index);
                candidate = merged;
                area = merged_area;
                // A larger union may now intersect an earlier region. Every
                // restart removes one descriptor, so progress is bounded.
                index = 0;
            } else {
                index += 1;
            }
        }
        candidate
    }

    pub fn finish(mut self) -> Plan {
        if let Some(bounds) = self.plan.bounds {
            let cost = self.plan.bytes() + self.plan.len as u64 * self.region_cost;
            if cost >= bounds.bytes() + self.region_cost {
                self.plan.regions[0] = bounds;
                self.plan.len = 1;
            }
        }
        if let Some(bands) = self.bands { bands.select(&mut self.plan, self.region_cost); }
        if let Some((tall,wide,columns)) = self.grid {
            tall.select(&mut self.plan, self.region_cost);
            wide.select(&mut self.plan, self.region_cost);
            columns.select(&mut self.plan, self.region_cost);
        }
        self.plan.regions[..self.plan.len].sort_unstable_by_key(|r| (r.y, r.x, r.h, r.w));
        self.plan
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rect(x: u32, y: u32, w: u32, h: u32) -> Rect { Rect { x, y, w, h } }

    fn plan(width: u32, height: u32, cost: u32, input: &[Rect]) -> Plan {
        let mut planner = Planner::new(width, height, cost).unwrap();
        for &r in input { assert!(planner.add(r)); }
        planner.finish()
    }

    // Frozen byte-based merge reference for exact descriptor comparison,
    // including capacity pressure, first minimum tie and restart order.
    fn byte_reference(width: u32, height: u32, cost: u32, input: &[Rect]) -> Plan {
        let mut p = Planner::new(width, height, cost).unwrap();
        let bytes = |r: Rect| u64::from(r.w) * u64::from(r.h) * 4;
        let extra = |a: Rect, b: Rect| bytes(a.union(b)).saturating_sub(bytes(a) + bytes(b));
        let coalesce = |p: &mut Planner, mut candidate: Rect| {
            let mut index = 0;
            while index < p.plan.len {
                let other = p.plan.regions[index];
                if candidate.overlaps(other) || extra(candidate, other) <= u64::from(cost) {
                    candidate = candidate.union(p.remove(index));
                    index = 0;
                } else {
                    index += 1;
                }
            }
            candidate
        };
        for &r in input {
            assert!(r.valid(width, height));
            p.plan.bounds = Some(p.plan.bounds.map_or(r, |b| b.union(r)));
            let mut candidate = coalesce(&mut p, r);
            if p.plan.len == MAX_REGIONS {
                let index = (0..p.plan.len)
                    .min_by_key(|&i| extra(candidate, p.plan.regions[i])).unwrap();
                candidate = candidate.union(p.remove(index));
                candidate = coalesce(&mut p, candidate);
            }
            p.plan.regions[p.plan.len] = candidate;
            p.plan.len += 1;
        }
        p.finish()
    }

    fn oracle(width: u32, height: u32, cost: u32, input: &[Rect], output: &Plan) {
        let reference = byte_reference(width, height, cost, input);
        assert_eq!(output.regions(), reference.regions());
        assert_eq!(output.bounding_rect(), reference.bounding_rect());
        assert_eq!(output.bytes(), reference.bytes());
        coverage(width, height, cost, input, output);
    }

    fn coverage(width: u32, height: u32, cost: u32, input: &[Rect], output: &Plan) {
        let mut required = vec![false; (width * height) as usize];
        let mut covered = vec![false; required.len()];
        for r in input {
            for y in r.y..r.bottom() {
                for x in r.x..r.right() { required[(y * width + x) as usize] = true; }
            }
        }
        assert!(output.regions().len() <= MAX_REGIONS);
        for r in output.regions() {
            assert!(r.valid(width, height));
            for y in r.y..r.bottom() {
                for x in r.x..r.right() {
                    let p = (y * width + x) as usize;
                    assert!(!covered[p], "overlapping descriptors");
                    covered[p] = true;
                }
            }
        }
        assert!(required.iter().zip(&covered).all(|(&a, &b)| !a || b));
        assert_eq!(output.bytes(), covered.iter().filter(|&&p| p).count() as u64 * 4);
        if !input.is_empty() {
            assert!(output.bytes() + output.regions().len() as u64 * u64::from(cost)
                <= output.bounding_bytes() + u64::from(cost));
        }
    }

    #[test]
    fn unchanged_and_full_seed() {
        let empty = plan(3840, 2160, 4096, &[]);
        assert!(empty.regions().is_empty());
        assert_eq!(empty.bytes(), 0);
        let full = rect(0, 0, 3840, 2160);
        let seed = plan(3840, 2160, 4096, &[full]);
        assert_eq!(seed.regions(), &[full]);
        assert_eq!(seed.bytes(), 33_177_600);
    }

    #[test]
    fn opposite_corners_do_not_upload_the_full_desktop() {
        let input = [rect(0, 0, 16, 16), rect(3824, 2144, 16, 16)];
        let result = plan(3840, 2160, 4096, &input);
        assert_eq!(result.regions(), &input);
        assert_eq!(result.bytes(), 2048);
        assert_eq!(result.bounding_bytes(), 33_177_600);
    }

    #[test]
    fn adjacent_and_overlapping_rectangles_coalesce() {
        let input = [rect(0, 0, 4, 4), rect(10, 0, 4, 4), rect(3, 0, 8, 4)];
        let result = plan(16, 16, 0, &input);
        assert_eq!(result.regions(), &[rect(0, 0, 14, 4)]);
        oracle(16, 16, 0, &input, &result);
        let adjacent = [rect(0, 0, 4, 8), rect(4, 0, 4, 8)];
        assert_eq!(plan(16, 16, 0, &adjacent).regions(), &[rect(0, 0, 8, 8)]);
    }

    #[test]
    fn small_gap_may_be_cheaper_than_two_descriptors() {
        let input = [rect(0, 0, 4, 4), rect(5, 0, 4, 4)];
        assert_eq!(plan(16, 16, 15, &input).regions().len(), 2);
        assert_eq!(plan(16, 16, 16, &input).regions(), &[rect(0, 0, 9, 4)]);
    }

    #[test]
    fn dense_rows_and_capacity_pressure_are_safe() {
        let dense: Vec<_> = (0..64).map(|y| rect(0, y, 64, 1)).collect();
        let result = plan(64, 64, 0, &dense);
        assert_eq!(result.regions(), &[rect(0, 0, 64, 64)]);
        let scattered: Vec<_> = (0..64).map(|i| rect((i % 8) * 16, (i / 8) * 16, 1, 1)).collect();
        let result = plan(128, 128, 0, &scattered);
        oracle(128, 128, 0, &scattered, &result);
        assert!(result.regions().len() <= 32);
        assert!(result.bytes() < result.bounding_bytes());
    }

    #[test]
    fn max_area_and_odd_cost_preserve_byte_reference() {
        // 4096^2 is the largest admitted area. No huge pixel allocation
        // is needed to verify the arithmetic or exact merge decisions.
        let input = [rect(0, 0, 4096, 2048), rect(0, 2049, 4096, 2047)];
        for cost in [0, 16383, 16384, 16385, u32::MAX] {
            let result = plan(4096, 4096, cost, &input);
            let reference = byte_reference(4096, 4096, cost, &input);
            assert_eq!(result.regions(), reference.regions());
            assert_eq!(result.bytes(), reference.bytes());
            assert_eq!(result.bounding_bytes(), 67_108_864);
        }
    }

    #[test]
    fn invalid_geometry_and_overflow_do_not_mutate_existing_plan() {
        assert!(Planner::new(0, 4, 0).is_none());
        assert!(Planner::new(u32::MAX, u32::MAX, 0).is_none());
        let mut planner = Planner::new(128, 128, 0).unwrap();
        let valid = rect(127, 127, 1, 1);
        assert!(planner.add(valid));
        for invalid in [rect(0, 0, 0, 1), rect(u32::MAX, 0, 2, 1), rect(127, 127, 1, 2)] {
            assert!(!planner.add(invalid));
        }
        assert_eq!(planner.finish().regions(), &[valid]);
    }

    fn compute_plan(w: u32, h: u32, cost: u32, input: &[Rect]) -> Plan {
        let mut p = Planner::new_compute(w, h, cost).unwrap();
        for &r in input { assert!(p.add(r)); }
        p.finish()
    }

    #[test]
    fn wide_grid_preserves_separated_vertical_strips() {
        let mut tall=DamageGrid::<4>::new(3840,2160);
        let mut wide=DamageGrid::<8>::new(3840,2160);
        let input:Vec<_>=(0..8).map(|i|rect(480*i,0,64,2160)).collect();
        for &r in &input { tall.add(r); wide.add(r); }
        let mut candidate=plan(3840,2160,0,&[rect(0,0,3840,2160)]);
        tall.select(&mut candidate,0);
        let before=candidate.bytes();
        wide.select(&mut candidate,0);
        assert!(candidate.bytes()<before);
        assert_eq!(candidate.bytes(),8*64*2160*4);
        assert_eq!(candidate.regions().len(),32);
    }

    #[test]
    fn column_cover_reduces_fragmented_vertical_uploads_without_changing_bounds() {
        let input:Vec<_>=(0..32).flat_map(|x|
            (0..32).map(move |y|rect(120*x,64*y,8,8))).collect();
        let mut planner=Planner::new_compute(3840,2160,0).unwrap();
        for &r in &input { assert!(planner.add(r)); }
        // Reproduce the previous set of candidates over the same prefix.
        let (_,_,columns)=planner.grid.as_mut().unwrap();
        *columns=DamageGrid::new(3840,2160);
        columns.add(rect(0,0,3840,2160));
        let prior=planner.finish();
        let actual=compute_plan(3840,2160,0,&input);
        assert_eq!(actual.bounding_rect(),prior.bounding_rect());
        assert_eq!(actual.bytes(),32*8*1992*4);
        assert!(actual.bytes()*3<prior.bytes()*2, "prior={} planned={}",prior.bytes(),actual.bytes());
        coverage(3840,2160,0,&input,&actual);
    }

    #[test]
    fn compute_only_switches_to_a_smaller_cover_under_pressure() {
        let input: Vec<_> = (0..64).map(|i| {
            let y = i * 4;
            rect(if i % 2 == 0 { 0 } else { 240 }, y, 8, 2)
        }).collect();
        for end in [0, 1, 32] {
            let a = plan(256, 256, 0, &input[..end]);
            let b = compute_plan(256, 256, 0, &input[..end]);
            assert_eq!(a.regions(), b.regions());
        }
        // Outliers after 32 small runs must not force a huge upload.
        let mut input: Vec<_> = (0..32).map(|i| rect(i * 7, 1, 2, 4)).collect();
        input.push(rect(250, 251, 6, 5));
        let a = plan(256, 256, 0, &input);
        let b = compute_plan(256, 256, 0, &input);
        assert!(b.bytes() < a.bytes());
        assert_eq!(b.regions(), &[rect(0, 1, 219, 4), rect(250, 251, 6, 5)]);
        coverage(256, 256, 0, &input, &b);
        // Dual-edge updates on the same horizontal rows after 32 top-row runs
        // force both the streaming heuristic and 1x32 horizontal bands into
        // full-width spans; the 4x8 grid isolates the left and right columns.
        let mut dual_edge: Vec<_> = (0..32u32).map(|i| rect(i * 110, 0, 8, 8)).collect();
        for i in 0..8u32 {
            let y = 1800 + i * 32;
            dual_edge.push(rect(0, y, 32, 16));
            dual_edge.push(rect(3808, y, 32, 16));
        }
        let orig_dual = plan(3840, 2160, 0, &dual_edge);
        let grid_dual = compute_plan(3840, 2160, 0, &dual_edge);
        assert!(grid_dual.bytes() * 4 < orig_dual.bytes(),
            "expected 4x8 grid ({}) to beat streaming plan ({}) by >4x",
            grid_dual.bytes(), orig_dual.bytes());
        coverage(3840, 2160, 0, &dual_edge, &grid_dual);
    }

    #[test]
    fn compute_pressure_preserves_clipped_bands_and_never_increases_original_bytes() {
        let mut state = 0x215c_927au32;
        let mut next = || {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            state >> 16
        };
        for (w,h) in [(257, 133), (133, 257), (197, 31), (1, 257)] {
            for cost in [0, 3, 25, 4096, u32::MAX] {
                for _ in 0..12 {
                    let mut input = Vec::new();
                    for _ in 0..110 {
                        let x = next() % w;
                        let y = next() % h;
                        input.push(rect(x, y, (1 + next() % 5).min(w-x), (1 + next() % 9).min(h-y)));
                    }
                    input.extend([rect(w-1, h-1, 1, 1), rect(w/2, 0, 1, h)]);
                    let original = byte_reference(w,h,cost,&input);
                    let result = compute_plan(w,h,cost,&input);
                    coverage(w,h,cost,&input,&result);
                    assert_eq!(result.bounding_rect(), original.bounding_rect());
                    assert!(result.bytes() <= original.bytes());
                    assert!(result.bytes() + result.regions().len() as u64 * u64::from(cost)
                        <= original.bytes() + original.regions().len() as u64 * u64::from(cost));
                    assert_eq!(result.regions(), compute_plan(w,h,cost,&input).regions());
                }
            }
        }
    }

    #[test]
    fn fixed_randomized_coverage_and_determinism() {
        let mut random = 0x78d1_3fa2_u32;
        let mut next = || {
            random = random.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            random >> 16
        };
        for cost in [0, 1, 3, 4, 15, 16, 17, 255, 256, 4096, u32::MAX] {
            for _ in 0..32 {
                let mut input = Vec::new();
                for _ in 0..(next() % 128 + 1) {
                    let x = next() % 127;
                    let y = next() % 95;
                    input.push(rect(x, y, 1 + next() % (127 - x), 1 + next() % (95 - y)));
                }
                let result = plan(127, 95, cost, &input);
                oracle(127, 95, cost, &input, &result);
                assert_eq!(result.regions(), plan(127, 95, cost, &input).regions());
            }
        }
    }
}

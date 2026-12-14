//! Shared task description at the boundary *after* ordered entropy and predictor
//! resolution. The reference and NEON paths remain authoritative. Neither an
//! unqualified device nor a dependency-heavy strip ever schedules a GPU job.
use super::render::Quant;

pub const MAX_TASKS: usize = 256;
pub const TASK_WORDS: usize = 36;
pub const QUANT_WORDS: usize = 32;
pub const BLOCKS: usize = MAX_TASKS / 32;
pub const BATCH_WORDS: usize = QUANT_WORDS + MAX_TASKS * TASK_WORDS;
pub(crate) type EncodeBatch<'a> = dyn Fn(&mut [u32], &[u32; BLOCKS]) -> bool + 'a;

#[derive(Clone, Copy, Debug, Default)]
pub struct Qualification {
    pub exact: bool,
    pub complete_device_run: bool,
    pub cpu_total_ns: u64,
    pub hybrid_total_ns: u64,
    pub includes_sync_and_presentation: bool,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Dependencies {
    pub cache_or_match: bool,
    pub cpu_read_before_fence: bool,
    pub partial_block: bool,
    pub unresolved_predictor: bool,
}

impl Qualification {
    // Only reviewed, matched, device/driver-specific end-to-end evidence may
    // enter this list. Neither a successful shader run nor an ADB opt-in is
    // permission to schedule production decode.
    pub(crate) fn for_device(key: [u32; 3]) -> Self {
        const VALIDATED: &[([u32; 3], Qualification)] = &[];
        VALIDATED.iter().find(|(candidate, _)| *candidate == key)
            .map(|(_, evidence)| *evidence).unwrap_or_default()
    }

    pub fn accepts(self, count: usize, deps: Dependencies) -> bool {
        self.exact && self.complete_device_run && self.includes_sync_and_presentation
            && self.hybrid_total_ns > 0 && self.hybrid_total_ns < self.cpu_total_ns
            && (32..=MAX_TASKS).contains(&count) && count % 32 == 0
            && !deps.cache_or_match && !deps.cpu_read_before_fence
            && !deps.partial_block && !deps.unresolved_predictor
    }
}

/// One complete, independently writable Full DCT tile in an exclusive draft.
pub struct DecodeTask<'a> {
    pub slot: u32,
    pub tile: u8,
    pub luma: &'a [i16; 64],
    pub cb: i16,
    pub cr: i16,
}

impl DecodeTask<'_> {
    pub fn encode(&self) -> Option<[u32; TASK_WORDS]> {
        if self.tile >= 32 { return None; }
        let tile = u32::from(self.tile);
        let mut words = [0u32; TASK_WORDS];
        words[0] = self.slot.checked_mul(2048)?.checked_add(tile / 8 * 512 + tile % 8 * 8)?;
        words[1] = 64;
        words[2] = self.cb as u16 as u32 | ((self.cr as u16 as u32) << 16);
        words[3] = u32::from(self.luma[1..].iter().all(|&v| v == 0));
        for (dst, pair) in words[4..].iter_mut().zip(self.luma.chunks_exact(2)) {
            *dst = pair[0] as u16 as u32 | ((pair[1] as u16 as u32) << 16);
        }
        Some(words)
    }

    /// Independent scalar/NEON cross-check. No caller-provided slice or
    /// unchecked stride can reach the architecture-specific renderer.
    pub fn render_cpu(&self, quant: &Quant, extent: usize) -> Option<[u32; 64]> {
        if !(1..=64).contains(&extent) || self.luma[extent..].iter().any(|&v| v != 0) {
            return None;
        }
        let mut pixels = [0; 64];
        quant.render_full_strided::<true>(self.luma, self.cb, self.cr, extent, true, &mut pixels, 0, 8);
        Some(pixels)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn no_qualification_or_any_immediate_dependency_stays_on_cpu() {
        let ok = Qualification { exact: true, complete_device_run: true, cpu_total_ns: 100,
            hybrid_total_ns: 99, includes_sync_and_presentation: true };
        assert!(ok.accepts(128, Dependencies::default()));
        for evidence in [Qualification::default(), Qualification { exact:false, ..ok },
            Qualification { hybrid_total_ns:100, ..ok }, Qualification { complete_device_run:false, ..ok },
            Qualification { includes_sync_and_presentation:false, ..ok }] {
            assert!(!evidence.accepts(128, Dependencies::default()));
        }
        for n in [0, 1, 31, 33, 288] { assert!(!ok.accepts(n, Dependencies::default())); }
        for deps in [Dependencies { cache_or_match:true, ..Default::default() },
            Dependencies { cpu_read_before_fence:true, ..Default::default() },
            Dependencies { partial_block:true, ..Default::default() },
            Dependencies { unresolved_predictor:true, ..Default::default() }] {
            assert!(!ok.accepts(128, deps));
        }
    }
}

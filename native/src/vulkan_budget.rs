//! Checked admission for one derived Vulkan desktop texture.
//! No Vulkan handles or allocations here; a resource owner must hold its ticket
//! until the real allocation is destroyed, including while it is retired.
use std::sync::{Arc, Mutex};

pub const MIB: u64 = 1024 * 1024;
pub const CPU_LIMIT: u64 = 160 * MIB;
pub const GPU_LIMIT: u64 = 56 * MIB;
pub const UHD_COMPUTE_LIMIT: u64 = 76 * MIB;
pub const TOTAL_LIMIT: u64 = CPU_LIMIT + GPU_LIMIT;
const ALIGNMENT: u64 = 4 * MIB;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BudgetError {
    Invalid,
    Overflow,
    Limit,
    TextureAlreadyReserved,
    Poisoned,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GpuPlan {
    cpu: u64,
    required: u64,
    budget: u64,
}

impl GpuPlan {
    /// Supply actual allocation requirements, not logical pixel sizes.
    /// CPU reservation includes active/retired resources and existing scratch.
    pub fn from_requirements(
        cpu: u64, texture: u64, staging: u64, auxiliary: u64,
    ) -> Result<Self, BudgetError> {
        Self::checked(cpu, texture, staging, auxiliary, GPU_LIMIT)
    }

    /// Only for the single 32 MiB staging request admitted by the UHD Compute
    /// owner. Driver padding may increase either requirement, never reduce it.
    pub fn for_uhd_compute(cpu: u64, texture: u64, staging: u64) -> Result<Self, BudgetError> {
        if texture < 3840 * 2160 * 4 || staging < 32 * MIB {
            return Err(BudgetError::Invalid);
        }
        Self::checked(cpu, texture, staging, 0, UHD_COMPUTE_LIMIT)
    }

    fn checked(cpu: u64, texture: u64, staging: u64, auxiliary: u64, limit: u64)
        -> Result<Self, BudgetError> {
        if cpu == 0 || texture == 0 || staging == 0 {
            return Err(BudgetError::Invalid);
        }
        if cpu > CPU_LIMIT {
            return Err(BudgetError::Limit);
        }
        let required = texture.checked_add(staging)
            .and_then(|n| n.checked_add(auxiliary)).ok_or(BudgetError::Overflow)?;
        let margin = required.checked_mul(15).ok_or(BudgetError::Overflow)?
            .div_ceil(100).max(ALIGNMENT);
        let with_margin = required.checked_add(margin).ok_or(BudgetError::Overflow)?;
        let budget = with_margin.checked_add(ALIGNMENT - 1).ok_or(BudgetError::Overflow)?
            / ALIGNMENT * ALIGNMENT;
        if budget > limit {
            return Err(BudgetError::Limit);
        }
        Ok(Self { cpu, required, budget })
    }

    pub fn cpu_reserved(self) -> u64 { self.cpu }
    pub fn gpu_required(self) -> u64 { self.required }
    pub fn gpu_budget(self) -> u64 { self.budget }
    pub fn combined_limit(self) -> u64 { CPU_LIMIT + self.budget }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AllocationKind {
    DesktopTexture,
    Staging,
    Auxiliary,
}

#[derive(Debug, Default)]
struct State {
    used: u64,
    peak: u64,
    texture: bool,
}

#[derive(Debug)]
struct Inner {
    limit: u64,
    state: Mutex<State>,
}

/// Shared by every live and retiring GPU resource of the admitted owner.
/// Construct only once per owner; replan only after all old tickets are gone.
#[derive(Debug, Clone)]
pub struct GpuLedger(Arc<Inner>);

impl GpuLedger {
    pub fn new(plan: GpuPlan) -> Self {
        Self(Arc::new(Inner { limit: plan.gpu_budget(), state: Mutex::new(State::default()) }))
    }

    /// Reserve before allocating. A failed allocation drops this ticket.
    pub fn reserve(&self, kind: AllocationKind, bytes: u64) -> Result<AllocationTicket, BudgetError> {
        if bytes == 0 {
            return Err(BudgetError::Invalid);
        }
        let mut state = self.0.state.lock().map_err(|_| BudgetError::Poisoned)?;
        if kind == AllocationKind::DesktopTexture && state.texture {
            return Err(BudgetError::TextureAlreadyReserved);
        }
        let next = state.used.checked_add(bytes).ok_or(BudgetError::Overflow)?;
        if next > self.0.limit {
            return Err(BudgetError::Limit);
        }
        state.used = next;
        state.peak = state.peak.max(next);
        if kind == AllocationKind::DesktopTexture {
            state.texture = true;
        }
        Ok(AllocationTicket { inner: Arc::clone(&self.0), kind, bytes })
    }

    pub fn usage(&self) -> Result<(u64, u64), BudgetError> {
        let state = self.0.state.lock().map_err(|_| BudgetError::Poisoned)?;
        Ok((state.used, state.peak))
    }
}

/// Non-cloneable reservation. Retiring an allocation transfers this ticket
/// with the allocation; it must not be dropped while the GPU can still use it.
#[derive(Debug)]
#[must_use]
pub struct AllocationTicket {
    inner: Arc<Inner>,
    kind: AllocationKind,
    bytes: u64,
}

impl Drop for AllocationTicket {
    fn drop(&mut self) {
        // Poisoning fails closed: future reserve/usage cannot admit resources.
        if let Ok(mut state) = self.inner.state.lock() {
            state.used -= self.bytes;
            if self.kind == AllocationKind::DesktopTexture {
                state.texture = false;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plan(texture: u64, staging: u64, auxiliary: u64) -> GpuPlan {
        GpuPlan::from_requirements(144 * MIB, texture, staging, auxiliary).unwrap()
    }

    #[test]
    fn uhd_compute_keeps_headroom_and_cpu_cap() {
        let image = 33_316_864;
        let staging = 32 * MIB;
        let plan = GpuPlan::for_uhd_compute(CPU_LIMIT, image, staging).unwrap();
        assert_eq!(plan.gpu_required(), image + staging);
        assert_eq!(plan.gpu_budget(), 76 * MIB);
        assert_eq!(plan.combined_limit(), 236 * MIB);
        assert_eq!(GpuPlan::from_requirements(CPU_LIMIT, image, staging, 0), Err(BudgetError::Limit));
        assert_eq!(GpuPlan::for_uhd_compute(CPU_LIMIT + 1, image, staging), Err(BudgetError::Limit));
        assert_eq!(GpuPlan::for_uhd_compute(CPU_LIMIT, 35 * MIB, staging), Err(BudgetError::Limit));
        assert_eq!(GpuPlan::for_uhd_compute(CPU_LIMIT, image, staging - 1), Err(BudgetError::Invalid));
        assert_eq!(GpuPlan::for_uhd_compute(CPU_LIMIT, u64::MAX, staging), Err(BudgetError::Overflow));
    }

    #[test]
    fn exact_4k_and_combined_crop_plans() {
        let p = plan(3840 * 2160 * 4, 8 * MIB, 0);
        assert_eq!(p.gpu_required(), 41_566_208);
        assert_eq!(p.gpu_budget(), 48 * MIB);
        assert_eq!(p.combined_limit(), 208 * MIB);
        let p = plan(4740 * 2160 * 4, 8 * MIB, 0);
        assert_eq!(p.gpu_budget(), 56 * MIB);
        assert_eq!(p.combined_limit(), TOTAL_LIMIT);
    }

    #[test]
    fn small_plan_has_at_least_four_mib_headroom() {
        let p = plan(1, 1, 0);
        assert_eq!(p.gpu_budget(), 8 * MIB);
        assert_eq!(p.cpu_reserved(), 144 * MIB);
    }

    #[test]
    fn actual_alignment_and_auxiliary_are_charged() {
        assert_eq!(plan(32 * MIB, 8 * MIB, 1 * MIB).gpu_budget(), 48 * MIB);
        assert_eq!(GpuPlan::from_requirements(CPU_LIMIT, 40 * MIB, 8 * MIB, MIB), Err(BudgetError::Limit));
    }

    #[test]
    fn invalid_overflow_and_over_budget_fail_closed() {
        assert_eq!(GpuPlan::from_requirements(0, 1, 1, 0), Err(BudgetError::Invalid));
        assert_eq!(GpuPlan::from_requirements(CPU_LIMIT + 1, 1, 1, 0), Err(BudgetError::Limit));
        assert_eq!(GpuPlan::from_requirements(1, u64::MAX, 1, 0), Err(BudgetError::Overflow));
        assert_eq!(GpuPlan::from_requirements(1, u64::MAX / 2, 1, 0), Err(BudgetError::Overflow));
        assert_eq!(GpuPlan::from_requirements(CPU_LIMIT, 40 * MIB, 8 * MIB, MIB), Err(BudgetError::Limit));
        assert_eq!(GpuPlan::from_requirements(CPU_LIMIT, 1, 0, 0), Err(BudgetError::Invalid));
    }

    #[test]
    fn retired_texture_stays_charged_and_prevents_second_texture() {
        let ledger = GpuLedger::new(plan(32 * MIB, 8 * MIB, 0));
        let texture = ledger.reserve(AllocationKind::DesktopTexture, 32 * MIB).unwrap();
        let retired = texture;
        let other = ledger.clone();
        assert_eq!(other.reserve(AllocationKind::DesktopTexture, MIB).unwrap_err(),
            BudgetError::TextureAlreadyReserved);
        assert_eq!(ledger.usage().unwrap(), (32 * MIB, 32 * MIB));
        drop(retired);
        let replacement = other.reserve(AllocationKind::DesktopTexture, 32 * MIB).unwrap();
        assert_eq!(ledger.usage().unwrap(), (32 * MIB, 32 * MIB));
        drop(replacement);
        assert_eq!(ledger.usage().unwrap(), (0, 32 * MIB));
    }

    #[test]
    fn reservation_failure_does_not_change_usage_and_drop_rolls_back() {
        let ledger = GpuLedger::new(plan(32 * MIB, 8 * MIB, 0));
        let texture = ledger.reserve(AllocationKind::DesktopTexture, 32 * MIB).unwrap();
        let staging = ledger.reserve(AllocationKind::Staging, 8 * MIB).unwrap();
        assert_eq!(ledger.reserve(AllocationKind::Auxiliary, 9 * MIB).unwrap_err(), BudgetError::Limit);
        assert_eq!(ledger.reserve(AllocationKind::Staging, u64::MAX).unwrap_err(), BudgetError::Overflow);
        assert_eq!(ledger.usage().unwrap(), (40 * MIB, 40 * MIB));
        drop(staging);
        assert_eq!(ledger.usage().unwrap(), (32 * MIB, 40 * MIB));
        drop(texture);
        assert_eq!(ledger.usage().unwrap(), (0, 40 * MIB));
    }
}

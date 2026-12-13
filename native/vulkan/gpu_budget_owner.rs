//! Production-candidate budget context, isolated from the frozen CPU crate.
//! Owned by the single JNI worker and retained until native safe close.
#[path = "../src/vulkan_budget.rs"]
mod vulkan_budget;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use vulkan_budget::{AllocationKind, AllocationTicket, GpuLedger, GpuPlan, CPU_LIMIT};

struct Reservation {
    uhd_compute: bool,
    tickets: Option<(GpuLedger, AllocationTicket, AllocationTicket)>,
}

#[no_mangle]
pub extern "C" fn evnc_gpu_budget_new(uhd_compute: u32) -> *mut c_void {
    if uhd_compute > 1 { return std::ptr::null_mut(); }
    Box::into_raw(Box::new(Reservation { uhd_compute: uhd_compute == 1, tickets: None })).cast()
}

/// Reserve against the full CPU hard ceiling, not a guessed live usage.
/// SAFETY: caller owns a non-null unique context on the presentation worker.
#[no_mangle]
pub unsafe extern "C" fn evnc_gpu_budget_reserve(ctx: *mut c_void, image: u64, staging: u64) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(owner) = (unsafe { ctx.cast::<Reservation>().as_mut() }) else { return -1; };
        if owner.tickets.is_some() { return -1; }
        let plan = if owner.uhd_compute {
            GpuPlan::for_uhd_compute(CPU_LIMIT, image, staging)
        } else {
            GpuPlan::from_requirements(CPU_LIMIT, image, staging, 0)
        };
        let Ok(plan) = plan else { return -1; };
        let ledger = GpuLedger::new(plan);
        let Ok(image) = ledger.reserve(AllocationKind::DesktopTexture, image) else { return -1; };
        let Ok(staging) = ledger.reserve(AllocationKind::Staging, staging) else { return -1; };
        owner.tickets = Some((ledger, image, staging));
        0
    })).unwrap_or(-1)
}

/// Called only after both Vulkan allocations have been destroyed.
#[no_mangle]
pub unsafe extern "C" fn evnc_gpu_budget_release(ctx: *mut c_void) {
    if let Some(owner) = unsafe { ctx.cast::<Reservation>().as_mut() } {
        drop(owner.tickets.take());
    }
}

/// Fail closed if the native owner still retains a ticket.
/// SAFETY: a valid context; no subsequent calls after successful disposal.
#[no_mangle]
pub unsafe extern "C" fn evnc_gpu_budget_dispose(ctx: *mut c_void) -> i32 {
    let Some(owner) = (unsafe { ctx.cast::<Reservation>().as_ref() }) else { return -1; };
    if owner.tickets.is_some() { return -1; }
    drop(unsafe { Box::from_raw(ctx.cast::<Reservation>()) });
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    use vulkan_budget::MIB;

    #[test]
    fn only_uhd_compute_can_reserve_the_larger_buffer() {
        assert!(evnc_gpu_budget_new(2).is_null());
        for mode in [0, 1] {
            let ctx = evnc_gpu_budget_new(mode);
            unsafe {
                assert_eq!(evnc_gpu_budget_reserve(ctx, 35 * MIB, 32 * MIB), -1);
                let result = evnc_gpu_budget_reserve(ctx, 32 * MIB, 32 * MIB);
                if mode == 1 {
                    assert_eq!(result, 0);
                    assert_eq!(evnc_gpu_budget_dispose(ctx), -1);
                    evnc_gpu_budget_release(ctx);
                } else {
                    assert_eq!(result, -1);
                }
                assert_eq!(evnc_gpu_budget_dispose(ctx), 0);
            }
        }
    }

    #[test]
    fn reservation_survives_until_release() {
        let ctx = evnc_gpu_budget_new(0);
        unsafe {
            assert_eq!(evnc_gpu_budget_reserve(ctx, 32 * MIB, 8 * MIB), 0);
            assert_eq!(evnc_gpu_budget_reserve(ctx, MIB, MIB), -1);
            assert_eq!(evnc_gpu_budget_dispose(ctx), -1);
            evnc_gpu_budget_release(ctx);
            assert_eq!(evnc_gpu_budget_dispose(ctx), 0);
        }
    }

    #[test]
    fn reject_overflow_and_budget_without_retaining_ticket() {
        let ctx = evnc_gpu_budget_new(0);
        unsafe {
            assert_eq!(evnc_gpu_budget_reserve(ctx, u64::MAX, 1), -1);
            assert_eq!(evnc_gpu_budget_reserve(ctx, 48 * MIB, 8 * MIB), -1);
            assert_eq!(evnc_gpu_budget_dispose(ctx), 0);
        }
    }
}

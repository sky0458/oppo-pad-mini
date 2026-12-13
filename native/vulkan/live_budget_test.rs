//! FFI test adapter using the real production-candidate budget ledger.
//! C retains a unique Box pointer for the whole owner lifetime. On successful
//! reserve, both tickets are held until Vulkan destruction invokes release.
#[path = "../src/vulkan_budget.rs"]
mod vulkan_budget;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use vulkan_budget::{GpuPlan, GpuLedger, AllocationKind, AllocationTicket, CPU_LIMIT};

struct Owner {
    uhd_compute: bool,
    cpu: u64,
    calls: u32,
    releases: u32,
    tickets: Option<(GpuLedger, AllocationTicket, AllocationTicket)>,
    peak: u64,
}
#[no_mangle]
pub extern "C" fn evnc_test_budget_new(cpu_ok: u32) -> *mut c_void {
    evnc_test_compute_budget_new(cpu_ok, 0)
}
#[no_mangle]
pub extern "C" fn evnc_test_compute_budget_new(cpu_ok: u32, uhd: u32) -> *mut c_void {
    Box::into_raw(Box::new(Owner {uhd_compute: uhd == 1, cpu: CPU_LIMIT + u64::from(cpu_ok == 0),
        calls: 0, releases: 0, tickets: None, peak: 0})).cast()
}
#[no_mangle]
pub extern "C" fn evnc_test_budget_reserve(ctx: *mut c_void, image: u64, staging: u64) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        if ctx.is_null() { return -1; }
        // SAFETY: unique worker-owned Box, never called concurrently.
        let o = unsafe { &mut *ctx.cast::<Owner>() };
        o.calls += 1;
        if o.tickets.is_some() {return -1;}
        let plan = if o.uhd_compute {
            GpuPlan::for_uhd_compute(o.cpu, image, staging)
        } else {
            GpuPlan::from_requirements(o.cpu, image, staging, 0)
        };
        let Ok(plan) = plan else {return -1;};
        let ledger = GpuLedger::new(plan);
        let Ok(a) = ledger.reserve(AllocationKind::DesktopTexture, image) else {return -1;};
        let Ok(b) = ledger.reserve(AllocationKind::Staging, staging) else {return -1;};
        o.peak = plan.gpu_required();
        o.tickets = Some((ledger, a, b));
        0
    })).unwrap_or(-1)
}
#[no_mangle]
pub extern "C" fn evnc_test_budget_release(ctx: *mut c_void) {
    // SAFETY: callback only from safe close/failed creation after freeing memory.
    if ctx.is_null() {return;}
    let o = unsafe { &mut *ctx.cast::<Owner>() };
    if let Some((ledger, a, b)) = o.tickets.take() {
        drop(b); drop(a);
        if ledger.usage().ok() == Some((0, o.peak)) {o.releases += 1;}
    }
}
#[no_mangle]
pub extern "C" fn evnc_test_budget_usage(ctx: *mut c_void) -> u64 {
    if ctx.is_null() {return u64::MAX;}
    // SAFETY: worker-owned context; no outstanding Rust references.
    let o = unsafe { &*ctx.cast::<Owner>() };
    o.tickets.as_ref().map_or(0, |(l, _, _)| l.usage().map_or(u64::MAX, |v| v.0))
}
#[no_mangle]
pub extern "C" fn evnc_test_budget_finish(ctx: *mut c_void, admitted: u32) -> i32 {
    if ctx.is_null() {return -1;}
    // SAFETY: C must have closed the Vulkan owner or failed admission.
    let o = unsafe { Box::from_raw(ctx.cast::<Owner>()) };
    if o.tickets.is_some() {
        // Fail the isolated test without releasing an unsafe ticket.
        std::mem::forget(o);
        return -1;
    }
    if o.calls == 1 && o.releases == admitted {0} else {-1}
}

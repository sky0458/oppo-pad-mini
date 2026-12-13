//! A1b executable: the Rust owner admits real image/buffer requirements and
//! holds reservations until C has destroyed Vulkan resources. Test only.
#[path = "../src/vulkan_budget.rs"]
mod vulkan_budget;

use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use vulkan_budget::{AllocationKind, AllocationTicket, GpuLedger, GpuPlan, CPU_LIMIT, MIB};

const OK: i32 = 0;
const INVALID: i32 = 1;
const BUDGET_REJECTED: i32 = 10;
const INJECTED: i32 = 12;

extern "C" {
    #[cfg(evnc_sample)]
    fn evnc_vk_sample_xcb(width: u32, height: u32, staging: u64,
        admit: extern "C" fn(*mut c_void, u64, u64) -> i32,
        context: *mut c_void, vk_result: *mut i32) -> i32;
    fn evnc_vk_verify_texture(
        width: u32, height: u32, staging: u64, fail_after: u32,
        admit: extern "C" fn(*mut c_void, u64, u64) -> i32,
        context: *mut c_void, vk_result: *mut i32,
    ) -> i32;
}

#[derive(Default)]
struct Admission {
    cpu: u64,
    calls: u32,
    resources: Option<(GpuLedger, AllocationTicket, AllocationTicket)>,
    required: u64,
    budget: u64,
}

extern "C" fn admit(context: *mut c_void, image: u64, staging: u64) -> i32 {
    // SAFETY: the synchronous C oracle receives a unique pointer to this
    // stack owner; calls back on the same thread, never retains the pointer.
    if context.is_null() { return -1; }
    catch_unwind(AssertUnwindSafe(|| {
        let owner = unsafe { &mut *context.cast::<Admission>() };
        owner.calls += 1;
        if owner.calls != 1 || owner.resources.is_some() { return -1; }
        let Ok(plan) = GpuPlan::from_requirements(owner.cpu, image, staging, 0) else { return -1; };
        let ledger = GpuLedger::new(plan);
        let Ok(texture) = ledger.reserve(AllocationKind::DesktopTexture, image) else { return -1; };
        let Ok(buffer) = ledger.reserve(AllocationKind::Staging, staging) else { return -1; };
        owner.required = plan.gpu_required();
        owner.budget = plan.gpu_budget();
        assert_eq!(ledger.usage().unwrap().0, owner.required);
        assert!(plan.combined_limit() <= vulkan_budget::TOTAL_LIMIT);
        owner.resources = Some((ledger, texture, buffer));
        0
    })).unwrap_or(-1)
}

fn run(width: u32, height: u32, staging: u64, cpu: u64, injection: u32, expected: i32, admitted: bool) {
    let mut owner = Admission { cpu, ..Admission::default() };
    let mut vk_result = 0;
    // SAFETY: the C diagnostic is synchronous, has no retained callbacks,
    // and does not return with pending GPU work. The owner outlives the call.
    let status = unsafe { evnc_vk_verify_texture(
        width, height, staging, injection, admit,
        (&mut owner as *mut Admission).cast(), &mut vk_result,
    ) };
    println!("texture {}x{} staging={} injection={} status={} vk_result={} admitted_bytes={} gpu_budget={} calls={}",
        width, height, staging, injection, status, vk_result, owner.required, owner.budget, owner.calls);
    assert_eq!(status, expected);
    assert_eq!(owner.resources.is_some(), admitted);
    if let Some((ledger, texture, buffer)) = owner.resources.take() {
        assert_eq!(ledger.usage().unwrap(), (owner.required, owner.required));
        // Only after the C function has destroyed bound resources and device.
        drop(buffer);
        drop(texture);
        assert_eq!(ledger.usage().unwrap(), (0, owner.required));
    }
    if expected == BUDGET_REJECTED { assert_eq!(owner.calls, 1); }
    if expected == INVALID { assert_eq!(owner.calls, 0); }
}

#[cfg(evnc_sample)]
fn sample_run(width: u32, height: u32, cpu: u64, expected: i32) {
    let mut owner = Admission { cpu, ..Admission::default() };
    let mut vk_result = 0;
    // SAFETY: same synchronous diagnostic contract as the texture oracle.
    let status = unsafe { evnc_vk_sample_xcb(width, height, 8 * MIB, admit,
        (&mut owner as *mut Admission).cast(), &mut vk_result) };
    assert_eq!(status, expected, "sample {width}x{height}: vk_result={vk_result}");
    assert_eq!(owner.calls, 1);
    if expected == OK {
        let (ledger, texture, staging) = owner.resources.take().expect("admission");
        assert_eq!(ledger.usage().unwrap().0, owner.required);
        drop(staging); drop(texture);
        assert_eq!(ledger.usage().unwrap(), (0, owner.required));
    } else { assert!(owner.resources.is_none()); }
}

fn main() {
    #[cfg(evnc_sample)]
    {
        sample_run(637, 371, CPU_LIMIT, OK);
        sample_run(1280, 720, CPU_LIMIT, OK);
        sample_run(637, 371, CPU_LIMIT + 1, BUDGET_REJECTED);
        sample_run(637, 371, CPU_LIMIT, OK);
        println!("PASS admitted single texture -> shader -> swapchain pixel oracle");
    }
    // CPU_LIMIT is a conservative synthetic reservation; no CPU framebuffer
    // is allocated by this oracle. Actual runtime CPU Store admission comes later.
    run(637, 371, 64 * 1024, CPU_LIMIT, 0, OK, true);
    run(3840, 2160, 8 * MIB, CPU_LIMIT, 0, OK, true);
    run(4740, 2160, 8 * MIB, CPU_LIMIT, 0, OK, true);
    run(3840, 2160, 4 * MIB, CPU_LIMIT, 0, OK, true);
    run(1, 1, 4096, CPU_LIMIT, 0, OK, true);
    run(637, 371, 64 * 1024, CPU_LIMIT + 1, 0, BUDGET_REJECTED, false);
    run(637, 371, 4, CPU_LIMIT, 0, INVALID, false);
    run(637, 371, 64 * 1024, CPU_LIMIT, 10, INVALID, false);
    for stage in 1..=9 {
        run(637, 371, 64 * 1024, CPU_LIMIT, stage, INJECTED, true);
    }
    // Successful reuse after all failure paths (new owner only after cleanup).
    run(637, 371, 64 * 1024, CPU_LIMIT, 0, OK, true);
    println!("PASS real Vulkan single texture, bounded staging, exact pixels, Rust reservation and failure cleanup");
}

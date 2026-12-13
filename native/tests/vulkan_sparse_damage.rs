//! GPU region planner tests; intentionally not linked into the CPU crate or
//! Android renderer until the complete versioned upload contract is ready.
#[path = "../vulkan/sparse_damage.rs"]
mod sparse_damage;
#[path = "../vulkan/sparse_batch.rs"]
mod sparse_batch;

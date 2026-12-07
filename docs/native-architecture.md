# Native performance implementation checkpoint — v0.18.4

Base 875fadbc621c33c135a4f853d24487e1c99b2385 (CI 47834064107: 628 tests, 98.95% core instructions, no new PMD findings).
Previous paired Zlib host results (median of 3 window P95 observations): RGB888 sparse 32.613 ms → 35.007 ms
(+7.3%), while reported damage 66,355,200 → 65,536 pixels per trial. Thus optimize both compute and memory traffic.

## Implemented
1. Scalar/NEON RGB565 and RGB888 conversion, exact SIMD change bounds; bit-exact NEON IDCT with overflow semantics.
2. JNI candidate in real Zlib strip path, no pinning or extra full surface, bounded 832 KiB direct scratch;
   full-width dense strips write once, sparse writes only changed spans. Java still owns canonical surface;
   JNI array region copies are measured, not described as zero-copy.
3. Android candidate build with pinned NDK/Rust, all ABI libraries, 16 KiB ELF/ZIP checks.
4. Host actual JNI validation, five paired 4K sparse/dense trials; QEMU ARM64 correctness and Java differential.

## Acceptance is not complete
Native MVS state machine, persistent native inflater competition, Native framebuffer ownership and
direct Bitmap/GPU delivery, full safety gates and actual ARM64 profiling/long run remain open.
Candidate opt-in at build level; ordinary local build remains Java-only.
No claim of speedup based on x86 or QEMU. Reject/rework candidates that increase total cost.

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

## Native persistent inflate and resource ownership
- System zlib has a bounded, per-transport persistent state. It uses the existing ZlibChunkedReader
  for exact input/output and trailing-boundary checks. Native inflate writes directly into the same scratch
  that Rust converts; no Java decompressed strip on supported geometry. Unsupported geometry preserves
  the same inflater state using bounded output copies, not a mid-stream backend switch.
- Maximum reservation: 832 KiB pixel scratch + 64 KiB state + 256 KiB allocator cap = 1,152 KiB.
  This is charged to the existing PixelBufferPool as reserved bytes before materialization, preserving
  capacity for a mandatory complete capture. If unavailable, Java is chosen before the first compressed
  input. Explicit native free and inflateEnd precede readerStopped and the transport handoff.
- Host JNI test compares JAVA, NATIVE_SCALAR (Java inflate + native pixel kernel), NATIVE_ZLIB_SCALAR
  (native inflate + native pixel kernel). Verify every pixel/damage and exercise malformed streams.
  Actual Android path and performance remain pending. The candidate is not a certified default.

## Fused sparse kernel
Sparse JNI updates now read only a bounded previous row, convert/compare in NEON registers, and write changed vectors back into that scratch row. Unchanged rows never create an intermediate ARGB strip or write the Java surface. Dense updates retain one whole-strip conversion and one contiguous JNI write when geometry permits. This removes a pass from sparse conversion; Android measurement still decides the winning path.

## Review of the 0f40170 real-device baseline; follow-up native bridge optimization
The uploaded 2026-12-07 20:07 log predates native integration. Across 191 retained Zlib windows: 8.5 median draw FPS; median window P95 reader-held 100 ms, capture-wait 50 ms, presentation interval 250 ms (max 750 ms); 10,682 commits and 3,297 publications, 66.23 GB logical pixel copy. No evidence of Native execution in that log. It cannot validate this candidate.
- Full-width sparse strips now use one bulk JNI baseline read instead of one per row, reusing existing converted-pixel scratch. Adjacent changed spans coalesce into one write, with no unchanged gaps added. Strided rectangles keep the existing exact row path. No whole-frame pinning, no increase to 1,152 KiB native reservation.
- ARM64 fused merge retains first/last changed vector masks and unpacks only those masks, instead of extracting all four lanes for every changed vector. Exact row bounds and tail pixels remain identical.
- Actual host JNI tests include 3839x17 contiguous strips, nonzero offsets, guards, unchanged/dense/partial/adjacent/separated writes. Existing QEMU tests cover lane/tail correctness. The CI comparison now builds the previous native library at daa8c35 and runs the same Java harness with both binaries (5 trials, alternating order); this is a host JNI comparison, not ARM64 performance proof.
- Remaining priorities: eliminate canonical framebuffer copy and lock contention through a bounded ownership design; connect MVS NEON IDCT through a genuinely coarse-grained decoder path; measure on the target device. Do not skip unchanged rectangle evidence until refresh and encoding-switch semantics are separated from damage.

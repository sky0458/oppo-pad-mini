# Native performance checkpoint

This branch contains production-call-chain **candidate** code, not a complete native VNC engine.
The Java socket, persistent Inflater, protocol state, canonical framebuffer and presentation scheduler
remain authoritative. An explicitly built native candidate APK loads the bounded Rust pixel kernel
for supported Zlib RGB565/RGB888 strips. Missing library / unsupported format uses Java.
The native path is logged only after execution. No per-tile JNI, raw persistent native handles,
or whole-frame JNI pinning. All Java array region copies remain bounded; this is not zero-copy.

- Rust scalar reference, ARM64 NEON conversion, exact change bounds, and NEON integer IDCT.
- The IDCT path is exercised by native tests/CLI, not yet connected to MVS production decoding.
- JNI scratch: at most 832 KiB per decoder (256 KiB input, 512 KiB converted pixels, 64 KiB comparison).
  Direct scratch is GC-managed, reference released on decoder close; old/new decoder overlap must
  be measured on device. Existing Java canonical and pixel-pool budget are unchanged.
- Android NDK 27.2.12479018, Rust 1.85.1, API 26, all four ABI libraries, 16 KiB ELF alignment.
- Ordinary Gradle build stays Java-only. Candidate: `gradle -PnativeCandidate=true :app:assembleDebug`.
  CI builds the candidate when the build script is present. On host JVM use the native JNI
  comparison script; `-Dexternalvnc.nativePixels=false` disables loading at process start.
- `bash scripts/check-native-idct.sh` compares 4096 Java/Rust blocks.
- `bash scripts/check-native-jni.sh 5` validates actual JNI execution and compares 4K sparse/dense
  persistent Zlib with the same Java source and input. Host results are not ARM64 performance.
- QEMU exercises NEON correctness; it does not measure device throughput.

Outstanding gates: actual Android loading and profiling, full MVS state migration, persistent native
Zlib backend competition, fused decode/store without Java staging, versioned pixel ownership,
unified budget enforcement including native scratch, native bitmap/GPU handoff, full Rust quality
and fuzzing gates, two-hour real-device tests, and fixed-signature APK.
Do not use this candidate's loading or unit-test success as evidence of improved interaction.
MVS-derived files are MPL-2.0; see ../LICENSES/MPL-2.0.txt. Other new bridge/kernel code is MIT.

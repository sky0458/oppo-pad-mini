# MVS native feasibility checkpoint

This is an isolated scalar IDCT port, not a production decoder. It deliberately does not load a JNI library, change protocol negotiation, or affect the Android APK. It preserves Java's signed 32-bit wrapping semantics and the upstream MPL-2.0 notice (see ../LICENSES/MPL-2.0.txt).

Run from the repository root with Java 17 and Rust/Cargo:
```sh
bash scripts/check-native-idct.sh
```

The script generates deterministic Java oracle output and compares 4096 blocks (flat, sparse, dense and extreme coefficients). It is a correctness gate only; process startup, stdin/stdout and text parsing must not be treated as decode performance.

Outstanding: full MVS FULL/PARTIAL/QUANTIZATION, cache/baseline state, ARM64 NEON, JNI batching/direct buffers, malformed packet fuzzing, Android profiling and end-to-end performance. No production enablement until these are verified. Native code adapted from MPL-covered MVS files remains MPL-covered.

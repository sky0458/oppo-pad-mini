#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
trials=${1:-5}
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
export RUSTUP_TOOLCHAIN=${RUSTUP_TOOLCHAIN:-1.85.1}
cargo build --locked --release --lib --manifest-path native/Cargo.toml
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
cc -std=c11 -O3 -fPIC -shared -Wall -Wextra -Werror -I"$java_home/include" -I"$java_home/include/linux" \
    native/jni/pixel_bridge.c native/jni/zlib_stream.c native/target/release/libmvs_idct_prototype.a \
    -Wl,--no-undefined -Wl,--exclude-libs,ALL -ldl -lpthread -lm -lrt -lutil -lz \
    -o "$scratch/libexternal_vnc_core.so"
root=app/src/main/java/io/github/externalvnc
rfb="$root/repo/manager/rfb"
mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
javac -d "$scratch/classes" "$root/common/FrameRegion.java" "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" \
    "${codecs[@]}" scripts/benchmark/ZlibDamageBenchmark.java scripts/benchmark/NativePixelBridgeCheck.java scripts/benchmark/NativeZlibStreamCheck.java
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativePixelBridgeCheck
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativeZlibStreamCheck
revision=$(git rev-parse HEAD)
echo 'backend,revision,trial,format,scene,decode_p50_ms,decode_p95_ms,wire_bytes,reported_damage_pixels,crc32,correct'
for ((trial=1; trial<=trials; trial++)); do
    backends=(JAVA NATIVE_SCALAR NATIVE_ZLIB_SCALAR)
    if ((trial % 2 == 0)); then backends=(NATIVE_ZLIB_SCALAR NATIVE_SCALAR JAVA); fi
    for backend in "${backends[@]}"; do
        enabled=false
        native_zlib=false
        if [[ $backend != JAVA ]]; then enabled=true; fi
        if [[ $backend == NATIVE_ZLIB_SCALAR ]]; then native_zlib=true; fi
        java -Xmx384m -XX:ActiveProcessorCount=2 -Djava.library.path="$scratch" \
            -Dexternalvnc.nativePixels="$enabled" -Dexternalvnc.nativeZlib="$native_zlib" -cp "$scratch/classes" \
            ZlibDamageBenchmark "$backend" "$revision" "$trial" "$backend"
    done
done

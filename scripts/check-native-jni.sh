#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
trials=${1:-5}
baseline=${2:-}
correctness_only=false
if [[ "$trials" == --correctness-only ]]; then
    correctness_only=true
    baseline=
fi
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
export RUSTUP_TOOLCHAIN=${RUSTUP_TOOLCHAIN:-1.85.1}
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
build_jni() {
    local source="$1" output="$2"
    mkdir -p "$output"
    cargo build --locked --release --lib --manifest-path "$source/Cargo.toml"
    local frame=()
    if [[ -f "$source/jni/frame_session.c" ]]; then frame=("$source/jni/frame_session.c"); fi
    if [[ -f "$source/jni/socket_receive.c" ]]; then frame+=("$source/jni/socket_receive.c"); fi
    cc -D_DEFAULT_SOURCE -std=c11 -O3 -fPIC -shared -Wall -Wextra -Werror -I"$java_home/include" -I"$java_home/include/linux" \
        "$source/jni/pixel_bridge.c" "$source/jni/zlib_stream.c" "${frame[@]}" "$source/target/release/libmvs_idct_prototype.a" \
        -Wl,--no-undefined -Wl,--exclude-libs,ALL -ldl -lpthread -lm -lrt -lutil -lz \
        -o "$output/libexternal_vnc_core.so"
}
build_jni native "$scratch"
if [[ -n "$baseline" ]]; then
    mkdir -p "$scratch/old"
    git archive "$baseline" native | tar -x -C "$scratch/old"
    build_jni "$scratch/old/native" "$scratch/old"
fi
root=app/src/main/java/io/github/externalvnc
rfb="$root/repo/manager/rfb"
mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
javac -d "$scratch/classes" "$root/common/FrameRegion.java" "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" \
    "${codecs[@]}" scripts/benchmark/ZlibDamageBenchmark.java scripts/benchmark/NativePixelBridgeCheck.java scripts/benchmark/NativeZlibStreamCheck.java scripts/benchmark/NativeFrameSessionCheck.java scripts/benchmark/NativeWireSessionCheck.java
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativePixelBridgeCheck
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativeZlibStreamCheck
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativeFrameSessionCheck
java -Xcheck:jni -Djava.library.path="$scratch" -cp "$scratch/classes" \
    io.github.externalvnc.repo.manager.rfb.codec.NativeWireSessionCheck
# Production Socket -> RfbClient -> selected Native data plane -> direct-buffer lease.
mapfile -t rfb_parts < <(find "$rfb" -maxdepth 1 -name '*.java' ! -name RfbConnections.java ! -name TailnetNetwork.java | sort)
mapfile -t quality_parts < <(find "$rfb/quality" -name '*.java' | sort)
javac -d "$scratch/production" "$root"/common/*.java "$root/repo/RemoteConnection.java" \
    "${rfb_parts[@]}" "${codecs[@]}" "${quality_parts[@]}" scripts/benchmark/NativeProductionLoopback.java
for receive in NIO STREAM PREFETCH; do
    printf 'Production receive mode=%s\n' "$receive" >&2
    java -Xmx256m -Xcheck:jni -Dexternalvnc.receive="$receive" -Djava.library.path="$scratch" -cp "$scratch/production" NativeProductionLoopback
done
cc -D_DEFAULT_SOURCE -std=c11 -O2 -Wall -Wextra -Werror -I"$java_home/include" -I"$java_home/include/linux" \
    scripts/benchmark/native-socket-check.c -o "$scratch/native-socket-check"
"$scratch/native-socket-check"
echo "PASS bounded native poll/receive, guard bytes, EOF and invalid FD"
if [[ "$correctness_only" == true ]]; then
    echo "PASS Native JNI correctness preflight"
    exit 0
fi
if [[ -n ${NATIVE_MVS_JNI_CSV:-} ]]; then
    frozen=02b6dcca48e349b1682f73124348abc09679bb70
    mkdir -p "$scratch/mvs-reference"
    git archive "$frozen" "$root/common/FrameRegion.java" "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" "$rfb/codec" \
        | tar -x -C "$scratch/mvs-reference"
    ref="$scratch/mvs-reference/$rfb"
    mapfile -t reference_codecs < <(find "$ref/codec" -name '*.java' | sort)
    javac -d "$scratch/mvs-classes" "$scratch/mvs-reference/$root/common/FrameRegion.java" \
        "$ref/FrameCoverage.java" "$ref/FramebufferState.java" "${reference_codecs[@]}" \
        "$rfb/codec/NativeFrameSession.java" scripts/benchmark/MvsBenchmark.java scripts/benchmark/NativeMvsJniBenchmark.java
    java -Xmx512m -XX:MaxDirectMemorySize=384m -XX:ActiveProcessorCount=2 -Djava.library.path="$scratch" \
        -cp "$scratch/mvs-classes" NativeMvsJniBenchmark 3 > "$NATIVE_MVS_JNI_CSV"
    if [[ -n ${NATIVE_MVS_PROFILE_CSV:-} ]]; then
        java -Xmx512m -XX:MaxDirectMemorySize=384m -XX:ActiveProcessorCount=2 -Djava.library.path="$scratch" \
            -cp "$scratch/mvs-classes" NativeMvsJniBenchmark --profile-compare 5 > "$NATIVE_MVS_PROFILE_CSV"
    fi
fi
if [[ -n ${NATIVE_READER_TIMING_CSV:-} ]]; then
    javac -cp "$scratch/classes" -d "$scratch/classes" scripts/benchmark/NativeReaderTimingBenchmark.java
    java -Xmx256m -XX:MaxDirectMemorySize=384m -XX:ActiveProcessorCount=2 -Djava.library.path="$scratch" \
        -cp "$scratch/classes" NativeReaderTimingBenchmark > "$NATIVE_READER_TIMING_CSV"
    if [[ -n ${NATIVE_CODEC_WIRE_CSV:-} ]]; then
        java -Xmx256m -XX:MaxDirectMemorySize=384m -XX:ActiveProcessorCount=2 -Djava.library.path="$scratch" \
            -cp "$scratch/classes" NativeReaderTimingBenchmark --codec > "$NATIVE_CODEC_WIRE_CSV"
    fi
fi
revision=$(git rev-parse HEAD)
echo 'backend,revision,trial,format,scene,decode_p50_ms,decode_p95_ms,wire_bytes,reported_damage_pixels,crc32,correct'
for ((trial=1; trial<=trials; trial++)); do
    backends=(JAVA NATIVE_SCALAR NATIVE_ZLIB_SCALAR)
    if [[ -n "$baseline" ]]; then backends+=(BASE_NATIVE_ZLIB_SCALAR); fi
    if ((trial % 2 == 0)); then
        reversed=()
        for ((i=${#backends[@]}-1; i>=0; i--)); do reversed+=("${backends[i]}"); done
        backends=("${reversed[@]}")
    fi
    for backend in "${backends[@]}"; do
        enabled=false
        native_zlib=false
        if [[ $backend != JAVA ]]; then enabled=true; fi
        library="$scratch"
        actual_backend="$backend"
        tested_revision="$revision"
        if [[ $backend == BASE_NATIVE_ZLIB_SCALAR ]]; then
            library="$scratch/old"
            actual_backend=NATIVE_ZLIB_SCALAR
            tested_revision=$(git rev-parse "$baseline")
        fi
        if [[ $actual_backend == NATIVE_ZLIB_SCALAR ]]; then native_zlib=true; fi
        java -Xmx384m -XX:ActiveProcessorCount=2 -Djava.library.path="$library" \
            -Dexternalvnc.nativePixels="$enabled" -Dexternalvnc.nativeZlib="$native_zlib" -cp "$scratch/classes" \
            ZlibDamageBenchmark "$backend" "$tested_revision" "$trial" "$actual_backend"
    done
done

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
trials=3
if (( $# >= 1 )); then trials=$1; fi
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

sources=app/src/main/java/io/github/externalvnc
if [[ ${1:-} == --zlib-compare ]]; then
    baseline=${2:?Specify a baseline commit}
    trials=${3:-3}
    mkdir -p "$scratch/old"
    git archive "$baseline" "$sources" | tar -x -C "$scratch/old"
    for version in old new; do
        root="$sources"
        if [[ $version == old ]]; then root="$scratch/old/$sources"; fi
        rfb="$root/repo/manager/rfb"
        mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
        javac -d "$scratch/classes-$version" "$root/common/FrameRegion.java" \
            "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" "${codecs[@]}" \
            scripts/benchmark/ZlibDamageBenchmark.java
    done
    echo 'version,revision,trial,format,scene,decode_p50_ms,decode_p95_ms,wire_bytes,reported_damage_pixels,crc32,correct'
    for ((trial=1; trial<=trials; trial++)); do
        versions=(old new)
        if ((trial % 2 == 0)); then versions=(new old); fi
        for version in "${versions[@]}"; do
            revision=$(git rev-parse HEAD)
            if [[ $version == old ]]; then revision=$(git rev-parse "$baseline"); fi
            java -Xmx384m -XX:ActiveProcessorCount=2 -cp "$scratch/classes-$version" \
                ZlibDamageBenchmark "$version" "$revision" "$trial"
        done
    done
    exit
fi

rfb="$sources/repo/manager/rfb"
parts=(
    "$sources/common/FrameRegion.java"
    "$rfb/FrameCoverage.java"
    "$rfb/FramebufferState.java"
)
while IFS= read -r extra; do
    parts+=("$extra")
done < <(find "$rfb/codec" -name '*.java' | sort)

javac -d "$scratch" "${parts[@]}" scripts/benchmark/EncodingBenchmark.java
java -Xmx1024m -cp "$scratch" EncodingBenchmark "$trials"

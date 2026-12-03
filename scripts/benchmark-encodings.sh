#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
trials=3
if (( $# >= 1 )); then trials=$1; fi
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

sources=app/src/main/java/io/github/externalvnc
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

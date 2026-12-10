#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
output=${1:?Pass an output directory}
mkdir -p "$output"
shift
if (( $# == 0 )); then set -- 55f8672 c5170d1 3b31614 HEAD; fi
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
sources=app/src/main/java/io/github/externalvnc
printf 'revision\tgit_tree\n' > "$output/sources.tsv"
for ref in "$@"; do
    version=$(git rev-parse --verify "$ref^{commit}")
    tree=$(git rev-parse "$version^{tree}")
    archive="$scratch/$version"
    mkdir -p "$archive"
    git archive "$version" "$sources" | tar -x -C "$archive"
    source="$archive/$sources"
    rfb="$source/repo/manager/rfb"
    mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
    javac -d "$archive/classes" "$source/common/FrameRegion.java" "$rfb/FrameCoverage.java" \
        "$rfb/FramebufferState.java" "${codecs[@]}" \
        scripts/benchmark/EncodingBenchmark.java scripts/benchmark/MvsBenchmark.java
    printf '%s\t%s\n' "$version" "$tree" >> "$output/sources.tsv"
    java -Xmx1536m -Xbatch -XX:ActiveProcessorCount=2 -cp "$archive/classes" EncodingBenchmark 5 --release > "$output/$version-encodings.csv"
    java -Xmx1536m -Xbatch -XX:ActiveProcessorCount=2 -cp "$archive/classes" MvsBenchmark 5 --release > "$output/$version-mvs.csv"
    if rg -q ',FAIL$' "$output/$version-encodings.csv" "$output/$version-mvs.csv"; then
        printf 'Benchmark pixel check failed for %s\n' "$version" >&2
        exit 1
    fi
done

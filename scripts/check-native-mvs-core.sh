#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
root=app/src/main/java/io/github/externalvnc
rfb="$root/repo/manager/rfb"
mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
javac -d "$scratch" "$root/common/FrameRegion.java" "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" \
    "${codecs[@]}" scripts/benchmark/MvsNativeDifferential.java
java -cp "$scratch" io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsNativeDifferential "$scratch/input" "$scratch/expected"
target=()
if [[ -n ${NATIVE_TEST_TARGET:-} ]]; then target=(--target "$NATIVE_TEST_TARGET"); fi
cargo run --quiet --locked --release --manifest-path native/Cargo.toml --bin mvs-core-differential "${target[@]}" \
    < "$scratch/input" > "$scratch/actual"
cmp "$scratch/expected" "$scratch/actual"
printf '%s\n' 'PASS MVS native render (4096 tiles), all valid Huffman prefixes and 4096 DC Rice values'

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
sources=app/src/main/java/io/github/externalvnc
reference=${MVS_JAVA_REFERENCE:-02b6dcca48e349b1682f73124348abc09679bb70}
mkdir -p "$scratch/reference"
git archive "$reference" "$sources" | tar -x -C "$scratch/reference"
compile_and_run() {
    local root="$1" destination="$2"
    local rfb="$root/repo/manager/rfb"
    mkdir -p "$destination"
    mapfile -t codecs < <(find "$rfb/codec" -name '*.java' | sort)
    javac -d "$destination" "$root/common/FrameRegion.java" "$rfb/FrameCoverage.java" "$rfb/FramebufferState.java" \
        "${codecs[@]}" scripts/benchmark/MvsNativeDifferential.java
    java -cp "$destination" io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsNativeDifferential \
        "$destination/input" "$destination/expected"
}
compile_and_run "$scratch/reference/$sources" "$scratch/old"
compile_and_run "$sources" "$scratch/new"
cmp "$scratch/old/input" "$scratch/new/input"
cmp "$scratch/old/expected" "$scratch/new/expected"
cp "$scratch/old/input" "$scratch/input"
cp "$scratch/old/expected" "$scratch/expected"
echo "PASS Java candidate matches frozen reference $reference"
target=()
if [[ -n ${NATIVE_TEST_TARGET:-} ]]; then target=(--target "$NATIVE_TEST_TARGET"); fi
cargo run --quiet --locked --release --manifest-path native/Cargo.toml --bin mvs-core-differential "${target[@]}" \
    < "$scratch/input" > "$scratch/actual"
cmp "$scratch/expected" "$scratch/actual"
printf '%s\n' 'PASS MVS native render (4096 tiles), all valid Huffman prefixes and 4096 DC Rice values'

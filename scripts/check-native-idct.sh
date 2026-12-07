#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
javac -d "$scratch" \
    app/src/main/java/io/github/externalvnc/repo/manager/rfb/codec/ard/mvs/MvsIdct.java \
    scripts/benchmark/MvsIdctDifferential.java
java -cp "$scratch" MvsIdctDifferential "$scratch/input" "$scratch/expected"
cargo test --locked --manifest-path native/Cargo.toml
cargo run --quiet --locked --release --manifest-path native/Cargo.toml \
    < "$scratch/input" > "$scratch/actual"
cmp "$scratch/expected" "$scratch/actual"
printf '%s\n' 'PASS: 4096 Java/Rust IDCT coefficient blocks, 262144 samples'

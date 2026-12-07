#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export RUSTUP_TOOLCHAIN=${RUSTUP_TOOLCHAIN:-1.85.1}
cargo run --quiet --locked --release --manifest-path native/Cargo.toml --bin pixel-store-compare -- "${1:-5}" "${2:-60}"

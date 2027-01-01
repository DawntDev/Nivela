#!/usr/bin/env bash
set -euo pipefail

# Compiles nivela-core for this computer, so the app's unit tests can call it. Gradle runs this when core/ changes.
#   build-host.sh FOLDER    leaves libnivela_core.so in FOLDER

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${1:?folder for libnivela_core.so}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"

docker run --rm \
  -v "$REPO_ROOT/core:/src:ro" \
  -v "$OUT:/out" \
  -v nivela-core-cargo-cache:/usr/local/cargo/registry \
  -v nivela-core-target-cache:/work/target \
  rust:1-slim-bookworm bash -euo pipefail -c '
    cp -a /src/Cargo.toml /src/Cargo.lock /src/src /src/glucose /src/report /work/
    cd /work
    cargo build --release --locked --lib
    install -o '"$(id -u)"' -g '"$(id -g)"' target/release/libnivela_core.so /out/libnivela_core.so
  '

#!/usr/bin/env bash
set -euo pipefail

# Compiles the report engine (core/report) to WebAssembly for the web page. Run it before `pnpm dev` or `pnpm build` in web/,
# and again when core/report changes. The server image does this by itself.
#   Output: web/src/report.wasm.gz (not in git)

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

docker run --rm \
  -v "$REPO_ROOT/core:/src:ro" \
  -v "$REPO_ROOT/web/src:/out" \
  -v nivela-core-cargo-cache:/usr/local/cargo/registry \
  -v nivela-core-target-cache:/work/target \
  rust:1-slim-bookworm bash -euo pipefail -c '
    cp -a /src/Cargo.toml /src/Cargo.lock /src/src /src/glucose /src/report /work/
    cd /work
    rustup target add wasm32-unknown-unknown
    cargo rustc --release --locked -p nivela-report --lib --crate-type cdylib --target wasm32-unknown-unknown -- -C strip=symbols
    gzip -9nc target/wasm32-unknown-unknown/release/nivela_report.wasm > /out/report.wasm.gz
    chown '"$(id -u):$(id -g)"' /out/report.wasm.gz
  '

ls -lh "$REPO_ROOT/web/src/report.wasm.gz"

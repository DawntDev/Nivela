FROM rust:1-slim-bookworm AS builder
WORKDIR /src

# Cache dependencies first
COPY Cargo.toml ./
COPY glucose ./glucose
COPY report ./report
RUN mkdir -p src/bin && \
    echo "uniffi::setup_scaffolding!();" > src/lib.rs && \
    echo "fn main() {}" > src/bin/uniffi_bindgen.rs && \
    cargo build --release && \
    rm -rf src

# Build real core library, run golden tests, and generate Kotlin + Swift UniFFI bindings
COPY src ./src
RUN touch src/lib.rs && \
    cargo test --release --workspace && \
    cargo build --release && \
    cargo run --release --bin uniffi-bindgen -- generate \
      --library target/release/libnivela_core.so \
      --language kotlin \
      --out-dir /out/kotlin && \
    cargo run --release --bin uniffi-bindgen -- generate \
      --library target/release/libnivela_core.so \
      --language swift \
      --out-dir /out/swift

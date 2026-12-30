# Desde la raíz del repositorio, porque usa también core/:  docker build -f mesh/Dockerfile -t nivela-mesh .
FROM rust:1-slim-bookworm AS builder
WORKDIR /src/mesh

# Cache dependencies first
COPY core/Cargo.toml ../core/
COPY mesh/Cargo.toml mesh/Cargo.lock ./
RUN mkdir -p src ../core/src/bin && echo "fn main() {}" | tee src/main.rs > ../core/src/bin/uniffi_bindgen.rs && \
    echo "uniffi::setup_scaffolding!();" > ../core/src/lib.rs && cargo build --release --locked && rm -rf src ../core/src

# Run unit tests and build release binary (pure Rust, zero libdbus/OpenSSL C deps)
COPY core/src ../core/src
COPY mesh/src ./src
RUN touch src/main.rs ../core/src/lib.rs && cargo test --release --locked && cargo build --release --locked

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates tzdata && rm -rf /var/lib/apt/lists/*
COPY --from=builder /src/mesh/target/release/nivela-mesh /usr/local/bin/nivela-mesh

ENV NIVELA_SERVER=http://localhost:8088
ENV NIVELA_BLE_ADAPTER=hci0
ENV NIVELA_HEARTBEAT_SECS=12

ENTRYPOINT ["nivela-mesh"]

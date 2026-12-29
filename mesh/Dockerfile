FROM rust:1-slim-bookworm AS builder
WORKDIR /src

# Cache dependencies first
COPY Cargo.toml ./
RUN mkdir -p src && echo "fn main() {}" > src/main.rs && cargo build --release && rm -rf src

# Run unit tests and build release binary (pure Rust, zero libdbus/OpenSSL C deps)
COPY src ./src
RUN touch src/main.rs && cargo test --release && cargo build --release

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates tzdata && rm -rf /var/lib/apt/lists/*
COPY --from=builder /src/target/release/nivela-mesh /usr/local/bin/nivela-mesh

ENV NIVELA_SERVER=https://nivela.dawnt-lab.dev
ENV NIVELA_BLE_ADAPTER=hci0
ENV NIVELA_HEARTBEAT_SECS=12

ENTRYPOINT ["nivela-mesh"]

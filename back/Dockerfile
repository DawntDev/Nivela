# Server only, without the web. From the repository root, because it also uses core/glucose/:
#   docker build -f back/Dockerfile -t nivela-back .
FROM rust:1-slim-bookworm AS builder
WORKDIR /src
COPY core/glucose /core/glucose

# Build dependencies first for layer caching
COPY back/Cargo.toml back/Cargo.lock ./
RUN mkdir -p src && echo "fn main() {}" > src/main.rs && cargo build --release --locked && rm -rf src

# Build real application and run unit tests
COPY back/src ./src
RUN touch src/main.rs && cargo test --release --locked && cargo build --release --locked

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates tzdata && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=builder /src/target/release/nivela-back /usr/local/bin/nivela-back

VOLUME ["/data"]
ENV NIVELA_ADDR=0.0.0.0:8080
ENV NIVELA_DB_PATH=/data/nivela.db
ENV NIVELA_PUBLIC_READ=true
ENV NIVELA_TZ_OFFSET_HOURS=-6
EXPOSE 8080

ENTRYPOINT ["nivela-back"]

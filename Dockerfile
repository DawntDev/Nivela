# syntax=docker/dockerfile:1
# Nivela server image: back/, core/glucose/ and core/report/ (Rust) and web/ (React) in a single container.
# Build from the repository root: docker build -t dawntdev/nivela .
# For amd64 and arm64 together, see docker/publish.sh.

# --- Report engine and alarms for the web app (WebAssembly): architecture independent, built only once
FROM --platform=$BUILDPLATFORM rust:1-slim-bookworm AS wasm
WORKDIR /core
RUN rustup target add wasm32-unknown-unknown
# The same lock file as the app. Only those two are built; the empty file stands for the rest of core/
COPY core/Cargo.toml core/Cargo.lock ./
COPY core/glucose ./glucose
COPY core/report ./report
RUN mkdir src && touch src/lib.rs \
    && cargo rustc --release --locked -p nivela-report --lib --crate-type cdylib --target wasm32-unknown-unknown -- -C strip=symbols \
    && cargo rustc --release --locked -p nivela-glucose --lib --crate-type cdylib --target wasm32-unknown-unknown -- -C strip=symbols \
    && gzip -9nc target/wasm32-unknown-unknown/release/nivela_report.wasm > /report.wasm.gz \
    && cp target/wasm32-unknown-unknown/release/nivela_glucose.wasm /alarms.wasm

# --- Web: architecture independent, built only once
FROM --platform=$BUILDPLATFORM node:22-bookworm-slim AS web
WORKDIR /web
RUN npm install --global pnpm@11.12.0
COPY web/package.json web/pnpm-lock.yaml web/pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile
COPY web/ ./
COPY --from=wasm /report.wasm.gz /alarms.wasm ./src/
# No NIVELA_URL: the web app talks to the server that serves it
RUN pnpm build

# --- Server: runs on the build machine's architecture and cross-compiles when needed (no emulation)
FROM --platform=$BUILDPLATFORM rust:1-slim-bookworm AS server
ARG BUILDARCH
ARG TARGETARCH
WORKDIR /src
RUN set -eu; \
    case "$TARGETARCH" in \
      amd64) triple=x86_64-unknown-linux-gnu;  gnu=x86_64-linux-gnu;  pkg=x86-64-linux-gnu;  cross=amd64 ;; \
      arm64) triple=aarch64-unknown-linux-gnu; gnu=aarch64-linux-gnu; pkg=aarch64-linux-gnu; cross=arm64 ;; \
      *) echo "Unsupported architecture: $TARGETARCH" >&2; exit 1 ;; \
    esac; \
    if [ "$BUILDARCH" != "$TARGETARCH" ]; then \
      apt-get update; \
      apt-get install -y --no-install-recommends "gcc-$pkg" "libc6-dev-$cross-cross"; \
      rm -rf /var/lib/apt/lists/*; \
      rustup target add "$triple"; \
    fi; \
    env_triple=$(echo "$triple" | tr 'a-z-' 'A-Z_'); \
    { \
      echo "export CARGO_BUILD_TARGET=$triple"; \
      echo "export CARGO_TARGET_${env_triple}_LINKER=$gnu-gcc"; \
      echo "export CC_$(echo "$triple" | tr - _)=$gnu-gcc"; \
    } > /cross.env

# What the server calculates in the same way as the app. Only this part of core/: no sensors and no network
COPY core/glucose /core/glucose
# Dependencies first, so code changes do not rebuild them
COPY back/Cargo.toml back/Cargo.lock ./
RUN . /cross.env && mkdir src && echo 'fn main() {}' > src/main.rs && cargo build --release --locked && rm -rf src
COPY back/src ./src
RUN . /cross.env && touch src/main.rs && cargo build --release --locked \
    && cp "target/$CARGO_BUILD_TARGET/release/nivela-back" /nivela-back

# --- Final image: COPY only, so the other architecture never needs emulation.
# Distroless has only what the server needs to start: no shell, package manager or perl
FROM gcr.io/distroless/cc-debian13
LABEL org.opencontainers.image.title="Nivela" \
      org.opencontainers.image.description="Self-hosted Nivela server and web app for continuous glucose monitoring" \
      org.opencontainers.image.source="https://github.com/DawntDev/Nivela" \
      org.opencontainers.image.licenses="GPL-3.0-or-later"
COPY --from=server /nivela-back /usr/local/bin/nivela-back
COPY --from=web /web/dist /app/web
COPY LICENSE.txt /app/LICENSE.txt
WORKDIR /app
ENV NIVELA_ADDR=0.0.0.0:8080 \
    NIVELA_DB_PATH=/data/nivela.db \
    NIVELA_WEB_DIST=/app/web \
    NIVELA_ALLOW_OPEN_ADMIN=false
VOLUME ["/data"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --start-interval=1s CMD ["nivela-back", "health"]
ENTRYPOINT ["nivela-back"]

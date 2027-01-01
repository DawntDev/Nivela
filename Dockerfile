# syntax=docker/dockerfile:1
# Nivela server image: back/ (Rust) and web/ (React) in a single container.
# Build from the repository root: docker build -t dawntdev/nivela .
# For amd64 and arm64 together, see docker/publish.sh.

# --- Web: architecture independent, built only once
FROM --platform=$BUILDPLATFORM node:22-bookworm-slim AS web
WORKDIR /web
RUN npm install --global pnpm@11.12.0
COPY web/package.json web/pnpm-lock.yaml web/pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile
COPY web/ ./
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

# Dependencies first, so code changes do not rebuild them
COPY back/Cargo.toml back/Cargo.lock ./
RUN . /cross.env && mkdir src && echo 'fn main() {}' > src/main.rs && cargo build --release --locked && rm -rf src
COPY back/src ./src
RUN . /cross.env && touch src/main.rs && cargo build --release --locked \
    && cp "target/$CARGO_BUILD_TARGET/release/nivela-back" /nivela-back

# --- Final image: COPY only, so the other architecture never needs emulation
FROM debian:bookworm-slim
LABEL org.opencontainers.image.title="Nivela" \
      org.opencontainers.image.description="Self-hosted Nivela server and web app for continuous glucose monitoring" \
      org.opencontainers.image.source="https://github.com/DawntDev/Nivela" \
      org.opencontainers.image.licenses="GPL-3.0-or-later"
COPY --from=server /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY --from=server /nivela-back /usr/local/bin/nivela-back
COPY --chmod=755 docker/entrypoint.sh /usr/local/bin/nivela-entrypoint
COPY --from=web /web/dist /app/web
COPY LICENSE.txt /app/LICENSE.txt
WORKDIR /app
ENV NIVELA_ADDR=0.0.0.0:8080 \
    NIVELA_DB_PATH=/data/nivela.db \
    NIVELA_WEB_DIST=/app/web
VOLUME ["/data"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --start-interval=1s \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && head -n1 <&3 | grep -q ' 200 '"]
ENTRYPOINT ["nivela-entrypoint"]

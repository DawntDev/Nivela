#!/usr/bin/env bash
set -euo pipefail

# Cross-compile nivela-core (Rust) into Android arm64-v8a native library + UniFFI Kotlin bindings.
# Outputs:
#   app/Common/src/mobile/jniLibs/arm64-v8a/libnivela_core.so
#   app/Common/src/mobile/java/uniffi/nivela_core/nivela_core.kt

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/30.0.16248370}"

if [[ ! -d "$NDK_DIR" ]]; then
  echo "Android NDK not found at: $NDK_DIR (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

OUT_JNI="$REPO_ROOT/app/Common/src/mobile/jniLibs/arm64-v8a"
OUT_KT="$REPO_ROOT/app/Common/src/mobile/java"
mkdir -p "$OUT_JNI" "$OUT_KT"

docker run --rm \
  -v "$REPO_ROOT/core:/src:ro" \
  -v "$NDK_DIR:/ndk:ro" \
  -v "$OUT_JNI:/out_jni" \
  -v "$OUT_KT:/out_kt" \
  -v nivela-core-cargo-cache:/usr/local/cargo/registry \
  -v nivela-core-target-cache:/work/target \
  rust:1-slim-bookworm bash -euo pipefail -c '
    mkdir -p /work
    cp -a /src/Cargo.toml /src/src /work/
    cd /work
    rustup target add aarch64-linux-android
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang
    export CC_aarch64_linux_android=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang
    export AR_aarch64_linux_android=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
    cargo build --release --target aarch64-linux-android --lib
    cp target/aarch64-linux-android/release/libnivela_core.so /out_jni/libnivela_core.so
    /ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip /out_jni/libnivela_core.so
    cargo run --release --bin uniffi-bindgen -- generate \
      --library target/aarch64-linux-android/release/libnivela_core.so \
      --language kotlin \
      --out-dir /out_kt
    chown -R '"$(id -u):$(id -g)"' /out_jni/libnivela_core.so /out_kt/uniffi
  '

ls -lh "$OUT_JNI/libnivela_core.so" "$OUT_KT/uniffi/nivela_core/nivela_core.kt"

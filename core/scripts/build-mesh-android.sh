#!/usr/bin/env bash
set -euo pipefail

# Compila la parte común de Mesh (core/src/mesh) para la app mesh/android y genera su código Kotlin.
#
#   build-mesh-android.sh            dentro de un contenedor de Docker, que se borra al terminar
#   build-mesh-android.sh --native   con el Rust de este equipo (lo usa GitHub Actions)
#
# Deja todo en mesh/android/build/core, que no se guarda en git:
#   jniLibs/   para teléfonos de 64 y 32 bits, y para el emulador
#   kotlin/    código para llamarla
#   host/      la misma para este equipo, con la que corren las pruebas

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$ROOT/mesh/android/build/core"

if [[ "${1:-}" != "--native" ]]; then
  NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/30.0.16248370}"
  [[ -d "$NDK" ]] || { echo "Android NDK not found at: $NDK (set ANDROID_NDK_HOME)" >&2; exit 1; }
  mkdir -p "$ROOT/mesh/android/build"
  exec docker run --rm --init --user "$(id -u):$(id -g)" \
    -v "$ROOT/core:/repo/core:ro" -v "$ROOT/mesh/android/build:/repo/mesh/android/build" -v "$NDK:/ndk:ro" \
    -e ANDROID_NDK_HOME=/ndk -e CARGO_HOME=/repo/mesh/android/build/cargo \
    rust:1-slim-bookworm bash /repo/core/scripts/build-mesh-android.sh --native
fi

BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_DIR="$ROOT/mesh/android/build/rust"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$BIN/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$BIN/x86_64-linux-android26-clang"
# Android 15 puede usar páginas de memoria de 16 KB
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="$CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS"
export CARGO_PROFILE_RELEASE_LTO=true CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1 CARGO_PROFILE_RELEASE_OPT_LEVEL=s CARGO_PROFILE_RELEASE_STRIP=symbols

cd "$ROOT/core"
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
rm -rf "$OUT"
mkdir -p "$OUT"/{kotlin,host,jniLibs/{arm64-v8a,armeabi-v7a,x86_64}}

cargo build --locked --release --lib --no-default-features --features mesh \
  --target aarch64-linux-android --target armv7-linux-androideabi --target x86_64-linux-android
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a x86_64-linux-android:x86_64; do
  cp "$CARGO_TARGET_DIR/${pair%%:*}/release/libnivela_core.so" "$OUT/jniLibs/${pair##*:}/"
done

cargo build --locked --no-default-features --features mesh,bindgen
cp "$CARGO_TARGET_DIR/debug/libnivela_core.so" "$OUT/host/"
"$CARGO_TARGET_DIR/debug/uniffi-bindgen" generate --library "$OUT/host/libnivela_core.so" --language kotlin --no-format --out-dir "$OUT/kotlin"

ls -lh "$OUT"/jniLibs/*/*.so "$OUT/kotlin/uniffi/nivela_core/nivela_core.kt"

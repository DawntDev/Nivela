#!/usr/bin/env bash
set -euo pipefail

# Compila el firmware dentro de un contenedor de Docker, que se borra al terminar. La primera vez descarga ESP-IDF.
# Deja en build/:
#   nivela-mesh-esp32.bin        el programa solo: es lo que descarga un nodo al actualizarse
#   nivela-mesh-esp32-full.bin   todo lo que necesita una placa nueva, para nivela-esp32.py

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# ESP-IDF tiene que ser 5.5.6 o posterior: con las anteriores, esp-idf-svc 0.54.3 no logra encender el Wi-Fi
IMAGE=espressif/idf-rust:esp32_1.95.0.0@sha256:1f90203f191cc94d7da1acf4da0e0e87aac128165115c1512f30668359f09dc6
mkdir -p "$ROOT/mesh/esp32/build/cargo"
# El contenedor trabaja con el usuario 1000
[[ "$(id -u)" == 1000 ]] || chmod -R a+rwX "$ROOT/mesh/esp32"

docker run --rm --init \
  -v "$ROOT/core:/repo/core:ro" -v "$ROOT/mesh/esp32:/repo/mesh/esp32" \
  -v "$ROOT/mesh/esp32/build/cargo:/home/esp/.cargo/registry" \
  -e MCU=esp32 -e ESP_IDF_VERSION=v5.5.7 \
  -e CARGO_BUILD_TARGET=xtensa-esp32-espidf \
  -e CARGO_TARGET_XTENSA_ESP32_ESPIDF_LINKER=ldproxy \
  -e CARGO_TARGET_XTENSA_ESP32_ESPIDF_RUSTFLAGS="--cfg espidf_time64" \
  -w /repo/mesh/esp32 "$IMAGE" bash -c '
    set -euo pipefail
    source ~/export-esp.sh
    cargo build --release --locked -Z build-std=std,panic_abort
    out=target/xtensa-esp32-espidf/release
    # Con el cargador de ESP-IDF: el que trae espflash no sabe volver a la versión anterior
    image=(espflash save-image --chip esp32 --flash-size 4mb --partition-table partitions.csv --bootloader "$out/bootloader.bin")
    "${image[@]}" "$out/nivela-mesh-esp32" build/nivela-mesh-esp32.bin
    "${image[@]}" --merge --skip-padding "$out/nivela-mesh-esp32" build/nivela-mesh-esp32-full.bin'
ls -lh "$ROOT"/mesh/esp32/build/*.bin

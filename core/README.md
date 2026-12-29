# `core/` — `nivela-core` (Núcleo multi-sensor en Rust + UniFFI)

Librería compartida en **Rust puro** (cero dependencias C / OpenSSL) que concentra los modelos clínicos, el clasificador BLE multi-sensor y los drivers de protocolo/criptografía de los sensores CGM, exportados automáticamente a **Android (Kotlin)** y **iOS (Swift)** mediante **UniFFI**.

## Qué incluye hoy

1. **Modelos y métricas clínicas (`src/model.rs`):**
   - `GlucoseReading`, `ClinicalStats` (TIR, GMI, CV, SD, min/max), `AgpBucket` (percentiles 24 h) y `DailySummary`.
   - `dedup_bucket_15s`, `mgdl_to_mmol`, `direction_from_rate`.
2. **Clasificador BLE multi-sensor (`src/sensors.rs`):**
   - Reconoce todas las familias soportadas por Juggluco: **Libre 2/2+**, **Libre 3/3+**, **Dexcom G7/ONE+**, **AiDEX X / LinX**, **Accu-Chek SmartGuide**, **CareSens Air**, **Sibionics GS1/2/3** y CGM SIG (`0x181f`).
3. **Drivers portados con *golden tests* byte-a-byte contra el C++ de Juggluco (`src/drivers/`):**
   - **`accu_chek.rs` (Accu-Chek SmartGuide):** `ShortFloat` IEEE-11073, decodificador de mediciones `0x0D 0x43`, frames de error `0x0E 0xC3`, centinela de baja `<40` (`0x0F 0xE3`), `accuAskValues` y `accuSetStartTime`.
   - **`aidex_x.rs` (AiDEX X / LinX):** `crc8_maxim`, `crc16_ccitt_false`, `crc32_normal`, derivación MD5 de IV (`mkAidexXiv`) y llave inicial (`aidexXaskKey`), cifrado/descifrado **AES-128-CFB128** puro en Rust, decodificador de frames `CurrentGlucose` / `Op 101` / `HistoryGlucose`, **y decodificador pasivo de anuncios BLE Nordic `0x0059`** (extrae las últimas 3 lecturas con validación CRC-32 sin abrir GATT).
   - **`sibionics3.rs` (Sibionics GS3 V3):** transporte AES-128-OFB por paquete, verificación de *checksum* cero, generadores `auth_plain` / `query_plain` / `history_plain` y decodificador de registros de glucosa + reloj del sensor.
   - **`dexcom.rs` (Dexcom G7 / ONE+):** decodificador del paquete `glucoseinput` de 19 bytes (glucosa 12-bit, predicción 10-bit, tendencia, índice cada 5 min y validación de calentamiento).

## Compilar, correr *golden tests* y generar bindings Kotlin / Swift

```bash
docker build --progress=plain ./core
```
O localmente con Rust:
```bash
cd core
cargo test --release
cargo build --release
cargo run --release --bin uniffi-bindgen -- generate \
  --library target/release/libnivela_core.so --language kotlin --out-dir bindings/kotlin
cargo run --release --bin uniffi-bindgen -- generate \
  --library target/release/libnivela_core.so --language swift --out-dir bindings/swift
```

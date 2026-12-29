# `core/` — `nivela-core` (Núcleo multi-sensor completo en Rust + UniFFI)

Librería compartida en **Rust puro** (cero dependencias OpenSSL) con modelos clínicos, clasificador BLE multi-sensor y los **8 drivers de sensores CGM de Juggluco portados con *golden tests*** y exportados automáticamente a **Android (Kotlin)** y **iOS (Swift)** vía **UniFFI**.

## Drivers y módulos incluidos

| Módulo | Sensor / Función | Implementación |
|---|---|---|
| `model.rs` | Modelos, TIR, GMI, CV, AGP 24 h, resúmenes diarios, bucket 15 s | 100 % Rust puro |
| `sensors.rs` | Clasificador BLE multi-sensor (8 familias CGM) | 100 % Rust puro |
| `embedded_server.rs` | **Servidor HTTP embebido** para usar Nivela sin homelab (`/health`, `/api/nivela/overview`, `/api/nivela/entries`, `/api/nivela/export.csv`, `/sgv.json`, `/api/v1/entries/sgv.json`, HTML en vivo en `/`, `api-secret` opcional y CORS) | 100 % Rust puro (`std::net`) |
| `drivers/accu_chek.rs` | **Accu-Chek SmartGuide** (`ShortFloat`, mediciones, errores, baja `<40`, comandos) | 100 % Rust puro |
| `drivers/aidex_x.rs` | **AiDEX X / LinX** (CRC8/16/32, derivación MD5 128-bit, AES-128-CFB128, Op 101 y anuncios pasivos Nordic `0x0059`) | 100 % Rust puro |
| `drivers/sibionics3.rs` | **Sibionics GS3 V3** (AES-128-OFB por paquete, auth, historial y registros) | 100 % Rust puro |
| `drivers/sibionics.rs` | **Sibionics GS1 / GS2** (RC4, framing, comandos de índice/reloj y registros) | 100 % Rust puro |
| `drivers/dexcom.rs` | **Dexcom G7 / ONE+** (`glucoseinput` 19 bytes + ZKP Schnorr P-256 EC-JPAKE) | 100 % Rust puro |
| `drivers/libre2.rs` | **FreeStyle Libre 2 / 2+ (EU & US14Day)** (cifrado NFC 344 B, BLE 46 B, `state_crc`, payloads de activación y *streaming*) | 100 % Rust puro |
| `drivers/libre3.rs` | **FreeStyle Libre 3 / 3+ & Lingo** (`oneminute` + 51 B `lingo_realtime` con 10 capturas reales + FFI `--features libre3-whitebox-ffi` para tablas C *white-box*) | Rust puro + FFI C opcional |
| `drivers/caresens_air.rs` | **CareSens Air** (paquetes ADC 30 muestras + temperatura y mapeo de historial) | 100 % Rust puro |

## Compilar, correr *golden tests* y generar bindings Kotlin / Swift

```bash
docker build --progress=plain ./core
```

Para compilar `libnivela_core.so` (`arm64-v8a`) y regenerar `nivela_core.kt` directo en `app/Common/src/mobile/`:

```bash
./core/scripts/build-android.sh
```

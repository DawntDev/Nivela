# `core/` — `nivela-core` (Núcleo multi-sensor completo en Rust + UniFFI)

Librería compartida en **Rust puro** (cero dependencias OpenSSL) con modelos clínicos, clasificador BLE multi-sensor y **13 familias de drivers de sensores CGM** (8 de Juggluco + 5 más) con *golden tests* y bindings automáticos a **Android (Kotlin)** y **iOS (Swift)** vía **UniFFI**.

## Drivers y módulos incluidos

| Módulo | Sensor / Función | Implementación |
|---|---|---|
| `model.rs` | Modelos, TIR, GMI, CV, AGP 24 h, resúmenes diarios, bucket 15 s | 100 % Rust puro |
| `sensors.rs` | Clasificador BLE multi-sensor (**13 familias CGM**) | 100 % Rust puro |
| `embedded_server.rs` | **Servidor HTTP embebido** para usar Nivela sin homelab (`/health`, `/api/nivela/overview`, `/api/nivela/entries`, `/api/nivela/export.csv`, rutas de Nightscout de solo lectura en `embedded_server/nightscout.rs` (`/sgv.json`, `/pebble`, `/api/v1`, `/api/v2/properties`, `/api/v3`), HTML en vivo en `/`, `api-secret` opcional y CORS) | 100 % Rust puro (`std::net`) |
| `glucose/` | **Lo que la app y los dos servidores calculan igual**: predicción (`forecast/engine.rs` y, con el historial, `forecast/personal.rs`), calibración de lo que leen los nodos, el ajuste que comparten y las respuestas con formato de Nightscout (`nightscout.rs`, también el archivo que exporta la app). Es un paquete aparte, sin red ni UniFFI | 100 % Rust puro |
| `report/` | **El reporte de glucosa**: cifras, patrones, frases y páginas, en PDF, SVG o texto. La app lo usa por UniFFI (`src/report.rs`) y la web por WebAssembly (`report/src/web.rs`), así que se edita una sola vez. Los nodos Mesh no lo llevan | 100 % Rust puro |
| `clarity.rs`, `clarity/` | **Subida a Dexcom Clarity**: inicio de sesión, certificado del teléfono, firma y cifrado de cada envío, y qué falta por mandar. Las claves de Dexcom no están aquí: van en el APK si al compilar existe `app/phone/src/mobile/assets/clarity.mat` (fuera de git), y si no, las importa la persona. `golden.json` compara la salida con la del C++ original, hecha con claves inventadas | 100 % Rust puro; la red y el TLS los pone la app (`ClarityPlatform`) |
| `store.rs`, `trial.rs` | **Lecturas en SQLite** (sin calibrar, con las calibraciones aparte) y **modo sombra** del motor nuevo: compara lo que lee y contesta con el de Juggluco. Solo en la app (`store`) | `rusqlite` con SQLite incluido |
| `mesh/` | Lo común a los nodos Mesh de computadora y de Android: lectura del anuncio, hora, cola, entrega y mensajes al servidor (`--features mesh`) | 100 % Rust puro |
| `drivers/accu_chek.rs` | **Accu-Chek SmartGuide** (`ShortFloat`, mediciones, errores, baja `<40`, comandos) | 100 % Rust puro |
| `drivers/aidex_x.rs` | **AiDEX X / LinX** (CRC8/16/32, derivación MD5 128-bit, AES-128-CFB128, Op 101 y anuncios pasivos Nordic `0x0059`) | 100 % Rust puro |
| `drivers/aidex_session.rs` | **La conversación con un AiDEX X**: qué contestar a cada mensaje y qué lecturas trae, del emparejado al historial. No usa Bluetooth: quien la llama le pasa los mensajes | 100 % Rust puro |
| `drivers/sibionics3.rs` | **Sibionics GS3 V3** (AES-128-OFB por paquete, auth, historial y registros) | 100 % Rust puro |
| `drivers/sibionics.rs` | **Sibionics GS1 / GS2** (RC4, framing, comandos de índice/reloj y registros) | 100 % Rust puro |
| `drivers/dexcom.rs` | **Dexcom G7 / ONE+** (`glucoseinput` 19 bytes + ZKP Schnorr P-256 EC-JPAKE) | 100 % Rust puro |
| `drivers/libre2.rs` | **FreeStyle Libre 2 / 2+ (EU & US14Day)** (cifrado NFC 344 B, BLE 46 B, `state_crc`, payloads de activación y *streaming*) | 100 % Rust puro |
| `drivers/libre3.rs` | **FreeStyle Libre 3 / 3+ & Lingo** (`oneminute` + 51 B `lingo_realtime` con 10 capturas reales + FFI C opcional `--features libre3-whitebox-ffi` para tablas *white-box*) | Rust puro + FFI C opcional |
| `drivers/caresens_air.rs` | **CareSens Air** (paquetes ADC 30 muestras + temperatura y mapeo de historial) | 100 % Rust puro |
| `drivers/ican.rs` | **Sinocare iCan i3 / i6 / i7** (AES-128-ECB/CBC-PKCS7 verificado con FIPS 197, IV de reto y notificaciones de 19 B) | 100 % Rust puro |
| `drivers/anytime.rs` | **Yuwell Anytime CT2 / CT3 / CT4 / CT5** (checksum 8-bit, registros crudos `0x07`/`0x08` y computados `0x0C`) | 100 % Rust puro |
| `drivers/medtrum.rs` | **Medtrum TouchCare Nano / EasySense** (CRC8, Park-Miller + S-box, PDUs ATT, `0x4781` advert y registros `CGM_DATA`/`0x41`) | 100 % Rust puro |
| `drivers/ottai.rs` | **Ottai M8 / X1 (SyAi)** (framing BLE de 8/9 B, runtime mixed-endian, gate de validez y ticks AVERAGE) | 100 % Rust puro |
| `drivers/glutec_mq.rs` | **Glutec MQ RGMS-30 / V3** (Nordic UART `[5A A5]`, CRC16-Modbus Protocol01/02 y registros BG de 6 B) | 100 % Rust puro |

## Compilar, correr *golden tests* y generar bindings Kotlin / Swift

```bash
docker build --progress=plain ./core
```

Para compilar `libnivela_core.so` (`arm64-v8a` y `armeabi-v7a`) y regenerar `nivela_core.kt` directo en `app/phone/src/mobile/`:

```bash
./core/scripts/build-android.sh
```

Gradle compila además una copia para la computadora (`core/scripts/build-host.sh`) con la que corren las pruebas de la app. Necesita Docker.

La web necesita el reporte y las alarmas en WebAssembly (`web/src/report.wasm.gz` y `web/src/alarms.wasm`, no están en git). Antes de `pnpm dev` o `pnpm build`, y cada vez que cambie `core/report` o `core/glucose`:

```bash
./core/scripts/build-web.sh
```

La imagen del servidor ya lo compila sola.

Para la app de los nodos Mesh (`mesh/android`), que lleva solo su parte:

```bash
./core/scripts/build-mesh-android.sh
```

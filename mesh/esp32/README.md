# Nodos Mesh de bajo costo en ESP32 (`esp-rs`)

Diseño y referencia técnica para desplegar nodos dedicados por habitación (~$5–$7 USD c/u) que escanean BLE de forma pasiva y reenvían RSSI / lecturas al servidor central `back/` (o a un *hub* `nivela-mesh` local en LAN).

---

## 1. Hardware recomendado

| Placa | Chip | Wi-Fi + BLE | Ventaja | Costo aprox. |
|---|---|---|---|---|
| **ESP32-C3 SuperMini** | RISC-V 160 MHz | Wi-Fi 4 + BLE 5.0 | Ultra compacto, USB-C directo, bajo consumo (~40 mA escaneando) | ~$3–$5 USD |
| **ESP32-S3 SuperMini / DevKit** | Xtensa LX7 dual-core | Wi-Fi 4 + BLE 5.0 | Más RAM (512 KB SRAM + PSRAM opcional) — ideal si luego corre drivers GATT + cripto de `nivela-core` | ~$5–$8 USD |
| **M5Stack ATOM Lite** | ESP32-PICO | Wi-Fi + BLE 4.2 | Carcasa lista para enchufar en pared + LED RGB de estado | ~$9 USD |

> **Recomendación para Nivela:** **ESP32-S3** si quieres que en Fase 4 puedan tomar *leader handoff* GATT con `nivela-core`; **ESP32-C3** si solo harán escucha pasiva de RSSI + presencia por habitación.

---

## 2. Stack en Rust (`esp-rs`)

- **Toolchain:** `espup` + `cargo-espflash` (`riscv32imc-esp-espidf` para C3, `xtensa-esp32s3-espidf` para S3).
- **Crates:**
  - `esp-idf-svc` — Wi-Fi STA, cliente HTTP/HTTPS (`EspHttpConnection`), NVS para credenciales.
  - `esp32-nimble` — pila BLE NimBLE (mucho más ligera en RAM que Bluedroid: ~60 KB vs ~180 KB), escaneo pasivo con `BLEDevice::take().get_scan()` en modo `active_scan(false)`.
  - `serde` + `serde_json` — serialización del mismo contrato HTTP de `back/MESH_API.md`.

---

## 3. Flujo de firmware (100% compatible con `back/` hoy)

1. Conecta a Wi-Fi de casa (2.4 GHz).
2. Inicia escaneo **pasivo** NimBLE (`active_scan(false)`, ventana 100 ms / intervalo 200 ms) filtrando los mismos UUIDs y prefijos de `core/src/sensors.rs` (`0x181f`, `0xfde3`, `0xfebc`, `0xff30`, `c4de9a20-...`, `089810cc-...`).
3. Cada **15 segundos** hace `POST /api/nivela/mesh/heartbeat` hacia `nivela-back` (o hacia un hub `nivela-mesh --relay-addr 0.0.0.0:17585` en HTTP plano dentro de la LAN para ahorrar RAM de TLS en el ESP32-C3; en ese caso la cabecera `api-secret` lleva la clave del relay, `--relay-key`, en vez del token):

```json
{
  "nodeId": "esp32-recamara",
  "name": "ESP32 Recámara",
  "room": "Recámara",
  "platform": "esp32-c3-nimble",
  "capabilities": "passive",
  "uptimeSecs": 3600,
  "version": "0.1.0",
  "sightings": [
    {
      "sensorId": "x22000DEMO1",
      "sensorType": "aidex-x",
      "mac": "AA:BB:CC:11:22:33",
      "name": "AiDEX X-22000DEMO1",
      "rssi": -56,
      "connected": false
    }
  ]
}
```

4. **Por qué funciona el puente HTTP LAN → HTTPS:**
   - Si el ESP32-C3 apunta al *hub* `nivela-mesh --relay-addr 0.0.0.0:17585` (o directo a `http://<ip-del-servidor>:8088` dentro de la LAN), evita negociar TLS en microcontrolador y aun así participa en la topología, selección óptima y métricas de `GET /api/nivela/mesh/topology`.
5. **LED de estado sugerido:**
   - Azul tenue: conectado a Wi-Fi, escuchando pasivamente.
   - Verde breve: avistamiento de sensor CGM reportado al coordinador.
   - Ámbar/rojo: sin Wi-Fi o sin alcanzar el servidor.

---

## 4. Evolución en Fase 4 (`nivela-core`)

Cuando portemos los drivers BLE de cada sensor a `core/` (`nivela-core` compilable en `no_std` / `alloc`), un **ESP32-S3** podrá cambiar `"capabilities": "passive,gatt"` y participar en el protocolo de *leader handoff* (`POST /api/nivela/mesh/lease/acquire`) para conectarse directamente al sensor cuando estés en esa habitación y soltar la conexión automáticamente al pasar a otra.

# `mesh/` — Nodos Mesh domésticos de Nivela

Agente ligero en **Rust puro** (sin dependencias C de `libdbus` ni OpenSSL) para convertir cualquier **laptop Linux, mini-PC o Raspberry Pi** en un nodo de cobertura BLE y *relay* por Wi-Fi/LAN hacia `back/`.

## Qué hace hoy

1. **Escucha pasiva BLE multi-sensor (`ble_bluez.rs` + `sensors.rs`):**
   - Habla directamente con **BlueZ** por D-Bus del sistema (`zbus`, `Transport = "le"`, `DuplicateData = true`).
   - **Nunca llama `Connect()` ni compite por GATT** con tu celular u otros nodos.
   - Reconoce automáticamente anuncios de **todos los CGM soportados por Juggluco**:
     - FreeStyle Libre 2 / 2+ (`0xfde3`, `ABBOTT*`)
     - FreeStyle Libre 3 / 3+ (`089810cc-...`, `0898203a-...`)
     - Dexcom G7 / ONE+ / G6 (`0xfebc`, `DXCM*`, `DX0*`)
     - AiDEX X / LinX (`0x181f`, `AiDEX*`, `LinX*`)
     - Accu-Chek SmartGuide (`0x181f`, `AC-*`)
     - CareSens Air (`c4de9a20-...`, `CSAir *`)
     - Sibionics GS1 / GS2 / GS3 (`0xff30`, `SIB*`, `GS1*`–`GS3*`)
     - Cualquier sensor CGM SIG (`0x181f`) o serial/MAC añadido con `--watch-sensor`.
2. **Relay por Wi-Fi/LAN con *spool* offline y deduplicación (`spool.rs` + `relay.rs`):**
   - Reporta avistamientos BLE y RSSI en vivo a `POST /api/nivela/mesh/heartbeat`.
   - Opcionalmente abre un *hub* HTTP local (`--relay-addr 0.0.0.0:17585`) para recibir lecturas de ESP32 u otros dispositivos en LAN, deduplicarlas por `(sensorId, bucket_15s)`, guardarlas en disco si se cae el Wi-Fi (`--spool-path`) y vaciarlas automáticamente a `nivela-back` cuando vuelve la red.
3. **Coordinación de relevo (*Leader Handoff* GATT — `handoff.rs`):**
   - Recibe directivas `leader` / `passive` del coordinador central (`back/src/mesh.rs`) basadas en RSSI suavizado (EMA), histéresis de **+8 dB** y permanencia mínima de **45 s**.
   - Adquiere/renueva *leases* exclusivos (`POST /api/nivela/mesh/lease/acquire`) y los libera limpiamente al cambiar de habitación o apagar el nodo (`lease/release`), garantizando **un solo nodo activo en GATT por sensor**.

---

## Uso rápido

### 1. Probar escaneo BLE pasivo en tu laptop (sin subir nada)
```bash
nivela-mesh --scan-only --watch-sensor x22222PKYVE
# Modo diagnóstico para ver TODOS los anuncios BLE cercanos:
nivela-mesh --scan-only --log-all-ble
```

### 2. Conectar como nodo Mesh al homelab (`120 lab`)
```bash
nivela-mesh \
  --server https://nivela.dawnt-lab.dev \
  --secret "<TU_API_SECRET>" \
  --node-id laptop-oficina \
  --name "Laptop Oficina" \
  --room "Oficina" \
  --watch-sensor x22222PKYVE \
  --relay-addr 0.0.0.0:17585 \
  --spool-path ~/.local/share/nivela-mesh/spool.jsonl
```

### 3. Correr en Docker con acceso pasivo al BlueZ del host
```bash
docker build -t nivela-mesh:latest ./mesh
docker run --rm --net=host \
  -v /run/dbus/system_bus_socket:/run/dbus/system_bus_socket \
  -e NIVELA_SERVER=https://nivela.dawnt-lab.dev \
  -e NIVELA_API_SECRET="<TU_API_SECRET>" \
  -e NIVELA_ROOM="Oficina" \
  nivela-mesh:latest
```

### 4. Instalar como servicio `systemd` en Raspberry Pi / Linux
1. Copia el binario a `/usr/local/bin/nivela-mesh` y `mesh/nivela-mesh.service` a `/etc/systemd/system/`.
2. Crea `/etc/nivela-mesh.env` con `NIVELA_SERVER`, `NIVELA_API_SECRET`, `NIVELA_ROOM`, `NIVELA_SPOOL_PATH`.
3. Activa el servicio:
   ```bash
   sudo systemctl daemon-reload
   sudo systemctl enable --now nivela-mesh
   ```

---

## Nodos dedicados de bajo costo en ESP32 (`esp-rs`)

Consulta [esp32/README.md](esp32/README.md) para el diseño, lista de materiales (~$5–$7 USD por habitación) y arquitectura del firmware en **Rust (`esp-rs`)** usando `esp-idf-svc` + `esp32-nimble`.

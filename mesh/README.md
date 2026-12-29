# `mesh/` — Nodos Mesh domésticos de Nivela (nativos, sin Docker)

Agente ligero en **Rust** + app servicio en **Android** para convertir cualquier **PC Windows, laptop Linux, Mac, Raspberry Pi o teléfono Android viejo** en un nodo Mesh silencioso en segundo plano (sin Docker, ~5–10 MB de RAM).

## Qué hace cada nodo

1. **Escucha pasiva BLE multi-sensor (`sensors.rs` / `SensorClassifier.kt`):**
   - **Linux / Raspberry Pi:** BlueZ vía D-Bus en Rust puro (`zbus`, `Transport=le`, `DuplicateData=true`, cero `libdbus`).
   - **Windows 10/11:** WinRT BLE nativo (`btleplug`, sin drivers extra).
   - **macOS:** CoreBluetooth nativo (`btleplug`).
   - **Android:** Foreground Service nativo con `BluetoothLeScanner` (`mesh/android/`).
   - **Nunca abre conexión GATT** en modo pasivo — cero interferencia con tu teléfono principal.
   - Reconoce automáticamente todos los CGM soportados por Juggluco: **Libre 2/2+**, **Libre 3/3+**, **Dexcom**, **AiDEX X / LinX**, **Accu-Chek SmartGuide**, **CareSens Air**, **Sibionics GS1/2/3**, CGM SIG (`0x181f`) y seriales extra (`--watch-sensor`).
2. **Relay por Wi-Fi/LAN con *spool* offline y deduplicación (`spool.rs` + `relay.rs`):**
   - Reporta avistamientos y RSSI en vivo a `POST /api/nivela/mesh/heartbeat`.
   - Opcionalmente levanta un *hub* HTTP local (`--relay-addr 0.0.0.0:17585`) con buffer offline en disco (`--spool-path`) y deduplicación por `(sensorId, bucket_15s)`.
3. **Coordinación de relevo (*Leader Handoff* GATT — `handoff.rs`):**
   - Sigue las directivas `leader` / `passive` de `nivela-back` (EMA RSSI, histéresis +8 dB, *dwell* 45 s) y garantiza un solo nodo activo en GATT por sensor.

---

## Instalación nativa como servicio (sin Docker)

Los binarios y el APK se compilan automáticamente en **GitHub Actions** (`.github/workflows/mesh-release.yml`) y quedan disponibles en **GitHub Releases**:
- `nivela-mesh-windows-x86_64.exe`
- `nivela-mesh-linux-x86_64` (PC / laptop Linux)
- `nivela-mesh-linux-aarch64` (Raspberry Pi 3/4/5/Zero 2 W 64-bit)
- `nivela-mesh-macos-arm64`
- `nivela-mesh-android.apk` (servicio ligero en segundo plano para Android 8+)

### Linux / Raspberry Pi (`systemd`)
```bash
sudo bash mesh/scripts/install-linux.sh \
  --server https://nivela.example.com \
  --secret "<TU_API_SECRET>" \
  --room "Oficina" \
  --watch-sensor x22000DEMO1
```
*(Si ya tienes un binario compilado localmente, añade `--binary ./nivela-mesh`.)*

### Windows 10 / 11 (servicio oculto sin ventana de consola)
Genera un código de **Nodo Mesh** en la web de Nivela (*Configuración → Conectar teléfono o nodo → Nodo Mesh*) y corre en PowerShell:
```powershell
.\mesh\scripts\install-windows.ps1 `
  -Server "https://nivela.example.com" `
  -Code "CODIGO6"
```
*(También acepta `-Token "niv_dev_..."` si ya canjeaste el token. El secreto maestro de administrador no es aceptado por los endpoints Mesh.)*

### macOS (`LaunchAgent`)
```bash
bash mesh/scripts/install-macos.sh \
  --server https://nivela.example.com \
  --secret "<TU_API_SECRET>" \
  --room "Estudio"
```

### Android (teléfonos viejos enchufados por habitación)
1. Instala `nivela-mesh-android.apk` (desde GitHub Releases o compilando `mesh/android/`).
2. Abre **Nivela Mesh**, pega tu servidor (`https://nivela.example.com`), `API Secret` y nombre del cuarto.
3. Toca **Iniciar servicio Mesh** y otorga permisos de Bluetooth/Notificaciones. Arranca solo tras reiniciar el teléfono.

### ESP32-C3 / ESP32-S3 (`esp-rs`)
Consulta [esp32/README.md](esp32/README.md) para nodos dedicados de ~$5 USD por habitación.

---

## Modo prueba rápida / diagnóstico (sin instalar servicio)
```bash
nivela-mesh --scan-only --watch-sensor x22000DEMO1
nivela-mesh --scan-only --log-all-ble
```

*(Opcional: también existe [Dockerfile](Dockerfile) si en algún servidor Linux prefieres correrlo en contenedor).*

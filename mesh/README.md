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

## Permisos para gestionar nodos

Agregar, revocar o quitar nodos requiere permisos de administrador.

- **En la app** no se escribe ninguna clave: cuenta el token propio del teléfono. En la web, entra a *Conectar teléfono o nodo*, elige *Teléfono*, marca **Permisos de administrador** y escanea el QR desde *Hogar → Nodos Mesh*. Un teléfono que ya estaba vinculado necesita escanear un QR nuevo. El token anterior sigue activo hasta que lo revoques en la web.
- **En la web** se escribe el token del servidor: el valor de `NIVELA_API_SECRET` en el archivo `.env` con el que se inició `back/`.
- Si el servidor es el propio teléfono (*Hogar → Servidor en este teléfono*), ese teléfono ya es administrador.
- Los permisos se quitan revocando el teléfono en la web. No hace falta cambiar `NIVELA_API_SECRET`.
- Un token de teléfono no sirve para conectar un nodo. Cada nodo recibe el suyo (`niv_dev_…`) al canjear su código.

---

## Instalación nativa como servicio (sin Docker)

Los binarios y el APK se compilan automáticamente en **GitHub Actions** (`.github/workflows/mesh-release.yml`) y quedan disponibles en **GitHub Releases**:
- `nivela-mesh-windows-x86_64.exe`
- `nivela-mesh-linux-x86_64` (PC / laptop Linux)
- `nivela-mesh-linux-aarch64` (Raspberry Pi 3/4/5/Zero 2 W 64-bit)
- `nivela-mesh-macos-arm64`
- `nivela-mesh-android.apk` (servicio ligero en segundo plano para Android 8+)

Cada nodo usa su propio token. Primero, un administrador genera un código de **Nodo Mesh** (6 caracteres, un solo uso, 5 minutos) desde la web o desde la app en *Hogar → Agregar / gestionar nodos Mesh*. Las dos muestran también el comando ya listo para copiar. El nombre y la habitación se heredan de ahí.

### Linux / Raspberry Pi (`systemd`)
```bash
sudo bash mesh/scripts/install-linux.sh \
  --server https://nivela.example.com \
  --code "CODIGO6" \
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
  --code "CODIGO6"
```

### Mini CLI `nivela` (Windows, Linux y macOS)

Al instalar cualquier nodo Mesh se instala automáticamente el comando `nivela`:

```bash
nivela status      # Muestra si corre y cuándo llegó el último pulso al servidor (y qué sensor ve)
nivela log -f      # Ver los logs del nodo en vivo (o `nivela log -n 50`)
nivela restart     # Reinicia el nodo (`start` / `stop` también disponibles)
nivela update      # Descarga el último binario y CLI conservando tu token y habitación
nivela deactivate  # Detiene el nodo y borra servicio, binarios, logs y PATH sin dejar rastro
```

### Android (teléfonos viejos enchufados por habitación)
1. Instala `nivela-mesh-android.apk` (desde GitHub Releases o compilando `mesh/android/`).
2. Escanea con la cámara el QR de **Nodo Mesh** y confirma el servidor, o abre **Nivela Mesh**, escribe la dirección y el código de 6 caracteres y toca **Canjear código Mesh**.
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

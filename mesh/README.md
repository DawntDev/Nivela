# `mesh/` — Nodos Mesh domésticos de Nivela (nativos, sin Docker)

Agente ligero en **Rust** + app servicio en **Android** para convertir cualquier **PC Windows, laptop Linux, Mac, Raspberry Pi o teléfono Android viejo** en un nodo Mesh silencioso en segundo plano (sin Docker, ~5–10 MB de RAM).

## Qué hace cada nodo

Reconocer el sensor, leer su glucosa, guardar la cola y preparar los mensajes al servidor está escrito una sola vez, en [`core/src/mesh`](../core/src/mesh). Lo usan las computadoras (`mesh/src`) y Android (`mesh/android`). Cada sistema pone solo la escucha Bluetooth, los permisos y el segundo plano.

1. **Escucha pasiva BLE multi-sensor (`core/src/sensors.rs`):**
   - **Linux / Raspberry Pi:** BlueZ vía D-Bus en Rust puro (`zbus`, `Transport=le`, `DuplicateData=true`, cero `libdbus`).
   - **Windows 10/11:** WinRT BLE nativo (`btleplug`, sin drivers extra).
   - **macOS:** CoreBluetooth nativo (`btleplug`).
   - **Android:** Foreground Service nativo con `BluetoothLeScanner` (`mesh/android/`).
   - **Nunca abre conexión GATT** en modo pasivo — cero interferencia con tu teléfono principal.
   - Reconoce automáticamente todos los CGM soportados por Juggluco: **Libre 2/2+**, **Libre 3/3+**, **Dexcom**, **AiDEX X / LinX**, **Accu-Chek SmartGuide**, **CareSens Air**, **Sibionics GS1/2/3**, CGM SIG (`0x181f`) y seriales extra (`--watch-sensor`).
2. **Relay por Wi-Fi/LAN con *spool* offline y deduplicación (`core/src/mesh/spool.rs` + `relay.rs`):**
   - Reporta avistamientos y RSSI en vivo a `POST /api/nivela/mesh/heartbeat`.
   - Si el servidor rechaza una lectura tres veces mientras acepta otras, el nodo la aparta en `<cola>.rejected.jsonl` y sigue con las demás.
   - Opcionalmente levanta un *hub* HTTP local (`--relay-addr 0.0.0.0:17585 --relay-key CLAVE`) con buffer offline en disco (`--spool-path`) y deduplicación por `(sensorId, bucket_15s)`. Ver [Relay para otros dispositivos](#relay-para-otros-dispositivos).
3. **Glucosa sin conectarse al sensor (`core/src/mesh/aidex.rs`):**
   - Los AiDEX X / LinX publican su valor en el anuncio Bluetooth. El nodo lo lee sin conectarse y lo manda al servidor.
   - Cada anuncio trae la lectura actual y las dos anteriores (una por minuto). El nodo no puede pedir nada más antiguo: si ninguno oyó el sensor durante un rato, la Mesh no recupera ese hueco. Solo lo llena el teléfono, al leer el historial del sensor.
   - Lo que el nodo sí oyó y no pudo entregar queda en su cola, hasta 10 000 lecturas (5 000 en Android), y se manda al volver la conexión.
   - No se usan los valores de la primera hora del sensor, porque todavía se está asentando.
   - Si el teléfono y un nodo leen el mismo minuto, el servidor conserva el valor del teléfono.
   - En Linux hace falta el permiso `CAP_NET_RAW` para no perder lecturas. El servicio instalado ya lo tiene porque corre como root.
4. **Coordinación de relevo (*Leader Handoff* GATT — `handoff.rs`), experimental y apagada:**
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
- `nivela-mesh-macos-arm64` (Apple Silicon)
- `nivela-mesh-macos-x86_64` (Mac con Intel, desde la v0.2.1)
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
nivela status      # Último pulso, sensor que ve, PID y consumo de CPU, RAM y red del nodo
nivela log -f      # Ver los logs del nodo en vivo (o `nivela log -n 50`)
nivela restart     # Reinicia el nodo (`start` / `stop` también disponibles)
nivela update      # Instala la última versión y conserva tu configuración
nivela deactivate  # Detiene el nodo y borra su configuración e inicio automático (en Windows queda el .exe)
```

En `nivela status`, la CPU se mide sobre un núcleo: 100 % es un núcleo completo. La red es lo que el nodo intercambia con el servidor, sin contar el cifrado. El nodo apunta los tres datos con cada pulso (12 segundos).

### Actualizar un nodo

La web (*Configuración → Conectar teléfono o nodo → Nodo Mesh*) y la app (*Hogar → Agregar / gestionar nodos Mesh*) muestran la versión de cada nodo y un botón **Actualizar**. También puedes ejecutar `nivela update` en el propio equipo.

- El botón aparece en los nodos de Windows, Linux y macOS instalados con estos scripts, a partir de la v0.2.1. Para pasar de una versión anterior a la v0.2.1, ejecuta `nivela update` una vez en ese equipo.
- El servidor solo avisa al nodo. El nodo descarga la versión publicada en GitHub y comprueba su suma SHA-256 antes de cambiar nada. Si la descarga falla, sigue con la que tenía. Si la versión nueva no arranca, `nivela update` lo dice.
- Si falla, la web y la app lo dicen con un texto, pero el punto del nodo no cambia de color. El texto se quita cuando el nodo vuelve con otra versión, o en una hora.
- Los nodos Android muestran su versión, pero se actualizan instalando el APK nuevo.

### Relay para otros dispositivos

Un nodo puede recibir datos de otros dispositivos de tu red, por ejemplo un ESP32, y pasarlos al servidor. Está apagado de fábrica y necesita una clave de al menos 12 caracteres:

```bash
sudo bash mesh/scripts/install-linux.sh --server https://nivela.example.com --code "CODIGO6" \
  --relay-addr 0.0.0.0:17585
```

Si no indicas `--relay-key`, el instalador crea una y la muestra al terminar. Los dispositivos la mandan en la cabecera `api-secret` o como `Authorization: Bearer`. Si ya usabas el relay sin clave, al actualizar se crea una y tendrás que ponerla en esos dispositivos.

### Android (teléfonos viejos enchufados por habitación)
1. Instala `nivela-mesh-android.apk` (desde GitHub Releases o [compilándolo](#compilar-la-app-de-android)).
2. Escanea con la cámara el QR de **Nodo Mesh** y confirma el servidor, o abre **Nivela Mesh**, escribe la dirección y el código de 6 caracteres y toca **Canjear código Mesh**.
3. Toca **Iniciar servicio Mesh** y otorga permisos de Bluetooth/Notificaciones. Arranca solo tras reiniciar el teléfono o actualizar la app.
4. Déjalo enchufado: sigue escaneando con la pantalla apagada, y eso gasta batería.

Para actualizar, descarga el APK nuevo de GitHub Releases. Si Android no deja instalarlo encima, desinstala el anterior y vincula el nodo otra vez.

Desde la versión siguiente a la 0.2.6 la app se llama `com.dawnt.nivela.mesh` por dentro y Android la instala aparte. Desinstala la vieja, o el teléfono tendrá dos nodos a la vez, y vincula la nueva.

### ESP32
Consulta [esp32/README.md](esp32/README.md) para preparar una placa como nodo.

---

## Modo prueba rápida / diagnóstico (sin instalar servicio)
```bash
nivela-mesh --scan-only --watch-sensor x22000DEMO1
nivela-mesh --scan-only --log-all-ble
```

---

## Compilar la app de Android

Primero se compila la parte en Rust. Hace falta Docker y el NDK de Android:

```bash
bash core/scripts/build-mesh-android.sh
cd mesh/android && gradle testReleaseUnitTest assembleRelease
```

Repite el primer comando cada vez que cambies algo en `core/`. Sirve para teléfonos de 64 y de 32 bits.

---

## Publicar una versión

1. Cambia la versión en `mesh/Cargo.toml` y en `mesh/android/app/build.gradle.kts` (sube también `versionCode`).
2. Sube la etiqueta `mesh-vX.Y.Z`.

La versión solo se publica si el commit ya está en `master` y pasan las comprobaciones de seguridad:

- `mesh_audit.py` busca direcciones nuevas, programas que se ejecutan, dependencias que no vienen de crates.io, texto invisible y órdenes dirigidas a asistentes de IA.
- `mesh_network.py` arranca el nodo en Linux y Windows y falla si se conecta a algo que no sea su servidor.

Las PR pasan la misma revisión con las reglas de `master`. No sustituye leer los cambios antes de aceptarlos.

Opcional: para que cada APK se pueda instalar encima del anterior, guarda una clave de firma en los secretos del repositorio en GitHub (`MESH_KEYSTORE_BASE64`, `MESH_KEYSTORE_PASSWORD` y `MESH_KEY_ALIAS`). Sin ella, cada versión sale con una firma temporal distinta.

*(Opcional: también existe [Dockerfile](Dockerfile) si en algún servidor Linux prefieres correrlo en contenedor. Se construye desde la raíz del repositorio: `docker build -f mesh/Dockerfile -t nivela-mesh .`).*

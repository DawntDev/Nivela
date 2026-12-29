# Nivela — Plan de Arquitectura y TODO

> Monorepo multi-sensor para monitoreo continuo de glucosa basado en **Juggluco** (`GPLv3`), conservando toda la gama de sensores compatibles (FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air, etc.).

---

## 1. Stack objetivo por pieza

| Pieza | Carpeta | Estado actual | Stack objetivo | Por qué |
|---|---|---|---|---|
| **Web App / Dashboard (PWA)** | `web/` | ✅ Rediseño **Pico** completo y desplegado en `https://nivela.dawnt-lab.dev` (SSE, predicción a 30 min, onda en tiempo real, eventos, reportes PDF/CSV/JSON, vinculación QR, enlaces, mesita de noche, alarmas y Web Push) | **React + Vite + TypeScript + Tailwind CSS** | Dashboard 100% reactivo (tiempo real, *scrubbing*, predicción, alertas, reporte AGP, PWA en iPhone/Android/PC). |
| **Gráficas clínicas** | `web/src/components/` | ✅ SVG propio interactivo (curva con tramos + AGP 24 h) | **SVG/Canvas propio en TS** *(o uPlot/ECharts para histórico masivo)* | Control exacto de bandas clínicas (`70–180`), color por zona, huecos de desconexión y percentiles AGP. |
| **Sitio público / Docs (opcional)** | `docs/` | Pendiente | **Astro + Tailwind CSS** | Landing, documentación de sensores y guías estáticas con casi cero JS. |
| **Proxy / Entrada HTTPS** | `100 admin` + `120 lab` | ✅ Traefik v3.7 → Backend Rust (`120 lab:8088`, sin nginx) | **Traefik (homelab) → Backend Rust** | HTTPS wildcard `*.dawnt-lab.dev` + Pi-hole + Tailscale; `nivela-back` sirve directamente `web/dist` y la API. |
| **Backend central + Sync** | `back/` | ✅ Rust + Axum desplegado en `120 lab` (modo **Push-first** desde celular) | **Rust + Axum + Tokio** | Un solo binario ligero, SSE en vivo, adaptadores Nightscout/Juggluco desacoplados y listo para nodos Mesh. |
| **Base de datos** | `back/` | ✅ SQLite WAL (`rusqlite`) activo en `~/nivela/data/nivela.db` | **SQLite (WAL) con `rusqlite`** *(escalable a PostgreSQL/TimescaleDB)* | Un archivo local rápido, años de lecturas minuto a minuto, respaldos sencillos en `120 lab`. |
| **Núcleo compartido (protocolos + métricas)** | `core/` | ✅ `nivela-core` (Rust + UniFFI Kotlin/Swift, **8/8 familias CGM portadas** + **servidor HTTP embebido en Rust**, cross-compilado a `arm64-v8a` y enlazado en `app/`) | **Rust (`nivela-core`) + UniFFI** | Modelos, deduplicación, métricas TIR/GMI/AGP, servidor embebido sin homelab y drivers BLE portados. Reutilizable en `back/`, Android, iOS, Linux y ESP32. |
| **App móvil Android** | `app/` | ✅ `com.dawnt.nivela` en uso diario real (Juggluco desinstalado, AiDEX X por BLE → homelab). UI **100 % Nivela** (fuente de verdad clara, onboarding sensor-primero, QR embebido + dashboard web `:17580`, alimentos por país + OCR con *diff*, alarmas DND que abren la app, widgets `2×1`/`4×2`). Detrás de `NivelaBridge.kt` sigue el motor BLE/C++ heredado (~35–40 % pendiente de corte en Fase 4.5) | **Kotlin + Jetpack Compose + `nivela-core` (Rust)** *(corte final BLE/storage en Fase 4.5)* | Conserva todos los sensores hoy y permite sustituir el motor BLE/almacenamiento detrás de `NivelaBridge.kt` sin perder lecturas. |
| **App móvil iOS (futuro)** | `ios/` | Hoy: **Nivela Web (PWA)** + **Zukka** *(Nightscout Follower)* | **Swift + SwiftUI + `nivela-core` (Rust vía UniFFI)** | Mismo core BLE/cripto que Android sin duplicar lógica. |
| **Nodos Mesh domésticos** | `mesh/` | ✅ Binarios nativos (`mesh-v0.1.0` en GitHub Releases: Windows `.exe`, Linux x86_64/ARM64, macOS, Android `.apk`) + diseño `esp-rs` | **Rust (`zbus`/BlueZ en Linux/Pi, `btleplug` en Windows/macOS, `esp-rs` en ESP32) + Kotlin (Android)** | PCs, laptops, Raspberry Pi, teléfonos Android viejos o ESP32 por toda la casa escuchando BLE y haciendo *relay* por Wi-Fi al backend central con deduplicación. |

### Flujo de datos objetivo

```text
  [Cualquier CGM: Libre / Dexcom / Sibionics / AiDEX X / Accu-Chek]
            │                                      │
            ▼ (en la calle / móvil)                ▼ (en casa — Fase Mesh)
   [App Android / iOS]                  [Nodos Mesh: Laptops / Pi / ESP32]
            │  HTTPS (Nightscout/API)              │  Wi-Fi / LAN
            └──────────────────┬───────────────────┘
                               ▼
              [back/ — Servidor Nivela en Rust (120 lab)]
               ├─ SQLite (historial + eventos + calibraciones)
               ├─ Deduplicación por (sensorId, timestamp)
               ├─ Links compartibles con token (familia / médico)
               └─ WebSockets / SSE en tiempo real
                               │
                               ▼ (Traefik HTTPS · nivela.dawnt-lab.dev)
          [web/ PWA en iPhone, Android, laptops, tablets]
```

---

## 2. Plan por fases y checklist

### ✅ Fase 0 — Base operativa (completada)
- [x] Reestructurar monorepo en `app/`, `back/` y `web/` preservando 100% de compatibilidad multi-sensor de Juggluco.
- [x] Crear visor web inicial (`web/`) en React + TypeScript + Tailwind + Vite con `mg/dL` y `mmol/L`, gráfica interactiva, TIR/GMI/CV, AGP 24 h, modo demo y modo noche.
- [x] Conectar sensor en teléfono Android con Juggluco (`mg/dL`) y habilitar su Web Server (`:17580`).
- [x] Desplegar `web/` con Docker Compose en `120 lab` (`~/nivela`, puerto `192.168.50.120:8088`) con proxy interno `/juggluco/`.
- [x] Configurar Pi-hole (`nivela.dawnt-lab.dev → 192.168.50.100`) y Traefik HTTPS wildcard (`https://nivela.dawnt-lab.dev`).
- [x] Incorporar las 12 skills de frontend design y motion engineering en `.agents/skills/` y `.claude/skills/`.
- [x] Consolidar rama principal en `master` y sincronizar con `DawntDev/Nivela`.

### ✅ Fase 1 — Backend central en Rust y operación en `120 lab` *(completada en LAN)*
> **Objetivo:** historial persistente en el homelab, API multi-sensor desacoplada, reportes/exportación, enlaces compartibles seguros y respaldos automáticos WAL-safe.

- [x] Retirar la dependencia del proxy directo LAN (`:17580`) migrando a modo **Push puro** desde el celular (Cargador de Juggluco → `https://nivela.dawnt-lab.dev`, Web Server del celular apagado).
- [x] Inicializar y desplegar `back/` en **Rust (`axum` + `tokio` + `rusqlite`/SQLite WAL)** con `Dockerfile` y `docker-compose.yml` en `120 lab`, sirviendo `web/dist` sin nginx.
- [x] Implementar adaptadores desacoplados en `back/src/adapters/` compatibles con **Juggluco / Nightscout Uploader**:
  - [x] `POST /api/v1/entries` (con validación `api-secret` SHA-1 y texto plano).
  - [x] `POST /api/v1/treatments` y `GET /api/v1/treatments`.
  - [x] `GET /api/v1/entries/sgv.json`, `/sgv.json`, `/api/v1/status.json` y compatibilidad opcional `/juggluco/*`.
- [x] Implementar API nativa completa de Nivela (`back/src/api/nivela.rs`):
  - [x] `/health`, `/api/nivela/overview`, `/api/nivela/stream` (SSE), `/api/nivela/treatments` (CRUD).
  - [x] `/api/nivela/entries` (rango `from`/`to`/`days` + filtro por `sensor`), `/api/nivela/sensors`, `/api/nivela/report` (estadísticas, AGP y resumen diario), `/api/nivela/export.csv` y `/api/nivela/export.json`.
  - [x] Backup WAL-safe en caliente (`VACUUM INTO`) vía `GET /api/nivela/admin/backup` y subcomando `nivela-back backup <dest>`, más cierre limpio `SIGINT`/`SIGTERM` con `PRAGMA wal_checkpoint(TRUNCATE)`.
- [x] Deduplicación por `(sensor_id, bucket_15s)` y aislamiento multi-sensor en cálculo de deltas sin mezclar sensores activos.
- [x] Sistema de **enlaces compartibles** de solo lectura en el backend (`/api/nivela/shares`, tokens revocables y con expiración opcional para familia/médico).
- [x] Sistema de **Web Push (VAPID ES256 + RFC 8291 `aes128gcm`)** en `back/src/push.rs` + `/api/nivela/push/*` (llaves persistidas en SQLite, worker en vivo alineado con `very-low` / `very-high`, histéresis, *snooze* y pérdida de señal opcional; contrato en `back/PUSH_API.md`).
- [x] Suite de tests unitarios y de integración HTTP (`cargo test --release`: 9/9 pasando, incluyendo RFC 8291 §5 y coordinación Mesh).
- [x] Respaldo nocturno automatizado en `120 lab` (`~/nivela/backup.sh` vía cron diario 04:00 CST → `~/backups/db/nivela/`, comprimido con retención de 30 días).

### ✅ Fase 2 — Reconstrucción del frontend (`web/` v2 — identidad Pico) *(completada y desplegada)*
> **Objetivo:** rediseñar `web/` aplicando las skills de `frontend-design`, `emil-design-eng`, `apple-design`, `logo-design` y motion engineering para una experiencia clínica diaria de primer nivel.

- [x] Diseñar identidad visual **Pico** y logotipo SVG de **Nivela** (`brand/propuestas/`, `Logo.tsx`, favicon, `apple-touch-icon`, `manifest.webmanifest`).
- [x] Conectar `web/` en tiempo real por **SSE** contra `back/` (`web/src/lib/nivela.ts`, dirección fija por `web/.env`, actualización instantánea sin polling de 30 s).
- [x] Reconstruir dashboard clínico con motion engineering (`Hero.tsx` con indicador en vivo / dato antiguo, `GlucoseChart.tsx` interactivo con medición de tramos, `AgpChart.tsx`, `Count.tsx`, `Roll.tsx`, soporte `prefers-reduced-motion`).
- [x] Alertas en navegador/PWA con límites editables (`very-low`/`very-high`), tonos integrados y audio propio (`AlertsModal.tsx`, `sound.ts`, `useAlerts.ts`) + **Web Push en segundo plano** (`sw.js`, `web/src/lib/push.ts` conectado a `/api/nivela/push/*`).
- [x] Registro interactivo de eventos desde la web (comidas/CH, insulina, ejercicio, notas, calibraciones capilares → conectado a `/api/nivela/treatments`).
- [x] Panel de gestión de enlaces compartibles (crear, copiar y revocar tokens → conectado a `/api/nivela/shares`) y estado de sensores/nodos conectados (`/api/nivela/sensors`, `/api/nivela/mesh/nodes`).
- [x] Reportes médicos avanzados en UI (7 / 14 / 30 días, AGP configurable, comparativa día por día y descarga CSV/JSON/PDF → conectado a `/api/nivela/report` y `/api/nivela/export.*`).
- [x] Modo mesita de noche (*bedside mode* en pantalla principal con Wake Lock) + control de aviso de pérdida de señal (`staleMinutes`) en la UI de avisos.
- [x] Splash screen animado de la letra `n` trazándose (mismo trazo que Android), panel unificado de desbloqueo con secreto y vinculación de teléfonos/nodos por QR.
- [x] Predicción causal a 30 min (`web/src/lib/forecast.ts`, banda de margen + curva punteada por zonas) y corrección de onda `.reading-ping` en el punto vivo al llegar cada lectura nueva.

### ✅ Fase 3 — Red Mesh doméstica (`mesh/`) *(completada — lista para drivers GATT de Fase 4)*
> **Objetivo:** eliminar zonas muertas de Bluetooth en casa usando múltiples dispositivos (laptops, teléfonos secundarios, Raspberry Pi, ESP32) conectados por Wi-Fi.

- [x] Endpoints base de ingesta y registro de nodos Mesh en `back/` (`/api/nivela/mesh/ingest`, `/api/nivela/mesh/nodes` con `node_id`, `sensor_id`, `rssi`).
- [x] Selección automática de fuente óptima y métricas por nodo en `back/` (`back/src/mesh.rs`: suavizado EMA de RSSI, histéresis de +8 dB, *dwell* mínimo de 45 s, `POST /api/nivela/mesh/heartbeat`, `GET /api/nivela/mesh/topology`, `DELETE /api/nivela/mesh/nodes/{node_id}`, contrato en `back/MESH_API.md`).
- [x] Crear agente ligero multiplataforma en **Rust** (`mesh/`, binarios nativos sin Docker para Linux x86_64/ARM64, Windows `.exe` WinRT y macOS CoreBluetooth + instaladores `systemd` / Windows / `launchd`):
  - [x] Escucha pasiva BLE multi-sensor vía BlueZ D-Bus (`zbus` en Linux) y `btleplug` (Windows/macOS), sin competir por GATT, con clasificador para Libre 2/3, Dexcom, AiDEX X/LinX, Accu-Chek, CareSens Air y Sibionics.
  - [x] *Relay* automático por Wi-Fi/LAN al servidor central con *hub* HTTP local opcional (`--relay-addr`), *spool* offline en JSONL y deduplicación por `(sensorId, bucket_15s)`.
- [x] App servicio ligera en **Android** (`mesh/android/`, Kotlin Foreground Service BLE pasivo para reciclar teléfonos viejos por habitación) + **GitHub Actions** (`.github/workflows/mesh-release.yml`) para compilar y publicar automáticamente `.exe`, binarios Linux/Pi, macOS y `.apk` en GitHub Releases.
- [x] Implementar coordinación de relevo (*leader handoff*): *leases* exclusivos por sensor (`/api/nivela/mesh/lease/acquire` y `release`, `HandoffManager` + trait `GattDriverHook`) garantizando un solo nodo activo en GATT por sensor a la vez.
- [x] Explorar y documentar nodos dedicados de bajo costo en **ESP32 (`esp-rs`)** por habitación (`mesh/esp32/README.md`: BoM ESP32-C3/S3, pila NimBLE pasiva y puente LAN → HTTPS).

### 📱 Fase 4 — Núcleo compartido (`core/` en Rust) y modernización de `app/` (Kotlin + Compose) *(en progreso avanzado)*
> **Objetivo:** reemplazar progresivamente la UI antigua de Juggluco sin perder ningún sensor soportado.

- [x] Extraer `core/` (`nivela-core`) en **Rust** con modelos, métricas clínicas, clasificador BLE multi-sensor, **servidor HTTP embebido en Rust puro** (`core/src/embedded_server.rs`) y bindings **UniFFI** (Kotlin + Swift) + CI en `.github/workflows/core-ci.yml` + script `./core/scripts/build-android.sh`.
- [x] Enlazar `nivela-core` (`libnivela_core.so` `arm64-v8a` + `nivela_core.kt` + `RustEmbeddedServer`) en `app/` (`mobile`, sin inflar Wear, `minSdk 21`) para ofrecer servidor local `:17580` cuando no hay homelab.
- [x] **Entregas 1, 2, 3 y paquete Glucy en `app/` + `web/`:** Shell 100 % Nivela de 4 pestañas (`Hoy` con Forecast 30 min, `1H/3D`, últimas lecturas, IOB/COB, franjas, registro rápido y estado vivo; `Historial` 30 d multi-día con **AGP 24 h** interactivo, tiempo real por zona, Mediana/SD/IQR y reporte **PDF/CSV/texto**; `Sensor` con barra de vida útil y *connection log*; `Hogar`), Ajustes con buscador, alarmas inteligentes (cambio rápido, predictiva, fin de sensor, vibrar primero, TTS + DND bypass), mini-gráfica en notificación, **2 widgets** (`2×1` y `4×2`) y **vinculación por QR** (`133/133` tests en verde).
- [x] Endpoints de vinculación QR (`/api/nivela/devices/pair-code`, `/redeem`, tokens revocables `niv_dev_*`) y renombrado bloqueado de nodos Mesh (`PATCH /api/nivela/mesh/nodes/{node_id}`) desplegados en `back/` (`120 lab`).
- [x] **Base de alimentos por país + OCR con *diff* + alarma abriendo la app (`app/`):** catálogo offline descargable por país desde Open Food Facts (11 países + alimentos base regionales), editor completo (crear/editar/favoritos/eliminar), escáner de código de barras (ZXing), foto de tabla nutrimental con OCR local offline (ML Kit `text-recognition`, NOM-051 ES + FDA EN) y **vista *diff* visual con checkboxes** al actualizar alimentos existentes; alarma que abre `NivelaDashboardActivity` al silenciar y opcionalmente sobre otras apps (`SYSTEM_ALERT_WINDOW`); y 5 nuevas familias de sensores en `Sensor`.
- [x] **Migración en vivo a `com.dawnt.nivela` y UX de fuente de verdad (`app/`, `core/`, `back/`):**
  - [x] Paquete oficial `com.dawnt.nivela`, emparejado BLE directo de AiDEX X sin QR, Juggluco clásico y builds de prueba eliminados del teléfono (`SM-S948B` en producción).
  - [x] Recorrido sensor-primero, tarjeta superior de fuente de verdad, modos mutuamente excluyentes mostrados desactivados con motivo claro (homelab vs servidor embebido), QR embebido (`nivela://connect?...`) y dashboard web en vivo en `GET /` del servidor Rust `:17580`.
  - [x] Separación estricta de 3 niveles de permisos en `back/`: Admin maestro (`NIVELA_API_SECRET`), Nodos Mesh (`role == "mesh-node"`) y Teléfonos vinculados (`role == "phone"`, solo lectura + lecturas/eventos; no pueden invitar dispositivos ni modificar nodos Mesh).
- [ ] **Pendientes operativos de Fase 4:**
  - [ ] Verificar reconexión automática tras reinicio del teléfono (`BOOT_COMPLETED`) en `com.dawnt.nivela`.
  - [ ] Validación en uso diario de alarmas (DND + apertura automática), widgets y flujo OCR de alimentos.
  - [ ] Firma *release* de `com.dawnt.nivela` + workflow de CI/Releases en GitHub Actions.
  - [ ] Conectar `nivela-core` dentro de `mesh/` (anuncios pasivos AiDEX X `0x0059`) y gestión/renombrado de nodos Mesh desde `Hogar`.
- [x] Portar **13 familias de drivers BLE/protocolo y desencriptación** a `nivela-core` (8 de Juggluco + 5 drivers abiertos de Glucy/JugglucoNG: **Sinocare iCan**, **Yuwell Anytime**, **Medtrum Nano**, **Ottai/SyAi** y **Glutec MQ**, `23/23` tests en verde + `libnivela_core.so` 16 KB en `app/`):
  - [x] Accu-Chek SmartGuide (`accu/`, `core/src/drivers/accu_chek.rs` — `ShortFloat`, mediciones, errores, baja `<40` y comandos)
  - [x] Sibionics GS3 V3 (`sibionics3/`, `core/src/drivers/sibionics3.rs` — AES-128-OFB, auth, historial y registros)
  - [x] AiDEX X / LinX (`aidexx/`, `core/src/drivers/aidex_x.rs` — CRC8/16/32, derivación MD5 128-bit verificada contra captura real, AES-128-CFB128 puro en Rust, Op 101 y decodificador pasivo de anuncios `0x0059`)
  - [x] Dexcom G7 / ONE+ (`dexcom/`, `core/src/drivers/dexcom.rs` — `glucoseinput` 19 bytes + ZKP Schnorr P-256 EC-JPAKE puro en Rust)
  - [x] Sibionics GS1/GS2 (`sibionics/`, `core/src/drivers/sibionics.rs` — RC4, framing, comandos de índice/reloj y registros)
  - [x] FreeStyle Libre 2 / 2+ (`libre2_imp/`, `core/src/drivers/libre2.rs` — cifrado NFC 344 B EU/US14Day, BLE 46 B, `state_crc`, activación y *streaming*)
  - [x] FreeStyle Libre 3 / 3+ & Lingo (`libre3/`, `core/src/drivers/libre3.rs` — `oneminute` + 51 B `lingo_realtime` con 10 capturas reales + FFI C opcional `--features libre3-whitebox-ffi` para tablas *white-box*)
  - [x] CareSens Air (`air/`, `core/src/drivers/caresens_air.rs` — paquetes ADC 30 muestras + temperatura y mapeo de historial)

### 🔧 Fase 4.5 — Corte final del motor heredado (eliminar Java y C++ de Juggluco en `app/`)
> **Objetivo:** reemplazar el ~35–40 % restante que hoy sigue detrás de `NivelaBridge.kt` (`337` `.java` + `682` C/C++) para que `app/` sea 100 % Kotlin + `nivela-core` (Rust) sin perder lecturas ni compatibilidad.

- [ ] **Motor BLE/GATT propio en Kotlin conectado a `nivela-core` (Rust):**
  - [ ] Máquina de estados BLE con *wake locks*, reconexión tras Doze/reinicio y selector interno (*feature flag*) para validar sin riesgo.
  - [ ] Piloto real con **AiDEX X** en paralelo (conectar `core/src/drivers/aidex_x.rs` a `BluetoothGattCallback`) validado varios días contra el motor clásico.
  - [ ] Conectar el resto de familias ya portadas en `core/src/drivers/` (Libre 2/2+/3/3+ con NFC en Kotlin, Dexcom G7/ONE+, Sibionics GS1/2/3, Accu-Chek, CareSens Air y drivers abiertos).
- [ ] **Almacenamiento local nativo de lecturas:** reemplazar el formato binario C++ (`SensorGlucoseData`) por SQLite / `nivela-core` con migración automática del historial existente en el teléfono.
- [ ] **Reemplazar las últimas 4 pantallas clásicas de `NivelaBridge.Screen`:** asistente nativo de emparejado QR/NFC para sensores no-AiDEX, calibración capilar nativa, vista técnica de sensores y compatibilidad avanzada.
- [ ] **Definir futuro de Wear OS (`wear`)** (reescribir en Wear Compose o separar) y retirar definitivamente `tk.glucodata.*` Java + C++ `libg.so`.

### 🍎 Fase 5 — App nativa de iOS (`ios/`)
> **Objetivo:** app nativa en **Swift + SwiftUI** reutilizando `nivela-core` (Rust `staticlib` → `NivelaCore.xcframework` vía UniFFI, cuyos bindings Swift ya genera `.github/workflows/core-ci.yml`).

- [ ] **Pipeline de compilación sin Mac local:** estructurar `ios/` con **XcodeGen** (`project.yml`) y workflow en GitHub Actions (`macos-latest`) que compile `NivelaCore.xcframework` (arm64 iOS + simulador) y genere el `.ipa` automáticamente en cada release (o abrir en Xcode si hay Mac disponible).
- [ ] **Etapa 5A — Cliente nativo iOS (conectado al homelab o servidor embebido):**
  - [ ] UI SwiftUI con identidad Pico (gráfica interactiva, predicción a 30 min, historial, registro de eventos y modo mesita nativo).
  - [ ] Vinculación por QR (`nivela://pair` y `nivela://connect`) + conexión en tiempo real por SSE/HTTP a `back/`.
  - [ ] **Widgets** (pantalla de inicio y pantalla bloqueada), **Live Activities / Dynamic Island** y soporte **Apple Watch**.
- [ ] **Etapa 5B — Lectura directa de sensores CGM por CoreBluetooth:**
  - [ ] Enlazar los 13 drivers ya portados en `NivelaCore.xcframework` con `CBCentralManager` (modo en segundo plano `bluetooth-central` + *State Preservation/Restoration*) y `CoreNFC` para FreeStyle Libre.
  - [ ] Piloto inicial con **AiDEX X** antes de habilitar Libre, Dexcom y Sibionics.
- [ ] **Estrategia de firma y distribución en iPhone (a elegir al iniciar):**
  - *Gratis (SideStore / AltStore):* instalar el `.ipa` de GitHub Actions con renovación automática cada 7 días por Wi-Fi; soporta BLE en segundo plano, notificaciones locales y Widgets (sin APNs ni *Critical Alerts*).
  - *Apple Developer ($99 USD/año) + TestFlight:* renovaciones cada 90 días, push remotos (APNs), actualización de Live Activities en segundo plano y opción de solicitar *Critical Alerts* para romper modo silencio.
  - *App Store pública:* viable para el modo cliente/seguidor; la lectura BLE directa de CGM de terceros suele requerir distribución por TestFlight o compilación propia (como Loop, Trio y xDrip4iOS).

### 🌐 Fase 6 (Final) — Acceso seguro fuera de casa
- [ ] Publicar `nivela.dawnt-lab.dev` fuera de la LAN vía **Cloudflare Tunnel + Cloudflare Access** (con regla *Bypass* en `/api/v1/*` y `/api/nivela/mesh/*` protegida por `api-secret` para Juggluco y nodos), o usar el **Tailscale** existente en `100 admin`.

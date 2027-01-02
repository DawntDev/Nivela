# Nivela — Plan de Arquitectura y TODO

> Monorepo multi-sensor para monitoreo continuo de glucosa basado en **Juggluco** (`GPLv3`), conservando toda la gama de sensores compatibles (FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air, etc.).

---

## 1. Stack objetivo por pieza

| Pieza | Carpeta | Estado actual | Stack objetivo | Por qué |
|---|---|---|---|---|
| **Web App / Dashboard (PWA)** | `web/` | ✅ Rediseño **Pico** completo (SSE, predicción a 30 min, onda en tiempo real, eventos, reportes PDF/CSV/JSON, vinculación QR, enlaces, mesita de noche, alarmas y Web Push) | **React + Vite + TypeScript + Tailwind CSS** | Dashboard 100% reactivo (tiempo real, *scrubbing*, predicción, alertas, reporte AGP, PWA en iPhone/Android/PC). |
| **Gráficas clínicas** | `web/src/components/` | ✅ SVG propio interactivo (curva con tramos, predicción 30 min y AGP 24 h) | **SVG/Canvas propio en TS** | Control exacto de bandas clínicas (`70–180`), color por zona, huecos de desconexión y percentiles AGP. |
| **Sitio público / Docs** | `docs/` | ✅ Sitio en **Astro 5 + Tailwind v4** con identidad Pico, búsqueda instantánea (`Ctrl+K`), 5 recorridos guiados en video (MP4), catálogo interactivo de 13 sensores y simulador Mesh | **Astro + Tailwind CSS + Motion** | Documentación visual, guías paso a paso y recorridos interactivos listos para publicar. |
| **Proxy / Entrada HTTPS** | Reverse proxy | ✅ Reverse proxy HTTPS (p. ej. Traefik / Caddy) → Backend Rust (`:8088`, sin nginx) | **Traefik / Caddy → Backend Rust** | HTTPS propio con DNS local o VPN (p. ej. Tailscale); `nivela-back` sirve directamente `web/dist` y la API. |
| **Backend central + Sync** | `back/` | ✅ Rust + Axum en servidor doméstico (modo **Push-first** desde celular) | **Rust + Axum + Tokio** | Un solo binario ligero, SSE en vivo, adaptadores de compatibilidad desacoplados y coordinador Mesh. |
| **Base de datos** | `back/` | ✅ SQLite WAL (`rusqlite`) en `./data/nivela.db` | **SQLite (WAL) con `rusqlite`** *(escalable a PostgreSQL/TimescaleDB)* | Un archivo local rápido, años de lecturas minuto a minuto y respaldos WAL-safe sencillos. |
| **Núcleo compartido (protocolos + métricas)** | `core/` | ✅ `nivela-core` (Rust + UniFFI Kotlin/Swift, **13 familias CGM portadas** + **servidor HTTP embebido en Rust**, cross-compilado a `arm64-v8a` y enlazado en `app/`) | **Rust (`nivela-core`) + UniFFI** | Modelos, deduplicación, métricas TIR/GMI/AGP, servidor embebido sin servidor propio y drivers BLE portados. Reutilizable en `back/`, Android, iOS, Linux y ESP32. |
| **App móvil Android** | `app/` | ✅ `com.dawnt.nivela` en uso diario real (UI **100 % Nivela**: fuente de verdad clara, onboarding sensor-primero, QR embebido + dashboard web `:17580`, alimentos por país + OCR con *diff*, alarmas DND que abren la app, widgets `2×1`/`4×2`). Detrás de `NivelaBridge.kt` sigue el motor BLE/C++ heredado (~35–40 % pendiente de corte en Fase 4.5) | **Kotlin + Jetpack Compose + `nivela-core` (Rust)** *(corte final BLE/storage en Fase 4.5)* | Conserva todos los sensores hoy y permite sustituir el motor BLE/almacenamiento detrás de `NivelaBridge.kt` sin perder lecturas. |
| **App móvil iOS (futuro)** | `ios/` | Hoy: **Nivela Web (PWA)** | **Swift + SwiftUI + `nivela-core` (Rust vía UniFFI)** | Mismo core BLE/cripto que Android sin duplicar lógica. |
| **Nodos Mesh domésticos** | `mesh/` | ✅ Binarios nativos (`mesh-v0.2.7` en GitHub Releases: Windows `.exe`, Linux x86_64/ARM64, macOS, Android `.apk` y firmware para ESP32) | **Rust (`zbus`/BlueZ en Linux/Pi, `btleplug` en Windows/macOS, `esp-rs` en ESP32) + Kotlin (Android)** | PCs, laptops, Raspberry Pi, teléfonos Android viejos o ESP32 por toda la casa escuchando BLE y haciendo *relay* por Wi-Fi al backend central con deduplicación. |

### Flujo de datos objetivo

```text
  [Cualquier CGM: Libre / Dexcom / Sibionics / AiDEX X / Accu-Chek]
            │                                      │
            ▼ (en la calle / móvil)                ▼ (en casa — Fase Mesh)
   [App Android / iOS]                  [Nodos Mesh: Laptops / Pi / ESP32]
            │  HTTPS (API nativa / compat)         │  Wi-Fi / LAN
            └──────────────────┬───────────────────┘
                               ▼
              [back/ — Servidor Nivela en Rust (Docker / binario)]
               ├─ SQLite WAL (historial + eventos + calibraciones)
               ├─ Deduplicación por (sensorId, timestamp)
               ├─ Enlaces compartibles con token (familia / médico)
               └─ SSE en tiempo real + Web Push (VAPID)
                               │
                               ▼ (Reverse Proxy HTTPS · https://nivela.example.com)
          [web/ PWA en iPhone, Android, laptops, tablets]
```

> **Modo sin servidor propio:** si no tienes servidor/homelab, la app Android incluye un **servidor HTTP embebido en Rust (`:17580`)** con QR para conectar otros dispositivos en tu Wi-Fi y visor web en vivo en `http://<ip-del-telefono>:17580`.

---

## 2. Plan por fases y checklist

### ✅ Fase 0 — Base operativa (completada)
- [x] Reestructurar monorepo en `app/`, `back/` y `web/` preservando 100% de compatibilidad multi-sensor de Juggluco.
- [x] Crear visor web inicial (`web/`) en React + TypeScript + Tailwind + Vite con `mg/dL` y `mmol/L`, gráfica interactiva, TIR/GMI/CV, AGP 24 h, modo demo y modo noche.
- [x] Desplegar `web/` con Docker Compose detrás de un reverse proxy HTTPS (p. ej. Traefik + DNS local).
- [x] Incorporar las skills de frontend design y motion engineering en `.agents/skills/`.
- [x] Consolidar rama principal en `master`.

### ✅ Fase 1 — Backend central en Rust (`back/`) *(completada)*
> **Objetivo:** historial persistente en servidor propio, API multi-sensor desacoplada, reportes/exportación, enlaces compartibles seguros y respaldos automáticos WAL-safe.

- [x] Migrar a modo **Push puro** desde el celular hacia `back/` (sin depender de un servidor abierto en el teléfono).
- [x] Inicializar y desplegar `back/` en **Rust (`axum` + `tokio` + `rusqlite`/SQLite WAL)** con `Dockerfile` y `docker-compose.yml`, sirviendo `web/dist` directamente sin nginx.
- [x] Implementar adaptadores desacoplados en `back/src/adapters/` compatibles con clientes Nightscout / Juggluco Uploader:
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
- [x] Suite de tests unitarios y de integración HTTP (`cargo test --release`: 9/9 pasando, incluyendo RFC 8291 §5, permisos por rol y coordinación Mesh).
- [x] Script de respaldo nocturno automatizado (`back/scripts/backup.sh` con `cron`, verificación de cabecera SQLite, compresión gzip y retención de 30 días).

### ✅ Fase 2 — Reconstrucción del frontend (`web/` v2 — identidad Pico) *(completada)*
> **Objetivo:** rediseñar `web/` para una experiencia clínica diaria rápida, clara y accesible en móvil y escritorio.

- [x] Diseñar identidad visual **Pico** y logotipo SVG de **Nivela** (`Logo.tsx`, favicon, `apple-touch-icon`, `manifest.webmanifest`).
- [x] Conectar `web/` en tiempo real por **SSE** contra `back/` (`web/src/lib/nivela.ts`, dirección configurada en `web/.env`, actualización instantánea sin polling de 30 s).
- [x] Reconstruir dashboard clínico con motion engineering (`Hero.tsx` con indicador en vivo / dato antiguo, `GlucoseChart.tsx` interactivo con medición de tramos, `AgpChart.tsx`, `Count.tsx`, `Roll.tsx`, soporte `prefers-reduced-motion`).
- [x] Alertas en navegador/PWA con límites editables (`very-low`/`very-high`), tonos integrados y audio propio (`AlertsModal.tsx`, `sound.ts`, `useAlerts.ts`) + **Web Push en segundo plano** (`sw.js`, `web/src/lib/push.ts` conectado a `/api/nivela/push/*`).
- [x] Registro interactivo de eventos desde la web (comidas/CH, insulina, ejercicio, notas, calibraciones capilares → conectado a `/api/nivela/treatments`).
- [x] Panel de gestión de enlaces compartibles (crear, copiar y revocar tokens → conectado a `/api/nivela/shares`) y estado de sensores/nodos conectados (`/api/nivela/sensors`, `/api/nivela/mesh/nodes`).
- [x] Reportes médicos avanzados en UI (7 / 14 / 30 días, AGP configurable, comparativa día por día y descarga CSV/JSON/PDF → conectado a `/api/nivela/report` y `/api/nivela/export.*`).
- [x] Modo mesita de noche (*bedside mode* en pantalla principal con Wake Lock) + control de aviso de pérdida de señal (`staleMinutes`) en la UI de avisos.
- [x] Splash screen animado de la letra `n` trazándose (mismo trazo que Android), panel unificado de desbloqueo con secreto y vinculación de teléfonos/nodos por QR.
- [x] Predicción causal a 30 min (`web/src/lib/forecast.ts`, banda de margen + curva punteada por zonas), onda `.reading-ping` en el punto vivo al llegar cada lectura nueva y persistencia del último rango elegido (`3 h`, `6 h`, `12 h`, `24 h`, `7 d`).

### ✅ Fase 3 — Red Mesh doméstica (`mesh/`) *(completada — lista para drivers GATT de Fase 4.5)*
> **Objetivo:** eliminar zonas muertas de Bluetooth en casa usando múltiples dispositivos (laptops, teléfonos secundarios, Raspberry Pi, ESP32) conectados por Wi-Fi.

- [x] Endpoints base de ingesta y registro de nodos Mesh en `back/` (`/api/nivela/mesh/ingest`, `/api/nivela/mesh/nodes` con `node_id`, `sensor_id`, `rssi`).
- [x] Selección automática de fuente óptima y métricas por nodo en `back/` (`back/src/mesh.rs`: suavizado EMA de RSSI, histéresis de +8 dB, *dwell* mínimo de 45 s, `POST /api/nivela/mesh/heartbeat`, `GET /api/nivela/mesh/topology`, `DELETE /api/nivela/mesh/nodes/{node_id}`, contrato en `back/MESH_API.md`).
- [x] Crear agente ligero multiplataforma en **Rust** (`mesh/`, binarios nativos sin Docker para Linux x86_64/ARM64, Windows `.exe` WinRT y macOS CoreBluetooth + instaladores `systemd` / Windows / `launchd`):
  - [x] Escucha pasiva BLE multi-sensor vía BlueZ D-Bus (`zbus` en Linux) y `btleplug` (Windows/macOS), sin competir por GATT, con clasificador para Libre 2/3, Dexcom, AiDEX X/LinX, Accu-Chek, CareSens Air, Sibionics, iCan, Anytime, Medtrum, Ottai y Glutec.
  - [x] *Relay* automático por Wi-Fi/LAN al servidor central con *hub* HTTP local opcional (`--relay-addr`), *spool* offline en JSONL y deduplicación por `(sensorId, bucket_15s)`.
- [x] App servicio ligera en **Android** (`mesh/android/`, Kotlin Foreground Service BLE pasivo para reciclar teléfonos viejos por habitación) + **GitHub Actions** (`.github/workflows/mesh-release.yml`) para compilar y publicar automáticamente `.exe`, binarios Linux/Pi, macOS y `.apk` en GitHub Releases.
- [x] Implementar coordinación de relevo (*leader handoff*): *leases* exclusivos por sensor (`/api/nivela/mesh/lease/acquire` y `release`, `HandoffManager` + trait `GattDriverHook`) garantizando un solo nodo activo en GATT por sensor a la vez.
- [x] Leer la glucosa de AiDEX X / LinX desde su anuncio, sin conectarse al sensor, en computadoras y Android.
- [x] Comando `nivela` en cada nodo (`status` con PID, CPU, RAM y red, `log`, `capture`, `start`, `stop`, `restart`, `update`, `deactivate`) y botón **Actualizar** a distancia en la app y la web, con comprobación SHA-256.
- [x] Revisión de seguridad de las PR en `mesh/` y `core/`: direcciones nuevas, programas que se ejecutan, dependencias, texto oculto, órdenes a asistentes de IA y conexiones fuera del servidor (`mesh_audit.py` y `mesh_network.py`).
- [x] Firmar el APK de Mesh siempre con la misma clave, guardada en los secretos de GitHub. La próxima versión obliga a desinstalar una última vez: cambia el identificador a `com.dawnt.nivela.mesh`.
- [x] **Que el nodo ESP32 se recupere solo si deja de oír por Bluetooth** (`mesh/esp32/src/main.rs`). El 2027-01-01 dejó de oír el sensor de 7:37 a 7:49 y hubo que apagarlo y prenderlo; a las 7:44 seguía mandando pulsos, así que el Wi-Fi iba bien. No se sabe la causa: el sensor estaba lejos (el teléfono y la laptop tampoco lo oían) o se paró la escucha. Desde ahora la placa distingue una cosa de la otra.
  - [x] Contar los anuncios de cualquier aparato Bluetooth. La escucha ya se reinicia cada 30 s, así que tras 3 minutos sin ninguno se reinicia la placa; si sigue igual, espera cada vez más, hasta 1 hora.
  - [x] Mandar ese dato en el pulso, para que el panel y la app digan «sensor lejos» o «Bluetooth parado».
  - [x] Probarlo con la placa por USB: con la escucha parada a propósito, se reinició a los 180 s y volvió a oír.
  - [x] Comprobar que oye el sensor con el firmware nuevo.
  - Ya descartado: si NimBLE se reinicia, avisa del fin del escaneo y el programa vuelve a escuchar.
- [x] **Que los demás nodos también se recuperen y avisen** (`mesh/src/ble.rs`, `MeshNodeService.kt`, regla común en `core/src/mesh/silence.rs`): tras 90 s sin oír ningún aparato reinician la escucha, y cada vez esperan más, hasta 10 minutos.
  - [x] Linux probado con Bluetooth real: volvió a oír con la escucha parada a propósito y también cuando BlueZ no contestó al empezar.
  - [x] Android probado en emulador. Con la pantalla apagada solo entrega anuncios de sensores, así que entonces no manda el dato.
  - [ ] Ver «Sensor lejos» y «Bluetooth parado» en un Windows y un Android reales.
- [x] Publicar la Mesh 0.2.7 con todo lo anterior.
- [x] Actualizar a la 0.2.3 un Windows real con el botón **Actualizar**: volvió en línea y entrega lecturas.
- [ ] Probar en equipos reales: que el nodo arranque solo al reiniciar Windows, que siga oyendo tras suspenderlo, y la actualización en un Mac.
- [ ] **Mensajes de error precisos en nodos, teléfonos y servidores** (`back/` y el servidor embebido). Cada aviso dice qué falla, desde cuándo y qué hacer, y solo afirma lo que se pudo comprobar:
  - [ ] «No oye el sensor» sale hoy igual por causas distintas. Separar: el teléfono está conectado al sensor (en espera, no es un fallo) y sensor lejos o tapado (con la última señal). «Bluetooth parado» ya se distingue.
  - [ ] Confirmar con una prueba que el AiDEX X deja de anunciarse mientras el teléfono está conectado. Si es así, el teléfono avisa al servidor cuando se conecta y se desconecta.
  - [ ] Teléfono: distinguir conexión perdida por mala señal, sensor no encontrado, Bluetooth apagado, falta de permisos y servidor que no responde. Decir también si las lecturas están llegando por un nodo.
  - [ ] Servidores: distinguir token revocado, código vencido, lectura rechazada (y por qué) y nodo sin red.
  - [ ] Mismas causas y mismos textos en la app, la web y el reloj; en inglés en la CLI del ESP32. La causa se decide en `core/`, con pruebas.
- [x] Nodo dedicado de bajo costo en **ESP32** (`mesh/esp32/`): lee el AiDEX X, guarda lecturas sin red y se actualiza a distancia. Publicado en la 0.2.6.

### 📱 Fase 4 — Núcleo compartido (`core/` en Rust) y modernización de `app/` (Kotlin + Compose) *(en progreso avanzado)*
> **Objetivo:** reemplazar progresivamente la UI antigua de Juggluco sin perder ningún sensor soportado.

- [x] Extraer `core/` (`nivela-core`) en **Rust** con modelos, métricas clínicas, clasificador BLE multi-sensor, **servidor HTTP embebido en Rust puro** (`core/src/embedded_server.rs`) y bindings **UniFFI** (Kotlin + Swift) + CI en `.github/workflows/core-ci.yml` + script `./core/scripts/build-android.sh`.
- [x] Enlazar `nivela-core` (`libnivela_core.so` `arm64-v8a` + `nivela_core.kt` + `RustEmbeddedServer`) en `app/` (`mobile`, sin inflar Wear, `minSdk 21`) para ofrecer servidor local `:17580` cuando no hay servidor propio.
- [x] **Shell 100 % Nivela en `app/`:** 4 pestañas (`Hoy` con Forecast 30 min, `1H/3D`, rango persistente, últimas lecturas, IOB/COB, franjas, registro rápido y estado vivo; `Historial` 30 d multi-día con **AGP 24 h** interactivo, tiempo real por zona, Mediana/SD/IQR y reporte **PDF/CSV/texto**; `Sensor` con barra de vida útil y *connection log*; `Hogar`), Ajustes con buscador, alarmas inteligentes (cambio rápido, predictiva, fin de sensor, vibrar primero, TTS + DND bypass), mini-gráfica en notificación, **2 widgets** (`2×1` y `4×2`) y **vinculación por QR** (`144/144` tests en verde).
- [x] Endpoints de vinculación QR (`/api/nivela/devices/pair-code`, `/redeem`, tokens revocables `niv_dev_*`) y renombrado bloqueado de nodos Mesh (`PATCH /api/nivela/mesh/nodes/{node_id}`).
- [x] **Base de alimentos por país + OCR con *diff* + alarma abriendo la app (`app/`):** catálogo offline descargable por país desde Open Food Facts (11 países + alimentos base regionales), editor completo (crear/editar/favoritos/eliminar), escáner de código de barras (ZXing), foto de tabla nutrimental con OCR local offline (ML Kit `text-recognition`, NOM-051 ES + FDA EN) y **vista *diff* visual con checkboxes** al actualizar alimentos existentes; alarma que abre `NivelaDashboardActivity` al silenciar y opcionalmente sobre otras apps (`SYSTEM_ALERT_WINDOW`); y 5 nuevas familias de sensores en `Sensor`.
- [x] **Migración en vivo a `com.dawnt.nivela` y UX de fuente de verdad (`app/`, `core/`, `back/`):**
  - [x] Paquete oficial `com.dawnt.nivela`, emparejado BLE directo de AiDEX X sin QR, app en uso diario real (sin depender de Juggluco instalado en paralelo).
  - [x] Recorrido sensor-primero, tarjeta superior de fuente de verdad, modos mutuamente excluyentes mostrados desactivados con motivo claro (servidor central vs servidor embebido), QR embebido (`nivela://connect?...`) y dashboard web en vivo en `GET /` del servidor Rust `:17580`.
  - [x] Separación estricta de 3 niveles de permisos en `back/`: Admin maestro (`NIVELA_API_SECRET`), Nodos Mesh (`role == "mesh-node"`) y Teléfonos vinculados (`role == "phone"`, solo lectura + lecturas/eventos; no pueden invitar dispositivos ni modificar nodos Mesh). Con `role == "phone-admin"`, que se elige al vincular y se puede revocar, sí pueden.
- [ ] **Pendientes operativos de Fase 4:**
  - [ ] Verificar reconexión automática tras reinicio del teléfono (`BOOT_COMPLETED`) en `com.dawnt.nivela`.
  - [ ] **Mejorar las alarmas de glucosa** (`core/glucose/src/alarms.rs`, `domain/Alarms.kt`, `alarm/NivelaAlarmEngine.kt`):
    - [x] Margen de 5 mg/dL para rearmarlas: 69 → 70 → 69 suena una sola vez.
    - [x] Alarma «Alta» (180): suena al pasar y se repite cada 30 a 120 minutos. Viene apagada. También en la web.
    - [x] Límites que se pueden cambiar, en una pantalla propia dentro de Ajustes.
    - [x] Las repeticiones siguen el ritmo de la glucosa y se callan cuando ya va de vuelta. La app, la web y el servidor deciden con el mismo código en Rust.
    - [x] Probar una alarma real en el teléfono con No molestar.
    - [ ] Probar una alarma real con la app cerrada y que se abra sola.
  - [ ] Validar en uso diario los widgets y la lectura de etiquetas de alimentos con la cámara.
  - [x] Respaldo automático de la app (historial, ajustes y calibraciones), en una carpeta del teléfono o en el servidor, con descarga desde la web.
    - [ ] Probarlo en el teléfono con un sensor conectado y el historial completo.
    - [x] Servidor y web con respaldos, puestos en el servidor de casa antes que la app.
  - [ ] Avisar en la app qué sensores no están completos: FreeStyle Libre 2, Sibionics GS1/GS2 y CareSens Air salen como compatibles, pero al APK le faltan las bibliotecas cerradas de sus fabricantes.
  - [x] Clave de firma propia para el teléfono, el reloj y la esfera (`app/signing.gradle`). La clave pública de Juggluco ya no está en el repo.
  - [x] Workflow de la app en GitHub Actions: la etiqueta `app-vX.Y.Z` publica el teléfono, el reloj y la esfera.
  - [x] Primera versión de la app publicada: `app-v0.1.0`.
  - [x] Servidor 0.3.0 y app 0.2.0 publicados, con respaldos, alarmas nuevas, diario editable, la flecha estable y NV-G30. Los respaldos necesitan el servidor 0.3.0 o más nuevo.
  - [x] App 0.3.0 publicada: emparejar, calibrar y detalles del sensor en Nivela, el motor de alarmas compartido, la exportación para Nightscout y el motor nuevo en modo sombra. Ya no trae Garmin, la ventana flotante, el widget viejo ni los enlaces clásicos con teléfonos y relojes.
  - [ ] Instalar la 0.3.0 en el teléfono de uso diario, con un respaldo antes: comprobar que llegan las lecturas del sensor y que suena una alarma. Hasta ahora solo se probó en el emulador.
  - [x] Alta, revocación y eliminación de nodos Mesh desde `Hogar` (clave admin guardada una vez, o la propia del servidor embebido), coordinador Mesh en el servidor embebido y apagado automático fuera de las redes Wi-Fi seguras.
  - [x] Usar las lecturas de un nodo en Hoy y en las alarmas cuando el teléfono pierde el sensor, y las del servidor de casa tras 5 minutos sin él. Al volver la conexión se rellenan los huecos.
  - [ ] Renombrado de nodos Mesh desde `Hogar`.
- [ ] **Flecha y predicciones** (`core/glucose/src/forecast`). Cómo calcula cada una: `/modelos` en la documentación.
  - [x] **NV-T**, la flecha: resume los últimos 30 minutos, con o sin predicción. Las alarmas siguen mirando el ritmo del momento.
  - [x] **NV-G30**, la línea de 30 minutos: nota si la glucosa frena o acelera, el margen cambia según el momento y la línea no sube mientras bajas.
  - [x] «Predicción con tu historial» (**NV-G120**) enciende la de 30 minutos y la bloquea mientras siga activa.
  - [x] Página de la documentación con ejemplos, gráficas, mediciones y preguntas.
  - [x] Comparar NV-T con Kalman, EKF, ARIMA y Holt: se queda NV-T. ARIMA y Holt aciertan un poco más en datos públicos, pero giran más con un sensor que lee cada minuto.
  - [ ] Repetir NV-T contra Holt con varias semanas de un sensor que lee cada minuto.
  - [ ] Repetir NV-G30 contra NV-G120 con esas mismas semanas: con pocos días de historial, NV-G120 no le gana a 30 minutos.
  - [ ] Explicar junto a la gráfica de NV-G120 por qué la línea termina a la hora y el margen sigue hasta las 2 horas. Decidir si la línea se desvanece en la segunda hora.
  - [x] **Unificar la lógica de la Mesh en una sola pieza en Rust** (`core/src/mesh`) para `mesh/src` (computadoras) y `mesh/android` (Kotlin).
    - [x] Antes: averiguar por qué un nodo Windows 0.2.1 oye el sensor pero no entrega lecturas. El sensor deja en 0 el bit 15 y el nodo descartaba el valor. Corregido en 0.2.2.
    - [x] Pasar a la pieza común: reconocer el sensor, leer la glucosa del anuncio (AiDEX X `0x0059`) y ponerle hora, la cola con reintentos y los datos que se mandan al servidor.
    - [x] Dejar en cada sistema solo la escucha Bluetooth, los permisos y el segundo plano. Android entrega a Rust los bytes completos del anuncio.
    - [x] Compilar Rust para el APK de Mesh (UniFFI, como `app/`), con 32 bits (`armeabi-v7a`) para teléfonos viejos.
    - [x] Mismas pruebas y capturas de anuncios para todos.
    - [ ] Comprobar la escucha en cada sistema. Android: hecho en el emulador con un sensor simulado. Windows: hecho con un AiDEX X real. Faltan con esta versión un teléfono de 32 bits, Linux y macOS con un sensor real.
- [x] Portar **13 familias de drivers BLE/protocolo y desencriptación** a `nivela-core` (8 de Juggluco + 5 más: **Sinocare iCan**, **Yuwell Anytime**, **Medtrum Nano**, **Ottai/SyAi** y **Glutec MQ**, `23/23` tests en verde + `libnivela_core.so` 16 KB en `app/`):
  - [x] Accu-Chek SmartGuide (`accu/`, `core/src/drivers/accu_chek.rs` — `ShortFloat`, mediciones, errores, baja `<40` y comandos)
  - [x] Sibionics GS3 V3 (`sibionics3/`, `core/src/drivers/sibionics3.rs` — AES-128-OFB, auth, historial y registros)
  - [x] AiDEX X / LinX (`aidexx/`, `core/src/drivers/aidex_x.rs` — CRC8/16/32, derivación MD5 128-bit verificada contra captura real, AES-128-CFB128 puro en Rust, Op 101 y decodificador pasivo de anuncios `0x0059`)
  - [x] Dexcom G7 / ONE+ (`dexcom/`, `core/src/drivers/dexcom.rs` — `glucoseinput` 19 bytes + ZKP Schnorr P-256 EC-JPAKE puro en Rust)
  - [x] Sibionics GS1/GS2 (`sibionics/`, `core/src/drivers/sibionics.rs` — RC4, framing, comandos de índice/reloj y registros)
  - [x] FreeStyle Libre 2 / 2+ (`libre2_imp/`, `core/src/drivers/libre2.rs` — cifrado NFC 344 B EU/US14Day, BLE 46 B, `state_crc`, activación y *streaming*)
  - [x] FreeStyle Libre 3 / 3+ & Lingo (`libre3/`, `core/src/drivers/libre3.rs` — `oneminute` + 51 B `lingo_realtime` con 10 capturas reales + FFI C opcional `--features libre3-whitebox-ffi` para tablas *white-box*)
  - [x] CareSens Air (`air/`, `core/src/drivers/caresens_air.rs` — paquetes ADC 30 muestras + temperatura y mapeo de historial)

### 🔧 Fase 4.5 — Corte final del motor heredado (eliminar Java y C++ de Juggluco en `app/`)
> **Objetivo:** reemplazar el ~35–40 % restante que hoy sigue detrás de `NivelaBridge.kt` (`209` `.java` + `518` C/C++) para que `app/` sea 100 % Kotlin + `nivela-core` (Rust) sin perder lecturas ni compatibilidad.

- [ ] **Motor BLE/GATT propio en Kotlin conectado a `nivela-core` (Rust):**
  - [ ] Máquina de estados BLE con *wake locks*, reconexión tras Doze/reinicio y selector interno (*feature flag*) para validar sin riesgo.
  - [x] Modo sombra con **AiDEX X**: el motor nuevo (`core/src/drivers/aidex_session.rs`, `core/src/trial.rs`) oye la misma conexión y se compara con el clásico en Ajustes → Avanzado → Motor nuevo. Con el registro real de 4 días coinciden las 1319 respuestas al sensor y las 6237 lecturas.
  - [ ] Dejarlo comparando varios días en el teléfono. Si no hay diferencias, que `nivela-core` lleve la conexión, con un interruptor para volver al clásico.
  - [ ] Conectar el resto de familias ya portadas en `core/src/drivers/` (Libre 2/2+/3/3+ con NFC en Kotlin, Dexcom G7/ONE+, Sibionics GS1/2/3, Accu-Chek, CareSens Air y drivers abiertos).
- [ ] **Almacenamiento local nativo de lecturas:** reemplazar el formato binario C++ (`SensorGlucoseData`) por SQLite / `nivela-core` con migración automática del historial existente en el teléfono.
  - [x] Base de datos en `core/src/store.rs` con copia automática de todo el historial por minuto y las calibraciones, y comprobación contra el motor clásico. Las pantallas aún no leen de ahí.
  - [ ] Copiar también los escaneos NFC y el historial de 15 minutos de Libre.
  - [ ] Que las pantallas lean de la base nueva y, después, que sea la única.
- [x] **Emparejar, calibrar y los detalles del sensor, en pantallas de Nivela:** código de la caja o NFC para todos los sensores que la app lee, medidores por Bluetooth, calibraciones con su ajuste y dónde se corta la conexión.
  - [ ] Probar con sensores reales los que no son AiDEX X: Libre por NFC, Sibionics, Dexcom, CareSens Air y Accu-Chek.
- [ ] **Retirar la pantalla clásica (`NivelaBridge.Screen.Classic`):** antes hay que pasar Health Connect, la lista de medidores, LibreView, NovoPen y la biblioteca de Libre.
  - [ ] Decidir si los recordatorios de comida e insulina pasan a Nivela o se quitan.
  - [ ] Decidir si se quitan Watchdrip, GadgetBridge y el servidor web clásico.
- [x] **Quitar el chat de ChatGPT de Juggluco y su servidor de consola** (`cpp/jgchat/`, `cpp/cmdline/`): ~296 000 líneas de C/C++ y Java menos (de 604 000 a 308 000). El lector de JSON de terceros se queda en `net/clarity/vendor/` hasta borrar el C++ de Clarity.
- [x] **Rutas de Nightscout del motor de Juggluco, en el servidor embebido** (`core/src/embedded_server/nightscout.rs`), solo para leer: clave en SHA-1, diario como *treatments*, filtros de fecha, `/pebble`, API v2 y v3.
- [x] **Quitar lo de Juggluco que Nivela ya no usa:** Garmin/Kerfstok, la ventana flotante, su widget, el envío en vivo a otras apps (xDrip, AAPS, EverSense, Libre modificado), la subida a Nightscout y el enlace entre teléfonos (con `libjuice`). Unas 22 000 líneas de Java y C/C++ y 11 000 de textos menos.
  - Lo cubren los dos widgets de Nivela, el respaldo (carpeta o servidor) y **Historial → Compartir**, que exporta también en JSON de Nightscout.
  - También el enlace clásico con relojes Wear OS, que ya no tenía app del otro lado. Quedan, por ser otra decisión, Watchdrip, GadgetBridge y el servidor web clásico.
- [x] **Mismas respuestas de Nightscout en los dos servidores** (`core/glucose/src/nightscout.rs`): `back/` y el servidor embebido usan el mismo código.
- [ ] **Idea: consultar los datos de Nivela desde una IA (MCP / *code mode*).** Sustituye al chat retirado sin meter un asistente dentro de la app:
  - Servidor MCP de solo lectura sobre `/api/nivela/*` (en `back/` y, si cabe, en el servidor embebido), para usarlo con el asistente que cada quien elija. Nada sale del servidor sin que el usuario lo conecte.
  - Con *code mode*, la IA escribe código contra una API tipada en vez de pedir las lecturas una a una.
  - Funciones del chat anterior que valen como referencia: lecturas por intervalo, línea de tiempo con comidas e insulina, estadísticas, huecos sin lecturas, calibraciones, gráficas y archivos. El código sigue en el historial de git (`4c488315`, `app/Common/src/main/cpp/jgchat/src/tools.cpp`).
- [ ] **App de reloj propia (Wear OS):** `app/watch/` muestra las lecturas y las alarmas del teléfono y registra comida, insulina y ejercicio; `app/face/` es su esfera, el aro de 12 horas. Las variantes de reloj de Juggluco ya se retiraron.
  - [x] Lecturas y esfera en un reloj real.
  - [ ] Comprobar en el reloj real que una alarma suena una sola vez y se silencia desde los dos lados, y que un registro viejo se quita desde la gráfica.
  - [x] Página «Hoy» con el tiempo en rango, marcas de lo registrado en la gráfica y página de la esfera. Detalle en `app/watch/README.md`.
- [x] **Dexcom Clarity en Rust y Kotlin** (`core/src/clarity/`, `data/ClarityUploader.kt`, Ajustes → Avanzado). Las claves de la app Dexcom G7 van dentro del APK, como en Juggluco: se ponen en `app/phone/src/mobile/assets/clarity.mat` antes de compilar (git lo ignora, nunca van al repo). Sin ese archivo, la app lo pide.
- [x] **Poner las claves de Clarity en la app.** Con `clarity.mat` en `app/phone/src/mobile/assets/`, la app compilada ya no pide el archivo y abre la página de Dexcom para entrar (visto en el emulador).
  - El archivo no va al repo (está en `.gitignore`). GitHub lo pone en los APK que compila desde el secreto `NIVELA_CLARITY_KEYS_BASE64`.
  - Las claves son de Dexcom y se pueden sacar de cualquier APK que las lleve: tenerlo en cuenta al publicar.
- [ ] **Confirmar Clarity con una subida real** (con las claves puestas y una cuenta de Dexcom): entrar, subir lecturas y registros, y verlos en la web de Clarity. Después, borrar el C++ de `net/clarity/`, `ClarityLogin.java` y su ajuste clásico.
- [ ] **LibreView (`net/libreview/`):** solo sube lecturas de sensores Libre 2 y 3; las de AiDEX, Dexcom y las demás familias no. Para el médico, el reporte en PDF sirve con cualquier sensor.
- [ ] Retirar definitivamente `tk.glucodata.*` Java + C++ `libg.so`.

### 🍎 Fase 5 — App nativa de iOS (`ios/`)
> **Objetivo:** app nativa en **Swift + SwiftUI** reutilizando `nivela-core` (Rust `staticlib` → `NivelaCore.xcframework` vía UniFFI, cuyos bindings Swift ya genera `.github/workflows/core-ci.yml`).

- [ ] **Pipeline de compilación sin Mac local:** estructurar `ios/` con **XcodeGen** (`project.yml`) y workflow en GitHub Actions (`macos-latest`) que compile `NivelaCore.xcframework` (arm64 iOS + simulador) y genere el `.ipa` automáticamente en cada release (o abrir en Xcode si hay Mac disponible).
- [ ] **Etapa 5A — Cliente nativo iOS (conectado al servidor central o embebido):**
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
- [ ] Documentar y endurecer el acceso remoto seguro al servidor central vía **Cloudflare Tunnel + Cloudflare Access** (con regla *Bypass* en `/api/nivela/*` y `/api/v1/*` protegida por secreto/token de dispositivo) o mediante **VPN privada (Tailscale / WireGuard)**.

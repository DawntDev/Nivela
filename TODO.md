# Nivela — Plan de Arquitectura y TODO

> Monorepo multi-sensor para monitoreo continuo de glucosa basado en **Juggluco** (`GPLv3`), conservando toda la gama de sensores compatibles (FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air, etc.).

---

## 1. Stack objetivo por pieza

| Pieza | Carpeta | Estado actual | Stack objetivo | Por qué |
|---|---|---|---|---|
| **Web App / Dashboard (PWA)** | `web/` | ✅ Desplegada en `https://nivela.dawnt-lab.dev` | **React + Vite + TypeScript + Tailwind CSS** | Dashboard 100% reactivo (tiempo real, *scrubbing*, alertas, reporte AGP, PWA en iPhone/Android/PC). |
| **Gráficas clínicas** | `web/src/components/` | ✅ SVG propio (curva + AGP 24 h) | **SVG/Canvas propio en TS** *(o uPlot/ECharts para histórico masivo)* | Control exacto de bandas clínicas (`70–180`), color por zona, huecos de desconexión y percentiles AGP. |
| **Sitio público / Docs (opcional)** | `docs/` | Pendiente | **Astro + Tailwind CSS** | Landing, documentación de sensores y guías estáticas con casi cero JS. |
| **Proxy / Entrada HTTPS** | `100 admin` + `120 lab` | ✅ Traefik v3.7 + Nginx (`~/nivela`) | **Traefik (homelab) → Backend Rust** | HTTPS wildcard `*.dawnt-lab.dev` + Pi-hole + Tailscale; al entrar `back/`, reemplaza el proxy simple de nginx. |
| **Backend central + Sync** | `back/` | Pendiente (hoy usa Web Server del celular `:17580`) | **Rust + Axum + Tokio** | Un solo binario ligero, WebSockets/SSE en vivo, compatible con *Nightscout Uploader* de Juggluco y listo para recibir de múltiples nodos Mesh. |
| **Base de datos** | `back/` | Pendiente | **SQLite (WAL) con `sqlx`** *(escalable a PostgreSQL/TimescaleDB)* | Un archivo local rápido, años de lecturas minuto a minuto, respaldos sencillos en `120 lab`. |
| **Núcleo compartido (protocolos + métricas)** | `core/` | En `app/` (C++ de Juggluco) | **Rust (`nivela-core`) + UniFFI** | Modelos, deduplicación, métricas TIR/GMI/AGP y drivers BLE portados paso a paso. Reutilizable en `back/`, Android, iOS, Linux y ESP32. |
| **App móvil Android** | `app/` | ✅ Juggluco (`Java + C++26`) multi-sensor | **Kotlin + Jetpack Compose + `nivela-core` (Rust)** *(migración gradual)* | Conserva todos los sensores hoy y permite reemplazar UI y módulos uno por uno sin romper nada. |
| **App móvil iOS (futuro)** | `ios/` | Hoy: **Nivela Web (PWA)** en Safari | **Swift + SwiftUI + `nivela-core` (Rust vía UniFFI)** | Mismo core BLE/cripto que Android sin duplicar lógica. |
| **Nodos Mesh domésticos (futuro)** | `mesh/` | Marcado en roadmap | **Rust (`bluer`/`btleplug` en Linux/Pi, `esp-rs` en ESP32)** | Laptops, Raspberry Pi o ESP32 por toda la casa escuchando BLE y haciendo *relay* por Wi-Fi al backend central con deduplicación. |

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

### 🔜 Fase 1 — Backend central en Rust y sync fuera de casa
> **Objetivo:** que `https://nivela.dawnt-lab.dev` funcione también cuando sales con datos móviles, guarde historial persistente en el homelab y permita enlaces compartibles seguros.

- [ ] Fijar reserva DHCP para el teléfono (`192.168.50.43`) en el router ASUS mientras siga activo el proxy directo LAN.
- [ ] Inicializar `back/` en **Rust (`axum` + `tokio` + `sqlx`/SQLite WAL)** con `Dockerfile` y `docker-compose.yml` para `120 lab`.
- [ ] Implementar endpoints compatibles con **Juggluco / Nightscout Uploader**:
  - [ ] `POST /api/v1/entries` (con validación `api-secret` SHA-1 y texto plano).
  - [ ] `POST /api/v1/treatments` y `GET /api/v1/treatments`.
  - [ ] `GET /api/v1/entries/sgv.json`, `/sgv.json`, `/api/v1/status.json`.
- [ ] Implementar API nativa de Nivela (`/api/nivela/overview`, `/api/nivela/stream` vía SSE/WebSocket).
- [ ] Deduplicación por `(sensorId, timestamp)` y soporte de *backfill* histórico sin romper deltas ni disparar alertas falsas.
- [ ] Sistema de **enlaces compartibles** de solo lectura (tokens revocables y con expiración opcional para familia/médico).
- [ ] Integrar respaldo nocturno de la BD SQLite de Nivela en `~/backups/db/` dentro de `120 lab`.
- [ ] Configurar subida desde Juggluco (vía Tailscale o Cloudflare Tunnel en `120 lab`) para recibir lecturas desde datos móviles fuera de casa.

### 🎨 Fase 2 — Reconstrucción completa del frontend (`web/` v2)
> **Objetivo:** rediseñar `web/` aplicando las skills de `frontend-design`, `emil-design-eng`, `apple-design`, `logo-design` y motion engineering para una experiencia clínica diaria de primer nivel.

- [ ] Diseñar identidad visual y logotipo SVG de **Nivela** (icono de app, favicon, PWA manifest).
- [ ] Conectar `web/` en tiempo real por **SSE / WebSocket** contra `back/` (actualización instantánea sin polling de 30 s).
- [ ] Registro interactivo de eventos desde la web (comidas/CH, insulina, ejercicio, notas, calibraciones capilares).
- [ ] Alertas en navegador/PWA (glucosa baja/alta, tendencia rápida, pérdida de señal) + modo mesita de noche (*bedside mode*).
- [ ] Reportes médicos avanzados (7 / 14 / 30 días, AGP completo, comparativa día por día y exportación PDF/CSV).
- [ ] Panel de gestión de enlaces compartibles y estado de sensores/nodos conectados.

### 🕸️ Fase 3 — Red Mesh doméstica (`mesh/`)
> **Objetivo:** eliminar zonas muertas de Bluetooth en casa usando múltiples dispositivos (laptops, teléfonos secundarios, Raspberry Pi, ESP32) conectados por Wi-Fi.

- [ ] Extender el protocolo de ingesta en `back/` para aceptar reportes con `(nodeId, sensorId, rssi, timestamp, payload)` y elegir fuente óptima automáticamente.
- [ ] Crear agente ligero en **Rust** (`mesh/`) para Linux / laptops / Raspberry Pi:
  - [ ] Escucha pasiva BLE (RSSI y anuncios sin competir por GATT).
  - [ ] *Relay* automático por Wi-Fi/LAN al servidor central con deduplicación.
- [ ] Implementar coordinación de relevo (*leader handoff*): un solo nodo activo en conexión GATT por sensor a la vez.
- [ ] Explorar nodos dedicados de bajo costo en **ESP32 (`esp-rs`)** por habitación.

### 📱 Fase 4 — Núcleo compartido (`core/` en Rust) y modernización de `app/` (Kotlin + Compose)
> **Objetivo:** reemplazar progresivamente la UI antigua de Juggluco sin perder ningún sensor soportado.

- [ ] Extraer `core/` (`nivela-core`) en **Rust** con modelos, métricas clínicas, sync y lógica Mesh compilable vía **UniFFI**.
- [ ] Habilitar **Kotlin + Jetpack Compose** en `app/` para construir la nueva UI móvil encima del motor multi-sensor actual de Juggluco.
- [ ] Portar drivers BLE y desencriptación a `nivela-core` **uno por uno** con *golden tests* contra el C++ original en `app/Common/src/main/cpp/`:
  - [ ] Accu-Chek SmartGuide (`accu/`, ~336 líneas)
  - [ ] Sibionics GS3 (`sibionics3/`, ~1,414 líneas)
  - [ ] AiDEX X / LinX (`aidexx/`, ~2,295 líneas)
  - [ ] Dexcom G7 / ONE+ (`dexcom/`, ~1,952 líneas)
  - [ ] Sibionics GS1/GS2 (`sibionics/`, ~2,118 líneas)
  - [ ] FreeStyle Libre 2 / 3 / 3+ (`libre3/`, envolver tablas *white-box* por FFI en Rust)

### 🍎 Fase 5 — App nativa de iOS (`ios/`)
- [ ] App nativa en **Swift + SwiftUI** enlazando `nivela-core` (Rust vía UniFFI) con CoreBluetooth en segundo plano, widgets y Live Activities en iPhone.

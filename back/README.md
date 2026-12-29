# Nivela Backend (`back/`)

Backend **push-first** en **Rust** (`axum` + `tokio` + **SQLite en modo WAL**) diseñado para **toda la gama de sensores** y futuros nodos Mesh, con adaptadores externos completamente desacoplados.

## Estructura modular

```text
back/src/
├── main.rs                    # Configuración + feature flags de adaptadores
├── model.rs                   # Dominio puro de Nivela (multi-sensor, TIR/GMI/CV, AGP)
├── db.rs                      # SQLite WAL + deduplicación por (sensor_id, bucket_15s)
├── api/
│   ├── mod.rs                 # Auth + ensamblado del router
│   └── nivela.rs              # API nativa pura de Nivela (cero acoplamiento a Juggluco)
└── adapters/                  # <-- Módulos opcionales y eliminables
    ├── mod.rs
    ├── nightscout.rs          # Push/Read compatible Nightscout & Juggluco Uploader
    └── juggluco_legacy.rs     # Compat temporal /juggluco/* + poller opcional (eliminable)
```

## Endpoints

### Núcleo nativo de Nivela (`src/api/nivela.rs` — siempre activo)
- `GET /health`
- `POST /api/nivela/entries` — Ingesta **push** nativa (teléfono / futura app Kotlin+Rust).
- `GET /api/nivela/overview?hours=24&low=70&high=180&token=...` — Última lectura, historial, eventos, métricas clínicas (TIR/GMI/CV), AGP 24 h, sensores activos y nodos Mesh.
- `GET /api/nivela/stream?token=...` — **Server-Sent Events (SSE)** en tiempo real.
- `GET / POST /api/nivela/treatments`, `DELETE /api/nivela/treatments/{id}` — Comidas, insulina, ejercicio, notas.
- `GET / POST /api/nivela/shares`, `DELETE /api/nivela/shares/{token}` — Enlaces compartibles de solo lectura.
- `POST /api/nivela/mesh/ingest`, `GET /api/nivela/mesh/nodes` — Ingesta multi-nodo (Fase 3 Mesh).

### Adaptadores desacoplados (`src/adapters/`)
- **Nightscout Push/Read** (`ENABLE_NIGHTSCOUT_ADAPTER=true|false`): `POST/GET /api/v1/entries`, `POST/GET /api/v1/treatments`, `/sgv.json`, `/api/v1/status.json` (acepta `api-secret` en texto plano o SHA-1).
- **Juggluco Legacy** (`ENABLE_JUGGLUCO_COMPAT=true|false`): `/juggluco/*`, `/x/stream` y poller opcional `JUGGLUCO_URL` (apagado por defecto; solo mientras migras a *push*).

## Variables de entorno

| Variable | Default | Descripción |
|---|---|---|
| `NIVELA_ADDR` | `0.0.0.0:8080` | Dirección de escucha HTTP |
| `NIVELA_DB_PATH` | `./data/nivela.db` | Archivo SQLite (modo WAL) |
| `NIVELA_API_SECRET` | *(vacío)* | Secreto para escritura/admin (texto o SHA-1) |
| `NIVELA_PUBLIC_READ` | `true` | Lectura sin token en red local |
| `NIVELA_WEB_DIST` | *(vacío)* | Ruta opcional a `web/dist` para servir el frontend |
| `NIVELA_TZ_OFFSET_HOURS` | `-6` | Zona horaria para agrupar el perfil AGP 24 h |
| `ENABLE_NIGHTSCOUT_ADAPTER` | `true` | Activa/desactiva `adapters/nightscout.rs` |
| `ENABLE_JUGGLUCO_COMPAT` | `true` | Activa/desactiva `adapters/juggluco_legacy.rs` |
| `JUGGLUCO_URL` | *(vacío)* | Poller temporal (opcional; vacío = modo push puro) |

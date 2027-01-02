# Nivela Backend (`back/`)

Backend **push-first** en **Rust** (`axum` + `tokio` + **SQLite en modo WAL**) diseñado para **toda la gama de sensores** y nodos Mesh, con adaptadores externos completamente desacoplados.

## Estructura modular

```text
back/src/
├── main.rs                    # Configuración + feature flags de adaptadores + subcomando backup
├── model.rs                   # Dominio puro de Nivela (multi-sensor, TIR/GMI/CV, AGP)
├── db.rs                      # SQLite WAL + deduplicación por (sensor_id, bucket_15s)
├── mesh.rs                    # Coordinador Mesh (EMA RSSI, histéresis +8 dB, leases GATT)
├── push.rs                    # Web Push VAPID ES256 + RFC 8291 (aes128gcm)
├── api/
│   ├── mod.rs                 # Autenticación de 3 niveles + ensamblado del router
│   └── nivela.rs              # API nativa pura de Nivela (cero acoplamiento a Juggluco)
└── adapters/                  # Módulos opcionales de compatibilidad
    ├── mod.rs
    ├── nightscout.rs          # Push/Read compatible Nightscout & Juggluco Uploader
    └── juggluco_legacy.rs     # Compat temporal /juggluco/* + poller opcional
```

## Niveles de permisos (`src/api/mod.rs`)

- **Admin maestro (`NIVELA_API_SECRET`):** único autorizado para generar códigos QR (`devices/pair-code`), listar/revocar dispositivos (`devices`), administrar enlaces compartibles (`shares`), renombrar/borrar nodos Mesh, ver suscripciones Push y descargar backups (`admin/backup`). Los respaldos de la app (`backups`) los puede ver y descargar también un teléfono administrador (`phone-admin`).
- **Nodo Mesh (`role == "mesh-node"` o admin):** puede enviar `mesh/ingest`, `mesh/heartbeat` y gestionar *leases* (`mesh/lease/acquire`, `release`).
- **Teléfono vinculado (`role == "phone"`, token `niv_dev_*`):** puede leer datos, subir lecturas del sensor (`POST /api/nivela/entries`) y crear/borrar eventos del diario (`treatments`) y guardar su respaldo (`POST /api/nivela/backups`), pero **no** puede invitar dispositivos ni modificar nodos Mesh.

## Endpoints principales

### Núcleo nativo de Nivela (`src/api/nivela.rs` — siempre activo)
- `GET /health`
- `POST /api/nivela/entries` — Ingesta **push** nativa.
- `GET /api/nivela/overview?hours=24&low=70&high=180&token=...` — Última lectura, historial, eventos, métricas clínicas (TIR/GMI/CV), AGP 24 h, sensores activos, nodos Mesh y predicción (`forecast`, con `line: false` donde solo hay margen).
- `GET / PUT /api/nivela/settings` — `{"personalForecast": true}`: predecir con los últimos 30 días. Lo comparten la web y los teléfonos; con `changedMs` gana el cambio más reciente. Un nodo Mesh no puede cambiarlo.
- `PUT /api/nivela/calibrations` — Calibraciones del teléfono para las lecturas de los nodos (ver [MESH_API.md](MESH_API.md)).
- `GET /api/nivela/stream?token=...` — **Server-Sent Events (SSE)** en tiempo real.
- `GET /api/nivela/entries`, `GET /api/nivela/sensors`, `GET /api/nivela/report`, `GET /api/nivela/export.{csv,json}` — Consultas, reportes y exportaciones.
- `GET / POST /api/nivela/treatments`, `DELETE /api/nivela/treatments/{id}` — Comidas, insulina, ejercicio, notas y capilares.
- `GET /api/nivela/treatments/changes?since=<ms>` — Lo guardado o corregido (`changed`) y los ids de lo borrado (`deleted`) desde esa hora del servidor. Sin `since` solo responde `now`, la hora desde la que preguntar después. Así se entera un teléfono de lo que se cambió en la web.
- `GET / POST /api/nivela/shares`, `DELETE /api/nivela/shares/{token}` — Enlaces compartibles de solo lectura.
- `POST /api/nivela/devices/pair-code`, `POST /api/nivela/devices/redeem`, `GET / DELETE /api/nivela/devices` — Vinculación por QR y revocación de tokens.
- `POST /api/nivela/mesh/{ingest,heartbeat,lease/acquire,lease/release}`, `GET /api/nivela/mesh/{nodes,topology}`, `PATCH / DELETE /api/nivela/mesh/nodes/{id}` — Red Mesh (ver [MESH_API.md](MESH_API.md)).
- `GET /api/nivela/push/vapid-key`, `POST /api/nivela/push/{subscribe,unsubscribe,snooze,test}` — Alertas Web Push (ver [PUSH_API.md](PUSH_API.md)).
- `GET /api/nivela/admin/backup` — Respaldo SQLite WAL-safe en caliente (`VACUUM INTO`); ver `back/scripts/backup.sh`.
- `POST / GET /api/nivela/backups`, `GET /api/nivela/backups/{id}` — Respaldos que manda la app: un zip de hasta 64 MB. Se guardan en `<base>.backups/` (`data/nivela.backups/`), los últimos 7 de cada teléfono. `backup.sh` no los copia.

### Adaptadores desacoplados (`src/adapters/`)
- **Nightscout Push/Read** (`ENABLE_NIGHTSCOUT_ADAPTER=true|false`): `POST/GET /api/v1/entries` y `/api/v1/treatments` (con `count` y `find[...]`), `/sgv.json`, `/pebble`, `/api/v1/status.json`, `/api/v2/properties` y `/api/v3/*` de solo lectura (acepta `api-secret` en texto plano o SHA-1). Las respuestas salen de `core/glucose/src/nightscout.rs`, las mismas que da el servidor del teléfono.
- **Juggluco Legacy** (`ENABLE_JUGGLUCO_COMPAT=true|false`): `/juggluco/*`, `/x/stream` y poller opcional `JUGGLUCO_URL` (apagado por defecto).

## Variables de entorno

| Variable | Default | Descripción |
|---|---|---|
| `NIVELA_ADDR` | `0.0.0.0:8080` | Dirección de escucha HTTP |
| `NIVELA_DB_PATH` | `./data/nivela.db` | Archivo SQLite (modo WAL) |
| `NIVELA_API_SECRET` | *(vacío)* | Secreto maestro de administración (texto o SHA-1) |
| `NIVELA_ALLOW_OPEN_ADMIN` | `true` | Si no hay secreto, cualquiera es administrador. Con `false` el servidor no arranca sin secreto; la imagen de Docker lo trae así |
| `NIVELA_PUBLIC_READ` | `true` | Lectura sin token en red local |
| `NIVELA_WEB_DIST` | *(vacío)* | Ruta opcional a `web/dist` para servir el frontend |
| `NIVELA_TZ_OFFSET_HOURS` | `-6` | Zona horaria para agrupar el perfil AGP 24 h |
| `NIVELA_VAPID_SUBJECT` | `mailto:alerts@nivela.local` | Identificador `sub` para Web Push VAPID |
| `ENABLE_NIGHTSCOUT_ADAPTER` | `true` | Activa/desactiva `adapters/nightscout.rs` |
| `ENABLE_JUGGLUCO_COMPAT` | `true` | Activa/desactiva `adapters/juggluco_legacy.rs` |
| `JUGGLUCO_URL` | *(vacío)* | Poller temporal opcional (vacío = modo push puro) |

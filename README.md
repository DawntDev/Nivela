# Nivela

Plataforma abierta y multi-sensor para monitoreo continuo de glucosa (CGM): app Android en Jetpack Compose, núcleo compartido en Rust, backend central en Rust + SQLite, visor web PWA y nodos Mesh domésticos.

Compatible con toda la gama de sensores soportados por el motor base (FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air y más).

> Basado en [Juggluco](https://github.com/j-kaltes/Juggluco) (`GPLv3`). Es informativo y no sustituye el consejo de tu equipo médico.

---

## Estructura del monorepo

```text
Nivela/
├── app/          # App Android (com.dawnt.nivela, Kotlin + Compose + motor BLE/NFC)
├── core/         # Núcleo compartido en Rust + UniFFI (13 familias CGM + servidor HTTP embebido)
├── back/         # Backend central en Rust + Axum + SQLite WAL (SSE, Web Push, QR, Mesh, reportes)
├── web/          # Interfaz web PWA (React + TypeScript + Tailwind + Vite)
├── mesh/         # Nodos Mesh BLE pasivos (Windows, Linux/Pi, macOS, Android y diseño ESP32)
├── docs/         # Sitio de documentación en Astro 5 con recorridos en video y búsqueda
├── TODO.md       # Arquitectura detallada y estado por fases
└── LICENSE.txt   # Licencia GPLv3
```

---

## Dos formas de usar Nivela

### 1. Solo en tu teléfono (sin servidor propio)
Instala la app Android (`app/`). Empareja tu sensor y úsala de forma local con alarmas (incluso rompiendo modo silencio), historial de 30 días, AGP 24 h, predicción a 30 min, registro de comidas/insulina y base de alimentos con OCR.
Si quieres ver tu glucosa desde otro dispositivo en la misma red Wi-Fi, activa el **servidor embebido en Rust (`:17580`)** dentro de la pestaña **Hogar**: muestra un QR (`nivela://connect?...`) para otro teléfono Nivela y sirve un visor en vivo en `http://<ip-del-telefono>:17580`. También recibe nodos de la **Red Mesh** sin otro servidor: si el teléfono pierde el sensor, **Hoy** y las alarmas usan las lecturas del nodo (hoy, solo AiDEX X / LinX).

### 2. Con servidor propio (`back/` + `web/` + `mesh/`)
Ideal para historial ilimitado, acceso desde cualquier navegador/iPhone, enlaces compartibles de solo lectura para familia o médico, alertas Web Push y nodos Mesh por habitación.

1. **Levanta el servidor con Docker.** La imagen [`dawntdev/nivela`](https://hub.docker.com/r/dawntdev/nivela) (amd64 y arm64) ya trae la API y la web:
   ```bash
   mkdir -p ~/Nivela && cd ~/Nivela
   curl -fsSLO https://raw.githubusercontent.com/DawntDev/Nivela/master/docker-compose.yml
   (umask 077; set -C; echo "NIVELA_API_SECRET=$(openssl rand -hex 32)" > .env)   # más opciones en .env.example
   docker compose up -d
   ```
   Escucha en `:8088` (cámbialo con `NIVELA_PORT` en `.env`) y guarda el historial en `./data`. Colócalo detrás de tu reverse proxy HTTPS preferido (Traefik, Caddy, Nginx, Cloudflare Tunnel o Tailscale).

   Para compilar la imagen desde el código: `docker build -t dawntdev/nivela .`. Se publica sola en Docker Hub al subir una etiqueta `server-vX.Y.Z` igual a la versión de `back/Cargo.toml`.

2. **Vincula tu teléfono por QR:**
   Abre la web → **Configuración** → desbloquea con tu `NIVELA_API_SECRET` → genera un QR de un solo uso y escanéalo desde **Hogar** en la app Android. Cada teléfono recibe un token propio revocable que puede leer y subir lecturas/eventos. Si marcas **Permisos de administrador** al generar el QR (`role: phone-admin`), también puede invitar dispositivos y administrar nodos Mesh sin escribir el secreto.

---

## Compatibilidad

Además de su API nativa (`/api/nivela/*`), el backend incluye adaptadores opcionales (`ENABLE_NIGHTSCOUT_ADAPTER`, `ENABLE_JUGGLUCO_COMPAT`) para clientes compatibles con Nightscout y Juggluco Uploader.

## Documentación por módulo

- [TODO.md](TODO.md) — Arquitectura completa y plan por fases
- [back/README.md](back/README.md) — Variables de entorno, API nativa, permisos y respaldos
- [back/MESH_API.md](back/MESH_API.md) — Contrato HTTP del coordinador Mesh y emparejado por QR
- [back/PUSH_API.md](back/PUSH_API.md) — Contrato Web Push (VAPID + RFC 8291)
- [core/README.md](core/README.md) — `nivela-core` (Rust + UniFFI + 13 drivers CGM)
- [mesh/README.md](mesh/README.md) — Instalación nativa de nodos Mesh sin Docker

## Licencia

Nivela es software libre con licencia [GPLv3](LICENSE.txt). Es informativo y no sustituye el consejo de tu equipo médico.

- La app Android se basa en [Juggluco](https://github.com/j-kaltes/Juggluco), de Jaap Korthals Altes (GPLv3).
- Los productos vienen de [Open Food Facts](https://world.openfoodfacts.org), base abierta con licencia ODbL. Los alimentos sencillos son de USDA.

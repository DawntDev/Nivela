<p align="center">
  <a href="https://dawntdev.github.io/nivela/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="brand/propuestas/pico/nivela-lockup-dark.svg">
      <img src="brand/propuestas/pico/nivela-lockup.svg" alt="Nivela" width="360">
    </picture>
  </a>
</p>

<h3 align="center">Tu glucosa en el teléfono, el reloj, la web y toda la casa</h3>

<p align="center">
  App Android y de reloj, servidor propio y nodos Bluetooth para sensores de glucosa (CGM).<br>
  Código abierto, y tus datos se quedan contigo.
</p>

<p align="center">
  <a href="https://dawntdev.github.io/nivela/descargas#app"><img src="https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fraw.githubusercontent.com%2FDawntDev%2FNivela%2Fmaster%2Fapp%2Fphone%2Fbuild.gradle&search=versionName%20%27(%5B0-9.%5D%2B)%27&replace=v%241&label=App&logo=android&style=for-the-badge&labelColor=0C1452&color=1F3BFF&logoColor=white" alt="Versión de la app"></a>
  <a href="https://hub.docker.com/r/dawntdev/nivela"><img src="https://img.shields.io/docker/v/dawntdev/nivela?sort=semver&label=Docker&logo=docker&style=for-the-badge&labelColor=0C1452&color=1F3BFF&logoColor=white" alt="Versión de la imagen Docker"></a>
  <a href="https://dawntdev.github.io/nivela/descargas#mesh"><img src="https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fraw.githubusercontent.com%2FDawntDev%2FNivela%2Fmaster%2Fmesh%2FCargo.toml&search=version%20%3D%20%22(%5B0-9.%5D%2B)%22&replace=v%241&label=Mesh&logo=bluetooth&style=for-the-badge&labelColor=0C1452&color=1F3BFF&logoColor=white" alt="Versión de la Mesh"></a>
</p>

<p align="center">
  <a href="https://github.com/DawntDev/Nivela/actions/workflows/core-ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/DawntDev/Nivela/core-ci.yml?branch=master&label=pruebas&style=flat-square&labelColor=0C1452" alt="Estado de las pruebas"></a>
  <a href="https://hub.docker.com/r/dawntdev/nivela"><img src="https://img.shields.io/docker/pulls/dawntdev/nivela?label=descargas%20Docker&color=1F3BFF&style=flat-square&labelColor=0C1452" alt="Descargas en Docker Hub"></a>
  <a href="https://hub.docker.com/r/dawntdev/nivela/tags"><img src="https://img.shields.io/docker/image-size/dawntdev/nivela/latest?label=imagen&color=1F3BFF&style=flat-square&labelColor=0C1452" alt="Tamaño de la imagen"></a>
  <a href="LICENSE.txt"><img src="https://img.shields.io/github/license/DawntDev/Nivela?label=licencia&color=1F3BFF&style=flat-square&labelColor=0C1452" alt="Licencia GPLv3"></a>
</p>

<p align="center">
  <a href="https://dawntdev.github.io/nivela/empezar"><b>Empezar</b></a> ·
  <a href="https://dawntdev.github.io/nivela/descargas">Descargas</a> ·
  <a href="https://dawntdev.github.io/nivela/sensores">Sensores</a> ·
  <a href="https://dawntdev.github.io/nivela/recorridos">Recorridos en video</a> ·
  <a href="https://dawntdev.github.io/nivela/preguntas">Preguntas</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme-dark.webp">
    <img src=".github/assets/readme-light.webp" alt="Nivela en la web, en el teléfono y en el reloj, con datos de demostración" width="100%">
  </picture>
</p>

## Qué incluye

- 📱 **App Android.** Alarmas que suenan aunque el teléfono esté en silencio, predicción a 30 minutos, registro de comidas e insulina, y alimentos con OCR.
- ⌚ **Reloj (Wear OS, en pruebas).** Tu glucosa en la esfera, la gráfica, las alarmas y el registro de comida, insulina y ejercicio.
- 🖥️ **Servidor propio.** Historial ilimitado, visor web, enlaces de solo lectura y alertas Web Push.
- 📡 **Red Mesh.** Una PC, una Raspberry Pi, un Android viejo o un ESP32 escuchan el sensor desde otra habitación.
- 🩸 **Sensores.** FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air y [más](https://dawntdev.github.io/nivela/sensores).

> Nivela es informativo y no sustituye el consejo de tu equipo médico. Se basa en [Juggluco](https://github.com/j-kaltes/Juggluco) (GPLv3).

## Dos formas de usar Nivela

### 1. Solo en tu teléfono (sin servidor propio)
Instala la app Android: descarga `nivela-phone.apk` de la versión `app-v*` más reciente en [Releases](https://github.com/DawntDev/nivela/releases). Si tienes un reloj con Wear OS, instala en él `nivela-watch.apk` y su esfera, `nivela-face.apk`. Empareja tu sensor y úsala de forma local con alarmas (incluso rompiendo modo silencio), historial de 30 días, AGP 24 h, predicción a 30 min, registro de comidas/insulina y base de alimentos con OCR.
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

## Estructura del monorepo

```text
Nivela/
├── app/          # App Android (Kotlin + Compose + motor BLE/NFC), reloj Wear OS y su esfera
├── core/         # Núcleo compartido en Rust + UniFFI (13 familias CGM + servidor HTTP embebido)
├── back/         # Backend central en Rust + Axum + SQLite WAL (SSE, Web Push, QR, Mesh, reportes)
├── web/          # Interfaz web PWA (React + TypeScript + Tailwind + Vite)
├── mesh/         # Nodos Mesh BLE pasivos (Windows, Linux/Pi, macOS, Android y ESP32)
├── docs/         # Sitio de documentación en Astro 5 con recorridos en video y búsqueda
├── TODO.md       # Arquitectura detallada y estado por fases
└── LICENSE.txt   # Licencia GPLv3
```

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

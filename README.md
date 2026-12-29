# Nivela

Interfaz moderna y ecosistema abierto sobre **Juggluco** para monitorear glucosa en tiempo real desde cualquier sensor compatible (FreeStyle Libre 2/2+/3/3+, Dexcom G7/ONE+, Sibionics, AiDEX X / LinX, Accu-Chek SmartGuide, CareSens Air, etc.).

> Basado en [Juggluco](https://github.com/j-kaltes/Juggluco) (GPLv3). Se conserva toda la compatibilidad multi-sensor del motor original.

## Estructura del repositorio

```text
Nivela/
├── app/          # App Android + motor C++ (Juggluco completo, todos los sensores)
├── back/         # Espacio reservado para el backend propio (hoy se usa el Web Server de Juggluco :17580)
├── web/          # Interfaz web moderna de Nivela (React + TypeScript + Tailwind + Vite)
├── ROADMAP.md    # Plan de evolución (incluyendo Modo Mesh doméstico y backend dedicado)
└── LICENSE.txt   # Licencia GPLv3
```

## Inicio rápido (Interfaz Web)

1. Instala dependencias, escribe la dirección de tu servidor Nivela en `web/.env` y levanta el frontend:
   ```bash
   cd web
   pnpm install
   cp .env.example .env   # y pon tu dirección en NIVELA_URL
   pnpm dev
   ```
2. Abre la URL local en tu navegador. Sin `NIVELA_URL` arranca en **Modo Demo**. La dirección no se puede cambiar desde la página: se edita `web/.env` y se vuelve a compilar.

## Ver desde cualquier dispositivo / compartir

- **Misma red Wi-Fi:** abre `http://<IP-de-tu-PC-o-servidor>:5173` (o la versión compilada de `web/dist`) apuntando al servidor de Juggluco.
- **Fuera de casa (iPhone, familia, médico):** puedes exponer el puerto `17580` de Juggluco (o `juggluco-server` en Linux) mediante Tailscale / Cloudflare Tunnel / reverse proxy HTTPS y abrir **Nivela Web** desde cualquier navegador.

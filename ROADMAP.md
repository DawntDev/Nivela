# Nivela — Roadmap

## Fase 1 — Base y visor web conectado a Juggluco (actual)
- [x] Reestructuración del monorepo en `app/`, `back/` y `web/` manteniendo 100% de compatibilidad multi-sensor de Juggluco.
- [x] Visor web moderno (`web/`) en React + TypeScript + Tailwind conectado directamente al Web Server integrado de Juggluco (`/sgv.json`, `/pebble`, `/x/stream`, `/api/v1/treatments`).
- [x] Soporte para `mg/dL` y `mmol/L`, gráfica interactiva (`3h`, `6h`, `12h`, `24h`, `7d`), métricas clínicas (TIR, promedio, GMI, CV), eventos y reporte imprimible.

## Fase 2 — Conectividad y experiencia en la app (`app/`)
- [ ] Embebido opcional del build de `web/` dentro de `app/Common/src/main/cpp/net/watchserver/viewer.html` para servir la interfaz directo desde el teléfono.
- [ ] Personalización gradual de la app Android conservando toda la gama de sensores de Juggluco.

## Fase 3 — Backend propio (`back/`, Rust o Go)
- [ ] Servidor ligero en **Rust** o **Go** para recibir lecturas push desde Juggluco (compatible con Nightscout Uploader y Mirror) y persistir historial a largo plazo.
- [ ] Enlaces compartibles de solo lectura con expiración/revocación para familia y médicos.
- [ ] Streaming en tiempo real (WebSockets / SSE) y alertas configurables.

## Fase 4 — Red Mesh doméstica (Multi-dispositivo / Relay) 💡
- [ ] **Nodos receptores en casa (Mesh BLE / Relay):** permitir que múltiples dispositivos en el hogar (teléfonos secundarios, tablets, Raspberry Pi / ESP32 / PCs) capten la señal BLE del sensor o hagan *relay* de las lecturas hacia el servidor central de Nivela.
- [ ] **Deduplicación y consenso por timestamp + ID de sensor:** aunque varios dispositivos capten la misma lectura simultáneamente, el servidor consolida una sola línea de tiempo limpia y prioriza la mejor señal/fuente activa.
- [ ] **Sincronización para todos los miembros de la casa:** todos los dispositivos conectados reciben actualizaciones en vivo sin zonas muertas de Bluetooth cuando la persona se mueve por la casa.
- [ ] **Agnóstico al sensor:** compatible con toda la gama de sensores soportados (Libre, Dexcom, Sibionics, AiDEX X / LinX, Accu-Chek, etc.).

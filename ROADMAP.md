# Nivela — Roadmap

El seguimiento detallado de arquitectura, checklist y estado actual por fase vive en **[TODO.md](TODO.md)**.

## Resumen de fases

- **✅ Fase 0 — Base operativa:** monorepo multi-sensor (`app/`, `back/`, `web/`) sobre Juggluco (`GPLv3`).
- **✅ Fase 1 — Backend central en Rust (`back/`):** Axum + SQLite WAL, SSE en tiempo real, reportes/exportación CSV/JSON, enlaces compartibles, Web Push (VAPID), backups WAL-safe y permisos separados (admin / mesh / teléfono).
- **✅ Fase 2 — Web PWA (`web/`):** identidad visual Pico, gráfica interactiva con predicción a 30 min, AGP 24 h, eventos, modo mesita, vinculación por QR y alertas Web Push.
- **✅ Fase 3 — Red Mesh doméstica (`mesh/`):** nodos BLE pasivos en Rust (Windows, Linux/Pi, macOS) y Android + coordinación *leader handoff* y diseño ESP32 (`esp-rs`).
- **📱 Fase 4 — App Android (`app/`) y núcleo Rust (`core/`):** paquete `com.dawnt.nivela`, UI 100 % Compose, servidor HTTP embebido en Rust (`:17580`), 13 familias de protocolos portadas a `nivela-core`, base de alimentos por país + OCR con *diff* y alarmas DND.
- **🔧 Fase 4.5 — Corte final de código heredado:** conectar el motor BLE/GATT y almacenamiento local a `nivela-core` para retirar el código Java/C++ legado detrás de `NivelaBridge.kt`.
- **🍎 Fase 5 — App nativa de iOS (`ios/`):** Swift + SwiftUI + `NivelaCore.xcframework` (Widgets, Live Activities/Dynamic Island y CoreBluetooth).
- **🌐 Fase 6 — Acceso remoto endurecido:** publicación segura fuera de la LAN (Cloudflare Tunnel + Access o VPN privada).

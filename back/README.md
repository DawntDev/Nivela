# Nivela Backend (`back/`)

Por ahora, **Nivela** utiliza directamente el servidor HTTP/HTTPS que ya viene integrado en **Juggluco**:
- En el teléfono: `app/Common/src/main/cpp/net/watchserver/` (puerto `17580`)
- En servidor Linux headless: `app/Common/src/main/cpp/cmdline/` (`juggluco-server`)

Esta carpeta queda preparada para la futura implementación del backend dedicado de Nivela (en **Go** o **Rust**) con:
- Ingesta multi-sensor (Nightscout Uploader / Juggluco Mirror)
- Persistencia de largo plazo y enlaces compartibles para familiares/médicos
- **Modo Mesh doméstico** (múltiples dispositivos en casa captando y reenviando lecturas con deduplicación centralizada; ver `../ROADMAP.md`)

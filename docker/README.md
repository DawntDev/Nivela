# Nivela server

Self-hosted server and web app for [Nivela](https://github.com/DawntDev/Nivela), an open continuous glucose monitoring platform. One container, one SQLite database. Runs on `amd64` and `arm64` (64-bit Raspberry Pi).

> Nivela is informational and does not replace medical advice.

## Quick start

```bash
docker run -d --name nivela --restart unless-stopped \
  -p 8088:8080 \
  -e NIVELA_API_SECRET="$(openssl rand -hex 32)" \
  -v nivela-data:/data \
  dawntdev/nivela
```

Open `http://SERVER-IP:8088`. To see the secret you need to unlock the settings:

```bash
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' nivela | grep NIVELA_API_SECRET
```

Save it in your password manager: pass the same value if you recreate the container.

The image has no shell, so `docker exec -it nivela bash` does not work. Use `docker logs nivela` to see what the server is doing.

## Docker Compose

```yaml
services:
  nivela:
    image: dawntdev/nivela:latest
    container_name: nivela
    restart: unless-stopped
    ports:
      - "8088:8080"
    environment:
      NIVELA_API_SECRET: paste-your-secret-here
      NIVELA_TZ_OFFSET_HOURS: -6
    volumes:
      - ./data:/data
```

Update with `docker compose pull && docker compose up -d`. Your data stays in the volume.

## Environment variables

| Variable | Default | Description |
|---|---|---|
| `NIVELA_API_SECRET` | *(required)* | Master admin key. The container does not start without it. |
| `NIVELA_PUBLIC_READ` | `true` | Anyone who can reach the server can read your glucose. Set to `false` on shared networks or the internet. |
| `NIVELA_TZ_OFFSET_HOURS` | `-6` | Hours from UTC, used by the 24 h pattern and reports. |
| `NIVELA_LOW_LIMIT` / `NIVELA_HIGH_LIMIT` | `70` / `180` | Time-in-range limits in mg/dL. |
| `NIVELA_VAPID_SUBJECT` | `mailto:alerts@nivela.local` | Contact sent to the Web Push services. |
| `NIVELA_VAPID_PRIVATE_KEY` | *(generated)* | Signs push alerts. Leave it unset. |
| `ENABLE_NIGHTSCOUT_ADAPTER` | `true` | Nightscout-compatible API. |
| `ENABLE_JUGGLUCO_COMPAT` | `true` | Juggluco-compatible routes. |
| `JUGGLUCO_URL`, `JUGGLUCO_SECRET`, `JUGGLUCO_POLL_SECONDS` | *(off)*, *(empty)*, `30` | Copy readings from an existing Juggluco server. |

## Data

Everything lives in `/data/nivela.db`. Do not copy that file while the server is running; take a safe copy instead:

```bash
docker exec nivela nivela-back backup /data/backup.db
docker cp nivela:/data/backup.db .
```

## HTTPS

The container speaks plain HTTP. Put it behind a reverse proxy (Caddy, Traefik, Nginx, Cloudflare Tunnel, Tailscale) to get browser notifications and QR pairing.

## License

[GPL-3.0](https://github.com/DawntDev/Nivela/blob/master/LICENSE.txt)

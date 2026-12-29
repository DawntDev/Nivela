#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para macOS como LaunchAgent en segundo plano + mini CLI `nivela`.
# Uso:
#   bash install-macos.sh --server https://nivela.example.com --code "CODIGO6"
REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
SERVER="https://nivela.example.com"
CODE=""
TOKEN=""
NODE_ID="$(scutil --get LocalHostName 2>/dev/null || hostname | tr '[:upper:]' '[:lower:]')"
NODE_NAME=""
ROOM=""
WATCH_SENSORS=""
LOCAL_BINARY=""
UNINSTALL=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --server) SERVER="$2"; shift 2 ;;
    --code) CODE="$2"; shift 2 ;;
    --token|--secret) TOKEN="$2"; shift 2 ;;
    --node-id) NODE_ID="$2"; shift 2 ;;
    --name) NODE_NAME="$2"; shift 2 ;;
    --room) ROOM="$2"; shift 2 ;;
    --watch-sensor) WATCH_SENSORS="$2"; shift 2 ;;
    --binary) LOCAL_BINARY="$2"; shift 2 ;;
    --uninstall) UNINSTALL=true; shift ;;
    *) echo "Opción desconocida: $1" >&2; exit 1 ;;
  esac
done

PLIST="$HOME/Library/LaunchAgents/dev.dawnt.nivela-mesh.plist"
BIN_DIR="$HOME/.local/bin"
DATA_DIR="$HOME/Library/Application Support/NivelaMesh"

if [[ "$UNINSTALL" == "true" ]]; then
  launchctl unload "$PLIST" 2>/dev/null || true
  rm -rf "$PLIST" "$BIN_DIR/nivela-mesh" "$BIN_DIR/nivela" "$DATA_DIR"
  echo "Nivela Mesh desinstalado sin dejar rastro."
  exit 0
fi

mkdir -p "$BIN_DIR" "$DATA_DIR" "$HOME/Library/LaunchAgents"

ARCH="$(uname -m)"
case "$ARCH" in
  arm64) ASSET="nivela-mesh-macos-arm64" ;;
  x86_64) ASSET="nivela-mesh-macos-x86_64" ;;
  *) echo "Arquitectura macOS no soportada: $ARCH" >&2; exit 1 ;;
esac

if [[ -n "$LOCAL_BINARY" ]]; then
  cp "$LOCAL_BINARY" "$BIN_DIR/nivela-mesh"
else
  URL="https://github.com/${REPO}/releases/latest/download/${ASSET}"
  echo "Descargando ${URL}..."
  curl -fSL "$URL" -o "$BIN_DIR/nivela-mesh"
fi
chmod +x "$BIN_DIR/nivela-mesh"

SERVER="${SERVER%/}"

if [[ -n "$CODE" ]]; then
  echo "Canjeando código de vinculación Mesh en ${SERVER}..."
  CLEAN_CODE="$(echo "$CODE" | tr '[:lower:]' '[:upper:]' | tr -d '[:space:]')"
  RESP="$(curl -fsS -X POST "${SERVER}/api/nivela/devices/redeem" \
    -H "Content-Type: application/json" \
    -d "{\"code\":\"${CLEAN_CODE}\"}")"
  ROLE="$(echo "$RESP" | sed -n 's/.*"role":"\([^"]*\)".*/\1/p')"
  if [[ "$ROLE" != "mesh-node" ]]; then
    echo "Error: el código corresponde a '${ROLE}', no a un Nodo Mesh." >&2
    exit 1
  fi
  TOKEN="$(echo "$RESP" | sed -n 's/.*"deviceToken":"\([^"]*\)".*/\1/p')"
  if [[ -z "$ROOM" ]]; then
    ROOM="$(echo "$RESP" | sed -n 's/.*"room":"\([^"]*\)".*/\1/p')"
  fi
  if [[ -z "$NODE_NAME" ]]; then
    NODE_NAME="$(echo "$RESP" | sed -n 's/.*"label":"\([^"]*\)".*/\1/p')"
  fi
fi

if [[ "$TOKEN" != niv_dev_* ]]; then
  echo "Error: se requiere un token de Nodo Mesh (--token niv_dev_...) o un código (--code CODIGO6). El secreto maestro de administrador no se acepta en nodos Mesh." >&2
  exit 1
fi

if [[ -z "$NODE_NAME" ]]; then
  NODE_NAME="$(scutil --get ComputerName 2>/dev/null || hostname)"
fi

cat > "${DATA_DIR}/config.env" <<EOF
NIVELA_SERVER=${SERVER}
NIVELA_API_SECRET=${TOKEN}
NIVELA_NODE_ID=${NODE_ID}
NIVELA_NODE_NAME=${NODE_NAME}
NIVELA_ROOM=${ROOM}
EOF
chmod 0600 "${DATA_DIR}/config.env"

cat > "$PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>dev.dawnt.nivela-mesh</string>
  <key>ProgramArguments</key>
  <array>
    <string>${BIN_DIR}/nivela-mesh</string>
  </array>
  <key>EnvironmentVariables</key>
  <dict>
    <key>NIVELA_SERVER</key><string>${SERVER}</string>
    <key>NIVELA_API_SECRET</key><string>${TOKEN}</string>
    <key>NIVELA_NODE_ID</key><string>${NODE_ID}</string>
    <key>NIVELA_NODE_NAME</key><string>${NODE_NAME}</string>
    <key>NIVELA_ROOM</key><string>${ROOM}</string>
    <key>NIVELA_WATCH_SENSORS</key><string>${WATCH_SENSORS}</string>
    <key>NIVELA_SPOOL_PATH</key><string>${DATA_DIR}/spool.jsonl</string>
  </dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>${DATA_DIR}/stdout.log</string>
  <key>StandardErrorPath</key><string>${DATA_DIR}/stderr.log</string>
</dict>
</plist>
EOF

cat > "${BIN_DIR}/nivela" <<'CLIEOF'
#!/usr/bin/env bash
set -euo pipefail

PLIST="$HOME/Library/LaunchAgents/dev.dawnt.nivela-mesh.plist"
BIN_DIR="$HOME/.local/bin"
DATA_DIR="$HOME/Library/Application Support/NivelaMesh"
ENV_FILE="${DATA_DIR}/config.env"
CMD="${1:-help}"
shift || true

show_help() {
  cat <<'EOF'

Nivela Mesh CLI
  nivela status            Muestra si el nodo corre y cuándo llegó su último pulso al servidor
  nivela log [-f] [-n 50]  Muestra los logs del nodo (-f para seguir en vivo)
  nivela start             Inicia el agente
  nivela stop              Detiene el agente
  nivela restart           Reinicia el agente
  nivela deactivate        Detiene y borra por completo Nivela Mesh sin dejar rastro

EOF
}

load_env() {
  if [[ ! -r "$ENV_FILE" ]]; then
    echo "Nivela Mesh no está configurado en este equipo." >&2
    exit 1
  fi
  set -a
  # shellcheck disable=SC1090
  source "$ENV_FILE"
  set +a
}

case "$CMD" in
  status)
    load_env
    echo ""
    echo "=== Nivela Mesh Status ==="
    echo "  Nodo:       ${NIVELA_NODE_NAME:-$NIVELA_NODE_ID} (${NIVELA_NODE_ID})"
    [[ -n "${NIVELA_ROOM:-}" ]] && echo "  Habitación: ${NIVELA_ROOM}"
    echo "  Servidor:   ${NIVELA_SERVER}"
    if pgrep -x nivela-mesh >/dev/null 2>&1; then
      echo "  Proceso:    Corriendo (PID $(pgrep -x nivela-mesh | head -n1))"
    else
      echo "  Proceso:    Detenido"
    fi
    JSON="$(curl -fsS --max-time 8 -H "api-secret: ${NIVELA_API_SECRET}" "${NIVELA_SERVER}/api/nivela/mesh/nodes" 2>/dev/null || true)"
    if [[ -z "$JSON" ]]; then
      echo "  En server:  No se pudo consultar el servidor"
    elif command -v python3 >/dev/null 2>&1; then
      python3 - "$NIVELA_NODE_ID" "$JSON" <<'PY'
import sys, json, time
from datetime import datetime
node_id, raw = sys.argv[1], sys.argv[2]
nodes = json.loads(raw)
mine = next((n for n in nodes if n.get("nodeId") == node_id), None)
if not mine:
    print("  En server:  Conectado, pero este nodo aún no ha enviado pulso")
else:
    last_ms = int(mine.get("lastSeenMs", 0))
    age = max(0, int(time.time() - last_ms / 1000))
    age_txt = f"hace {age} s" if age < 60 else (f"hace {age // 60} min" if age < 3600 else f"hace {age // 3600} h")
    dt = datetime.fromtimestamp(last_ms / 1000).strftime("%Y-%m-%d %H:%M:%S")
    print(f"  En server:  Sí llegó ({'en línea' if age <= 90 else 'sin señal reciente'})")
    print(f"  Últ. pulso: {dt} ({age_txt})")
    if mine.get("lastSensorId"):
        rssi = f" · {mine['lastRssi']} dBm" if mine.get("lastRssi") is not None else ""
        print(f"  Sensor:     {mine['lastSensorId']}{rssi}")
    if mine.get("entriesIngested") is not None:
        print(f"  Lecturas:   {mine['entriesIngested']} recibidas")
PY
    fi
    echo ""
    ;;
  log|logs)
    tail "$@" "${DATA_DIR}/stderr.log" "${DATA_DIR}/stdout.log" 2>/dev/null || echo "Aún no hay logs."
    ;;
  start)
    launchctl load -w "$PLIST" 2>/dev/null || true
    echo "Nivela Mesh iniciado."
    ;;
  stop)
    launchctl unload "$PLIST" 2>/dev/null || true
    echo "Nivela Mesh detenido."
    ;;
  restart)
    launchctl unload "$PLIST" 2>/dev/null || true
    launchctl load -w "$PLIST"
    echo "Nivela Mesh reiniciado."
    ;;
  deactivate|uninstall)
    launchctl unload "$PLIST" 2>/dev/null || true
    rm -rf "$PLIST" "$BIN_DIR/nivela-mesh" "$DATA_DIR" "$BIN_DIR/nivela"
    echo "Nivela Mesh desactivado y borrado por completo (agente, binarios, config y logs)."
    echo "Tip: si quieres invalidar también su token en el servidor, revócalo desde la web o la app."
    ;;
  *)
    show_help
    ;;
esac
CLIEOF
chmod 0755 "${BIN_DIR}/nivela"

# Asegurar ~/.local/bin en PATH de zsh si aún no está
if [[ -f "$HOME/.zshrc" ]] && ! grep -q '\.local/bin' "$HOME/.zshrc"; then
  echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$HOME/.zshrc"
fi

launchctl unload "$PLIST" 2>/dev/null || true
launchctl load -w "$PLIST"
echo ""
echo "Nivela Mesh activo como LaunchAgent en macOS."
echo "  nivela status      Ver si llegó al servidor y cuándo fue el último pulso"
echo "  nivela log -f      Ver los logs en vivo"
echo "  nivela deactivate  Desinstalar por completo sin dejar rastro"

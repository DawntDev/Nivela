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
  MESH_TAG="$(curl -fsSL -H 'User-Agent: nivela-mesh-installer' "https://api.github.com/repos/${REPO}/releases?per_page=30" 2>/dev/null \
    | grep -oE '"tag_name":[[:space:]]*"mesh-v[^"]+"' | head -n 1 | sed -E 's/.*"([^"]+)"$/\1/' || true)"
  if [[ -n "$MESH_TAG" ]]; then
    URL="https://github.com/${REPO}/releases/download/${MESH_TAG}/${ASSET}"
  else
    URL="https://github.com/${REPO}/releases/latest/download/${ASSET}"
  fi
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

if [[ -t 1 && -z "${NO_COLOR:-}" ]]; then
  R=$'\033[0m'; B=$'\033[1m'; DIM=$'\033[2m'
  RED=$'\033[31m'; GRN=$'\033[32m'; YEL=$'\033[33m'; BLU=$'\033[34m'; CYN=$'\033[36m'
else
  R=""; B=""; DIM=""; RED=""; GRN=""; YEL=""; BLU=""; CYN=""
fi

banner() {
  local sub="${1:-mesh}"
  printf "\n  ${CYN}╭────────────────────────────────────────────╮${R}\n"
  printf "  ${CYN}│${R}  ${B}${BLU}n${R}  ${B}nivela${R} ${CYN}%-32s│${R}\n" "$sub"
  printf "  ${CYN}╰────────────────────────────────────────────╯${R}\n\n"
}

row() {
  printf "  ${DIM}%-12s${R}%s\n" "$1" "$2"
}

show_help() {
  banner "cli"
  printf "  ${B}Comandos disponibles${R}\n\n"
  printf "  ${CYN}nivela status${R}            Estado del nodo y último pulso en el servidor\n"
  printf "  ${CYN}nivela log [-f] [-n 50]${R}  Ver los logs (-f para seguir en vivo)\n"
  printf "  ${CYN}nivela start${R}             Iniciar el agente\n"
  printf "  ${CYN}nivela stop${R}              Detener el agente\n"
  printf "  ${CYN}nivela restart${R}           Reiniciar el agente\n"
  printf "  ${CYN}nivela update${R}            Actualizar binario y CLI conservando tu configuración\n"
  printf "  ${RED}nivela deactivate${R}        Desinstalar por completo sin dejar rastro\n\n"
}

load_env() {
  if [[ ! -r "$ENV_FILE" ]]; then
    printf "\n  ${RED}✗ Nivela Mesh no está configurado en este equipo.${R}\n\n" >&2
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
    banner "mesh status"
    PID="$(pgrep -x nivela-mesh | head -n1 || true)"
    STATE="$([[ -n "$PID" ]] && echo active || echo stopped)"
    JSON="$(curl -fsS --max-time 8 -H "api-secret: ${NIVELA_API_SECRET}" "${NIVELA_SERVER}/api/nivela/mesh/nodes" 2>/dev/null || true)"
    if [[ -n "$JSON" ]] && command -v python3 >/dev/null 2>&1; then
      python3 - "$NIVELA_NODE_ID" "$STATE" "$JSON" "$GRN" "$YEL" "$RED" "$CYN" "$DIM" "$R" <<'PY'
import sys, json, time
from datetime import datetime
node_id, state, raw, GRN, YEL, RED, CYN, DIM, R = sys.argv[1:10]
nodes = json.loads(raw)
mine = next((n for n in nodes if n.get("nodeId") == node_id), None)
if not mine:
    print(f"  {YEL}▲ Corriendo · esperando el primer pulso en el servidor{R}" if state == "active" else f"  {RED}✗ Detenido · aún no reporta al servidor{R}")
else:
    last_ms = int(mine.get("lastSeenMs", 0))
    age = max(0, int(time.time() - last_ms / 1000))
    age_txt = f"hace {age} s" if age < 60 else (f"hace {age // 60} min" if age < 3600 else f"hace {age // 3600} h")
    dt = datetime.fromtimestamp(last_ms / 1000).strftime("%Y-%m-%d %H:%M:%S")
    if state == "active" and age <= 90:
        print(f"  {GRN}● En línea · llegó al servidor {age_txt}{R}")
    else:
        print(f"  {YEL}▲ Último pulso {age_txt}{R}")
    print(f"\n  {DIM}{'Últ. pulso':<12}{R}{GRN if age <= 90 else YEL}{dt} ({age_txt}){R}")
    if mine.get("lastSensorId"):
        rssi = mine.get("lastRssi")
        sig = ""
        if rssi is not None:
            q = "excelente" if rssi >= -60 else ("buena" if rssi >= -75 else "débil")
            sig = f" · {rssi} dBm · {q}"
        print(f"  {DIM}{'Sensor':<12}{R}{mine['lastSensorId']}{sig}")
    relayed = mine.get("entriesRelayed") if mine.get("entriesRelayed") is not None else mine.get("entriesIngested")
    if relayed is not None:
        print(f"  {DIM}{'Lecturas':<12}{R}{relayed} enviadas")
PY
    elif [[ -z "$JSON" ]]; then
      printf "  ${RED}✗ Sin conexión con el servidor${R}\n"
    fi
    echo ""
    row "Nodo" "${NIVELA_NODE_NAME:-$NIVELA_NODE_ID} (${NIVELA_NODE_ID})"
    [[ -n "${NIVELA_ROOM:-}" ]] && row "Habitación" "${NIVELA_ROOM}"
    row "Servidor" "${CYN}${NIVELA_SERVER}${R}"
    if [[ -n "$PID" ]]; then
      row "Proceso" "${GRN}✓ Corriendo (PID ${PID})${R}"
    else
      row "Proceso" "${RED}✗ Detenido${R}"
    fi
    echo ""
    ;;
  log|logs)
    banner "logs"
    tail "$@" "${DATA_DIR}/stderr.log" "${DATA_DIR}/stdout.log" 2>/dev/null || printf "  ${YEL}▲ Aún no hay logs.${R}\n"
    ;;
  start)
    launchctl load -w "$PLIST" 2>/dev/null || true
    printf "  ${GRN}✓ Nivela Mesh iniciado.${R}\n"
    ;;
  stop)
    launchctl unload "$PLIST" 2>/dev/null || true
    printf "  ${YEL}○ Nivela Mesh detenido.${R}\n"
    ;;
  restart)
    launchctl unload "$PLIST" 2>/dev/null || true
    launchctl load -w "$PLIST"
    printf "  ${GRN}✓ Nivela Mesh reiniciado.${R}\n"
    ;;
  update)
    load_env
    banner "update"
    REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
    OLD_VER="$("${BIN_DIR}/nivela-mesh" --version 2>/dev/null || true)"
    [[ -n "$OLD_VER" ]] && row "Actual" "$OLD_VER"
    TMP_SCRIPT="$(mktemp)"
    printf "  ${CYN}› Descargando último binario y CLI...${R}\n"
    if ! curl -fsSL "https://raw.githubusercontent.com/${REPO}/master/mesh/scripts/install-macos.sh" -o "$TMP_SCRIPT"; then
      rm -f "$TMP_SCRIPT"
      printf "  ${RED}✗ No se pudo descargar el actualizador.${R}\n\n" >&2
      exit 1
    fi
    bash "$TMP_SCRIPT" --server "$NIVELA_SERVER" --token "$NIVELA_API_SECRET" --node-id "$NIVELA_NODE_ID" --name "${NIVELA_NODE_NAME:-}" --room "${NIVELA_ROOM:-}"
    rm -f "$TMP_SCRIPT"
    NEW_VER="$("${BIN_DIR}/nivela-mesh" --version 2>/dev/null || true)"
    printf "  ${GRN}✓ Actualizado correctamente${NEW_VER:+ ($NEW_VER)}${R}\n\n"
    ;;
  deactivate|uninstall)
    banner "deactivate"
    launchctl unload "$PLIST" 2>/dev/null || true
    printf "  ${GRN}✓ LaunchAgent detenido${R}\n"
    rm -rf "$PLIST" "$BIN_DIR/nivela-mesh" "$DATA_DIR" "$BIN_DIR/nivela"
    printf "  ${GRN}✓ Binarios, configuración, spool y CLI borrados sin rastro${R}\n\n"
    printf "  ${DIM}Tip: si quieres invalidar también su token en el servidor, revócalo en la web o la app.${R}\n\n"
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
echo "  nivela update      Actualizar binario y CLI sin reconfigurar"
echo "  nivela deactivate  Desinstalar por completo sin dejar rastro"

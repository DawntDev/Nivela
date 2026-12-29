#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para Linux (PC, laptop, Raspberry Pi) como servicio systemd + mini CLI `nivela`.
# Uso:
#   sudo bash install-linux.sh --server https://nivela.example.com --code "CODIGO6"
#   sudo bash install-linux.sh --server https://nivela.example.com --token "niv_dev_..."
# Opcional:
#   --binary /ruta/a/nivela-mesh   (instala un binario local en vez de bajarlo de GitHub Releases)
#   --node-id pc-oficina
#   --name "PC Oficina"
#   --room "Oficina"
#   --watch-sensor x22000DEMO1
#   --relay-addr 0.0.0.0:17585
#   --uninstall

REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
SERVER="https://nivela.example.com"
CODE=""
TOKEN=""
NODE_ID="$(hostname | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9-_')"
NODE_NAME=""
ROOM=""
WATCH_SENSORS=""
RELAY_ADDR=""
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
    --relay-addr) RELAY_ADDR="$2"; shift 2 ;;
    --binary) LOCAL_BINARY="$2"; shift 2 ;;
    --uninstall) UNINSTALL=true; shift ;;
    *) echo "Opción desconocida: $1" >&2; exit 1 ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "Ejecuta este instalador con sudo." >&2
  exit 1
fi

if [[ "$UNINSTALL" == "true" ]]; then
  systemctl disable --now nivela-mesh.service 2>/dev/null || true
  rm -rf /etc/systemd/system/nivela-mesh.service /etc/nivela-mesh.env /var/lib/nivela-mesh /usr/local/bin/nivela-mesh /usr/local/bin/nivela
  systemctl daemon-reload
  echo "Nivela Mesh desinstalado sin dejar rastro."
  exit 0
fi

ARCH="$(uname -m)"
case "$ARCH" in
  x86_64|amd64) ASSET="nivela-mesh-linux-x86_64" ;;
  aarch64|arm64) ASSET="nivela-mesh-linux-aarch64" ;;
  *) echo "Arquitectura no soportada automáticamente: $ARCH" >&2; exit 1 ;;
esac

if [[ -n "$LOCAL_BINARY" ]]; then
  echo "Instalando binario local: $LOCAL_BINARY"
  install -m 0755 "$LOCAL_BINARY" /usr/local/bin/nivela-mesh
else
  URL="https://github.com/${REPO}/releases/latest/download/${ASSET}"
  echo "Descargando ${URL}..."
  curl -fSL "$URL" -o /usr/local/bin/nivela-mesh
  chmod 0755 /usr/local/bin/nivela-mesh
fi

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
  NODE_NAME="$(hostname)"
fi

mkdir -p /var/lib/nivela-mesh
cat > /etc/nivela-mesh.env <<EOF
NIVELA_SERVER=${SERVER}
NIVELA_API_SECRET=${TOKEN}
NIVELA_NODE_ID=${NODE_ID}
NIVELA_NODE_NAME=${NODE_NAME}
NIVELA_ROOM=${ROOM}
NIVELA_BLE_ADAPTER=hci0
NIVELA_HEARTBEAT_SECS=12
NIVELA_SPOOL_PATH=/var/lib/nivela-mesh/spool.jsonl
EOF

if [[ -n "$WATCH_SENSORS" ]]; then
  echo "NIVELA_WATCH_SENSORS=${WATCH_SENSORS}" >> /etc/nivela-mesh.env
fi
if [[ -n "$RELAY_ADDR" ]]; then
  echo "NIVELA_RELAY_ADDR=${RELAY_ADDR}" >> /etc/nivela-mesh.env
fi
chmod 0600 /etc/nivela-mesh.env

cat > /etc/systemd/system/nivela-mesh.service <<'EOF'
[Unit]
Description=Nivela Mesh BLE Passive Scanner & LAN Relay Node
After=network-online.target bluetooth.service
Wants=network-online.target bluetooth.service

[Service]
Type=simple
EnvironmentFile=/etc/nivela-mesh.env
ExecStart=/usr/local/bin/nivela-mesh
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

# Mini CLI `nivela`
cat > /usr/local/bin/nivela <<'CLIEOF'
#!/usr/bin/env bash
set -euo pipefail

ENV_FILE="/etc/nivela-mesh.env"
CMD="${1:-help}"
shift || true

show_help() {
  cat <<'EOF'

Nivela Mesh CLI
  nivela status            Muestra si el nodo corre y cuándo llegó su último pulso al servidor
  nivela log [-f] [-n 50]  Muestra los logs del nodo (-f para seguir en vivo)
  nivela start             Inicia el servicio
  nivela stop              Detiene el servicio
  nivela restart           Reinicia el servicio
  nivela deactivate        Detiene y borra por completo Nivela Mesh sin dejar rastro

EOF
}

need_root() {
  if [[ "${EUID}" -ne 0 ]]; then
    exec sudo /usr/local/bin/nivela "$CMD" "$@"
  fi
}

load_env() {
  if [[ ! -r "$ENV_FILE" ]]; then
    if [[ "${EUID}" -ne 0 ]]; then
      exec sudo /usr/local/bin/nivela "$CMD" "$@"
    fi
    echo "No se encontró ${ENV_FILE}." >&2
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
    STATE="$(systemctl is-active nivela-mesh.service 2>/dev/null || echo inactive)"
    echo ""
    echo "=== Nivela Mesh Status ==="
    echo "  Nodo:       ${NIVELA_NODE_NAME:-$NIVELA_NODE_ID} (${NIVELA_NODE_ID})"
    [[ -n "${NIVELA_ROOM:-}" ]] && echo "  Habitación: ${NIVELA_ROOM}"
    echo "  Servidor:   ${NIVELA_SERVER}"
    echo "  Servicio:   ${STATE}"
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
    else
      if echo "$JSON" | grep -q "\"nodeId\":\"${NIVELA_NODE_ID}\""; then
        echo "  En server:  Sí llegó (registrado en el servidor)"
      else
        echo "  En server:  Conectado, pero este nodo aún no aparece registrado"
      fi
    fi
    echo ""
    ;;
  log|logs)
    journalctl -u nivela-mesh --no-pager "$@"
    ;;
  start)
    need_root "$@"
    systemctl start nivela-mesh.service
    echo "Nivela Mesh iniciado."
    ;;
  stop)
    need_root "$@"
    systemctl stop nivela-mesh.service
    echo "Nivela Mesh detenido."
    ;;
  restart)
    need_root "$@"
    systemctl restart nivela-mesh.service
    echo "Nivela Mesh reiniciado."
    ;;
  deactivate|uninstall)
    need_root "$@"
    systemctl disable --now nivela-mesh.service 2>/dev/null || true
    rm -rf /etc/systemd/system/nivela-mesh.service /etc/nivela-mesh.env /var/lib/nivela-mesh /usr/local/bin/nivela-mesh
    systemctl daemon-reload
    rm -f /usr/local/bin/nivela
    echo "Nivela Mesh desactivado y borrado por completo (servicio, binarios, config y logs)."
    echo "Tip: si quieres invalidar también su token en el servidor, revócalo desde la web o la app."
    ;;
  *)
    show_help
    ;;
esac
CLIEOF
chmod 0755 /usr/local/bin/nivela

systemctl daemon-reload
systemctl enable --now nivela-mesh.service

echo ""
echo "Nivela Mesh instalado y corriendo en segundo plano."
echo "  nivela status      Ver si llegó al servidor y cuándo fue el último pulso"
echo "  nivela log -f      Ver los logs en vivo"
echo "  nivela deactivate  Desinstalar por completo sin dejar rastro"

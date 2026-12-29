#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para Linux (PC, laptop, Raspberry Pi) como servicio systemd.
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
  rm -f /etc/systemd/system/nivela-mesh.service /usr/local/bin/nivela-mesh
  systemctl daemon-reload
  echo "Nivela Mesh desinstalado (se conservó /etc/nivela-mesh.env por si deseas respaldarlo)."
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

systemctl daemon-reload
systemctl enable --now nivela-mesh.service

echo ""
echo "Nivela Mesh instalado y corriendo en segundo plano."
echo "  Logs:   journalctl -u nivela-mesh -f"
echo "  Estado: systemctl status nivela-mesh --no-pager"
echo "  Config: /etc/nivela-mesh.env"

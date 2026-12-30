#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para Linux (PC, laptop, Raspberry Pi) como servicio systemd + mini CLI `nivela`.
# Uso:
#   sudo bash install-linux.sh --server https://nivela.example.com --code "CODIGO6"
#   sudo bash install-linux.sh --server https://nivela.example.com --token "niv_dev_..."
#   sudo bash install-linux.sh --update            (actualiza un nodo ya instalado con su misma configuración)
# Opcional:
#   --binary /ruta/a/nivela-mesh   (instala un binario local en vez de bajarlo de GitHub Releases)
#   --node-id pc-oficina
#   --name "PC Oficina"
#   --room "Oficina"
#   --watch-sensor x22000DEMO1
#   --relay-addr 0.0.0.0:17585     (abre un relay para otros dispositivos de tu red)
#   --relay-key CLAVE              (clave del relay; si falta, se crea una)
#   --uninstall

REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
ENV_FILE="/etc/nivela-mesh.env"
BIN="/usr/local/bin/nivela-mesh"
SERVER="https://nivela.example.com"
CODE=""
TOKEN=""
NODE_ID="$(uname -n | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_-')"
NODE_NAME=""
ROOM=""
WATCH_SENSORS=""
RELAY_ADDR=""
RELAY_KEY=""
LOCAL_BINARY=""
UNINSTALL=false
UPDATE=false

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
    --relay-key) RELAY_KEY="$2"; shift 2 ;;
    --binary) LOCAL_BINARY="$2"; shift 2 ;;
    --update) UPDATE=true; shift ;;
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
  rm -rf /etc/systemd/system/nivela-mesh.service "$ENV_FILE" /var/lib/nivela-mesh "$BIN" /usr/local/bin/nivela
  systemctl daemon-reload
  echo "Nivela Mesh desinstalado sin dejar rastro."
  exit 0
fi

# Lee una clave del archivo de configuración como texto, sin ejecutarlo
config_value() {
  sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1
}

# Quita lo que rompería el archivo de configuración: saltos de línea, comillas y barras invertidas
clean_text() {
  printf '%s' "$1" | tr -d '\r\n"\\' | sed "s/^[[:space:]']*//; s/[[:space:]]*\$//"
}

if [[ "$UPDATE" == "true" ]]; then
  if [[ ! -r "$ENV_FILE" ]]; then
    echo "Nivela Mesh no está instalado en este equipo: falta $ENV_FILE." >&2
    exit 1
  fi
  SERVER="$(config_value NIVELA_SERVER)"
  TOKEN="$(config_value NIVELA_API_SECRET)"
  NODE_ID="$(config_value NIVELA_NODE_ID)"
  NODE_NAME="$(config_value NIVELA_NODE_NAME)"
  ROOM="$(config_value NIVELA_ROOM)"
  WATCH_SENSORS="$(config_value NIVELA_WATCH_SENSORS)"
  RELAY_ADDR="$(config_value NIVELA_RELAY_ADDR)"
  RELAY_KEY="$(config_value NIVELA_RELAY_KEY)"
  ADAPTER="$(config_value NIVELA_BLE_ADAPTER)"
fi

case "$(uname -m)" in
  x86_64|amd64) ASSET="nivela-mesh-linux-x86_64" ;;
  aarch64|arm64) ASSET="nivela-mesh-linux-aarch64" ;;
  *) echo "Arquitectura no soportada automáticamente: $(uname -m)" >&2; exit 1 ;;
esac

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

if [[ -n "$LOCAL_BINARY" ]]; then
  echo "Instalando binario local: $LOCAL_BINARY"
  cp "$LOCAL_BINARY" "$TMP_DIR/$ASSET"
else
  MESH_TAG="${NIVELA_MESH_TAG:-}"
  if [[ -z "$MESH_TAG" ]]; then
    MESH_TAG="$(curl -fsSL -H 'User-Agent: nivela-mesh-installer' "https://api.github.com/repos/${REPO}/releases?per_page=30" \
      | grep -oE '"tag_name":[[:space:]]*"mesh-v[^"]+"' | head -n 1 | sed -E 's/.*"([^"]+)"$/\1/' || true)"
  fi
  if [[ -z "$MESH_TAG" ]]; then
    echo "No se pudo consultar la última versión en GitHub. Inténtalo de nuevo en unos minutos." >&2
    exit 1
  fi
  URL="https://github.com/${REPO}/releases/download/${MESH_TAG}"
  echo "Descargando ${MESH_TAG} (${ASSET})..."
  curl -fsSL "${URL}/${ASSET}" -o "$TMP_DIR/$ASSET"
  curl -fsSL "${URL}/SHA256SUMS.txt" -o "$TMP_DIR/SHA256SUMS.txt"
  if ! (cd "$TMP_DIR" && awk -v f="$ASSET" '$2 == f || $2 == "*" f' SHA256SUMS.txt | grep . | sha256sum -c --quiet -); then
    echo "La descarga no coincide con su suma SHA-256. No se cambió nada." >&2
    exit 1
  fi
fi

SERVER="${SERVER%/}"

if [[ -n "$CODE" ]]; then
  echo "Canjeando código de vinculación Mesh en ${SERVER}..."
  CLEAN_CODE="$(printf '%s' "$CODE" | tr '[:lower:]' '[:upper:]' | tr -cd 'A-Z0-9')"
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
  NODE_NAME="$(uname -n)"
fi

NEW_RELAY_KEY=false
if [[ -n "$RELAY_ADDR" && -z "$RELAY_KEY" ]]; then
  RELAY_KEY="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
  NEW_RELAY_KEY=true
fi

# `mv` cambia el archivo de golpe: funciona aunque el nodo esté corriendo y nunca deja un binario a medias
install_file() {
  install -m 0755 "$1" "$2.new"
  mv -f "$2.new" "$2"
}
install_file "$TMP_DIR/$ASSET" "$BIN"

mkdir -p /var/lib/nivela-mesh
chmod 0700 /var/lib/nivela-mesh
(
  umask 077
  {
    echo "NIVELA_SERVER=$(clean_text "$SERVER")"
    echo "NIVELA_API_SECRET=$(clean_text "$TOKEN")"
    echo "NIVELA_NODE_ID=$(clean_text "$NODE_ID")"
    echo "NIVELA_NODE_NAME=$(clean_text "$NODE_NAME")"
    echo "NIVELA_ROOM=$(clean_text "$ROOM")"
    echo "NIVELA_BLE_ADAPTER=${ADAPTER:-hci0}"
    echo "NIVELA_HEARTBEAT_SECS=12"
    echo "NIVELA_SPOOL_PATH=/var/lib/nivela-mesh/spool.jsonl"
    echo "NIVELA_STATS_PATH=/run/nivela-mesh/network"
    [[ -z "$WATCH_SENSORS" ]] || echo "NIVELA_WATCH_SENSORS=$(clean_text "$WATCH_SENSORS")"
    [[ -z "$RELAY_ADDR" ]] || echo "NIVELA_RELAY_ADDR=$(clean_text "$RELAY_ADDR")"
    [[ -z "$RELAY_ADDR" ]] || echo "NIVELA_RELAY_KEY=$(clean_text "$RELAY_KEY")"
  } > "$ENV_FILE.new"
)
mv -f "$ENV_FILE.new" "$ENV_FILE"

cat > /etc/systemd/system/nivela-mesh.service <<'EOF'
[Unit]
Description=Nivela Mesh BLE Scanner & LAN Relay Node
After=network-online.target bluetooth.service
Wants=network-online.target bluetooth.service

[Service]
Type=simple
EnvironmentFile=/etc/nivela-mesh.env
RuntimeDirectory=nivela-mesh
ExecStart=/usr/local/bin/nivela-mesh
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

# Comando `nivela` apunta directamente al binario nativo (CLI unificada en Windows, Linux y macOS)
ln -sfn "$BIN" /usr/local/bin/nivela

systemctl daemon-reload
systemctl enable nivela-mesh.service
systemctl restart nivela-mesh.service

if [[ "$NEW_RELAY_KEY" == "true" ]]; then
  echo ""
  echo "Clave del relay (cabecera api-secret en los dispositivos que lo usen): $RELAY_KEY"
fi

echo ""
echo "Nivela Mesh instalado y corriendo en segundo plano."
echo "  nivela status      Ver si llegó al servidor y cuándo fue el último pulso"
echo "  nivela log -f      Ver los logs en vivo"
echo "  nivela capture     Capturar anuncios BLE en vivo (hex + CRC/bit15)"
echo "  nivela update      Actualizar binario sin reconfigurar"
echo "  nivela --version   Ver la versión instalada"
echo "  nivela deactivate  Desinstalar por completo sin dejar rastro"

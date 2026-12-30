#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para macOS como LaunchAgent en segundo plano + mini CLI `nivela`.
# Uso:
#   bash install-macos.sh --server https://nivela.example.com --code "CODIGO6"
#   bash install-macos.sh --update     (actualiza un nodo ya instalado con su misma configuración)

REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
SERVER="https://nivela.example.com"
CODE=""
TOKEN=""
NODE_ID="$(scutil --get LocalHostName 2>/dev/null || uname -n)"
NODE_NAME=""
ROOM=""
WATCH_SENSORS=""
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
    --binary) LOCAL_BINARY="$2"; shift 2 ;;
    --update) UPDATE=true; shift ;;
    --uninstall) UNINSTALL=true; shift ;;
    *) echo "Opción desconocida: $1" >&2; exit 1 ;;
  esac
done

PLIST="$HOME/Library/LaunchAgents/dev.dawnt.nivela-mesh.plist"
BIN_DIR="$HOME/.local/bin"
DATA_DIR="$HOME/Library/Application Support/NivelaMesh"
ENV_FILE="${DATA_DIR}/config.env"

if [[ "$UNINSTALL" == "true" ]]; then
  launchctl unload "$PLIST" 2>/dev/null || true
  rm -rf "$PLIST" "$BIN_DIR/nivela-mesh" "$BIN_DIR/nivela" "$DATA_DIR"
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

# Texto seguro dentro del XML del LaunchAgent
xml() {
  clean_text "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g'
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
fi

# Hasta la v0.2.0 los sensores vigilados solo estaban en el LaunchAgent
if [[ -z "$WATCH_SENSORS" && -n "$TOKEN" && -r "$ENV_FILE" && "$(config_value NIVELA_API_SECRET)" == "$TOKEN" ]]; then
  WATCH_SENSORS="$(/usr/libexec/PlistBuddy -c 'Print :EnvironmentVariables:NIVELA_WATCH_SENSORS' "$PLIST" 2>/dev/null || true)"
fi

# El nodo se anuncia en minúsculas; con otra forma `nivela status` no lo encontraría en el servidor
NODE_ID="$(printf '%s' "$NODE_ID" | tr '[:upper:]' '[:lower:]' | tr -c 'a-z0-9_-' '-')"

mkdir -p "$BIN_DIR" "$DATA_DIR" "$HOME/Library/LaunchAgents"
chmod 0700 "$DATA_DIR"

case "$(uname -m)" in
  arm64) ASSET="nivela-mesh-macos-arm64" ;;
  x86_64) ASSET="nivela-mesh-macos-x86_64" ;;
  *) echo "Arquitectura macOS no soportada: $(uname -m)" >&2; exit 1 ;;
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
  if ! (cd "$TMP_DIR" && awk -v f="$ASSET" '$2 == f || $2 == "*" f' SHA256SUMS.txt | grep . | shasum -a 256 -c - >/dev/null); then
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
  NODE_NAME="$(scutil --get ComputerName 2>/dev/null || uname -n)"
fi

# `mv` cambia el archivo de golpe: macOS mata un binario firmado si se sobrescribe mientras corre
install_file() {
  install -m 0755 "$1" "$2.new"
  mv -f "$2.new" "$2"
}
install_file "$TMP_DIR/$ASSET" "$BIN_DIR/nivela-mesh"

(
  umask 077
  {
    echo "NIVELA_SERVER=$(clean_text "$SERVER")"
    echo "NIVELA_API_SECRET=$(clean_text "$TOKEN")"
    echo "NIVELA_NODE_ID=$(clean_text "$NODE_ID")"
    echo "NIVELA_NODE_NAME=$(clean_text "$NODE_NAME")"
    echo "NIVELA_ROOM=$(clean_text "$ROOM")"
    echo "NIVELA_WATCH_SENSORS=$(clean_text "$WATCH_SENSORS")"
  } > "$ENV_FILE.new"
)
mv -f "$ENV_FILE.new" "$ENV_FILE"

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
    <key>NIVELA_SERVER</key><string>$(xml "$SERVER")</string>
    <key>NIVELA_API_SECRET</key><string>$(xml "$TOKEN")</string>
    <key>NIVELA_NODE_ID</key><string>$(xml "$NODE_ID")</string>
    <key>NIVELA_NODE_NAME</key><string>$(xml "$NODE_NAME")</string>
    <key>NIVELA_ROOM</key><string>$(xml "$ROOM")</string>
    <key>NIVELA_WATCH_SENSORS</key><string>$(xml "$WATCH_SENSORS")</string>
    <key>NIVELA_SPOOL_PATH</key><string>${DATA_DIR}/spool.jsonl</string>
    <key>NIVELA_STATS_PATH</key><string>${DATA_DIR}/network</string>
  </dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>${DATA_DIR}/stdout.log</string>
  <key>StandardErrorPath</key><string>${DATA_DIR}/stderr.log</string>
</dict>
</plist>
EOF
chmod 0600 "$PLIST"

# Comando `nivela` apunta directamente al binario nativo (CLI unificada en Windows, Linux y macOS)
ln -sfn "$BIN_DIR/nivela-mesh" "$BIN_DIR/nivela"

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
echo "  nivela capture     Capturar anuncios BLE en vivo (hex + CRC/bit15)"
echo "  nivela update      Actualizar binario sin reconfigurar"
echo "  nivela --version   Ver la versión instalada"
echo "  nivela deactivate  Desinstalar por completo sin dejar rastro"

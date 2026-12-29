#!/usr/bin/env bash
set -euo pipefail

# Instalador nativo de Nivela Mesh para macOS como LaunchAgent en segundo plano.
REPO="${NIVELA_GITHUB_REPO:-DawntDev/Nivela}"
SERVER="https://nivela.dawnt-lab.dev"
SECRET=""
NODE_ID="$(scutil --get LocalHostName 2>/dev/null || hostname | tr '[:upper:]' '[:lower:]')"
NODE_NAME="$(scutil --get ComputerName 2>/dev/null || hostname)"
ROOM=""
WATCH_SENSORS=""
LOCAL_BINARY=""
UNINSTALL=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --server) SERVER="$2"; shift 2 ;;
    --secret) SECRET="$2"; shift 2 ;;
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
  rm -f "$PLIST" "$BIN_DIR/nivela-mesh"
  echo "Nivela Mesh desinstalado."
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
    <key>NIVELA_API_SECRET</key><string>${SECRET}</string>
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

launchctl unload "$PLIST" 2>/dev/null || true
launchctl load -w "$PLIST"
echo "Nivela Mesh activo como LaunchAgent en macOS."
echo "  Logs: tail -f '${DATA_DIR}/stderr.log'"

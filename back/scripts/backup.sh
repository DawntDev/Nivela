#!/usr/bin/env bash
set -euo pipefail

# WAL-safe nightly SQLite backup for Nivela
# Downloads an atomic VACUUM INTO snapshot from nivela-back, verifies the SQLite
# header, compresses with gzip, and keeps 30 days of backups.

if [[ -z "${NIVELA_DIR:-}" ]]; then
  if [[ -d "$HOME/Nivela" || ! -d "$HOME/nivela" ]]; then
    NIVELA_DIR="$HOME/Nivela"
  else
    NIVELA_DIR="$HOME/nivela"
  fi
fi
BACKUP_DIR="${BACKUP_DIR:-$HOME/backups/db/nivela}"
RETENTION_DAYS="${RETENTION_DAYS:-30}"

if [[ -f "$NIVELA_DIR/.env" ]]; then
  # shellcheck disable=SC1091
  set -a
  source "$NIVELA_DIR/.env"
  set +a
fi

NIVELA_URL="${NIVELA_URL:-http://127.0.0.1:${NIVELA_PORT:-8088}}"

if [[ -z "${NIVELA_API_SECRET:-}" ]]; then
  echo "[$(date -Is)] ERROR: NIVELA_API_SECRET is not set" >&2
  exit 1
fi

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

STAMP="$(date +%Y-%m-%d)"
TMP_DB="$(mktemp "$BACKUP_DIR/.nivela-${STAMP}.XXXXXX.db")"
OUT_GZ="$BACKUP_DIR/nivela-${STAMP}.db.gz"
trap 'rm -f "$TMP_DB" "${TMP_DB}.gz"' EXIT

curl -fsS --max-time 60 \
  -H "api-secret: $NIVELA_API_SECRET" \
  "$NIVELA_URL/api/nivela/admin/backup" \
  -o "$TMP_DB"

# Verify valid SQLite 3 magic header ("SQLite format 3\0")
if ! head -c 15 "$TMP_DB" | grep -qx "SQLite format 3"; then
  echo "[$(date -Is)] ERROR: downloaded backup is not a valid SQLite file" >&2
  exit 1
fi

gzip -9 -f "$TMP_DB"
mv -f "${TMP_DB}.gz" "$OUT_GZ"
chmod 600 "$OUT_GZ"

find "$BACKUP_DIR" -maxdepth 1 -type f -name 'nivela-*.db.gz' -mtime +"$RETENTION_DAYS" -delete

SIZE="$(stat -c%s "$OUT_GZ" 2>/dev/null || wc -c < "$OUT_GZ")"
echo "[$(date -Is)] OK: $OUT_GZ (${SIZE} bytes)"

#!/usr/bin/env bash
# Compila la app con un sensor inventado, en una copia fuera del repo. No toca app/.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../.." && pwd)
copy=${NIVELA_DEMO_DIR:-$HOME/.cache/nivela-docs-demo}

mkdir -p "$copy"
rsync -a --delete --exclude build --exclude .gradle --exclude .cxx "$repo/app/" "$copy/app/"
rsync -a --delete --exclude target "$repo/core/" "$copy/core/"
patch -d "$copy" -p1 < "$here/demo-sensor.patch"

cd "$copy/app"
./gradlew -Pabi=arm64-v8a :Common:assembleMobileLibre3SiDexGoogleDebug
find "$copy/app/Common/build/outputs/apk" -name '*mobile-libre3-si-dex-google-debug.apk'

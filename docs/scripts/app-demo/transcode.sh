#!/usr/bin/env bash
# Convierte las grabaciones de record_app.py a los formatos de la web.
# Uso: bash transcode.sh CARPETA
set -euo pipefail
in=$1
out=$(cd "$(dirname "$0")/../../public/videos" && pwd)
for raw in "$in"/*.raw.mp4; do
  name=$(basename "$raw" .raw.mp4)
  # screenrecord no guarda los segundos finales si nada se mueve: se alarga el último cuadro
  filter="fps=30,tpad=stop_mode=clone:stop_duration=1.5,scale=720:1600:flags=lanczos,format=yuv420p"
  ffmpeg -y -loglevel error -i "$raw" -vf "$filter" -an -c:v libx264 -profile:v main -preset slow -crf 25 -movflags +faststart "$out/$name.mp4" &
  ffmpeg -y -loglevel error -i "$raw" -vf "$filter" -an -c:v libvpx-vp9 -crf 36 -b:v 0 -row-mt 1 -cpu-used 3 "$out/$name.webm" &
  wait
  echo "$name $(ffprobe -v error -show_entries format=duration -of csv=p=0 "$out/$name.mp4")"
done

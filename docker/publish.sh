#!/usr/bin/env bash
# Builds the image for amd64 and arm64 and pushes it to Docker Hub, tagged with the back/Cargo.toml version and `latest`.
# Requires `docker login`. To use another repository: IMAGE=user/name bash docker/publish.sh
set -euo pipefail
cd "$(dirname "$0")/.."

IMAGE="${IMAGE:-dawntdev/nivela}"
VERSION="$(sed -n 's/^version *= *"\([^"]*\)".*/\1/p' back/Cargo.toml | head -n1)"

# The published image must match what is in git
if [[ -n "$(git status --porcelain -- back core/Cargo.toml core/Cargo.lock core/glucose core/report web docker Dockerfile .dockerignore)" ]]; then
  echo "Uncommitted changes in back/, core/, web/ or the image files. Commit them before publishing." >&2
  exit 1
fi

docker buildx build --platform linux/amd64,linux/arm64 \
  --label "org.opencontainers.image.version=$VERSION" \
  --label "org.opencontainers.image.revision=$(git rev-parse HEAD)" \
  --tag "$IMAGE:$VERSION" --tag "$IMAGE:latest" --push .

echo "Published: $IMAGE:$VERSION and $IMAGE:latest"

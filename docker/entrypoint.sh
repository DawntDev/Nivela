#!/bin/sh
set -eu

# Without a secret the server treats everyone as an administrator, so refuse to start.
# Subcommands (e.g. `backup`) do not need it.
if [ "$#" -eq 0 ] && [ -z "$(printf %s "${NIVELA_API_SECRET:-}" | tr -d '[:space:]')" ]; then
  echo "NIVELA_API_SECRET is not set. Generate one with: openssl rand -hex 32" >&2
  exit 1
fi

exec nivela-back "$@"

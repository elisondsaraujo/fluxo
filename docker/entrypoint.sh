#!/bin/sh
# Começa como root para ajustar o volume (montado como root 0755
# no Railway), depois derruba privilégios antes de rodar o app.
set -e
mkdir -p "$(dirname "$DB_PATH")"
chown -R fluxo:fluxo "$(dirname "$DB_PATH")" 2>/dev/null || true
exec setpriv --reuid fluxo --regid fluxo --clear-groups /app/bin/fluxo

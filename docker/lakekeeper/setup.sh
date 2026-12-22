#!/bin/sh
# One-shot Lakekeeper setup: bootstrap the server (once) and create the "demo"
# warehouse if it does not exist yet. Safe to run on every `docker compose up`.
set -eu

LK="${LAKEKEEPER_URL:-http://lakekeeper:8181}"
WAREHOUSE="${WAREHOUSE_NAME:-demo}"

echo "Bootstrapping Lakekeeper at $LK"
code=$(curl -s -o /tmp/bootstrap.out -w '%{http_code}' -X POST "$LK/management/v1/bootstrap" \
  -H 'Content-Type: application/json' --data '{"accept-terms-of-use": true}')
case "$code" in
  2*) echo "bootstrap: done ($code)";;
  *)  if grep -qi 'already' /tmp/bootstrap.out; then
        echo "bootstrap: already bootstrapped ($code)"
      else
        echo "bootstrap failed ($code):"; cat /tmp/bootstrap.out; exit 1
      fi;;
esac

if curl -sf "$LK/management/v1/warehouse" | grep -q "\"name\":\"$WAREHOUSE\""; then
  echo "warehouse '$WAREHOUSE' already exists"
else
  echo "creating warehouse '$WAREHOUSE'"
  curl -s --fail-with-body -X POST "$LK/management/v1/warehouse" \
    -H 'Content-Type: application/json' --data @/setup/create-warehouse.json
  echo
fi

curl -sf "$LK/catalog/v1/config?warehouse=$WAREHOUSE" >/dev/null
echo "warehouse '$WAREHOUSE' is ready"

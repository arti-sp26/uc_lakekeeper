#!/usr/bin/env bash
# End-to-end check of the whole stack, from a clean slate:
#   1. docker compose down -v; up -d --wait (bootstrap, warehouse, seed, gateway, trino)
#   2. Spark demo through the gateway, then the same aggregate in Trino: totals must match
#   3. Read-only paths: Iceberg REST 405, UC API 403, Trino INSERT refused, row count unchanged
#   4. Lakekeeper outage: federated calls 503, UC-native calls keep working, recovery afterwards
#   5. Teardown (skip with KEEP_STACK=1)
set -euo pipefail
cd "$(dirname "$0")/../docker"
GW=http://localhost:8090
pass=0
ok()   { pass=$((pass + 1)); printf '  \033[32mok\033[0m  %s\n' "$*"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$*"; exit 1; }
step() { printf '\n== %s\n' "$*"; }
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
trino() { docker compose exec -T trino trino --output-format=TSV --execute "$1" 2>/dev/null; }
teardown() { [ "${KEEP_STACK:-0}" = "1" ] || docker compose down -v >/dev/null 2>&1 || true; }
trap 'teardown' EXIT

step "Clean start"
docker compose down -v >/dev/null 2>&1 || true
docker compose up -d --build --wait >/dev/null 2>&1 || { docker compose ps -a; fail "docker compose up --wait"; }
for svc in minio-init lakekeeper-migrate lakekeeper-setup seed; do
  code=$(docker inspect -f '{{.State.ExitCode}}' "$(docker compose ps -a -q "$svc")")
  [ "$code" = "0" ] && ok "$svc exited 0" || fail "$svc exited $code"
done
[ "$(curl -s $GW/health | grep -o '"status":"UP"')" ] && ok "gateway healthy, all upstreams UP" || fail "gateway health"

step "Spark through the gateway"
spark_out=$(../scripts/demo-spark.sh 2>/dev/null)
grep -q 'lakekeeper.sales.orders  format=ICEBERG' <<<"$spark_out" && ok "UC view reports lakekeeper.sales.orders as ICEBERG" || fail "UC view"
spark_count=$(awk '/^COUNT /{print $2}' <<<"$spark_out")
[ "$spark_count" = "1000" ] && ok "Spark count = $spark_count" || fail "Spark count = '$spark_count'"
spark_totals=$(awk '/^TOTAL /{print $2" "$3}' <<<"$spark_out" | sort)
[ -n "$spark_totals" ] || fail "no Spark totals"

step "Spark count equals a direct Lakekeeper read"
direct=$(docker compose run --rm -T spark spark-submit --master 'local[1]' /opt/demo/count_direct.py 2>/dev/null \
  | awk '/^DIRECT_COUNT /{print $2}' || true)
[ "$direct" = "$spark_count" ] && ok "direct Lakekeeper count = $direct" || fail "direct count '$direct' != '$spark_count'"

step "Trino through the gateway"
trino_totals=$(trino "SELECT country, CAST(sum(amount) AS DECIMAL(12,2)) FROM lakekeeper.sales.orders GROUP BY country" | sort)
[ "$trino_totals" = "$(sed 's/ /\t/' <<<"$spark_totals")" ] && ok "Trino totals match Spark totals" \
  || fail "totals differ:\n spark:\n$spark_totals\n trino:\n$trino_totals"

step "Read-only enforcement"
[ "$(status -X POST $GW/iceberg/v1/fed/lakekeeper/namespaces/sales/tables -H 'Content-Type: application/json' -d '{"name":"x"}')" = 405 ] \
  && ok "Iceberg REST create table -> 405" || fail "Iceberg REST create table"
[ "$(status -X DELETE $GW/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders)" = 405 ] \
  && ok "Iceberg REST drop table -> 405" || fail "Iceberg REST drop table"
[ "$(status -X POST $GW/api/2.1/unity-catalog/schemas -H 'Content-Type: application/json' -d '{"name":"x","catalog_name":"lakekeeper"}')" = 403 ] \
  && ok "UC API create schema -> 403" || fail "UC API create schema"
[ "$(status -X DELETE $GW/api/2.1/unity-catalog/tables/lakekeeper.sales.orders)" = 403 ] \
  && ok "UC API delete table -> 403" || fail "UC API delete table"
insert=$(docker compose exec -T trino trino --execute \
  "INSERT INTO lakekeeper.sales.orders VALUES (999999, 'x', 1.00, TIMESTAMP '2026-12-01 00:00:00 UTC', 'DE')" 2>&1 || true)
grep -q 'read-only' <<<"$insert" && ok "Trino INSERT refused: read-only" || fail "Trino INSERT: $insert"
[ "$(trino 'SELECT count(*) FROM lakekeeper.sales.orders' | tr -d '"')" = "1000" ] && ok "row count unchanged" || fail "row count changed"

step "Lakekeeper outage"
docker compose stop lakekeeper >/dev/null 2>&1
[ "$(status $GW/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders)" = 503 ] \
  && ok "federated Iceberg call -> 503" || fail "federated call during outage"
curl -s $GW/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders | grep -q "lakekeeper" \
  && ok "503 names catalog 'lakekeeper'" || fail "503 message"
[ "$(status "$GW/iceberg/v1/uc/catalogs/unity/namespaces")" = 200 ] \
  && ok "UC-native Iceberg call still 200" || fail "UC-native Iceberg call during outage"
cats=$(curl -s $GW/api/2.1/unity-catalog/catalogs)
grep -q '"unity"' <<<"$cats" && ! grep -q '"name":"lakekeeper"' <<<"$cats" \
  && ok "UC catalog list still served, unreachable federated catalog omitted" || fail "catalog list during outage: $cats"
curl -s $GW/health | grep -q '"lakekeeper":"DOWN"' && ok "health reports lakekeeper DOWN" || fail "health during outage"
docker compose start lakekeeper >/dev/null 2>&1
for _ in $(seq 1 30); do [ "$(status $GW/iceberg/v1/fed/lakekeeper/namespaces)" = 200 ] && break; sleep 2; done
[ "$(status $GW/iceberg/v1/fed/lakekeeper/namespaces)" = 200 ] && ok "federated calls recover after restart" || fail "no recovery"

printf '\n\033[32mE2E PASSED\033[0m (%d checks)\n' "$pass"

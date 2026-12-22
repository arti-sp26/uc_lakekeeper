# Tasks

## 1. Project setup and version pinning

- [x] 1.1 Create the repository layout (`gateway/`, `docker/`, `docker/trino/`, `demo/spark/`, `README.md`, `.gitignore`) and verify that `ls` shows each path.
- [x] 1.2 Pick and record compatible pinned versions in `docker/.env` and `docs/versions.md`: UC OSS tag (0.8.x), Lakekeeper (0.15.x), Postgres (17), MinIO release, Spark with a matching `iceberg-spark-runtime` and `iceberg-aws-bundle`, Trino, and Iceberg Java for the gateway. Verify that each image tag resolves with `docker manifest inspect`.
- [x] 1.3 Scaffold the Maven project in `gateway/` (Java 21, Javalin, Jackson, `iceberg-core`, SLF4J, JUnit 5, WireMock, Testcontainers) with the shade plugin. Verify that `mvn -q package` produces a runnable jar that prints usage and exits.

## 2. Storage, Lakekeeper and Unity Catalog in Docker Compose

- [x] 2.1 Add `minio` and `minio-init` to `docker/docker-compose.yml`. `minio-init` creates bucket `lakehouse`. Add a healthcheck. Verify that after `docker compose up -d minio minio-init`, `mc ls` shows `lakehouse`.
- [x] 2.2 Add `postgres`, `lakekeeper-migrate`, `lakekeeper` (port 8181) and `lakekeeper-bootstrap` (`POST /management/v1/bootstrap`, which tolerates "already bootstrapped"). Verify that `curl localhost:8181/health` succeeds and that a second `up` does not fail.
- [x] 2.3 Add `create-warehouse`. It posts `docker/lakekeeper/create-warehouse.json` (warehouse `demo`, bucket `lakehouse`, s3-compat flavor, path-style, MinIO endpoint, `sts-enabled=false`, `remote-signing-enabled=false`) and skips if the warehouse exists. Verify that `GET /catalog/v1/config?warehouse=demo` returns 200.
- [x] 2.4 Add a multi-stage `docker/unitycatalog/Dockerfile` that builds UC OSS from the pinned tag (or uses a published image if one exists), and a `unitycatalog` service (port 8080) with a healthcheck. Verify that `curl localhost:8080/api/2.1/unity-catalog/catalogs` returns 200 and that UC's Iceberg `/v1/config?warehouse=unity` answers.
- [x] 2.5 Document the infra services, ports and credentials in the README "Stack" section. Verify that the documented `curl` checks run as written.

## 3. Sample data seed

- [x] 3.1 Add a `spark` image (`docker/spark/Dockerfile`) with the pinned Iceberg runtime and AWS bundle jars. Verify that `spark-submit --version` runs in the container.
- [x] 3.2 Write `demo/spark/seed.py`. It talks to Lakekeeper directly, creates `sales.orders` with the specified schema, partitioned by `days(order_ts)`, and overwrites it with deterministic rows (at least 1,000). Verify that `count(*)` is the same after two runs.
- [x] 3.3 Add a one-shot `seed` compose service that runs after `create-warehouse`. Verify that after `up`, `mc ls -r lakehouse/` shows Parquet and `metadata.json` files for `sales.orders`, and add a "Sample data" section to the README.

## 4. Gateway configuration and health

- [x] 4.1 Implement loading of `federation.yaml` with environment overrides. Verify with unit tests for a valid file and for overrides.
- [x] 4.2 Implement startup validation (duplicate name, invalid identifier, unsupported type, malformed URL) with a non-zero exit. Verify with a unit test per case that checks the error message names the entry.
- [x] 4.3 Implement `/health`, which probes UC and each federated source. Verify with WireMock tests for the all-UP and Lakekeeper-DOWN cases.
- [x] 4.4 Document the configuration format and environment overrides in `gateway/README.md`. Verify that the example config there passes validation in a unit test.

## 5. Federated Iceberg REST endpoint

- [x] 5.1 Implement `GET /iceberg/v1/config` routing by `warehouse`, with prefix rewriting to `fed/<name>` or `uc/<uc-prefix>` and a cached Lakekeeper prefix lookup. Verify with WireMock tests for the federated, UC-native and unknown-warehouse cases.
- [x] 5.2 Implement streaming passthrough for `/iceberg/v1/fed/<name>/**` to Lakekeeper and `/iceberg/v1/uc/**` to UC. It removes `X-Iceberg-Access-Delegation` from federated requests and preserves status codes and bodies. Verify with tests for load-table and list-namespaces on both routes.
- [x] 5.3 Implement the read-only guard for federated prefixes (405 with an Iceberg `ErrorModel` for mutations, metrics allowed). Verify with tests that create, drop, rename and commit return 405 with zero upstream calls, and that metrics returns 2xx.
- [x] 5.4 Implement response sanitising (strip Lakekeeper URLs, vended credential keys and remote-signing properties). Verify with a test that sends `vended-credentials` delegation and checks that the response is clean.
- [x] 5.5 Implement upstream error mapping (connection or timeout errors become 503 naming the catalog). Verify with a test where WireMock refuses connections, and confirm that the UC route still works.
- [x] 5.6 Add a Testcontainers contract test against the pinned Lakekeeper (with MinIO). It loads `sales.orders` through the gateway using Iceberg's Java `RESTCatalog` and checks that the `metadata-location` matches a direct load from Lakekeeper.

## 6. Federated Unity Catalog REST view

- [x] 6.1 Implement passthrough of `/api/2.1/unity-catalog/**` to UC for non-federated targets. Verify with a test that creates a UC-native schema through the gateway.
- [x] 6.2 Implement the merged `GET /catalogs` and `GET /catalogs/{name}` with federation properties, collision handling (UC wins, plus a warning) and omission of unreachable sources. Verify with tests for each case.
- [x] 6.3 Implement federated schemas (list and get) from Lakekeeper namespaces, with `__` flattening of nested namespaces. Verify with tests for `sales` and `sales.eu`.
- [x] 6.4 Implement federated tables (list and get) with `ICEBERG` and `EXTERNAL`, `storage_location`, and Iceberg-to-UC `ColumnInfo` type mapping for all primitive types plus struct, list and map. Verify with type-mapping unit tests and a get-table test.
- [x] 6.5 Implement paging (`max_results`, `next_page_token`) over Lakekeeper page tokens. Verify with a 3-table, `max_results=2` test.
- [x] 6.6 Implement the read-only guard (403 `PERMISSION_DENIED` for mutations on federated objects). Verify with tests that create-schema, create-table and delete-table do not call either upstream.
- [x] 6.7 Add a Testcontainers contract test against the pinned UC image. It checks that the merged catalog list contains both a UC-native and the federated catalog.

## 7. Gateway container

- [x] 7.1 Add `gateway/Dockerfile` (a multi-stage Maven build on a JRE 21 runtime) and a `gateway` compose service (port 8090) that mounts `docker/gateway/federation.yaml`, with a healthcheck on `/health`. Verify that `curl localhost:8090/health` reports UC and Lakekeeper as UP.
- [x] 7.2 Verify that `curl localhost:8090/api/2.1/unity-catalog/tables/lakekeeper.sales.orders` returns `ICEBERG` with columns on the running stack, and record the command in the README.

## 8. Query demos

- [x] 8.1 Write `demo/spark/read_via_uc.py`. It configures one Iceberg REST catalog `uc` at `http://gateway:8090/iceberg` with `warehouse=lakekeeper` and MinIO S3 settings, prints the UC REST view of `lakekeeper.sales.orders`, then runs `SHOW NAMESPACES`, `SHOW TABLES`, sample rows, `count(*)` and the per-country `sum(amount)`. Verify that it exits 0 and that the count equals the direct Lakekeeper count.
- [x] 8.2 Add a `make demo-spark` target (or `scripts/demo-spark.sh`) that runs the script in the `spark` container. Verify that it runs as documented.
- [x] 8.3 Add the Trino service and `docker/trino/catalog/lakekeeper.properties` (`connector.name=iceberg`, `iceberg.catalog.type=rest`, `iceberg.rest-catalog.uri=http://gateway:8090/iceberg`, `iceberg.rest-catalog.warehouse=lakekeeper`, native S3 with the MinIO endpoint, path-style access and static keys). Verify that `docker compose exec trino trino -e "SELECT country, sum(amount) FROM lakekeeper.sales.orders GROUP BY country"` matches the Spark totals.
- [x] 8.4 Verify that a Trino `INSERT` into `lakekeeper.sales.orders` fails with the read-only error and that the row count is unchanged.
- [x] 8.5 Write the README "Demo" walkthrough (prerequisites, `up`, seed, Spark demo, Trino query, expected output, teardown with `down -v`). Verify it by running each command in order.

## 9. End-to-end integration check

- [x] 9.1 Add `scripts/e2e.sh`. On a clean machine it runs `down -v`, `up -d --wait`, the Spark demo and the Trino query, compares the totals, checks the 405 and 403 read-only paths, and then tears down. Verify that it exits 0 locally.
- [x] 9.2 Run `scripts/e2e.sh` with Lakekeeper stopped partway through and verify that UC-native calls still succeed while federated calls return 503.

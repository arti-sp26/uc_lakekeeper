# Unity Catalog ⇄ Lakekeeper federation

Open-source Unity Catalog (UC OSS) cannot mount a foreign Iceberg catalog. This project adds a small
Java **federation gateway** in front of UC and [Lakekeeper](https://github.com/lakekeeper/lakekeeper).
Through the gateway, Lakekeeper's Iceberg tables appear as a Unity Catalog catalog, and engines read
them using only the Unity Catalog side.

```
            +--------- spark (seed + demo) ---------+
            |                                       |
            | direct (seed only)       via gateway  v
            v                              +------------------+     +-----------+
      +-----------+  /catalog  <---------- |  uc-federation   | --> |  UC OSS   |
      | lakekeeper|                        |  gateway :8090   |     |  :8080    |
      |  :8181    |                        +------------------+     +-----------+
      +-----------+                               ^
        |      |                                   | Iceberg REST
        v      v                                 trino (host 8081)
   postgres   minio :9000 <---- data files read directly by spark/trino
```

The design and specs are in `openspec/changes/add-lakekeeper-federation-gateway/`, and the pinned
versions are in [docs/versions.md](docs/versions.md).

## Prerequisites

- Docker with Compose v2 (Docker Desktop, Colima, OrbStack and so on), with about 6 GB of RAM for the VM.
- Java 21 or newer and Maven 3.9 or newer. These are only needed to build or test the gateway outside Docker.

## Stack

Everything runs from `docker/`. Authentication is disabled everywhere and the credentials are
static, so this setup is for local demos only.

| Service | Host port | Purpose |
|---|---|---|
| `minio` | 9000 (S3), 9001 (console) | Object storage. Bucket `lakehouse`, user `minio-admin` / `minio-password`. |
| `postgres` | (internal) | Lakekeeper's database. |
| `lakekeeper` | 8181 | Iceberg REST catalog (`/catalog`) and management API (`/management/v1`). |
| `unitycatalog` | 8080 | UC OSS REST API (`/api/2.1/unity-catalog`) and its Iceberg REST endpoint. |
| `gateway` | 8090 | Federation gateway: Iceberg REST at `/iceberg`, UC API at `/api/2.1/unity-catalog`. |
| `trino` | 8081 | Trino with catalog `lakekeeper`, queried through the gateway. |

These one-shot setup services run on every `up` and are idempotent:
- `minio-init` creates the bucket.
- `lakekeeper-migrate` migrates Lakekeeper's database.
- `lakekeeper-setup` bootstraps Lakekeeper and creates the warehouse `demo`.
- `seed` writes the sample data.

Start the stack and check the services:

```bash
cd docker
docker compose up -d --wait
curl -s localhost:8181/health
curl -s "localhost:8181/catalog/v1/config?warehouse=demo"
curl -s localhost:8080/api/2.1/unity-catalog/catalogs
```

The Lakekeeper warehouse `demo` stores data in `s3://lakehouse/demo/` on MinIO with path-style
access. Credential vending and remote signing are disabled, so engines use the static MinIO keys.

## Sample data

The `seed` service runs [demo/spark/seed.py](demo/spark/seed.py). The job writes to Lakekeeper
directly, because federated catalogs are read-only through the gateway. It creates the Iceberg table
`sales.orders`, partitioned by `days(order_ts)`, with 1,000 deterministic rows:

| column | type |
|---|---|
| `order_id` | bigint |
| `customer` | string |
| `amount` | decimal(10,2) |
| `order_ts` | timestamp |
| `country` | string |

To re-run it, use the command below. It overwrites the table, so the row count stays at 1,000:

```bash
docker compose up seed
```

To look at the files in MinIO (Parquet data files and Iceberg metadata):

```bash
docker compose run --rm -T --entrypoint sh minio-init -c 'mc alias set local http://minio:9000 minio-admin minio-password >/dev/null && mc ls -r local/lakehouse/'
```

## Federation gateway

The `gateway` service ([gateway/](gateway/README.md)) federates the Lakekeeper warehouse `demo` as a
**read-only** Unity Catalog catalog named `lakekeeper`. Its configuration is
[docker/gateway/federation.yaml](docker/gateway/federation.yaml).

```bash
curl -s localhost:8090/health
curl -s localhost:8090/api/2.1/unity-catalog/catalogs
curl -s localhost:8090/api/2.1/unity-catalog/tables/lakekeeper.sales.orders
```

The last call returns the Lakekeeper table as a Unity Catalog `TableInfo`, with
`data_source_format: ICEBERG`, `table_type: EXTERNAL`, its `s3://` location and its columns.

## Demo

### 1. Start everything

This starts the stack, seeds the table and starts the gateway and Trino. The first run builds the
images and takes a few minutes.

```bash
cd docker
docker compose up -d --wait
```

### 2. Spark: read the Lakekeeper table through Unity Catalog

[demo/spark/read_via_uc.py](demo/spark/read_via_uc.py) configures **one** Spark catalog, `uc`, at the
gateway's Iceberg endpoint (`http://gateway:8090/iceberg`) with `warehouse=lakekeeper`. Lakekeeper's
address appears nowhere in the Spark configuration.

```bash
../scripts/demo-spark.sh
```

Expected output (abridged):

```
=== Unity Catalog view (via gateway) ============================
catalog unity        source=unity-catalog
catalog lakekeeper   source=lakekeeper
schema  lakekeeper.sales
table   lakekeeper.sales.orders  format=ICEBERG  type=EXTERNAL
...
COUNT 1000
...
TOTAL DE 49096.49
TOTAL ES 42497.36
TOTAL FR 39132.87
TOTAL NL 44471.44
TOTAL SE 41552.44
TOTAL US 45077.94
```

### 3. Trino: same query, same gateway

Trino's catalog [docker/trino/catalog/lakekeeper.properties](docker/trino/catalog/lakekeeper.properties)
uses the Iceberg REST connector against the gateway.

```bash
docker compose exec trino trino --execute "SELECT country, sum(amount) FROM lakekeeper.sales.orders GROUP BY country ORDER BY country"
```

The totals match the Spark demo. Writes are refused, because the federated catalog is read-only:

```bash
docker compose exec trino trino --execute "INSERT INTO lakekeeper.sales.orders VALUES (999999, 'x', 1.00, TIMESTAMP '2026-12-01 00:00:00 UTC', 'DE')"
```

The insert fails with this error:

```
Failed to commit the transaction during insert: Unable to process (code: 405, type: NotAllowedException):
Federated catalog 'lakekeeper' is read-only through the gateway: POST namespaces/sales/tables/orders is not allowed
```

Trino may already have written data files for the rejected insert. They are never committed, so the
table is unchanged, but they stay in MinIO as orphan files.

### 4. End-to-end check

`scripts/e2e.sh` runs the whole flow from a clean slate and checks that Spark and Trino agree and
that every write path is refused:

```bash
../scripts/e2e.sh
```

### 5. Tear down

```bash
docker compose down -v
```

## Limitations

- Demo only: authentication is disabled everywhere, credentials are static, and there is no TLS.
- Federated catalogs are read-only. Writes go to Lakekeeper directly, as `seed.py` does.
- The gateway does not vend credentials or do remote signing. Engines need their own storage access.
- Nested Lakekeeper namespaces appear as one UC schema each, with their levels joined by `__`.
- UC's Spark connector (`UCSingleCatalog`) cannot read Iceberg tables. Spark therefore uses Iceberg's
  own REST catalog client against the gateway.

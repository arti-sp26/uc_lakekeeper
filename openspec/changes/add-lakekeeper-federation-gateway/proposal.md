# Proposal

## Why

Open-source Unity Catalog (UC OSS) has no Lakehouse Federation: it cannot mount a foreign Iceberg REST catalog, so Iceberg tables managed by Lakekeeper are invisible to anything that uses Unity Catalog as its catalog. We want one catalog entry point, Unity Catalog, through which engines such as Spark and Trino can discover and read Lakekeeper's Iceberg tables without copying data or forking UC.

## What Changes

- New Java service, the **federation gateway**. It sits in front of UC OSS and Lakekeeper and presents a single endpoint that federates both:
  - An **Iceberg REST catalog endpoint**. Requests for UC-native catalogs go to UC's own Iceberg REST API. Requests for a federated catalog go to Lakekeeper.
  - A **Unity Catalog REST API view** (`/api/2.1/unity-catalog/...`). It returns UC's own catalogs plus each federated Lakekeeper warehouse as a catalog. Its namespaces appear as schemas and its Iceberg tables as `ICEBERG` tables.
  - Federated catalogs are **read-only** through the gateway. Writes are rejected, and Lakekeeper stays the owner of those tables.
- **Federation configuration**: a declarative file that registers foreign catalogs. Each entry gives a UC-visible catalog name, the Lakekeeper base URL and the Lakekeeper warehouse.
- **Local stack** (Docker Compose): MinIO (object storage), Postgres, Lakekeeper (with bootstrap and warehouse creation), UC OSS, the gateway, Spark and Trino. One command brings it up from nothing.
- **Sample data**: a seed job that creates an Iceberg namespace and table in Lakekeeper and writes sample rows, with the data files stored in MinIO.
- **Query demos**:
  - One Spark script that uses only the gateway (the Unity Catalog side) to list the federated catalog and read the Lakekeeper table.
  - A Trino catalog configured against the gateway that runs the same query.

## Capabilities

### New Capabilities

- `catalog-federation-config`: How foreign Lakekeeper catalogs are registered with the gateway, validated at startup, and exposed under a UC catalog name.
- `federated-iceberg-rest`: The gateway's Iceberg REST catalog endpoint. It covers config and prefix negotiation, routing between UC-native and federated catalogs, read-only enforcement and error mapping.
- `federated-uc-metadata`: The gateway's Unity Catalog REST API view. It merges UC-native catalogs, schemas and tables with the federated Lakekeeper ones, so UC clients can discover federated Iceberg tables.
- `local-lakehouse-stack`: The reproducible Docker Compose environment and the sample Iceberg table seeded into Lakekeeper and stored in MinIO.
- `federated-query-demos`: The Spark script and Trino configuration that show reading the Lakekeeper table through the Unity Catalog side.

### Modified Capabilities

None. This is a new project.

## Impact

- **New code**: a Java 21 Maven project (`gateway/`), Docker Compose and configuration (`docker/`), the seed job and Spark demo (`demo/spark/`), Trino catalog configuration (`docker/trino/`), and documentation (`README.md`).
- **External dependencies**:
  - UC OSS 0.8.x (built from source if no published image fits).
  - Lakekeeper 0.15.x (`quay.io/lakekeeper/catalog`) with Postgres 15 or newer.
  - MinIO.
  - Apache Spark with the Iceberg Spark runtime.
  - Trino with its Iceberg connector.
  - Apache Iceberg Java libraries used by the gateway.
- **Unchanged**: UC OSS and Lakekeeper run as stock images or builds. No fork and no plugin inside either server.
- **Security**: the demo runs with authentication disabled on UC and Lakekeeper and with static MinIO credentials. It is local-only and not for production use.

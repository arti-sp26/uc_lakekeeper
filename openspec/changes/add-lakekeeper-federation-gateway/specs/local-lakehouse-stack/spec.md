# Spec Delta

## Purpose

Provides a reproducible, single-command local environment (MinIO, Lakekeeper, Unity Catalog, the federation gateway, Spark and Trino) with a sample Iceberg table seeded into Lakekeeper and stored in MinIO.

## ADDED Requirements

### Requirement: One-command startup
Running `docker compose up -d` from the project's docker directory on a clean machine SHALL start MinIO, Postgres, Lakekeeper, Unity Catalog, the gateway and Trino. It SHALL finish the one-shot setup steps without manual intervention. Every long-running service SHALL report healthy.

#### Scenario: Clean start
- **WHEN** a user with Docker installed runs `docker compose up -d` on a machine with no prior volumes
- **THEN** within 5 minutes every long-running service is healthy and every one-shot setup service has exited with status 0

### Requirement: MinIO object storage
The stack SHALL run MinIO with a bucket named `lakehouse` created at startup. Its S3 API and web console SHALL be reachable from the host on documented ports.

#### Scenario: Bucket exists
- **WHEN** the stack is up
- **THEN** listing buckets with the documented MinIO credentials shows `lakehouse`

### Requirement: Lakekeeper with a MinIO-backed warehouse
The stack SHALL run Lakekeeper on Postgres, bootstrapped, with a warehouse named `demo`. The warehouse's storage profile SHALL point at the `lakehouse` bucket on MinIO, use path-style access, and have credential vending and remote signing disabled.

#### Scenario: Warehouse ready
- **WHEN** the stack is up and a client calls Lakekeeper's `GET /catalog/v1/config?warehouse=demo`
- **THEN** the response is HTTP 200

#### Scenario: Restart is idempotent
- **WHEN** the user runs `docker compose down` and then `docker compose up -d` again, keeping the volumes
- **THEN** bootstrap and warehouse creation do not fail, and the existing warehouse and data are kept

### Requirement: Unity Catalog server
The stack SHALL run an open-source Unity Catalog server, at a pinned version, with its REST API and Iceberg REST endpoint reachable from the other services and from the host on a documented port.

#### Scenario: UC reachable
- **WHEN** the stack is up and a client calls UC's `GET /api/2.1/unity-catalog/catalogs`
- **THEN** the response is HTTP 200

### Requirement: Sample Iceberg table seeded
A seed step SHALL create namespace `sales` and Iceberg table `orders` in Lakekeeper warehouse `demo`. The table SHALL have columns `order_id` (long), `customer` (string), `amount` (decimal), `order_ts` (timestamp) and `country` (string), be partitioned by day of `order_ts`, and contain at least 1,000 rows. Its data and metadata files SHALL be stored in MinIO bucket `lakehouse`. Re-running the seed SHALL leave the same row count.

#### Scenario: Data in MinIO
- **WHEN** the seed step has finished
- **THEN** bucket `lakehouse` contains Parquet data files and Iceberg metadata JSON files for `sales.orders`

#### Scenario: Seed is repeatable
- **WHEN** the seed step is run a second time
- **THEN** `SELECT count(*) FROM sales.orders` returns the same count as after the first run

### Requirement: Clean teardown
Running `docker compose down -v` SHALL remove all containers and volumes the stack created.

#### Scenario: Teardown
- **WHEN** the user runs `docker compose down -v`
- **THEN** no containers or named volumes from the stack remain

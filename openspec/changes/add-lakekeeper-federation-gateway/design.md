# Design

## Context

See proposal.md, "Why". The facts below were checked against the upstream docs in December 2026 and shape the approach:

- **UC OSS 0.8.0**:
  - Serves its REST API at `http://<host>:8080/api/2.1/unity-catalog`.
  - Serves an Iceberg REST catalog at `.../api/2.1/unity-catalog/iceberg`, with paths such as `/v1/config` and `/v1/catalogs/{catalog}/namespaces/...`. It serves only UC's own tables (format `ICEBERG`, and Delta tables with UniForm metadata).
  - Has no foreign-catalog or federation extension point.
  - Its Spark connector (`io.unitycatalog.spark.UCSingleCatalog`) lists Iceberg tables but cannot read them. Iceberg reads go through Iceberg's own `SparkCatalog` with `type=rest`.
  - Trino has no UC connector. The UC docs use Trino's generic Iceberg REST connector.
- **Lakekeeper 0.15.x** (`quay.io/lakekeeper/catalog`, port 8181):
  - Needs Postgres 15 or newer, and a `migrate` step before `serve`.
  - Serves the Iceberg REST catalog at `/catalog` and the management API at `/management/v1`.
  - Is bootstrapped once with `POST /management/v1/bootstrap` and gets a warehouse with an S3-compatible storage profile through `POST /management/v1/warehouse`.
  - Clients select the warehouse with the `warehouse=<name>` property.
  - The upstream example (`examples/minimal`) runs without authentication.

So both engines that can actually read Iceberg tables, Spark's `SparkCatalog` and Trino's Iceberg connector, speak the Iceberg REST protocol. The gateway therefore federates at the Iceberg REST layer, and adds a UC REST API view so UC-native clients can also discover the federated tables.

## Goals / Non-Goals

**Goals:**

- A stateless Java gateway that federates Lakekeeper warehouses into a Unity Catalog view, for both the Iceberg REST and the UC REST protocols.
- A one-command local stack that ends with a seeded Iceberg table in Lakekeeper whose files are in MinIO.
- Spark and Trino demos that point only at the gateway.

**Non-Goals:**

- Writing to federated tables (create, commit, drop or rename through the gateway).
- Authentication, authorization or user identity propagation. Everything runs with auth disabled.
- Credential vending or remote signing. Engines use static MinIO credentials.
- Copying or syncing metadata into UC's database. Nothing is persisted by the gateway.
- Production hardening (high availability, TLS, rate limiting).

## Decisions

### D1: Federate at the protocol edge with a gateway, not by syncing or forking

The user chose option B. A sync job would make tables visible in UC but not readable through it. A fork of UC OSS would carry a high maintenance cost. The gateway leaves both servers unmodified.

### D2: Java 21, Javalin and the JDK HTTP client, shipped as one shaded jar

- Javalin keeps the HTTP surface small and explicit, and it starts fast in a container.
- Upstream calls use `java.net.http.HttpClient`, and Jackson handles JSON.
- Iceberg REST request and response models come from `org.apache.iceberg:iceberg-core`, which gives us `RESTSerializers`. They are used only where the gateway must read or rewrite a payload (config, list namespaces, list tables, load table). Every other call is forwarded as a byte stream.

Alternatives considered:

- Spring Boot: heavier, with no needed features.
- Quarkus: native-image complexity for no gain here.

### D3: Route by catalog name through the Iceberg REST prefix

Clients connect to `http://gateway:8090/iceberg` with `warehouse=<catalog-name>`. `GET /v1/config?warehouse=X` decides the route:

- If `X` is a federated catalog, the gateway calls Lakekeeper's `/catalog/v1/config?warehouse=<lk-warehouse>`. It then returns Lakekeeper's `defaults` and `overrides` with `prefix` rewritten to `fed/<X>`.
- Otherwise the gateway proxies UC's `/v1/config?warehouse=X`. UC's own prefix (for example `catalogs/X`) is kept and namespaced as `uc/<uc-prefix>`.

Every later call carries the prefix, so routing is stateless. `/v1/fed/<X>/...` is forwarded to `/catalog/v1/<lakekeeper-prefix>/...`, and `/v1/uc/...` to UC's Iceberg endpoint.

The gateway resolves each Lakekeeper prefix once per catalog and caches it, with a TTL and a refresh when a request fails.

Alternative considered: separate gateway ports per catalog. That needs more configuration in every engine and is not a single entry point.

### D4: Read-only enforcement for federated catalogs

For `fed/*` prefixes the gateway allows `GET` and `HEAD`. It also allows the read-only `POST` endpoints: `.../tables/{t}/metrics` for scan reports, and `.../plan`, `.../tasks` if they are present. Every other mutating method or path gets HTTP 405, with an Iceberg `ErrorModel` body of type `NotAllowedException`.

UC-native prefixes are passed through unchanged, so UC's own write rules apply.

### D5: UC REST API view by merging, not by storing

The gateway proxies `/api/2.1/unity-catalog/**` to UC and merges the federated entries into these calls:

- `GET /catalogs` appends a `CatalogInfo` for each federated catalog. Its `comment` says it is federated from Lakekeeper, and `properties` include `federation.source=lakekeeper` and `federation.warehouse=<lk-warehouse>`.
- `GET /catalogs/{fed}` returns that `CatalogInfo`.
- `GET /schemas?catalog_name={fed}` is built from Lakekeeper's list-namespaces. Only first-level namespaces become schemas. Nested namespaces are flattened with `.` escaped as `__` (see Risks).
- `GET /schemas/{fed}.{schema}` is built from Lakekeeper's load-namespace.
- `GET /tables?catalog_name={fed}&schema_name=S` is built from Lakekeeper's list-tables. Each entry has `data_source_format=ICEBERG` and `table_type=EXTERNAL`, and its `storage_location` is filled from the table's `location`.
- `GET /tables/{fed}.{S}.{T}` loads the table from Lakekeeper and maps its schema to UC `ColumnInfo` objects (name, type name and JSON, position, nullable).
- Mutating calls under a federated catalog get HTTP 403 with UC's error shape (`error_code=PERMISSION_DENIED`).

Paging: federated listings use Lakekeeper's `pageToken` and `next-page-token` and give them to UC clients as `next_page_token`. The merged `/catalogs` list adds federated catalogs only to the last UC page.

### D6: Static MinIO credentials; no vending

- The demo warehouse is created with `sts-enabled=false` and `remote-signing-enabled=false`.
- The gateway removes `X-Iceberg-Access-Delegation` from federated requests, so Lakekeeper never returns vended or signing properties.
- Spark and Trino are configured with MinIO's endpoint, path-style access and static keys.

Alternative considered: passing through remote signing. That requires rewriting `s3.signer.uri` and proxying the signer endpoint, which is deferred.

### D7: Configuration with YAML and environment variables, validated at startup

`federation.yaml`, mounted into the container:

```yaml
uc:
  base-url: http://unitycatalog:8080
federated-catalogs:
  - name: lakekeeper
    type: lakekeeper
    base-url: http://lakekeeper:8181
    warehouse: demo
```

Environment variables override the values in the file. Startup fails fast in these cases:

- a duplicate name;
- a name that clashes with a UC catalog that already exists (checked at startup and on each `/catalogs` merge, with the UC catalog winning and a warning logged);
- a name that is not a valid identifier;
- a malformed URL.

### D8: Seed and demo with Spark SQL against Lakekeeper directly

The seed job (`demo/spark/seed.py`) writes through Lakekeeper's own REST endpoint, because federated catalogs are read-only. It creates namespace `sales` and table `sales.orders` (about 1,000 rows across a few dates, partitioned by day), with its files in `s3://lakehouse/demo/...` on MinIO. The job is idempotent: create-if-not-exists, then overwrite.

The demo script (`demo/spark/read_via_uc.py`) configures a single Iceberg `SparkCatalog` named `uc`, pointed at the gateway. Its `warehouse` is the federated catalog name. The script then runs `SHOW NAMESPACES`, `SHOW TABLES` and an aggregate `SELECT`.

### D9: Compose topology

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
        v      v                                 trino :8080 (host 8081)
   postgres   minio :9000 <---- data files read directly by spark/trino
```

One-shot services: `lakekeeper-migrate`, `lakekeeper-bootstrap`, `create-warehouse`, `minio-init` (creates the bucket) and `seed`. Their `depends_on` conditions order startup so that `docker compose up` finishes with data in place.

## Risks / Trade-offs

- **UC OSS has no published Docker image** that I could confirm. → Build from a pinned source tag (`v0.8.0`) in a multi-stage Dockerfile. If a published image is found, switch to it.
- **Iceberg REST spec drift** between Lakekeeper, UC and engine clients (new endpoints, `/v1/config` fields). → Byte-stream passthrough by default. Only the payloads listed in D3 and D5 are parsed. Contract tests run against the pinned upstream versions.
- **Prefix rewriting breaks clients that cache absolute URLs**, such as an `s3.signer.uri` pointing at Lakekeeper. → Vending and signing are disabled (D6). Integration tests check that no Lakekeeper URL leaks out of the gateway's responses.
- **Nested namespaces do not fit UC's two-level `catalog.schema` model.** → Flatten them for the UC view. The Iceberg REST view still exposes the full nesting. This is documented as a limitation.
- **Name collision** between a federated catalog and a UC catalog. → The UC catalog wins, and the gateway logs a warning and exposes the federated one only through the Iceberg REST view (D7).
- **Lakekeeper is unavailable.** → Federated calls return 503 (`ServiceUnavailableException`). UC-native calls keep working, and `/catalogs` leaves out federated entries with a warning header.
- **MinIO licensing and image changes.** → Pin a specific `minio/minio` release tag.

## Implementation Notes

The implementation differs from the decisions above in these ways:

- **D2**: The gateway rewrites payloads with Jackson trees. `iceberg-core` is used only by the contract tests (`RESTCatalog`).
- **D3**: Lakekeeper reports its warehouse prefix in `defaults` and adds an `overrides.uri` that points back at Lakekeeper. The gateway removes both and sets `prefix=fed/<name>`.
- **D4**: The federated `/v1/config` advertises Lakekeeper's endpoints unchanged, mutations included. Without them, Iceberg clients (Spark, Trino) refuse writes on their own with a generic "endpoint not supported" error. With them, the write reaches the gateway and gets the 405 read-only message. `GET .../credentials` is answered with an empty list and is never forwarded.
- **D5**: Federated schema and table listings are paged in the gateway with opaque offset tokens. Lakekeeper's page tokens are not reused.
- **D9**: Bootstrap and warehouse creation run in one idempotent one-shot service, `lakekeeper-setup`. Trino depends on `seed`, so that `docker compose up --wait` finishes only once the data is in place.
- **Risks**: A published `unitycatalog/unitycatalog:v0.8.0` image exists, so Unity Catalog is not built from source. The official `minio/minio` images are no longer on Docker Hub, so the stack pins `pgsty/minio`, a community build of the open-source MinIO server (see `docs/versions.md`).

## Migration Plan

This is a new project, so nothing is migrated. Rollback is `docker compose down -v`.

## Open Questions

- The exact pinned versions (Spark, Iceberg runtime, Trino and the MinIO tag) are chosen in task 1.2 from what is current and compatible at implementation time. That choice does not change the specs.

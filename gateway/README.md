# uc-federation-gateway

This is a stateless Java 21 service. It presents open-source Unity Catalog and one or more Lakekeeper
warehouses as a single catalog. Each Lakekeeper warehouse appears as a **read-only** Unity Catalog
catalog.

| Path | Protocol | Behaviour |
|---|---|---|
| `/iceberg/v1/config?warehouse=<catalog>` | Iceberg REST | Picks the route. A federated catalog gets prefix `fed/<catalog>`. Any other name goes to Unity Catalog, with prefix `uc/<uc-prefix>`. |
| `/iceberg/v1/fed/<catalog>/...` | Iceberg REST | Forwarded to the Lakekeeper warehouse. Reads, `metrics` and scan planning are allowed. Every mutation gets **405**. |
| `/iceberg/v1/uc/...` | Iceberg REST | Forwarded to Unity Catalog's Iceberg endpoint unchanged. |
| `/api/2.1/unity-catalog/...` | Unity Catalog REST | Forwarded to UC. Catalogs, schemas and tables of federated catalogs are answered from Lakekeeper. Mutations on them get **403** `PERMISSION_DENIED`. |
| `/health` | JSON | Reachability of UC and of each federated source (`UP`, `DEGRADED` or `DOWN`). |

Federated responses never carry vended credentials, remote-signing settings or Lakekeeper URLs.
Engines read the data files with their own storage configuration.

## Configuration

The gateway reads `federation.yaml`. You give its path as the first argument or in `$GATEWAY_CONFIG`.

```yaml
server:
  port: 8090                    # optional, default 8090
  upstream-timeout-seconds: 10  # optional, default 10
uc:
  base-url: http://unitycatalog:8080
federated-catalogs:
  - name: lakekeeper            # UC-visible catalog name: [A-Za-z_][A-Za-z0-9_]*
    type: lakekeeper            # only "lakekeeper" is supported
    base-url: http://lakekeeper:8181
    warehouse: demo             # Lakekeeper warehouse name
```

These environment variables override the file:

| Variable | Overrides |
|---|---|
| `GATEWAY_PORT` | `server.port` |
| `GATEWAY_UC_BASE_URL` | `uc.base-url` |
| `GATEWAY_UPSTREAM_TIMEOUT_SECONDS` | `server.upstream-timeout-seconds` |
| `GATEWAY_FED_<NAME>_BASE_URL` | `base-url` of the catalog `<name>` (upper-cased) |
| `GATEWAY_FED_<NAME>_WAREHOUSE` | `warehouse` of the catalog `<name>` |

Startup fails, with a non-zero exit and a message that names the entry, in these cases:
- a duplicate catalog name;
- an invalid catalog name;
- an unsupported `type`;
- a malformed URL;
- a missing `uc.base-url` or `warehouse`.

If a federated catalog has the same name as a Unity Catalog catalog, the UC catalog wins in the UC
API view. The gateway logs a warning and adds an `X-Federation-Warning` header. The federated
catalog is still reachable through the Iceberg REST endpoint.

## Build and test

```bash
mvn package
```

```bash
java -jar target/uc-federation-gateway.jar ../docker/gateway/federation.yaml
```

The contract tests start Lakekeeper, Postgres, MinIO and Unity Catalog in Docker, so they need a
running Docker daemon:

```bash
mvn verify -Dcontract=true
```

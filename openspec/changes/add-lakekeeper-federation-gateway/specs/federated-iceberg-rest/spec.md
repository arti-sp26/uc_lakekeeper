# Spec Delta

## Purpose

Provides a single Iceberg REST catalog endpoint through which engines read both Unity Catalog's own Iceberg tables and the Iceberg tables of federated Lakekeeper warehouses.

## ADDED Requirements

### Requirement: Single Iceberg REST endpoint selected by warehouse
The gateway SHALL serve the Iceberg REST catalog protocol under one base path. A client selects a catalog by passing its name as the `warehouse` parameter of `GET /v1/config`. The response SHALL carry a `prefix` override that routes the client's later requests to the selected catalog.

#### Scenario: Config for a federated catalog
- **WHEN** a client calls `GET /v1/config?warehouse=lakekeeper` and `lakekeeper` is a federated catalog
- **THEN** the response is HTTP 200 and contains a `prefix` override that identifies the federated catalog `lakekeeper`

#### Scenario: Config for a UC-native catalog
- **WHEN** a client calls `GET /v1/config?warehouse=unity` and `unity` is a UC-native catalog
- **THEN** the response is HTTP 200 and contains a `prefix` override that routes to Unity Catalog's Iceberg endpoint for `unity`

#### Scenario: Unknown warehouse
- **WHEN** a client calls `GET /v1/config?warehouse=nope` and neither UC nor the federation configuration knows `nope`
- **THEN** the response is an Iceberg error with HTTP 404 or 400, as Unity Catalog's Iceberg endpoint returns it

### Requirement: Federated reads reach Lakekeeper
Under a federated prefix, the gateway SHALL answer namespace and table read operations (list namespaces, load namespace, list tables, load table, table exists) with the data of the configured Lakekeeper warehouse.

#### Scenario: Load a federated table
- **WHEN** a client loads table `sales.orders` under the `lakekeeper` prefix and that table exists in the Lakekeeper warehouse `demo`
- **THEN** the response is HTTP 200 and carries the table's current `metadata-location` and metadata exactly as Lakekeeper reports them

#### Scenario: List federated namespaces
- **WHEN** a client lists namespaces under the `lakekeeper` prefix
- **THEN** the response contains `sales`

### Requirement: UC-native passthrough
Under a UC-native prefix, the gateway SHALL forward requests to Unity Catalog's Iceberg REST endpoint. It returns UC's status codes and bodies unchanged, apart from prefix rewriting.

#### Scenario: Load a UC-native table
- **WHEN** a client loads a table under a UC-native prefix
- **THEN** the gateway returns the same status and body that Unity Catalog's Iceberg endpoint returns for that table

### Requirement: Federated catalogs are read-only
Under a federated prefix, the gateway SHALL reject every request that would change catalog state. That covers creating, updating, renaming or dropping namespaces and tables, registering tables, and committing transactions. The gateway SHALL answer HTTP 405 with an Iceberg error body and SHALL NOT forward the request to Lakekeeper. Metrics reports SHALL be accepted.

#### Scenario: Create table rejected
- **WHEN** a client sends `POST .../namespaces/sales/tables` under the `lakekeeper` prefix
- **THEN** the response is HTTP 405 with an Iceberg error body, and Lakekeeper receives no request

#### Scenario: Drop table rejected
- **WHEN** a client sends `DELETE .../namespaces/sales/tables/orders` under the `lakekeeper` prefix
- **THEN** the response is HTTP 405 and the table still exists in Lakekeeper

#### Scenario: Scan metrics accepted
- **WHEN** a client posts a metrics report for `sales.orders` under the `lakekeeper` prefix
- **THEN** the response is a 2xx status

### Requirement: No upstream addresses or delegated credentials leak
Responses for federated catalogs SHALL NOT contain URLs pointing at Lakekeeper's address, and SHALL NOT contain vended storage credentials or remote-signing settings.

#### Scenario: Load-table response is clean
- **WHEN** a client loads `sales.orders` under the `lakekeeper` prefix while sending header `X-Iceberg-Access-Delegation: vended-credentials`
- **THEN** the response contains no Lakekeeper base URL, no `s3.access-key-id` or `s3.session-token` values, and no `s3.remote-signing-enabled=true`

### Requirement: Upstream failure handling
When a federated source is unreachable or times out, the gateway SHALL answer HTTP 503 with an Iceberg error body that names the federated catalog. UC-native requests SHALL be unaffected.

#### Scenario: Lakekeeper down
- **WHEN** Lakekeeper is stopped and a client loads a table under the `lakekeeper` prefix
- **THEN** the response is HTTP 503 with an error message naming catalog `lakekeeper`

#### Scenario: UC-native unaffected
- **WHEN** Lakekeeper is stopped and a client lists namespaces under a UC-native prefix
- **THEN** the response matches what Unity Catalog returns

# Spec Delta

## Purpose

Makes federated Lakekeeper warehouses discoverable through the Unity Catalog REST API, so UC clients see their namespaces as schemas and their Iceberg tables as UC tables alongside UC-native objects.

## ADDED Requirements

### Requirement: Federated catalogs listed with UC catalogs
`GET /api/2.1/unity-catalog/catalogs` on the gateway SHALL return every UC-native catalog plus one catalog per federated entry. Each federated catalog SHALL carry the properties `federation.source=lakekeeper` and `federation.warehouse=<warehouse>`.

#### Scenario: List catalogs
- **WHEN** UC has catalog `unity` and the configuration registers federated catalog `lakekeeper`
- **THEN** the response lists both `unity` and `lakekeeper`, and `lakekeeper` has property `federation.source=lakekeeper`

#### Scenario: Get a federated catalog
- **WHEN** a client calls `GET /api/2.1/unity-catalog/catalogs/lakekeeper`
- **THEN** the response is HTTP 200 with `name=lakekeeper` and the federation properties

#### Scenario: Federated source down while listing
- **WHEN** Lakekeeper is unreachable and a client lists catalogs
- **THEN** the response is still HTTP 200 with the UC-native catalogs, and federated catalogs whose sources are unreachable are left out

### Requirement: Namespaces appear as schemas
For a federated catalog, the schema list and get operations SHALL return one schema per top-level Lakekeeper namespace, with `catalog_name` set to the federated catalog and `full_name` set to `<catalog>.<schema>`. A nested namespace SHALL appear as one schema whose levels are joined with `__`.

#### Scenario: List schemas
- **WHEN** a client calls `GET /api/2.1/unity-catalog/schemas?catalog_name=lakekeeper` and Lakekeeper has namespace `sales`
- **THEN** the response contains a schema with `name=sales` and `full_name=lakekeeper.sales`

#### Scenario: Nested namespace
- **WHEN** Lakekeeper has nested namespace `sales.eu`
- **THEN** the schema list contains `sales__eu`

### Requirement: Iceberg tables appear as UC tables
For a federated schema, the table list and get operations SHALL return each Lakekeeper table with `data_source_format=ICEBERG`, `table_type=EXTERNAL`, `storage_location` set to the table location, and `catalog_name`, `schema_name` and `name` identifying it as `<catalog>.<schema>.<table>` (UC's `TableInfo` has no `full_name` field).

#### Scenario: List tables
- **WHEN** a client calls `GET /api/2.1/unity-catalog/tables?catalog_name=lakekeeper&schema_name=sales`
- **THEN** the response contains table `orders` with `data_source_format=ICEBERG` and a `storage_location` beginning with `s3://`

#### Scenario: Get table with columns
- **WHEN** a client calls `GET /api/2.1/unity-catalog/tables/lakekeeper.sales.orders`
- **THEN** the response lists the table's columns in Iceberg schema order, each with its name, type, position and nullability

#### Scenario: Missing table
- **WHEN** a client gets `lakekeeper.sales.nope`
- **THEN** the response is HTTP 404 with `error_code=TABLE_DOES_NOT_EXIST` (or the nearest UC error code)

### Requirement: Paging over federated listings
Schema and table listings for federated catalogs SHALL honour `max_results` and return a `next_page_token` whenever more results remain. Passing that token back SHALL return the next page.

#### Scenario: Paged tables
- **WHEN** schema `sales` has 3 tables and a client lists it with `max_results=2`
- **THEN** the first response has 2 tables and a `next_page_token`, and the follow-up request returns the remaining table and no token

### Requirement: Federated UC objects are read-only
Create, update and delete calls on the UC REST API that target a federated catalog, or any schema or table in it, SHALL be rejected with HTTP 403 and `error_code=PERMISSION_DENIED`. They SHALL NOT reach Unity Catalog or Lakekeeper.

#### Scenario: Create schema rejected
- **WHEN** a client sends `POST /api/2.1/unity-catalog/schemas` with `catalog_name=lakekeeper`
- **THEN** the response is HTTP 403 with `error_code=PERMISSION_DENIED`

### Requirement: UC-native API passthrough
UC REST API calls that do not target a federated catalog SHALL be forwarded to Unity Catalog, and its responses returned unchanged.

#### Scenario: Create a UC-native schema
- **WHEN** a client sends `POST /api/2.1/unity-catalog/schemas` with `catalog_name=unity`
- **THEN** the schema is created in Unity Catalog and the gateway returns UC's response

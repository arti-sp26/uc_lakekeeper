# Spec Delta

## Purpose

Shows end to end that the Lakekeeper Iceberg table can be discovered and queried through the Unity Catalog side (the federation gateway) from Spark and from Trino, without engines pointing at Lakekeeper.

## ADDED Requirements

### Requirement: Spark script reads the federated table through the gateway
The project SHALL provide a single Spark script that configures exactly one catalog, pointed at the gateway, and selects the federated catalog by name. The script SHALL list namespaces and tables, print sample rows from `sales.orders`, and print an aggregate (total amount by country). Its catalog configuration SHALL NOT reference Lakekeeper's address.

#### Scenario: Run the Spark demo
- **WHEN** the stack is up and seeded, and the user runs the documented command that starts the Spark demo
- **THEN** the output lists namespace `sales` and table `orders`, shows sample rows, and prints a total for each country, and the process exits with status 0

#### Scenario: Results match the source
- **WHEN** the Spark demo prints `count(*)` for `sales.orders`
- **THEN** the number equals the count returned by querying Lakekeeper directly

#### Scenario: Gateway is the only catalog endpoint
- **WHEN** the demo's catalog configuration is inspected
- **THEN** its catalog URI is the gateway's Iceberg endpoint and no Lakekeeper URL appears in it

### Requirement: Spark demo shows the Unity Catalog view
The Spark demo SHALL also call the gateway's Unity Catalog REST API and print the federated catalog, schema and table as UC reports them, including `data_source_format=ICEBERG`.

#### Scenario: UC metadata printed
- **WHEN** the Spark demo runs
- **THEN** its output includes `lakekeeper.sales.orders` with format `ICEBERG`

### Requirement: Trino queries the federated table through the gateway
The stack SHALL include a Trino catalog configured with the Iceberg REST connector against the gateway, selecting the federated catalog. A documented query SHALL return the same aggregate as the Spark demo.

#### Scenario: Trino query
- **WHEN** the user runs the documented `trino` CLI command `SELECT country, sum(amount) FROM lakekeeper.sales.orders GROUP BY country`
- **THEN** the results equal the per-country totals printed by the Spark demo

#### Scenario: Trino write rejected
- **WHEN** the user runs `INSERT INTO lakekeeper.sales.orders ...` through Trino
- **THEN** the statement fails with an error stating that the federated catalog is read-only, and the table's row count is unchanged

### Requirement: Documented walkthrough
The project README SHALL document the prerequisites, the startup command, the seed, the Spark demo command, the Trino query, the expected output, and teardown. Every documented command SHALL run as written on a clean stack.

#### Scenario: Follow the README
- **WHEN** a new user follows the README from top to bottom on a clean machine with Docker
- **THEN** every command succeeds and the outputs match the documented expectations

# Spec Delta

## Purpose

Defines how operators register foreign Lakekeeper warehouses with the federation gateway so they appear as Unity Catalog catalogs, and how invalid registrations are rejected.

## ADDED Requirements

### Requirement: Declarative registration of federated catalogs
The gateway SHALL read a configuration file that lists federated catalogs. Each entry gives a UC-visible catalog name, the source type `lakekeeper`, the Lakekeeper base URL and the Lakekeeper warehouse name. The file also gives the base URL of the Unity Catalog server.

#### Scenario: Valid configuration registers a catalog
- **WHEN** the gateway starts with a configuration that registers catalog `lakekeeper` with warehouse `demo` at `http://lakekeeper:8181`
- **THEN** the gateway starts successfully and exposes a federated catalog named `lakekeeper`

#### Scenario: Environment variables override file values
- **WHEN** the configuration file sets the UC base URL to `http://a:8080` and an environment override sets it to `http://b:8080`
- **THEN** the gateway sends UC-native requests to `http://b:8080`

### Requirement: Invalid configuration fails fast
The gateway SHALL refuse to start, exit with a non-zero status, and log the offending entry when the configuration has any of these problems: a duplicate catalog name, a catalog name that is not a valid identifier (letters, digits and underscores, not starting with a digit), an unsupported source type, or a malformed URL.

#### Scenario: Duplicate catalog name
- **WHEN** two federated entries are both named `lakekeeper`
- **THEN** the gateway exits with a non-zero status and the log names the duplicate `lakekeeper`

#### Scenario: Malformed URL
- **WHEN** a federated entry has base URL `not a url`
- **THEN** the gateway exits with a non-zero status and the log names that entry

### Requirement: Name collisions with UC-native catalogs
When a federated catalog name matches a catalog that exists in Unity Catalog, the UC-native catalog SHALL win in the Unity Catalog REST API view. The gateway SHALL log a warning naming the collision.

#### Scenario: Federated name already used in UC
- **WHEN** UC already has a catalog `lakekeeper` and the configuration also registers a federated catalog `lakekeeper`
- **THEN** `GET /api/2.1/unity-catalog/catalogs/lakekeeper` returns the UC-native catalog and the gateway log contains a collision warning

### Requirement: Health reporting
The gateway SHALL expose a health endpoint. It reports overall readiness and the reachability of Unity Catalog and of each federated source.

#### Scenario: All upstreams reachable
- **WHEN** UC and Lakekeeper are both reachable and a client calls the health endpoint
- **THEN** the response is HTTP 200 and lists each upstream as `UP`

#### Scenario: Federated source down
- **WHEN** Lakekeeper is unreachable and a client calls the health endpoint
- **THEN** the response lists Lakekeeper as `DOWN` and Unity Catalog as `UP`

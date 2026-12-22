# Pinned versions

Checked on 2026-12-21. Image tags are set in `docker/.env`, and Java library versions in `gateway/pom.xml`.

| Component | Version | Notes |
|---|---|---|
| Unity Catalog OSS | `unitycatalog/unitycatalog:v0.8.0` | Published image. Auth is disabled by default and it ships the sample catalog `unity`. |
| Lakekeeper | `quay.io/lakekeeper/catalog:v0.15.3` | Iceberg REST at `/catalog` and management API at `/management/v1`. |
| Postgres | `postgres:17` | Lakekeeper backend (needs 15 or newer). |
| MinIO | `pgsty/minio:RELEASE.2026-08-04T00-00-00Z` | The official `minio/minio` images are no longer on Docker Hub. This is a community build of the open-source MinIO server, published by the same group that publishes Lakekeeper's example storage image. |
| MinIO client | `pgsty/mc:RELEASE.2026-12-16T00-00-00Z` | Creates the bucket and lists objects. |
| Apache Spark | `apache/spark:3.5.7-scala2.12-java17-python3-ubuntu` | Scala 2.12, Java 17 (Iceberg 1.12 needs Java 17), Python 3. |
| Iceberg (Spark runtime, AWS bundle, gateway tests) | `1.12.0` | `iceberg-spark-runtime-3.5_2.12`, `iceberg-aws-bundle`, `iceberg-core`. |
| Trino | `trinodb/trino:484` | Iceberg connector with a REST catalog and native S3. |
| Gateway runtime | Java 21 (`eclipse-temurin:21-jre`) | Built with `maven:3.9-eclipse-temurin-21`. |
| Javalin | 6.7.0 | HTTP server. |
| Jackson | 2.23.1 | JSON and YAML. |
| JUnit / WireMock / Testcontainers | 6.1.3 / 3.13.3 / 2.0.5 | Tests. |

"""Verification helper for scripts/e2e.sh: counts sales.orders by reading Lakekeeper DIRECTLY
(bypassing the gateway), so the gateway result can be compared with the source of truth."""
import os

from pyspark.sql import SparkSession

spark = (
    SparkSession.builder.appName("count-direct")
    .config("spark.sql.catalog.lk", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.lk.type", "rest")
    .config("spark.sql.catalog.lk.uri", "http://lakekeeper:8181/catalog")
    .config("spark.sql.catalog.lk.warehouse", "demo")
    .config("spark.sql.catalog.lk.io-impl", "org.apache.iceberg.aws.s3.S3FileIO")
    .config("spark.sql.catalog.lk.s3.endpoint", os.environ.get("S3_ENDPOINT", "http://minio:9000"))
    .config("spark.sql.catalog.lk.s3.path-style-access", "true")
    .config("spark.sql.catalog.lk.s3.access-key-id", os.environ["AWS_ACCESS_KEY_ID"])
    .config("spark.sql.catalog.lk.s3.secret-access-key", os.environ["AWS_SECRET_ACCESS_KEY"])
    .config("spark.sql.catalog.lk.client.region", os.environ.get("AWS_REGION", "local-01"))
    .getOrCreate()
)
print(f"DIRECT_COUNT {spark.table('lk.sales.orders').count()}")
spark.stop()

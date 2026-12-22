"""Seed the sample Iceberg table `sales.orders` into Lakekeeper warehouse `demo`.

This job talks to Lakekeeper *directly*: federated catalogs are read-only
through the gateway, so Lakekeeper remains the writer of its own tables.
Data and metadata files land in MinIO bucket `lakehouse`.

The data is deterministic and the table is overwritten on every run, so
re-running the seed always leaves the same row count.
"""
import os
import random
from datetime import datetime, timedelta
from decimal import Decimal

from pyspark.sql import SparkSession
from pyspark.sql.types import (DecimalType, LongType, StringType, StructField,
                               StructType, TimestampType)

LAKEKEEPER_URI = os.environ.get("LAKEKEEPER_URI", "http://lakekeeper:8181/catalog")
WAREHOUSE = os.environ.get("LAKEKEEPER_WAREHOUSE", "demo")
ROWS = int(os.environ.get("SEED_ROWS", "1000"))

spark = (
    SparkSession.builder.appName("seed-lakekeeper")
    .config("spark.sql.extensions",
            "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
    .config("spark.sql.catalog.lk", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.lk.type", "rest")
    .config("spark.sql.catalog.lk.uri", LAKEKEEPER_URI)
    .config("spark.sql.catalog.lk.warehouse", WAREHOUSE)
    .config("spark.sql.catalog.lk.io-impl", "org.apache.iceberg.aws.s3.S3FileIO")
    .config("spark.sql.catalog.lk.s3.endpoint", os.environ.get("S3_ENDPOINT", "http://minio:9000"))
    .config("spark.sql.catalog.lk.s3.path-style-access", "true")
    .config("spark.sql.catalog.lk.s3.access-key-id", os.environ["AWS_ACCESS_KEY_ID"])
    .config("spark.sql.catalog.lk.s3.secret-access-key", os.environ["AWS_SECRET_ACCESS_KEY"])
    .config("spark.sql.catalog.lk.client.region", os.environ.get("AWS_REGION", "local-01"))
    .getOrCreate()
)
spark.sparkContext.setLogLevel("WARN")

spark.sql("CREATE NAMESPACE IF NOT EXISTS lk.sales")
spark.sql("""
    CREATE TABLE IF NOT EXISTS lk.sales.orders (
        order_id  BIGINT,
        customer  STRING,
        amount    DECIMAL(10, 2),
        order_ts  TIMESTAMP,
        country   STRING
    )
    USING iceberg
    PARTITIONED BY (days(order_ts))
""")

rng = random.Random(42)  # deterministic sample data
countries = ["DE", "FR", "NL", "US", "SE", "ES"]
customers = [f"customer_{i:03d}" for i in range(1, 121)]
start = datetime(2026, 12, 1)
rows = [
    (
        i,
        rng.choice(customers),
        Decimal(rng.randint(500, 50000)) / Decimal(100),
        start + timedelta(days=rng.randint(0, 6), seconds=rng.randint(0, 86399)),
        rng.choice(countries),
    )
    for i in range(1, ROWS + 1)
]
schema = StructType([
    StructField("order_id", LongType()),
    StructField("customer", StringType()),
    StructField("amount", DecimalType(10, 2)),
    StructField("order_ts", TimestampType()),
    StructField("country", StringType()),
])
df = spark.createDataFrame(rows, schema)

# Full overwrite keeps the seed idempotent.
df.writeTo("lk.sales.orders").overwritePartitions()
spark.sql("DELETE FROM lk.sales.orders WHERE order_id > {}".format(ROWS))

count = spark.table("lk.sales.orders").count()
location = spark.sql("DESCRIBE TABLE EXTENDED lk.sales.orders") \
    .filter("col_name = 'Location'").collect()[0]["data_type"]
print(f"SEED OK: lk.sales.orders has {count} rows at {location}")
spark.stop()

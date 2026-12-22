"""Read the Lakekeeper Iceberg table `sales.orders` through the Unity Catalog side.

Spark is configured with exactly ONE catalog, `uc`. It points at the federation gateway's
Iceberg REST endpoint and selects the federated catalog `lakekeeper` by name. No Lakekeeper
address appears anywhere in this configuration: the gateway resolves it.

The script also calls the gateway's Unity Catalog REST API, to show how UC reports the
federated table.
"""
import json
import os
import urllib.request

from pyspark.sql import SparkSession

GATEWAY = os.environ.get("GATEWAY_URL", "http://gateway:8090")
CATALOG = os.environ.get("FEDERATED_CATALOG", "lakekeeper")
UC_API = f"{GATEWAY}/api/2.1/unity-catalog"


def uc_get(path):
    with urllib.request.urlopen(f"{UC_API}{path}") as r:
        return json.load(r)


def banner(title):
    print(f"\n=== {title} " + "=" * max(0, 60 - len(title)))


# --------------------------------------------------- Unity Catalog REST view
banner("Unity Catalog view (via gateway)")
catalogs = uc_get("/catalogs")["catalogs"]
for c in catalogs:
    src = c.get("properties", {}).get("federation.source", "unity-catalog")
    print(f"catalog {c['name']:<12} source={src}")
for s in uc_get(f"/schemas?catalog_name={CATALOG}")["schemas"]:
    print(f"schema  {s['full_name']}")
table = uc_get(f"/tables/{CATALOG}.sales.orders")
print(f"table   {table['catalog_name']}.{table['schema_name']}.{table['name']}  "
      f"format={table['data_source_format']}  type={table['table_type']}")
print(f"        location={table['storage_location']}")
print("        columns=" + ", ".join(f"{c['name']}:{c['type_text']}" for c in table["columns"]))

# ------------------------------------------------- Spark via the gateway only
spark = (
    SparkSession.builder.appName("read-lakekeeper-via-unity-catalog")
    .config("spark.sql.extensions",
            "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
    .config("spark.sql.defaultCatalog", "uc")
    .config("spark.sql.catalog.uc", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.uc.type", "rest")
    .config("spark.sql.catalog.uc.uri", f"{GATEWAY}/iceberg")      # the gateway, never Lakekeeper
    .config("spark.sql.catalog.uc.warehouse", CATALOG)              # federated catalog name
    # Data files are read straight from MinIO with static credentials (no vending).
    .config("spark.sql.catalog.uc.io-impl", "org.apache.iceberg.aws.s3.S3FileIO")
    .config("spark.sql.catalog.uc.s3.endpoint", os.environ.get("S3_ENDPOINT", "http://minio:9000"))
    .config("spark.sql.catalog.uc.s3.path-style-access", "true")
    .config("spark.sql.catalog.uc.s3.access-key-id", os.environ["AWS_ACCESS_KEY_ID"])
    .config("spark.sql.catalog.uc.s3.secret-access-key", os.environ["AWS_SECRET_ACCESS_KEY"])
    .config("spark.sql.catalog.uc.client.region", os.environ.get("AWS_REGION", "local-01"))
    .getOrCreate()
)
spark.sparkContext.setLogLevel("ERROR")

banner("SHOW NAMESPACES IN uc")
spark.sql("SHOW NAMESPACES IN uc").show(truncate=False)

banner("SHOW TABLES IN uc.sales")
spark.sql("SHOW TABLES IN uc.sales").show(truncate=False)

banner("Sample rows")
spark.sql("SELECT * FROM uc.sales.orders ORDER BY order_id LIMIT 5").show(truncate=False)

banner("Row count")
count = spark.sql("SELECT count(*) AS n FROM uc.sales.orders").collect()[0]["n"]
print(f"COUNT {count}")

banner("Total amount by country")
totals = spark.sql("""
    SELECT country, CAST(sum(amount) AS DECIMAL(12, 2)) AS total_amount, count(*) AS orders
    FROM uc.sales.orders GROUP BY country ORDER BY country
""")
totals.show(truncate=False)
for row in totals.collect():
    print(f"TOTAL {row['country']} {row['total_amount']}")

spark.stop()

#!/usr/bin/env bash
# Runs demo/spark/read_via_uc.py in the Spark container. It reads the Lakekeeper table
# through the federation gateway (the Unity Catalog side) only.
set -euo pipefail
cd "$(dirname "$0")/../docker"
exec docker compose run --rm -T spark \
  spark-submit --master 'local[2]' /opt/demo/read_via_uc.py "$@"

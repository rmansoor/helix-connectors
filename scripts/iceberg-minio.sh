#!/usr/bin/env bash
# Starts or stops a MinIO with an Iceberg table in it, for the DuckDB extension packages' test (CWBA-790,
# extensions/duckdb IcebergOnMinioTest), the same way locally and in CI. The key is generated on each start and kept in
# .kit/iceberg.env (owner-only, git-ignored). PyIceberg writes the table s3://lake/iceberg/sales (3 rows, amounts
# 10.00, 20.00 and 30.00) from a virtualenv in .kit/iceberg-venv.
#
#   scripts/iceberg-minio.sh start     # then: eval "$(scripts/iceberg-minio.sh env)"
#   scripts/iceberg-minio.sh stop
#
# ICEBERG_TABLE is the table's metadata file (PyIceberg writes no version-hint.text); ICEBERG_OTHER_TABLE is the same
# rows at s3://lake/other/sales, outside the test connection's prefix. KIT_DB_PORT_BASE moves the port.
set -euo pipefail
cmd=${1:?start|stop|env}
root=$(cd "$(dirname "$0")/.." && pwd)
state="$root/.kit"; mkdir -p "$state"; chmod 700 "$state"
envf="$state/iceberg.env"; name="helix-kit-iceberg-minio"
port=$((19100 + ${KIT_DB_PORT_BASE:-0}))
image=bitnamilegacy/minio:2025.7.23-debian-12-r5

case "$cmd" in
  start)
    docker rm -f "$name" >/dev/null 2>&1 || true
    key="kit$(openssl rand -hex 6)"; secret="$(openssl rand -hex 20)"
    docker run -d --name "$name" -p "127.0.0.1:$port:9000" -e MINIO_ROOT_USER="$key" -e MINIO_ROOT_PASSWORD="$secret" \
      -e MINIO_DEFAULT_BUCKETS=lake "$image" >/dev/null
    for _ in $(seq 1 60); do
      curl -sf "http://127.0.0.1:$port/minio/health/ready" >/dev/null 2>&1 && break; sleep 2
    done
    venv="$state/iceberg-venv"
    [ -x "$venv/bin/python" ] || python3 -m venv "$venv"
    "$venv/bin/pip" install -q 'pyiceberg[pyarrow,sql-sqlite]==0.10.0' >/dev/null
    read -r table other < <(ICEBERG_S3_ENDPOINT="http://127.0.0.1:$port" ICEBERG_KEY_ID="$key" ICEBERG_SECRET="$secret" \
      ICEBERG_CATALOG="$state/iceberg-catalog.db" "$venv/bin/python" - <<'PY'
import os
from decimal import Decimal
import pyarrow as pa
from pyiceberg.catalog.sql import SqlCatalog

if os.path.exists(os.environ["ICEBERG_CATALOG"]):
    os.remove(os.environ["ICEBERG_CATALOG"])
catalog = SqlCatalog("kit", uri="sqlite:///" + os.environ["ICEBERG_CATALOG"], warehouse="s3://lake/iceberg", **{
    "s3.endpoint": os.environ["ICEBERG_S3_ENDPOINT"], "s3.access-key-id": os.environ["ICEBERG_KEY_ID"],
    "s3.secret-access-key": os.environ["ICEBERG_SECRET"], "s3.region": "us-east-1", "s3.path-style-access": "true"})
catalog.create_namespace("kit")
rows = pa.table({"id": pa.array([1, 2, 3], pa.int32()),
                 "amount": pa.array([Decimal("10.00"), Decimal("20.00"), Decimal("30.00")], pa.decimal128(9, 2))})
t = catalog.create_table("kit.sales", schema=rows.schema, location="s3://lake/iceberg/sales")
t.append(rows)
# the same rows outside the connection's prefix: the test shows it can't be read
o = catalog.create_table("kit.other", schema=rows.schema, location="s3://lake/other/sales")
o.append(rows)
print(t.metadata_location, o.metadata_location)
PY
    )
    [ -n "${other:-}" ] || { echo "the Iceberg tables weren't written" >&2; exit 1; }
    umask 077
    printf 'ICEBERG_S3_ENDPOINT=http://localhost:%s\nICEBERG_KEY_ID=%s\nICEBERG_SECRET=%s\nICEBERG_TABLE=%s\nICEBERG_OTHER_TABLE=%s\n' \
      "$port" "$key" "$secret" "$table" "$other" > "$envf"
    echo "MinIO on 127.0.0.1:$port with $table" >&2 ;;
  env)
    sed 's/^/export /' "$envf" ;;
  stop)
    docker rm -f "$name" >/dev/null 2>&1 || true
    rm -f "$envf" "$state/iceberg-catalog.db" ;;
  *) echo "start, stop or env" >&2; exit 2 ;;
esac

#!/usr/bin/env bash
# Starts or stops the test database a connector's conformance kit runs against (CWBA-630), the same way locally and
# in CI. The password is generated on each start and kept in .kit/<db>.env (owner-only, git-ignored).
#
#   scripts/kit-db.sh postgres start     # then: eval "$(scripts/kit-db.sh postgres env)"
#   scripts/kit-db.sh postgres stop
#
# Databases: postgres, sqlserver, clickhouse, mysql, bigquery (Google's API, from the MIT-licensed goccy emulator;
# no sign-in, so its KIT_DB_PASSWORD is unused) (see the case below). KIT_DB_PORT_BASE moves the host ports.
set -euo pipefail
db=${1:?database}; cmd=${2:?start|stop|env}
root=$(cd "$(dirname "$0")/.." && pwd)
state="$root/.kit"; mkdir -p "$state"; chmod 700 "$state"
envf="$state/$db.env"; name="helix-kit-$db"
base=${KIT_DB_PORT_BASE:-0}

case "$db" in
  postgres)   image=postgres:16; port=$((15432 + base)); inner=5432 ;;
  sqlserver)  image=mcr.microsoft.com/mssql/server:2022-latest; port=$((11433 + base)); inner=1433 ;;
  clickhouse) image=clickhouse/clickhouse-server:25.8; port=$((18123 + base)); inner=8123 ;;
  mysql)      image=mysql:8.4; port=$((13306 + base)); inner=3306 ;;
  bigquery)   image=ghcr.io/goccy/bigquery-emulator:0.8.1; port=$((19050 + base)); inner=9050 ;;
  *) echo "unknown database $db" >&2; exit 2 ;;
esac

ready() {
  case "$db" in
    postgres) docker exec "$name" pg_isready -U kit -d kit >/dev/null 2>&1 ;;
    sqlserver) docker exec "$name" /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$KIT_DB_PASSWORD" \
                 -Q "IF DB_ID('kit') IS NULL CREATE DATABASE kit" >/dev/null 2>&1 ;;
    clickhouse) curl -sf "http://127.0.0.1:$port/ping" >/dev/null ;;
    mysql) docker exec "$name" mysqladmin ping -ukit -p"$KIT_DB_PASSWORD" --silent >/dev/null 2>&1 ;;
    bigquery) curl -sf "http://127.0.0.1:$port/bigquery/v2/projects/kit-project/datasets" >/dev/null ;;
  esac
}

case "$cmd" in
  start)
    docker rm -f "$name" >/dev/null 2>&1 || true
    # letters, digits and symbols, so SQL Server's password rules pass
    pw="Kit-$(openssl rand -hex 12)-9z"
    user=kit
    case "$db" in
      postgres)
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e POSTGRES_DB=kit -e POSTGRES_USER=kit \
          -e POSTGRES_PASSWORD="$pw" "$image" >/dev/null ;;
      sqlserver)
        user=sa
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e ACCEPT_EULA=Y -e MSSQL_SA_PASSWORD="$pw" \
          "$image" >/dev/null ;;
      clickhouse)
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e CLICKHOUSE_DB=kit -e CLICKHOUSE_USER=kit \
          -e CLICKHOUSE_PASSWORD="$pw" -e CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT=1 "$image" >/dev/null ;;
      mysql)
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e MYSQL_DATABASE=kit -e MYSQL_USER=kit \
          -e MYSQL_PASSWORD="$pw" -e MYSQL_RANDOM_ROOT_PASSWORD=yes "$image" >/dev/null ;;
      bigquery)
        # KIT_DB_USER is the project, KIT_DB_NAME the dataset
        user=kit-project
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" "$image" --project=kit-project --dataset=kit \
          >/dev/null ;;
    esac
    umask 077
    printf 'KIT_DB_HOST=127.0.0.1\nKIT_DB_PORT=%s\nKIT_DB_NAME=kit\nKIT_DB_USER=%s\nKIT_DB_PASSWORD=%s\n' \
      "$port" "$user" "$pw" > "$envf"
    export KIT_DB_PASSWORD="$pw"
    for _ in $(seq 1 90); do ready && break; sleep 2; done
    ready || { echo "$db didn't become ready" >&2; docker logs "$name" 2>&1 | tail -20 >&2; exit 1; }
    echo "$db is ready on 127.0.0.1:$port; eval \"\$(scripts/kit-db.sh $db env)\" sets KIT_DB_*" >&2 ;;
  env)
    sed 's/^/export /' "$envf" ;;
  stop)
    docker rm -f "$name" >/dev/null 2>&1 || true
    rm -f "$envf" ;;
  *) echo "start, stop or env" >&2; exit 2 ;;
esac

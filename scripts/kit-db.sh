#!/usr/bin/env bash
# Starts or stops the test database a connector's conformance kit runs against (CWBA-630), the same way locally and
# in CI. The password is generated on each start and kept in .kit/<db>.env (owner-only, git-ignored).
#
#   scripts/kit-db.sh postgres start     # then: eval "$(scripts/kit-db.sh postgres env)"
#   scripts/kit-db.sh postgres stop
#
# Databases: postgres, cockroachdb (a single CockroachDB node, KIT_CRDB_VERSION or 26.2.12, a release whose parser
# rejects OPERATOR(pg_catalog.~~), with its own CA and password sign-in for the user kit, no TLS on the SQL port), sqlserver, clickhouse, mysql, bigquery (Google's API, from the MIT-licensed goccy emulator;
# no sign-in, so its KIT_DB_PASSWORD is unused), trino (Trino over HTTPS with password sign-in, its catalog "kit" on a
# PostgreSQL next to it; KIT_DB_CA is its self-signed certificate), spanner (Google's Apache-2.0 Cloud Spanner emulator,
# gRPC on KIT_DB_PORT, no sign-in; KIT_DB_USER is the project, instance kit-instance, KIT_DB_NAME the database),
# mongodb (MongoDB 8.2 with a root user kit, signing in against admin), opensearch (OpenSearch 2.19 over HTTPS with its
# security plugin's demo certificates, user admin; KIT_DB_CA is its CA), exasol (Exasol 8, amd64 only, privileged,
# a user kit made through the image's SYS account), druid (Druid 39's services in one container, no sign-in), pinot
# (Pinot 1.6.1's empty quickstart, no sign-in; KIT_DB_BROKER_PORT is its broker) (see the case below). KIT_DB_PORT_BASE moves
# the host ports.
set -euo pipefail
db=${1:?database}; cmd=${2:?start|stop|env}
root=$(cd "$(dirname "$0")/.." && pwd)
state="$root/.kit"; mkdir -p "$state"; chmod 700 "$state"
envf="$state/$db.env"; name="helix-kit-$db"
base=${KIT_DB_PORT_BASE:-0}

case "$db" in
  postgres)   image=postgres:16; port=$((15432 + base)); inner=5432 ;;
  cockroachdb) image=cockroachdb/cockroach:v${KIT_CRDB_VERSION:-26.2.12}; port=$((16257 + base)); inner=26257 ;;
  sqlserver)  image=mcr.microsoft.com/mssql/server:2022-latest; port=$((11433 + base)); inner=1433 ;;
  clickhouse) image=clickhouse/clickhouse-server:25.8; port=$((18123 + base)); inner=8123 ;;
  mysql)      image=mysql:8.4; port=$((13306 + base)); inner=3306 ;;
  bigquery)   image=ghcr.io/goccy/bigquery-emulator:0.8.1; port=$((19050 + base)); inner=9050 ;;
  trino)      image=trinodb/trino:484; port=$((18443 + base)); inner=8443 ;;
  spanner)    image=gcr.io/cloud-spanner-emulator/emulator:1.5.63; port=$((19010 + base)); inner=9010
              rest=$((19020 + base)) ;;
  mongodb)    image=mongo:8.2; port=$((17017 + base)); inner=27017 ;;
  opensearch) image=opensearchproject/opensearch:2.19.4; port=$((19200 + base)); inner=9200 ;;
  exasol)     image=exasol/docker-db:2026.1.2; port=$((18563 + base)); inner=8563 ;;
  druid)      image=apache/druid:39.0.0; port=$((18888 + base)); inner=8888 ;;
  pinot)      image=apachepinot/pinot:1.6.1; port=$((19900 + base)); inner=9000; broker=$((18099 + base)) ;;
  *) echo "unknown database $db" >&2; exit 2 ;;
esac

ready() {
  case "$db" in
    postgres) docker exec "$name" pg_isready -U kit -d kit >/dev/null 2>&1 ;;
    cockroachdb) docker exec "$name" ./cockroach sql --certs-dir=/certs -e \
                   "CREATE DATABASE IF NOT EXISTS kit; CREATE USER IF NOT EXISTS kit WITH PASSWORD '$KIT_DB_PASSWORD'; GRANT admin TO kit" \
                   >/dev/null 2>&1 ;;
    sqlserver) docker exec "$name" /opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$KIT_DB_PASSWORD" \
                 -Q "IF DB_ID('kit') IS NULL CREATE DATABASE kit" >/dev/null 2>&1 ;;
    clickhouse) curl -sf "http://127.0.0.1:$port/ping" >/dev/null ;;
    mysql) docker exec "$name" mysqladmin ping -ukit -p"$KIT_DB_PASSWORD" --silent >/dev/null 2>&1 ;;
    bigquery) curl -sf "http://127.0.0.1:$port/bigquery/v2/projects/kit-project/datasets" >/dev/null ;;
    trino) curl -sf --cacert "$state/trino/cert.pem" "https://127.0.0.1:$port/v1/info" 2>/dev/null \
             | grep -q '"starting":false' \
           && docker exec -e TRINO_PASSWORD="$KIT_DB_PASSWORD" "$name" trino --server https://localhost:8443 \
             --insecure --user kit --password --execute "SELECT 1 FROM kit.information_schema.schemata LIMIT 1" \
             >/dev/null 2>&1 ;;
    mongodb) docker logs "$name" 2>&1 | grep "MongoDB init process complete" >/dev/null \
             && docker exec "$name" mongosh --quiet -u kit -p "$KIT_DB_PASSWORD" --authenticationDatabase admin \
               --eval 'db.runCommand({ping: 1}).ok' >/dev/null 2>&1 ;;
    opensearch) docker exec "$name" curl -sf --cacert config/root-ca.pem -u "admin:$KIT_DB_PASSWORD" \
                  "https://localhost:9200/_cluster/health?wait_for_status=yellow&timeout=1s" >/dev/null 2>&1 \
                && { [ -s "$state/opensearch-ca.pem" ] || docker cp "$name:/usr/share/opensearch/config/root-ca.pem" \
                  "$state/opensearch-ca.pem" >/dev/null 2>&1; } ;;
    # the port opens before the database does. Ready once SYS (the image's fixed password) has made the user kit with
    # this run's generated password and kit can sign in (a fixed password such as "exasol" would also match the
    # driver's class names). -L and timeout: exaplus would retry its sign-in for ever.
    exasol) exa() { docker exec "$name" sh -c 'u=$1; p=$2; q=$3; timeout 60 java -jar /opt/exasol/db-*/bin/Console/exaplus.jar \
              -c localhost:8563 -u "$u" -p "$p" -L -q -x -jdbcparam validateservercertificate=0 -sql "$q"' \
              exa "$@" >/dev/null 2>&1; }
            exa kit "$KIT_DB_PASSWORD" "SELECT 1;" && return 0
            exa sys exasol "CREATE USER kit IDENTIFIED BY \"$KIT_DB_PASSWORD\";" \
              && exa sys exasol "GRANT DBA TO kit;" && exa kit "$KIT_DB_PASSWORD" "SELECT 1;" ;;
    # the Router answers before a Broker has joined: ready once SQL works
    druid) curl -sf -m 20 -X POST -H 'Content-Type: application/json' "http://127.0.0.1:$port/druid/v2/sql" \
             -d '{"query":"SELECT 1 AS x"}' 2>/dev/null | grep -q '"x":1' ;;
    # the controller answers before a broker and a server have joined
    pinot) curl -sf -m 5 "http://127.0.0.1:$port/instances" 2>/dev/null | grep -q Broker_ \
             && curl -sf -m 5 "http://127.0.0.1:$port/instances" 2>/dev/null | grep -q Server_ \
             && curl -sf -m 5 "http://127.0.0.1:$broker/health" >/dev/null 2>&1 ;;
    spanner) curl -sf "http://127.0.0.1:$rest/v1/projects/kit-project/instances/kit-instance/databases/kit" \
               >/dev/null 2>&1 \
             || { curl -sf -X POST "http://127.0.0.1:$rest/v1/projects/kit-project/instances" \
                    -d '{"instanceId":"kit-instance","instance":{"config":"emulator-config","nodeCount":1}}' \
                    >/dev/null 2>&1; \
                  curl -sf -X POST "http://127.0.0.1:$rest/v1/projects/kit-project/instances/kit-instance/databases" \
                    -d '{"createStatement":"CREATE DATABASE `kit`"}' >/dev/null 2>&1; false; } ;;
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
      cockroachdb)
        # a single node with a throwaway CA and node certificate, on 127.0.0.1 only. --accept-sql-without-tls lets
        # the user kit sign in with its password over plain TCP, as the kit's other databases do; ready() makes the
        # database and the user kit.
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" --entrypoint sh "$image" -c 'set -e; mkdir -p /certs
          ./cockroach cert create-ca --certs-dir=/certs --ca-key=/certs/ca.key
          ./cockroach cert create-node localhost 127.0.0.1 "$(hostname)" --certs-dir=/certs --ca-key=/certs/ca.key
          ./cockroach cert create-client root --certs-dir=/certs --ca-key=/certs/ca.key
          exec ./cockroach start-single-node --certs-dir=/certs --accept-sql-without-tls --listen-addr=0.0.0.0' \
          >/dev/null ;;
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
      trino)
        # Trino signs in with a password only over HTTPS: a self-signed certificate for 127.0.0.1 and localhost, a
        # PBKDF2 (HMAC-SHA1, as Trino checks it) password file, and a catalog "kit" on a PostgreSQL in the same Docker network (Trino's memory
        # catalog can't delete rows). KIT_DB_NAME is the catalog; its schema is public.
        t="$state/trino"; rm -rf "$t"; mkdir -p "$t/catalog"
        docker rm -f "$name-pg" >/dev/null 2>&1 || true
        docker network rm "$name-net" >/dev/null 2>&1 || true
        docker network create "$name-net" >/dev/null
        pgpw="Kit-$(openssl rand -hex 12)-9z"
        docker run -d --name "$name-pg" --network "$name-net" -e POSTGRES_DB=kit -e POSTGRES_USER=kit \
          -e POSTGRES_PASSWORD="$pgpw" postgres:16 >/dev/null
        openssl req -x509 -newkey rsa:2048 -nodes -keyout "$t/key.pem" -out "$t/cert.pem" -days 3 \
          -subj "/CN=localhost" -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" >/dev/null 2>&1
        cat "$t/key.pem" "$t/cert.pem" > "$t/server.pem"
        python3 - "$pw" > "$t/password.db" <<'PY'
import hashlib, os, sys
salt = os.urandom(16)
print("kit:%d:%s:%s" % (1000, salt.hex(), hashlib.pbkdf2_hmac("sha1", sys.argv[1].encode(), salt, 1000, 64).hex()))
PY
        cat > "$t/config.properties" <<CFG
coordinator=true
node-scheduler.include-coordinator=true
discovery.uri=http://localhost:8080
http-server.http.port=8080
http-server.https.enabled=true
http-server.https.port=8443
http-server.https.keystore.path=/etc/trino/server.pem
http-server.authentication.type=PASSWORD
internal-communication.shared-secret=$(openssl rand -hex 32)
CFG
        printf 'password-authenticator.name=file\nfile.password-file=/etc/trino/password.db\n' \
          > "$t/password-authenticator.properties"
        printf 'connector.name=postgresql\nconnection-url=jdbc:postgresql://%s:5432/kit\nconnection-user=kit\nconnection-password=%s\n' \
          "$name-pg" "$pgpw" > "$t/catalog/kit.properties"
        chmod 644 "$t"/*.pem "$t"/*.properties "$t/password.db" "$t/catalog/kit.properties"
        chmod 755 "$t" "$t/catalog"
        docker run -d --name "$name" --network "$name-net" -p "127.0.0.1:$port:$inner" \
          -v "$t/config.properties:/etc/trino/config.properties:ro" \
          -v "$t/password-authenticator.properties:/etc/trino/password-authenticator.properties:ro" \
          -v "$t/password.db:/etc/trino/password.db:ro" -v "$t/server.pem:/etc/trino/server.pem:ro" \
          -v "$t/catalog/kit.properties:/etc/trino/catalog/kit.properties:ro" "$image" >/dev/null ;;
      mongodb)
        # a root user "kit" in admin; KIT_DB_NAME is the database the fixture uses
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e MONGO_INITDB_ROOT_USERNAME=kit \
          -e MONGO_INITDB_ROOT_PASSWORD="$pw" "$image" >/dev/null ;;
      opensearch)
        # the security plugin's demo certificates (for localhost and 127.0.0.1, its own CA, copied to KIT_DB_CA once
        # ready) and the admin user; KIT_DB_NAME is unused (indexes are tables)
        user=admin
        rm -f "$state/opensearch-ca.pem"
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -e discovery.type=single-node \
          -e OPENSEARCH_INITIAL_ADMIN_PASSWORD="$pw" -e "OPENSEARCH_JAVA_OPTS=-Xms512m -Xmx512m" "$image" >/dev/null ;;
      exasol)
        # Exasol 8 in Docker: amd64 only (emulated on Apple Silicon), privileged, on 127.0.0.1 only. The image's SYS
        # account makes the user kit with the generated password once the database is up. KIT_DB_NAME is unused.
        docker run -d --name "$name" --platform linux/amd64 --privileged --stop-timeout 120 \
          -p "127.0.0.1:$port:$inner" "$image" >/dev/null ;;
      druid)
        # Druid 39, all its services in one container (the image's quickstart scripts need Python or Perl, which it
        # lacks): ZooKeeper, then coordinator-overlord, broker, router, historical and middleManager with the
        # nano-quickstart settings. amd64 only. No sign-in and plain HTTP, on 127.0.0.1 only; KIT_DB_NAME and the
        # password are unused.
        user=""
        docker run -d --name "$name" --platform linux/amd64 -p "127.0.0.1:$port:$inner" -e DRUID_LOG_DIR=/tmp/druid-log \
          --entrypoint sh "$image" -c 'mkdir -p /tmp/druid-log && cd /opt/druid && (bin/run-zk conf > /tmp/druid-log/zk.out 2>&1 &) && sleep 8 && for s in coordinator-overlord broker router historical middleManager; do (bin/run-druid "$s" conf/druid/single-server/nano-quickstart > "/tmp/druid-log/$s.out" 2>&1 &); done; exec sleep infinity' \
          >/dev/null ;;
      pinot)
        # Pinot 1.6.1's quickstart cluster, empty (controller, broker and server in one container), for the native Pinot
        # connector (CWBA-1014). No sign-in and plain HTTP, on 127.0.0.1 only. KIT_DB_PORT is the controller and
        # KIT_DB_BROKER_PORT the broker. The controller lists brokers by the container's own address: reachable from
        # the host on Linux (CI), not from Docker Desktop on a Mac. Fixture loads must use HTTP/1.1: Pinot's REST
        # server times out on Java's HTTP/2 upgrade (h2c).
        user=""
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -p "127.0.0.1:$broker:8000" \
          -e JAVA_OPTS="-Xms512m -Xmx2g" "$image" QuickStart -type EMPTY >/dev/null ;;
      spanner)
        # KIT_DB_USER is the project; the instance is kit-instance; KIT_DB_NAME the database (made once ready)
        user=kit-project
        docker run -d --name "$name" -p "127.0.0.1:$port:$inner" -p "127.0.0.1:$rest:9020" "$image" >/dev/null ;;
    esac
    umask 077
    printf 'KIT_DB_KIND=%s\nKIT_DB_HOST=127.0.0.1\nKIT_DB_PORT=%s\nKIT_DB_NAME=kit\nKIT_DB_USER=%s\nKIT_DB_PASSWORD=%s\n' \
      "$db" "$port" "$user" "$pw" > "$envf"
    [ "$db" = trino ] && printf 'KIT_DB_CA=%s\n' "$state/trino/cert.pem" >> "$envf"
    [ "$db" = opensearch ] && printf 'KIT_DB_CA=%s\n' "$state/opensearch-ca.pem" >> "$envf"
    [ "$db" = pinot ] && printf 'KIT_DB_BROKER_PORT=%s\n' "$broker" >> "$envf"
    export KIT_DB_PASSWORD="$pw"
    tries=90; case "$db" in exasol|druid|pinot) tries=300 ;; esac  # Exasol, Druid and Pinot take minutes to start
    for _ in $(seq 1 $tries); do ready && break; sleep 2; done
    ready || { echo "$db didn't become ready" >&2; docker logs "$name" 2>&1 | tail -20 >&2; exit 1; }
    echo "$db is ready on 127.0.0.1:$port; eval \"\$(scripts/kit-db.sh $db env)\" sets KIT_DB_*" >&2 ;;
  env)
    sed 's/^/export /' "$envf" ;;
  stop)
    docker rm -f "$name" >/dev/null 2>&1 || true
    if [ "$db" = trino ]; then
      docker rm -f "$name-pg" >/dev/null 2>&1 || true
      docker network rm "$name-net" >/dev/null 2>&1 || true
      rm -rf "$state/trino"
    fi
    [ "$db" = opensearch ] && rm -f "$state/opensearch-ca.pem"
    rm -f "$envf" ;;
  *) echo "start, stop or env" >&2; exit 2 ;;
esac

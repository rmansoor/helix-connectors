#!/usr/bin/env bash
# The Elasticsearch connector's read-only conformance kit (CWBA-792), for a person to run by hand. CI never runs it:
# it uses Elastic software (the Elasticsearch image and Elastic's JDBC driver, both under the Elastic License 2.0).
#
#   scripts/es-conformance.sh [extra mvn arguments, e.g. -s ../settings.xml -Dmaven.repo.local=../.m2repo]
#
# It downloads the Elasticsearch image (ES_VERSION, default 9.6.0) and starts it on 127.0.0.1 only, with HTTPS (the
# cluster's own CA), the user elastic and a password generated for this run, and starts the free 30-day trial licence
# that Elasticsearch SQL over JDBC needs. The build then fetches Elastic's JDBC driver from Maven Central into
# connectors/elasticsearch/target/customer-drivers/ (checksum pinned in the pom, never packaged; profile
# es-conformance), and the kit installs it the way an administrator does. The container is removed at the end, even
# when the kit fails. KIT_DB_PORT_BASE moves the port (default 19201).
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
state="$root/.kit"; mkdir -p "$state"; chmod 700 "$state"
name="helix-kit-elasticsearch"
port=$((19201 + ${KIT_DB_PORT_BASE:-0}))
version=${ES_VERSION:-9.6.0}
ca="$state/elasticsearch-ca.pem"

stop() { docker rm -f "$name" >/dev/null 2>&1 || true; rm -f "$ca"; }
trap stop EXIT

stop
pw="Kit-$(openssl rand -hex 12)-9z"
docker run -d --name "$name" -p "127.0.0.1:$port:9200" -e discovery.type=single-node -e ELASTIC_PASSWORD="$pw" \
  -e "ES_JAVA_OPTS=-Xms512m -Xmx512m" "docker.elastic.co/elasticsearch/elasticsearch:$version" >/dev/null

echo "Waiting for Elasticsearch $version on 127.0.0.1:$port ..." >&2
for _ in $(seq 1 90); do
  if [ ! -s "$ca" ]; then
    docker cp "$name:/usr/share/elasticsearch/config/certs/http_ca.crt" "$ca" >/dev/null 2>&1 || true
  fi
  if [ -s "$ca" ] && curl -sf --cacert "$ca" -u "elastic:$pw" \
      "https://127.0.0.1:$port/_cluster/health?wait_for_status=yellow&timeout=1s" >/dev/null 2>&1; then
    break
  fi
  sleep 2
done
curl -sf --cacert "$ca" -u "elastic:$pw" "https://127.0.0.1:$port/" >/dev/null \
  || { echo "Elasticsearch didn't start" >&2; docker logs "$name" 2>&1 | tail -20 >&2; exit 1; }

# Elasticsearch SQL over JDBC needs a Platinum licence or the trial (free, 30 days, per cluster)
curl -sf --cacert "$ca" -u "elastic:$pw" -X POST "https://127.0.0.1:$port/_license/start_trial?acknowledge=true" \
  | grep -q '"trial_was_started":true' \
  || curl -sf --cacert "$ca" -u "elastic:$pw" "https://127.0.0.1:$port/_license" | grep -q '"type" *: *"trial"' \
  || { echo "the trial licence didn't start" >&2; exit 1; }

export KIT_DB_HOST=127.0.0.1 KIT_DB_PORT="$port" KIT_DB_NAME=kit KIT_DB_USER=elastic KIT_DB_PASSWORD="$pw" KIT_DB_CA="$ca"
cd "$root"
mvn -B -ntp "$@" -pl connectors/elasticsearch -am verify -Des.conformance

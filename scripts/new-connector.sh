#!/usr/bin/env bash
# Makes a new connector module from template/ (CWBA-630) and adds it to the build.
#
#   scripts/new-connector.sh <id> "<Name>" <group:artifact:version> <driver class> <url template> <port> [story]
#   scripts/new-connector.sh clickhouse "ClickHouse" com.clickhouse:clickhouse-jdbc:0.11.3 \
#     com.clickhouse.jdbc.ClickHouseDriver 'jdbc:clickhouse://{host}:{port}/{database}' 8123 CWBA-643
#
# Then: put the driver's licence text in licenses/ (the check names what is missing), fill in connector.json
# (properties, capabilities, kettleType, platformDialect), write the fixture in the *ConformanceIT, add the database
# to scripts/kit-db.sh and the module to .github/workflows/build.yml, and run
#   eval "$(scripts/kit-db.sh <db> start >/dev/null; scripts/kit-db.sh <db> env)"; mvn -pl connectors/<id> -am verify
set -euo pipefail
id=${1:?id}; name=${2:?Name}; gav=${3:?group:artifact:version}; cls=${4:?driver class}; url=${5:?url template}
port=${6:?port}; story=${7:-CWBA-616}
[[ $id =~ ^[a-z][a-z0-9-]{1,63}$ ]] || { echo "id must match ^[a-z][a-z0-9-]{1,63}$" >&2; exit 2; }
IFS=: read -r g a v <<<"$gav"
[ -n "$g" ] && [ -n "$a" ] && [ -n "$v" ] || { echo "driver as group:artifact:version" >&2; exit 2; }
root=$(cd "$(dirname "$0")/.." && pwd)
dst="$root/connectors/$id"
[ ! -e "$dst" ] || { echo "$dst exists" >&2; exit 1; }

# the driver's licence, from its POM, so the author sees at once whether it may ship
pom=$(curl -sf "https://repo1.maven.org/maven2/${g//.//}/$a/$v/$a-$v.pom" || true)
licence=$(printf '%s' "$pom" | python3 -c 'import sys,re; m=re.findall(r"<license>\s*<name>([^<]*)</name>", sys.stdin.read()); print("; ".join(m) or "licence not in its POM: check the parent POM or the vendor page")')
echo "Driver licence (its POM): $licence"

pkg=$(echo "$id" | tr -d '-')
cls_name=$(python3 -c 'import sys; print("".join(w.capitalize() for w in sys.argv[1].split("-")))' "$id")
abbr=$(python3 -c 'import sys; n=sys.argv[1]; print((n[0].upper()+n[1:2].lower()) if n else "Db")' "$name")
prefix=$(printf '%s' "$url" | sed -E 's#^(jdbc:[a-z0-9.:_-]*:)//.*#\1#; s#^(jdbc:[a-z0-9._-]+:).*#\1#')

cp -R "$root/template" "$dst"
mv "$dst/src/main/connector/__ID__" "$dst/src/main/connector/$id"
mv "$dst/src/test/java/com/crosswalkdata/helix/connectors/__PKG__" "$dst/src/test/java/com/crosswalkdata/helix/connectors/$pkg"
mv "$dst/src/test/java/com/crosswalkdata/helix/connectors/$pkg/__CLASS__ConformanceIT.java" \
   "$dst/src/test/java/com/crosswalkdata/helix/connectors/$pkg/${cls_name}ConformanceIT.java"
mv "$dst/licenses/__DRIVER_ARTIFACT__-LICENSE.txt" "$dst/licenses/$a-LICENSE.txt"
export ID="$id" NAME="$name" G="$g" A="$a" V="$v" CLS="$cls" URL="$url" PREFIX="$prefix" PORT="$port" \
  STORY="$story" PKG="$pkg" CLASSN="$cls_name" ABBR="$abbr" LIC="$licence"
find "$dst" -type f | while read -r f; do
  python3 - "$f" <<'PY'
import os, sys
p = sys.argv[1]; s = open(p, encoding="utf-8").read()
for k, v in {"__ID__": "ID", "__NAME__": "NAME", "__DRIVER_GROUP__": "G", "__DRIVER_ARTIFACT__": "A",
             "__DRIVER_VERSION__": "V", "__DRIVER_GA__": None, "__DRIVER_CLASS__": "CLS", "__URL_TEMPLATE__": "URL",
             "__URL_PREFIX__": "PREFIX", "__PORT__": "PORT", "__STORY__": "STORY", "__PKG__": "PKG",
             "__CLASS__": "CLASSN", "__ABBR__": "ABBR", "__DRIVER_LICENCE__": "LIC", "__SCHEMA__": None}.items():
    val = (os.environ["G"] + ":" + os.environ["A"]) if k == "__DRIVER_GA__" else "public" if k == "__SCHEMA__" \
        else os.environ[v]
    s = s.replace(k, val)
open(p, "w", encoding="utf-8").write(s)
PY
done
python3 - "$root/pom.xml" "$id" <<'PY'
import sys
p, cid = sys.argv[1], sys.argv[2]; s = open(p).read()
line = f"    <module>connectors/{cid}</module>\n"
if line not in s:
    s = s.replace("  </modules>", line + "  </modules>")
open(p, "w").write(s)
PY
echo "Made connectors/$id. Next: build it, run scripts/collect-licences.py connectors/$id, read connectors/$id/licenses/, then the steps at the top of this script."

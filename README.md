# Helix connectors

Connector plugins for Helix (epic CWBA-616). Each connector lets Helix read and write one kind of database through
its JDBC driver. Each one is its own small plugin package (`.hpk`) that the Plugin Manager installs, upgrades and
removes. Drivers load in a class loader of their own, never from `WEB-INF/lib`. The design, and the administrator and
author guides, are in helix-plugin-core (`docs/connector-*.md`) and on Confluence (HELIX space, "Connector plugins").

| Folder | What |
|---|---|
| `connectors/<id>/` | One connector module, which builds one package. A package may carry a family of connectors that share a driver (PostgreSQL, CockroachDB, AlloyDB, Greenplum) |
| `connector-parent/` | The shared build: licence gate, package layout, SBOM, conformance kit |
| `connector-kit-support/` | Test support for the conformance kit (test database from `KIT_DB_*`, the package built from `target/`) |
| `template/` | What `scripts/new-connector.sh` copies for a new connector |
| `scripts/` | `new-connector.sh`, `kit-db.sh` (test databases in Docker), `es-conformance.sh` (Elasticsearch's kit, by hand only), `assemble.py` and `check-licences.py` (run by the build) |
| `docs/licences.md` | Which drivers may ship and how the build enforces it |
| `docs/cockroachdb.md` | CockroachDB: the metadata workaround for 26.2.10 to 26.2.12 (CWBA-1244), CVE-2026-134844 on CockroachDB, its test database |
| `docs/duckdb.md` | DuckDB: the DuckDB folder, what a connection may reach, memory and threads |
| `docs/sqlite.md` | SQLite: the SQLite folder, what a connection may reach, types and dates |
| `docs/redshift.md` | Amazon Redshift: settings, what isn't in this version (IAM sign-in), and why the kit needs a real Redshift |
| `docs/snowflake.md` | Snowflake: settings, what the wrapper turns off, the shaded driver's licences |
| `docs/trino.md` | Trino: settings, what the wrapper refuses and adapts (autocommit, sign-in check), the shaded driver's licences |
| `docs/databricks.md` | Databricks: settings, what the wrapper turns off, the shaded driver's licences |
| `docs/spanner.md` | Google Cloud Spanner: settings, what the wrapper refuses and adapts, licences, the emulator |
| `docs/mysql.md` | MySQL, MariaDB and SingleStore: drivers the customer installs, and how the tests get one |
| `docs/bigquery-jdbc.md` | Google BigQuery through Google's open-source JDBC driver: settings, what the wrapper refuses, autocommit, licences |
| `docs/bigquery.md` | Google BigQuery: a native connector, its service account key, reads, writes and the emulator |
| `docs/mongodb.md` | MongoDB: a native connector, collections as tables, columns from a validator or a sample, writes |
| `docs/opensearch.md` | OpenSearch: read-only SQL through the open-source JDBC driver, what the wrapper refuses and adapts, licences |
| `docs/elasticsearch.md` | Elasticsearch: read-only SQL through Elastic's JDBC driver, which the customer installs (Elastic License), versions, what the wrapper refuses |
| `docs/pinot.md` | Apache Pinot: a native read-only connector over Pinot's HTTP API, which broker it trusts, the SQL it sends, limits on answers |
| `docs/rest.md` | REST APIs: a native connector, resources as tables, paging, OpenAPI import, writes, and where calls may go |
| `docs/files.md` | Files in cloud storage: CSV, JSON lines, Parquet (no Hadoop) and Avro folders of a VFS connection as tables, writes, limits |
| `docs/vertica-exasol.md` | Vertica and Exasol: drivers the customer installs, the builds accepted, and how the tests run |
| `docs/hana-db2-teradata.md` | SAP HANA, IBM Db2 and Teradata: drivers the customer installs, the builds accepted, settings, and what is tested |
| `docs/druid.md` | Apache Druid: read only through Avatica, what the wrapper refuses and adapts, the test database |

## Drivers and licences

A connector bundles its driver only when the driver's licence is permissive: Apache-2.0, BSD, MIT or Public Domain.
It may also contain unmodified third-party parts under EPL, MPL, CDDL or CC-BY inside a vendor's own Apache-2.0
driver, when they are recorded; see [docs/licences.md](docs/licences.md). Drivers under GPL, LGPL or a vendor licence
(MySQL, MariaDB, Oracle, SAP HANA, DB2, Teradata and others) are never in this repository or in a package. Their
connectors declare `"driver": {"source": "customer"}`, and the customer installs the driver (CWBA-772). The build
fails on anything else.

## Build and test a connector

Java 17 and Maven 3.9. helix-plugin-core comes from GitHub Packages, which needs a token with `read:packages` in
`~/.m2/settings.xml` (server id `github-packages`), or a local `mvn install` of helix-plugin-core.

```bash
scripts/kit-db.sh postgres start          # a throwaway database in Docker, with a generated password
eval "$(scripts/kit-db.sh postgres env)"  # KIT_DB_HOST, KIT_DB_PORT, ...
mvn -pl connectors/postgresql -am verify  # licence gate, package parts, conformance kit
scripts/kit-db.sh postgres stop
```

Without `KIT_DB_HOST`, `verify` builds and checks the package but skips the kit. A connector whose database runs
inside the test (DuckDB) has `src/test/in-process-kit` and `"db": "none"` in its `ci.json`: its kit always runs. `KIT_DB_PORT_BASE=<n>` moves the
test database's host port when the default one is taken.

## Add a connector

```bash
scripts/new-connector.sh clickhouse "ClickHouse" com.clickhouse:clickhouse-jdbc:0.11.3 \
  com.clickhouse.jdbc.ClickHouseDriver 'jdbc:clickhouse://{host}:{port}/{database}' 8123 CWBA-643
```

Then add the licence texts, the descriptor's properties and capabilities, the conformance test's fixture,
`connectors/<id>/ci.json` (its test database, or a list of them: `{"db": ["postgres", "cockroachdb"]}`, each with its
own `<Db>...ConformanceIT` gated on `KIT_DB_KIND`) and, if it's new, the database in `scripts/kit-db.sh`.

## CI and releases

- `build.yml` runs on every pull request and push. It checks that the repository holds no jars, then for each
  `connectors/<id>/ci.json` it runs the licence gate, builds the package with helix-plugin-core's `build-hpk` and runs
  the conformance kit on that package against the connector's database in Docker.
- `release.yml` is run by hand and releases one connector. It tags `<id>/vX.Y.Z`, signs the package when the signing
  key is set up, runs the kit on the released package and publishes a GitHub release with the `.hpk` and its SBOM.
  Releases wait for the user's go.
  A module that depends on the released connector (today `extensions/duckdb`) is moved with it: to the release version
  in the release commit, to the next snapshot in the next commit (`scripts/connector-versions.py bump`), and the release
  stops before the push if any dependency names a version that is not the module's own (`... check`). The bot's
  commits start no workflow, so the release then starts `build.yml` on the branch, and `build.yml` runs the same check on
  every pull request and push. A release run is refused to touch a dependency that someone set ahead of the release or as
  a `${property}`: change it by hand.

## Licence

The code in this repository is Apache-2.0 ([LICENSE](LICENSE)). Each package carries the licence texts of the
third-party jars it bundles in `connectors/<id>/licenses/`.

<!-- CWDI-608 probe: docs-only change, do not merge -->

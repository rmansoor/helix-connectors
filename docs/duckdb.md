# DuckDB connector (CWBA-644)

DuckDB runs **inside** the program that opens the connection: the Helix server, a Tray or Carte worker, or the PDI
designer. It has no server or password. Its SQL could read and write any file, fetch URLs and install extensions,
so the connector (`HelixDuckDBDriver`) keeps every connection inside one folder.

## The DuckDB folder

On a Helix server it works with no setting (CWBA-1342): the connector uses `pentaho-solutions/system/connector-duckdb-data`,
made owner-only on the first connection. The package declares it as its data folder, so upgrades keep the database
files, and removing the connector keeps them too unless "Remove data too" is chosen. The connector knows it is on a
server from its own jar's place, `pentaho-solutions/system/connector-duckdb/connectors/duckdb/lib/`, next to
`pentaho.xml`. A `connector-duckdb-data` that is a link leading outside `pentaho-solutions/system` is refused.

An administrator can choose another folder, as a full path to an existing folder, in one of three ways. The connector
looks in this order, and the first one set wins:

1. the system property `-Dhelix.duckdb.root=...`;
2. the environment variable `HELIX_DUCKDB_ROOT`, for example in `tomcat/bin/setenv.sh`;
3. Administration › Connections and models › Connector data folders (CWBA-1371). This needs no restart: the folder is
   read each time a connection opens, so connections already open keep their files and new ones use the new folder.
   Administration shows the folder in use and where it comes from, and says when 1 or 2 wins over it;
4. otherwise the default above.

Changing the folder doesn't move files. Connections whose files stay in the old folder fail until the files are moved
or the folder is changed back.

A Tray or Carte worker and the PDI designer have no server folder, so there one of the two must be set ("no DuckDB
folder is set"). A connection a worker may use names a file such as `sales/sales.duckdb`, inside the worker's folder.

`DefaultFolderTest` checks it in a server layout made for the test: the folder is made owner-only, a connection with a
files folder reads and writes CSV and Parquet there and nothing beside it, an existing folder is kept as it is, the two
settings win, a link leading outside is refused, and a worker or the designer still needs a setting.

## A connection

| Setting | What |
|---|---|
| Database file (`file`) | A path inside the folder, for example `sales/sales.duckdb`. The file is made when it isn't there. Refused: full paths, `..`, `~`, `:` (so no `md:`, `s3:`, `:memory:`), `?` and `;`, and links that lead outside the folder. A refused path fails with SQLState `HXP01` (not `08001`), so Helix's **Test connection** says the file must be inside the DuckDB folder (CWBA-1407). |
| Files folder (`files`) | Optional. A folder inside the DuckDB folder whose Parquet, CSV and JSON files the connection's SQL may read and write, by name: `SELECT * FROM read_parquet('orders.parquet')` (see "File names in SQL" below). People who may change the connection can upload, replace and delete CSV, Parquet and JSON files there from the connection's form in the console (CWBA-1370). |
| Access | `automatic`, or `read_only`. |
| Memory limit | Default `1GB`. DuckDB's memory is outside Java's heap, so keep it well below the machine's free memory. Larger queries spill to `<file>.tmp` next to the database. |
| Threads | Default 4, at most 256. |

A new DuckDB connection starts with **Usable by workers** off: a worker opens the file on its own disk, not the
server's. An administrator can turn it on where workers share the folder (CWBA-1369).

## File names in SQL (CWBA-1369)

With a files folder, a relative name means a file in it:

```sql
SELECT * FROM read_parquet('orders.parquet');
SELECT * FROM 'orders.csv';
SELECT * FROM read_csv(['2026/jan.csv', '2026/feb.csv']);
SELECT * FROM read_json('logs/*.json');
COPY (SELECT * FROM t) TO 'out/summary.parquet' (FORMAT parquet);
COPY t FROM 'more.csv';
CREATE TABLE t AS FROM 'orders.csv';
INSERT INTO t SELECT * FROM 'more.csv';
```

This covers the first argument of `read_parquet`, `parquet_scan`, `read_csv(_auto)`, `read_json(_auto)`,
`read_ndjson(_auto)`, `read_text`, `read_blob`, `glob`, `parquet_metadata`, `parquet_schema`, `sniff_csv` and the other
file functions, and `FROM 'file'`. It works in queries and inside `COPY … TO|FROM`, `CREATE … AS`, `INSERT INTO`,
`PREPARE … AS`, `EXPLAIN`, `DESCRIBE` and `SUMMARIZE`.

- **Only inside the folder.** A name never means a file in the server's working folder. `..` that leaves the folder is
  refused, and so is a link in the folder that leads outside.
- **How:** before DuckDB runs a statement, the connector finds these file names with DuckDB's own parser and puts in
  the full path inside the files folder. Nothing else in the SQL changes. DuckDB's settings can't do this alone in
  2.0.1: `allowed_directories` checks a name as written, and `file_search_path` would also look in the working folder.
- **Not covered:** a file name given as a statement parameter (`read_csv(?)`), and statement shapes not listed above.
  DuckDB refuses a relative name there, as before; use the full path. A message about a missing file shows the full
  path.

## What a connection can't do

These are set when the connection opens, and locked (`lock_configuration`), so SQL can't change them:

- **Files and URLs:** no other file, and no URL (`enable_external_access=false`, with `allowed_directories` set to the files folder only). `ATTACH` and `COPY` to anywhere else are refused.
- **Extensions:** no installing or loading, so no network. The Parquet, JSON and ICU support built into the driver works.
- **Settings:** no `SET` of any setting, including memory and threads. The time zone is the JVM's.

## Good to know

- **One writer per file.** A DuckDB file can be open for writing by one process at a time. The server and a worker on the same machine can't both write the same file; give each its own file, or use `read_only`.
- **Two connections to one file** must use the same settings: DuckDB shares one database between them and refuses a second set of settings.
- **Native code.** The driver carries DuckDB's native library for Linux (x86-64, arm64), macOS (arm64) and Windows (x86-64). The descriptor says `"nativeCode": true`: the library can't be unloaded, so the server keeps one copy and reuses it when the connector loads again. A new version of the connector loads alongside, and the old copy goes at the next restart.
- **Row limits.** DuckDB's driver ignores `setMaxRows`, so the connector enforces it, because Helix's previews and samples rely on it.
- **Delta** needs DuckDB's delta extension, which comes in a follow-up story (CWBA-1060).

## S3 and Iceberg (CWBA-790)

A connection can read and write S3, and Iceberg tables in S3, with DuckDB's **httpfs** and **iceberg** extensions.

| Setting | What |
|---|---|
| Extensions | `httpfs`, `iceberg` (comma-separated). Empty: none, as before. |
| S3 prefixes | The only S3 places the connection's SQL may reach, one per line: `s3://bucket/` or `s3://bucket/path/`. |
| S3 endpoint | One of the administrator's endpoints, picked from a list of their names (a `server-choice`, CWBA-1061). `aws` (AWS's public endpoints for the region) by default. The form never shows their URLs. |
| S3 region | Default `us-east-1`. |
| S3 access key id, S3 secret access key | The connection's own key. Without both, S3 is read anonymously. |

### What the administrator sets

- **The extension package of the server's platform:** `connector-duckdb-extensions-linux-amd64` (or `-linux-arm64`,
  `-osx-arm64`, `-windows-amd64`), installed with the Plugin Manager. It holds DuckDB's own signed builds of httpfs,
  avro and iceberg for DuckDB 2.0.1. The connector loads a file only when its SHA-256 is the one pinned in the
  connector (`extensions.json`); DuckDB checks its signature too. Nothing is ever downloaded at run time.
- **The extensions allowed:** `-Dhelix.duckdb.extensions=httpfs` allows S3 without Iceberg (default: both).
- **The S3 endpoints:** `-Dhelix.duckdb.s3Endpoints=aws,minio=http://localhost:9000,r2=https://<account>.r2.cloudflarestorage.com`.
  Each is `name=https://host[:port]`, nothing else. Plain http is allowed only for `localhost`, `127.0.0.1` and `::1`,
  and only when such an entry is in the list. Without the property, only `aws` is allowed. A connection names an
  endpoint and never gives a URL, because an endpoint is a network target.

### What a connection can't do

The connection is set up before any of its SQL runs, then locked:
1. The vetted extensions are loaded.
2. DuckDB's S3 key, secret and session token are **blanked** for the whole database (`SET GLOBAL`). httpfs would
   otherwise take them from the server's `AWS_*` variables.
3. The endpoint and region are set. With the connection's key, a temporary secret is made for each prefix, with an
   empty session token. Persistent secrets are off.
4. `allowed_directories` is set to the files folder and the S3 prefixes only. `allowed_paths` and `ca_cert_file` are
   set to the system's CA bundle, so TLS works.
5. External access is turned off, then the configuration is locked.

So:
- **Never the server's credentials.** These are never used: the `AWS_*` variables, `~/.aws`, instance and container
  metadata, IAM roles, and the `credential_chain` provider (that's in DuckDB's `aws` extension, which isn't bundled
  and can't be loaded). Without the connection's key, requests are anonymous. `DuckDBExtensionsTest` runs with all of
  them set, and with a fake metadata server, and checks that none is used and no session token is sent.
- **Only the prefixes.** Refused: other buckets, a prefix's siblings, `..`, `http(s)://` URLs (the metadata address
  among them), `gcs://`, local files outside the files folder, `ATTACH`, `COPY` or `iceberg_scan` elsewhere, and
  Iceberg REST, Glue and S3 Tables catalogs.
- **No secrets from SQL.** `CREATE`, `ALTER` and `DROP SECRET` are refused before DuckDB sees them (`SecretGuard`,
  which reads strings, quoted names, dollar quotes and nested comments as DuckDB does). `duckdb_secrets()` shows the
  connection's secret redacted.
- **No Iceberg catalogs.** With the iceberg extension, every `ATTACH` is refused. iceberg's REST, Glue and S3 Tables
  catalogs go through the extension's own clients (its vcpkg manifest lists aws-sdk-cpp), outside DuckDB's
  allowed places. Read Iceberg tables with
  `iceberg_scan('s3://<prefix>/<table>')`, or the table's metadata file when it has no `version-hint.text`
  (`iceberg_scan('s3://<prefix>/<table>/metadata/<n>.metadata.json')`), which DuckDB keeps inside the prefixes.
- **No other extension**, and no `INSTALL`, `LOAD` or `SET` after the lock.
- **Two connections to one file** in one server must have the same extensions, places and S3 key. A second one with
  others is refused.

### The extension packages (`extensions/duckdb`)

`scripts/assemble-duckdb-extensions.py` lays out one package per platform from the pins in `extensions.json`, with
the licence text of every part (`extensions/duckdb/licenses/README.md` lists them). `ExtensionPackagesTest` checks
that each holds exactly the pinned files and every text, and writes its `.hpk`; `IcebergOnMinioTest` reads an Iceberg
table on MinIO with this platform's package, and shows a table outside the connection's prefix is refused.

```
scripts/iceberg-minio.sh start && eval "$(scripts/iceberg-minio.sh env)"
mvn -pl extensions/duckdb -am verify -Dduckdb.platforms=osx_arm64   # default: all four platforms
scripts/iceberg-minio.sh stop
```

CI (job `duckdb-extensions`) builds all four, runs the MinIO test on linux_amd64, and keeps the `.hpk` files as
artifacts. Nothing is released from there.

# CockroachDB (CWBA-635, CWBA-1244)

CockroachDB is one of the PostgreSQL package's connectors (`connectors/postgresql`, connector id `cockroachdb`, port
26257), on the package's PostgreSQL JDBC driver, pgjdbc 42.7.15.

## The metadata workaround

pgjdbc 42.7.15 (2026-11-23, CVE-2026-134844) writes the name patterns of its `DatabaseMetaData` queries as
`OPERATOR(pg_catalog.~~)` (`LIKE`). CockroachDB **26.2.10, 26.2.11 and 26.2.12** can't parse that
(`ERROR: at or near "~": syntax error`). 25.4.24, and 26.2.13 and later (26.3, 26.4), can. CockroachDB Cloud ran 26.2.11
on 2026-12-28. Without the workaround, Database tables in a dataset can't list tables or columns there, and nor can the
kit's browse, read and write checks, which ask for the columns first.

The package's connectors use `HelixPostgresDriver`, pgjdbc's driver with this:

- A server that doesn't send `crdb_version` at sign-in (PostgreSQL, AlloyDB, Greenplum) gets pgjdbc's connection,
  unchanged, with no extra query.
- A CockroachDB server is asked `SELECT 'a' OPERATOR(pg_catalog.~~) 'a'` once per CockroachDB build the driver meets.
  If that parses, the connection is pgjdbc's own.
- If it doesn't, the connection's `DatabaseMetaData` asks pgjdbc with the name patterns null (pgjdbc adds
  `OPERATOR(pg_catalog.~~)` only for a pattern) and skips the rows the patterns don't match, by `LIKE`'s rules. This
  covers every call that writes it: `getTables`, `getColumns`, `getSchemas`, `getProcedures`, `getProcedureColumns`,
  `getFunctions`, `getFunctionColumns`, `getTablePrivileges`, `getColumnPrivileges` and `getUDTs`. The rows are pgjdbc's,
  so every value and type is what pgjdbc gives. Checked against pgjdbc 42.7.14 on CockroachDB Cloud: the same rows,
  cell for cell, for each of them.

What it costs on an affected server: the server sends every row the call can return. `getColumns` for one table sends
every column of the database (3,337 rows, about 0.2 s, on a small Cloud database). These result sets only move forward.
Statements and result sets are pgjdbc's own, so `Statement.getConnection().getMetaData()` gives pgjdbc's metadata,
without the workaround.

All four connectors use the driver because Kettle opens connections through `DriverManager` by URL: whichever of the
package's connectors registered first serves every `jdbc:postgresql:` URL, whatever the connection's type.

Remove the workaround when no supported CockroachDB is 26.2.10 to 26.2.12, CockroachDB Cloud included. To check a
cluster: `select 'abc' OPERATOR(pg_catalog.~~) 'a%';`

## CVE-2026-134844 on CockroachDB

The advisory (GHSA-j75g-99q3-vr5c): a role with CREATE on a schema of the connection's `search_path` adds an operator,
function or domain that pgjdbc's catalog queries (`DatabaseMetaData`, `ResultSetMetaData`, `TypeInfoCache`) then run as
the connection's user. Helix uses those code paths: browse calls `getTables` and `getColumns`, previews read
`ResultSetMetaData`, and every type lookup goes through `TypeInfoCache`. On CockroachDB 26.2.12, checked by hand:

| The attack needs | CockroachDB |
|---|---|
| `CREATE OPERATOR` | not implemented |
| `CREATE DOMAIN` (its CHECK runs) | not implemented |
| a function that wins over a built-in | a function `format_type(oid, int8)` in a schema first on the `search_path` didn't: the built-in ran |
| a type with a built-in's name | `CREATE TYPE s.interval AS ENUM (...)` works, but an enum runs no code |
| another session's temporary schema | temporary tables are off by default |

So pgjdbc 42.7.14 isn't known to be exploitable on CockroachDB, but the package stays on 42.7.15, which has the fix for
PostgreSQL, AlloyDB and Greenplum, where it is.

## Several open cursors on one connection (CWBA-1256)

pgjdbc reads a result set in batches (a fetch size, with autocommit off) through a cursor the server keeps open, and asks
the server about a column (its nullability, its type name) while that cursor is open, on the same connection. PostgreSQL
allows that. CockroachDB 26.2 refuses it unless the session variable `multiple_active_portals_enabled` is on:
`ERROR: unimplemented: multiple active portals is in preview, please set session variable
multiple_active_portals_enabled to true to enable them`. A dataset sample failed this way.

`HelixPostgresDriver` sets `SET multiple_active_portals_enabled = true` on a connection to CockroachDB, right after
sign-in, so Datasets, reports, Studio Pipelines and Kettle's Table Input all work without a driver option:

- Only a server that reports `crdb_version` is touched. PostgreSQL, AlloyDB and Greenplum get no extra statement.
- If the connection's `options` are set (a user's own `options` property, or `options=` in the URL), the driver leaves
  the variable to them.
- A CockroachDB release that doesn't know the variable is left as it is.
- Data-access also reads a sample's column metadata before it runs the query, so a sample doesn't depend on this.

Before this change the workaround was the connection option `options` = `-c multiple_active_portals_enabled=true`, or
`ALTER ROLE <user> SET multiple_active_portals_enabled = true;` in CockroachDB.

## Settings

Host, port (26257), database, user, password. TLS (`sslmode`) defaults to `require`; use `verify-full` with the CA
certificate for CockroachDB Cloud (`sslrootcert`).

## Tests

`scripts/kit-db.sh cockroachdb start` starts a single CockroachDB node on 127.0.0.1: 26.2.12 (an affected release) by
default, or `KIT_CRDB_VERSION`. It has a throwaway CA; the admin user `kit` signs in with the generated password over
plain TCP, so a bad password fails as it should. `KIT_DB_KIND` (from `kit-db.sh env`) picks the module's kit:
`CockroachdbConformanceIT` for `cockroachdb`, `PostgresqlConformanceIT` otherwise. The module's `ci.json` lists both
databases, so CI (and a release) runs the kit once on PostgreSQL 16 and once on CockroachDB 26.2.12, and
`scripts/check-kit-ran.py --database` fails a job whose own database's kit test didn't run. By hand:

```bash
scripts/kit-db.sh cockroachdb start                           # or KIT_CRDB_VERSION=25.4.24 scripts/kit-db.sh ...
eval "$(scripts/kit-db.sh cockroachdb env)"
mvn -pl connectors/postgresql -am verify
scripts/kit-db.sh cockroachdb stop
```

`PatternMetadataTest` checks the `LIKE` rules. `HelixPostgresDriverPortalsTest` checks when the session variable is set, and
`CockroachdbActivePortalsIT` (CockroachDB's kit pass only) reads column metadata while a cursor is open, which fails
without it.

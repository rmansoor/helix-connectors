# Databricks connector (CWBA-640)

Databricks' open-source JDBC driver, `com.databricks:databricks-jdbc` 3.5.0 (Apache-2.0,
https://github.com/databricks/databricks-jdbc), behind a wrapper (`HelixDatabricksDriver`). It is not the older
Simba-based Databricks driver, whose licence is the vendor's own (that one stays customer-installed).

## A connection

| Setting | What |
|---|---|
| Workspace host, port | The workspace's host name; port 443. |
| HTTP path | The SQL warehouse's or cluster's HTTP path (`/sql/1.0/warehouses/...`). |
| Catalog (`ConnCatalog`), schema (`database`) | The session's Unity Catalog catalog and schema. |
| Personal access token | User `token`, the token as the password (`AuthMech=3`). |
| Service principal | `OAuth2ClientId` and `OAuth2Secret` (`AuthMech=11`, `Auth_Flow=1`, chosen when a client id is given). |
| Socket timeout | 900 seconds. |

## What the wrapper does

On a Helix server or worker, the driver's local-file and browser features would act on that machine, so the wrapper:

- sets `VolumeOperationAllowedLocalPaths` and `StagingAllowedLocalPaths` to nothing, so `PUT`/`GET` to Unity Catalog
  volumes can't read or write the machine's files;
- turns the OAuth token cache (`EnableTokenCache`) and the driver's telemetry off;
- allows sign-in by token (`AuthMech=3`) or service principal (`AuthMech=11` with `Auth_Flow` 1, or 0 with a token
  given); the browser flow (`Auth_Flow=2`) and other mechanisms are refused;
- refuses settings that write logs (`LogPath`, `LogLevel`, ...), read local files (`Auth_JWT_Key_File`,
  `GoogleCredentialsFile`, trust and key stores) or listen for a browser redirect (`OAuth2RedirectUrlPort`);
- keeps TLS and certificate checks on (`ssl=0`, `AllowSelfSignedCerts=1`, `CheckCertRevocation=0` are refused);
- sets `IgnoreTransactions=1`: Databricks has no multi-statement transactions, so Helix's and Kettle's
  `setAutoCommit(false)` and `commit()` are accepted and each statement takes effect when it runs. The connector doesn't
  declare `transactions`, so dataset outputs don't offer REPLACE.
- checks the URL's own `;key=value` parameters the same way, and requires a plain host name.

The driver always reads results as Apache Arrow, which needs the JVM option `--add-opens=java.base/java.nio=ALL-UNNAMED`
(the Helix server's start script has it; workers and the designer need it too).

Kettle uses its DATABRICKS type; reports use the `MYSQL` dialect (backtick quoting and `LIMIT`, which Databricks SQL
takes; double quotes would be string literals there).

## Package and licences

The driver is one 43 MB shaded jar: its own code and about 60 libraries relocated under `com.databricks.internal`,
listed with their licences in `licenses/databricks-jdbc-THIRD-PARTY.txt`, with Databricks' NOTICE. The jar has native
code (lz4-java for Linux, macOS and Windows), so the descriptor says `"nativeCode": true`.

`licenses/EXCEPTIONS.md` records the Public Suffix List data that Apache HttpClient carries (`mozilla/public-suffix-list.txt`,
MPL-2.0, Category B), org.json (Public Domain, which counts as permissive: decision 2026-12-23) and jts-core (dual
EDL-1.0 / EPL-2.0, taken under EDL-1.0). Databricks' NOTICE names FindBugs annotations
(LGPL), JUnit 5 and Jakarta annotations; their classes are not in the jar (checked class by class: only a
`META-INF/maven` entry of the FindBugs annotations is there).

## Tests

Databricks has no local edition or emulator, so the conformance kit (`DatabricksConformanceIT`) runs only against a real
workspace, when `KIT_DB_DATABRICKS=1` and `KIT_DB_*` plus `KIT_DB_HTTP_PATH` name it. CI checks the package, the licence
records and the wrapper's unit tests. No check against Databricks itself has run: that needs a paid account.

## A refused sign-in

When Databricks refuses the sign-in (a wrong or expired token, password or key, or one without access), its driver reports a connection error. The connector reports it as a refused sign-in instead (SQLState 28000), so Test connection says the sign-in failed, not that no database answers (CWBA-1041). The driver's own error stays attached as the cause. A real network failure is still reported as one.

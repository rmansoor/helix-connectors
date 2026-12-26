# Google BigQuery through JDBC (CWBA-641)

The second BigQuery connector, `bigquery-jdbc`. It uses Google's open-source JDBC driver,
`com.google.cloud:google-cloud-bigquery-jdbc` 1.13.1 (Apache-2.0, https://github.com/googleapis/java-bigquery), behind a
wrapper (`HelixBigQueryJdbcDriver`). It is not the older Simba-based BigQuery driver, whose licence is the vendor's own
(`check-licences.py` never ships that one).

Use it where a JDBC connection is needed: PDI steps, SQL datasets, reports. The native connector (`bigquery`,
[bigquery.md](bigquery.md)) stays the choice for datasets with write-through, REPLACE and UPSERT.

## A connection

| Setting | What |
|---|---|
| Project ID (`database`) | The project that runs, and pays for, the queries (`ProjectId`). |
| Default dataset (`DefaultDataset`) | Tables named without a dataset are looked up here. |
| Other projects to browse (`AdditionalProjects`) | Optional, comma-separated. |
| Location (`Location`) | Optional, for example `EU`. |
| Service account key (`OAuthPvtKey`, secret) | The key file's JSON text (`OAuthType=0`). The account's e-mail is read from it. |
| Access token (`OAuthAccessToken`, secret) | A token instead of a key (`OAuthType=2`). |
| Most bytes a query may bill (`MaximumBytesBilled`) | Optional. A query that would bill more fails instead of running. |
| Network timeout (`timeout`) | 30 seconds: the HTTP connect and read timeouts and the driver's retry window. |
| Endpoint host and port, TLS | `bigquery.googleapis.com:443`. Another host only for a private endpoint; TLS off only for a local emulator on 127.0.0.1 or localhost. |

The service account needs **BigQuery Data Viewer** and **BigQuery Job User**, plus **BigQuery Data Editor** on the
datasets it writes to.

## What the wrapper does

On a Helix server or worker, some of the driver's settings would act on that machine. The wrapper:

- allows sign-in by a service account key given as JSON text, or an access token. It refuses the browser sign-in
  (`OAuthType=1`), application default credentials (`3`: the server's own Google identity), external accounts (`4`)
  and the `BYOID_*` settings, refresh tokens, and OAuth client ids and secrets;
- refuses a key that isn't JSON text: the driver would read a key value that names an existing file from disk;
- refuses `OAuthPvtKeyPath`, `OAuthP12Password`, trust stores, log files and levels (`LogPath`, `LogLevel`), proxy
  settings, `gcpTelemetryCredentials`/`gcpTelemetryProjectId` and `EndpointOverrides` (the endpoint comes from the
  host and port, and the token URI can't be moved);
- turns Google's diagnostic telemetry and its Cloud Trace and Cloud Logging exporters off;
- keeps the loggers that write HTTP request headers at INFO: Google's HTTP client (`HttpTransport`) and the JDK's
  `HttpURLConnection` write the `Authorization` header, the token itself, at ALL and FINE. A log level set for
  troubleshooting must never write a token. These are JVM-wide loggers; INFO only hides their request-by-request
  detail;
- without `EnableSession`, keeps autocommit and only remembers `setAutoCommit`: Google's driver takes
  `setAutoCommit`, `commit` and `rollback` only in a BigQuery session, and Helix's and Kettle's code set autocommit
  around reads and loads. Each statement takes effect when it runs. The connector doesn't declare `transactions`, so
  dataset outputs don't offer REPLACE. With `EnableSession=true`, the driver's own transactions are used.

Kettle uses its GOOGLEBIGQUERY type. Reports use the `MYSQL` dialect: backtick quoting and `LIMIT`, as GoogleSQL takes them.

## Package and licences

`lib/` holds the driver and its 108 dependencies (64 MB), each with its licence text in `licenses/`. Every jar's own
POM licence is Apache-2.0, BSD, MIT or Public Domain (org.json, permissive under the 2026-12-23 decision).
`licenses/EXCEPTIONS.md` records the Category B parts: the Public Suffix List data (MPL-2.0), unmodified, inside
httpclient 4.5.14, httpclient5 5.3.1 and okhttp 5.5.1. Native code: conscrypt and grpc-netty-shaded carry BoringSSL
builds (Apache-2.0 with BSD/ISC support code), so the descriptor says `"nativeCode": true`.

## Tests

- `HelixBigQueryJdbcDriverTest`: what the wrapper refuses, fixes and passes on.
- `BigQueryJdbcEmulatorIT` (CI, against the BigQuery emulator from `scripts/kit-db.sh bigquery`):
  - reads with their types;
  - browsing, a limit and DDL;
  - autocommit without a session;
  - a closed port and a silent host failing within the timeout;
  - no log record holding the token, with every logger at ALL.
- `BigQueryJdbcConformanceIT`: the conformance kit against real BigQuery, only when `KIT_DB_BIGQUERY_JDBC=1`
  (project, dataset and an access token in `KIT_DB_*`). The emulator can't stand in: Google's driver counts a
  prepared statement's parameters from a dry run and reads an update's row count from BigQuery's answer, and the
  emulator leaves both out (it also runs the dry run for real). So filters with parameters and writes through
  prepared statements have no check against BigQuery here.

## A refused sign-in

When BigQuery refuses the sign-in (a wrong or expired token, password or key, or one without access), its driver reports a connection error. The connector reports it as a refused sign-in instead (SQLState 28000), so Test connection says the sign-in failed, not that no database answers (CWBA-1041). The driver's own error stays attached as the cause. A real network failure is still reported as one.

# Google BigQuery connector (CWBA-641)

A native connector: it implements Helix's connector SPI on Google's BigQuery client for Java
(`com.google.cloud:google-cloud-bigquery`, Apache-2.0) and talks to BigQuery's REST API. It has no JDBC driver.
It works for datasets, previews and write-through, and in pipelines through the **Connector input** and **Connector
output** steps (helix-connectors-kettle, CWBA-624; see pentaho-platform `docs/connector-connections-in-pipelines.md`).
As a native connector it isn't a Kettle database type, so it doesn't appear in Table input or Table output. For those
steps, use the `bigquery-jdbc` connector ([bigquery-jdbc.md](bigquery-jdbc.md)).

The connector keeps the loggers that write HTTP request headers (Google's `HttpTransport`, the JDK's
`HttpURLConnection`) at INFO, so no log level writes an access token. `licenses/EXCEPTIONS.md` records the Public
Suffix List data (MPL-2.0, Category B) inside httpclient 4.5.14.

## A connection

| Setting | What |
|---|---|
| Project ID (`project`) | The Google Cloud project whose datasets are listed. It also runs, and pays for, the queries. |
| Dataset (`dataset`) | Optional. Only this dataset; empty lists every dataset the key may see. |
| Location (`location`) | Optional, for example `EU` or `europe-west1`. Empty lets BigQuery choose from the tables. |
| Service account key (`serviceAccountKey`, secret) | The JSON key file of a service account. |
| Most bytes a query may bill (`maxBytesBilled`) | Optional. A query that would bill more fails instead of running. Set it: a read of a big table without filters scans the whole table. |
| Emulator address (`emulatorHost`) | Tests only: `http://host:port` of a local BigQuery emulator. With it, no key is read or sent. |

The service account needs **BigQuery Data Viewer** and **BigQuery Job User** on the project, plus
**BigQuery Data Editor** on the datasets it writes to.

Only a key of type `service_account` is accepted. Google's other credential files (external accounts, workload
identity) can make the client run a program or fetch a URL, so the connector refuses them. Workload identity on
Google Cloud comes in a follow-up story.

## Reads and writes

- **Reads** are GoogleSQL queries. The columns, filters and the row limit are pushed down. Filter values are query
  parameters, never SQL text. JSON and BYTES columns can't be compared in BigQuery, so filters on them run in the
  connector.
- **Types:** INT64 → integer; NUMERIC and BIGNUMERIC → decimal; FLOAT64 → double; BOOL; DATE; DATETIME → timestamp
  (no zone); TIMESTAMP → timestamp-tz in UTC; BYTES → binary; JSON, STRUCT and ARRAY → JSON text; TIME, GEOGRAPHY
  (as WKT), INTERVAL and RANGE → text.
- **Writes** are DML `INSERT`s, up to 1,000 rows (and 5,000 values) a statement, with the values as parameters.
  BigQuery limits DML on a table to a few statements a second, so loading millions of rows this way is slow. A load
  job path is a follow-up story.
- **REPLACE** deletes the rows, then inserts. It isn't atomic, so the descriptor doesn't list `transactions`.
- **UPSERT** loads the rows into a staging table next to the target (`_helix_upsert_<random>`, expiring after a day),
  `MERGE`s it on the key columns, then deletes it.
- **Timeouts:** each call gives up within the connection's timeout, with at most three tries. A query that runs past
  it is cancelled.

## What isn't in the package

The client's Storage Read API transport (gRPC, Netty, Arrow and their native code) is left out. Reads use the REST
API, which is slower for very large tables but has no native code. The connector unloads cleanly.
`google-cloud-bigquerystorage`, `grpc-api` and `grpc-context` stay, as plain Java: the client names their classes in
method signatures that it loads by reflection.

## Tests

`scripts/kit-db.sh bigquery start` runs the BigQuery emulator (`ghcr.io/goccy/bigquery-emulator`, MIT), and the
conformance kit runs against it. That emulator differs from BigQuery in ways the fixture works around:

- It encodes BYTES twice in query results, so the fixture has no BYTES column. A unit test checks the decoding.
- It binds named parameters in the order they arrive, so the connector uses positional (`?`) parameters, which
  BigQuery binds the same way.
- It is slow to drop tables, so the kit runs with a 30-second timeout.

No check ran against BigQuery itself: that needs a paid Google Cloud project.

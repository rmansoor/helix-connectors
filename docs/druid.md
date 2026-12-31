# Apache Druid (CWBA-651)

A read-only connector, `connector-druid`. Druid reads through SQL, but its SQL API takes no inserts: data reaches Druid
through its own ingestion. So dataset outputs don't offer it, and the kit's write checks are skipped.

Its driver ships in the package: Apache Calcite Avatica (`avatica-core` 1.30.0) and 10 jars, all Apache-2.0, BSD-3 or
MIT, each with its licence and NOTICE.

Apache Pinot was planned with Druid in CWBA-651. No Pinot JDBC driver passes the rule for customer-installed drivers:
the shaded jar bundles log4j, slf4j and `javax.*` classes, which the platform provides. A native Pinot connector over
Pinot's HTTP API is CWBA-1014 ([pinot.md](pinot.md)).

## Settings and what the connector adapts

Connect to the Router (port 8888, or 9088 with TLS) or a Broker (8082 or 8282). The connection URL is
`jdbc:druid://host:port`.

The connector's own driver, `HelixDruidDriver`, builds Avatica's URL (`jdbc:avatica:remote:url=https://host:port/druid/v2/sql/avatica/`) and adapts the driver to how Helix (and Kettle) use JDBC:

- **Only these settings reach Avatica:**
  - **Host:** must be a plain name or address. Avatica reads settings after a `;` in its URL, and some of them load
    classes or files (`httpclient_impl`, `httpclient_factory`, `token_provider_class`, `truststore`, `keystore`,
    `keytab`) or name other servers (`lb_urls`).
  - **User and password:** sent as HTTP basic, and only over TLS, except to `localhost`.
  - **TLS:** on by default.
  - **SQL path:** empty means `/druid/v2/sql/avatica/`.
  - **Time zone:** UTC by default.
- **Time limits:** a host that takes the connection and never answers fails within 15 s. A query may take up to an hour
  (Avatica's own limit is 3 minutes).
- **Dates and timestamps:** Avatica won't give or take `java.time` values. The wrapper goes through `java.sql` types,
  with a calendar in the connection's time zone, never the JVM's.
  Known issue (live check of 2026-12-31, CWBA-1444): in Helix 1.0 previews and datasets, `__time` is shown in the
  server JVM's time zone, so on a server that doesn't run in UTC the times are off by its offset. Filters on `__time`
  are right.
- **Row limits:** Druid ignores `setMaxRows`. A result set stops after the statement's limit.
- **Types:** every table has `__time` (a timestamp in UTC). Druid also has strings, longs and doubles. It has no
  decimal, date, boolean or binary type.

## Tests

`scripts/kit-db.sh druid` runs Druid 39 with all its services in one container: ZooKeeper, coordinator-overlord,
broker, router, historical and middleManager, with the nano-quickstart settings. The image's own quickstart scripts
need Python or Perl, which it lacks. It's amd64 only, and slow under emulation on an Apple Silicon Mac, but it works
there. The fixture loads its rows through SQL-based ingestion (the task API). The kit passes: 15 checks, with signature
and writes skipped.

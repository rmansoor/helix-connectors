# Apache Druid and Apache Pinot (CWBA-651)

Two read-only connectors for real-time analytics databases, one package each: `connector-druid` and `connector-pinot`.
Both read through SQL. Neither can write, because their SQL APIs don't take inserts: data reaches Druid and Pinot
through their own ingestion. So dataset outputs don't offer them, and the kit's write checks are skipped.

| Connector | Driver | Licence | Ships |
|---|---|---|---|
| `druid` | Apache Calcite Avatica (`avatica-core` 1.30.0) and 10 jars, all Apache-2.0, BSD-3 or MIT | Apache-2.0 | **Yes**, in the package with each jar's licence and NOTICE |
| `pinot` | Pinot's shaded JDBC client, `pinot-jdbc-client-<version>-shaded.jar` | Apache-2.0, but it bundles LGPL (jffi), EPL-2.0 (Jersey, HK2, Grizzly) and CDDL (JAF, StAX) parts. Licence table: "ask" | **No**. The customer installs it (CWBA-772) |

## Apache Druid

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
- **Row limits:** Druid ignores `setMaxRows`. A result set stops after the statement's limit.
- **Types:** every table has `__time` (a timestamp in UTC). Druid also has strings, longs and doubles. It has no
  decimal, date, boolean or binary type.

## Apache Pinot

Install the driver first: download `pinot-jdbc-client-<version>-shaded.jar` (1.2 or later, before 2.0; 137 MB for
1.6.1) from https://repo1.maven.org/maven2/org/apache/pinot/pinot-jdbc-client/. Then install it:
- **Console:** Administration > Plugins > Connector drivers.
- **Command line:** `helix-plugins --server pentaho-solutions/system driver add pinot pinot-jdbc-client-1.6.1-shaded.jar`.

Connect to the controller (port 9000). It finds the brokers. The connection URL is `jdbc:pinot://host:port`.

The package carries one jar of its own, `lib/helix-pinot-connector.jar` (Apache-2.0, no Pinot code): the wrapper
`HelixPinotDriver`, which loads the customer's `org.apache.pinot.client.PinotDriver` from the same class loader.
- **Only these settings reach the driver:**
  - **Host:** must be a plain name or address. Pinot's driver reads settings from the URL's query string and from
    properties, and some of them name other servers (`brokers`), add HTTP headers (`headers.*`) or read TLS key stores
    from the server's files (`pinot.jdbc.tls.*`).
  - **User and password:** HTTP basic, only over TLS except to `localhost`.
  - **TLS:** on by default.
  - **Broker tenant:** empty means `DefaultTenant`.
  - **Multi-stage engine:** off by default. Turn it on for joins and subqueries.
- **Time limits:** 15 s to connect and for the controller's answers. A query may take up to an hour.
- **Null handling:** on for every query (`enableNullHandling=true`). Without it, a missing value reads as the column's
  default, such as the text "null" or 0.
- **Timestamps:** read and written in UTC through `java.sql.Timestamp`, as Pinot keeps them. Row limits are applied as
  for Druid.
- **Types:** strings, int and long, float and double, BIG_DECIMAL, BOOLEAN and TIMESTAMP. There is no date or binary type.

## Tests

- **Druid:** `scripts/kit-db.sh druid` runs Druid 39 with all its services in one container: ZooKeeper,
  coordinator-overlord, broker, router, historical and middleManager, with the nano-quickstart settings. The image's
  own quickstart scripts need Python or Perl, which it lacks. It's amd64 only, and slow under emulation on an Apple
  Silicon Mac, but it works there. The fixture loads its rows through SQL-based ingestion (the task API). The kit
  passes: 15 checks, with signature and writes skipped.
- **Pinot:** `scripts/kit-db.sh pinot` runs Pinot 1.6.1's empty quickstart cluster. The fixture makes a schema and an
  offline table through the controller's REST API and loads a JSON file. The build downloads Pinot's shaded driver
  into `target/customer-drivers/` for the test run only, with its SHA-256 pinned in the module's `pom.xml`. It is
  never in the package or the repository.
  - The driver finds the broker through the controller, which gives the container's own address. On Linux (CI) the
    host reaches it. Docker Desktop on a Mac doesn't, so the Pinot kit runs in CI.

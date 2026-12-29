# Elasticsearch connector (CWBA-792)

Elasticsearch indexes as read-only tables, through Elasticsearch SQL and Elastic's JDBC driver
(`org.elasticsearch.plugin:x-pack-sql-jdbc`, class `org.elasticsearch.xpack.sql.jdbc.EsDriver`). The driver is under
the **Elastic License 2.0**, so Helix doesn't ship it (`docs/licences.md`, rule 3): the package `connector-elasticsearch`
holds only the connector's own wrapper, `lib/helix-elasticsearch-connector.jar` (Apache-2.0). Until the driver is
installed, the connection type shows "Driver needed" with Elastic's download page.

For OpenSearch, use the OpenSearch connector (`docs/opensearch.md`), whose driver is open source.

## Installing the driver

Download the JDBC driver from https://www.elastic.co/downloads/jdbc-client (or `x-pack-sql-jdbc-<version>.jar` from
Maven Central), then Administration > Plugins > Connector drivers > Upload driver, or
`helix-plugins --server pentaho-solutions/system driver add elasticsearch x-pack-sql-jdbc-9.6.0.jar`.

- **Versions accepted:** 8.17 to 8.19 and every 9.x, read from the jar's manifest (`Implementation-Version`). Others
  are refused ("not one the connector accepts").
- **The driver must be the cluster's version or older.** This is Elastic's rule: a 9.6.0 driver doesn't work with a
  9.2 cluster. When the cluster refuses the driver's version, the connection's error says so.
- **The cluster needs a licence that includes JDBC** (Elastic's Platinum or Enterprise, or Elastic Cloud). With the
  free Basic licence, the cluster refuses JDBC.

## A connection

| Setting | What |
|---|---|
| Host, port | The cluster's REST endpoint, usually port 9200. The URL is `jdbc:es://host:port`. |
| User, password (secret) | An Elasticsearch user (HTTP basic sign-in). Leave both empty for a cluster without security. |
| API key (`apiKey`, secret) | Instead of a user and password: the encoded value the Create API key API returns. Needs driver 9.4 or later. |
| TLS | On by default. Off only for a cluster without TLS on HTTP; a password is then refused unless the host is 127.0.0.1 or localhost. |
| CA certificate (`caCertificate`) | PEM text of the CA that signed the cluster's certificate (for a new cluster, `config/certs/http_ca.crt`), when the server's Java trust store doesn't have it. |
| Path | Only behind a proxy that serves Elasticsearch under a path, for example `/search`. |
| Connect timeout (`timeout`) | 15 seconds, 1 to 600. |

**API keys (CWBA-1071).** The sign-in "API key" takes the key's encoded form, stored as a secret like the password. It
goes to the driver only as its `apiKey` setting, never in the URL, and no error message repeats it. Elastic's driver
has that setting from 9.4 (`ConnectionConfiguration` in elastic/elasticsearch); with an older one the connection is
refused: "API-key sign-in needs Elastic's JDBC driver 9.4 or later". A key together with a user or password is
refused. Like a password, a key isn't sent over plain http, except to a loopback address.

The user needs read access to the indexes and their mappings. A role like this one should be enough (not yet checked
against a cluster; `scripts/es-conformance.sh` signs in as `elastic`):

```json
{ "cluster": ["monitor"], "indices": [{ "names": ["sales-*"], "privileges": ["read", "view_index_metadata"] }] }
```

Dates come back in UTC (the wrapper sets the driver's `timezone` to UTC, so the server's own zone doesn't shift them).
SQL uses LIMIT, so reports use the MySQL dialect.

## What the wrapper does

- Builds the URL itself: `https://` (or `http://` with TLS off), host, port and an optional path. A URL with a scheme,
  user info or `?settings` is refused.
- Passes on only user, password or `apiKey`, `timezone`, `page.size`, `page.timeout`, `query.timeout`, `network.timeout`,
  `catalog`, `field.multi.value.leniency` and `index.include.frozen`. Any other setting is refused.
- Refuses:
  - key store and trust store files and their passwords (`ssl.keystore.*`, `ssl.truststore.*`), which are files on the
    server, and `ssl` and `ssl.protocol` (set from TLS);
  - `debug`, `debug.output` and `debug.flushAlways`: the driver's debug log, which can be a file path and holds
    requests;
  - `proxy.http` and `proxy.socks`: network targets the administrator didn't choose;
  - `validate.properties` (the driver must keep refusing misspelt settings) and `connect.timeout` (set from the
    timeout).
- A CA certificate goes into an owner-only temporary PKCS12 trust store, with a random password, while the driver
  connects. The file is deleted straight after, also when the connection fails.
- Keeps the JDK's HttpURLConnection logger at INFO, so a log level set for troubleshooting never writes the
  Authorization header.
- Checks that the cluster answers first, within the timeout, unless a proxy is set for it. With TLS off the check is a
  `HEAD /` that carries the same Authorization header as the driver (`ApiKey`, or `Basic` in UTF-8), so a cluster
  that limits failed sign-ins doesn't count it as one (CWBA-1265). Elastic's driver itself sends the credentials on
  every request.
- Read-only: `executeUpdate`, `executeLargeUpdate` and batches are refused before they reach the cluster. Autocommit
  is only remembered, and `commit()` and `rollback()` do nothing. The metadata says there are no transactions.

## Tests

- **CI (no Elastic software):** `HelixElasticsearchDriverTest` and `AdaptedTest` run the wrapper against a fake
  driver: the URL, the settings passed and refused, API-key sign-in (driver 9.4 or later, never with a user, never
  in an error), the trust store, the version message, the time limits,
  read-only, and the descriptor. The build fetches no driver.
- **By hand: `scripts/es-conformance.sh`** starts Elasticsearch (default 9.6.0) in Docker on 127.0.0.1 with the free
  30-day trial licence, then runs `ElasticsearchConformanceIT`, the read-only conformance kit. The build fetches the
  9.6.0 driver from Maven Central (SHA-256 pinned) into `target/customer-drivers/` for that run only, and the kit
  installs it as an administrator would. It downloads Elastic software, so it never runs in CI.

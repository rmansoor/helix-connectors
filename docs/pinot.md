# Apache Pinot connector (CWBA-1014)

A native, read-only connector. It implements Helix's connector SPI over Pinot's own HTTP API: tables and schemas from
the controller, and SQL to a broker. It has no JDBC driver. No Pinot JDBC driver passes the rule for
customer-installed drivers (CWBA-772): the shaded jar bundles log4j, slf4j and `javax.*`, which the platform provides.
The only library it brings is Jackson 2.18.13 (Apache-2.0), the version connector-opensearch uses.

It works for datasets, previews, models, reports and dashboards, and in pipelines through the **Connector input**
step (helix-connectors-kettle, CWBA-624; see pentaho-platform `docs/connector-connections-in-pipelines.md`). As a
native connector it isn't a Kettle database type, so it doesn't appear in Table input. It's read only, so Connector
output and dataset outputs don't offer it.

## A connection

| Setting | What |
|---|---|
| Controller host and port | The Pinot controller (port 9000), as a plain name or address. |
| User and password | Optional. Sent as HTTP basic, only over TLS, except to this computer (`localhost`). |
| TLS | On by default (`https`). |
| Broker URL | Optional, for example `https://broker.example.com:8099`: http or https, a host and a port, nothing else. Empty: a broker the controller lists on the controller's own host. |
| Multi-stage query engine | Off by default. Pinot's multi-stage engine, for tables that need it. |
| Answer limit | Default 64 MB, 1 to 1024. A read's answer larger than that is refused. |

## Which broker gets the query (and the password)

The controller tells the connector where a table's brokers are, but it isn't trusted with the password: a broker
address it gives could point anywhere. So a read goes:
- to the connection's **broker URL**, when one is set;
- else to a broker the controller lists on **the controller's own host**;
- else nowhere: the read fails with "the controller lists brokers … only on other hosts; set the connection's broker
  URL".

Redirects are never followed, so a server can't send the request and its Authorization header elsewhere.

## What a read sends

Each read is one SQL query, built here (`PinotSql`):
- **Names:** quoted with double quotes, and refused (never escaped) when they hold a double quote or a control
  character. Control characters here include line and paragraph separators and invisible format characters, such as a
  right-to-left override.
- **Values:** numbers must be finite. Texts are single-quoted, with their quotes doubled. Times are sent as UTC
  milliseconds. Bytes are sent as hex.
- **Filters:** a filter on a multi-value column runs in the connector, not in Pinot.
- **Every query has a LIMIT.** Pinot gives only 10 rows without one. The limit is the request's or the server's cap.
  With neither, at most 1,000,000 rows, and a table with more matching rows is refused rather than cut short.
- **Null handling** is on (`enableNullHandling=true`). Without it, Pinot gives a missing value as its column's
  default, such as the text "null" or 0.

## Limits on what comes back

- **Size:** an answer is read up to the answer limit and refused when it is longer, before any of it is parsed.
- **JSON:** read with Jackson's `StreamReadConstraints`: nesting depth 64, numbers up to 1,000 digits, and strings up
  to the answer limit.
- **Time:** each request waits up to the server's time limit for a call, and connecting waits at most 15 s.
- **Headers:** the HTTP loggers that write request headers stay at INFO. When the JDK's own HTTP client is set to log
  headers (`-Djdk.httpclient.HttpClient.log=headers` or `all`), no password is sent.

## Types

| Pinot | Helix |
|---|---|
| INT, LONG | whole number |
| FLOAT, DOUBLE | number |
| BIG_DECIMAL | decimal |
| BOOLEAN | true or false |
| TIMESTAMP | timestamp (UTC) |
| STRING | text |
| BYTES | binary |
| JSON, MAP, a multi-value column | JSON (as text) |

Columns are listed by name.

## Tests

`scripts/kit-db.sh pinot` runs Pinot 1.6.1's empty quickstart. The fixture makes a schema and an offline table
through the controller's REST API, over HTTP/1.1: Pinot's REST server times out on the JDK client's HTTP/2 upgrade.
The connection names the broker URL (127.0.0.1 and `KIT_DB_BROKER_PORT`), because the controller lists the broker by
the container's own address. So the kit runs on Linux and on a Mac.

Unit tests:
- **`PinotSqlTest`:** fuzz-tests the SQL builder with hostile table, column and value strings.
- **`PinotConnectorTest`:** runs against a fake Pinot. It checks:
  - a broker on another host is refused, and gets no password;
  - redirects aren't followed;
  - answers over the limit, and deep or huge JSON, are refused;
  - a silent host times out;
  - the plain-text password rule.

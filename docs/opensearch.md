# OpenSearch connector (CWBA-650)

OpenSearch's open-source SQL JDBC driver, `org.opensearch.driver:opensearch-sql-jdbc` 1.4.0.1 (Apache-2.0,
https://github.com/opensearch-project/sql-jdbc), behind a wrapper (`HelixOpenSearchDriver`). It reads OpenSearch
indexes as tables through the cluster's SQL plugin (`/_plugins/_sql`), which OpenSearch ships by default. The
connector is read-only: OpenSearch's SQL has no INSERT or UPDATE.

Elasticsearch isn't covered: Elastic's own JDBC driver is under the Elastic License (not open source) and needs a
paid Elasticsearch licence, so it is a customer-installed driver (CWBA-772): see `docs/elasticsearch.md` (CWBA-792).

## A connection

| Setting | What |
|---|---|
| Host, port | The cluster's REST endpoint, usually port 9200. The URL is `jdbc:opensearch://host:port`. |
| User, password (secret) | An OpenSearch user (HTTP basic sign-in). Leave both empty for a cluster without the security plugin. |
| TLS | On by default. Off only for a cluster without the security plugin; a password is then refused unless the host is 127.0.0.1 or localhost. |
| CA certificate (`caCertificate`) | PEM text of the CA that signed the cluster's certificate, when the server's Java trust store doesn't have it. |
| Path | Only behind a proxy that serves OpenSearch under a path, for example `/search`. |
| Connect timeout (`timeout`) | 15 seconds, 1 to 600: for the first answer from the cluster. |

With the security plugin, the user needs a role like this one (checked against OpenSearch 2.19; the built-in
`readall` role alone isn't enough, as the SQL plugin reads index mappings):

```json
{
  "cluster_permissions": ["cluster_composite_ops_ro", "cluster:monitor/main"],
  "index_permissions": [{
    "index_patterns": ["sales-*"],
    "allowed_actions": ["read", "indices:admin/mappings/get", "indices:admin/get", "indices:monitor/settings/get"]
  }]
}
```

### Amazon OpenSearch Service

Sign in as an internal user of the domain's fine-grained access control (HTTP basic), with a role like the one
above. The domain counts every request without valid credentials as a failed sign-in and, after about ten, refuses
that user, the right password included, for several minutes (CWBA-1265); the connector sends the credentials on
every request, so it adds none. AWS SigV4 (IAM) sign-in isn't available: the wrapper refuses it (below), so a domain
whose only users are IAM roles can't be used.

Tables are the cluster's indexes, with no schema (the driver reports the cluster name as the catalog). Hidden system
indexes such as `.opendistro_security` are listed when the user's index patterns match them, so give the role
narrow patterns.

## What the wrapper does

- Builds the URL itself: `https://` (or `http://` with TLS off), host, port and an optional path. A URL with a scheme,
  user info or `?settings` is refused.
- Passes only user, password, fetch size and request compression on. Sign-in is basic or none.
- Sends the credentials on every request (CWBA-1265). The driver's own transport gives them to Apache HttpClient,
  which sends each request without them first and repeats it after the 401 challenge; the security plugin counts each
  401 as a failed sign-in. The driver connects through `PreemptiveAuthDriver` instead, whose
  `PreemptiveBasicAuthTransport` is the driver's transport with an `Authorization: Basic` header (UTF-8, as the
  security plugin decodes it; HttpClient's retry used ISO-8859-1, so a password beyond ASCII never signed in).
- Refuses:
  - AWS SigV4 sign-in (`auth`, `region`, `awsCredentialsProvider`): it would sign with the Helix server's own AWS
    identity, and the AWS SDK isn't in the package;
  - trust store and key store files and their passwords (`trustStore*`, `keyStore*`), which are files on the server;
  - `trustSelfSigned` and `hostnameVerification`: certificates and host names are always checked;
  - `logOutput` and `logLevel` (the driver's own log file, which can hold requests), `tunnelHost`, `useSSL` and
    `loginTimeout` (set from the connection's own settings).
- A CA certificate goes into an owner-only temporary PKCS12 trust store, with a random password, while the driver
  connects. The file is deleted straight after.
- Keeps the loggers that write request headers at INFO: Apache HttpClient's `org.apache.http.headers` and
  `org.apache.http.wire`, and the JDK's HttpURLConnection. A log level set for troubleshooting must never write the
  Authorization header. Platform-wide guard: CWBA-791.
- Checks that the cluster answers first, within the timeout, unless a proxy is set for it: a TCP connection, then a
  TLS handshake (or, with TLS off, an answer to a `HEAD /` that carries the connection's credentials). The driver's HTTP client has no time limit until the first answer, so
  a host that takes the connection and never answers would keep a connection check waiting.
- Sets the driver's shared Jackson mapper to a bounded buffer pool. Jackson's default keeps buffers per thread, which
  would hold the connector's class loader in every server thread that ran a query after an unload.
- Adapts the connection (`Adapted`):
  - **Dates:** the driver won't return a date column as a `java.time` value, and throws on a missing value.
    OpenSearch keeps dates in UTC, so Helix reads the driver's text as a `LocalDateTime` in UTC.
  - **Row limits:** the driver ignores `setMaxRows`, so the result set stops at the statement's limit, which previews
    and Kettle rely on.

Kettle has no OpenSearch type, so pipelines use the generic one. Reports use the `MYSQL` dialect: backquotes and
`LIMIT`, as OpenSearch's SQL takes them (the generic dialect's `TOP` is refused).

## Package and licences

`lib/` holds the driver, Jackson 2.18.13 (core, databind, annotations), Apache HttpClient 4.5.14, HttpCore 4.4.16,
commons-codec and commons-logging, each with its licence and NOTICE in `licenses/`. All are Apache-2.0.

- `aws-java-sdk-core` (Apache-2.0) is left out: only AWS SigV4 sign-in uses it, which the wrapper refuses. The driver
  names some AWS SDK types while it reads any connection's settings, so the package has four empty stand-ins for them
  (`com.amazonaws.auth.*`, made in this repository); the two that would sign or read credentials can't be made.
- Jackson and HttpClient are newer than the driver's own (2.13.4.2 and 4.5.13), for their security fixes.
- `licenses/EXCEPTIONS.md` records the Public Suffix List data inside httpclient 4.5.14 (MPL-2.0, Category B).
- `opensearch-sql-jdbc-NOTICE.txt` is the driver's NOTICE from its 1.4.0.1 tag.

## Tests

- `HelixOpenSearchDriverTest`: what the wrapper refuses and passes on, the trust store's lifetime and permissions, a
  silent server timing out (with TLS and without), a closed port failing at once, the plain-HTTP check signing in.
- `NoUnauthenticatedRequestsTest`: the connector's own driver, OpenSearch's included, against a stand-in server
  that answers like the security plugin (401 without valid credentials): three connections of three queries each
  send no request without credentials, a non-ASCII password signs in, and no sign-in sends none.
- `AdaptedTest`: date text, missing values, row limits.
- `OpenSearchConformanceIT`: the conformance kit on CI against OpenSearch 2.19.4 with its security plugin
  (`scripts/kit-db.sh opensearch`): HTTPS with the demo certificates, whose CA is passed as `caCertificate`, and the
  admin user. It covers sign-in, a bad password, a wrong and a silent host, browsing, types, reads, filters, a limit,
  secrets and unload/reload. Writing is skipped: the connector doesn't declare it.

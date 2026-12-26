# Google Cloud Spanner connector (CWBA-648)

Google's open-source Cloud Spanner JDBC driver, `com.google.cloud:google-cloud-spanner-jdbc` 2.53.0 (Apache-2.0,
https://github.com/googleapis/java-spanner-jdbc), behind a wrapper (`HelixSpannerDriver`). It supports the GoogleSQL
dialect.

## A connection

| Setting | What |
|---|---|
| Project ID, instance, database | Make up the URL `jdbc:cloudspanner://host:port/projects/P/instances/I/databases/D`. |
| Service account key (`serviceAccountKey`, secret) | The key file's JSON text, type `service_account`. |
| Access token (`oauthToken`, secret) | A token instead of a key. |
| Database role (`databaseRole`) | Optional, for fine-grained access control. |
| Endpoint host, port | `spanner.googleapis.com:443`. Another host only for a regional endpoint, or a local emulator. |
| Connect timeout (`timeout`) | 15 seconds, for the first check that the endpoint answers. |
| TLS | Off only for a local emulator on 127.0.0.1 or localhost; the emulator takes no sign-in. |

The service account needs **Cloud Spanner Database Reader**, plus **Cloud Spanner Database User** to write.

## What the wrapper does

- Requires a service account key or an access token. Without one, the driver would sign in as the server's own
  Google identity (application default credentials). The only exception is a plain-text connection to a local
  emulator.
- Checks that the key is a `service_account` key. Other Google credential files can make the client run a program or
  fetch a URL. The key goes to an owner-only temporary file while the driver connects, and the file is deleted
  straight after.
- Refuses:
  - credential files (`credentials`), `encodedCredentials`;
  - credential, channel and interceptor provider classes;
  - `endpoint`, client certificates, Spanner Omni sign-in (`username`, experimental hosts);
  - `autoConfigEmulator`, which reads the server's environment;
  - plain text to anything but a loopback address.
- Turns API, extended and end-to-end tracing off. Google's built-in client metrics go to Cloud Monitoring in the
  connection's own project, with its own credentials; no connection setting turns them off.
- Keeps the loggers that write request headers at INFO: gRPC's Netty handlers, Google's HTTP client and the JDK's
  HttpURLConnection. A log level set for troubleshooting must never write a token. Platform-wide guard: CWBA-791.
- Checks that the endpoint takes a TCP connection first, within the timeout, unless a proxy is set for it. Google's
  client keeps retrying an endpoint that refuses connections until a statement's deadline, so a wrong host would
  keep a connection check waiting.
- Adapts the connection (`Adapted`):
  - **Timestamps:** a Spanner `TIMESTAMP` is an instant, which the driver reports as a plain `TIMESTAMP`. Helix reads
    and binds it as a `LocalDateTime` in UTC.
  - **Row limits:** the driver ignores `setMaxRows`, so the result set stops at the statement's limit, which previews
    and Kettle rely on.
  - **Connection check:** `isValid(seconds)` runs `SELECT 1` with that timeout.
- `close()` closes the driver's pool of Spanner clients, so the connector unloads cleanly.

Kettle has no Spanner type, so pipelines use the generic one. Reports use the `MYSQL` dialect: backticks and `LIMIT`,
as GoogleSQL takes them. The connector declares transactions: Spanner runs read-write transactions, so dataset outputs
offer REPLACE. A REPLACE is one transaction, and Spanner caps a transaction at 80,000 mutations, so very large
replacements fail as a whole. Use append in batches for those.

## Package and licences

`lib/` holds the driver and its 84 dependencies, each with its licence text in `licenses/`.

- `javax.annotation-api` (CDDL-1.1 or GPL-2.0 with the Classpath Exception) is left out. Only the source-only
  `@Generated` annotation in gRPC's generated code uses it, and the kit runs without it.
- Bouncy Castle's POM names the "Bouncy Castle Licence", which is the MIT licence. The build's licence gate counts it as
  MIT (`connector-parent`).
- `licenses/EXCEPTIONS.md` records the Public Suffix List data inside httpclient 4.5.14 (MPL-2.0, Category B).
- Native code: conscrypt and grpc-netty-shaded carry BoringSSL builds, so the descriptor says `"nativeCode": true`.

## Tests

- `HelixSpannerDriverTest`: what the wrapper refuses, fixes and passes on; the key file's lifetime; a closed port
  failing at once.
- `SpannerConformanceIT`: the conformance kit on CI against Google's Cloud Spanner emulator (Apache-2.0,
  `scripts/kit-db.sh spanner`). It covers reads, types, filters, a limit, writes with REPLACE, secrets and
  unload/reload. The emulator takes no sign-in, so the bad-sign-in check is skipped.

## A refused sign-in

When Spanner refuses the sign-in (a wrong or expired token, password or key, or one without access), its driver reports a connection error. The connector reports it as a refused sign-in instead (SQLState 28000), so Test connection says the sign-in failed, not that no database answers (CWBA-1041). The driver's own error stays attached as the cause. A real network failure is still reported as one.

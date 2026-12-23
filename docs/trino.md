# Trino connector (CWBA-645)

Trino's own JDBC driver, `io.trino:trino-jdbc` 484 (Apache-2.0), behind a wrapper (`HelixTrinoDriver`). It serves Trino
and Starburst clusters and any catalog they have (Hive, Iceberg, Delta Lake, PostgreSQL, ...).

## A connection

| Setting | What |
|---|---|
| Host, port | The coordinator: port 443, or 8443 on many self-run clusters. |
| Catalog (`database`), schema | The session's catalog and schema. |
| TLS (`SSL`) | On by default. Trino accepts a password or token only over TLS. |
| User and password, or access token | `password` and `accessToken` (a JWT) are secrets. |
| CA certificate (`caCertificate`) | Only for a private certificate authority: its certificate as PEM text. |
| Certificate check (`SSLVerification`) | `FULL` (default) or `CA`. `NONE` is refused. |
| Connect timeout (`timeout`) | 15s. A coordinator that never answers fails within about twice it. |

## What the wrapper does

On a Helix server or worker, the driver's local-file, class-loading and browser features would act on that machine, so
the wrapper:

- refuses settings that name a local file (key and trust stores, Kerberos files, the token cache), load a class by name
  (`dnsResolver`), start a browser sign-in (`externalAuthentication`) or log the HTTP traffic (`httpLoggingLevel`, which
  would log the password);
- keeps certificate checks on, and takes a private CA as PEM text, written to an owner-only temporary file only while the
  connection opens;
- doesn't follow redirects to local addresses (`disallowLocalRedirect=true`, always);
- checks the URL's own parameters the same way, and requires a plain host name.

It also adapts Trino to how Helix (and Kettle) use JDBC:

- **No transactions.** Most catalogs write only in autocommit mode. The connection stays in autocommit and only remembers
  `setAutoCommit(false)`: every statement takes effect when it runs, `commit()` has nothing left to do and `rollback()`
  undoes nothing. The metadata says `supportsTransactions() = false`, and the descriptor doesn't declare `transactions`,
  so dataset outputs don't offer REPLACE. A failed load can leave the rows written before the failure.
- **No UPSERT.** Trino tables have no primary key, so `upsert` isn't declared.
- **Test connection signs in.** Trino's own `isValid` asks `/v1/info`, which needs no sign-in; the wrapper runs
  `SELECT 1` instead, so a wrong password fails the test.
- **Timestamps with a zone** are read as `ZonedDateTime` and written as the same instant (Trino's driver handles neither
  `OffsetDateTime` direction); Trino keeps them in UTC.
- **Bounded waits.** Trino's driver retries an unanswered request for two minutes; the wrapper sets the network timeout
  to `timeout`.
- **Unloading.** The wrapper is `AutoCloseable`: the registry closes it when the connector unloads, which stops the
  driver's HTTP client threads (needs helix-plugin-core with CWBA-645). Okio's watchdog thread ends by itself a minute
  later.

Kettle uses its ATHENA type (Presto/Trino SQL). Reports use the `POSTGRESQL` dialect (`LIMIT`, double quotes); data-access
picks it from the descriptor's `platformDialect` (CWBA-645).

## Package and licences

The driver is one shaded jar: its own code and 30 libraries relocated under `io.trino.jdbc.$internal`, listed with their
licences in `licenses/trino-jdbc-THIRD-PARTY.txt` (the jar carries no licence files of its own). Two are Category B,
recorded in `licenses/EXCEPTIONS.md`: `jakarta.annotation-api` 3.0.0, taken under EPL-2.0, and the Public Suffix List
data okhttp carries (`PublicSuffixDatabase.list`), under MPL-2.0. No native code.

## Tests

`scripts/kit-db.sh trino` starts Trino 484 over HTTPS with password sign-in (a self-signed certificate, a PBKDF2 password
file) and its catalog `kit` on a PostgreSQL in the same Docker network. The conformance kit runs against it in CI.

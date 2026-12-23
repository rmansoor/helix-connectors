# MySQL, MariaDB and SingleStore (CWBA-636)

One package, `connector-mysql`, has three connectors. None of them ships a driver: each driver is GPL or LGPL, so the
customer downloads it from the vendor and installs it (CWBA-772). Until then, the connection type is listed as
"Driver needed", with the vendor's page.

| Connector | Driver file | Driver class | Accepted builds | Licence | Download |
|---|---|---|---|---|---|
| `mysql` | `mysql-connector-j-*.jar` | `com.mysql.cj.jdbc.Driver` | 8.0.33 and later, before 27 (Connector/J numbers its builds by year since 2026) | GPL-2.0-only WITH Universal-FOSS-exception-1.0 | https://dev.mysql.com/downloads/connector/j/ |
| `mariadb` | `mariadb-java-client-*.jar` | `org.mariadb.jdbc.Driver` | 3.x and 4.x | LGPL-2.1-or-later | https://mariadb.com/downloads/connectors/ |
| `singlestore` | `singlestore-jdbc-client-*.jar` | `com.singlestore.jdbc.Driver` | 1.x | LGPL-2.1 | https://github.com/memsql/S2-JDBC-Connector/releases |

To install a driver, use one of these:
- **Console:** Administration > Plugins > Connector drivers > Upload driver.
- **Command line:** `helix-plugins --server pentaho-solutions/system driver add mysql mysql-connector-j-9.1.0.jar`.
- **By hand:** copy the jar into `pentaho-solutions/system/connector-drivers/mysql/`.

Each way, the server checks the jar, and the driver is used from the next start. To change or remove a driver later,
use `driver replace`, `driver rollback` or `driver remove`.

## Settings

- **TLS:**
  - MySQL: `sslMode`, default REQUIRED, which encrypts but doesn't check the certificate. Use VERIFY_IDENTITY for
    databases outside your own network.
  - MariaDB and SingleStore: `sslMode`, default `verify-full`.
- **Sign-in without TLS:** for an account using `caching_sha2_password`, MySQL needs "Allow public key retrieval".
  Leave it off with TLS.
- **Timeouts:** the connect timeout is in milliseconds. A host that takes the connection and never answers fails after
  the connector's connect limit (15 s), through `jdbc.handshakeTimeoutProperty` (`socketTimeout`). The read timeout
  is then put back, so long queries are not cut short.
- **Batched inserts:** `rewriteBatchedStatements` is on by default, for fast writes.
- **Only these settings reach the driver.** A connection can't turn on driver options such as `allowLoadLocalInfile`.

## Tests

The conformance kit runs against `mysql:8.4` (`scripts/kit-db.sh mysql`). During `verify`, the build downloads MySQL
Connector/J from Maven Central into `target/customer-drivers/`, for the test run only. Its SHA-256 is pinned in
`connectors/mysql/pom.xml`. The kit installs it the way an administrator does. The jar is never in the package or the
repository.

The kit tests the `mysql` connector. `mariadb` and `singlestore` are checked as descriptors only.

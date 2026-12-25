# Vertica and Exasol (CWBA-647)

One package each: `connector-vertica` and `connector-exasol`. Neither ships a driver. Both drivers are under a vendor
licence (see [licences.md](licences.md) and the licence table on Confluence, page 5210137), so the customer
downloads the driver from the vendor and installs it (CWBA-772). Until then, the connection type is listed as
"Driver needed", with the vendor's page.

| Connector | Driver file | Driver class | Licence | Download |
|---|---|---|---|---|
| `vertica` | `vertica-jdbc-*.jar` | `com.vertica.jdbc.Driver` | Vertica Client License Agreement | https://www.vertica.com/download/vertica/client-drivers/ |
| `exasol` | `exasol-jdbc-*.jar` | `com.exasol.jdbc.EXADriver` | EXAClient License | https://docs.exasol.com/db/latest/connect_exasol/drivers/jdbc.htm |

To install a driver: Administration > Plugins > Connector drivers > Upload driver, or
`helix-plugins --server pentaho-solutions/system driver add vertica vertica-jdbc-25.3.0-0.jar`, or copy the jar into
`pentaho-solutions/system/connector-drivers/<id>/`. The driver is used from the next start.

## Accepted driver builds

Neither vendor's jar carries a version in its manifest, so the check can't use a version range. Each descriptor lists
the SHA-256 of the builds it accepts:

| Connector | Builds accepted (Maven Central) |
|---|---|
| `vertica` | 24.4.0-0, 25.1.0-0, 25.2.0-0, 25.3.0-0 |
| `exasol` | 25.2.6, 26.2.9, 26.2.10, 26.2.11 |

A newer build is refused ("not one the connector accepts") until a connector release adds its checksum.

## Settings

- **Vertica:** `TLSmode`, default `require` (encrypts, doesn't check the certificate; use `verify-full` outside your
  own network). `ConnectionLoadBalance` is off by default. `SearchPath` sets the schema search path.
- **Exasol:** a host, a range (`host1..3`) or a list. `schema` opens a schema after sign-in. `encryption` is on and
  `validateservercertificate` is on by default. Turn the check off only for a test server with a self-signed
  certificate. (A certificate fingerprint goes into the JDBC URL, not a setting, so this version doesn't offer it.)
- **Only these settings reach the driver.** A connection can't turn on other driver options.
- Pipelines reuse Kettle's `VERTICA5` and `EXASOL4` database types for SQL generation.

## Tests

The conformance kit installs the driver the way an administrator does. During `verify`, the build downloads the
driver from Maven Central into `target/customer-drivers/`, for the test run only. Its SHA-256 is pinned in the
module's `pom.xml`. The jar is never in the package or the repository.

- **Exasol:** `scripts/kit-db.sh exasol` runs `exasol/docker-db` (amd64 only, privileged container). On an Apple
  Silicon Mac it runs under emulation and is slow.
- **Vertica:** Vertica no longer publishes a Community Edition image on Docker Hub, and this repository does not use
  unofficial images. `ci.json` says `"db": "none"`, so CI builds the package and runs the licence gate, and the kit
  is skipped. Run the kit by hand against any Vertica with `KIT_DB_*` set.

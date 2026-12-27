# SAP HANA, IBM Db2 and Teradata (CWBA-646)

There is one package each: `connector-hana`, `connector-db2` and `connector-teradata`. None of them ships a driver. All three drivers are under a vendor licence (see [licences.md](licences.md)), so the customer downloads the driver from the vendor and installs it (CWBA-772). Until a driver is installed, the connection type is listed as "Driver needed", with the vendor's page.

| Connector | Driver files | Driver class | Licence | Download |
|---|---|---|---|---|
| `hana` | `ngdbc-*.jar`, `ngdbc.jar` | `com.sap.db.jdbc.Driver` | SAP Developer License Agreement | https://tools.hana.ondemand.com/#hanatools |
| `db2` | `jcc-*.jar`, `db2jcc4.jar` | `com.ibm.db2.jcc.DB2Driver` | IBM International Program License Agreement | https://www.ibm.com/support/pages/db2-jdbc-driver-versions-and-downloads |
| `teradata` | `terajdbc-*.jar`, `terajdbc.jar`, `terajdbc4.jar` | `com.teradata.jdbc.TeraDriver` | Teradata Generic Download License | https://downloads.teradata.com/download/connectivity/jdbc-driver |

To install a driver, use any of these:
- Administration > Plugins > Connector drivers > Upload driver.
- `helix-plugins --server pentaho-solutions/system driver add db2 jcc-12.1.5.0.jar`.
- Copy the jar into `pentaho-solutions/system/connector-drivers/<id>/`.

The driver is used from the next start.

## Accepted driver builds

| Connector | Accepted |
|---|---|
| `hana` | versions `>=2.17.0 <3.0.0` |
| `db2` | versions `>=11.5.0 <13.0.0` |
| `teradata` | versions `>=17.20.0 <21.0.0` |

Helix reads the version from the jar's manifest (`Implementation-Version`, `Bundle-Version` or `Specification-Version`). A jar whose manifest gives no version is refused. To be confirmed before release: Maven Central publishes only SHA-1 checksums for these drivers, so the builds could not be pinned by SHA-256 as they are for Vertica and Exasol.

## Settings

Only these settings reach the driver. A connection can't turn on other driver options.

- **SAP HANA:**
  - The port defaults to 443 (SAP HANA Cloud). On-premise, use 3<instance>13 for the system database or 3<instance>15 for a tenant.
  - `databaseName` picks a tenant through the system database port (multitenant systems).
  - `encrypt` and `validateCertificate` are on by default.
  - `currentSchema` sets the default schema.
  - Pipelines use Kettle's generic database type: Kettle has no SAP HANA type.
- **IBM Db2:**
  - `sslConnection` is on by default, so the port defaults to 50001, the usual TLS port. Without TLS, Db2 listens on 50000.
  - `currentSchema` sets the default schema.
  - Pipelines reuse Kettle's `DB2` type.
- **Teradata:**
  - The URL is `jdbc:teradata://<host>/DATABASE=<database>,DBS_PORT=<port>`, and the port defaults to 1025.
  - `LOGMECH` is `TD2` (a database user) or `LDAP`.
  - `SSLMODE` defaults to `REQUIRE`. TLS needs Vantage 17.10 or later; use `VERIFY-FULL` outside your own network.
  - `ENCRYPTDATA` is on by default.
  - Pipelines reuse Kettle's `TERADATA` type.

## Tests

There is no CI database for these three. `ci.json` says `"db": "none"`, so CI builds each package and runs the licence gate and the kit's package checks (`PackageConformanceIT`): the package is valid and declares its connector, and the SBOM lists every jar. No driver is downloaded by the build.

- **Db2:** IBM's `icr.io/db2_community/db2` image could run the full kit in CI later. It is large and needs a privileged container.
- **SAP HANA:** a test needs SAP HANA express edition or an SAP HANA Cloud trial, both behind an SAP account.
- **Teradata:** a test needs a ClearScape Analytics account. None will be opened without the user's OK.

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

Each descriptor accepts the builds I checked, from Maven Central, by opening the jars once (nothing is kept or committed):

| Connector | Accepted | Why this way |
|---|---|---|
| `hana` | versions `>=2.30.0 <3.0.0` | The manifest's `Implementation-Version` is `2.31.8-<commit>`, which Helix reads as 2.31.8. Checked: 2.30.11, 2.30.12 and 2.31.8. |
| `db2` | SHA-256 of 12.1.3.0, 12.1.4.0 and 12.1.5.0 | Every jcc jar says `Bundle-Version: 1.4.0`, so a version range can't tell builds apart. |
| `teradata` | SHA-256 of 20.00.00.62, 20.00.00.63 and 20.00.00.65 | The manifest says `20.00.00.65`. Helix's version parser refuses a leading zero (`not a version`), so a range can't be used until that is fixed. |

| Build | SHA-256 |
|---|---|
| ngdbc 2.30.11 | `38654a00df1ea9616f9f4cea745f1f8a5a923a1c98acbd10ce4962ba4a2c1fb8` |
| ngdbc 2.30.12 | `9367dbb9be1a9aeeb019ed5c0205f300a3430a9cade10877f5f79d15cfe63532` |
| ngdbc 2.31.8 | `22ef2b215829852f944069764e12071ce789117213ab2e4a73c98e1a9f3de419` |
| jcc 12.1.3.0 | `6380b30ba7ce3262c775720066dbd2a3abc14dd0212619068e589866894029c7` |
| jcc 12.1.4.0 | `9864979950be6550d63d4ceb6e3defa159e850f5f70d35c3dc44b4403606c0b3` |
| jcc 12.1.5.0 | `04150111a29370247d162c3f05b8e938bf1314f19a63ad9a5302d88dd478e8e8` |
| terajdbc 20.00.00.62 | `e3264b00355f8e4030f21459e9ef635582b2dd91ddf62e0c5cb0f7fbe6873544` |
| terajdbc 20.00.00.63 | `156f0634c0cbf4020a346ccdbd8cd54891a86e3a766282dfc840b4a55ab70bde` |
| terajdbc 20.00.00.65 | `6621b83b46497a47b41ac3acb4cff07703cffae176e87ddf6274b52ce1798bf2` |

Each SHA-1 matched the one Maven Central publishes. A newer build is refused ("not one the connector accepts") until a connector release adds it.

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

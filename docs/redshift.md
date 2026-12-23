# Amazon Redshift connector (CWBA-642)

For Amazon Redshift provisioned clusters and Redshift Serverless workgroups. The connection signs in with a database user and password. The package includes Amazon's Redshift JDBC driver 2.3.1 (`com.amazon.redshift:redshift-jdbc42`). Its POM names Apache-2.0; the project's LICENSE file and the jar carry BSD-2-Clause. The package also includes Jackson (Apache-2.0). All of these texts are in `licenses/`.

## A connection

| Setting | What |
|---|---|
| Host | The cluster's or workgroup's endpoint, for example `examplecluster.abc123.eu-west-1.redshift.amazonaws.com`. |
| Port | Default 5439. |
| Database | For example `dev`. |
| User, Password | A database user. |
| Use TLS (`ssl`) | On by default. Turn it off only inside a private network. |
| TLS check (`sslmode`) | Leave it empty to check the server's certificate (`verify-ca`). Choose `verify-full` to check its name too. |
| Sign-in timeout | Default 10 seconds. |
| Read timeout | Default 0, which waits as long as a query runs. |
| Application name | Default `Helix`. It shows in `STV_SESSIONS`. |

Helix runs SQL with the PostgreSQL dialect. Kettle uses its own Redshift type, which knows Redshift's SQL. UPSERT goes through Kettle's Insert/Update step, which looks rows up by key and then updates or inserts them. It needs no `ON CONFLICT`, which Redshift doesn't have.

## Not in this version

- **IAM sign-in**, with IAM roles, an identity centre or federated identity providers. These need the AWS SDK modules, which the package doesn't include. Use a database user.
- **Redshift Spectrum** external schemas are listed as Redshift lists them. They have had no tests.

## Tests

There is no local Redshift. PostgreSQL can't stand in for it: the driver starts the session with parameters only Redshift knows, and its catalog SQL fails on PostgreSQL 14, 15 and 16, each for a different reason. The conformance kit (`RedshiftConformanceIT`) therefore runs only against a real Redshift, when `KIT_DB_REDSHIFT=1` and `KIT_DB_HOST`, `KIT_DB_PORT`, `KIT_DB_NAME`, `KIT_DB_USER` and `KIT_DB_PASSWORD` name a Redshift database. CI skips it. CI checks the package itself: the descriptor, the licence texts and the SBOM.

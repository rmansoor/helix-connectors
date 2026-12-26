# Snowflake connector (CWBA-639)

Snowflake's own JDBC driver, `net.snowflake:snowflake-jdbc` 4.4.2 (Apache-2.0), behind a small wrapper
(`HelixSnowflakeDriver`) that keeps a connection away from the machine it runs on.

## A connection

| Setting | What |
|---|---|
| Account host (`host`) | The account's host name, for example `myorg-myaccount.snowflakecomputing.com`. |
| Port | 443. |
| Database, warehouse, schema, role | The session's defaults. An empty warehouse or role uses the user's default. |
| User, password | Password sign-in (`authenticator` `snowflake`). |
| Key pair | `authenticator` `snowflake_jwt` with the private key itself (`private_key_base64`, PEM or Base64) and its passphrase. Both are secrets. |
| Sign-in timeout, network timeout | 30 seconds to sign in; the network timeout is 0 (as long as a query runs). |
| Result format | `JSON` by default. `ARROW` is faster for large results but needs the JVM option `--add-opens=java.base/java.nio=ALL-UNNAMED` on the server and the workers. |

## What the wrapper turns off

On a Helix server or worker, the driver's local-file and browser features would act on that machine:

- `PUT` and `GET` (upload a local file to a stage, download one to disk) are always off: `enablePutGet=false`, whatever the
  connection says.
- Sign-in is a password or a key pair only. `externalbrowser`, Okta, OAuth flows and MFA passcodes are refused.
- Settings that name a local file (`private_key_file`, `client_config_file`, the diagnostics allow-list) are refused: give
  the private key itself instead.
- `insecureMode` and `disableOCSPChecks` (no certificate checks) are refused.
- The host must be a host name: no user part, path or other URL tricks.

The URL's own parameters are checked the same way as the connection's options.

## Package and licences

The driver is one 95 MB shaded jar. Its own code is Apache-2.0, and it carries its dependencies relocated inside it.
`licenses/snowflake-jdbc-THIRD-PARTY.txt` lists them, with versions from Snowflake's thin driver of the same release, and
gives their licence texts and NOTICE files. Two of them are Category B, recorded in `licenses/EXCEPTIONS.md` and taken
under CDDL-1.1: `javax.annotation-api` 1.3.2 and `javax.servlet-api` 3.1.0. The `net.jcip` annotations inside are the
Apache-2.0 re-implementation (`com.github.stephenc.jcip`). The Public Suffix List data that Apache HttpClient carries
(`mozilla/public-suffix-list.txt`) is recorded there too, under MPL-2.0 (Category B).

The jar has native code (Netty's tcnative and epoll for Linux, macOS and Windows), so the descriptor says
`"nativeCode": true`. The server keeps one copy loaded and reuses it.

## Tests

Snowflake has no local edition or emulator, so the conformance kit (`SnowflakeConformanceIT`) runs only against a real
account, when `KIT_DB_SNOWFLAKE=1` and `KIT_DB_*` name it (plus `KIT_DB_WAREHOUSE`). CI checks the package, the licence
records and the wrapper's unit tests. No check against Snowflake itself has run: that needs a paid account.

## A refused sign-in

When Snowflake refuses the sign-in (a wrong or expired token, password or key, or one without access), its driver reports a connection error. The connector reports it as a refused sign-in instead (SQLState 28000), so Test connection says the sign-in failed, not that no database answers (CWBA-1041). The driver's own error stays attached as the cause. A real network failure is still reported as one.

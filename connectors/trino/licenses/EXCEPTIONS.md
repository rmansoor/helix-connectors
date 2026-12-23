# Category B parts in this package

Trino's driver (Apache-2.0) is one shaded jar. One part inside it is under a licence other than Apache-2.0, BSD or MIT.
It is unmodified, in binary form, inside the project's own driver: ASF Category B, which may ship with a record (user
decision 2026-12-22, docs/licences.md). Every other part is listed, with its licence text, in trino-jdbc-THIRD-PARTY.txt.

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| jakarta.annotation-api 3.0.0 (unmodified) | shaded in trino-jdbc-484.jar, relocated to io.trino.jdbc.$internal.jakarta.annotation | EPL-2.0 | GPL-2.0 with Classpath Exception | Category B, binary, inside the project's Apache-2.0 driver (user decision 2026-12-22) |

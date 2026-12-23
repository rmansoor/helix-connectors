# Category B parts in this package

Snowflake's driver (Apache-2.0) is one shaded jar. These parts inside it are under a licence other than Apache-2.0, BSD
or MIT. They are unmodified, in binary form, inside the vendor's own driver: ASF Category B, which may ship with a
record (user decision 2026-12-22, docs/licences.md). Every other part is listed, with its licence text, in
snowflake-jdbc-THIRD-PARTY.txt.

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| javax.annotation-api 1.3.2 (unmodified) | shaded in snowflake-jdbc-4.4.2.jar | CDDL-1.1 | GPL-2.0 with Classpath Exception | Category B, binary, inside the vendor's Apache-2.0 driver (user decision 2026-12-22) |
| javax.servlet-api 3.1.0 (unmodified) | shaded in snowflake-jdbc-4.4.2.jar | CDDL-1.1 | GPL-2.0 with Classpath Exception | Category B, binary, inside the vendor's Apache-2.0 driver (user decision 2026-12-22) |
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified, as Apache HttpClient 4.5.14 ships it) | in snowflake-jdbc-4.4.2.jar, under net/snowflake/client/jdbc/internal/mozilla | MPL-2.0 | none | Category B, unmodified data inside the vendor's Apache-2.0 driver (user decision 2026-12-22); text in MPL-2.0.txt, source https://publicsuffix.org/list/public_suffix_list.dat |

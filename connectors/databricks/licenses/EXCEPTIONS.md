# Licence records for this package

Databricks' driver (Apache-2.0) is one shaded jar. Every part inside it is listed, with its licence text, in
databricks-jdbc-THIRD-PARTY.txt. One file inside it is under an ASF Category B licence:

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified, as Apache HttpClient 4.5.14 ships it) | in databricks-jdbc-3.5.0.jar | MPL-2.0 | none | Category B, unmodified data inside the vendor's Apache-2.0 driver (user decision 2026-12-22); text in MPL-2.0.txt, source https://publicsuffix.org/list/public_suffix_list.dat |

Parts recorded here because their licence isn't Apache-2.0, BSD or MIT:

- **org.json:json 20260814** (unmodified, shaded in databricks-jdbc-3.5.0.jar as com.databricks.internal.json): Public
  Domain (https://github.com/stleary/JSON-java/blob/20260814/LICENSE, text in Public-Domain-org.json.txt). A
  public-domain dedication counts as permissive, like zlib and BSL-1.0 (decision 2026-12-23, CWBA-640).
- **org.locationtech.jts:jts-core 1.20.0** (unmodified, shaded as com.databricks.internal.jts): dual-licensed EDL-1.0 or
  EPL-2.0. Helix takes EDL-1.0 (the BSD-3-Clause licence; text in the THIRD-PARTY file), the permissive option (decision
  2026-12-23: dual-licensed parts ship under their permissive option).

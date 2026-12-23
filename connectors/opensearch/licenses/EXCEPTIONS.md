# Licence records for this package

Every jar in lib/ has its licence text here, named after the jar. OpenSearch's SQL JDBC driver 1.4.0.1 is
Apache-2.0 (https://github.com/opensearch-project/sql-jdbc/blob/1.4.0.1/LICENSE); its NOTICE is
opensearch-sql-jdbc-NOTICE.txt. The AWS SDK it names as a dependency is left out (only AWS SigV4 sign-in uses it,
which the connector refuses). The part below is under an ASF Category B licence.

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified) | in httpclient-4.5.14.jar (Apache HttpClient, Apache-2.0) | MPL-2.0 | none | Category B, unmodified data inside a permissive library (user decision 2026-12-22, CWBA-641); text in MPL-2.0.txt, source https://publicsuffix.org/list/public_suffix_list.dat |

# Licence records for this package

Every jar in lib/ has its licence text here, named after the jar. The parts below are under an ASF Category B licence:
unmodified data files that permissive (Apache-2.0) libraries of Google's open-source BigQuery JDBC driver carry. They
ship under the user's rule of 2026-12-22 (Category B parts inside a permissive driver ship with a record), confirmed for
this driver on 2026-12-23 (CWBA-641).

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified) | in httpclient-4.5.14.jar (Apache HttpClient, Apache-2.0) | MPL-2.0 | none | Category B, unmodified data inside a permissive library (user decision 2026-12-22, CWBA-641); text in MPL-2.0.txt, source https://publicsuffix.org/list/public_suffix_list.dat |
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified) | in httpclient5-5.3.1.jar (Apache HttpClient 5, Apache-2.0) | MPL-2.0 | none | Category B, unmodified data inside a permissive library (user decision 2026-12-22, CWBA-641); text in MPL-2.0.txt |
| Public Suffix List data (okhttp3/internal/publicsuffix/PublicSuffixDatabase.list, unmodified) | in okhttp-jvm-5.5.1.jar (okhttp, Apache-2.0) | MPL-2.0 | none | Category B, unmodified data inside a permissive library (user decision 2026-12-22, CWBA-641); text in MPL-2.0.txt |

Also recorded, not Category B:

- **org.json:json 20260719**: Public Domain, which counts as permissive (decision 2026-12-23, CWBA-640); text in
  json-LICENSE.txt.
- **Native code**: conscrypt-openjdk-uber 2.10.0 (Apache-2.0) and grpc-netty-shaded 1.85.1 (Apache-2.0, netty-tcnative)
  carry native libraries built with BoringSSL (Apache-2.0, with BSD- and ISC-style support code; its licence travels
  inside grpc-netty-shaded as META-INF/license/LICENSE.boringssl.txt). The descriptor says nativeCode true.

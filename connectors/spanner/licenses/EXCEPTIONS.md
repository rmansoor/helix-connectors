# Licence records for this package

Every jar in lib/ has its licence text here, named after the jar.

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| Public Suffix List data (mozilla/public-suffix-list.txt, unmodified) | in httpclient-4.5.14.jar (Apache HttpClient, Apache-2.0) | MPL-2.0 | none | Category B, unmodified data inside a permissive library (user decision 2026-12-22, confirmed for Google's drivers under CWBA-641); text in MPL-2.0.txt, source https://publicsuffix.org/list/public_suffix_list.dat |

Also recorded, not Category B:

- **javax.annotation-api 1.3.2** (CDDL-1.1 or GPL-2.0 with the Classpath Exception), which the driver's POM brings in,
  is left out (`<exclusion>` in pom.xml). Only `@javax.annotation.Generated` in gRPC's generated code uses it, a
  source-only annotation; the conformance kit runs without it.
- **Bouncy Castle** (bcprov-jdk18on 1.85): its POM names the "Bouncy Castle Licence", which is the MIT licence (the
  jar's META-INF/LICENSE.md); the build's licence gate counts it as MIT.
- **Native code**: conscrypt-openjdk-uber 2.10.0 and grpc-netty-shaded 1.85.1 (Apache-2.0) carry native libraries built
  with BoringSSL (Apache-2.0, with BSD- and ISC-style support code; its licence travels inside grpc-netty-shaded as
  META-INF/license/LICENSE.boringssl.txt). The descriptor says nativeCode true.

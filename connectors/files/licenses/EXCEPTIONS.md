# Licence records for this package

Parts recorded here because their licence isn't only Apache-2.0, BSD or MIT:

- **org.locationtech.jts:jts-core 1.20.0** (unmodified, its own jar; parquet-column 1.18 loads it for Parquet's
  geometry types): dual-licensed EDL-1.0 or EPL-2.0. Helix takes EDL-1.0, the BSD-3-Clause licence (text in
  jts-core-LICENSE.txt, from https://github.com/locationtech/jts/blob/1.20.0/LICENSE_EDLv1.txt), the permissive
  option (decision 2026-12-23: dual-licensed parts ship under their permissive option; the reviewer's OK for this
  connector on 2026-12-26, "same as #10"). The build's licence gate reads its POM's "Eclipse Distribution License - v
  1.0" as BSD-3-Clause (connector-parent).
- Inside parquet-jackson 1.18.2 (Apache-2.0, a shaded Jackson 2.22.4): FastDoubleParser and Schubfach, both MIT; their
  texts are in parquet-jackson-FastDoubleParser-LICENSE.txt, parquet-jackson-FastDoubleParser-ThirdParty-LICENSE.txt
  and parquet-jackson-Schubfach-LICENSE.txt, as the jar carries them.
- Inside parquet-format-structures 1.18.2: Apache Thrift 0.25.0, shaded (Apache-2.0); its notices are in
  parquet-format-structures-NOTICE.txt.

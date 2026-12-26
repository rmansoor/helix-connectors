# What the DuckDB extension packages hold, and under which licences (CWBA-790)

Each package `connector-duckdb-extensions-<platform>` (`-linux-amd64`, `-linux-arm64`, `-osx-arm64`, `-windows-amd64`) holds DuckDB's own signed builds of three extensions for DuckDB
2.0.1, pinned by SHA-256 in the duckdb connector's `extensions.json`, and nothing else. The parts below are linked
statically into those files: the libraries the extensions' `vcpkg.json` lists at the pinned commits, and the ones
found in the files themselves. Each part's text is
`<part>-LICENSE.txt` here (and `<part>-NOTICE.txt` when the project has one); the packages carry this folder as
`server/licenses/`.

| Part | Listed by (vcpkg.json) | Seen in the binaries | Licence | Note |
|---|---|---|---|---|
| duckdb | | all three | MIT | the extension API |
| duckdb-httpfs (f71cfdb4) | | httpfs | MIT | |
| duckdb-iceberg (f979b5b2) | | iceberg | MIT | |
| duckdb-avro (4176191c) | | avro | MIT | |
| Apache Avro C | | avro, iceberg | Apache-2.0 | NOTICE kept; its bundled msinttypes (BSD-3-Clause), st.c (public domain) and dirent (MIT) texts are in the same file |
| openssl 3.6.0 | httpfs, iceberg | httpfs | Apache-2.0 | |
| curl 8.21.0 | httpfs, iceberg | httpfs | curl | permissive (reviewer 2026-12-26, docs/licences.md) |
| jansson | iceberg, avro | | MIT | |
| liblzma (xz) | iceberg, avro | | 0BSD | **to confirm:** 0BSD is permissive and OSI-approved, but not on the list by name |
| snappy | iceberg, avro | avro | BSD-3-Clause | |
| zlib 1.3.1 | iceberg, avro | avro | Zlib | permissive, like curl |
| zstd | avro | | BSD-3-Clause | dual BSD-3-Clause or GPL-2.0: Helix takes BSD-3-Clause |
| bzip2 | avro | avro | bzip2-1.0.6 | **to confirm:** BSD-style (altered versions must be marked), not on the list by name |
| roaring (CRoaring) | iceberg | httpfs, iceberg | Apache-2.0 | dual Apache-2.0 or MIT |
| aws-sdk-cpp | iceberg | | Apache-2.0 | NOTICE kept |
| aws-crt-cpp | iceberg (with aws-sdk-cpp) | | Apache-2.0 | NOTICE kept |
| brotli | | httpfs | MIT | |
| re2 | | httpfs, iceberg | BSD-3-Clause | |
| yyjson | | httpfs, iceberg | MIT | |

"Seen in the binaries" means version strings or symbol names in the files (`strings`); the builds are stripped, so a
blank cell doesn't prove a part is absent. A part either column names gets its text.

`ExtensionPackagesTest` fails when a package lacks one of these texts, or holds a file that isn't pinned.

Upgrading DuckDB or an extension: read the new `vcpkg.json` of each extension at its commit, update this table and the
texts, then the pins (`scripts/fetch-duckdb-extensions.py`).

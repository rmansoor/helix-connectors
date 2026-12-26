# Which drivers may ship, and how the build enforces it

The user's decisions of 2026-12-22. The table of every driver, with its exact version, licence source and call, is
on Confluence: "Connector drivers: licences and what ships" (HELIX space).

## The rule

1. **Ship** a driver when it and every jar it needs at run time are under Apache-2.0, BSD-2-Clause, BSD-3-Clause, MIT
   or Public Domain.
2. **Ship, with a record**, when a vendor's own Apache-2.0 driver bundles **unmodified** third-party parts under EPL,
   MPL, CDDL or CC-BY. These are the Apache Software Foundation's "Category B" licences, allowed in binary form
   (https://www.apache.org/legal/resolved.html). For each such part:
   - its licence text goes in `licenses/<LICENCE-ID>.txt`, and its notices in the connector's NOTICE file;
   - it gets a row in `licenses/EXCEPTIONS.md`;
   - when the part is dual-licensed (for example "CDDL-1.1 or GPL-2.0 with the Classpath Exception"), the row records
     that Helix takes the non-GPL option.
3. **Customer-installed** for GPL, LGPL and vendor-licensed drivers (MySQL Connector/J, MariaDB Connector/J,
   SingleStore, Oracle, SAP HANA, DB2, Teradata, Exasol, Elasticsearch, Jaybird, jTDS). The connector ships without
   them (`"driver": {"source": "customer"}`), and the administrator installs the driver (CWBA-772). No such jar is ever
   committed, built into a package or downloaded by the server. The package may carry the connector's own code (a
   driver wrapper, Apache-2.0) as `lib/helix-<module>-connector.jar`, and no other jar (Exasol, CWBA-647).
4. **Ask** (don't ship, until the user decides) when a part is GPL-only (even with the Classpath Exception), or the
   licence isn't OSI-approved, or it is unclear: Presto (JOL), Athena (AWS IP License), Vertica (Vertica Client
   License), Pinot, H2 and MonetDB. Until then, Vertica's connector is customer-installed (CWBA-647).

## The checks

| Check | Where | Fails when |
|---|---|---|
| Licence gate | `license-maven-plugin` in `connector-parent` (prepare-package) | a runtime dependency's licence isn't in `licence.allowed`, plus the module's `licence.extra` |
| Category-B record | `scripts/check-licences.py` | `licence.extra` names a licence that isn't Category B, or that `EXCEPTIONS.md` doesn't record; or `EXCEPTIONS.md` names a licence that isn't Category B, or whose text is missing |
| Licence texts | `scripts/check-licences.py` | a jar in `lib/` has no `<artifact>-LICENSE*` in `licenses/` |
| Never-bundled drivers | `scripts/check-licences.py` | a jar in `lib/` is a known GPL, LGPL or vendor driver |
| No jars committed | `build.yml` job `repository` | `git ls-files` lists a `.jar`, `.zip` or `.hpk` |

### Filling `licenses/`

After `mvn -pl connectors/<id> -am package -DskipTests`, `scripts/collect-licences.py connectors/<id>` writes
`<artifact>-LICENSE.txt` (and `<artifact>-NOTICE.txt` when the jar has a NOTICE) for each jar in `target/connector-lib`:
the text inside the jar, else the one in its sources jar on Maven Central, else, for an Apache-2.0 jar, the Apache-2.0
text. It lists BSD and MIT jars that carry no text: add those by hand from the project's repository, with the authors'
copyright line. Read what it wrote before committing.

A module with code of its own (`src/main/java`, such as a driver wrapper) gets it as `lib/helix-<module>-connector.jar`,
under this repository's Apache-2.0 licence and listed in the SBOM.

### `licenses/EXCEPTIONS.md` format

```
| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| jakarta.annotation-api (unmodified) | shaded in trino-jdbc-484.jar | EPL-2.0 | GPL-2.0 with Classpath Exception | Category B, binary, inside the vendor's Apache-2.0 driver (user decision 2026-12-22) |
```

A part that is a jar of its own in `lib/` (not shaded) also needs `licence.extra` in the module's pom, for example
`<licence.extra>|CDDL-1.1</licence.extra>`, so the Maven gate lets it through.

## Permissive by name: zlib, BSL-1.0, curl, 0BSD, bzip2-1.0.6

Besides rule 1's licences, these count as permissive (user 2026-12-22; reviewer 2026-12-26 for the last three). Their texts ship with the part.

| Licence | First part | Decided |
|---|---|---|
| Zlib | DuckDB's pdqsort and concurrentqueue | 2026-12-22 |
| BSL-1.0 | DuckDB's ska_sort | 2026-12-22 |
| curl (MIT-style, OSI-approved) | curl 8.21.0 in DuckDB's httpfs and iceberg extensions | 2026-12-26 (CWBA-790) |
| 0BSD | liblzma (xz) in DuckDB's iceberg and avro extensions | 2026-12-26 (CWBA-790) |
| bzip2-1.0.6 (BSD-style) | bzip2 in DuckDB's avro extension | 2026-12-26 (CWBA-790) |

The parts of the optional DuckDB extension packages and their licences are listed in
`extensions/duckdb/licenses/README.md`.

These aren't in the Maven gate's `licence.allowed`: no bundled jar has needed them yet. A jar under one of them would
add it there, citing this table.

# Files in cloud storage connector (CWBA-652)

A native connector that shows folders of files as tables. Every file matching a table's pattern in its folder is part
of the table. The formats are CSV, JSON lines, Parquet and Avro. The files are those of **one of the server's VFS
connections** (Amazon S3, Azure Data Lake Storage, Google Cloud Storage; Administration > Data storage). The storage
and its credentials stay in the VFS connection: this connector holds no cloud client and no credential.

It works for datasets, previews, models, reports and dashboards, and in pipelines through **Connector input** and
**Connector output**, on the Helix server. On Tray and Carte workers a files connection isn't available in Helix 1.1
(CWBA-1059).

## A connection

| Setting | What |
|---|---|
| VFS connection | The VFS connection whose files these are. Its sharing applies to the person who runs the read or write (a schedule's owner for a scheduled run): reading needs Read, writing needs Write. Saving the connection needs access to it. |
| Tables | The tables, as JSON (below). |
| Files per table | Default 1000. A table with more files is refused. |
| File size limit | Default 1024 MB. |
| Temporary copies per read | Default 4096 MB. Parquet files are copied to a temporary folder of the server to be read. |
| Uncompressed size per file | Default 8192 MB, for Parquet and Avro. |
| Uncompressed size per page | Default 256 MB: one Parquet page or Avro block. |

The connector gets the files through the server (`ConnectorFiles`, helix-plugin-core 0.2.0), bound to that one VFS
connection and to that person. It can't name another connection. Paths are relative to the VFS connection's root.
`..`, `.`, empty segments, backslashes, control characters and drive letters are refused, by the server and by the
connector.

## Tables

```json
[
  { "name": "orders", "folder": "sales/orders", "format": "parquet" },
  { "name": "events", "folder": "logs", "format": "json", "glob": "events-*.jsonl" },
  { "name": "prices", "folder": "in", "format": "csv", "csv": { "delimiter": ";", "header": true, "encoding": "UTF-8" },
    "columns": [ { "name": "sku" }, { "name": "price", "type": "decimal", "precision": 12, "scale": 2 } ] },
  { "name": "out", "folder": "out", "format": "avro", "compression": "zstandard",
    "columns": [ { "name": "id", "type": "integer" }, { "name": "at", "type": "timestamp-tz" } ] }
]
```

| Field | What |
|---|---|
| `name` | The table's name. |
| `folder` | In the VFS connection; `""` is its root. Only files directly in it are read, not subfolders. |
| `format` | `csv`, `json` (JSON lines: one object per line), `parquet` or `avro`. |
| `glob` | A file name pattern with `*` and `?`. The default depends on the format: `*.csv`, `*.json*`, `*.parquet` or `*.avro`. |
| `columns` | Optional, each with a `name` and a `type` (`string` by default; `integer`, `decimal`, `double`, `boolean`, `date`, `timestamp`, `timestamp-tz`, `binary` or `json`). A decimal can have `precision` and `scale`. Without columns, they come from the first file: from the schema for Parquet and Avro, from the header for CSV (as text), and learned from the first 1000 rows for JSON. A table that is written to, or that may have no files, needs its columns. |
| `csv` | `delimiter` (one character; `tab` for a tab), `header` (default true), `encoding` (default UTF-8). |
| `compression` | For writes. Parquet: `SNAPPY` (default), `ZSTD`, `GZIP`, `LZ4_RAW` or `NONE`. Avro: `SNAPPY` (default), `ZSTANDARD`, `DEFLATE` or `NONE`. |

Every file of a table must have the same columns. A column a file doesn't have is read as empty. Projection, filters
and limits are applied by the connector, and a limit stops before the next file.

## Types

- **CSV:**
  - values are text, typed by the table's `columns`;
  - dates and times are ISO 8601, binary is base64, and an empty value is null (so CSV can't tell an empty text from
    null);
  - quotes, delimiters and line breaks inside values follow RFC 4180, and a byte-order mark is skipped.
- **JSON lines:**
  - nested objects become `a.b` columns, lists become JSON text;
  - when columns are learned, numbers with a fraction are `decimal` and dates stay text, so give `columns` to read
    dates as dates.
- **Parquet:**
  - only top-level columns are read; a nested or repeated column is refused;
  - logical types map to portable types: DATE, DECIMAL, TIMESTAMP (a UTC one is `timestamp-tz`), STRING, ENUM, UUID,
    JSON, and INT96 as a timestamp;
  - writes use INT64, DOUBLE, BOOLEAN, binary STRING or JSON, INT32 DATE, INT64 TIMESTAMP(MICROS), and
    fixed_len_byte_array(16) DECIMAL;
  - a decimal without a precision is written as DECIMAL(38,9), and one that doesn't fit without rounding is refused;
  - a timestamp with a zone is stored as UTC, so the offset isn't kept.
- **Avro:**
  - record fields are the columns; nested records, arrays and maps are JSON text;
  - logical types `date`, `decimal`, `timestamp-*` (with a zone, as UTC) and `local-timestamp-*` (without one) are
    read;
  - writes use these types; column names must be Avro names (letters, digits and `_`).

## Writes

- **Append** writes one new file into the table's folder, named `part-<time>-<uuid>.<ext>`.
- **Replace** writes the new file first, then deletes the table's other files (those matching its pattern). If the
  write fails, nothing is deleted. A replace with no rows deletes the files and writes none.
- **Upsert** isn't offered: files have no keys.

## Safety

- **Decompression limits:** each Parquet page and Avro block is checked against the page limit **before** it is
  uncompressed, and each file against the uncompressed size limit.
- **Temporary copies:** they go in a temporary folder of the session's own (`helix-files-…`, readable only by the
  server's account where the file system allows), never under a path from the user. A copy is deleted as soon as its
  file is read, and when a read fails. The folder goes when the session closes. A read's copies have a total size
  limit.
- **Limits:** CSV values (16 million characters), JSON lines (the same) and JSON nesting (64 levels) are capped.
- **Messages** name files and columns, never values, and never the storage's own messages.

## No Hadoop, no native code

parquet-java runs here without any Hadoop jar and without JNI:
- **Codecs:** `ParquetCodecs` gives Parquet its codecs in pure Java. Snappy, Zstd and LZ4_RAW come from aircompressor,
  and GZIP from the JDK. BROTLI and LZO are refused. snappy-java and zstd-jni are left out, because their native code
  would keep the connector from unloading.
- **Read options:** `org.apache.parquet.HelixReadOptions` builds the read options without their builder, whose
  constructor makes a Hadoop codec factory first.
- **Avro:** its `snappy`, `zstandard` and `deflate` codecs are replaced with capped pure-Java ones. `xz` and `bzip2`
  are refused.
- **Tests:** `NoHadoopTest` writes and reads Parquet and Avro in a class loader with no Hadoop jar. That loader
  refuses every `org.apache.hadoop` class, and the test fails if any was asked for. `hadoop-client-api` is a
  compile-time dependency only (`provided`): parquet-hadoop's builders name Hadoop types in their overloads.

### Upgrading parquet-java

1. `HelixReadOptionsTest` pins the package-private `ParquetReadOptions` constructor that `HelixReadOptions` calls. If
   it fails, look at the new constructor's parameters (the nine flags stay off; the codec factory is ours) and adjust
   `HelixReadOptions`.
2. `NoHadoopTest` must still pass. If a new release touches Hadoop in a path we use, report the jar list again before
   adding anything.
3. Check that no dependency with native code (snappy-java, zstd-jni, brotli) or Hadoop comes back into `lib/`. The
   exclusions are in the module's POM.
4. Check jts-core's version and licence (EDL-1.0 taken, `licenses/EXCEPTIONS.md`), and the shaded Jackson and Thrift
   versions in parquet-jackson and parquet-format-structures.

## Licences

Bundled, all Apache-2.0 unless stated:
- parquet-hadoop, parquet-column, parquet-encoding, parquet-common, parquet-format-structures (shading Thrift) and
  parquet-jackson (shading Jackson, with FastDoubleParser and Schubfach, both MIT);
- aircompressor;
- Avro, commons-compress, commons-codec, commons-io and commons-lang3;
- Jackson;
- slf4j-api (MIT);
- jts-core (EDL-1.0 taken over EPL-2.0, recorded in `licenses/EXCEPTIONS.md`).

## Tests

- `FilesConnectorTest`:
  - every type round-trips in CSV, JSON, Parquet (SNAPPY, ZSTD, GZIP, LZ4_RAW, NONE) and Avro (SNAPPY, ZSTANDARD,
    DEFLATE, NONE);
  - columns come from Parquet and Avro schemas;
  - replace deletes only after a good write, and upsert is refused;
  - page and file decompression limits;
  - temporary copies, and the copy limit;
  - CSV quoting, delimiters and a byte-order mark;
  - settings and paths are checked;
  - Avro names, and decimals that would round.
- `NoHadoopTest` and `HelixReadOptionsTest`, as above.
- `FilesConformanceIT`: the conformance kit against a test folder (the kit's `LocalFiles`, which uses the server's path
  rules), with kit_types as a Parquet file and kit_write appended and replaced. S3, ADLS and GCS themselves are covered
  by the VFS connections' own tests (helix-cloud-storage) and by data-access's host tests.

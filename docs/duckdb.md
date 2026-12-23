# DuckDB connector (CWBA-644)

DuckDB runs **inside** the program that opens the connection: the Helix server, a Tray or Carte worker, or the PDI
designer. It has no server or password. Its SQL could read and write any file, fetch URLs and install extensions,
so the connector (`HelixDuckDBDriver`) keeps every connection inside one folder.

## The DuckDB folder

The administrator sets it, as a full path to an existing folder, in one of two ways:

- the environment variable `HELIX_DUCKDB_ROOT`, for example in `tomcat/bin/setenv.sh`;
- the system property `-Dhelix.duckdb.root=...`.

Without it, no DuckDB connection opens ("no DuckDB folder is set"). Set it the same way on workers and in the
designer.

## A connection

| Setting | What |
|---|---|
| Database file (`file`) | A path inside the folder, for example `sales/sales.duckdb`. The file is made when it isn't there. Refused: full paths, `..`, `~`, `:` (so no `md:`, `s3:`, `:memory:`), `?` and `;`, and links that lead outside the folder. |
| Files folder (`files`) | Optional. A folder inside the DuckDB folder whose Parquet, CSV and JSON files the connection's SQL may read and write, for example `SELECT * FROM read_parquet('<folder>/sales/files/*.parquet')`. |
| Access | `automatic`, or `read_only`. |
| Memory limit | Default `1GB`. DuckDB's memory is outside Java's heap, so keep it well below the machine's free memory. Larger queries spill to `<file>.tmp` next to the database. |
| Threads | Default 4, at most 256. |

## What a connection can't do

These are set when the connection opens, and locked (`lock_configuration`), so SQL can't change them:

- **Files and URLs:** no other file, and no URL (`enable_external_access=false`, with `allowed_directories` set to the files folder only). `ATTACH` and `COPY` to anywhere else are refused.
- **Extensions:** no installing or loading, so no network. The Parquet, JSON and ICU support built into the driver works.
- **Settings:** no `SET` of any setting, including memory and threads. The time zone is the JVM's.

## Good to know

- **One writer per file.** A DuckDB file can be open for writing by one process at a time. The server and a worker on the same machine can't both write the same file; give each its own file, or use `read_only`.
- **Two connections to one file** must use the same settings: DuckDB shares one database between them and refuses a second set of settings.
- **Native code.** The driver carries DuckDB's native library for Linux (x86-64, arm64), macOS (arm64) and Windows (x86-64). The descriptor says `"nativeCode": true`: the library can't be unloaded, so the server keeps one copy and reuses it when the connector loads again. A new version of the connector loads alongside, and the old copy goes at the next restart.
- **Row limits.** DuckDB's driver ignores `setMaxRows`, so the connector enforces it, because Helix's previews and samples rely on it.
- **Iceberg, Delta and S3** need DuckDB extensions, which this connector doesn't load. They come in a follow-up story.

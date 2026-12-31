# SQLite connector (CWBA-1005)

SQLite runs **inside** the program that opens the connection: the Helix server, a Tray or Carte worker, or the PDI
designer. It has no server or password. Its SQL could open or create other database files and load native code, so
the connector (`HelixSqliteDriver`) keeps every connection inside one folder.

This connector lets `sqlite-jdbc` leave the server's `WEB-INF/lib` (CWBA-631). Until a release of this connector is
out, the server keeps its old copy.

## The SQLite folder

On a Helix server it works with no setting (CWBA-1342): the connector uses `pentaho-solutions/system/connector-sqlite-data`,
made owner-only on the first connection. The package declares it as its data folder, so upgrades keep the database
files, and removing the connector keeps them too unless "Remove data too" is chosen. The connector knows it is on a
server from its own jar's place, `pentaho-solutions/system/connector-sqlite/connectors/sqlite/lib/`, next to
`pentaho.xml`. A `connector-sqlite-data` that is a link leading outside `pentaho-solutions/system` is refused.

An administrator can choose another folder, as a full path to an existing folder, in one of three ways. The connector
looks in this order, and the first one set wins:

1. the system property `-Dhelix.sqlite.root=...`;
2. the environment variable `HELIX_SQLITE_ROOT`, for example in `tomcat/bin/setenv.sh`;
3. Administration › Connections and models › Connector data folders (CWBA-1371). This needs no restart: the folder is
   read each time a connection opens, so connections already open keep their files and new ones use the new folder.
   Administration shows the folder in use and where it comes from, and says when 1 or 2 wins over it;
4. otherwise the default above.

Changing the folder doesn't move files. Connections whose files stay in the old folder fail until the files are moved
or the folder is changed back.

A Tray or Carte worker and the PDI designer have no server folder, so there one of the two must be set ("no SQLite
folder is set"). A connection a worker may use names a file such as `sales/sales.db`, inside the worker's folder.

## A connection

| Setting | What |
|---|---|
| Database file (`file`) | A path inside the folder, for example `sales/sales.db`. The file and its folders are made when they aren't there. Refused: full paths, `..`, `~`, `:` (so no `:memory:` or `file:` URIs), `?` and `;`. |
| Access | `automatic` (read and write), or `read_only`, which opens an existing file and never writes it. |
| Wait for a locked file | Default 5000 ms, at most 600000. How long a statement waits while another program writes the file. |

## What a connection can't do

- **Leave the folder through links.** The file, its folder and its `-journal`, `-wal` and `-shm` files may not be links
  that lead outside the folder. SQLite writes the journal files next to the database.
- **A refused database file path** (a full path, `..`, `~`, a link leading out) fails with SQLState `HXP01`, not
  `08001`, so Helix's **Test connection** says the file must be inside the SQLite folder (CWBA-1407).
- **Open other database files.** `ATTACH`, and `VACUUM INTO`, which attaches its target, are refused: the attached-databases
  limit is 0, and no SQL or PRAGMA can raise it.
- **Load native code.** `load_extension()` is off.
- **Use other driver settings.** Only the settings above reach the driver. A user or password from a form is dropped.

## Types

SQLite stores each value in one of five storage classes, whatever the column was declared as. sqlite-jdbc reports
those, so a DATE column would look like text. The connector reads a column's type from its declared type name instead,
the way SQLite's own type affinity does:
- `BOOLEAN` is boolean;
- `DATE`, `DATETIME`, `TIMESTAMP` and `TIME` are dates and times;
- `DECIMAL` and `NUMERIC` are decimals;
- `INT…` is a whole number;
- `CHAR`, `CLOB` and `TEXT` are text;
- `BLOB`, or no type, is binary;
- `REAL`, `FLOA…` and `DOUB…` are doubles.

Dates and times are written as ISO text (`2026-12-22`, `2026-12-22 10:15:30.000`), which other SQLite programs read
too. They are read from that text (with a `T` or a space, with or without fractions or a zone), or from milliseconds
since 1970 when another program stored those. A timestamp with a zone is written as its UTC time.

## Good to know

- **Usable by workers is off for a new connection** (CWBA-1369): a worker opens the file on its own disk, not the
  server's. An administrator can turn it on where workers share the folder.

- **One writer at a time.** SQLite locks the whole file while it writes. Others wait up to the "wait for a locked file"
  time, then fail with "database is locked".
- **Native code.** The driver carries SQLite's native library for Linux (x86-64, arm64, and others), Linux with musl,
  macOS (arm64, x86-64), Windows and FreeBSD. The descriptor says `"nativeCode": true`: the server keeps one copy and
  reuses it when the connector loads again.
- **Licences:**
  - sqlite-jdbc is Apache-2.0, with code from the original SQLiteJDBC under a BSD licence. Both texts are in
    `licenses/sqlite-jdbc-LICENSE.txt`.
  - SQLite itself is public domain (`licenses/sqlite-NOTICE.txt`).

## Tests

The conformance kit runs in process: no database container (`ci.json`: `"db": "none"`, `src/test/in-process-kit`). It
passes, with the signature check skipped and the three host and password checks skipped, as for DuckDB.
`HelixSqliteDriverTest` checks the following against real SQLite:
- paths outside the folder;
- links for the folder, the file and its journal;
- `ATTACH`, `VACUUM INTO` and `load_extension`;
- read only, and other settings.

`DefaultFolderTest` checks the server's default folder (CWBA-1342) in a server layout made for the test: it is made
owner-only, an existing one is kept as it is, the two settings win over it, a link leading outside is refused, and a
worker or the designer still needs a setting.

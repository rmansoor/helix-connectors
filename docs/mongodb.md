# MongoDB connector (CWBA-649)

A native connector: it implements Helix's connector SPI on the MongoDB Java driver
(`org.mongodb:mongodb-driver-sync` 5.17.0, Apache-2.0). A connection lists databases, a database's collections and
views are its tables, and nested fields are columns. It works for datasets, previews and write-through, and in
pipelines through the **Connector input** and **Connector output** steps (helix-connectors-kettle, CWBA-624; see
pentaho-platform `docs/connector-connections-in-pipelines.md`). As a native connector it isn't a Kettle database type,
so it doesn't appear in Table input or Table output.

## A connection

| Setting | What |
|---|---|
| Hosts (`host`) | One host, or several replica set members separated by commas (`host` or `host:port`). With the DNS seed list on, the cluster's name, for example `cluster0.abcde.mongodb.net`. |
| Port (`port`) | For hosts given without a port; 27017. |
| Database (`database`) | Optional. Only this database; empty lists every database the user may read (not admin, local or config). |
| User, Password (`user`, `password`, secret) | SCRAM sign-in. The driver uses SCRAM-SHA-256 or SCRAM-SHA-1, whichever the server offers for the user. Empty user: no sign-in. |
| Authentication database (`authSource`) | The database the user is defined in; `admin` by default. |
| DNS seed list (`srv`) | On for MongoDB Atlas and other `mongodb+srv://` addresses: the hosts come from DNS. Turns TLS on. |
| TLS (`tls`) | On by default. Off only for a server without TLS on a network you trust. The server's certificate is checked against the JVM's trust store, and the host name must match. |
| Replica set (`replicaSet`) | Optional. The replica set's name. |
| Read from (`readPreference`) | primary (default), primaryPreferred, secondary, secondaryPreferred or nearest. Writes always go to the primary. |
| Documents sampled for columns (`sampleSize`) | 1000 by default. See "Columns" below. |

A connection is built from these settings, never from a `mongodb://` connection string. A connection string could
pick a sign-in that uses the Helix server's own cloud identity or environment (MONGODB-AWS, MONGODB-OIDC), switch
certificate checks off (`tlsInsecure`), or name classes to load. None of that is offered. X.509 and Kerberos sign-in
are a follow-up.

Before the driver starts, the connector checks that a host takes TCP connections, so a wrong host or port fails at
once ("Nothing answers on …") instead of after the driver's 30-second server selection.

## Columns

- **From a `$jsonSchema` validator:** when the collection has one with `properties`, its columns come from there, in
  the validator's order. `bsonType` int and long → integer; double → double; decimal → decimal; string → text;
  objectId → text; bool → boolean; date → timestamp-tz; binData → binary; array → JSON; object with properties →
  one column per property. A schema without `_id` gets an `_id` column first.
- **From a sample:** otherwise, from the first `sampleSize` documents, in the order fields first appear.
- **Nested documents** become one column per field, named by its dotted path (`address.city`), up to five levels;
  deeper ones are JSON.
- **Arrays** are JSON text (relaxed Extended JSON).
- **Mixed fields:** a field that holds different kinds of values in the sample (say, numbers and strings) is text.
  Int32, Int64 and Double together are double; with Decimal128, decimal. A field that is sometimes a document and
  sometimes not is JSON.
- **Other types:** ObjectId and UUID are text (hex, and the usual UUID form). Date is timestamp-tz in UTC. Other BSON
  types are text.
- **Fields that can't be columns:** field names with a dot or starting with `$` are left out.
- **A value outside the sample:** a document whose value can't be read as its column's type (for example text in a
  column the sample found to be integer) fails the read with a DATA error naming the field. Raise `sampleSize` or add
  a `$jsonSchema` validator. Whole doubles and decimals do read as integers.

## Reads and writes

- **Reads** are `find`s. Columns are projected. Filters are pushed down where MongoDB compares as Helix does:
  equality and IN on every scalar column, ranges on numbers, dates and booleans, and IS NULL / IS NOT NULL. Every
  filter also runs in the connector, so the rows are the same either way. The row limit is pushed down. Each call has
  the connection's timeout as its `maxTimeMS`.
- **Writes** insert documents in batches of 1,000. Dotted columns become nested documents; null values are left out
  of the document. Values follow the column's MongoDB type: an integer column declared `int` gets Int32, text in an
  ObjectId or UUID column is stored as one, and a JSON column's text is parsed. Writing to a collection with no
  documents and no validator takes any columns.
  The collection must exist: writing to one that doesn't fails with "There is no collection" (CWBA-1443, live check of
  2026-12-31). Create it first, for example with `db.createCollection("orders")`.
- **REPLACE** deletes every document, then inserts. It isn't atomic, so the descriptor doesn't list `transactions`.
- **UPSERT** updates or inserts one document per row, matched on the key columns: `$set` for the row's values,
  `$unset` for its nulls.
- **Errors** name what went wrong without document values: a duplicate key message drops the key's value.

## Unloading

The driver keeps one buffer pool for the whole JVM, with a thread that trims it every minute. The connector stops that
thread when it unloads (`MongoConnector.close()`, called by the server's connector registry from helix-plugin-core
#43 on), so the connector's class loader can go.

## Licences

The driver's four jars (`mongodb-driver-sync`, `mongodb-driver-core`, `bson`, `bson-record-codec`) are
Apache-2.0. The driver's own third-party list is `licenses/mongodb-driver-THIRD-PARTY-NOTICES.txt`. One part is
Category B and recorded in `licenses/EXCEPTIONS.md`: three concurrency annotations from Java Concurrency in Practice
(CC-BY-2.5). The TLS channel code inside the driver is MIT. No native code: the optional compression libraries
(snappy, zstd) are left out.

## Tests

`scripts/kit-db.sh mongodb start` runs MongoDB 8.2 in Docker with a root user. 8.0 doesn't start on Linux kernels
6.19 to 7.0.13 (SERVER-121912), which some Docker Desktop versions run. The MongoDB server is used only as a test
container, not shipped. The conformance kit reads `kit_types` (no validator, so its columns come from sampling) and
writes `kit_write` (a `$jsonSchema` validator).

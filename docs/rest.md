# REST API connector (CWBA-653)

A native connector that shows a REST API's resources as tables. It reads JSON pages, follows the API's paging, can
import its tables from an OpenAPI 3 document, and writes rows with POST. Where a resource defines them, it also
replaces (DELETE, then POST) and upserts (PUT to the row's key). It has no driver. The only library it brings is
Jackson 2.18.13 (Apache-2.0), the version connector-opensearch and connector-pinot use.

It works for datasets, previews, models, reports and dashboards, and in pipelines through the **Connector input** and
**Connector output** steps (helix-connectors-kettle, CWBA-624; see pentaho-platform
`docs/connector-connections-in-pipelines.md`). As a native connector it isn't a Kettle database type, so it doesn't
appear in Table input.

In Helix 1.1 it lives next to the datasets' **API connections** (data-access, CWBA-77). Moving saved API connections to
this connector is CWBA-1055.

## A connection

| Setting | What |
|---|---|
| Base URL | `http` or `https`, a host, an optional port and path, such as `https://api.example.com/v1`. No user, query or fragment. |
| Resources | The tables, as JSON (below). |
| OpenAPI document | Optional: a path under the base URL (such as `openapi.json`), or the document itself. OpenAPI 3.0 or 3.1, JSON only. |
| User and password | HTTP basic. |
| Bearer token | Sent as `Authorization: Bearer …`. |
| API key | With **API key header** (such as `X-API-Key`), or **API key query parameter** (such as `api_key`) for APIs that only take it in the URL. Prefer the header. |
| Answer limit | Default 64 MB, 1 to 1024. One page, or the OpenAPI document, larger than that is refused before it is read. The OpenAPI document is also capped at 16 MB. |
| Pages per read | Default 1000. A read with more pages stops with an error. |
| Rows per read | Default 1,000,000. A read with more rows stops with an error. |

Only one sign-in can be set. Any sign-in is sent only over `https`, except to this computer (`localhost`). If the
server's JDK HTTP client logs headers or requests (`jdk.httpclient.HttpClient.log` with `headers`, `requests` or
`all`), the connection refuses to send it.

## Where calls go

These are the rules of the datasets' API connections, and stricter:
- **Only under the base URL.** Every call goes to the base URL's scheme, host and port, and to a path under its path.
  That covers resource paths, the OpenAPI document's path, write paths, and the next-page links an API gives. A link
  to another host, another port, `http` instead of `https`, or a path above the base URL is refused, and the read
  stops.
- **Paths are plain.** A resource path is relative to the base URL, and a leading `/` is relative too. `.` and `..`
  segments, encoded slashes and backslashes, `?`, `#` and control characters are refused. Query parameters go in
  `query`. Values (query values, filter values, upsert keys) are percent-encoded and never become part of a host.
- **No redirects.** A 3xx answer fails with "a redirect isn't followed".
- **The OpenAPI document's `servers` are ignored.** Its paths are taken under the base URL.
- **Nothing secret in messages.** Errors name the method, host, port and path, never the query (an API key may be in
  it) or the answer's body. HTTP header loggers are kept at INFO.

## Resources

`resources` is a JSON list. Each resource is one table:

```json
[
  {
    "name": "orders",
    "path": "orders",
    "query": { "status": "open" },
    "rows": "$.data",
    "paging": { "type": "page", "param": "page", "sizeParam": "per_page", "size": 100 },
    "filterParams": { "customer": "customer_id" },
    "columns": [
      { "name": "id", "type": "integer" },
      { "name": "total", "type": "decimal" },
      { "name": "placed", "type": "timestamp-tz" },
      { "name": "customer.name", "type": "string" }
    ],
    "write": { "path": "orders", "batch": 1, "replace": "orders", "upsert": "orders/{key}" }
  }
]
```

| Field | What |
|---|---|
| `name` | The table's name, unique in the connection. |
| `path` | Under the base URL. |
| `query` | Fixed query parameters. |
| `rows` | Where the rows are in an answer, as a small JSON path: `$`, then `.name` or `[index]` steps, such as `$.data.items`. No wildcards, filters or scripts. The default is `$` (the answer is the list). An object there is one row, and a list of plain values gives a column `value`. |
| `paging` | How pages follow each other (below). The default is none: one call. |
| `columns` | Optional. Each column has a `name` and a `type`: `string` (default), `integer`, `decimal`, `double`, `boolean`, `date`, `timestamp`, `timestamp-tz`, `binary` or `json`. A dotted name such as `customer.name` is a field of a nested object. Without columns, they are learned from the first page (up to 1000 rows). |
| `filterParams` | A column's query parameter. An `=` filter on that column is sent to the API too, and the rows are still filtered here. |
| `write` | Optional. Without it, the resource can't be written. |

### Paging

| `type` | Settings | When it stops |
|---|---|---|
| `page` | `param` (the page number), `size`, `sizeParam` (optional), `start` (default 1) | A page with fewer than `size` rows |
| `offset` | `param` (the offset), `size`, `sizeParam` (optional), `start` (default 0) | A page with fewer than `size` rows |
| `cursor` | `param` (where the cursor goes), `next` (the JSON path to the next cursor), `sizeParam` and `size` (optional) | No cursor, an empty page, or a cursor seen before (an error) |
| `link` | `next` (optional: the JSON path to the next page's URL; without it, the `Link: <…>; rel="next"` header) | No next link, an empty page, or a link seen before (an error) |

With `page` and `offset`, set `sizeParam` when the API has one, so the page size the connector counts is the one the
API uses. A read follows pages only as rows are asked for, so a limit also stops the calls.

### Types

A value is read as its column's type: numbers as numbers (or text holding one), dates and times as ISO 8601 text, and
binary as base64 text. Decimals keep every digit. A value that doesn't fit fails the read with "a value of the column …
isn't …", without the value. A learned column takes JSON's own type: whole numbers are `integer`, numbers with a
fraction are `decimal`, `true` and `false` are `boolean`, and lists and empty objects are `json`. A column with values
of different types, or only nulls, is `string`. Learned dates stay text: give `columns` to read them as dates.

## Writes

| Mode | What is sent |
|---|---|
| Append | `POST` to `write.path` (default: the resource's path): one JSON object per request, or lists of `batch` objects (up to 10,000). |
| Replace | Only when `write.replace` is set. First the resource is read (its first page must answer with rows at `rows`), then `DELETE` goes to `write.replace`, then the rows are appended. **This deletes data in the remote API.** If the first read fails or finds no rows list, nothing is deleted. |
| Upsert | Only when `write.upsert` is set, such as `orders/{key}`: one `PUT` per row, to that path with the row's key as the `{key}` segment (encoded as one segment; an empty, `.` or `..` key is refused). One key column. |

A mode the resource doesn't define is refused with "can't be replaced" or "can't be upserted" (`UNSUPPORTED`). Rows are
written as JSON objects: dotted column names become nested objects, dates and times are ISO 8601 text, binary is
base64, decimals are JSON numbers, and a `json` column is embedded as JSON. A failed call stops the write, and the
message says which row it stopped at. Rows written before it stay written: an API has no transaction to roll back.

## OpenAPI import

With an OpenAPI document, each `GET` of a path without path parameters whose `200` JSON answer is a list, or an
object with exactly one list property (such as `{"data": [...], "total": 3}`), becomes a table. Its name is the
operation's `operationId`, or the path with `_` for slashes. Its columns come from the item schema:
- `integer` is integer;
- `number` is decimal, or double with `format: double` or `float`;
- `boolean` is boolean;
- `string` is text, or date, timestamp with zone or binary with `format: date`, `date-time` or `byte`;
- objects and lists are JSON.

Only local `$ref`s (`#/components/...`) are followed. OpenAPI doesn't describe paging, so an imported table reads one
page. To page it, or to write it, give a resource of the same name in `resources`: it wins over the imported one.
Swagger 2.0 and YAML documents aren't read.

## Tests

- `RestUrlsTest`: the URL rules, the JSON-path subset, and 20,000 fuzzed paths, keys and next links, none of which
  leaves the base URL.
- `RestConnectorTest` (WireMock): each paging style, a repeated cursor, a next link to another host, the page and row
  limits, a limit that stops the calls, filters sent to the API, a redirect, 401/403 as `AUTH`, a slow API as `TIMEOUT`,
  a large answer, an API key in the query that is never in a message, tokens and key headers, OpenAPI import and its
  limits, learned columns, and the writes (batches, a failing row, replace only after a good first read, undeclared
  modes, upsert keys).
- `RestConformanceIT`: the conformance kit against a small REST API inside the test (`KitApi`, JDK `HttpServer`, basic
  sign-in, page paging, POST, DELETE and PUT). It needs no Docker database (`ci.json`: `"db": "none"`).

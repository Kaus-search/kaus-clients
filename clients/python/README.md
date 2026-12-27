# wagon-client

Python client for [Wagon](https://github.com/wagondb/wagondb).

It wraps the native `/v1` surface: indices, documents, bulk, search, counters,
named queries, snapshots and the cluster endpoints. There is a sync `Client` and
an `AsyncClient` with the same methods. Both hold a pooled, keep-alive
connection, which is the main reason to use this rather than calling `httpx`
yourself — a search that pays a TCP handshake first costs more in the handshake
than it does in the engine.

Python 3.9 or later. One dependency: `httpx`.

## Install

```bash
pip install wagon-client
```

## Sixty seconds

```python
from wagon_client import Client, counter, field, incr

with Client("http://localhost:8080") as wagon:
    wagon.create_index("posts", {
        "fields": [
            field("id", "keyword", fast=True),
            field("title", "text", analyzer="standard"),
            field("author_id", "keyword", fast=True),
            field("created_at", "date", fast=True),
        ],
        "counters": [counter("likes", "i64", 0)],
    })

    wagon.index_document(
        "posts",
        {"id": "p1", "title": "Hello world", "author_id": "a1", "created_at": 1765000000000},
        refresh=True,
    )

    # A like. No reindex, no commit: a counter is a slot in a column.
    wagon.counters("posts", "p1", [incr("likes", 1)])

    # Rank by it, live.
    found = wagon.search("posts", {
        "query": {
            "type": "script_score",
            "query": {"type": "match", "field": "title", "text": "hello"},
            "expr": 'score() * saturation(counter("likes"), 50.0)',
            "mode": "replace",
        },
        "source": ["title"],
    })
    print(found["total"], found["hits"][0]["score"])
```

The async client is the same, with `await` and `async with`:

```python
from wagon_client import AsyncClient

async with AsyncClient("http://localhost:8080") as wagon:
    found = await wagon.search("posts", {"query": {"type": "match_all"}})
    async for hit in wagon.scan("posts", page_size=500):
        ...
```

## Shapes

Requests and responses are plain dicts, typed as `TypedDict`s. That is deliberate:
the server's Rust types are serde-serialised, so a dict with the right keys *is*
the wire format, and there is no conversion layer to fall out of date. Your type
checker still catches a misspelled key.

A handful of builders exist for the shapes that are tedious to spell by hand —
`field`, `counter`, `incr`, `set_counter`, `set_field`. Everything else you write
as a literal.

## Connection pooling

```python
Client(
    "http://localhost:8080",
    max_connections=64,            # concurrent connections. Default 32.
    max_keepalive_connections=32,  # idle connections kept. Default 16.
    keepalive_expiry=30.0,         # seconds an idle connection is kept. Default 30.
    timeout=30.0,                  # deadline for one attempt. Default 30.
)
```

Make the client once per process and share it. `close()` (or `aclose()`) releases
the pool; `with` / `async with` does it for you.

## Errors

Every failure the server reports arrives as
`{"error": {"type": "...", "message": "..."}}`. The client turns that into a
subclass of `WagonAPIError` carrying `.type`, `.status`, `.method`, `.path` and
the parsed `.body`. The `type` is the stable discriminant — catch on it, not on
the message, and not on the status, because `schema`, `expr`, `query` and
`bad_request` are all 400.

| `type` | Exception | Status |
| --- | --- | --- |
| `index_not_found` | `IndexNotFound` | 404 |
| `doc_not_found` | `DocNotFound` | 404 |
| `version_conflict` | `VersionConflict` | 409 |
| `already_exists` | `AlreadyExists` | 409 |
| `bad_request`, `schema`, `expr`, `query` | `BadRequest` | 400 |
| `unauthenticated` | `Unauthenticated` | 401 |
| `forbidden` | `Forbidden` | 403 |
| `too_costly` | `TooCostly` | 400 |
| `too_many_requests` | `TooManyRequests` | 429 |
| `timeout` | `ServerTimeout` | 504 |
| `storage`, `internal` | `ServerError` | 500 |

A request that never produced an HTTP answer — DNS, connect, reset, or the
client's own deadline — raises `ConnectionFailed` instead. Both derive from
`WagonError`.

```python
from wagon_client import VersionConflict

try:
    wagon.index_document("posts", doc, if_version=0)
except VersionConflict:
    ...  # someone else created it
```

`try_get_document` returns `None` instead of raising when the document is absent,
because the server answers a missing document with a 404 rather than a
`found: false` body, and absence is often ordinary.

## Retries

The rule, in one sentence: **retry reads and idempotent writes; never retry a
write that may already have been applied.**

Retried, on a connection failure or a 429, 500, 502, 503 or 504:

- every read — `search`, `count`, `mget`, `get_document`, `analyze`, `explain`,
  `get_index`, `list_indices`, `run_named_query`, `health`, `cluster_health`,
  `metrics`
- `create_index`, because re-sending the identical schema is a no-op server-side
  (200 with `created: False`) and a different one is a 409 either way
- `delete_document`, `delete_index`, `delete_named_query` — deleting twice leaves
  the same state
- `put_named_query`, `put_schema`, `set_role`, `set_logging`, `refresh` — last
  write wins, and the second write is the same write
- `put_repository`, `delete_repository`, `delete_backup`

Never retried:

- `index_document`, `update`, `counters`, `bulk`
- `promote`, `snapshot`, `backup`, `restore`

Why those: Wagon applies every write as an event on an ordered log. There is no
idempotency key in the API and no de-duplication, so a request that reached the
server was applied — and a connection reset or a client-side timeout cannot tell
you whether it reached the server. Repeating `{"kind": "incr", "by": 1}` gives a
number that is wrong by one and that nothing afterwards will correct. Repeating
an `index` is harmless in isolation but will clobber a concurrent write, and
`update` ops like `incr` and `append_unique` are not safe either. A wrong count
is worse than a failed call, so the client fails the call.

If you know a particular write is safe to repeat — a `counters` body of nothing
but `set` ops, say — use `raw(..., idempotent=True)`.

Backoff is exponential with full jitter, so a fleet that fails together does not
retry together. A `Retry-After` header on a 429 is honoured exactly.

```python
from wagon_client import Client, RetryPolicy

Client("http://localhost:8080", retry=RetryPolicy(retries=2, backoff=0.1, max_backoff=2.0))
Client("http://localhost:8080", retry=RetryPolicy(retries=0))  # off
```

## Authentication

An unconfigured `wagond` has no authentication. A configured one takes
`Authorization: ApiKey <base64 of id:secret>` or
`Authorization: Basic <base64 of user:password>`.

```python
Client(url, api_key=("ingest", "..."))
Client(url, basic_auth=("ops", "..."))

from wagon_client import Auth
Client(url, auth=Auth.raw("ApiKey aW5nZXN0Oi4uLg=="))
```

## API reference

Every method below exists on both `Client` and `AsyncClient`; the async ones are
coroutines.

### Indices

| Method | Route |
| --- | --- |
| `list_indices() -> list[str]` | `GET /v1/indices` |
| `create_index(index, schema)` | `PUT /v1/indices/{index}` |
| `get_index(index)` | `GET /v1/indices/{index}` |
| `delete_index(index)` | `DELETE /v1/indices/{index}` |
| `index_exists(index) -> bool` | `GET /v1/indices/{index}` |
| `put_schema(index, schema)` | `PUT /v1/indices/{index}/_schema` |

`create_index` fills `name` in from the path. Wagon has no dynamic mapping: every
field is declared, and a field you want to sort on, aggregate on or read inside a
ranking expression must be `fast=True`.

Field types: `text` (with `analyzer`, `search_as_you_type`, `positions`),
`keyword` (with `lowercase`), `i64`, `u64`, `f64`, `bool`, `date` (epoch
milliseconds), `json`. Counter types: `i64`, `f64`, `i64_set`.

### Documents

| Method | Route |
| --- | --- |
| `index_document(index, doc, *, refresh=, if_version=)` | `POST /v1/indices/{index}/_doc` |
| `update(index, id, ops, *, upsert=, refresh=)` | `POST /v1/indices/{index}/_update` |
| `counters(index, id, ops, *, refresh=)` | `POST /v1/indices/{index}/_counters` |
| `delete_document(index, id, *, refresh=)` | `DELETE /v1/indices/{index}/_doc/{id}` |
| `get_document(index, id)` | `GET /v1/indices/{index}/_doc/{id}` |
| `try_get_document(index, id)` | as above, `None` when absent |
| `mget(index, ids)` | `POST /v1/indices/{index}/_mget` |
| `bulk(index, ops, *, refresh=)` | `POST /v1/indices/{index}/_bulk` |
| `refresh(index)` | `POST /v1/indices/{index}/_refresh` |

A document is `{"id": ..., **fields}`: the id is lifted out of the object, so a
field *named* `id` is the document id and cannot be anything else.

`refresh=True` commits now, so the write is searchable before the response.
`refresh="wait_for"` waits for the next scheduled commit. The default waits for
neither. `if_version=0` requires the document be absent; any other number
requires the document-store version to match, and a mismatch is a 409.

Update ops: `set`, `set_if_absent`, `unset`, `incr`, `append_unique`,
`remove_values`, `trim`.

`bulk` sends newline-delimited `WriteOp` objects — `index`, `update`, `delete`,
`counters`, `delete_by_query`, `doc_put`, `doc_delete`. The HTTP status is 200
even when items failed, so **check `errors`**:

```python
out = wagon.bulk("posts", [
    {"op": "index", "doc": {"id": "a", "title": "A"}},
    {"op": "counters", "id": "a", "ops": [incr("views")]},
    {"op": "delete", "id": "old"},
])
if out["errors"]:
    for item in out["items"]:
        if item.get("error"):
            print(item["item"], item["error"])
```

### Counters

The reason Wagon exists. A counter is a column mutated in place: no read, no
merge, no reindex, no commit, and it is read live during scoring.

```python
wagon.counters("posts", "p1", [
    {"kind": "incr", "name": "likes", "by": 1},
    {"kind": "set", "name": "score", "value": 0.8},
    {"kind": "add_to_set", "name": "liked_by", "values": [42]},
    {"kind": "remove_from_set", "name": "liked_by", "values": [7]},
    {"kind": "trim_set", "name": "liked_by", "max": 1000},
])
```

There is no route to read a counter back on its own. To see one, rank or filter
on it (`counter("likes")` in an expression) or call `explain`.

### Search

```python
wagon.search(index, request=None, *, routing=, search_type=,
            allow_partial_search_results=, timeout=)
wagon.count(index, query=None)
wagon.scan(index, request=None, *, page_size=100)      # iterator of hits
wagon.analyze(index, text, *, field=, analyzer=)
wagon.explain(index, id, *, query=, params=)
```

Request keys: `query`, `from`, `size` (default 10), `sort`, `collapse`, `aggs`,
`source`, `params`, `timeout_ms`, `track_total_hits`, `routing`, `cursor`.

Two defaults worth knowing. `track_total_hits` is false, so `total` is a lower
bound unless you ask. And BM25 IDF is computed globally over one full copy, so
absolute scores differ from a sharded engine — rank is comparable, score is not.

Query types: `match_all`, `match_none`, `term`, `terms`, `range`, `exists`,
`match`, `multi_match`, `phrase`, `phrase_prefix`, `match_bool_prefix`,
`dis_max`, `prefix`, `fuzzy`, `regexp`, `wildcard`, `bool`, `const_score`,
`boost`, `script_score`, `script_filter`.

**Expression ranking.** `script_score` replaces or combines the inner query's
score with a compiled expression over fast fields, counters, per-request params
and `now()`:

```python
wagon.search("posts", {
    "query": {
        "type": "script_score",
        "mode": "replace",
        "min_score": 1e-6,
        "query": {"type": "bool", "filter": [{"type": "term", "field": "published", "value": True}]},
        "expr": """
            (1.0 + saturation(counter("likes"), 50.0) * 2.0)
            * exp(-0.0000000058 * (now() - field("created_at")))
            * (contains(param("followed"), field("author_id")) ? 1.6 : 1.0)
        """,
    },
    "params": {"followed": ["a1", "a2"]},
    "size": 20,
})
```

`script_filter` is the same idea for keeping documents rather than scoring them.
Functions: `min max abs exp ln log10 sqrt pow floor ceil round`,
`size contains sum any coalesce now`, and the rank features
`saturation(x, pivot)`, `log_feature(x, scaling)`, `sigmoid(x, pivot, exp)`,
`linear(x)`.

**Collapse** keeps the best document per group, with `inner_hits` returning the
next few within each group:

```python
wagon.search("posts", {
    "query": {"type": "match_all"},
    "collapse": {"field": "author_id", "inner_hits": 2},
})
```

**Aggregations**: `terms`, `range`, `cardinality` (exact, not estimated),
`value_count`, `stats`, `filter`.

**Cursors.** `scan` pages with the server's `search_after` cursor, which collects
only `size` per page instead of `from + size`. The token carries the reader
generation, so a commit invalidates it: on an index taking writes with a 1000ms
commit interval the cursor lives about a second. Use it on a quiet index; use
`from`/`size` for shallow pages on a live one.

### Named queries

A template holds the query, the ranking expression, the collapse and the sort, so
a ranking change ships by re-registering the template rather than by releasing
every client.

```python
wagon.put_named_query("home_feed", {
    "index": "posts",
    "defaults": {"followed": []},
    "template": {
        "index": "posts",
        "query": {"type": "script_score", "query": {"type": "match_all"}, "expr": "..."},
        "collapse": {"field": "author_id", "inner_hits": 2},
        "size": 20,
    },
})

wagon.run_named_query("home_feed", {"user_id": 42})
wagon.list_named_queries()
wagon.delete_named_query("home_feed")
```

Every parameter is parsed into a typed value, bound into `{{placeholders}}` and
also placed in `params` where expressions read it. `from`, `size`, `timeout_ms`
and `cursor` additionally override the template's own values, so those four names
are reserved — do not use them as ranking parameters.

### Cluster and operations

| Method | Route |
| --- | --- |
| `health()` | `GET /healthz` |
| `ready()` | `GET /readyz`, `None` on 503 |
| `cluster_health(index=None)` | `GET /_cluster/health` |
| `get_role()` / `set_role(role)` | `GET`/`PUT /v1/_cluster/role` |
| `promote(index, *, shard=, force=)` | `POST /v1/_cluster/promote` |
| `get_logging()` / `set_logging(level)` | `GET`/`PUT /v1/_logging` |
| `metrics()` | `GET /metrics`, Prometheus text |

`health()` is the one to poll: it never touches the engine, so a wedged index
cannot get the pod killed. `cluster_health()` fans out a liveness probe per node
and is for a person or a dashboard.

### Snapshots

| Method | Route |
| --- | --- |
| `snapshot()` | `POST /v1/_snapshot` — local snapshot, returns its id |
| `list_repositories()` | `GET /v1/_snapshot` |
| `put_repository(repo, body)` | `PUT /v1/_snapshot/{repo}` |
| `get_repository(repo)` | `GET /v1/_snapshot/{repo}` |
| `delete_repository(repo)` | `DELETE /v1/_snapshot/{repo}` — forgets it, keeps the backups |
| `backup(repo, name)` | `PUT /v1/_snapshot/{repo}/{name}` |
| `list_backups(repo)` | `GET /v1/_snapshot/{repo}/_all` |
| `delete_backup(repo, name)` | `DELETE /v1/_snapshot/{repo}/{name}` |
| `restore(repo, name, *, indices=)` | `POST /v1/_snapshot/{repo}/{name}/_restore` |

`restore` will not restore over an index that exists: restore under another name,
or delete first.

### Anything else

`raw` reaches any route this client does not wrap, including the
Elasticsearch-compatible surface at `/{index}/_search`, `/_bulk`, `/_cat/*` and
`/_cluster/health`:

```python
wagon.raw("POST", "/posts/_search", json={"query": {"match_all": {}}}, idempotent=True)
```

`raw` parses the answer as JSON. The `_cat` endpoints answer in plain text, so
use `raw_text` for those:

```python
wagon.raw_text("GET", "/_cat/indices", idempotent=True)
```

`idempotent` defaults to `False` on both. Say `True` only when repeating the
call cannot change the result.

## Tests

```bash
pip install -e ".[dev]"
pytest
```

Unit tests use `httpx.MockTransport`. The integration suite runs against a real
`wagond` and is skipped when none is reachable:

```bash
wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 --engine tantivy --no-cost-limits
WAGON_URL=http://127.0.0.1:8099 pytest
```

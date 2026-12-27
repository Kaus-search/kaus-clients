# wagon-client

Ruby client for [Wagon](https://github.com/wagondb/wagondb).

It wraps the native `/v1` surface: indices, documents, bulk, search, counters,
named queries, snapshots and the cluster endpoints. The client holds a small
pool of started `Net::HTTP` connections and reuses them, which is the main
reason to use this rather than calling `Net::HTTP.post` yourself — a search that
pays a TCP handshake first costs more in the handshake than it does in the
engine.

Ruby 3.0 or later. Standard library only.

## Install

```bash
gem install wagon-client
```

or in a Gemfile:

```ruby
gem "wagon-client"
```

## Sixty seconds

```ruby
require "wagon"

wagon = Wagon::Client.new("http://localhost:8080")

wagon.create_index("posts",
  fields: [
    Wagon.field(:id, :keyword, fast: true),
    Wagon.field(:title, :text, analyzer: "standard"),
    Wagon.field(:author_id, :keyword, fast: true),
    Wagon.field(:created_at, :date, fast: true)
  ],
  counters: [Wagon.counter(:likes, :i64, default: 0)])

wagon.index_document("posts", {
  id: "p1", title: "Hello world", author_id: "a1",
  created_at: (Time.now.to_f * 1000).to_i
}, refresh: true)

# A like. No reindex, no commit: a counter is a slot in a column.
wagon.counters("posts", "p1", [Wagon.incr(:likes, 1)])

# Rank by it, live.
found = wagon.search("posts",
  query: {
    type: "script_score",
    query: { type: "match", field: "title", text: "hello" },
    expr: 'score() * saturation(counter("likes"), 50.0)',
    mode: "replace"
  },
  source: ["title"])

puts found["total"], found["hits"][0]["score"]
wagon.close
```

`Wagon::Client.open` takes a block and closes the pool afterwards:

```ruby
Wagon::Client.open("http://localhost:8080") { |wagon| wagon.list_indices }
```

## Shapes

Requests are hashes and responses are hashes with string keys — the JSON the
server sends, unchanged. Symbol keys are accepted on the way in and converted,
so `query: { type: "match_all" }` and `"query" => { "type" => "match_all" }` are
the same request. Responses are left as the server sent them rather than being
wrapped, so nothing has to be kept in step with the server's types.

`Wagon.field`, `Wagon.counter`, `Wagon.incr`, `Wagon.set_counter` and
`Wagon.set_field` build the shapes that are tedious to spell by hand.

## Connection pooling

`Net::HTTP` keeps a connection alive once `start` has been called, but it is not
thread-safe, so sharing one across threads corrupts responses. The client hands
a connection to one thread at a time and takes it back afterwards. Past
`pool_size` checkouts a thread waits rather than opening an unbounded number of
sockets at the one moment the server is already struggling.

```ruby
Wagon::Client.new("http://localhost:8080",
  pool_size: 16,         # connections kept to this node. Default 8.
  open_timeout: 5.0,     # seconds to connect. Default 5.
  read_timeout: 30.0,    # seconds to wait for a response. Default 30.
  checkout_timeout: 5.0) # seconds to wait for a free connection. Default 5.
```

Make the client once per process and share it. A connection that raised
mid-response is discarded rather than returned to the pool, because a socket
with unread bytes on it would hand the next caller somebody else's answer.

## Errors

Every failure the server reports arrives as
`{"error": {"type": "...", "message": "..."}}`. The client turns that into a
subclass of `Wagon::APIError` carrying `type`, `status`, `method`, `path` and the
parsed `body`. The `type` is the stable discriminant — rescue on the class, not
on the message, and not on the status, because `schema`, `expr`, `query` and
`bad_request` are all 400.

| `type` | Class | Status |
| --- | --- | --- |
| `index_not_found` | `Wagon::IndexNotFound` | 404 |
| `doc_not_found` | `Wagon::DocNotFound` | 404 |
| `version_conflict` | `Wagon::VersionConflict` | 409 |
| `already_exists` | `Wagon::AlreadyExists` | 409 |
| `bad_request`, `schema`, `expr`, `query` | `Wagon::BadRequest` | 400 |
| `unauthenticated` | `Wagon::Unauthenticated` | 401 |
| `forbidden` | `Wagon::Forbidden` | 403 |
| `too_costly` | `Wagon::TooCostly` | 400 |
| `too_many_requests` | `Wagon::TooManyRequests` | 429 |
| `timeout` | `Wagon::ServerTimeout` | 504 |
| `storage`, `internal` | `Wagon::ServerError` | 500 |

A request that never produced an HTTP answer — DNS, connect, reset, or the
client's own deadline — raises `Wagon::ConnectionFailed` instead. Everything
derives from `Wagon::Error`.

```ruby
begin
  wagon.index_document("posts", doc, if_version: 0)
rescue Wagon::VersionConflict
  # someone else created it
end
```

`get_document?` returns `nil` instead of raising when the document is absent,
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
  (200 with `"created" => false`) and a different one is a 409 either way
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
you whether it reached the server. Repeating `{"kind" => "incr", "by" => 1}`
gives a number that is wrong by one and that nothing afterwards will correct.
Repeating an `index` is harmless in isolation but will clobber a concurrent
write, and `update` ops like `incr` and `append_unique` are not safe either. A
wrong count is worse than a failed call, so the client fails the call.

If you know a particular write is safe to repeat — a `counters` body of nothing
but `set` ops, say — use `raw(..., idempotent: true)`.

Backoff is exponential with full jitter, so a fleet that fails together does not
retry together. A `Retry-After` header on a 429 is honoured exactly.

```ruby
Wagon::Client.new(url, retry_policy: Wagon::RetryPolicy.new(retries: 2, backoff: 0.1, max_backoff: 2.0))
Wagon::Client.new(url, retry_policy: Wagon::RetryPolicy.new(retries: 0)) # off
```

## Authentication

An unconfigured `wagond` has no authentication. A configured one takes
`Authorization: ApiKey <base64 of id:secret>` or
`Authorization: Basic <base64 of user:password>`.

```ruby
Wagon::Client.new(url, api_key: ["ingest", "..."])
Wagon::Client.new(url, basic_auth: ["ops", "..."])
Wagon::Client.new(url, authorization: "ApiKey aW5nZXN0Oi4uLg==")
```

## API reference

### Indices

| Method | Route |
| --- | --- |
| `list_indices` | `GET /v1/indices` |
| `create_index(index, schema)` | `PUT /v1/indices/{index}` |
| `get_index(index)` | `GET /v1/indices/{index}` |
| `delete_index(index)` | `DELETE /v1/indices/{index}` |
| `index_exists?(index)` | `GET /v1/indices/{index}` |
| `put_schema(index, schema)` | `PUT /v1/indices/{index}/_schema` |

`create_index` fills `name` in from the path. Wagon has no dynamic mapping: every
field is declared, and a field you want to sort on, aggregate on or read inside a
ranking expression must be `fast: true`.

Field types: `text` (with `analyzer`, `search_as_you_type`, `positions`),
`keyword` (with `lowercase`), `i64`, `u64`, `f64`, `bool`, `date` (epoch
milliseconds), `json`. Counter types: `i64`, `f64`, `i64_set`.

### Documents

| Method | Route |
| --- | --- |
| `index_document(index, doc, refresh:, if_version:)` | `POST /v1/indices/{index}/_doc` |
| `update(index, id, ops, upsert:, refresh:)` | `POST /v1/indices/{index}/_update` |
| `counters(index, id, ops, refresh:)` | `POST /v1/indices/{index}/_counters` |
| `delete_document(index, id, refresh:)` | `DELETE /v1/indices/{index}/_doc/{id}` |
| `get_document(index, id)` | `GET /v1/indices/{index}/_doc/{id}` |
| `get_document?(index, id)` | as above, `nil` when absent |
| `mget(index, ids)` | `POST /v1/indices/{index}/_mget` |
| `bulk(index, ops, refresh:)` | `POST /v1/indices/{index}/_bulk` |
| `refresh(index)` | `POST /v1/indices/{index}/_refresh` |

A document is `{ id: ..., **fields }`: the id is lifted out of the object, so a
field *named* `id` is the document id and cannot be anything else.

`refresh: true` commits now, so the write is searchable before the response.
`refresh: :wait_for` waits for the next scheduled commit. The default waits for
neither. `if_version: 0` requires the document be absent; any other number
requires the document-store version to match, and a mismatch is a 409.

Update ops: `set`, `set_if_absent`, `unset`, `incr`, `append_unique`,
`remove_values`, `trim`.

`bulk` sends newline-delimited write operations — `index`, `update`, `delete`,
`counters`, `delete_by_query`, `doc_put`, `doc_delete`. The HTTP status is 200
even when items failed, so **check `"errors"`**:

```ruby
out = wagon.bulk("posts", [
  { op: "index", doc: { id: "a", title: "A" } },
  { op: "counters", id: "a", ops: [Wagon.incr(:views)] },
  { op: "delete", id: "old" }
])
out["items"].each { |i| warn "#{i['item']}: #{i['error']}" if i["error"] } if out["errors"]
```

### Counters

The reason Wagon exists. A counter is a column mutated in place: no read, no
merge, no reindex, no commit, and it is read live during scoring.

```ruby
wagon.counters("posts", "p1", [
  { kind: "incr", name: "likes", by: 1 },
  { kind: "set", name: "score", value: 0.8 },
  { kind: "add_to_set", name: "liked_by", values: [42] },
  { kind: "remove_from_set", name: "liked_by", values: [7] },
  { kind: "trim_set", name: "liked_by", max: 1000 }
])
```

There is no route to read a counter back on its own. To see one, rank or filter
on it (`counter("likes")` in an expression) or call `explain`.

### Search

```ruby
wagon.search(index, request = {}, routing:, search_type:, allow_partial_search_results:)
wagon.count(index, query = nil)
wagon.scan(index, request = {}, page_size: 100) { |hit| ... }
wagon.analyze(index, text, field:, analyzer:)
wagon.explain(index, id, query:, params:)
```

`search` also accepts the request as keywords, so both of these work:

```ruby
wagon.search("posts", query: { type: "match_all" }, size: 5)
wagon.search("posts", { "query" => { "type" => "match_all" }, "size" => 5 })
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

```ruby
wagon.search("posts",
  query: {
    type: "script_score",
    mode: "replace",
    min_score: 1e-6,
    query: { type: "bool", filter: [{ type: "term", field: "published", value: true }] },
    expr: <<~EXPR
      (1.0 + saturation(counter("likes"), 50.0) * 2.0)
      * exp(-0.0000000058 * (now() - field("created_at")))
      * (contains(param("followed"), field("author_id")) ? 1.6 : 1.0)
    EXPR
  },
  params: { followed: %w[a1 a2] },
  size: 20)
```

`script_filter` is the same idea for keeping documents rather than scoring them.
Functions: `min max abs exp ln log10 sqrt pow floor ceil round`,
`size contains sum any coalesce now`, and the rank features
`saturation(x, pivot)`, `log_feature(x, scaling)`, `sigmoid(x, pivot, exp)`,
`linear(x)`.

**Collapse** keeps the best document per group, with `inner_hits` returning the
next few within each group:

```ruby
wagon.search("posts", query: { type: "match_all" },
                     collapse: { field: "author_id", inner_hits: 2 })
```

**Aggregations**: `terms`, `range`, `cardinality` (exact, not estimated),
`value_count`, `stats`, `filter`.

**Cursors.** `scan` pages with the server's `search_after` cursor, which collects
only `size` per page instead of `from + size`, and returns an Enumerator without
a block. The token carries the reader generation, so a commit invalidates it: on
an index taking writes with a 1000ms commit interval the cursor lives about a
second. Use it on a quiet index; use `from`/`size` for shallow pages on a live
one.

### Named queries

A template holds the query, the ranking expression, the collapse and the sort, so
a ranking change ships by re-registering the template rather than by releasing
every client.

```ruby
wagon.put_named_query("home_feed",
  index: "posts",
  defaults: { followed: [] },
  template: {
    index: "posts",
    query: { type: "script_score", query: { type: "match_all" }, expr: "..." },
    collapse: { field: "author_id", inner_hits: 2 },
    size: 20
  })

wagon.run_named_query("home_feed", user_id: 42)
wagon.list_named_queries
wagon.delete_named_query("home_feed")
```

Every parameter is parsed into a typed value, bound into `{{placeholders}}` and
also placed in `params` where expressions read it. `from`, `size`, `timeout_ms`
and `cursor` additionally override the template's own values, so those four names
are reserved — do not use them as ranking parameters.

### Cluster and operations

| Method | Route |
| --- | --- |
| `health` | `GET /healthz` |
| `ready` | `GET /readyz`, `nil` on 503 |
| `cluster_health(index = nil)` | `GET /_cluster/health` |
| `role` / `set_role(value)` | `GET`/`PUT /v1/_cluster/role` |
| `promote(index, shard:, force:)` | `POST /v1/_cluster/promote` |
| `logging` / `set_logging(level)` | `GET`/`PUT /v1/_logging` |
| `metrics` | `GET /metrics`, Prometheus text |

`health` is the one to poll: it never touches the engine, so a wedged index
cannot get the pod killed. `cluster_health` fans out a liveness probe per node
and is for a person or a dashboard.

### Snapshots

| Method | Route |
| --- | --- |
| `snapshot` | `POST /v1/_snapshot` — local snapshot, returns its id |
| `list_repositories` | `GET /v1/_snapshot` |
| `put_repository(repo, body)` | `PUT /v1/_snapshot/{repo}` |
| `get_repository(repo)` | `GET /v1/_snapshot/{repo}` |
| `delete_repository(repo)` | `DELETE /v1/_snapshot/{repo}` — forgets it, keeps the backups |
| `backup(repo, name)` | `PUT /v1/_snapshot/{repo}/{name}` |
| `list_backups(repo)` | `GET /v1/_snapshot/{repo}/_all` |
| `delete_backup(repo, name)` | `DELETE /v1/_snapshot/{repo}/{name}` |
| `restore(repo, name, indices:)` | `POST /v1/_snapshot/{repo}/{name}/_restore` |

`restore` will not restore over an index that exists: restore under another name,
or delete first.

### Anything else

`raw` reaches any route this client does not wrap, including the
Elasticsearch-compatible surface at `/{index}/_search`, `/_bulk`, `/_cat/*` and
`/_cluster/health`:

```ruby
wagon.raw("POST", "/posts/_search", body: { query: { match_all: {} } }, idempotent: true)
```

`raw` parses the answer as JSON. The `_cat` endpoints answer in plain text, so
use `raw_text` for those:

```ruby
wagon.raw_text("GET", "/_cat/indices", idempotent: true)
```

`idempotent` defaults to `false` on both. Say `true` only when repeating the
call cannot change the result.

## Tests

```bash
bundle install
bundle exec rake test
```

Unit tests replace the wire with a recorded transport. The integration suite runs
against a real `wagond` and is skipped when none is reachable:

```bash
wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 --engine tantivy --no-cost-limits
WAGON_URL=http://127.0.0.1:8099 bundle exec rake test
```

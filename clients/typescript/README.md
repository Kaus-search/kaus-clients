# @wagondb/client

TypeScript and JavaScript client for [Wagon](https://github.com/wagondb/wagondb).

It wraps the native `/v1` surface: indices, documents, bulk, search, counters,
named queries, snapshots and the cluster endpoints. One client owns one
keep-alive connection pool, which is the main reason to use it rather than
calling `fetch` yourself — a search that pays a TCP handshake first costs more in
the handshake than it does in the engine.

Requires Node 18 or later. No runtime dependencies.

## Install

```bash
npm install @wagondb/client
```

## Sixty seconds

```ts
import { WagonClient, incr } from '@wagondb/client';

const wagon = new WagonClient({ url: 'http://localhost:8080' });

await wagon.createIndex('posts', {
  fields: [
    { name: 'id', type: 'keyword', fast: true },
    { name: 'title', type: 'text', analyzer: 'standard' },
    { name: 'author_id', type: 'keyword', fast: true },
    { name: 'created_at', type: 'date', fast: true },
  ],
  counters: [{ name: 'likes', type: 'i64', default: 0 }],
});

await wagon.indexDocument(
  'posts',
  { id: 'p1', title: 'Hello world', author_id: 'a1', created_at: Date.now() },
  { refresh: true },
);

// A like. No reindex, no commit: a counter is a slot in a column.
await wagon.counters('posts', 'p1', [incr('likes', 1)]);

// Rank by it, live.
const found = await wagon.search('posts', {
  query: {
    type: 'script_score',
    query: { type: 'match', field: 'title', text: 'hello' },
    expr: 'score() * saturation(counter("likes"), 50.0)',
    mode: 'replace',
  },
  source: ['title'],
});

console.log(found.total, found.hits[0]?.score);
wagon.close();
```

## Connection pooling

The client builds one `http.Agent` (or `https.Agent`) with `keepAlive: true` and
reuses it for every call. Sockets are returned to the pool, not closed.

```ts
const wagon = new WagonClient({
  url: 'http://localhost:8080',
  maxSockets: 64,      // concurrent sockets to this node. Default 32.
  maxFreeSockets: 32,  // idle sockets kept. Default 16.
  keepAliveMs: 30_000, // how long an idle socket is kept. Default 30s.
  timeoutMs: 30_000,   // deadline for one attempt. Default 30s.
});
```

Make the client once per process and share it. `close()` destroys the pool; the
client cannot be used afterwards.

## Errors

Every failure the server reports arrives as
`{"error": {"type": "...", "message": "..."}}`. The client turns that into a
subclass of `WagonApiError` carrying `type`, `status`, `method` and `path`. The
`type` is the stable discriminant — switch on it, not on the message, and not on
the status, because `schema`, `expr`, `query` and `bad_request` are all 400.

| `type` | Class | Status |
| --- | --- | --- |
| `index_not_found` | `IndexNotFoundError` | 404 |
| `doc_not_found` | `DocNotFoundError` | 404 |
| `version_conflict` | `VersionConflictError` | 409 |
| `already_exists` | `AlreadyExistsError` | 409 |
| `bad_request`, `schema`, `expr`, `query` | `BadRequestError` | 400 |
| `unauthenticated` | `UnauthenticatedError` | 401 |
| `forbidden` | `ForbiddenError` | 403 |
| `too_costly` | `TooCostlyError` | 400 |
| `too_many_requests` | `TooManyRequestsError` | 429 |
| `timeout` | `TimeoutError` | 504 |
| `storage`, `internal` | `ServerError` | 500 |

A request that never produced an HTTP answer — DNS, connect, reset, or the
client's own deadline — throws `ConnectionError` instead.

```ts
import { VersionConflictError } from '@wagondb/client';

try {
  await wagon.indexDocument('posts', doc, { ifVersion: 0 });
} catch (e) {
  if (e instanceof VersionConflictError) {
    // Someone else created it.
  } else throw e;
}
```

`tryGetDocument` returns `null` instead of throwing when the document is absent,
because the server answers a missing document with a 404 rather than a
`found: false` body, and absence is often ordinary.

## Retries

The rule, in one sentence: **retry reads and idempotent writes; never retry a
write that may already have been applied.**

Retried, on a connection failure or a 429, 500, 502, 503 or 504:

- every read — `search`, `count`, `mget`, `getDocument`, `analyze`, `explain`,
  `getIndex`, `listIndices`, `runNamedQuery`, `health`, `clusterHealth`,
  `metrics`
- `createIndex`, because re-sending the identical schema is a no-op server-side
  (it answers 200 with `created: false`), and a different one is a 409 either way
- `deleteDocument`, `deleteIndex`, `deleteNamedQuery` — deleting twice leaves the
  same state
- `putNamedQuery`, `putSchema`, `setRole`, `setLogging`, `refresh` — last write
  wins, and the second write is the same write
- `putRepository`, `deleteRepository`, `deleteBackup`

Never retried:

- `indexDocument`, `update`, `counters`, `bulk`
- `promote`, `snapshot`, `backup`, `restore`

Why those: Wagon applies every write as an event on an ordered log. There is no
idempotency key in the API and no de-duplication, so a request that reached the
server was applied — and a connection reset or a client-side timeout cannot tell
you whether it reached the server. Repeating `{"kind":"incr","by":1}` gives a
number that is wrong by one and that nothing afterwards will correct. Repeating
an `index` is harmless in isolation but will clobber a concurrent write, and
`update` ops like `incr` and `append_unique` are not safe either. A wrong count
is worse than a failed call, so the client fails the call.

If you know a particular write is safe to repeat — a `counters` body of nothing
but `set` ops, say — use `raw({ ..., idempotent: true })`.

Backoff is exponential with full jitter: `backoffMs` doubling up to
`maxBackoffMs`, times a random factor, so a fleet that fails together does not
retry together. A `Retry-After` header on a 429 is honoured exactly.

```ts
const wagon = new WagonClient({
  url: 'http://localhost:8080',
  retry: { retries: 2, backoffMs: 100, maxBackoffMs: 2000 }, // the defaults
});
```

`retries: 0` turns retrying off.

## Authentication

An unconfigured `wagond` has no authentication. A configured one takes
`Authorization: ApiKey <base64 of id:secret>` or
`Authorization: Basic <base64 of user:password>`.

```ts
new WagonClient({ url, apiKey: { id: 'ingest', secret: '...' } });
new WagonClient({ url, basicAuth: { username: 'ops', password: '...' } });
new WagonClient({ url, authorization: 'ApiKey aW5nZXN0Oi4uLg==' }); // built yourself
```

## API reference

### Indices

| Method | Route |
| --- | --- |
| `listIndices(): Promise<string[]>` | `GET /v1/indices` |
| `createIndex(index, schema)` | `PUT /v1/indices/{index}` |
| `getIndex(index)` | `GET /v1/indices/{index}` |
| `deleteIndex(index)` | `DELETE /v1/indices/{index}` |
| `indexExists(index): Promise<boolean>` | `GET /v1/indices/{index}` |
| `putSchema(index, schema)` | `PUT /v1/indices/{index}/_schema` |

`createIndex` fills `name` in from the path. Wagon has no dynamic mapping: every
field is declared, and a field you want to sort on, aggregate on or read inside a
ranking expression must be marked `fast: true`.

### Documents

| Method | Route |
| --- | --- |
| `indexDocument(index, doc, opts?)` | `POST /v1/indices/{index}/_doc` |
| `update(index, id, ops, opts?)` | `POST /v1/indices/{index}/_update` |
| `counters(index, id, ops, opts?)` | `POST /v1/indices/{index}/_counters` |
| `deleteDocument(index, id, opts?)` | `DELETE /v1/indices/{index}/_doc/{id}` |
| `getDocument(index, id)` | `GET /v1/indices/{index}/_doc/{id}` |
| `tryGetDocument(index, id)` | as above, `null` when absent |
| `mget(index, ids)` | `POST /v1/indices/{index}/_mget` |
| `bulk(index, ops, opts?)` | `POST /v1/indices/{index}/_bulk` |
| `refresh(index)` | `POST /v1/indices/{index}/_refresh` |

A document is `{ id, ...fields }`: the id is lifted out of the object, so a field
*named* `id` is the document id and cannot be anything else.

`WriteOptions`:

- `refresh: true` — commit now, so the write is searchable before the response.
- `refresh: 'wait_for'` — wait for the next scheduled commit.
- `refresh: false` (the default) — return as soon as the writer applied it.
- `ifVersion: 0` — require the document be absent. Any other number requires the
  document-store version to match. A mismatch is a 409.

`bulk` sends newline-delimited `WriteOp` objects. The HTTP status is 200 even
when items failed, so **check `errors`** and read `items[n].error`:

```ts
const out = await wagon.bulk('posts', [
  { op: 'index', doc: { id: 'a', title: 'A' } },
  { op: 'counters', id: 'a', ops: [{ kind: 'incr', name: 'views', by: 1 }] },
  { op: 'delete', id: 'old' },
]);
if (out.errors) {
  for (const item of out.items) if (item.error) console.error(item.item, item.error);
}
```

### Counters

The reason Wagon exists. A counter is a column mutated in place: no read, no
merge, no reindex, no commit, and it is read live during scoring.

```ts
await wagon.counters('posts', 'p1', [
  { kind: 'incr', name: 'likes', by: 1 },
  { kind: 'set', name: 'score', value: 0.8 },
  { kind: 'add_to_set', name: 'liked_by', values: [42] },
  { kind: 'remove_from_set', name: 'liked_by', values: [7] },
  { kind: 'trim_set', name: 'liked_by', max: 1000 },
]);
```

`incr(name, by)` and `setCounter(name, value)` are shorthands for the first two.

There is no route to read a counter back on its own. To see one, rank or filter
on it (`counter("likes")` in an expression) or call `explain`.

### Search

```ts
wagon.search(index, request?, options?): Promise<SearchResponse>
wagon.count(index, query?): Promise<CountResponse>
wagon.scan(index, request?, options?): AsyncGenerator<Hit>
wagon.analyze(index, { text, field? | analyzer? })
wagon.explain(index, { id, query?, params? })
```

`SearchRequest` fields: `query`, `from`, `size` (default 10), `sort`, `collapse`,
`aggs`, `source`, `params`, `timeout_ms`, `track_total_hits`, `routing`,
`cursor`.

Two defaults worth knowing. `track_total_hits` is false, so `total` is a lower
bound unless you ask. And BM25 IDF is computed globally over one full copy, so
absolute scores differ from a sharded engine — rank is comparable, score is not.

`options`: `routing`, `searchType` (`dfs_query_then_fetch` or
`query_then_fetch`), `allowPartialSearchResults`, `timeoutMs`.

**Expression ranking.** `script_score` replaces or combines the inner query's
score with a compiled expression over fast fields, counters, per-request params
and `now()`:

```ts
await wagon.search('posts', {
  query: {
    type: 'script_score',
    mode: 'replace',
    min_score: 1e-6,
    query: { type: 'bool', filter: [{ type: 'term', field: 'published', value: true }] },
    expr: `
      (1.0 + saturation(counter("likes"), 50.0) * 2.0)
      * exp(-0.0000000058 * (now() - field("created_at")))
      * (contains(param("followed"), field("author_id")) ? 1.6 : 1.0)
    `,
  },
  params: { followed: ['a1', 'a2'] },
  size: 20,
});
```

`script_filter` is the same idea for keeping documents rather than scoring them.
Functions available: `min max abs exp ln log10 sqrt pow floor ceil round`,
`size contains sum any coalesce now`, and the rank features `saturation(x, pivot)`,
`log_feature(x, scaling)`, `sigmoid(x, pivot, exp)`, `linear(x)`.

**Collapse** keeps the best document per group, with `inner_hits` returning the
next few within each group:

```ts
await wagon.search('posts', {
  query: { type: 'match_all' },
  collapse: { field: 'author_id', inner_hits: 2 },
});
```

**Cursors.** `scan` pages with the server's `search_after` cursor, which collects
only `size` per page instead of `from + size`. The token carries the reader
generation, so a commit invalidates it: on an index taking writes with a 1000ms
commit interval the cursor lives about a second. Use it on a quiet index; use
`from`/`size` for shallow pages on a live one.

### Named queries

A template holds the query, the ranking expression, the collapse and the sort, so
a ranking change ships by re-registering the template rather than by releasing
every client.

```ts
await wagon.putNamedQuery('home_feed', {
  index: 'posts',
  defaults: { followed: [] },
  template: {
    index: 'posts',
    query: { type: 'script_score', query: { type: 'match_all' }, expr: '...' },
    collapse: { field: 'author_id', inner_hits: 2 },
    size: 20,
  },
});

await wagon.runNamedQuery('home_feed', { user_id: 42 });
await wagon.listNamedQueries();
await wagon.deleteNamedQuery('home_feed');
```

Every parameter is parsed into a typed value, bound into `{{placeholders}}` and
also placed in `params` where expressions read it. `from`, `size`, `timeout_ms`
and `cursor` additionally override the template's own values, so those four names
are reserved — do not use them as ranking parameters.

### Cluster and operations

| Method | Route |
| --- | --- |
| `health()` | `GET /healthz` |
| `ready()` | `GET /readyz`, `null` on 503 |
| `clusterHealth(index?)` | `GET /_cluster/health` |
| `getRole()` / `setRole(role)` | `GET`/`PUT /v1/_cluster/role` |
| `promote({ index, shard?, force? })` | `POST /v1/_cluster/promote` |
| `getLogging()` / `setLogging(level)` | `GET`/`PUT /v1/_logging` |
| `metrics()` | `GET /metrics`, Prometheus text |

`health()` is the one to poll: it never touches the engine, so a wedged index
cannot get the pod killed. `clusterHealth()` fans out a liveness probe per node
and is for a person or a dashboard.

### Snapshots

| Method | Route |
| --- | --- |
| `snapshot()` | `POST /v1/_snapshot` — local snapshot, returns its id |
| `listRepositories()` | `GET /v1/_snapshot` |
| `putRepository(repo, body)` | `PUT /v1/_snapshot/{repo}` |
| `getRepository(repo)` | `GET /v1/_snapshot/{repo}` |
| `deleteRepository(repo)` | `DELETE /v1/_snapshot/{repo}` — forgets it, keeps the backups |
| `backup(repo, name)` | `PUT /v1/_snapshot/{repo}/{name}` |
| `listBackups(repo)` | `GET /v1/_snapshot/{repo}/_all` |
| `deleteBackup(repo, name)` | `DELETE /v1/_snapshot/{repo}/{name}` |
| `restore(repo, name, { indices? })` | `POST /v1/_snapshot/{repo}/{name}/_restore` |

`restore` will not restore over an index that exists: restore under another name,
or delete first.

### Anything else

`raw` reaches any route this client does not wrap, including the
Elasticsearch-compatible surface at `/{index}/_search`, `/_bulk`, `/_cat/*` and
`/_cluster/health`:

```ts
const hits = await wagon.raw({
  method: 'POST',
  path: '/posts/_search',
  body: { query: { match_all: {} } },
  idempotent: true,
});
```

`raw` parses the answer as JSON. The `_cat` endpoints answer in plain text, so
use `rawText` for those:

```ts
const cat = await wagon.rawText({ method: 'GET', path: '/_cat/indices', idempotent: true });
```

`idempotent` defaults to false on both. Say true only when repeating the call
cannot change the result.

## Tests

```bash
npm install
npm test
```

Unit tests replace the wire with a recorded transport. The integration suite runs
against a real `wagond` and is skipped when none is reachable:

```bash
wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 --engine tantivy --no-cost-limits
WAGON_URL=http://127.0.0.1:8099 npm test
```

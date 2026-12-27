# Wagon Go client

The Go client for [Wagon](https://github.com/wagondb/wagondb), a search
engine for the case where the whole dataset fits on one machine.

```
go get github.com/wagondb/wagon-clients/clients/go
```

```go
import wagon "github.com/wagondb/wagon-clients/clients/go"
```

Go 1.21 or newer. No dependencies outside the standard library — a client
that exists to save you a TCP handshake should not bring a dependency tree
with it.

## A worked example

```go
package main

import (
	"context"
	"errors"
	"fmt"
	"log"

	wagon "github.com/wagondb/wagon-clients/clients/go"
)

func main() {
	c, err := wagon.New("http://localhost:8080")
	if err != nil {
		log.Fatal(err)
	}
	defer c.Close()

	ctx := context.Background()

	// id_field must be one of the declared fields, and anything you sort,
	// aggregate or rank over needs fast: true. Both are the first errors
	// most people hit.
	_, err = c.CreateIndex(ctx, "posts", wagon.IndexSchema{
		IDField: "id",
		Fields: []wagon.FieldDef{
			{Name: "id", Type: "keyword"},
			{Name: "title", Type: "text"},
			{Name: "topic", Type: "keyword", Fast: true},
		},
		Counters: []wagon.CounterDef{{Name: "likes", Type: "i64"}},
	})
	if err != nil && !errors.Is(err, wagon.ErrAlreadyExists) {
		log.Fatal(err)
	}

	_, err = c.Bulk(ctx, "posts", []wagon.BulkOp{
		wagon.BulkIndex(map[string]any{"id": "1", "title": "the hobbit", "topic": "books"}),
		wagon.BulkIndex(map[string]any{"id": "2", "title": "a hobbit film", "topic": "film"}),
	}, wagon.WithRefresh(wagon.RefreshTrue))
	if err != nil {
		log.Fatal(err)
	}

	// A like. No read, no merge, no reindex, no commit.
	if _, err := c.Counters(ctx, "posts", "2", []wagon.CounterOp{
		wagon.Incr("likes", 1),
	}); err != nil {
		log.Fatal(err)
	}

	res, err := c.Search(ctx, "posts", wagon.SearchRequest{
		Query: wagon.Query{"type": "match", "field": "title", "text": "hobbit"},
		Size:  wagon.Ptr(10),
		Sort:  []wagon.SortKey{wagon.SortByExpr(`counter("likes")`, true)},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, hit := range res.Hits {
		fmt.Printf("%s %.3f %v\n", hit.ID, hit.Score, hit.Source)
	}
}
```

## What a client is for

**Connection reuse.** `wagon.Client` holds a pool and is safe for concurrent
use: make one and share it. A client that opens a TCP connection per search
spends longer in the handshake than Wagon spends searching — a counter bump
is 0.06 ms on the server's own benchmark, which is less than a loopback
connect. The default is 32 idle connections per host, not net/http's own
default of 2, which would make a pooled client behave like an unpooled one
under any real concurrency. `WithPoolSize` changes it.

**Typed errors.** Match with `errors.Is`, and reach for the detail with
`errors.As`:

```go
res, err := c.Search(ctx, "posts", req)
switch {
case errors.Is(err, wagon.ErrIndexNotFound):
	// create it
case errors.Is(err, wagon.ErrTooCostly):
	// ask for less; retrying will not help
case err != nil:
	var apiErr *wagon.APIError
	errors.As(err, &apiErr)
	log.Printf("%s: %s", apiErr.Type, apiErr.Message)
}
```

Switch on `errors.Is`, not on `APIError.Status`: `bad_request`, `schema`,
`expr` and `query` are all 400, and the server documents `type` as the
stable discriminant. `APIError` carries the type, the status, the message,
the method and path that failed, and the parsed body.

| Sentinel | Server type | Status |
| --- | --- | --- |
| `ErrIndexNotFound` | `index_not_found` | 404 |
| `ErrDocNotFound` | `doc_not_found` | 404 |
| `ErrVersionConflict` | `version_conflict` | 409 |
| `ErrAlreadyExists` | `already_exists` | 409 |
| `ErrBadRequest` | `bad_request`, `schema`, `expr`, `query` | 400 |
| `ErrTooCostly` | `too_costly` | 400 |
| `ErrUnauthenticated` | `unauthenticated` | 401 |
| `ErrForbidden` | `forbidden` | 403 |
| `ErrTooManyRequests` | `too_many_requests` | 429 |
| `ErrServerTimeout` | `timeout` | 504 |
| `ErrServerError` | `storage`, `internal` | 500 |
| `ErrConnectionFailed` | — | no response |

A body that is not the server's envelope — a proxy's HTML, an empty 502 —
still becomes a typed error: the status picks the kind and the raw text
becomes the message.

## Which calls are retried

Reads and idempotent writes are retried; a write that may already have been
applied is not. Wagon applies every write as an event on an ordered log,
there is no idempotency key in the API, and a connection reset cannot tell
you whether the request arrived. Repeating an `Incr` gives a number that is
wrong and that nothing afterwards will correct, so the client fails the call
instead of guessing.

| Retried | Not retried |
| --- | --- |
| `Search`, `Count`, `Get`, `Mget`, `Analyze`, `Explain` | `Index`, `Update`, `Counters`, `Bulk` |
| `ListIndices`, `GetIndex`, `CreateIndex`, `DeleteIndex`, `PutSchema` | `Promote` |
| `Delete`, `Refresh` | `Snapshot`, `Backup`, `Restore` |
| the named-query calls, the health probes, the repository calls | |

`Delete` is in the first column deliberately: deleting an absent document is
not an error, so repeating it changes nothing.

Backoff is exponential with full jitter — a fleet that failed together must
not retry together — and `Retry-After` on a 429 is honoured exactly.
`WithRetry` changes how often and how long; which calls are retried is not
configurable, because that is a correctness property rather than a
preference.

Retried statuses are 429, 500, 502, 503 and 504. A 400 is sent once: it will
fail the same way however many times you send it.

## Options

```go
c, err := wagon.New("https://search.internal:8080",
	wagon.WithAuth(wagon.APIKeyAuth("id", "secret")),
	wagon.WithPoolSize(64),
	wagon.WithTimeout(5*time.Second),
	wagon.WithRetry(wagon.RetryPolicy{Retries: 3, Backoff: 50 * time.Millisecond, MaxBackoff: time.Second}),
)
```

| Option | Default |
| --- | --- |
| `WithHTTPClient` | one built here; yours is never closed by `Close` |
| `WithAuth` | none — `APIKeyAuth`, `BasicAuth` or `RawAuth` |
| `WithRetry` | 2 retries, 100 ms doubling to 2 s |
| `WithTimeout` | 30 s; a per-call `context` deadline beats it |
| `WithPoolSize` | 32 idle connections per host |
| `WithIdleTimeout` | 90 s |
| `WithHeader` | none |

## Pointers in `SearchRequest`

`From`, `Size` and `TrackTotalHits` are pointers, and `wagon.Ptr` builds
them. `0` and `false` are meaningful values here: a plain `int` with
`omitempty` would silently drop `from: 0`, and the server would page from
wherever it defaults to rather than from where you asked.

## The parts of Wagon worth reaching for

**Counters** are the engine's reason to exist: a column mutated in place, so
a like or a view costs no read, no merge, no reindex and no commit, and it
is read live during scoring.

```go
c.Counters(ctx, "posts", "p1", []wagon.CounterOp{wagon.Incr("likes", 1)})
```

**Expression ranking** compiles over fast fields, live counters,
per-request parameters and `now()`.

```go
req := wagon.SearchRequest{
	Query: wagon.Query{"type": "match", "field": "title", "text": "hobbit"},
	Sort: []wagon.SortKey{wagon.SortByExpr(
		`score() * saturation(counter("likes"), 50.0)`, true)},
	Params: map[string]any{"followed": []string{"u1", "u2"}},
}
```

Sorting by an expression is the field `_expr` with `expr` set, which is why
`SortByExpr` exists: building the pair by hand is easy to get wrong in a way
that is a 400 rather than a compile error.

**Named queries** hold the query, the ranking expression, the collapse and
the sort, so a ranking change ships by re-registering the template rather
than by releasing every client.

```go
c.PutNamedQuery(ctx, "home_feed", wagon.NamedQuery{"index": "posts", "request": req})
res, _ := c.RunNamedQuery(ctx, "home_feed", map[string]string{"user": "u1"})
```

## The native API, and the escape hatch

This client wraps the native `/v1` surface. The Elasticsearch-compatible
surface — `/{index}/_search`, `/_bulk`, `/_cat/*`, `/_search/scroll` — is
reachable through `Raw` but is not wrapped, because if you are using Wagon
through that surface you are probably using an Elasticsearch client already.

```go
var out map[string]any
err := c.Raw(ctx, "GET", "/_cat/indices", nil, &out)
```

Note that the native query DSL is a **tagged union**, not the
Elasticsearch shape: `{"type": "match", "field": "title", "text": "hobbit"}`
rather than `{"match": {"title": "hobbit"}}`. The same goes for bulk, where
each line is one tagged object — `{"op": "index", "doc": {...}}` — rather
than an action/source pair. There is one helper per server-side operation —
`BulkIndex`, `BulkIndexIf`, `BulkUpdate`, `BulkDelete`, `BulkCounters`,
`BulkDeleteByQuery`, `BulkDocPut`, `BulkDocPutIf` and `BulkDocDelete` — so the
tag cannot be wrong and nothing is out of reach.

Two of those are worth a word. `BulkDocPut` writes to the document store,
outside the inverted index, and its payload key is `value`, not the `doc` that
`BulkIndex` takes; the Rust client got that backwards and every `doc_put` it
ever sent was refused. `BulkDeleteByQuery` removes everything a query matches
in one line, instead of a search-then-delete loop that races concurrent
writes.

## Tests

```
go test ./...                                   # no server needed
WAGON_URL=http://localhost:8080 go test -tags integration ./...
```

The unit tests run against `httptest` and cover the retry rule, the error
mapping, the wire format and connection reuse. The integration tests run the
round trip against a real `wagond`, including a counter re-rank, because
every wire-format mistake in this client was found by a live server rather
than by a unit test.

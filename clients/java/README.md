# Wagon for Java

A client for [Wagon](https://github.com/wagondb/wagondb), a search engine for
the case where the whole dataset fits on one machine.

**No dependencies.** It uses the JDK's own `HttpClient` and carries a small
JSON codec, so adding it to your application cannot start an argument about
which Jackson version wins. Java 17 or newer.

```xml
<dependency>
  <groupId>io.github.wagondb</groupId>
  <artifactId>wagon-client</artifactId>
  <version>0.1.0</version>
</dependency>
```

The group id keeps the hyphen of the GitHub organisation; the package drops
it, because a Java identifier cannot contain one.

## A worked example

```java
import io.github.wagondb.*;
import java.util.List;
import java.util.Map;

public class Roundtrip {
    public static void main(String[] args) {
        try (WagonClient wagon = WagonClient.create("http://127.0.0.1:9200")) {

            wagon.createIndex("books", IndexSchema.of()
                    .idField("id")
                    .field(FieldDef.keyword("id"))
                    .field(FieldDef.text("title"))
                    .field(FieldDef.i64("year").fast(true))
                    .field(FieldDef.keyword("tags").multi(true).fast(true))
                    .counter(CounterDef.i64("likes").defaultValue(0)));

            wagon.bulk("books", List.of(
                    BulkOp.index(Map.of("id", "1", "title", "The Hobbit",
                            "year", 1937, "tags", List.of("fantasy"))),
                    BulkOp.index(Map.of("id", "2", "title", "The Lord of the Rings",
                            "year", 1954, "tags", List.of("fantasy")))),
                    WriteOptions.refresh(Refresh.TRUE));

            // A like costs no read, no merge, no reindex and no commit.
            wagon.counters("books", "2", List.of(CounterOp.incr("likes", 120)));

            // And it is read live while ranking, by the expression below.
            // 1.0 + saturation(...) rather than a bare multiply, because a
            // bare multiply scores every document with no likes at zero.
            SearchResponse r = wagon.search("books", SearchRequest.of(
                    Query.scriptScore(
                            Query.bool()
                                    .must(Query.match("title", "the"))
                                    .filter(Query.range("year").gte(1930)),
                            "score() * (1.0 + saturation(counter(\"likes\"), 50.0))")
                    .mode("replace")));

            for (Hit hit : r.hits()) {
                System.out.printf("%.3f  %s%n", hit.score(), hit.source().get("title"));
            }

            GetResponse doc = wagon.get("books", "1");
            System.out.println(doc.version() + " " + doc.sourceAsMap());

            wagon.deleteIndex("books");
        }
    }
}
```

That file is [`examples/Roundtrip.java`](examples/Roundtrip.java), extracted
from this README and run against a live server in CI, so it cannot drift from
what the server accepts.

## What is different from Elasticsearch

Six things, each of which this client got wrong before a live server
corrected it. They are called out here because you will meet them whether or
not you use this client.

**A query is a tagged union.** `{"type": "match", "field": "title", "text":
"hobbit"}`, not `{"match": {"title": "hobbit"}}`. The factories on `Query`
build the right shape; `Query.raw(Map)` is the escape hatch, and sends
whatever you give it.

**Sort direction is `desc: true`, not `order: "desc"`.** This is the one that
bites hardest: the server notes keys it did not read and drops them, so the
Elasticsearch spelling returns 200 with the wrong order and nothing in a log
to tell you. Use `SortKey.byField`, `byScore` and `byExpr`.

**Documents come back as `source`.** In a hit and in a document-store read
alike — not `doc`, not `_source`.

**An update takes operations, not a document.** `wagon.update(index, id,
List.of(UpdateOp.set("title", "x")))`, and the id travels in the body. There
is no `_update/{id}` route, and `POST /_counters/{id}` answers 405.

**A field that holds an array must declare `multi: true`**, or writing one is
a 400. A `dense_vector` is implicitly multi-valued and must not declare it.

**Counters are declared in the schema**, like fields. Incrementing a name the
schema does not list is a 400, not an implicit create.

And one that is not a mistake so much as a surprise: **a bulk request answers
200 even when lines failed.** Each item carries its own `status`, and a
successful index is `201` rather than the absence of an `error` key. Walk
`BulkResponse.failures()`.

## Errors

Every failure the server reports arrives as
`{"error": {"type": "...", "message": "..."}}` with a status from its own
error-to-status table. The client turns that into a `WagonException` subclass:

| `type` | exception | status |
| --- | --- | --- |
| `index_not_found` | `IndexNotFoundException` | 404 |
| `doc_not_found` | `DocumentNotFoundException` | 404 |
| `version_conflict` | `VersionConflictException` | 409 |
| `already_exists` | `AlreadyExistsException` | 409 |
| `bad_request`, `schema`, `expr`, `query` | `BadRequestException` | 400 |
| `unauthenticated` | `UnauthenticatedException` | 401 |
| `forbidden` | `ForbiddenException` | 403 |
| `too_costly` | `TooCostlyException` | 400 |
| `too_many_requests` | `TooManyRequestsException` | 429 |
| `timeout` | `ServerTimeoutException` | 504 |
| `storage`, `internal` | `ServerErrorException` | 5xx |
| — | `ConnectionException` | no response |

`type()` is the stable discriminant, not the status: `bad_request`, `schema`,
`expr` and `query` are all 400. A body that is not the envelope — a proxy's
HTML, an empty 502 — still becomes a typed exception, with the status
choosing the class.

These are unchecked. Every call here can fail, the official Elasticsearch and
OpenSearch Java clients also throw their API errors unchecked, and a checked
exception on every method would make the client unusable inside a stream.

`TooCostlyException` is a 400 rather than a 429 on purpose: the same request
will fail again, so ask for less rather than waiting.

## Retrying

Reads and schema writes are retried; document writes are not. That is not a
preference you can configure, because it is not a preference. Wagon applies
every write as an event on an ordered log, there is no idempotency key in the
API, and a connection reset cannot tell you whether the request arrived.
Repeating an `incr` gives a number that is wrong and that nothing afterwards
will correct.

| retried | not retried |
| --- | --- |
| `listIndices`, `getIndex`, `createIndex`, `deleteIndex`, `putSchema`, `refresh` | `index`, `update`, `counters`, `delete`, `bulk` |
| `get`, `mget`, `search`, `count`, `analyze`, `explain` | `promote`, `snapshot`, `backup`, `restore` |
| the named-query, logging, health and repository routes | |

Backoff is exponential with full jitter, two extra attempts by default — a
fleet that failed together must not retry together. `Retry-After` on a 429 is
honoured exactly, in place of the computed backoff.

```java
WagonClient wagon = WagonClient.builder("http://127.0.0.1:9200")
        .apiKey("id", "secret")
        .requestTimeout(Duration.ofSeconds(10))
        .retry(new RetryPolicy(4, 50, 5000))
        .build();
```

`raw(method, path, body, idempotent)` reaches anything this client does not
wrap, including the Elasticsearch-compatible surface. You say whether it is
safe to repeat, because the client cannot tell.

## The parts of Wagon worth reaching for

**Counters.** A column mutated in place: a like or a view costs no read, no
merge, no reindex and no commit, and it is read live during scoring. This is
the engine's reason to exist.

```java
wagon.counters("posts", "p1", List.of(CounterOp.incr("likes", 1)));
```

**Expression ranking.** A compiled expression over fast fields, live
counters, per-request parameters and `now()` replaces or combines the query's
score. No plugin, no sandboxed scripting language.

```java
wagon.search("posts", SearchRequest.of(
        Query.scriptScore(Query.match("body", "rust"),
                "score() * saturation(counter(\"likes\"), 50.0)"
                + " * exp(-0.0000000058 * (now() - field(\"created_at\")))"))
        .param("followed", List.of(7, 9, 12)));
```

**Collapse.** One hit per group, with `innerHits` returning the next few
within each — a feed of one post per author, in one request.

```java
wagon.search("posts", SearchRequest.of(Query.matchAll())
        .collapse(Collapse.on("author_id").innerHits(2)));
```

**`top_hits`.** The best documents in a bucket rather than a number about
them: the three newest per category, without N+1 round trips.

```java
wagon.search("posts", SearchRequest.of().size(0)
        .agg("by_category", Agg.terms("category", 10)
                .sub("best", Agg.topHits(3))));
```

**The versioned document store.** `get` is served from a map rather than the
index, so it is immediately consistent and does not wait for a commit.
`WriteOptions.ifVersion(v)` gives compare-and-set, and `ifVersion(0)` gives
create-if-absent.

## The API

`WagonClient` wraps the whole native `/v1` surface.

**Indices** — `listIndices`, `createIndex`, `getIndex`, `deleteIndex`,
`putSchema`, `refresh`.

**Documents** — `index`, `update`, `counters`, `delete`, `bulk`, `get`,
`mget`.

**Search** — `search`, `count`, `analyze`, `explain`.

**Named queries** — `listNamedQueries`, `putNamedQuery`, `runNamedQuery`,
`deleteNamedQuery`. A template holds the query, the ranking expression, the
collapse and the sort, so a ranking change ships by re-registering the
template rather than by releasing every client.

**Cluster** — `getRole`, `setRole`, `promote`, `getLogging`, `setLogging`,
`healthz`, `readyz`, `clusterHealth`, `metrics`.

**Snapshots** — `snapshot`, `listRepositories`, `putRepository`,
`getRepository`, `deleteRepository`, `backup`, `listBackups`,
`deleteBackup`, `restore`.

**Anything else** — `raw`.

`listIndices` returns names, not objects: the route answers
`{"indices": ["books", ...]}`. Call `getIndex` for a schema and its stats.

### Types

Builders, all of them chaining: `IndexSchema`, `FieldDef`, `CounterDef`,
`SearchRequest`, `Query`, `SortKey`, `Collapse`, `Highlight`, `Agg`,
`UpdateOp`, `CounterOp`, `BulkOp`, `WriteOptions`, `RetryPolicy`.

Records, all of them immutable: `IndexInfo`, `IndexStats`, `Acknowledged`,
`SearchResponse`, `Hit`, `CountResponse`, `WriteResponse`, `BulkResponse`,
`BulkItem`, `GetResponse`, `MgetResponse`, `AnalyzeResponse`,
`ExplainResponse`.

Each builder has a `raw` factory and a `with(key, value)` for a server newer
than this client. Each record keeps anything it does not model — a search's
`aggs` and an explain's `explanation` come back as plain maps and lists.

### JSON

`Json` is public, because that is what you get back. Objects decode to
`LinkedHashMap` in document order, arrays to `ArrayList`, and numbers to
`Long` when they are integers that fit and `Double` otherwise — a `version`
that came back as `3` must not become `3.0`, because the next `ifVersion`
would not match. `Json.asLong`, `asDouble`, `asString` and `asMap` cope with
whichever a field happened to be.

To use Jackson or Gson on top, serialise your own objects to a `Map` and pass
that, or hand `Json.encode` anything implementing `Json.Writable`.

### Threading

`WagonClient` is thread-safe and meant to be shared: one per server, for the
life of the process. It holds a connection pool, and a client that opens a
TCP connection per search spends longer in the handshake than Wagon spends
searching — a counter bump is 0.06 ms on the server's own benchmark, which is
less than a loopback connect.

The pool's size is the JDK's, tuned with
`-Djdk.httpclient.connectionPoolSize=N`. Pass your own `HttpClient` to
`builder(...).httpClient(...)` for a proxy, a custom `SSLContext` or a shared
executor; the client will not close one it did not make.

`close()` shuts down the thread pool this client created. Calling it is good
manners rather than a requirement: those threads are daemons, so a program
that forgets still exits.

## Development

```bash
mvn -B verify
```

Unit tests stub the HTTP layer with the JDK's own `com.sun.net.httpserver`,
so retries, `Retry-After`, status mapping and "this write must not be
repeated" are tested against a server that misbehaves on demand.

The integration suite lives beside them and skips itself when no server
answers:

```bash
# in a checkout of the server
cargo build --release -p wagon-server
./target/release/wagond --data-dir /tmp/wagon-java --addr 127.0.0.1:9200 \
  --engine tantivy --no-cost-limits

# then, here
WAGON_URL=http://127.0.0.1:9200 mvn -B verify
```

Every assertion in `IntegrationTest` exists because this client got that
thing wrong first. The unit tests check that the client sends what it meant
to send; only the integration suite checks that what it meant was right, and
all six differences listed above passed the unit tests before a live server
found them.

## Licence

Apache 2.0, the same as the server.

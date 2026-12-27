# Wagon clients

Client libraries for [Wagon](https://github.com/wagondb/wagondb), a search
engine for the case where the whole dataset fits on one machine. One client per
language, in one repository, so a change to the API is one pull request rather
than three.

| Language | Directory | Package | Registry |
| --- | --- | --- | --- |
| TypeScript / JavaScript | [`clients/typescript`](clients/typescript) | `@wagondb/client` | npm |
| Python | [`clients/python`](clients/python) | `wagon-client` | PyPI |
| Ruby | [`clients/ruby`](clients/ruby) | `wagon-client` | RubyGems |
| Go | [`clients/go`](clients/go) | `github.com/wagondb/wagon-clients/clients/go` | pkg.go.dev |
| Rust | [`clients/rust`](clients/rust) | `wagon-client` | crates.io |
| Java | [`clients/java`](clients/java) | `io.github.wagondb:wagon-client` | Maven Central |

Each client has its own README with install instructions, a worked example and a
complete API reference. Read that one; this page is about what they have in
common.

## What they cover

All six wrap the whole native `/v1` surface:

```
GET    /v1/indices                        list indices
PUT    /v1/indices/{index}                create from a schema
GET    /v1/indices/{index}                schema and stats
DELETE /v1/indices/{index}
PUT    /v1/indices/{index}/_schema        adopt a new shard placement

POST   /v1/indices/{index}/_doc           index a document
POST   /v1/indices/{index}/_update        field-level update, optional upsert
POST   /v1/indices/{index}/_counters      in-place counter ops
GET    /v1/indices/{index}/_doc/{id}      document-store read
DELETE /v1/indices/{index}/_doc/{id}
POST   /v1/indices/{index}/_mget
POST   /v1/indices/{index}/_bulk          newline-delimited operations
POST   /v1/indices/{index}/_refresh       commit now

POST   /v1/indices/{index}/_search
POST   /v1/indices/{index}/_count
POST   /v1/indices/{index}/_analyze
POST   /v1/indices/{index}/_explain

GET    /v1/q                              list named query templates
PUT    /v1/q/{name}                       register one
GET    /v1/q/{name}?...                   run it with parameters
DELETE /v1/q/{name}

GET    /v1/_cluster/role                  whether this node accepts writes
PUT    /v1/_cluster/role                  promote or demote without a restart
POST   /v1/_cluster/promote               take over shards whose leader is gone
GET    /v1/_logging
PUT    /v1/_logging                       change the log filter at runtime

POST   /v1/_snapshot                      take a local snapshot
GET    /v1/_snapshot                      list repositories
PUT    /v1/_snapshot/{repo}               register one
GET    /v1/_snapshot/{repo}
DELETE /v1/_snapshot/{repo}
PUT    /v1/_snapshot/{repo}/{name}        back up into it
GET    /v1/_snapshot/{repo}/_all          what is in it
DELETE /v1/_snapshot/{repo}/{name}
POST   /v1/_snapshot/{repo}/{name}/_restore

GET    /healthz                           liveness; never touches the engine
GET    /readyz                            readiness
GET    /_cluster/health                   cluster view, one probe per node
GET    /metrics                           Prometheus
```

The Elasticsearch-compatible surface — `/{index}/_search`, `/_bulk`,
`/_cat/*`, `/_search/scroll`, `/_index_template/*` and the rest — is reachable
through each client's escape hatch (`raw`) but is not wrapped. If you are using
Wagon through that surface you are probably using an existing Elasticsearch
client already, which is the point of it existing.

## What they have in common

**Connection reuse.** Every client holds a pool and keeps connections alive. A
client that opens a TCP connection per search spends longer in the handshake
than Wagon spends searching — a counter bump is 0.06 ms on the server's own
benchmark, which is less than a loopback connect. Pool size is configurable in
all of them.

**Typed errors.** The server answers every failure with
`{"error": {"type": "...", "message": "..."}}` and a status from its own
error-to-status table. Each client turns that into an exception class carrying
the server's `type`, the status, and the method and path that failed. Catch the
class; the `type` is the stable discriminant, not the status, because
`bad_request`, `schema`, `expr` and `query` are all 400. Go spells the same
idea as sentinel errors and `errors.Is`, and Rust as one `Error` enum.

**The same retry rule.** Retry reads and idempotent writes; never retry a write
that may already have been applied. Wagon applies every write as an event on an
ordered log, there is no idempotency key in the API, and a connection reset
cannot tell you whether the request arrived. Repeating an `incr` gives a number
that is wrong and that nothing afterwards will correct, so the client fails the
call instead. Backoff is exponential with full jitter; `Retry-After` on a 429 is
honoured. Each README lists exactly which calls are retried.

**Idiomatic, not transliterated.** TypeScript gets discriminated unions, real
generics and promises. Python gets type hints, a sync client and an async one
with the same methods. Ruby gets snake_case, `?` predicates, blocks and
Enumerators. Go gets `errors.Is` sentinels rather than an exception
hierarchy, functional options, `context.Context` on every call, and no
dependencies outside the standard library. Rust gets `async`, a `Result`
alias and a tagged `Query` enum. Java gets an exception hierarchy, chaining
builders, immutable records, and — like Go — no dependencies at all, because
a search client should not start an argument about which Jackson version
wins. They are the same API, not the same code shape.

## The parts of Wagon worth reaching for

These are the reasons to use Wagon rather than a generic search engine, so every
client makes them first-class.

**Counters.** A counter is a column mutated in place: a like or a view costs no
read, no merge, no reindex and no commit, and it is read live during scoring.
This is the engine's reason to exist.

```ts
await wagon.counters('posts', 'p1', [{ kind: 'incr', name: 'likes', by: 1 }]);
```

**Expression ranking.** A compiled expression over fast fields, live counters,
per-request parameters and `now()` replaces or combines the query's score. No
plugin, no scripting language with a sandbox.

```
score() * saturation(counter("likes"), 50.0)
       * exp(-0.0000000058 * (now() - field("created_at")))
       * (contains(param("followed"), field("author_id")) ? 1.6 : 1.0)
```

**Named queries.** The template holds the query, the ranking expression, the
collapse and the sort, so a ranking change ships by re-registering the template
rather than by releasing every client.

**Collapse.** One hit per group, with `inner_hits` returning the next few within
each group — a feed of one post per author, in one request.

**The versioned document store.** `GET /v1/indices/{i}/_doc/{id}` is served from
a map, not from the index, so it is immediately consistent and does not wait for
a commit. `if_version` on a write gives create-if-absent and compare-and-set.

## Development

Each client is self-contained and has its own toolchain:

```bash
cd clients/typescript && npm install && npm test
cd clients/python     && pip install -e ".[dev]" && pytest
cd clients/ruby       && bundle install && bundle exec rake test
cd clients/go         && go test ./...
cd clients/rust       && cargo test
cd clients/java       && mvn -B verify
```

Unit tests mock the HTTP layer. Every client also has an integration suite that
runs against a real server and skips itself when none is reachable:

```bash
# in a checkout of the server
cargo build --release -p wagon-server
./target/release/wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 \
  --engine tantivy --no-cost-limits

# then, in this repo
WAGON_URL=http://127.0.0.1:8099 npm test     # and pytest, rake test,
                                            # go test -tags integration,
                                            # cargo test, mvn verify
```

Every client's integration suite skips itself when no server answers, so one
command works either way. That is also the trap: a suite that silently skipped
is a suite that proved nothing. Each language's CI job starts a real `wagond`
before running it, and the clients in this repository have between them shipped
twenty wire-format mistakes that passed their unit tests and failed on first
contact with a live server, and had between them left three features of the
search body unreachable from five clients out of six.

Four of those came out of one audit, which took every variant of every tagged
union in the server's source and checked each client for it. What that found
was not a scatter of typos: it was that a feature no integration test exercises
does not work, reliably, in whichever client last added it. `doc_put` had the
wrong payload key in Rust and no constructor at all in Go. `trim_set` was
missing from a closed Rust enum, so it could not be sent. Vector search was
unreachable from four of the six clients — no way to declare the field, and in
TypeScript no way to spell the query either, because `Query` is a closed union.
None of it was hard to fix. All of it had shipped.

Widening the same audit from *which variants exist* to *which fields each
variant has* found six more, all in the Rust client, all in the query DSL.
`regexp` and `wildcard` carried `value` where the server wants `pattern`;
`script_score` and `script_filter` carried `script` where it wants `expr`;
`multi_match` carried a list of strings where it wanted objects — a form
the server itself learned to read in 1.7.0, after this was fixed. Those are
a 400 on every call against the servers that were current at the time — the client could not run a regexp, a wildcard, a
scripted score or a multi-field match at all. `const_score` was worse: it
carried `score` where the server wants `boost`, and because the server
drops an unread key rather than refusing it, the request returned 200 and
scored every hit 1.0 whatever constant you asked for. The client now has
one test that sends all twenty-six query variants to a live server and
checks the answers, which is the test that should have existed first.

The last pass of the audit asked a different question — not *is this field
spelled right* but *is this field here at all* — and found three parts of
the search body that only the Java client had: `highlight`, `rerank` and
`source_exclude`. Snippet highlighting and the second expression-scoring
pass are two of the engine's headline features, and in a typed client an
undeclared field is not awkward to set, it is a compile error. They are in
all six now, each with a test that asserts the rerank actually reordered
the hits, since a rerank that silently did nothing looks exactly like a
rerank that worked.

The same question put to the index schema found `analyzers` missing from
all six, and with it synonyms — the one thing in this engine that no
query option can stand in for, because the expansion happens when the
document is indexed rather than when it is searched. Nobody using any
client could declare that `notebook` and `laptop` mean the same thing.
That is now in all six too, with a test in each that searches for all
three words of a synonym group and checks a plain field alongside, so a
group that quietly did nothing would fail.

The last one is the worst of them, and it is about errors rather than
requests. `not_leader` and `version_conflict` are both 409s, and they
call for opposite recoveries. A version conflict means somebody else's
write landed and yours did not, so you re-read and decide again.
`not_leader` means *no* write landed — the record was discarded by every
node — so the same write is correct to send to the current leader, and
re-reading would show you nothing. No client had a type for `not_leader`.
In Rust it fell through to the status fallback and arrived as a
`VersionConflict`, whose own documentation tells you to re-read and
retry: the wrong instruction, in the client's own words, for a write that
definitely did not happen. All six now tell them apart, each with a test
asserting that neither is the other.

The matching rule: **a method with no integration test is a method that does
not work.** Not "might not" — the ones listed above did not, for their whole
existence, in a repository whose unit suites were green throughout.

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Versioning

Each client is versioned and released independently, by a tag of the form
`typescript-v0.1.0`, `python-v0.1.0`, `ruby-v0.1.0`, `go-v0.1.0`,
`rust-v0.1.0` or `java-v0.1.0`. A client's major version does not track the
server's.

## Licence

Apache 2.0, the same as the server. See [LICENSE](LICENSE).

# wagon-client

A Rust client for [wagond](https://github.com/wagondb/wagondb).

Async, built on `reqwest`. No unsafe code.

```toml
[dependencies]
wagon-client = "0.1"
tokio = { version = "1", features = ["full"] }
serde_json = "1"
```

## A round trip

```rust
use wagon_client::{Client, Field, IndexSchema, Query, SearchRequest, SortKey, WriteOptions};
use serde_json::json;

#[tokio::main]
async fn main() -> wagon_client::Result<()> {
    let wagon = Client::new("http://localhost:9200")?;

    wagon.create_index(
        "books",
        IndexSchema::new(
            "books",
            "id",
            vec![
                Field::new("id", "keyword"),
                Field::new("title", "text"),
                Field::new("year", "i64").fast(),
                Field::new("tags", "keyword").fast().multi(),
            ],
        ),
    )
    .await?;

    wagon.index_with(
        "books",
        json!({"id": "1", "title": "The Hobbit", "year": 1937, "tags": ["fantasy"]}),
        &WriteOptions::refresh(),
    )
    .await?;

    let found = wagon
        .search(
            "books",
            SearchRequest::new(Query::match_("title", "hobbit"))
                .size(10)
                .sort(SortKey::field("year", true)),
        )
        .await?;

    for hit in &found.hits {
        println!("{} {:?}", hit.id, hit.source);
    }
    Ok(())
}
```

## Wagon is not Elasticsearch on the wire

Most of the trouble in writing a client comes from assuming it is. Each of
these cost this client a failing test against a live server before it was
written down, and the types now make them hard to get wrong.

**A query is a tagged union.**

```json
{"type": "match", "field": "title", "text": "hobbit"}
```

not `{"match": {"title": "hobbit"}}`, which is a 400 `missing field 'type'`.
Use the [`Query`] constructors and you cannot write the wrong one.

**A bulk body is one tagged object per line**, not an action/source pair:

```json
{"op": "index", "doc": {"id": "1", "title": "a"}}
```

The two-line Elasticsearch form fails *every* line with `missing field 'op'`.

**An update is a list of operations**, not a replacement document:

```rust
# use wagon_client::UpdateOp;
# use serde_json::json;
let ops = vec![
    UpdateOp::set("title", "final"),
    UpdateOp::incr("views", 1.0),
    UpdateOp::append_unique("tags", vec![json!("rust")]),
];
```

**Sort direction is `desc: bool`, not `order: "desc"`.** This is the one to
watch: the server notes unread keys and drops them, so sending `order`
gives you ascending results, a 200, and no warning anywhere.

**A field that holds an array must say `multi`.** Otherwise indexing
`["a", "b"]` is a 400: *field `tags` is not multi-valued but got an array*.

**Counters are declared in the schema**, not created on first write:

```rust
# use wagon_client::{CounterDef, Field, IndexSchema};
let schema = IndexSchema::new("posts", "id", vec![Field::new("id", "keyword")])
    .counter(CounterDef::new("likes", "i64"));
```

Incrementing an undeclared counter is a 400 `unknown counter`.

**The stored document comes back as `source`.** `hit.source`, not
`hit.doc` — a client that reads the wrong one gets `None` everywhere and
no error at all.

**`stored` and `indexed` default to true, so only `false` is worth
sending.** Both are `Option<bool>` for that reason, and `Field::new` leaves
them unset. `.stored(false)` keeps a field searchable and out of every
response; `.indexed(false)` with `.fast()` gives a column you can sort,
aggregate and rank on without paying to index it. Before 1.7.0 an unstored
field did not survive `_update`, which rebuilt the document from what the
index stores; from 1.7.0 the update reads the document store instead and
the field survives.

**A `dense_vector` must be `fast` and must not be `multi`.** Its values are
read per candidate document while scoring, which is what a fast field is, and
it already holds many values:

```rust
# use wagon_client::Field;
let v = Field::new("embedding", "dense_vector").dims(768).fast();
```

**`doc_put` carries `value`, not `doc`.** `BulkOp::Index` is the one that
takes a `doc`; they sit next to each other and this client had them
swapped, so every `doc_put` it sent was refused with *missing field
`value`*. Use `BulkOp::doc_put`, which cannot get it wrong.

**Every query variant now carries the server's own keys**, and six of them
did not. `regexp` and `wildcard` took `value` where the server wants
`pattern`; `script_score` and `script_filter` took `script` where it wants
`expr`; `multi_match` took `Vec<String>` where it wanted `Vec<FieldBoost>`.
Those four were a 400 on every call. (From 1.7.0 the server also reads the
string form of a `multi_match` field; the other three are still wrong.) `const_score` took `score` where the
server wants `boost`, which was worse: the server drops an unread key, so
the request succeeded and every hit scored 1.0 whatever constant you
passed. And `term` had no `case_insensitive` at all. The constructors and
the chained setters now cover every field the server reads:

```rust
# use wagon_client::{FieldBoost, Query, ScoreMode};
let q = Query::multi_match(
    vec!["title".into(), FieldBoost::new("body").boost(0.5)],
    "hobbit",
)
.operator("and")
.fuzziness_auto(4, 8)
.tie_breaker(0.3);

let folded = Query::term("tag", "alpha").case_insensitive(true);
let ranked = Query::MatchAll
    .script_score("score() * (1.0 + saturation(counter("likes"), 50.0))")
    .mode(ScoreMode::Replace)
    .min_score(0.1);
```

`case_insensitive` needs the keyword declared `Field::new("tag",
"keyword").lowercase()`, which is what writes the folded copy it reads.
Without it the server refuses the query by name rather than quietly
answering case-sensitively.

## Errors

Every failure is a typed variant carrying the server's own explanation,
which it sends as `{"error": {"type": ..., "message": ...}}`.

```rust
use wagon_client::{Client, Error};

# async fn f(wagon: Client) {
match wagon.get("books", "1").await {
    Ok(doc) => println!("{:?}", doc.source),
    Err(Error::IndexNotFound(e)) => eprintln!("no such index: {}", e.reason),
    Err(Error::DocNotFound(_)) => eprintln!("no such document"),
    Err(Error::VersionConflict(_)) => eprintln!("somebody else wrote first"),
    Err(e) if e.is_retryable() => eprintln!("transient: {e}"),
    Err(e) => eprintln!("{e}"),
}
# }
```

`is_retryable` tells you whether sending the same request again could
plausibly work: a 400 never will, a 503 might. The client already retries
those itself.

## Concurrency and writes

`Client` is cheap to clone and clones share one connection pool, so build
one and keep it. Retries are on by default (two, with exponential backoff)
and apply only to failures that could succeed on a second try.

Two things about writes worth knowing:

- `WriteOptions::refresh()` makes a write visible to search before the call
  returns. It forces a commit, so it is for tests and for the rare write
  that must be readable immediately — not for a steady stream.
- **A bulk request answers 200 even when individual lines failed.** Check
  `response.errors` or `response.failures()`; checking only the HTTP status
  loses writes silently.

## Building and testing

```bash
cargo test                                             # unit tests, no server
wagond --data-dir /tmp/d --addr 127.0.0.1:9200 &
WAGON_URL=http://127.0.0.1:9200 cargo test --test integration
```

The integration tests are the ones that matter. The unit tests here pin the
JSON this client emits, and that is useful, but they cannot tell you the
server agrees — the Go client in this repository passed 42 unit tests and
then failed against a live server in four separate ways. Every wire-format
note above was found the same way.

## Licence

Apache-2.0.

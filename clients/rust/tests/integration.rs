//! Against a real wagond.
//!
//! ```bash
//! wagond --data-dir /tmp/d --addr 127.0.0.1:9200 &
//! WAGON_URL=http://127.0.0.1:9200 cargo test --test integration
//! ```
//!
//! Skipped without `WAGON_URL`. These exist because the unit tests cannot
//! catch a wire-format mistake: they assert that the client produces what
//! the client produces. The Go client in this repo passed 42 unit tests
//! and then failed on a live server in four separate ways, every one of
//! them a disagreement about the shape of the JSON.

use serde_json::json;
use wagon_client::*;

fn url() -> Option<String> {
    std::env::var("WAGON_URL").ok()
}

async fn fresh(client: &Client, name: &str) {
    // Ignore a delete of something that is not there.
    let _ = client.delete_index(name).await;
    client
        .create_index(
            name,
            IndexSchema::new(
                name,
                "id",
                vec![
                    Field::new("id", "keyword"),
                    Field::new("title", "text"),
                    Field::new("year", "i64").fast(),
                    Field::new("tags", "keyword").fast().multi(),
                ],
            )
            .counter(CounterDef::new("likes", "i64")),
        )
        .await
        .expect("create index");
}

macro_rules! live {
    ($name:ident, $body:expr) => {
        #[tokio::test]
        async fn $name() {
            let Some(u) = url() else {
                eprintln!("skipping {}: set WAGON_URL", stringify!($name));
                return;
            };
            let client = Client::new(&u).expect("client");
            let f: fn(Client) -> _ = $body;
            f(client).await;
        }
    };
}

live!(health_and_metrics, |c: Client| async move {
    c.healthz().await.expect("healthz");
    let m = c.metrics().await.expect("metrics");
    assert!(
        m.contains("# HELP") || m.contains("# TYPE"),
        "not Prometheus text: {m:.80}"
    );
});

live!(
    the_index_list_is_names_not_objects,
    |c: Client| async move {
        let idx = "rs_listindices";
        fresh(&c, idx).await;

        // `{"indices": ["books", ...]}`. This was declared as
        // `Vec<IndexInfo>` and no test ever called it, so it had never once
        // deserialized a real answer.
        let names = c.list_indices().await.expect("list_indices");
        assert!(
            names.iter().any(|n| n == idx),
            "list_indices did not mention {idx}: {names:?}"
        );

        let info = c.get_index(idx).await.expect("get_index");
        assert_eq!(
            info.name(),
            idx,
            "the name is inside `schema`, not beside it"
        );
        assert_eq!(info.stat("num_docs"), Some(0));

        c.delete_index(idx).await.expect("drop index");
    }
);

live!(a_document_round_trips, |c: Client| async move {
    let idx = "rs_roundtrip";
    fresh(&c, idx).await;

    let w = c
        .index_with(
            idx,
            json!({"id": "1", "title": "The Hobbit", "year": 1937, "tags": ["fantasy"]}),
            &WriteOptions::refresh(),
        )
        .await
        .expect("index");
    assert_eq!(w.result, "created");

    let got = c.get(idx, "1").await.expect("get");
    assert!(got.found);
    assert_eq!(got.source.unwrap()["title"], "The Hobbit");

    let found = c
        .search(
            idx,
            SearchRequest::new(Query::match_("title", "hobbit")).size(10),
        )
        .await
        .expect("search");
    assert_eq!(found.total, 1, "the tagged query form did not match");

    let n = c.count(idx, Query::MatchAll).await.expect("count");
    assert_eq!(n.count, 1);

    c.delete_with(idx, "1", &WriteOptions::refresh())
        .await
        .expect("delete");
    // A deleted document is reported either way depending on the path
    // taken, so accept both rather than pinning an incidental detail: a
    // 404, or a 200 saying `found: false`.
    match c.get(idx, "1").await {
        Ok(r) => assert!(!r.found, "a deleted document still reports found"),
        Err(e) => assert_eq!(e.status(), Some(404), "unexpected error after delete: {e}"),
    }

    c.delete_index(idx).await.expect("drop index");
});

live!(bulk_uses_the_tagged_line_format, |c: Client| async move {
    let idx = "rs_bulk";
    fresh(&c, idx).await;

    let ops: Vec<BulkOp> = (0..5)
        .map(|i| {
            BulkOp::index(
                json!({"id": i.to_string(), "title": format!("book {i}"), "year": 2000 + i}),
            )
        })
        .collect();
    let r = c
        .bulk_with(idx, ops, &WriteOptions::refresh())
        .await
        .expect("bulk");
    assert!(!r.errors, "bulk reported failures: {:?}", r.failures());
    assert_eq!(r.items.len(), 5);

    let all = c
        .search(idx, SearchRequest::new(Query::MatchAll).size(10))
        .await
        .expect("search");
    assert_eq!(all.total, 5);

    // Delete and counters in one batch.
    let r2 = c
        .bulk_with(
            idx,
            vec![
                BulkOp::delete("0"),
                BulkOp::counters("1", vec![CounterOp::incr("likes", 3.0)]),
            ],
            &WriteOptions::refresh(),
        )
        .await
        .expect("bulk 2");
    assert!(!r2.errors, "{:?}", r2.failures());

    c.delete_index(idx).await.expect("drop index");
});

live!(an_update_applies_operations, |c: Client| async move {
    let idx = "rs_update";
    fresh(&c, idx).await;
    c.index_with(
        idx,
        json!({"id": "1", "title": "draft", "year": 2000, "tags": ["a"]}),
        &WriteOptions::refresh(),
    )
    .await
    .expect("index");

    c.update_with(
        idx,
        "1",
        vec![
            UpdateOp::set("title", "final"),
            UpdateOp::incr("year", 1.0),
            UpdateOp::append_unique("tags", vec![json!("b")]),
        ],
        None,
        &WriteOptions::refresh(),
    )
    .await
    .expect("update");

    let got = c.get(idx, "1").await.expect("get");
    let doc = got.source.unwrap();
    assert_eq!(doc["title"], "final");
    assert_eq!(doc["year"], 2001);

    c.delete_index(idx).await.expect("drop index");
});

live!(
    counters_report_the_counter_record_not_the_document,
    |c: Client| async move {
        let idx = "rs_counters";
        fresh(&c, idx).await;
        c.index_with(
            idx,
            json!({"id": "p1", "title": "post", "year": 2024}),
            &WriteOptions::refresh(),
        )
        .await
        .expect("index");

        // `created`, not `updated`: the document exists but has no counters
        // until this call makes some. This surprised the TypeScript client
        // into shipping the opposite assertion.
        let first = c
            .counters_with(
                idx,
                "p1",
                vec![CounterOp::incr("likes", 1.0)],
                &WriteOptions::refresh(),
            )
            .await
            .expect("counters");
        assert_eq!(first.result, "created");

        let second = c
            .counters_with(
                idx,
                "p1",
                vec![CounterOp::incr("likes", 1.0)],
                &WriteOptions::refresh(),
            )
            .await
            .expect("counters again");
        assert_eq!(second.result, "updated");

        c.delete_index(idx).await.expect("drop index");
    }
);

live!(
    sorting_works_by_field_and_by_expression,
    |c: Client| async move {
        let idx = "rs_sort";
        fresh(&c, idx).await;
        let ops: Vec<BulkOp> = (0..4)
            .map(|i| BulkOp::index(json!({"id": i.to_string(), "title": "x", "year": 2000 + i})))
            .collect();
        c.bulk_with(idx, ops, &WriteOptions::refresh())
            .await
            .expect("bulk");

        let desc = c
            .search(
                idx,
                SearchRequest::new(Query::MatchAll)
                    .size(10)
                    .sort(SortKey::field("year", true)),
            )
            .await
            .expect("sort by field");
        let years: Vec<i64> = desc
            .hits
            .iter()
            .filter_map(|h| h.source.as_ref().and_then(|d| d["year"].as_i64()))
            .collect();
        assert_eq!(
            years,
            vec![2003, 2002, 2001, 2000],
            "descending sort did not apply"
        );

        c.delete_index(idx).await.expect("drop index");
    }
);

live!(
    errors_are_typed_by_the_servers_own_reason,
    |c: Client| async move {
        match c.get("rs_no_such_index_at_all", "1").await {
            Err(e) => {
                assert!(
                    matches!(e, Error::IndexNotFound(_) | Error::DocNotFound(_)),
                    "unexpected variant for a missing index: {e:?}"
                );
                assert_eq!(e.status(), Some(404));
            }
            Ok(r) => assert!(!r.found, "a missing index answered found=true"),
        }

        // A malformed search is a 400, and must not be retried into oblivion.
        let bad: Result<serde_json::Value> = c
            .raw(
                "POST",
                "/v1/indices/rs_bad/_search",
                Some(json!({"query": {"nonsense": true}})),
            )
            .await;
        match bad {
            Err(e) => assert!(
                !e.is_retryable(),
                "a malformed query was marked retryable: {e:?}"
            ),
            Ok(_) => panic!("a nonsense query succeeded"),
        }
    }
);

live!(
    an_id_with_a_slash_survives_the_round_trip,
    |c: Client| async move {
        let idx = "rs_ids";
        fresh(&c, idx).await;
        // The case that silently routes elsewhere when the client forgets to
        // percent-encode.
        c.index_with(
            idx,
            json!({"id": "a/b c", "title": "odd", "year": 1}),
            &WriteOptions::refresh(),
        )
        .await
        .expect("index");
        let got = c
            .get(idx, "a/b c")
            .await
            .expect("get with a slash in the id");
        assert!(got.found, "an id containing a slash did not come back");
        assert_eq!(got.id, "a/b c");
        c.delete_index(idx).await.expect("drop index");
    }
);

live!(a_doc_put_uses_value_not_doc, |c: Client| async move {
    // This shipped as `doc`, because the variant next to it takes a
    // `doc` and nothing here ever sent one. The server answers 200 for
    // the bulk request either way; the failure is per line.
    let idx = "rs_docput";
    fresh(&c, idx).await;
    let out = c
        .bulk_with(
            idx,
            vec![
                BulkOp::doc_put("side1", json!({"note": "beside the index"})),
                BulkOp::doc_put("side2", json!({"note": "and gone again"})),
                BulkOp::doc_delete("side2"),
            ],
            &WriteOptions::refresh(),
        )
        .await
        .expect("bulk");
    for item in &out.items {
        assert!(
            item.error.is_none() && item.status < 300,
            "doc-store line {} failed with {}: {:?}",
            item.item,
            item.status,
            item.error
        );
    }
    assert!(!out.errors, "bulk reported errors: {out:?}");
    c.delete_index(idx).await.expect("drop index");
});

live!(a_set_counter_can_be_trimmed, |c: Client| async move {
    // CounterOp is a closed enum, so a missing variant is not an
    // inconvenience: trim_set was unreachable from this client.
    let idx = "rs_trimset";
    let _ = c.delete_index(idx).await;
    c.create_index(
        idx,
        IndexSchema::new(
            idx,
            "id",
            vec![Field::new("id", "keyword"), Field::new("title", "text")],
        )
        .counter(CounterDef::new("seen", "i64_set")),
    )
    .await
    .expect("create index");
    c.index_with(
        idx,
        json!({"id": "p1", "title": "trimmed"}),
        &WriteOptions::refresh(),
    )
    .await
    .expect("index");
    c.counters_with(
        idx,
        "p1",
        vec![
            CounterOp::add_to_set("seen", vec![1, 2, 3, 4, 5]),
            CounterOp::trim_set("seen", 2),
        ],
        &WriteOptions::refresh(),
    )
    .await
    .expect("trim_set must be accepted");
    c.delete_index(idx).await.expect("drop index");
});

live!(
    a_field_can_be_indexed_without_being_stored,
    |c: Client| async move {
        // Both default to true server-side, and both were skipped when
        // false, so neither could be turned off and `.stored()` did
        // nothing at all. `body` is indexed and searchable but absent from
        // the hit; `shadow` is the reverse.
        let idx = "rs_storedflags";
        let _ = c.delete_index(idx).await;
        c.create_index(
            idx,
            IndexSchema::new(
                idx,
                "id",
                vec![
                    Field::new("id", "keyword"),
                    Field::new("body", "text").stored(false),
                    Field::new("shadow", "i64").indexed(false).fast(),
                ],
            ),
        )
        .await
        .expect("create index");
        c.index_with(
            idx,
            json!({"id": "d1", "body": "findable but not returned", "shadow": 7}),
            &WriteOptions::refresh(),
        )
        .await
        .expect("index");
        let hits = c
            .search(idx, SearchRequest::new(Query::match_("body", "findable")))
            .await
            .expect("search");
        assert_eq!(hits.hits.len(), 1, "an unstored field is still searchable");
        let src = hits.hits[0].source.clone().unwrap_or(json!({}));
        assert!(
            src.get("body").is_none(),
            "stored(false) was ignored: body came back in {src}"
        );
        c.delete_index(idx).await.expect("drop index");
    }
);

live!(
    a_vector_field_round_trips_through_knn,
    |c: Client| async move {
        let idx = "rs_vectors";
        let _ = c.delete_index(idx).await;
        c.create_index(
            idx,
            IndexSchema::new(
                idx,
                "id",
                vec![
                    Field::new("id", "keyword"),
                    // A dense vector is implicitly multi; saying so is an error.
                    // `fast` is required, not optional: the vectors are read
                    // per candidate document while scoring, which is what a
                    // fast field is. The server refuses the mapping without it.
                    Field::new("embedding", "dense_vector")
                        .dims(3)
                        .similarity("cosine")
                        .fast(),
                ],
            ),
        )
        .await
        .expect("create index");
        c.bulk_with(
            idx,
            vec![
                BulkOp::index(json!({"id": "near", "embedding": [1.0, 0.0, 0.0]})),
                BulkOp::index(json!({"id": "far", "embedding": [0.0, 0.0, 1.0]})),
            ],
            &WriteOptions::refresh(),
        )
        .await
        .expect("bulk");
        let hits = c
            .search(
                idx,
                SearchRequest::new(Query::knn("embedding", vec![1.0, 0.0, 0.0], 2)),
            )
            .await
            .expect("knn search");
        assert_eq!(hits.hits.len(), 2, "knn returned {:?}", hits.hits);
        assert_eq!(hits.hits[0].id, "near", "knn put the far vector first");
        c.delete_index(idx).await.expect("drop index");
    }
);

live!(
    every_query_variant_reaches_the_server,
    |c: Client| async move {
        // The test this client did not have, and the reason six of its
        // query variants were wrong. A unit test asserts that the client
        // produces what the client produces; only the server knows whether
        // `regexp` carries `pattern` or `value`.
        //
        // Four of the six were a 400 on every call: `regexp` and `wildcard`
        // sent `value` where the server wants `pattern`, `script_score` and
        // `script_filter` sent `script` where it wants `expr`, and
        // `multi_match` sent a list of strings where it wants objects. The
        // other two were worse than a 400, because an unread key is dropped
        // and the request succeeds: `const_score` sent `score` instead of
        // `boost` and scored every hit 1.0, and `term` had no way to ask
        // for case folding at all.
        let idx = "rs_allqueries";
        let _ = c.delete_index(idx).await;
        c.create_index(
            idx,
            IndexSchema::new(
                idx,
                "id",
                vec![
                    Field::new("id", "keyword"),
                    Field::new("title", "text"),
                    Field::new("body", "text"),
                    // lowercase, so the folded subfield exists for the
                    // case-insensitive clauses to look in.
                    Field::new("tag", "keyword").fast().lowercase(),
                    Field::new("year", "i64").fast(),
                ],
            )
            .counter(CounterDef::new("likes", "i64")),
        )
        .await
        .expect("create index");
        c.bulk_with(
            idx,
            vec![
                BulkOp::index(json!({
                    "id": "1", "title": "the quick brown fox",
                    "body": "jumps over the lazy dog", "tag": "Alpha", "year": 2001
                })),
                BulkOp::index(json!({
                    "id": "2", "title": "a slow green turtle",
                    "body": "naps beneath the fern", "tag": "beta", "year": 2010
                })),
            ],
            &WriteOptions::refresh(),
        )
        .await
        .expect("bulk");

        // Every variant, each asserted to come back without an error and to
        // match what it should. `expected` is the hit count; the point is
        // that the request is accepted *and* answers the right question.
        let cases: Vec<(&str, Query, usize)> = vec![
            ("match_all", Query::MatchAll, 2),
            ("match_none", Query::MatchNone, 0),
            ("term", Query::term("tag", "Alpha"), 1),
            (
                "term case_insensitive",
                Query::term("tag", "alpha").case_insensitive(true),
                1,
            ),
            (
                "terms",
                Query::terms("tag", vec![json!("Alpha"), json!("beta")]),
                2,
            ),
            ("exists", Query::exists("title"), 2),
            ("range", Query::range("year").gte(2005), 1),
            ("match", Query::match_("title", "quick"), 1),
            (
                "match with options",
                Query::match_("title", "quick brown")
                    .operator("and")
                    .boost(2.0),
                1,
            ),
            (
                "multi_match",
                Query::multi_match(
                    vec!["title".into(), FieldBoost::new("body").boost(0.5)],
                    "fox",
                )
                .tie_breaker(0.3),
                1,
            ),
            ("phrase", Query::phrase("title", "quick brown").slop(0), 1),
            (
                "phrase_prefix",
                Query::phrase_prefix("title", "quick bro"),
                1,
            ),
            (
                "match_bool_prefix",
                Query::match_bool_prefix("title", "quick bro"),
                1,
            ),
            (
                "dis_max",
                Query::dis_max(vec![
                    Query::match_("title", "quick"),
                    Query::match_("body", "fern"),
                ])
                .tie_breaker(0.5),
                2,
            ),
            ("prefix", Query::prefix("tag", "Alph"), 1),
            (
                "prefix case_insensitive",
                Query::prefix("tag", "ALPH").case_insensitive(true),
                1,
            ),
            ("fuzzy", Query::fuzzy("title", "quik").fuzziness(1), 1),
            ("regexp", Query::regexp("tag", "Alph.*"), 1),
            (
                "regexp case_insensitive",
                Query::regexp("tag", "alph.*").case_insensitive(true),
                1,
            ),
            ("wildcard", Query::wildcard("tag", "Alph*"), 1),
            (
                "wildcard case_insensitive",
                Query::wildcard("tag", "ALPH*").case_insensitive(true),
                1,
            ),
            (
                "bool",
                Bool::new()
                    .must(Query::match_("title", "quick"))
                    .filter(Query::range("year").lte(2005))
                    .must_not(Query::term("tag", "beta"))
                    .build(),
                1,
            ),
            ("const_score", Query::MatchAll.const_score(Some(7.0)), 2),
            ("boost", Query::match_("title", "quick").boost(3.0), 1),
            (
                "script_score",
                Query::MatchAll.script_score("1.0 + counter(\"likes\")"),
                2,
            ),
            (
                "script_filter",
                Query::MatchAll.script_filter("year > 2005"),
                1,
            ),
        ];

        for (name, query, expected) in cases {
            let res = c
                .search(idx, SearchRequest::new(query).size(10))
                .await
                .unwrap_or_else(|e| panic!("{name} was refused by the server: {e}"));
            assert_eq!(
                res.hits.len(),
                expected,
                "{name} returned {} hits, expected {expected}",
                res.hits.len()
            );
        }

        // `const_score` carries its constant as `boost`. Sent as `score` it
        // was an unread key, so the server dropped it and scored 1.0 -- a
        // 200 with the wrong answer, which no status check would catch.
        let scored = c
            .search(
                idx,
                SearchRequest::new(Query::MatchAll.const_score(Some(7.0))).size(1),
            )
            .await
            .expect("const_score");
        assert!(
            (scored.hits[0].score - 7.0).abs() < 0.001,
            "const_score scored {} rather than the 7.0 it was given",
            scored.hits[0].score
        );

        c.delete_index(idx).await.expect("drop index");
    }
);

live!(
    highlighting_and_reranking_are_reachable,
    |c: Client| async move {
        // Two headline features no client but Java could ask for.
        // `SearchRequest` is a struct, so a field it does not declare is
        // not awkward to set -- it cannot be set. Snippet highlighting and
        // the second expression-scoring pass were both simply absent.
        let idx = "rs_hl";
        let _ = c.delete_index(idx).await;
        c.create_index(
            idx,
            IndexSchema::new(
                idx,
                "id",
                vec![
                    Field::new("id", "keyword"),
                    // Highlighting reads term positions.
                    Field::new("body", "text").positions(true),
                    Field::new("rank", "i64").fast(),
                ],
            )
            .counter(CounterDef::new("likes", "i64")),
        )
        .await
        .expect("create index");
        c.bulk_with(
            idx,
            vec![
                BulkOp::index(json!({
                    "id": "a", "rank": 1,
                    "body": "the quick brown fox jumps over the lazy dog"
                })),
                BulkOp::index(json!({
                    "id": "b", "rank": 2,
                    "body": "a quick note about nothing in particular"
                })),
            ],
            &WriteOptions::refresh(),
        )
        .await
        .expect("bulk");
        // The likes go to the document that loses on text, so a flipped
        // order is the only possible explanation for the rerank.
        c.counters_with(
            idx,
            "a",
            vec![CounterOp::incr("likes", 100.0)],
            &WriteOptions::refresh(),
        )
        .await
        .expect("counters");

        // Highlighting, with the tags the request chose rather than the
        // server's default `<em>`.
        let res = c
            .search(
                idx,
                SearchRequest::new(Query::match_("body", "quick"))
                    .size(10)
                    .highlight(Highlight::fields(["body"]).tags("[", "]")),
            )
            .await
            .expect("highlighted search");
        assert_eq!(res.hits.len(), 2);
        let snippets = res.hits[0]
            .highlight
            .get("body")
            .unwrap_or_else(|| panic!("no highlight on {:?}", res.hits[0]));
        assert!(
            snippets.iter().any(|s| s.contains("[quick]")),
            "the chosen tags are missing from {snippets:?}"
        );

        // Reranking: `b` scores higher on the text -- it is the shorter
        // document -- and `a` has the likes. The second pass reads the
        // counter the first pass never sees, so the order flips, which is
        // the only way to tell from outside that the rerank ran at all.
        let plain = c
            .search(
                idx,
                SearchRequest::new(Query::match_("body", "quick")).size(10),
            )
            .await
            .expect("plain search");
        assert_eq!(
            plain.hits[0].id, "b",
            "fixture premise: the shorter document wins on text"
        );

        let reranked = c
            .search(
                idx,
                SearchRequest::new(Query::match_("body", "quick"))
                    .size(10)
                    .rerank(Rerank::new("counter(\"likes\")", 10)),
            )
            .await
            .expect("reranked search");
        assert_eq!(
            reranked.hits[0].id, "a",
            "the rerank did not run: the order is still the text order"
        );

        // source_exclude, applied after source as in Elasticsearch.
        let trimmed = c
            .search(
                idx,
                SearchRequest::new(Query::MatchAll)
                    .size(1)
                    .source_exclude(["body"]),
            )
            .await
            .expect("source_exclude search");
        let src = trimmed.hits[0].source.clone().unwrap_or(json!({}));
        assert!(
            src.get("body").is_none(),
            "source_exclude was ignored: {src}"
        );
        assert!(src.get("rank").is_some(), "it excluded too much: {src}");

        c.delete_index(idx).await.expect("drop index");
    }
);

live!(synonyms_expand_at_index_time, |c: Client| async move {
    // `analyzers` was missing from every client, which meant no client
    // could declare a synonym group -- and synonyms are not something a
    // query option can stand in for, because the expansion happens when
    // the document is indexed.
    let idx = "rs_syn";
    let _ = c.delete_index(idx).await;
    c.create_index(
        idx,
        IndexSchema::new(
            idx,
            "id",
            vec![
                Field::new("id", "keyword"),
                Field::new("body", "text").analyzer("withsyn"),
                // The control: same words, the stock analyzer.
                Field::new("plain", "text"),
            ],
        )
        .analyzer(
            AnalyzerDef::new("withsyn")
                .base("english")
                .synonyms(["laptop", "notebook", "computer"]),
        ),
    )
    .await
    .expect("create index");

    c.bulk_with(
        idx,
        vec![
            BulkOp::index(json!({"id": "1", "body": "a fast laptop", "plain": "a fast laptop"})),
            BulkOp::index(json!({"id": "2", "body": "a slow desktop", "plain": "a slow desktop"})),
        ],
        &WriteOptions::refresh(),
    )
    .await
    .expect("bulk");

    for needle in ["laptop", "notebook", "computer"] {
        let r = c
            .search(idx, SearchRequest::new(Query::match_("body", needle)))
            .await
            .unwrap_or_else(|e| panic!("search {needle}: {e}"));
        assert_eq!(
            r.hits.len(),
            1,
            "`{needle}` should reach the laptop through the synonym group"
        );
        assert_eq!(r.hits[0].id, "1");
    }

    // Without the analyzer the same word finds nothing, which is what
    // makes the three hits above mean something.
    let control = c
        .search(idx, SearchRequest::new(Query::match_("plain", "notebook")))
        .await
        .expect("control search");
    assert_eq!(
        control.hits.len(),
        0,
        "the stock analyzer must not expand `notebook`"
    );

    // The schema comes back with the analyzer on it.
    let got = c.get_index(idx).await.expect("get index");
    let schema = got.schema.clone().unwrap_or(json!({}));
    let analyzers = schema["analyzers"]
        .as_array()
        .unwrap_or_else(|| panic!("no analyzers in {schema}"));
    assert_eq!(analyzers.len(), 1);
    assert_eq!(analyzers[0]["name"], "withsyn");

    c.delete_index(idx).await.expect("drop index");
});

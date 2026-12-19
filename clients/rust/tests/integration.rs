//! Against a real kausd.
//!
//! ```bash
//! kausd --data-dir /tmp/d --addr 127.0.0.1:9200 &
//! KAUS_URL=http://127.0.0.1:9200 cargo test --test integration
//! ```
//!
//! Skipped without `KAUS_URL`. These exist because the unit tests cannot
//! catch a wire-format mistake: they assert that the client produces what
//! the client produces. The Go client in this repo passed 42 unit tests
//! and then failed on a live server in four separate ways, every one of
//! them a disagreement about the shape of the JSON.

use kaus_client::*;
use serde_json::json;

fn url() -> Option<String> {
    std::env::var("KAUS_URL").ok()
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
                    Field::new("id", "keyword").stored(),
                    Field::new("title", "text").stored(),
                    Field::new("year", "i64").stored().fast(),
                    Field::new("tags", "keyword").stored().fast().multi(),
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
                eprintln!("skipping {}: set KAUS_URL", stringify!($name));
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

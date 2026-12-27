//! Unit tests. These pin the **wire format**, which is the part a client
//! gets wrong.
//!
//! A test that asserts the client produces what the client produces is
//! worth nothing; the Go client in this repo passed 42 such tests and then
//! failed on a live server in four different ways. So these compare
//! against literal JSON written out by hand from the server's own Rust
//! types, and `integration.rs` runs the same calls against a real wagond.

use super::*;
use serde_json::json;

#[test]
fn a_query_serialises_as_a_tagged_union_not_an_elasticsearch_object() {
    let q = Query::match_("title", "hobbit");
    assert_eq!(
        serde_json::to_value(&q).unwrap(),
        json!({"type": "match", "field": "title", "text": "hobbit"}),
        "a query must carry `type`; {{\"match\": {{...}}}} is a 400"
    );
}

#[test]
fn every_query_variant_carries_its_type() {
    let cases: Vec<(Query, &str)> = vec![
        (Query::MatchAll, "match_all"),
        (Query::MatchNone, "match_none"),
        (Query::term("k", "v"), "term"),
        (Query::terms("k", vec![json!(1)]), "terms"),
        (Query::range("n").gte(1).lte(9), "range"),
        (Query::exists("k"), "exists"),
        (Query::match_("k", "v"), "match"),
        (Query::multi_match(vec!["a".into()], "v"), "multi_match"),
        (Query::phrase("k", "v"), "phrase"),
        (Query::prefix("k", "v"), "prefix"),
        (Query::fuzzy("k", "v"), "fuzzy"),
        (Query::regexp("k", "v"), "regexp"),
        (Query::wildcard("k", "v"), "wildcard"),
        (Query::knn("v", vec![0.1], 5), "knn"),
        (Bool::new().must(Query::MatchAll).build(), "bool"),
    ];
    for (q, want) in cases {
        let v = serde_json::to_value(&q).unwrap();
        assert_eq!(
            v.get("type").and_then(|t| t.as_str()),
            Some(want),
            "wrong or missing type in {v}"
        );
    }
}

#[test]
fn a_range_only_sends_the_bounds_it_was_given() {
    let v = serde_json::to_value(Query::range("year").gte(1900)).unwrap();
    assert_eq!(v, json!({"type": "range", "field": "year", "gte": 1900}));
    assert!(
        v.get("lte").is_none(),
        "an unset bound must not be sent as null"
    );
}

#[test]
fn a_bool_omits_the_clauses_it_has_none_of() {
    let v = serde_json::to_value(Bool::new().filter(Query::term("k", "v")).build()).unwrap();
    assert_eq!(
        v,
        json!({"type": "bool", "filter": [{"type": "term", "field": "k", "value": "v"}]})
    );
}

#[test]
fn an_update_is_a_list_of_tagged_operations_not_a_document() {
    let ops = vec![
        UpdateOp::set("title", "new"),
        UpdateOp::incr("views", 1.0),
        UpdateOp::unset("draft"),
        UpdateOp::trim("tags", 10),
    ];
    assert_eq!(
        serde_json::to_value(&ops).unwrap(),
        json!([
            {"kind": "set", "field": "title", "value": "new"},
            {"kind": "incr", "field": "views", "by": 1.0},
            {"kind": "unset", "field": "draft"},
            {"kind": "trim", "field": "tags", "max": 10}
        ])
    );
}

#[test]
fn counter_set_operations_carry_values_not_value() {
    // The singular/plural difference is real and easy to get wrong:
    // `set` and `incr` carry one number, the set operations carry a list.
    assert_eq!(
        serde_json::to_value(CounterOp::incr("likes", 2.0)).unwrap(),
        json!({"kind": "incr", "name": "likes", "by": 2.0})
    );
    assert_eq!(
        serde_json::to_value(CounterOp::set("likes", 7.0)).unwrap(),
        json!({"kind": "set", "name": "likes", "value": 7.0})
    );
    assert_eq!(
        serde_json::to_value(CounterOp::add_to_set("seen", vec![1, 2])).unwrap(),
        json!({"kind": "add_to_set", "name": "seen", "values": [1, 2]})
    );
}

#[test]
fn a_bulk_line_is_one_tagged_object_not_an_action_source_pair() {
    let op = BulkOp::index(json!({"id": "1", "title": "a"}));
    assert_eq!(
        serde_json::to_value(&op).unwrap(),
        json!({"op": "index", "doc": {"id": "1", "title": "a"}}),
        "the Elasticsearch action/source pair fails every line with `missing field op`"
    );
    assert_eq!(
        serde_json::to_value(BulkOp::delete("7")).unwrap(),
        json!({"op": "delete", "id": "7"})
    );
    assert_eq!(
        serde_json::to_value(BulkOp::counters("7", vec![CounterOp::incr("n", 1.0)])).unwrap(),
        json!({"op": "counters", "id": "7", "ops": [{"kind": "incr", "name": "n", "by": 1.0}]})
    );
}

#[test]
fn a_sort_uses_desc_not_order_and_always_names_a_field() {
    // Both halves of this were wrong in the first version of this client
    // and only a live server noticed.
    //
    // `order: "desc"` is the Elasticsearch spelling. The server reads
    // `desc`, and it does not reject the unknown key -- it notes unread
    // keys and drops them -- so the query succeeds, sorts ascending, and
    // reports nothing. A silently wrong answer is worse than a 400, which
    // is why this test compares the whole object rather than one field.
    let f = serde_json::to_value(SortKey::field("year", true)).unwrap();
    assert_eq!(f, json!({"field": "year", "desc": true}));
    assert!(
        f.get("order").is_none(),
        "`order` is the Elasticsearch key and is ignored"
    );

    // Ascending is the default, so `desc` is simply absent.
    assert_eq!(
        serde_json::to_value(SortKey::field("year", false)).unwrap(),
        json!({"field": "year"})
    );

    // `field` is required even when `expr` carries the real instruction.
    assert_eq!(
        serde_json::to_value(SortKey::expr("counter(\"likes\")", true)).unwrap(),
        json!({"field": "_expr", "desc": true, "expr": "counter(\"likes\")"})
    );
    assert_eq!(
        serde_json::to_value(SortKey::score()).unwrap(),
        json!({"field": "_score", "desc": true})
    );
}

#[test]
fn a_field_that_holds_an_array_says_so() {
    // Indexing `["a","b"]` into a field without this is a 400: *field
    // `tags` is not multi-valued but got an array*.
    assert_eq!(
        serde_json::to_value(Field::new("tags", "keyword").multi()).unwrap(),
        json!({"name": "tags", "type": "keyword", "multi": true})
    );
    assert!(
        serde_json::to_value(Field::new("tags", "keyword"))
            .unwrap()
            .get("multi")
            .is_none(),
        "a single-valued field should not send multi: false"
    );
}

#[test]
fn stored_and_indexed_are_only_sent_when_set() {
    // Both default to true server-side, so the only value worth sending is
    // false. This was a plain `bool` skipped when false, which meant it was
    // unsendable either way: `.stored()` set true and the field was omitted
    // and defaulted to true, and leaving it alone omitted it and also got
    // true. Nothing a caller did could turn either off.
    let plain = serde_json::to_value(Field::new("body", "text")).unwrap();
    assert!(plain.get("stored").is_none(), "{plain}");
    assert!(plain.get("indexed").is_none(), "{plain}");

    let hidden = serde_json::to_value(Field::new("body", "text").stored(false)).unwrap();
    assert_eq!(hidden["stored"], json!(false), "{hidden}");

    let unsearchable = serde_json::to_value(Field::new("n", "i64").indexed(false).fast()).unwrap();
    assert_eq!(unsearchable["indexed"], json!(false), "{unsearchable}");
    assert_eq!(unsearchable["fast"], json!(true), "{unsearchable}");
}

#[test]
fn a_vector_field_carries_its_dims_and_similarity() {
    let v = serde_json::to_value(
        Field::new("embedding", "dense_vector")
            .dims(768)
            .similarity("dot_product")
            .fast(),
    )
    .unwrap();
    assert_eq!(
        v,
        json!({
            "name": "embedding",
            "type": "dense_vector",
            "dims": 768,
            "similarity": "dot_product",
            "fast": true
        }),
        "a dense_vector must carry dims and must not carry multi"
    );
}

#[test]
fn every_counter_op_has_its_own_shape() {
    // trim_set was missing from the enum, and `CounterOp` is closed, so it
    // was not merely inconvenient to send -- it could not be sent.
    assert_eq!(
        serde_json::to_value(CounterOp::trim_set("seen", 100)).unwrap(),
        json!({"kind": "trim_set", "name": "seen", "max": 100})
    );
    assert_eq!(
        serde_json::to_value(CounterOp::add_to_set("seen", vec![1, 2])).unwrap(),
        json!({"kind": "add_to_set", "name": "seen", "values": [1, 2]})
    );
}

#[test]
fn every_query_variant_uses_the_servers_own_key() {
    // Six of these were guessed and none were ever sent to a server. Four
    // were a 400 on every call; `const_score` was a 200 that silently
    // scored 1.0, and `multi_match` sent strings where the server wants
    // objects. Pinned here as well as in the integration suite, so a
    // rename has to be deliberate.
    let v = |q: Query| serde_json::to_value(q).unwrap();

    assert_eq!(
        v(Query::regexp("tag", "a.*")),
        json!({"type": "regexp", "field": "tag", "pattern": "a.*"}),
        "regexp carries `pattern`, not `value`"
    );
    assert_eq!(
        v(Query::wildcard("tag", "a*")),
        json!({"type": "wildcard", "field": "tag", "pattern": "a*"}),
        "wildcard carries `pattern`, not `value`"
    );
    assert_eq!(
        v(Query::MatchAll.script_score("1.0")),
        json!({"type": "script_score", "query": {"type": "match_all"}, "expr": "1.0"}),
        "script_score carries `expr`, not `script`"
    );
    assert_eq!(
        v(Query::MatchAll.script_filter("true")),
        json!({"type": "script_filter", "query": {"type": "match_all"}, "expr": "true"}),
        "script_filter carries `expr`, not `script`"
    );
    assert_eq!(
        v(Query::MatchAll.const_score(Some(7.0))),
        json!({"type": "const_score", "query": {"type": "match_all"}, "boost": 7.0}),
        "const_score carries `boost`, not `score`"
    );
    assert_eq!(
        v(Query::multi_match(
            vec!["title".into(), FieldBoost::new("body").boost(0.5)],
            "fox"
        )),
        json!({
            "type": "multi_match",
            "fields": [{"field": "title"}, {"field": "body", "boost": 0.5}],
            "text": "fox"
        }),
        "multi_match takes objects, not bare strings"
    );
    assert_eq!(
        v(Query::term("tag", "a").case_insensitive(true)),
        json!({"type": "term", "field": "tag", "value": "a", "case_insensitive": true})
    );
    // ...and the flag is omitted when it is not asked for.
    assert_eq!(
        v(Query::term("tag", "a")),
        json!({"type": "term", "field": "tag", "value": "a"})
    );
}

#[test]
fn a_doc_put_sends_value_not_doc() {
    // The key `index` uses is `doc`; the key this one uses is `value`. They
    // sit next to each other in the enum and this one shipped wrong, so it
    // is pinned here as well as in the integration suite.
    let v = serde_json::to_value(BulkOp::doc_put("k", json!({"a": 1}))).unwrap();
    assert_eq!(v["op"], json!("doc_put"));
    assert_eq!(v["value"], json!({"a": 1}));
    assert!(v.get("doc").is_none(), "doc_put sent a `doc` key: {v}");
    assert!(v.get("if_version").is_none(), "{v}");
}

#[test]
fn a_search_request_omits_what_was_not_set() {
    let v = serde_json::to_value(SearchRequest::new(Query::MatchAll).size(5)).unwrap();
    assert_eq!(v, json!({"query": {"type": "match_all"}, "size": 5}));
    assert!(v.get("from").is_none());
    assert!(v.get("sort").is_none());
}

#[test]
fn a_schema_round_trips() {
    let s = IndexSchema::new(
        "books",
        "id",
        vec![
            Field::new("id", "keyword"),
            Field::new("year", "i64").fast(),
        ],
    );
    let v = serde_json::to_value(&s).unwrap();
    assert_eq!(
        v,
        json!({
            "name": "books",
            "id_field": "id",
            "fields": [
                {"name": "id", "type": "keyword"},
                {"name": "year", "type": "i64", "fast": true}
            ]
        })
    );
    assert_eq!(s.id_field, "id", "id_field must name one of the fields");
}

#[test]
fn path_segments_are_percent_encoded() {
    // A document id may hold a slash or a space. Unencoded, `a/b` routes
    // somewhere else entirely -- and a slash is the dangerous case,
    // because it changes the path's shape rather than failing to parse.
    assert_eq!(Client::seg("a/b"), "a%2Fb");
    assert_eq!(Client::seg("my index"), "my%20index");
    assert_eq!(Client::seg("plain-id_1.2~x"), "plain-id_1.2~x");
    assert_eq!(Client::seg("a?b&c=d"), "a%3Fb%26c%3Dd");
}

#[test]
fn errors_are_read_out_of_the_envelope_the_server_actually_sends() {
    // wagond wraps the detail: {"error": {"type": ..., "message": ...}}.
    // Reading `type`/`reason` off the top level is the Elasticsearch
    // shape; it parses fine and yields two empty strings, so the client
    // reports "HTTP 400" while the server was saying exactly what broke.
    let body = r#"{"error":{"type":"bad_request","message":"field `tags` is not multi-valued but got an array"}}"#;
    let e = Error::from_response(400, body.into(), None);
    assert!(matches!(e, Error::BadRequest(_)));
    let api = e.api().unwrap();
    assert_eq!(api.r#type, "bad_request");
    assert_eq!(
        api.reason,
        "field `tags` is not multi-valued but got an array"
    );

    let e = Error::from_response(
        404,
        r#"{"error":{"type":"index_not_found","message":"no such index"}}"#.into(),
        None,
    );
    assert!(matches!(e, Error::IndexNotFound(_)));
    assert_eq!(e.api().unwrap().reason, "no such index");

    // Two different 404s are two different things to handle, and only the
    // body tells them apart.
    let d = Error::from_response(
        404,
        r#"{"error":{"type":"document_not_found"}}"#.into(),
        None,
    );
    assert!(matches!(d, Error::DocNotFound(_)));

    // A flat body still works, for a proxy that rewrites the envelope.
    let flat = Error::from_response(
        404,
        r#"{"type":"index_not_found","reason":"gone"}"#.into(),
        None,
    );
    assert!(matches!(flat, Error::IndexNotFound(_)));
    assert_eq!(flat.api().unwrap().reason, "gone");

    // No body at all still produces the status-based variant.
    assert!(matches!(
        Error::from_response(404, String::new(), None),
        Error::DocNotFound(_)
    ));
}

#[test]
fn only_some_failures_are_worth_retrying() {
    let bad = Error::from_response(400, "{}".into(), None);
    assert!(
        !bad.is_retryable(),
        "a 400 is not retryable however often you send it"
    );
    assert!(Error::from_response(503, "{}".into(), None).is_retryable());
    assert!(Error::from_response(504, "{}".into(), None).is_retryable());
    assert!(Error::from_response(429, "{}".into(), Some(3)).is_retryable());
    assert!(!Error::from_response(409, "{}".into(), None).is_retryable());
}

#[test]
fn a_rate_limit_keeps_the_servers_advice() {
    let e = Error::from_response(429, "{}".into(), Some(5));
    match e {
        Error::TooManyRequests { retry_after, .. } => assert_eq!(retry_after, Some(5)),
        other => panic!("wrong variant: {other:?}"),
    }
}

#[test]
fn write_options_become_query_parameters() {
    assert!(WriteOptions::default().query().is_empty());
    assert_eq!(
        WriteOptions::refresh().query(),
        vec![("refresh", "true".to_string())]
    );
    assert_eq!(
        WriteOptions::if_version(3).query(),
        vec![("if_version", "3".to_string())]
    );
}

#[test]
fn a_bulk_response_reports_its_failures() {
    let r: BulkResponse = serde_json::from_value(json!({
        "errors": true,
        "items": [
            {"id": "1", "result": "created"},
            {"id": "2", "error": {"type": "bad_request"}}
        ]
    }))
    .unwrap();
    assert!(r.errors);
    assert_eq!(r.failures().len(), 1);
    assert_eq!(r.failures()[0].id, "2");
}

#[test]
fn the_base_url_loses_a_trailing_slash() {
    let c = Client::builder("http://localhost:9200/").build().unwrap();
    assert_eq!(c.url("/healthz"), "http://localhost:9200/healthz");
}

#[test]
fn a_not_leader_409_is_not_a_version_conflict() {
    use crate::error::Error;
    // Both are 409. A version conflict means somebody else's write landed
    // and yours did not, so you re-read and decide again. `not_leader`
    // means *no* write landed anywhere, so the same request is correct to
    // send again -- and re-reading would show nothing new. Until the type
    // was mapped, the status fallback turned it into a VersionConflict
    // and handed the caller exactly the wrong instruction.
    let body = r#"{"error":{"type":"not_leader",
        "message":"this node is no longer the leader of shard `t`. The write was NOT applied"}}"#;
    match Error::from_response(409, body.to_string(), None) {
        Error::NotLeader(e) => {
            assert!(e.reason.contains("NOT applied"), "{e:?}");
        }
        other => panic!("not_leader became {other:?}"),
    }

    let conflict = r#"{"error":{"type":"version_conflict","message":"version 3 != 4"}}"#;
    assert!(matches!(
        Error::from_response(409, conflict.to_string(), None),
        Error::VersionConflict(_)
    ));

    // And the retry advice differs, which is the whole reason to tell
    // them apart.
    assert!(Error::from_response(409, body.to_string(), None).is_retryable());
    assert!(!Error::from_response(409, conflict.to_string(), None).is_retryable());
}

#[test]
fn a_stored_query_404_is_its_own_thing() {
    use crate::error::Error;
    let body = r#"{"error":{"type":"query_not_found","message":"no stored query `q`"}}"#;
    assert!(matches!(
        Error::from_response(404, body.to_string(), None),
        Error::QueryNotFound(_)
    ));
}

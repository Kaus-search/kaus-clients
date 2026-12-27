"""Integration tests against a real ``wagond``.

Skipped unless one is reachable. Point ``WAGON_URL`` at it; the default is
``http://127.0.0.1:8099``.

    wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 \
          --engine tantivy --no-cost-limits
"""

from __future__ import annotations

import os
import time

import pytest

from wagon_client import (
    AsyncClient,
    Client,
    DocNotFound,
    IndexNotFound,
    WagonAPIError,
    analyzer,
    counter,
    field,
    incr,
)

URL = os.environ.get("WAGON_URL", "http://127.0.0.1:8099")


def _reachable() -> bool:
    try:
        with Client(URL, timeout=1.0, retry=__import__("wagon_client").RetryPolicy(retries=0)) as c:
            c.health()
        return True
    except Exception:
        return False


pytestmark = pytest.mark.skipif(not _reachable(), reason=f"no wagond at {URL}")

SCHEMA = {
    "id_field": "id",
    "commit_interval_ms": 200,
    "fields": [
        field("id", "keyword", fast=True),
        field("title", "text", analyzer="standard", positions=True),
        field("author_id", "keyword", fast=True),
        field("created_at", "date", fast=True),
        field("published", "bool", fast=True),
    ],
    "counters": [counter("likes", "i64", 0), counter("liked_by", "i64_set")],
}


@pytest.fixture(scope="module")
def wagon():
    name = f"py_sdk_{int(time.time() * 1000)}"
    with Client(URL, max_connections=4) as client:
        client.create_index(name, SCHEMA)
        try:
            yield client, name
        finally:
            client.delete_index(name)


def test_create_is_a_noop_when_the_schema_is_identical(wagon):
    client, index = wagon
    again = client.create_index(index, SCHEMA)
    assert again["created"] is False
    assert index in client.list_indices()
    assert client.index_exists(index)
    assert not client.index_exists(index + "_nope")


def test_index_and_search(wagon):
    client, index = wagon
    ack = client.index_document(
        index,
        {
            "id": "p1",
            "title": "Hello world",
            "author_id": "a1",
            "created_at": 1765000000000,
            "published": True,
        },
        refresh=True,
    )
    assert ack["result"] == "created"
    assert ack["version"] == 1

    found = client.search(
        index,
        {"query": {"type": "match", "field": "title", "text": "hello"}, "source": ["title"]},
    )
    assert found["total"] == 1
    assert found["hits"][0]["source"]["title"] == "Hello world"


def test_a_counter_changes_the_ranking_without_a_reindex(wagon):
    client, index = wagon
    client.index_document(
        index,
        {
            "id": "p2",
            "title": "Hello again",
            "author_id": "a2",
            "created_at": 1765000500000,
            "published": True,
        },
        refresh=True,
    )
    client.counters(index, "p2", [incr("likes", 100)])

    # No refresh: counters are read live during scoring.
    ranked = client.search(
        index,
        {
            "query": {
                "type": "script_score",
                "query": {"type": "match", "field": "title", "text": "hello"},
                "expr": 'score() * saturation(counter("likes"), 50.0)',
                "mode": "replace",
            }
        },
    )
    assert ranked["hits"][0]["id"] == "p2"
    assert ranked["hits"][0]["score"] > ranked["hits"][1]["score"]


def test_counter_sets_and_params_reach_the_expression(wagon):
    client, index = wagon
    client.counters(index, "p1", [{"kind": "add_to_set", "name": "liked_by", "values": [7, 9]}])
    out = client.search(
        index,
        {
            "query": {
                "type": "script_filter",
                "query": {"type": "match_all"},
                "expr": 'contains(counter("liked_by"), param("viewer"))',
            },
            "params": {"viewer": 7},
        },
    )
    assert [h["id"] for h in out["hits"]] == ["p1"]


def test_update_and_upsert(wagon):
    client, index = wagon
    out = client.update(
        index,
        "p3",
        [{"kind": "set", "field": "title", "value": "Third"}],
        upsert={
            "id": "p3",
            "title": "Third",
            "author_id": "a1",
            "created_at": 1765001000000,
            "published": False,
        },
        refresh=True,
    )
    assert out["result"] == "created"
    client.update(index, "p3", [{"kind": "set", "field": "published", "value": True}], refresh=True)
    assert client.get_document(index, "p3")["source"]["published"] is True


def test_bulk_reports_a_result_per_item(wagon):
    client, index = wagon
    out = client.bulk(
        index,
        [
            {"op": "index", "doc": {"id": "b1", "title": "Bulk one", "author_id": "a3", "created_at": 1, "published": True}},
            {"op": "index", "doc": {"id": "b2", "title": "Bulk two", "author_id": "a3", "created_at": 2, "published": True}},
            {"op": "counters", "id": "b1", "ops": [incr("likes", 5)]},
        ],
        refresh=True,
    )
    assert out["errors"] is False
    assert [i["item"] for i in out["items"]] == [0, 1, 2]


def test_bulk_fails_one_item_without_failing_the_batch(wagon):
    client, index = wagon
    out = client.bulk(
        index,
        [
            {"op": "index", "doc": {"id": "ok1", "title": "Fine", "author_id": "a4", "created_at": 3, "published": True}},
            {"op": "index", "doc": {"id": "bad", "title": "Wrong type", "author_id": "a4", "created_at": "not-a-date", "published": True}},
        ],
        refresh=True,
    )
    assert out["errors"] is True
    assert out["items"][0].get("error") is None
    assert out["items"][1]["error"]["type"]


def test_count_mget_and_the_document_store(wagon):
    client, index = wagon
    assert client.count(index, {"type": "term", "field": "published", "value": True})["count"] >= 3

    many = client.mget(index, ["p1", "missing"])
    assert many["docs"][0]["found"] is True
    assert many["docs"][1]["found"] is False

    assert client.try_get_document(index, "missing") is None
    with pytest.raises(DocNotFound):
        client.get_document(index, "missing")


def test_collapse_and_aggregations(wagon):
    client, index = wagon
    collapsed = client.search(
        index,
        {
            "query": {"type": "match_all"},
            "collapse": {"field": "author_id", "inner_hits": 2},
            "size": 10,
            "source": ["author_id"],
        },
    )
    authors = [h["source"]["author_id"] for h in collapsed["hits"]]
    assert len(set(authors)) == len(authors)

    agg = client.search(
        index,
        {
            "query": {"type": "match_all"},
            "size": 0,
            "aggs": {
                "by_author": {"type": "terms", "field": "author_id", "size": 10},
                "authors": {"type": "cardinality", "field": "author_id"},
            },
        },
    )
    assert "by_author" in agg["aggs"]
    assert "authors" in agg["aggs"]


def test_analyze_and_explain(wagon):
    client, index = wagon
    tokens = client.analyze(index, "Hello World", field="title")
    assert [t["token"] for t in tokens["tokens"]] == ["hello", "world"]

    why = client.explain(index, "p1", query={"type": "match", "field": "title", "text": "hello"})
    assert why["matched"] is True


def test_named_queries(wagon):
    client, index = wagon
    name = f"{index}_feed"
    client.put_named_query(
        name,
        {
            "index": index,
            "description": "engagement ranking",
            "defaults": {"boost": 1},
            "template": {
                "index": index,
                "query": {
                    "type": "script_score",
                    "query": {"type": "match_all"},
                    "expr": 'saturation(counter("likes"), 50.0) * param("boost")',
                    "mode": "replace",
                },
                "size": 5,
            },
        },
    )
    assert any(q["name"] == name for q in client.list_named_queries())
    assert client.run_named_query(name, {"boost": 2})["hits"]
    assert client.delete_named_query(name)["deleted"] is True


def test_scan_pages_with_a_cursor(wagon):
    client, index = wagon
    ids = [hit["id"] for hit in client.scan(index, {"query": {"type": "match_all"}}, page_size=2)]
    assert len(ids) >= 5
    assert len(set(ids)) == len(ids)


def test_errors_carry_the_server_type(wagon):
    client, index = wagon
    with pytest.raises(IndexNotFound):
        client.search(index + "_nope")

    with pytest.raises(WagonAPIError) as caught:
        client.index_document(index, {"id": "p1"}, if_version=0)
    assert caught.value.status == 409

    with pytest.raises(WagonAPIError) as caught:
        client.search(
            index,
            {"query": {"type": "script_score", "query": {"type": "match_all"}, "expr": "nope("}},
        )
    assert caught.value.status == 400


def test_operations(wagon):
    client, _index = wagon
    assert client.health()["status"] == "ok"
    assert client.ready()["ready"] is True
    assert client.cluster_health()["status"] == "green"
    assert client.get_role()["role"] in ("leader", "follower")

    level = client.get_logging()["level"]
    client.set_logging("debug")
    assert client.get_logging()["level"] == "debug"
    client.set_logging(level)

    assert "# HELP" in client.metrics() or "# TYPE" in client.metrics()


def test_delete_and_snapshot(wagon):
    client, index = wagon
    assert client.delete_document(index, "b2", refresh=True)["result"] == "deleted"
    assert client.try_get_document(index, "b2") is None
    assert client.snapshot()["snapshot"]


async def test_the_async_client_against_a_real_server(wagon):
    _client, index = wagon
    async with AsyncClient(URL) as client:
        out = await client.search(index, {"query": {"type": "match_all"}, "size": 1})
        assert out["total"] >= 1
        assert (await client.health())["status"] == "ok"
        got = [hit["id"] async for hit in client.scan(index, page_size=2)]
        assert len(got) >= 1


def test_the_escape_hatch_reaches_the_elasticsearch_surface(wagon):
    client, index = wagon
    es = client.raw("POST", f"/{index}/_search", json={"query": {"match_all": {}}}, idempotent=True)
    assert es["hits"]["total"]["value"] >= 1

    # `_cat` is plain text, so it needs raw_text rather than raw.
    cat = client.raw_text("GET", "/_cat/health", idempotent=True)
    assert "green" in cat or "yellow" in cat or "red" in cat


def test_a_dense_vector_field_round_trips_through_knn():
    """Vector search, which the typed ``FieldDef`` could not describe.

    ``Query`` here is a plain mapping, so ``knn`` was always *sendable*; it
    was the schema that could not be written down. ``dense_vector`` was not
    in the type's ``Literal`` and ``dims`` was not one of its keys, so a
    project running mypy -- which this client's own CI does -- could not
    declare the field it needed.
    """
    if not _reachable():
        pytest.skip(f"no wagond at {URL}")
    index = f"py_vec_{int(time.time() * 1000)}"
    with Client(URL) as client:
        client.create_index(
            index,
            {
                "id_field": "id",
                "fields": [
                    field("id", "keyword"),
                    # fast is required, not optional: the vectors are read
                    # per candidate document while scoring.
                    field("embedding", "dense_vector", fast=True, dims=3, similarity="cosine"),
                ],
            },
        )
        try:
            client.bulk(
                index,
                [
                    {"op": "index", "doc": {"id": "near", "embedding": [1.0, 0.0, 0.0]}},
                    {"op": "index", "doc": {"id": "far", "embedding": [0.0, 0.0, 1.0]}},
                ],
                refresh=True,
            )
            out = client.search(
                index,
                {"query": {"type": "knn", "field": "embedding", "vector": [1.0, 0.0, 0.0], "k": 2}},
            )
            assert len(out["hits"]) == 2
            assert out["hits"][0]["id"] == "near", "knn put the far vector first"
        finally:
            client.delete_index(index)


def test_a_field_can_be_indexed_without_being_stored():
    """``stored=False`` keeps a field searchable and out of the response.

    The server accepted the flag, recorded it in the mapping and returned
    the field anyway, in every client, because it was never applied on the
    read path. This is the client-side half of that fix.
    """
    if not _reachable():
        pytest.skip(f"no wagond at {URL}")
    index = f"py_stored_{int(time.time() * 1000)}"
    with Client(URL) as client:
        client.create_index(
            index,
            {
                "id_field": "id",
                "fields": [
                    field("id", "keyword"),
                    field("body", "text", stored=False),
                ],
            },
        )
        try:
            client.index_document(
                index,
                {"id": "d1", "body": "findable but not returned"},
                refresh=True,
            )
            out = client.search(
                index,
                {"query": {"type": "match", "field": "body", "text": "findable"}},
            )
            assert len(out["hits"]) == 1, "an unstored field stopped being searchable"
            source = out["hits"][0]["source"]
            assert "body" not in source, f"stored=False was ignored: {source}"
            assert "id" in source, f"a stored field went missing: {source}"
        finally:
            client.delete_index(index)


def test_highlight_rerank_and_source_exclude():
    """Three parts of the search body the ``SearchRequest`` type omitted.

    ``SearchRequest`` is a ``TypedDict``, so a key it does not declare is a
    type error under mypy -- which this client's own CI runs. Snippet
    highlighting and the second expression-scoring pass were both out of
    reach for anyone type-checking their code.
    """
    if not _reachable():
        pytest.skip(f"no wagond at {URL}")
    index = f"py_hl_{int(time.time() * 1000)}"
    with Client(URL) as client:
        client.create_index(
            index,
            {
                "id_field": "id",
                "fields": [
                    field("id", "keyword"),
                    # Highlighting reads term positions, kept by default.
                    field("body", "text"),
                    field("rank", "i64", fast=True),
                ],
                "counters": [counter("likes", "i64")],
            },
        )
        try:
            client.bulk(
                index,
                [
                    {
                        "op": "index",
                        "doc": {
                            "id": "a",
                            "rank": 1,
                            "body": "the quick brown fox jumps over the lazy dog",
                        },
                    },
                    {
                        "op": "index",
                        "doc": {
                            "id": "b",
                            "rank": 2,
                            "body": "a quick note about nothing in particular",
                        },
                    },
                ],
                refresh=True,
            )
            # The likes go to the document that loses on text, so a flipped
            # order is the only possible explanation for the rerank.
            client.counters(index, "a", [incr("likes", 100)], refresh=True)

            query = {"type": "match", "field": "body", "text": "quick"}

            lit = client.search(
                index,
                {
                    "query": query,
                    "highlight": {"fields": {"body": {}}, "pre_tag": "[", "post_tag": "]"},
                },
            )
            assert len(lit["hits"]) == 2
            snippets = lit["hits"][0].get("highlight", {}).get("body", [])
            assert any("[quick]" in s for s in snippets), snippets

            plain = client.search(index, {"query": query})
            assert plain["hits"][0]["id"] == "b", "fixture premise: the shorter doc wins"

            reranked = client.search(
                index,
                {"query": query, "rerank": {"expr": 'counter("likes")', "window": 10}},
            )
            assert reranked["hits"][0]["id"] == "a", "the rerank did not run"

            trimmed = client.search(
                index,
                {"query": {"type": "match_all"}, "source_exclude": ["body"]},
            )
            source = trimmed["hits"][0]["source"]
            assert "body" not in source, f"source_exclude was ignored: {source}"
            assert "rank" in source, f"it excluded too much: {source}"
        finally:
            client.delete_index(index)


def test_synonyms_expand_at_index_time():
    """``analyzers`` was missing from every client.

    That meant no client could declare a synonym group, and no query
    option substitutes for one: the expansion happens when the document
    is indexed, not when it is searched.
    """
    if not _reachable():
        pytest.skip(f"no wagond at {URL}")
    index = f"py_syn_{int(time.time() * 1000)}"
    with Client(URL) as client:
        client.create_index(
            index,
            {
                "id_field": "id",
                "analyzers": [
                    analyzer(
                        "withsyn",
                        base="english",
                        synonyms=[["laptop", "notebook", "computer"]],
                    )
                ],
                "fields": [
                    field("id", "keyword"),
                    field("body", "text", analyzer="withsyn"),
                    # The control: same words, the stock analyzer.
                    field("plain", "text"),
                ],
            },
        )
        try:
            client.bulk(
                index,
                [
                    {
                        "op": "index",
                        "doc": {"id": "1", "body": "a fast laptop", "plain": "a fast laptop"},
                    },
                    {
                        "op": "index",
                        "doc": {"id": "2", "body": "a slow desktop", "plain": "a slow desktop"},
                    },
                ],
                refresh=True,
            )

            for needle in ("laptop", "notebook", "computer"):
                res = client.search(
                    index, {"query": {"type": "match", "field": "body", "text": needle}}
                )
                assert len(res["hits"]) == 1, f"{needle} should reach the laptop"
                assert res["hits"][0]["id"] == "1"

            # Without the analyzer the same word finds nothing, which is
            # what makes the three hits above mean something.
            control = client.search(
                index, {"query": {"type": "match", "field": "plain", "text": "notebook"}}
            )
            assert len(control["hits"]) == 0, "the stock analyzer must not expand"

            info = client.get_index(index)
            assert [a["name"] for a in info["schema"]["analyzers"]] == ["withsyn"]
        finally:
            client.delete_index(index)

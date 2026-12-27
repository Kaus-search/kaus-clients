"""Unit tests. The wire is an ``httpx.MockTransport``, so these assert what the
client sends and how it reads what comes back -- not what the server does."""

from __future__ import annotations

import json
from typing import Any, Optional

import httpx
import pytest

from wagon_client import (
    AsyncClient,
    Client,
    ConnectionFailed,
    DocNotFound,
    Forbidden,
    IndexNotFound,
    NotLeader,
    QueryNotFound,
    RetryPolicy,
    TooManyRequests,
    VersionConflict,
    WagonAPIError,
    incr,
)
from wagon_client.errors import error_from_response


class Recorder:
    """Answers a canned list of responses, remembering every request."""

    def __init__(self, answers: list[Any]) -> None:
        self.answers = answers
        self.calls: list[httpx.Request] = []

    def _next(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request)
        answer = self.answers[min(len(self.calls) - 1, len(self.answers) - 1)]
        if isinstance(answer, Exception):
            raise answer
        status, body, headers = answer
        content = body if isinstance(body, (str, bytes)) else json.dumps(body)
        return httpx.Response(status, content=content, headers=headers or {})

    def sync(self) -> httpx.MockTransport:
        return httpx.MockTransport(self._next)

    def asyncs(self) -> httpx.MockTransport:
        return httpx.MockTransport(self._next)


def answer(status: int, body: Any, headers: Optional[dict] = None):
    return (status, body, headers)


def client_with(answers: list[Any], **kwargs: Any) -> tuple[Client, Recorder]:
    rec = Recorder(answers)
    kwargs.setdefault("retry", RetryPolicy(retries=2, backoff=0.001, max_backoff=0.002))
    return Client("http://wagon.invalid:8080", transport=rec.sync(), **kwargs), rec


# ------------------------------------------------------------------ routes ---


def test_create_index_fills_the_name_from_the_path():
    wagon, rec = client_with([answer(201, {"acknowledged": True, "index": "posts", "created": True})])
    out = wagon.create_index("posts", {"fields": [{"name": "id", "type": "keyword"}]})
    assert rec.calls[0].method == "PUT"
    assert rec.calls[0].url.path == "/v1/indices/posts"
    assert json.loads(rec.calls[0].content)["name"] == "posts"
    assert out["created"] is True


def test_index_document_sends_refresh_and_if_version():
    wagon, rec = client_with([answer(201, {"index": "posts", "id": "p1", "result": "created"})])
    wagon.index_document("posts", {"id": "p1", "title": "Hello"}, refresh=True, if_version=0)
    url = rec.calls[0].url
    assert url.params["refresh"] == "true"
    assert url.params["if_version"] == "0"


def test_wait_for_is_spelled_the_way_the_server_parses_it():
    wagon, rec = client_with([answer(200, {})])
    wagon.counters("posts", "p1", [incr("likes")], refresh="wait_for")
    assert rec.calls[0].url.params["refresh"] == "wait_for"
    assert json.loads(rec.calls[0].content) == {
        "id": "p1",
        "ops": [{"kind": "incr", "name": "likes", "by": 1}],
    }


def test_bulk_sends_ndjson_not_a_json_array():
    wagon, rec = client_with([answer(200, {"took_ms": 1, "errors": False, "items": []})])
    wagon.bulk(
        "posts",
        [
            {"op": "index", "doc": {"id": "a"}},
            {"op": "counters", "id": "a", "ops": [incr("views", 2)]},
        ],
    )
    assert rec.calls[0].headers["content-type"] == "application/x-ndjson"
    lines = rec.calls[0].content.decode().strip().split("\n")
    assert [json.loads(line)["op"] for line in lines] == ["index", "counters"]


def test_bulk_with_no_operations_is_a_client_side_error():
    wagon, _ = client_with([answer(200, {})])
    with pytest.raises(ValueError):
        wagon.bulk("posts", [])


def test_search_fills_the_index_into_the_body():
    wagon, rec = client_with([answer(200, {"took_ms": 0, "total": 0, "timed_out": False, "hits": []})])
    wagon.search("posts", {"query": {"type": "match_all"}}, routing="tenant-1")
    assert json.loads(rec.calls[0].content)["index"] == "posts"
    assert rec.calls[0].url.params["routing"] == "tenant-1"


def test_path_segments_are_escaped():
    wagon, rec = client_with([answer(200, {})])
    wagon.get_document("my index", "a/b")
    assert rec.calls[0].url.raw_path.decode() == "/v1/indices/my%20index/_doc/a%2Fb"


def test_list_backups_asks_for_all_because_the_server_ignores_the_name():
    wagon, rec = client_with([answer(200, {"snapshots": []})])
    wagon.list_backups("backups")
    assert rec.calls[0].url.path == "/v1/_snapshot/backups/_all"


# ------------------------------------------------------------------ errors ---


def test_index_not_found_carries_type_and_status():
    wagon, _ = client_with(
        [answer(404, {"error": {"type": "index_not_found", "message": "index not found: no"}})]
    )
    with pytest.raises(IndexNotFound) as caught:
        wagon.search("no")
    assert caught.value.type == "index_not_found"
    assert caught.value.status == 404
    assert "index not found: no" in str(caught.value)


def test_version_conflict():
    wagon, _ = client_with(
        [answer(409, {"error": {"type": "version_conflict", "message": "version conflict on p1"}})]
    )
    with pytest.raises(VersionConflict):
        wagon.index_document("posts", {"id": "p1"}, if_version=3)


def test_a_non_json_error_body_still_becomes_a_typed_error():
    wagon, _ = client_with([answer(502, "<html>bad gateway</html>")], retry=RetryPolicy(retries=0))
    with pytest.raises(WagonAPIError) as caught:
        wagon.list_indices()
    assert caught.value.status == 502
    assert caught.value.type == "internal"


def test_try_get_document_returns_none_and_reraises_anything_else():
    wagon, _ = client_with(
        [answer(404, {"error": {"type": "doc_not_found", "message": "document not found: x"}})]
    )
    assert wagon.try_get_document("posts", "x") is None

    other, _ = client_with([answer(403, {"error": {"type": "forbidden", "message": "no"}})])
    with pytest.raises(Forbidden):
        other.try_get_document("posts", "x")


def test_get_document_raises_rather_than_returning_found_false():
    wagon, _ = client_with(
        [answer(404, {"error": {"type": "doc_not_found", "message": "document not found: x"}})]
    )
    with pytest.raises(DocNotFound):
        wagon.get_document("posts", "x")


# ------------------------------------------------------------------- retry ---


def test_a_read_is_retried_on_503():
    wagon, rec = client_with(
        [
            answer(503, {"error": {"type": "internal", "message": "starting"}}),
            answer(200, {"indices": ["posts"]}),
        ]
    )
    assert wagon.list_indices() == ["posts"]
    assert len(rec.calls) == 2


def test_a_read_is_retried_on_a_connection_failure():
    wagon, rec = client_with(
        [
            httpx.ConnectError("connection refused"),
            answer(200, {"took_ms": 0, "total": 0, "timed_out": False, "hits": []}),
        ]
    )
    wagon.search("posts")
    assert len(rec.calls) == 2


def test_a_counter_bump_is_never_retried_even_on_a_connection_failure():
    wagon, rec = client_with([httpx.ConnectError("reset")])
    with pytest.raises(ConnectionFailed):
        wagon.counters("posts", "p1", [incr("likes")])
    assert len(rec.calls) == 1, "an incr that may have been applied must not be repeated"


def test_a_bulk_is_never_retried_on_503():
    wagon, rec = client_with([answer(503, {"error": {"type": "internal", "message": "busy"}})])
    with pytest.raises(WagonAPIError):
        wagon.bulk("posts", [{"op": "index", "doc": {"id": "a"}}])
    assert len(rec.calls) == 1


def test_a_delete_is_retried_because_deleting_twice_is_the_same_state():
    wagon, rec = client_with(
        [
            answer(503, {"error": {"type": "internal", "message": "busy"}}),
            answer(200, {"index": "posts", "id": "p1", "result": "deleted", "offset": 9}),
        ]
    )
    wagon.delete_document("posts", "p1")
    assert len(rec.calls) == 2


def test_a_400_is_not_retried():
    wagon, rec = client_with([answer(400, {"error": {"type": "bad_request", "message": "no"}})])
    with pytest.raises(WagonAPIError):
        wagon.list_indices()
    assert len(rec.calls) == 1


def test_retries_give_up_after_the_configured_count():
    wagon, rec = client_with(
        [answer(500, {"error": {"type": "internal", "message": "no"}})],
        retry=RetryPolicy(retries=3, backoff=0.001, max_backoff=0.001),
    )
    with pytest.raises(WagonAPIError):
        wagon.list_indices()
    assert len(rec.calls) == 4


def test_retry_after_on_429_is_read_into_the_error():
    wagon, _ = client_with(
        [
            answer(
                429,
                {"error": {"type": "too_many_requests", "message": "slow down"}},
                {"retry-after": "1"},
            )
        ],
        retry=RetryPolicy(retries=0),
    )
    with pytest.raises(TooManyRequests) as caught:
        wagon.list_indices()
    assert caught.value.retry_after == 1.0


# -------------------------------------------------------------------- auth ---


def test_api_key_credentials_become_a_base64_apikey_header():
    import base64

    wagon, rec = client_with([answer(200, {"indices": []})], api_key=("ingest", "s3cret"))
    wagon.list_indices()
    expected = "ApiKey " + base64.b64encode(b"ingest:s3cret").decode()
    assert rec.calls[0].headers["authorization"] == expected


def test_basic_credentials_become_a_base64_basic_header():
    import base64

    wagon, rec = client_with([answer(200, {"indices": []})], basic_auth=("ops", "pw"))
    wagon.list_indices()
    assert rec.calls[0].headers["authorization"] == "Basic " + base64.b64encode(b"ops:pw").decode()


# -------------------------------------------------------------------- scan ---


def test_scan_follows_the_cursor():
    wagon, rec = client_with(
        [
            answer(200, {"took_ms": 0, "total": 3, "timed_out": False, "hits": [{"id": "a"}], "cursor": "c1"}),
            answer(200, {"took_ms": 0, "total": 3, "timed_out": False, "hits": [{"id": "b"}], "cursor": "c2"}),
            answer(200, {"took_ms": 0, "total": 3, "timed_out": False, "hits": []}),
        ]
    )
    assert [h["id"] for h in wagon.scan("posts", page_size=1)] == ["a", "b"]
    assert json.loads(rec.calls[0].content)["cursor"] == ""
    assert json.loads(rec.calls[1].content)["cursor"] == "c1"


# ------------------------------------------------------------------- async ---


async def test_async_client_mirrors_the_sync_one():
    rec = Recorder([answer(200, {"indices": ["posts"]})])
    async with AsyncClient("http://wagon.invalid:8080", transport=rec.asyncs()) as wagon:
        assert await wagon.list_indices() == ["posts"]


async def test_async_counters_are_not_retried():
    rec = Recorder([httpx.ConnectError("reset")])
    async with AsyncClient(
        "http://wagon.invalid:8080",
        transport=rec.asyncs(),
        retry=RetryPolicy(retries=2, backoff=0.001),
    ) as wagon:
        with pytest.raises(ConnectionFailed):
            await wagon.counters("posts", "p1", [incr("likes")])
    assert len(rec.calls) == 1


async def test_async_reads_are_retried():
    rec = Recorder([httpx.ConnectError("reset"), answer(200, {"indices": []})])
    async with AsyncClient(
        "http://wagon.invalid:8080",
        transport=rec.asyncs(),
        retry=RetryPolicy(retries=2, backoff=0.001),
    ) as wagon:
        assert await wagon.list_indices() == []
    assert len(rec.calls) == 2


async def test_async_scan_follows_the_cursor():
    rec = Recorder(
        [
            answer(200, {"took_ms": 0, "total": 2, "timed_out": False, "hits": [{"id": "a"}], "cursor": "c1"}),
            answer(200, {"took_ms": 0, "total": 2, "timed_out": False, "hits": []}),
        ]
    )
    async with AsyncClient("http://wagon.invalid:8080", transport=rec.asyncs()) as wagon:
        got = [hit["id"] async for hit in wagon.scan("posts", page_size=1)]
    assert got == ["a"]


def _mk(status: int, body: dict[str, Any]) -> WagonAPIError:
    return error_from_response(
        status=status, method="POST", path="/p", text=json.dumps(body)
    )


def test_not_leader_is_not_a_version_conflict():
    """Both are 409s and they call for opposite recoveries.

    A version conflict means somebody else's write landed and yours did
    not: re-read and decide again. ``not_leader`` means no write landed
    at all, anywhere, so the same write is correct to send to the current
    leader -- and re-reading would show nothing new.
    """
    not_leader = {
        "error": {
            "type": "not_leader",
            "message": "no longer the leader of shard `t`. The write was NOT applied",
        }
    }
    conflict = {"error": {"type": "version_conflict", "message": "version 3 != 4"}}

    e1 = _mk(409, not_leader)
    assert isinstance(e1, NotLeader)
    assert not isinstance(e1, VersionConflict)

    e2 = _mk(409, conflict)
    assert isinstance(e2, VersionConflict)
    assert not isinstance(e2, NotLeader)

    e3 = _mk(404, {"error": {"type": "query_not_found", "message": "no q"}})
    assert isinstance(e3, QueryNotFound)

"""Every route, as a pure function returning a prepared request.

The sync and async clients are thin wrappers over these. Writing the routes
once means the two cannot disagree about a path, a query parameter or -- the
one that matters -- whether a call is safe to retry.
"""

from __future__ import annotations

import json as _json
from typing import Any, Iterable, Mapping, Optional, Sequence
from urllib.parse import quote

from ._transport import Prepared, prepare
from .models import Refresh

__all__ = ["q", "write_params"]


def q(segment: str) -> str:
    """Escape one path segment. Index and document ids come from callers."""
    return quote(segment, safe="")


def write_params(
    refresh: Optional[Refresh] = None, if_version: Optional[int] = None
) -> dict[str, Any]:
    params: dict[str, Any] = {}
    if refresh is not None:
        params["refresh"] = "wait_for" if refresh == "wait_for" else ("true" if refresh else "false")
    if if_version is not None:
        params["if_version"] = if_version
    return params


# ----------------------------------------------------------------- indices ---


def list_indices() -> Prepared:
    return prepare(method="GET", path="/v1/indices", idempotent=True)


def create_index(index: str, schema: Mapping[str, Any]) -> Prepared:
    # Re-sending the identical schema is a server-side no-op (200,
    # created=false) and a different one is a 409 either way, so this is safe
    # to repeat.
    body = {**schema, "name": schema.get("name", index)}
    return prepare(method="PUT", path=f"/v1/indices/{q(index)}", json=body, idempotent=True)


def get_index(index: str) -> Prepared:
    return prepare(method="GET", path=f"/v1/indices/{q(index)}", idempotent=True)


def delete_index(index: str) -> Prepared:
    return prepare(method="DELETE", path=f"/v1/indices/{q(index)}", idempotent=True)


def put_schema(index: str, schema: Mapping[str, Any]) -> Prepared:
    body = {**schema, "name": schema.get("name", index)}
    return prepare(
        method="PUT", path=f"/v1/indices/{q(index)}/_schema", json=body, idempotent=True
    )


# ------------------------------------------------------------------ writes ---


def index_document(
    index: str,
    doc: Mapping[str, Any],
    refresh: Optional[Refresh],
    if_version: Optional[int],
) -> Prepared:
    # Not idempotent: the server has no idempotency key, so a request that
    # reached it was applied and a reset cannot tell you whether it did.
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_doc",
        params=write_params(refresh, if_version),
        json=doc,
        idempotent=False,
    )


def update(
    index: str,
    id: str,
    ops: Sequence[Mapping[str, Any]],
    upsert: Optional[Mapping[str, Any]],
    refresh: Optional[Refresh],
) -> Prepared:
    body: dict[str, Any] = {"id": id, "ops": list(ops)}
    if upsert is not None:
        body["upsert"] = upsert
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_update",
        params=write_params(refresh),
        json=body,
        idempotent=False,
    )


def counters(
    index: str,
    id: str,
    ops: Sequence[Mapping[str, Any]],
    refresh: Optional[Refresh],
) -> Prepared:
    # Never retried: `incr` applied twice is a wrong number nothing corrects.
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_counters",
        params=write_params(refresh),
        json={"id": id, "ops": list(ops)},
        idempotent=False,
    )


def delete_document(index: str, id: str, refresh: Optional[Refresh]) -> Prepared:
    # Deleting the same id twice leaves the same state.
    return prepare(
        method="DELETE",
        path=f"/v1/indices/{q(index)}/_doc/{q(id)}",
        params=write_params(refresh),
        idempotent=True,
    )


def bulk(
    index: str, ops: Iterable[Mapping[str, Any]], refresh: Optional[Refresh]
) -> Prepared:
    lines = [_json.dumps(op, separators=(",", ":")) for op in ops]
    if not lines:
        raise ValueError("bulk needs at least one operation")
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_bulk",
        params=write_params(refresh),
        raw_body=("\n".join(lines) + "\n", "application/x-ndjson"),
        idempotent=False,
    )


def refresh_index(index: str) -> Prepared:
    return prepare(method="POST", path=f"/v1/indices/{q(index)}/_refresh", idempotent=True)


# ------------------------------------------------------------------- reads ---


def search(
    index: str,
    request: Mapping[str, Any],
    routing: Optional[str],
    search_type: Optional[str],
    allow_partial_search_results: Optional[bool],
    timeout: Optional[float],
) -> Prepared:
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_search",
        params={
            "routing": routing,
            "search_type": search_type,
            "allow_partial_search_results": allow_partial_search_results,
        },
        json={**request, "index": index},
        idempotent=True,
        timeout=timeout,
    )


def count(index: str, query: Optional[Mapping[str, Any]]) -> Prepared:
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_count",
        json={"query": query} if query is not None else {},
        idempotent=True,
    )


def analyze(
    index: str, text: str, field: Optional[str], analyzer: Optional[str]
) -> Prepared:
    body: dict[str, Any] = {"text": text}
    if field is not None:
        body["field"] = field
    if analyzer is not None:
        body["analyzer"] = analyzer
    return prepare(
        method="POST", path=f"/v1/indices/{q(index)}/_analyze", json=body, idempotent=True
    )


def explain(
    index: str,
    id: str,
    query: Optional[Mapping[str, Any]],
    params: Optional[Mapping[str, Any]],
) -> Prepared:
    body: dict[str, Any] = {"id": id}
    if query is not None:
        body["query"] = query
    if params is not None:
        body["params"] = params
    return prepare(
        method="POST", path=f"/v1/indices/{q(index)}/_explain", json=body, idempotent=True
    )


def get_document(index: str, id: str) -> Prepared:
    return prepare(
        method="GET", path=f"/v1/indices/{q(index)}/_doc/{q(id)}", idempotent=True
    )


def mget(index: str, ids: Sequence[str]) -> Prepared:
    if not ids:
        raise ValueError("mget needs at least one id")
    return prepare(
        method="POST",
        path=f"/v1/indices/{q(index)}/_mget",
        json={"ids": list(ids)},
        idempotent=True,
    )


# ----------------------------------------------------------- named queries ---


def list_named_queries() -> Prepared:
    return prepare(method="GET", path="/v1/q", idempotent=True)


def put_named_query(name: str, query: Mapping[str, Any]) -> Prepared:
    return prepare(
        method="PUT", path=f"/v1/q/{q(name)}", json={**query, "name": name}, idempotent=True
    )


def run_named_query(name: str, params: Optional[Mapping[str, Any]]) -> Prepared:
    return prepare(method="GET", path=f"/v1/q/{q(name)}", params=params, idempotent=True)


def delete_named_query(name: str) -> Prepared:
    return prepare(method="DELETE", path=f"/v1/q/{q(name)}", idempotent=True)


# ----------------------------------------------------------------- cluster ---


def get_role() -> Prepared:
    return prepare(method="GET", path="/v1/_cluster/role", idempotent=True)


def set_role(role: str) -> Prepared:
    return prepare(method="PUT", path="/v1/_cluster/role", json={"role": role}, idempotent=True)


def promote(index: str, shard: Optional[int], force: bool) -> Prepared:
    body: dict[str, Any] = {"index": index, "force": force}
    if shard is not None:
        body["shard"] = shard
    # Leadership moves; the second ask is not the same question as the first.
    return prepare(method="POST", path="/v1/_cluster/promote", json=body, idempotent=False)


def get_logging() -> Prepared:
    return prepare(method="GET", path="/v1/_logging", idempotent=True)


def set_logging(level: str) -> Prepared:
    return prepare(method="PUT", path="/v1/_logging", json={"level": level}, idempotent=True)


def health() -> Prepared:
    return prepare(method="GET", path="/healthz", idempotent=True)


def ready() -> Prepared:
    return prepare(method="GET", path="/readyz", idempotent=True)


def cluster_health(index: Optional[str]) -> Prepared:
    path = f"/_cluster/health/{q(index)}" if index else "/_cluster/health"
    return prepare(method="GET", path=path, idempotent=True)


def metrics() -> Prepared:
    return prepare(method="GET", path="/metrics", idempotent=True)


# --------------------------------------------------------------- snapshots ---


def snapshot() -> Prepared:
    return prepare(method="POST", path="/v1/_snapshot", idempotent=False)


def list_repositories() -> Prepared:
    return prepare(method="GET", path="/v1/_snapshot", idempotent=True)


def put_repository(repo: str, body: Mapping[str, Any]) -> Prepared:
    return prepare(method="PUT", path=f"/v1/_snapshot/{q(repo)}", json=body, idempotent=True)


def get_repository(repo: str) -> Prepared:
    return prepare(method="GET", path=f"/v1/_snapshot/{q(repo)}", idempotent=True)


def delete_repository(repo: str) -> Prepared:
    return prepare(method="DELETE", path=f"/v1/_snapshot/{q(repo)}", idempotent=True)


def backup(repo: str, name: str) -> Prepared:
    return prepare(method="PUT", path=f"/v1/_snapshot/{q(repo)}/{q(name)}", idempotent=False)


def list_backups(repo: str) -> Prepared:
    # The server ignores the name segment and always lists everything.
    return prepare(method="GET", path=f"/v1/_snapshot/{q(repo)}/_all", idempotent=True)


def delete_backup(repo: str, name: str) -> Prepared:
    return prepare(
        method="DELETE", path=f"/v1/_snapshot/{q(repo)}/{q(name)}", idempotent=True
    )


def restore(repo: str, name: str, indices: Optional[Sequence[str]]) -> Prepared:
    body: dict[str, Any] = {}
    if indices:
        body["indices"] = list(indices)
    return prepare(
        method="POST",
        path=f"/v1/_snapshot/{q(repo)}/{q(name)}/_restore",
        json=body,
        idempotent=False,
    )

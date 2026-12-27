"""The asynchronous client.

Method for method the same surface as :class:`wagon_client.Client`, over
``httpx.AsyncClient``. Both go through the same route builders in
``_routes``, so the two cannot disagree about a path or about whether a call is
safe to retry.
"""

from __future__ import annotations

import asyncio
import json as _json
from types import TracebackType
from typing import Any, AsyncIterator, Iterable, Mapping, Optional, Sequence

import httpx

from . import _routes as routes
from ._transport import (
    Auth,
    Prepared,
    RetryPolicy,
    as_connection_failure,
    build_headers,
    decide,
)
from .errors import DocNotFound, IndexNotFound, WagonAPIError
from .models import (
    Acknowledged,
    AnalyzeResponse,
    BulkResponse,
    ClusterHealth,
    CounterOp,
    CountResponse,
    Document,
    ExplainResponse,
    GetDocResponse,
    Hit,
    IndexInfo,
    IndexSchema,
    MgetResponse,
    NamedQuery,
    Query,
    Refresh,
    RoleResponse,
    SearchRequest,
    SearchResponse,
    UpdateOp,
    Value,
    WriteOp,
    WriteResponse,
)

__all__ = ["AsyncClient"]


class AsyncClient:
    """A Wagon client with a pooled, keep-alive connection to one node.

        async with AsyncClient("http://localhost:8080") as wagon:
            await wagon.search("posts", {"query": {"type": "match_all"}})
    """

    def __init__(
        self,
        url: str,
        *,
        auth: Optional[Auth] = None,
        api_key: Optional[tuple[str, str]] = None,
        basic_auth: Optional[tuple[str, str]] = None,
        timeout: float = 30.0,
        max_connections: int = 32,
        max_keepalive_connections: int = 16,
        keepalive_expiry: float = 30.0,
        retry: RetryPolicy = RetryPolicy(),
        headers: Optional[Mapping[str, str]] = None,
        transport: Optional[httpx.AsyncBaseTransport] = None,
    ) -> None:
        if api_key is not None:
            auth = Auth.api_key(*api_key)
        elif basic_auth is not None:
            auth = Auth.basic(*basic_auth)
        self._retry = retry
        self._http = httpx.AsyncClient(
            base_url=url.rstrip("/"),
            timeout=timeout,
            headers=build_headers(auth, headers),
            limits=httpx.Limits(
                max_connections=max_connections,
                max_keepalive_connections=max_keepalive_connections,
                keepalive_expiry=keepalive_expiry,
            ),
            transport=transport,
        )

    # ------------------------------------------------------------ plumbing ---

    async def aclose(self) -> None:
        """Close every pooled connection."""
        await self._http.aclose()

    async def __aenter__(self) -> "AsyncClient":
        return self

    async def __aexit__(
        self,
        exc_type: Optional[type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        await self.aclose()

    async def _text(self, req: Prepared) -> str:
        attempts = self._retry.retries + 1 if req.idempotent else 1
        last: Optional[BaseException] = None
        for attempt in range(attempts):
            if attempt:
                await asyncio.sleep(self._retry.sleep_for(attempt, last))
            try:
                response = await self._http.request(
                    req.method,
                    req.path,
                    params=req.params or None,
                    content=req.content,
                    headers=req.headers or None,
                    timeout=req.timeout if req.timeout is not None else httpx.USE_CLIENT_DEFAULT,
                )
            except httpx.HTTPError as exc:
                last = as_connection_failure(exc, req)
                if attempt + 1 < attempts:
                    continue
                raise last from exc

            text, error, retry = decide(response, req, attempt, attempts)
            if error is None:
                return text or ""
            if retry:
                last = error
                continue
            raise error
        assert last is not None  # pragma: no cover
        raise last  # pragma: no cover

    async def _json(self, req: Prepared) -> Any:
        text = await self._text(req)
        return _json.loads(text) if text else None

    # ------------------------------------------------------------- indices ---

    async def list_indices(self) -> list[str]:
        """``GET /v1/indices``"""
        return list((await self._json(routes.list_indices()))["indices"])

    async def create_index(self, index: str, schema: IndexSchema) -> Acknowledged:
        """``PUT /v1/indices/{index}``. Re-sending an identical schema is a no-op."""
        return await self._json(routes.create_index(index, schema))

    async def get_index(self, index: str) -> IndexInfo:
        """``GET /v1/indices/{index}`` -- schema and stats."""
        return await self._json(routes.get_index(index))

    async def delete_index(self, index: str) -> Acknowledged:
        """``DELETE /v1/indices/{index}``"""
        return await self._json(routes.delete_index(index))

    async def index_exists(self, index: str) -> bool:
        """True when the index exists. Any other error is re-raised."""
        try:
            await self.get_index(index)
            return True
        except IndexNotFound:
            return False

    async def put_schema(self, index: str, schema: IndexSchema) -> dict[str, Any]:
        """``PUT /v1/indices/{index}/_schema`` -- adopt a new placement."""
        return await self._json(routes.put_schema(index, schema))

    # -------------------------------------------------------------- writes ---

    async def index_document(
        self,
        index: str,
        doc: Document,
        *,
        refresh: Optional[Refresh] = None,
        if_version: Optional[int] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_doc``. Never retried."""
        return await self._json(routes.index_document(index, doc, refresh, if_version))

    async def update(
        self,
        index: str,
        id: str,
        ops: Sequence[UpdateOp],
        *,
        upsert: Optional[Document] = None,
        refresh: Optional[Refresh] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_update`` -- field-level update."""
        return await self._json(routes.update(index, id, ops, upsert, refresh))

    async def counters(
        self,
        index: str,
        id: str,
        ops: Sequence[CounterOp],
        *,
        refresh: Optional[Refresh] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_counters`` -- in-place counter ops.

        No reindex and no commit; the counter is read live during scoring.
        Never retried.
        """
        return await self._json(routes.counters(index, id, ops, refresh))

    async def delete_document(
        self, index: str, id: str, *, refresh: Optional[Refresh] = None
    ) -> WriteResponse:
        """``DELETE /v1/indices/{index}/_doc/{id}``"""
        return await self._json(routes.delete_document(index, id, refresh))

    async def bulk(
        self, index: str, ops: Iterable[WriteOp], *, refresh: Optional[Refresh] = None
    ) -> BulkResponse:
        """``POST /v1/indices/{index}/_bulk``. Check ``errors``: the status is 200
        even when items failed."""
        return await self._json(routes.bulk(index, ops, refresh))

    async def refresh(self, index: str) -> dict[str, Any]:
        """``POST /v1/indices/{index}/_refresh`` -- commit now."""
        return await self._json(routes.refresh_index(index))

    # --------------------------------------------------------------- reads ---

    async def search(
        self,
        index: str,
        request: Optional[SearchRequest] = None,
        *,
        routing: Optional[str] = None,
        search_type: Optional[str] = None,
        allow_partial_search_results: Optional[bool] = None,
        timeout: Optional[float] = None,
    ) -> SearchResponse:
        """``POST /v1/indices/{index}/_search``"""
        return await self._json(
            routes.search(
                index,
                request or {},
                routing,
                search_type,
                allow_partial_search_results,
                timeout,
            )
        )

    async def scan(
        self,
        index: str,
        request: Optional[SearchRequest] = None,
        *,
        page_size: int = 100,
        **options: Any,
    ) -> AsyncIterator[Hit]:
        """Walk every hit, a page at a time, using the server's cursor.

        A commit invalidates the cursor, so on a live index it is good for
        about one commit interval. For a quiet index, not a live feed.
        """
        body: dict[str, Any] = dict(request or {})
        cursor = body.get("cursor", "")
        body["size"] = page_size
        while True:
            body["cursor"] = cursor
            page = await self.search(index, body, **options)  # type: ignore[arg-type]
            hits = page.get("hits") or []
            for hit in hits:
                yield hit
            cursor = page.get("cursor") or ""
            if not cursor or not hits:
                return

    async def count(self, index: str, query: Optional[Query] = None) -> CountResponse:
        """``POST /v1/indices/{index}/_count``"""
        return await self._json(routes.count(index, query))

    async def analyze(
        self,
        index: str,
        text: str,
        *,
        field: Optional[str] = None,
        analyzer: Optional[str] = None,
    ) -> AnalyzeResponse:
        """``POST /v1/indices/{index}/_analyze``"""
        return await self._json(routes.analyze(index, text, field, analyzer))

    async def explain(
        self,
        index: str,
        id: str,
        *,
        query: Optional[Query] = None,
        params: Optional[Mapping[str, Value]] = None,
    ) -> ExplainResponse:
        """``POST /v1/indices/{index}/_explain``"""
        return await self._json(routes.explain(index, id, query, params))

    async def get_document(self, index: str, id: str) -> GetDocResponse:
        """``GET /v1/indices/{index}/_doc/{id}``. Raises :class:`DocNotFound`."""
        return await self._json(routes.get_document(index, id))

    async def try_get_document(self, index: str, id: str) -> Optional[GetDocResponse]:
        """:meth:`get_document`, with a missing document as ``None``."""
        try:
            return await self.get_document(index, id)
        except DocNotFound:
            return None

    async def mget(self, index: str, ids: Sequence[str]) -> MgetResponse:
        """``POST /v1/indices/{index}/_mget``"""
        return await self._json(routes.mget(index, ids))

    # ------------------------------------------------------- named queries ---

    async def list_named_queries(self) -> list[NamedQuery]:
        """``GET /v1/q``"""
        return list((await self._json(routes.list_named_queries()))["queries"])

    async def put_named_query(self, name: str, query: NamedQuery) -> dict[str, Any]:
        """``PUT /v1/q/{name}``"""
        return await self._json(routes.put_named_query(name, query))

    async def run_named_query(
        self, name: str, params: Optional[Mapping[str, Any]] = None
    ) -> SearchResponse:
        """``GET /v1/q/{name}?...``. ``from``/``size``/``timeout_ms``/``cursor``
        are reserved."""
        return await self._json(routes.run_named_query(name, params))

    async def delete_named_query(self, name: str) -> dict[str, Any]:
        """``DELETE /v1/q/{name}``"""
        return await self._json(routes.delete_named_query(name))

    # ------------------------------------------------------------- cluster ---

    async def get_role(self) -> RoleResponse:
        """``GET /v1/_cluster/role``"""
        return await self._json(routes.get_role())

    async def set_role(self, role: str) -> RoleResponse:
        """``PUT /v1/_cluster/role``. Not persisted across a restart."""
        return await self._json(routes.set_role(role))

    async def promote(
        self, index: str, *, shard: Optional[int] = None, force: bool = False
    ) -> dict[str, Any]:
        """``POST /v1/_cluster/promote``. Not retried."""
        return await self._json(routes.promote(index, shard, force))

    async def get_logging(self) -> dict[str, Any]:
        """``GET /v1/_logging``"""
        return await self._json(routes.get_logging())

    async def set_logging(self, level: str) -> dict[str, Any]:
        """``PUT /v1/_logging``"""
        return await self._json(routes.set_logging(level))

    async def health(self) -> dict[str, Any]:
        """``GET /healthz`` -- liveness. Never touches the engine."""
        return await self._json(routes.health())

    async def ready(self) -> Optional[dict[str, Any]]:
        """``GET /readyz``. ``None`` while the node is still 503."""
        try:
            return await self._json(routes.ready())
        except WagonAPIError as e:
            if e.status == 503:
                return None
            raise

    async def cluster_health(self, index: Optional[str] = None) -> ClusterHealth:
        """``GET /_cluster/health``. For a dashboard, not a kubelet."""
        return await self._json(routes.cluster_health(index))

    async def metrics(self) -> str:
        """``GET /metrics`` -- Prometheus text."""
        return await self._text(routes.metrics())

    # ----------------------------------------------------------- snapshots ---

    async def snapshot(self) -> dict[str, Any]:
        """``POST /v1/_snapshot``"""
        return await self._json(routes.snapshot())

    async def list_repositories(self) -> dict[str, Any]:
        """``GET /v1/_snapshot``"""
        return await self._json(routes.list_repositories())

    async def put_repository(self, repo: str, body: Mapping[str, Any]) -> dict[str, Any]:
        """``PUT /v1/_snapshot/{repo}``"""
        return await self._json(routes.put_repository(repo, body))

    async def get_repository(self, repo: str) -> dict[str, Any]:
        """``GET /v1/_snapshot/{repo}``"""
        return await self._json(routes.get_repository(repo))

    async def delete_repository(self, repo: str) -> dict[str, Any]:
        """``DELETE /v1/_snapshot/{repo}`` -- the backups are left alone."""
        return await self._json(routes.delete_repository(repo))

    async def backup(self, repo: str, name: str) -> dict[str, Any]:
        """``PUT /v1/_snapshot/{repo}/{name}``"""
        return await self._json(routes.backup(repo, name))

    async def list_backups(self, repo: str) -> dict[str, Any]:
        """``GET /v1/_snapshot/{repo}/_all``"""
        return await self._json(routes.list_backups(repo))

    async def delete_backup(self, repo: str, name: str) -> dict[str, Any]:
        """``DELETE /v1/_snapshot/{repo}/{name}``"""
        return await self._json(routes.delete_backup(repo, name))

    async def restore(
        self, repo: str, name: str, *, indices: Optional[Sequence[str]] = None
    ) -> dict[str, Any]:
        """``POST /v1/_snapshot/{repo}/{name}/_restore``"""
        return await self._json(routes.restore(repo, name, indices))

    # --------------------------------------------------------- escape hatch ---

    async def raw(
        self,
        method: str,
        path: str,
        *,
        params: Optional[Mapping[str, Any]] = None,
        json: Any = None,
        idempotent: bool = False,
    ) -> Any:
        """Any route this client does not wrap. ``idempotent`` defaults to False."""
        from ._transport import prepare

        return await self._json(
            prepare(
                method=method, path=path, params=params, json=json, idempotent=idempotent
            )
        )

    async def raw_text(
        self,
        method: str,
        path: str,
        *,
        params=None,
        json: Any = None,
        idempotent: bool = False,
    ) -> str:
        """:meth:`raw`, without parsing the answer as JSON.

        The ``_cat`` endpoints and ``/metrics`` answer in plain text.
        """
        from ._transport import prepare

        return await self._text(
            prepare(
                method=method, path=path, params=params, json=json, idempotent=idempotent
            )
        )

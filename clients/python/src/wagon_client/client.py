"""The synchronous client."""

from __future__ import annotations

import json as _json
import time
from types import TracebackType
from typing import Any, Iterable, Iterator, Mapping, Optional, Sequence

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

__all__ = ["Client"]


class Client:
    """A Wagon client with a pooled, keep-alive connection to one node.

    Make it once and keep it. Opening a TCP connection per search is the thing
    this package exists to prevent.

        with Client("http://localhost:8080") as wagon:
            wagon.search("posts", {"query": {"type": "match_all"}})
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
        transport: Optional[httpx.BaseTransport] = None,
    ) -> None:
        if api_key is not None:
            auth = Auth.api_key(*api_key)
        elif basic_auth is not None:
            auth = Auth.basic(*basic_auth)
        self._retry = retry
        self._http = httpx.Client(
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

    def close(self) -> None:
        """Close every pooled connection."""
        self._http.close()

    def __enter__(self) -> "Client":
        return self

    def __exit__(
        self,
        exc_type: Optional[type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        self.close()

    def _text(self, req: Prepared) -> str:
        attempts = self._retry.retries + 1 if req.idempotent else 1
        last: Optional[BaseException] = None
        for attempt in range(attempts):
            if attempt:
                time.sleep(self._retry.sleep_for(attempt, last))
            try:
                response = self._http.request(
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

    def _json(self, req: Prepared) -> Any:
        text = self._text(req)
        return _json.loads(text) if text else None

    # ------------------------------------------------------------- indices ---

    def list_indices(self) -> list[str]:
        """``GET /v1/indices``"""
        return list(self._json(routes.list_indices())["indices"])

    def create_index(self, index: str, schema: IndexSchema) -> Acknowledged:
        """``PUT /v1/indices/{index}`` -- create an index from a schema.

        Re-sending the identical schema is a no-op and comes back with
        ``created: False``; a different one is a 409.
        """
        return self._json(routes.create_index(index, schema))

    def get_index(self, index: str) -> IndexInfo:
        """``GET /v1/indices/{index}`` -- schema and stats."""
        return self._json(routes.get_index(index))

    def delete_index(self, index: str) -> Acknowledged:
        """``DELETE /v1/indices/{index}``"""
        return self._json(routes.delete_index(index))

    def index_exists(self, index: str) -> bool:
        """True when the index exists. Any other error is re-raised."""
        try:
            self.get_index(index)
            return True
        except IndexNotFound:
            return False

    def put_schema(self, index: str, schema: IndexSchema) -> dict[str, Any]:
        """``PUT /v1/indices/{index}/_schema`` -- adopt a new placement.

        Everything but ``shard_nodes`` must match the schema already there.
        """
        return self._json(routes.put_schema(index, schema))

    # -------------------------------------------------------------- writes ---

    def index_document(
        self,
        index: str,
        doc: Document,
        *,
        refresh: Optional[Refresh] = None,
        if_version: Optional[int] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_doc`` -- index a document.

        Replaces any document with the same id. With ``if_version`` it is a
        compare-and-set; ``0`` requires the document be absent. Never retried.
        """
        return self._json(routes.index_document(index, doc, refresh, if_version))

    def update(
        self,
        index: str,
        id: str,
        ops: Sequence[UpdateOp],
        *,
        upsert: Optional[Document] = None,
        refresh: Optional[Refresh] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_update`` -- field-level update."""
        return self._json(routes.update(index, id, ops, upsert, refresh))

    def counters(
        self,
        index: str,
        id: str,
        ops: Sequence[CounterOp],
        *,
        refresh: Optional[Refresh] = None,
    ) -> WriteResponse:
        """``POST /v1/indices/{index}/_counters`` -- in-place counter ops.

        The thing Wagon is for: a like or a view mutates a column, with no
        reindex and no commit. Never retried, because ``incr`` applied twice is
        a wrong number that nothing afterwards will correct.
        """
        return self._json(routes.counters(index, id, ops, refresh))

    def delete_document(
        self, index: str, id: str, *, refresh: Optional[Refresh] = None
    ) -> WriteResponse:
        """``DELETE /v1/indices/{index}/_doc/{id}``"""
        return self._json(routes.delete_document(index, id, refresh))

    def bulk(
        self, index: str, ops: Iterable[WriteOp], *, refresh: Optional[Refresh] = None
    ) -> BulkResponse:
        """``POST /v1/indices/{index}/_bulk`` -- newline-delimited operations.

        A bad item fails that item only. The HTTP status is 200 even when half
        the batch was refused, so check ``errors``.
        """
        return self._json(routes.bulk(index, ops, refresh))

    def refresh(self, index: str) -> dict[str, Any]:
        """``POST /v1/indices/{index}/_refresh`` -- commit now."""
        return self._json(routes.refresh_index(index))

    # --------------------------------------------------------------- reads ---

    def search(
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
        return self._json(
            routes.search(
                index,
                request or {},
                routing,
                search_type,
                allow_partial_search_results,
                timeout,
            )
        )

    def scan(
        self,
        index: str,
        request: Optional[SearchRequest] = None,
        *,
        page_size: int = 100,
        **options: Any,
    ) -> Iterator[Hit]:
        """Walk every hit, a page at a time, using the server's cursor.

        An empty cursor opens the iteration. The token carries the reader
        generation, so **a commit invalidates it**: on an index taking writes
        with the default 1000ms commit interval a cursor lives about a second,
        and the next page comes back 400. This is for iterating a quiet index,
        not for paging a live feed.
        """
        body: dict[str, Any] = dict(request or {})
        cursor = body.get("cursor", "")
        body["size"] = page_size
        while True:
            body["cursor"] = cursor
            page = self.search(index, body, **options)  # type: ignore[arg-type]
            hits = page.get("hits") or []
            yield from hits
            cursor = page.get("cursor") or ""
            if not cursor or not hits:
                return

    def count(self, index: str, query: Optional[Query] = None) -> CountResponse:
        """``POST /v1/indices/{index}/_count``"""
        return self._json(routes.count(index, query))

    def analyze(
        self,
        index: str,
        text: str,
        *,
        field: Optional[str] = None,
        analyzer: Optional[str] = None,
    ) -> AnalyzeResponse:
        """``POST /v1/indices/{index}/_analyze`` -- what the analyzer does to this text."""
        return self._json(routes.analyze(index, text, field, analyzer))

    def explain(
        self,
        index: str,
        id: str,
        *,
        query: Optional[Query] = None,
        params: Optional[Mapping[str, Value]] = None,
    ) -> ExplainResponse:
        """``POST /v1/indices/{index}/_explain`` -- why a document scored what it did."""
        return self._json(routes.explain(index, id, query, params))

    def get_document(self, index: str, id: str) -> GetDocResponse:
        """``GET /v1/indices/{index}/_doc/{id}`` -- document-store read.

        Immediately consistent: it does not wait for a commit. A missing
        document is a 404, so this raises :class:`DocNotFound`.
        """
        return self._json(routes.get_document(index, id))

    def try_get_document(self, index: str, id: str) -> Optional[GetDocResponse]:
        """:meth:`get_document`, with a missing document as ``None``."""
        try:
            return self.get_document(index, id)
        except DocNotFound:
            return None

    def mget(self, index: str, ids: Sequence[str]) -> MgetResponse:
        """``POST /v1/indices/{index}/_mget``. Missing ids come back ``found: False``."""
        return self._json(routes.mget(index, ids))

    # ------------------------------------------------------- named queries ---

    def list_named_queries(self) -> list[NamedQuery]:
        """``GET /v1/q``"""
        return list(self._json(routes.list_named_queries())["queries"])

    def put_named_query(self, name: str, query: NamedQuery) -> dict[str, Any]:
        """``PUT /v1/q/{name}`` -- register or replace a template.

        Checked against ``SearchRequest`` here, so a typo fails at registration
        rather than on the first call.
        """
        return self._json(routes.put_named_query(name, query))

    def run_named_query(
        self, name: str, params: Optional[Mapping[str, Any]] = None
    ) -> SearchResponse:
        """``GET /v1/q/{name}?...`` -- run it.

        ``from``, ``size``, ``timeout_ms`` and ``cursor`` override the
        template's own values, so those four names are reserved.
        """
        return self._json(routes.run_named_query(name, params))

    def delete_named_query(self, name: str) -> dict[str, Any]:
        """``DELETE /v1/q/{name}``"""
        return self._json(routes.delete_named_query(name))

    # ------------------------------------------------------------- cluster ---

    def get_role(self) -> RoleResponse:
        """``GET /v1/_cluster/role`` -- whether this node accepts writes."""
        return self._json(routes.get_role())

    def set_role(self, role: str) -> RoleResponse:
        """``PUT /v1/_cluster/role``. Not persisted across a restart."""
        return self._json(routes.set_role(role))

    def promote(
        self, index: str, *, shard: Optional[int] = None, force: bool = False
    ) -> dict[str, Any]:
        """``POST /v1/_cluster/promote`` -- take over shards whose leader is gone.

        Refused while the current leader answers a health check, unless
        ``force``. Not retried.
        """
        return self._json(routes.promote(index, shard, force))

    def get_logging(self) -> dict[str, Any]:
        """``GET /v1/_logging`` -- the log filter in force."""
        return self._json(routes.get_logging())

    def set_logging(self, level: str) -> dict[str, Any]:
        """``PUT /v1/_logging`` -- a level, or a full ``RUST_LOG`` directive."""
        return self._json(routes.set_logging(level))

    def health(self) -> dict[str, Any]:
        """``GET /healthz`` -- liveness. Never touches the engine."""
        return self._json(routes.health())

    def ready(self) -> Optional[dict[str, Any]]:
        """``GET /readyz``. ``None`` while the node is still 503."""
        try:
            return self._json(routes.ready())
        except WagonAPIError as e:
            if e.status == 503:
                return None
            raise

    def cluster_health(self, index: Optional[str] = None) -> ClusterHealth:
        """``GET /_cluster/health`` -- the whole cluster, one probe per node.

        Not the endpoint to poll from a kubelet; :meth:`health` is.
        """
        return self._json(routes.cluster_health(index))

    def metrics(self) -> str:
        """``GET /metrics`` -- Prometheus text."""
        return self._text(routes.metrics())

    # ----------------------------------------------------------- snapshots ---

    def snapshot(self) -> dict[str, Any]:
        """``POST /v1/_snapshot`` -- take a local snapshot now."""
        return self._json(routes.snapshot())

    def list_repositories(self) -> dict[str, Any]:
        """``GET /v1/_snapshot`` -- every registered repository."""
        return self._json(routes.list_repositories())

    def put_repository(self, repo: str, body: Mapping[str, Any]) -> dict[str, Any]:
        """``PUT /v1/_snapshot/{repo}`` -- register a repository."""
        return self._json(routes.put_repository(repo, body))

    def get_repository(self, repo: str) -> dict[str, Any]:
        """``GET /v1/_snapshot/{repo}``"""
        return self._json(routes.get_repository(repo))

    def delete_repository(self, repo: str) -> dict[str, Any]:
        """``DELETE /v1/_snapshot/{repo}`` -- forget it. The backups are left alone."""
        return self._json(routes.delete_repository(repo))

    def backup(self, repo: str, name: str) -> dict[str, Any]:
        """``PUT /v1/_snapshot/{repo}/{name}`` -- back every index up."""
        return self._json(routes.backup(repo, name))

    def list_backups(self, repo: str) -> dict[str, Any]:
        """``GET /v1/_snapshot/{repo}/_all`` -- what is in a repository."""
        return self._json(routes.list_backups(repo))

    def delete_backup(self, repo: str, name: str) -> dict[str, Any]:
        """``DELETE /v1/_snapshot/{repo}/{name}``"""
        return self._json(routes.delete_backup(repo, name))

    def restore(
        self, repo: str, name: str, *, indices: Optional[Sequence[str]] = None
    ) -> dict[str, Any]:
        """``POST /v1/_snapshot/{repo}/{name}/_restore``.

        Will not restore over an index that exists.
        """
        return self._json(routes.restore(repo, name, indices))

    # --------------------------------------------------------- escape hatch ---

    def raw(
        self,
        method: str,
        path: str,
        *,
        params: Optional[Mapping[str, Any]] = None,
        json: Any = None,
        idempotent: bool = False,
    ) -> Any:
        """Any route this client does not wrap.

        Including the Elasticsearch-compatible surface at ``/{index}/_search``,
        ``/_bulk`` and the ``_cat`` endpoints. ``idempotent`` decides whether it
        is retried and defaults to False.
        """
        from ._transport import prepare

        return self._json(
            prepare(
                method=method, path=path, params=params, json=json, idempotent=idempotent
            )
        )

    def raw_text(
        self,
        method: str,
        path: str,
        *,
        params=None,
        json: Any = None,
        idempotent: bool = False,
    ) -> str:
        """:meth:`raw`, without parsing the answer as JSON.

        The ``_cat`` endpoints and ``/metrics`` answer in plain text, so
        :meth:`raw` would raise on them.
        """
        from ._transport import prepare

        return self._text(
            prepare(
                method=method, path=path, params=params, json=json, idempotent=idempotent
            )
        )

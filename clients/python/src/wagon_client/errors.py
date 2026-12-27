"""Errors.

Every failure the server reports arrives as
``{"error": {"type": ..., "message": ...}}`` with the status taken from the
server's own error-to-status table. The ``type`` is stable -- the server
documents it as the thing clients switch on -- so it is carried through
unchanged rather than re-derived from the status code.
"""

from __future__ import annotations

from typing import Any, Optional

__all__ = [
    "WagonError",
    "WagonAPIError",
    "ConnectionFailed",
    "IndexNotFound",
    "DocNotFound",
    "NotLeader",
    "QueryNotFound",
    "VersionConflict",
    "AlreadyExists",
    "BadRequest",
    "Unauthenticated",
    "Forbidden",
    "TooCostly",
    "TooManyRequests",
    "ServerTimeout",
    "ServerError",
    "error_from_response",
]


class WagonError(Exception):
    """Anything this client raises."""


class WagonAPIError(WagonError):
    """The server answered, and the answer was an error."""

    def __init__(
        self,
        *,
        type: str,
        message: str,
        status: int,
        method: str,
        path: str,
        body: Any = None,
    ) -> None:
        super().__init__(f"{status} {type}: {message} ({method} {path})")
        #: The server's ``error.type``. Switch on this, not on the message.
        self.type = type
        self.message = message
        self.status = status
        self.method = method
        self.path = path
        #: The parsed body, when it was JSON.
        self.body = body


class IndexNotFound(WagonAPIError):
    """No such index. ``index_not_found``, 404."""


class DocNotFound(WagonAPIError):
    """No such document in the document store. ``doc_not_found``, 404."""


class VersionConflict(WagonAPIError):
    """``if_version`` did not match, or a create found a document. 409."""


class AlreadyExists(WagonAPIError):
    """The index already exists with a different schema. 409."""


class NotLeader(WagonAPIError):
    """This node is not the leader of that shard, so the write was not applied.

    A 409 like :class:`VersionConflict`, and the opposite situation. A
    version conflict means somebody else's write landed and yours did
    not, so you re-read and decide again. This means *no* write landed:
    the record was discarded by every node. Sending the same write to the
    current leader is correct and cannot apply it twice.
    """


class QueryNotFound(WagonAPIError):
    """No such stored query. ``query_not_found``, 404."""


class BadRequest(WagonAPIError):
    """The request itself is wrong. 400, including ``schema``, ``expr`` and ``query``."""


class Unauthenticated(WagonAPIError):
    """Missing or unusable credentials. 401."""


class Forbidden(WagonAPIError):
    """Authenticated and not permitted. 403."""


class TooCostly(WagonAPIError):
    """More than this server will spend on one request.

    400 rather than 429: the same request will fail again, so ask for less
    rather than waiting.
    """


class TooManyRequests(WagonAPIError):
    """Rate limited. 429. ``retry_after`` comes from the ``Retry-After`` header."""

    def __init__(self, *, retry_after: Optional[float] = None, **kwargs: Any) -> None:
        super().__init__(**kwargs)
        self.retry_after = retry_after


class ServerTimeout(WagonAPIError):
    """The server gave up on the request. 504."""


class ServerError(WagonAPIError):
    """The server broke. 500."""


class ConnectionFailed(WagonError):
    """The request never produced an HTTP answer.

    DNS, connect, reset, or a client-side deadline. Whether the server applied
    it is unknown, which is why non-idempotent writes are not retried on this.
    """

    def __init__(self, message: str, method: str, path: str) -> None:
        super().__init__(f"{message} ({method} {path})")
        self.method = method
        self.path = path


_BY_TYPE: dict[str, type[WagonAPIError]] = {
    "index_not_found": IndexNotFound,
    "doc_not_found": DocNotFound,
    "version_conflict": VersionConflict,
    # Without these two the status fallback calls a 409 AlreadyExists and
    # a 404 DocNotFound, which is wrong in both cases.
    "not_leader": NotLeader,
    "query_not_found": QueryNotFound,
    "already_exists": AlreadyExists,
    "bad_request": BadRequest,
    "schema": BadRequest,
    "expr": BadRequest,
    "query": BadRequest,
    "unauthenticated": Unauthenticated,
    "forbidden": Forbidden,
    "too_costly": TooCostly,
    "too_many_requests": TooManyRequests,
    "timeout": ServerTimeout,
    "storage": ServerError,
    "internal": ServerError,
}


def _fallback_type(status: int) -> str:
    if status == 401:
        return "unauthenticated"
    if status == 403:
        return "forbidden"
    if status == 404:
        return "not_found"
    if status == 409:
        return "already_exists"
    if status == 429:
        return "too_many_requests"
    if status == 504:
        return "timeout"
    if status >= 500:
        return "internal"
    return "bad_request"


def error_from_response(
    *,
    status: int,
    method: str,
    path: str,
    text: str,
    retry_after: Optional[float] = None,
) -> WagonAPIError:
    """Build the right error from a response.

    A body that is not the standard envelope -- a proxy's HTML, an empty 502 --
    still has to become a typed error, so the status picks the class and the raw
    text becomes the message.
    """
    import json

    etype: Optional[str] = None
    message = text.strip()
    body: Any = None
    try:
        body = json.loads(text)
        if isinstance(body, dict) and isinstance(body.get("error"), dict):
            envelope = body["error"]
            etype = envelope.get("type")
            message = envelope.get("message", message)
    except ValueError:
        pass

    if not etype:
        etype = _fallback_type(status)
    if not message:
        message = f"HTTP {status}"

    cls = _BY_TYPE.get(etype, WagonAPIError)
    kwargs: dict[str, Any] = dict(
        type=etype, message=message, status=status, method=method, path=path, body=body
    )
    if cls is TooManyRequests:
        return TooManyRequests(retry_after=retry_after, **kwargs)
    return cls(**kwargs)

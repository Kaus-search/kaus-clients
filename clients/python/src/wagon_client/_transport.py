"""The HTTP layer: a pooled httpx client, and the retry rule.

The pool is the point. ``httpx.Client`` keeps connections alive and reuses
them; a client that opens a TCP connection per search spends longer in
handshakes than the engine spends searching.

The retry decision is written once here and shared by the sync and async
clients, so the two cannot drift.
"""

from __future__ import annotations

import base64
import json as _json
import random
import time
from dataclasses import dataclass
from typing import Any, Mapping, Optional

import httpx

from .errors import ConnectionFailed, TooManyRequests, WagonAPIError, error_from_response

__all__ = ["RetryPolicy", "Auth", "build_headers", "prepare", "Prepared", "decide"]

#: Statuses worth trying again for a request that is safe to repeat.
RETRYABLE_STATUS = frozenset({429, 500, 502, 503, 504})


@dataclass(frozen=True)
class RetryPolicy:
    """How a safe-to-repeat request is retried.

    Backoff is exponential with full jitter: a fleet that failed together must
    not retry together. A ``Retry-After`` header on a 429 is honoured exactly.
    """

    #: Extra attempts after the first. 0 disables retrying.
    retries: int = 2
    #: First backoff, doubling each attempt.
    backoff: float = 0.1
    #: Ceiling for one backoff.
    max_backoff: float = 2.0

    def sleep_for(self, attempt: int, last: Optional[BaseException]) -> float:
        if isinstance(last, TooManyRequests) and last.retry_after is not None:
            return last.retry_after
        ceiling = min(self.backoff * (2 ** (attempt - 1)), self.max_backoff)
        return random.random() * ceiling


def _b64(raw: str) -> str:
    return base64.b64encode(raw.encode("utf-8")).decode("ascii")


@dataclass(frozen=True)
class Auth:
    """Credentials, in either shape the server understands."""

    header: Optional[str] = None

    @staticmethod
    def api_key(id: str, secret: str) -> "Auth":
        """``Authorization: ApiKey <base64 of id:secret>``."""
        return Auth(f"ApiKey {_b64(f'{id}:{secret}')}")

    @staticmethod
    def basic(username: str, password: str) -> "Auth":
        """``Authorization: Basic <base64 of user:password>``."""
        return Auth(f"Basic {_b64(f'{username}:{password}')}")

    @staticmethod
    def raw(header: str) -> "Auth":
        """An ``Authorization`` header value you built yourself."""
        return Auth(header)


def build_headers(auth: Optional[Auth], extra: Optional[Mapping[str, str]]) -> dict[str, str]:
    headers = {"accept": "application/json", "user-agent": "wagon-client-python"}
    if extra:
        headers.update({k.lower(): v for k, v in extra.items()})
    if auth is not None and auth.header:
        headers["authorization"] = auth.header
    return headers


@dataclass(frozen=True)
class Prepared:
    """One request, ready to send, with its retry classification."""

    method: str
    path: str
    params: dict[str, Any]
    content: Optional[bytes]
    headers: dict[str, str]
    idempotent: bool
    timeout: Optional[float]

    @property
    def attempts(self) -> int:
        return 1


def prepare(
    *,
    method: str,
    path: str,
    params: Optional[Mapping[str, Any]] = None,
    json: Any = None,
    raw_body: Optional[tuple[str, str]] = None,
    idempotent: bool,
    timeout: Optional[float] = None,
) -> Prepared:
    headers: dict[str, str] = {}
    content: Optional[bytes] = None
    if raw_body is not None:
        text, content_type = raw_body
        content = text.encode("utf-8")
        headers["content-type"] = content_type
    elif json is not None:
        content = _json.dumps(json, separators=(",", ":")).encode("utf-8")
        headers["content-type"] = "application/json"

    cleaned: dict[str, Any] = {}
    for key, value in (params or {}).items():
        if value is None:
            continue
        if isinstance(value, bool):
            cleaned[key] = "true" if value else "false"
        else:
            cleaned[key] = value

    return Prepared(
        method=method,
        path=path,
        params=cleaned,
        content=content,
        headers=headers,
        idempotent=idempotent,
        timeout=timeout,
    )


def _retry_after(response: httpx.Response) -> Optional[float]:
    raw = response.headers.get("retry-after")
    if not raw:
        return None
    try:
        return float(raw)
    except ValueError:
        return None


def decide(
    response: httpx.Response, req: Prepared, attempt: int, attempts: int
) -> tuple[Optional[str], Optional[WagonAPIError], bool]:
    """Read one response.

    Returns ``(text, error, retry)``: the body when it succeeded, otherwise the
    error and whether another attempt is worth making.
    """
    if 200 <= response.status_code < 300:
        return response.text, None, False
    error = error_from_response(
        status=response.status_code,
        method=req.method,
        path=req.path,
        text=response.text,
        retry_after=_retry_after(response),
    )
    retry = attempt + 1 < attempts and response.status_code in RETRYABLE_STATUS
    return None, error, retry


def as_connection_failure(exc: Exception, req: Prepared) -> ConnectionFailed:
    return ConnectionFailed(str(exc) or type(exc).__name__, req.method, req.path)


def sleep(seconds: float) -> None:
    time.sleep(seconds)

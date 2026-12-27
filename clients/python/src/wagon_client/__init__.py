"""Client for the Wagon search engine.

    from wagon_client import Client, incr

    with Client("http://localhost:8080") as wagon:
        wagon.counters("posts", "p1", [incr("likes")])
        found = wagon.search("posts", {
            "query": {
                "type": "script_score",
                "query": {"type": "match", "field": "title", "text": "hello"},
                "expr": 'score() * saturation(counter("likes"), 50.0)',
            },
        })

An :class:`AsyncClient` with the same surface is in ``wagon_client.async_client``
and re-exported here.
"""

from ._transport import Auth, RetryPolicy
from .async_client import AsyncClient
from .client import Client
from .errors import (
    AlreadyExists,
    BadRequest,
    ConnectionFailed,
    DocNotFound,
    Forbidden,
    IndexNotFound,
    NotLeader,
    QueryNotFound,
    ServerError,
    ServerTimeout,
    TooCostly,
    TooManyRequests,
    Unauthenticated,
    VersionConflict,
    WagonAPIError,
    WagonError,
)
from .models import analyzer, counter, field, incr, set_counter, set_field

__version__ = "0.1.0"

__all__ = [
    "Client",
    "AsyncClient",
    "Auth",
    "RetryPolicy",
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
    "field",
    "analyzer",
    "counter",
    "incr",
    "set_counter",
    "set_field",
    "__version__",
]

"""Wire shapes for the Wagon native (``/v1``) API.

These are ``TypedDict``s, not dataclasses, because they *are* the JSON the
server sends: the Rust types are serde-serialised, so a dict with the right keys
is already the wire format. Using TypedDicts keeps that honest -- there is no
conversion layer to fall out of date -- while still typechecking.

Builders at the bottom (``field``, ``counter``, ``incr``, ...) exist for the
shapes that are tedious to spell by hand.
"""

from __future__ import annotations

from typing import Any, Literal, Mapping, Sequence, TypedDict, Union

__all__ = [
    "Value",
    "FieldDef",
    "CounterDef",
    "IndexSchema",
    "IndexStats",
    "IndexInfo",
    "Acknowledged",
    "Query",
    "SortKey",
    "Collapse",
    "Aggregation",
    "Highlight",
    "HighlightField",
    "Rerank",
    "AnalyzerDef",
    "analyzer",
    "SearchRequest",
    "Hit",
    "SearchResponse",
    "CountResponse",
    "Document",
    "UpdateOp",
    "CounterOp",
    "WriteOp",
    "WriteResponse",
    "BulkItem",
    "BulkResponse",
    "GetDocResponse",
    "MgetItem",
    "MgetResponse",
    "AnalyzeToken",
    "AnalyzeResponse",
    "ExplainResponse",
    "NamedQuery",
    "RoleResponse",
    "ClusterHealth",
    "Refresh",
    "field",
    "counter",
    "incr",
    "set_counter",
    "set_field",
]

#: A field value. The server's ``Value`` is an untagged enum, so on the wire it
#: is plain JSON. Dates are epoch milliseconds, serialised as a number.
Value = Any

#: ``{"type": "...", ...}``: a tagged union the server deserialises into its
#: ``Query`` enum. Spelling it as a plain mapping keeps every variant reachable
#: without a class per variant; the README lists them.
Query = Mapping[str, Any]

#: ``{"type": "terms"|"range"|"cardinality"|"value_count"|"stats"|"filter", ...}``
Aggregation = Mapping[str, Any]

#: ``{"id": ..., **fields}``. The id is lifted out of the object server-side, so
#: a field named ``id`` *is* the document id.
Document = Mapping[str, Any]

#: ``{"kind": "set"|"set_if_absent"|"unset"|"incr"|"append_unique"|
#: "remove_values"|"trim", ...}``
UpdateOp = Mapping[str, Any]

#: ``{"kind": "set"|"incr"|"add_to_set"|"remove_from_set"|"trim_set", ...}``
CounterOp = Mapping[str, Any]

#: One line of a ``_bulk`` body: ``{"op": "index"|"update"|"delete"|"counters"|
#: "delete_by_query"|"doc_put"|"doc_delete", ...}``
WriteOp = Mapping[str, Any]

#: ``?refresh=`` on a write: ``False`` returns once the writer applied it,
#: ``True`` commits now, ``"wait_for"`` waits for the next scheduled commit.
Refresh = Union[bool, Literal["wait_for"]]


class FieldDef(TypedDict, total=False):
    name: str
    type: Literal[
        "text",
        "keyword",
        "i64",
        "u64",
        "f64",
        "bool",
        "date",
        "json",
        "dense_vector",
    ]
    analyzer: str
    search_as_you_type: bool
    positions: bool
    lowercase: bool
    #: Returned in a hit's ``source``. Defaults to True.
    #:
    #: ``False`` keeps the field searchable and keeps it out of every
    #: response. It does not survive ``_update``: a partial update rebuilds
    #: the document from what the index stores, so an unstored field is not
    #: there to be rebuilt.
    stored: bool
    #: Searchable. Defaults to True. ``False`` with ``fast`` gives a column
    #: you can sort, aggregate and rank on without paying to index it.
    indexed: bool
    #: Columnar fast field. Required to sort on, aggregate on, or read inside a
    #: ranking expression. Defaults to False.
    #:
    #: A ``dense_vector`` must set it: its values are read per candidate
    #: document while scoring, which is what a fast field is.
    fast: bool
    #: May hold several values per document. Without it, indexing an array is
    #: a 400. A ``dense_vector`` must *not* set it -- it already is one.
    multi: bool
    #: Vector length, for a ``dense_vector``. Required there, and a query
    #: vector of a different length is refused rather than scored.
    dims: int
    #: ``cosine`` (the default), ``dot_product`` or ``l2``.
    similarity: Literal["cosine", "dot_product", "l2"]


class CounterDef(TypedDict, total=False):
    name: str
    type: Literal["i64", "f64", "i64_set"]
    default: float


class AnalyzerDef(TypedDict, total=False):
    """A named analyzer that a text field calls for by name.

    Synonyms are the reason to reach for one::

        client.create_index("shop", {
            "id_field": "id",
            "analyzers": [analyzer("withsyn", base="english",
                                   synonyms=[["laptop", "notebook", "computer"]])],
            "fields": [field("id", "keyword"),
                       field("body", "text", analyzer="withsyn")],
        })

    A search for ``notebook`` then finds a document that says ``laptop``.
    No query option can do that: the expansion happens at index time, so
    it is a property of the mapping rather than of the search.
    """

    name: str
    #: What it is built from: ``standard``, ``english``, and so on.
    base: str
    #: Groups of interchangeable terms. Every term in a group matches every
    #: other, and groups sharing a term are merged, so the order they are
    #: written in cannot change what a query expands to. Single words only:
    #: a term with a space is refused when the index is created.
    synonyms: Sequence[Sequence[str]]


class IndexSchema(TypedDict, total=False):
    name: str
    id_field: str
    fields: Sequence[FieldDef]
    counters: Sequence[CounterDef]
    analyzers: Sequence[AnalyzerDef]
    #: Names the field a streaming index is sliced by. A performance choice
    #: with a sharp edge -- the server's own docs say the curves do not
    #: cross -- so read ``docs/streaming.md`` before reaching for it.
    streaming: str
    commit_interval_ms: int
    shards: int
    routing_field: str
    shard_nodes: Sequence[Any]


class IndexStats(TypedDict):
    num_docs: int
    num_doc_store_records: int
    num_counter_records: int
    last_offset: int
    committed_offset: int


class IndexInfo(TypedDict):
    schema: IndexSchema
    stats: IndexStats


class Acknowledged(TypedDict):
    acknowledged: bool
    index: str
    created: bool


class SortKey(TypedDict, total=False):
    #: Field name, ``_score``, or ``_expr`` with ``expr`` set.
    field: str
    desc: bool
    expr: str
    missing_last: bool


class Collapse(TypedDict, total=False):
    field: str
    inner_hits: int


class HighlightField(TypedDict, total=False):
    #: Characters per snippet. The server picks a default when absent.
    fragment_size: int


class Highlight(TypedDict, total=False):
    """Ask for matched snippets, returned per hit under ``highlight``.

    Highlighting reads the field's term positions, so a ``text`` field
    declared ``positions: False`` cannot be highlighted.
    """

    fields: Mapping[str, HighlightField]
    #: Defaults to ``<em>``.
    pre_tag: str
    #: Defaults to ``</em>``.
    post_tag: str


class Rerank(TypedDict, total=False):
    """A second scoring pass over the top ``window`` hits of the first.

    The window is the point: the expression may be expensive -- it can read
    counters, which the first pass does not -- so it runs over a bounded
    prefix rather than every match. A window smaller than ``size`` leaves
    the tail unranked without saying so, so keep it at least as large.
    """

    expr: str
    window: int


# Functional syntax, because `from` is a keyword and the server's field is
# spelled `from`. A dict literal `{"from": 20, "size": 10}` is the request.
SearchRequest = TypedDict(
    "SearchRequest",
    {
        "index": str,
        "query": Query,
        "from": int,
        "size": int,
        "sort": Sequence[SortKey],
        "collapse": Collapse,
        "aggs": Mapping[str, Aggregation],
        "source": Sequence[str],
        # Applied after ``source``, as in Elasticsearch, so a field named in
        # both is left out.
        "source_exclude": Sequence[str],
        "params": Mapping[str, Value],
        "rerank": Rerank,
        "highlight": Highlight,
        "timeout_ms": int,
        "track_total_hits": bool,
        "routing": str,
        "cursor": str,
    },
    total=False,
)


class Hit(TypedDict, total=False):
    id: str
    score: float
    source: Mapping[str, Value]
    sort_values: Sequence[Value]
    inner_hits: Sequence["Hit"]
    #: Matched snippets per field, when the request asked for them.
    highlight: Mapping[str, Sequence[str]]


class SearchResponse(TypedDict, total=False):
    took_ms: int
    total: int
    #: True when the deadline cut the search short. The hits are then a
    #: partial answer and ``total`` counts only what was reached; nothing
    #: else in the response tells them apart from a complete one.
    #: True when the deadline cut the search short. The hits are then a
    #: partial answer and ``total`` counts only what was reached; nothing
    #: else in the response tells them apart from a complete one.
    timed_out: bool
    hits: Sequence[Hit]
    aggs: Mapping[str, Any]
    cursor: str


class CountResponse(TypedDict):
    index: str
    count: int


class WriteResponse(TypedDict, total=False):
    index: str
    id: str
    #: ``created``, ``updated`` or ``deleted``.
    result: str
    #: Position in the write log. What was made durable.
    offset: int
    version: int


class BulkItem(TypedDict, total=False):
    item: int
    op: str
    status: int
    id: str
    offset: int
    version: int
    error: Mapping[str, str]


class BulkResponse(TypedDict):
    took_ms: int
    #: True when any item failed. The rest still applied.
    errors: bool
    items: Sequence[BulkItem]


class GetDocResponse(TypedDict):
    index: str
    id: str
    found: bool
    version: int
    source: Any


class MgetItem(TypedDict, total=False):
    id: str
    found: bool
    version: int
    source: Any


class MgetResponse(TypedDict):
    docs: Sequence[MgetItem]


class AnalyzeToken(TypedDict):
    token: str
    start_offset: int
    end_offset: int
    position: int


class AnalyzeResponse(TypedDict):
    analyzer: str
    tokens: Sequence[AnalyzeToken]


class ExplainResponse(TypedDict):
    id: str
    matched: bool
    score: float
    explanation: Any


class NamedQuery(TypedDict, total=False):
    name: str
    index: str
    description: str
    defaults: Mapping[str, Value]
    #: A ``SearchRequest`` as JSON, with ``{{param}}`` placeholders.
    template: Mapping[str, Any]


class RoleResponse(TypedDict, total=False):
    role: Literal["leader", "follower"]
    epoch_at: int
    epoch_by: str


class ClusterHealth(TypedDict, total=False):
    cluster_name: str
    status: Literal["green", "yellow", "red"]
    timed_out: bool
    number_of_nodes: int
    number_of_data_nodes: int
    active_primary_shards: int
    active_shards: int
    relocating_shards: int
    initializing_shards: int
    unassigned_shards: int
    delayed_unassigned_shards: int
    number_of_pending_tasks: int
    number_of_in_flight_fetch: int
    task_max_waiting_in_queue_millis: int
    active_shards_percent_as_number: float


# ---------------------------------------------------------------- builders ---


def field(
    name: str,
    type: str,
    *,
    fast: bool = False,
    stored: bool = True,
    indexed: bool = True,
    multi: bool = False,
    **extra: Any,
) -> FieldDef:
    """A field definition.

    ``extra`` carries the per-type options: ``analyzer``,
    ``search_as_you_type`` and ``positions`` for text, ``lowercase`` for
    keyword, ``dims`` and ``similarity`` for ``dense_vector``.

    A ``dense_vector`` must also be ``fast=True`` -- its values are read per
    candidate document while scoring -- and must not set ``multi``, which it
    already implies.
    """
    out: dict[str, Any] = {
        "name": name,
        "type": type,
        "stored": stored,
        "indexed": indexed,
    }
    if fast:
        out["fast"] = True
    if multi:
        out["multi"] = True
    out.update(extra)
    return out  # type: ignore[return-value]


def counter(name: str, type: str = "i64", default: float | None = None) -> CounterDef:
    """A counter definition. ``type`` is ``i64``, ``f64`` or ``i64_set``."""
    out: dict[str, Any] = {"name": name, "type": type}
    if default is not None:
        out["default"] = default
    return out  # type: ignore[return-value]


def analyzer(
    name: str,
    base: str | None = None,
    synonyms: Sequence[Sequence[str]] | None = None,
) -> AnalyzerDef:
    """A named analyzer, which a text field then calls for by name.

    ``synonyms`` is a list of groups; every term in a group matches every
    other. Single words only -- a term with a space in it is refused when
    the index is created.
    """
    out: dict[str, Any] = {"name": name}
    if base is not None:
        out["base"] = base
    if synonyms is not None:
        out["synonyms"] = [list(g) for g in synonyms]
    return out  # type: ignore[return-value]


def incr(name: str, by: float = 1) -> CounterOp:
    """Bump a counter. The hot path."""
    return {"kind": "incr", "name": name, "by": by}


def set_counter(name: str, value: float) -> CounterOp:
    """Set a counter outright."""
    return {"kind": "set", "name": name, "value": value}


def set_field(name: str, value: Value) -> UpdateOp:
    """Set a document field."""
    return {"kind": "set", "field": name, "value": value}

/**
 * Wire types for the Wagon native (`/v1`) API.
 *
 * These mirror the server's serde-serialised Rust types one for one. Where a
 * Rust enum is tagged — `#[serde(tag = "type")]` on `Query`, `tag = "op"` on
 * `WriteOp`, `tag = "kind"` on `UpdateOp` and `CounterOp` — the TypeScript is a
 * discriminated union on the same key, so `switch` narrows the way the Rust
 * `match` does.
 */

// --------------------------------------------------------------- values ---

/**
 * A field value. The server's `Value` is an untagged enum, so on the wire it is
 * just JSON. Dates are epoch milliseconds, serialised as a plain number — the
 * server builds `Value::Date` from the schema, never from parsing.
 */
export type Value =
  | null
  | boolean
  | number
  | string
  | Value[]
  | { [key: string]: Value };

// --------------------------------------------------------------- schema ---

export type Similarity = 'cosine' | 'dot_product' | 'l2';

export type FieldType =
  | {
      type: 'text';
      /** Analyzer name from the registry. Defaults to `standard` server-side. */
      analyzer?: string;
      /** Index shingles and an edge-ngram field, for search-as-you-type. */
      search_as_you_type?: boolean;
      /** Term positions. Required for phrase and phrase-prefix queries. */
      positions?: boolean;
    }
  | {
      type: 'keyword';
      /** Also index a folded form, for case-insensitive term/prefix/regexp. */
      lowercase?: boolean;
    }
  | { type: 'i64' }
  | { type: 'u64' }
  | { type: 'f64' }
  | { type: 'bool' }
  /** Epoch milliseconds. */
  | { type: 'date' }
  | {
      type: 'dense_vector';
      /**
       * Vector length. Every document's vector must have exactly this many
       * values and so must a query's: a similarity between vectors of
       * different lengths is a different question, not a weaker answer.
       */
      dims: number;
      /** Defaults to `cosine`, the usual choice for text embeddings. */
      similarity?: Similarity;
    }
  /** Stored, not indexed. */
  | { type: 'json' };

export type FieldDef = FieldType & {
  name: string;
  /** Returned in `_source`. Defaults to true. */
  stored?: boolean;
  /** Searchable. Defaults to true. */
  indexed?: boolean;
  /**
   * Columnar fast field. Required to sort on, aggregate on, or read inside a
   * ranking expression. Defaults to false — a field you plan to rank on and
   * forgot to mark `fast` is the most common schema mistake.
   *
   * A `dense_vector` must set it: its values are read per candidate document
   * while scoring, which is what a fast field is, and the server refuses the
   * mapping without it.
   */
  fast?: boolean;
  /**
   * May hold several values per document. Without it, indexing an array is a
   * 400. A `dense_vector` must *not* set it — it already is one.
   */
  multi?: boolean;
};

export type CounterType = 'i64' | 'f64' | 'i64_set';

export interface CounterDef {
  name: string;
  type: CounterType;
  default?: number | null;
}

/**
 * One node per shard, or every copy of each shard with the primary first.
 */
export type ShardNodes = string[] | string[][];

/**
 * A named analyzer that a text field calls for by name.
 *
 * Synonyms are the reason to reach for one:
 *
 * ```ts
 * await client.createIndex('shop', {
 *   id_field: 'id',
 *   analyzers: [{ name: 'withsyn', base: 'english',
 *                 synonyms: [['laptop', 'notebook', 'computer']] }],
 *   fields: [
 *     { name: 'id', type: 'keyword' },
 *     { name: 'body', type: 'text', analyzer: 'withsyn' },
 *   ],
 * });
 * ```
 *
 * A search for `notebook` then finds a document that says `laptop`. No
 * query option can do that — the expansion happens at index time, so it
 * is a property of the mapping, not of the search.
 */
export interface AnalyzerDef {
  name: string;
  /** What it is built from: `standard`, `english`, and so on. */
  base?: string;
  /**
   * Groups of interchangeable terms. Every term in a group matches every
   * other, and groups sharing a term are merged, so the order they are
   * written in cannot change what a query expands to. Single words only:
   * a term with a space is refused when the index is created.
   */
  synonyms?: string[][];
}

export interface IndexSchema {
  name?: string;
  /** Field holding the document id. Must be a keyword. Defaults to `id`. */
  id_field?: string;
  fields: FieldDef[];
  counters?: CounterDef[];
  analyzers?: AnalyzerDef[];
  /**
   * Names the field a streaming index is sliced by. A performance choice
   * with a sharp edge — the server's own docs say the curves do not cross
   * — so read `docs/streaming.md` before reaching for it.
   */
  streaming?: string | null;
  /** Commit cadence. Readers see writes after the next commit. Default 1000. */
  commit_interval_ms?: number;
  /** Default 1. Part of the on-disk layout: changing it means reindexing. */
  shards?: number;
  /** Field deciding a document's shard. Defaults to the id field. */
  routing_field?: string | null;
  shard_nodes?: ShardNodes | null;
}

export interface IndexStats {
  num_docs: number;
  num_doc_store_records: number;
  num_counter_records: number;
  last_offset: number;
  committed_offset: number;
}

export interface IndexInfo {
  schema: Required<Pick<IndexSchema, 'name'>> & IndexSchema;
  stats: IndexStats;
}

export interface IndexList {
  indices: string[];
}

export interface Acknowledged {
  acknowledged: boolean;
  index: string;
  /** True when this call created the index; false when it already existed. */
  created: boolean;
}

// ---------------------------------------------------------------- query ---

/** Edit distance: a fixed number, or length-tiered. */
export type Fuzziness = number | { low: number; high: number };

export interface FieldBoost {
  field: string;
  /** Defaults to 1.0. */
  boost?: number;
}

export type ScoreMode = 'replace' | 'multiply' | 'sum' | 'min' | 'max';

export type Query =
  | { type: 'match_all' }
  | { type: 'match_none' }
  | {
      type: 'term';
      field: string;
      value: Value;
      /**
       * Match the field's folded form. Needs a keyword declared
       * `lowercase: true`, which is what writes the folded subfield; a
       * `text` field is already folded by its analyzer. Asking for it on an
       * unfolded keyword is refused by name rather than answered
       * case-sensitively.
       */
      case_insensitive?: boolean;
    }
  /**
   * The `k` nearest vectors by the field's similarity.
   *
   * The clause matches at most `k` documents, so a `bool` that filters
   * *after* it can return fewer — filter inside the `bool` alongside it, not
   * around a `knn` you expected `k` hits from.
   */
  | { type: 'knn'; field: string; vector: number[]; k: number }
  | { type: 'terms'; field: string; values: Value[] }
  | {
      type: 'range';
      field: string;
      gte?: Value;
      gt?: Value;
      lte?: Value;
      lt?: Value;
    }
  | { type: 'exists'; field: string }
  | {
      type: 'match';
      field: string;
      text: string;
      operator?: 'or' | 'and';
      fuzziness?: Fuzziness;
      boost?: number;
    }
  | {
      type: 'multi_match';
      fields: FieldBoost[];
      text: string;
      operator?: 'or' | 'and';
      fuzziness?: Fuzziness;
      tie_breaker?: number;
    }
  | { type: 'phrase'; field: string; text: string; slop?: number; boost?: number }
  | { type: 'phrase_prefix'; field: string; text: string; boost?: number }
  | {
      type: 'match_bool_prefix';
      field: string;
      text: string;
      operator?: 'or' | 'and';
      fuzziness?: Fuzziness;
      minimum_should_match?: number;
      boost?: number;
    }
  | { type: 'dis_max'; queries: Query[]; tie_breaker?: number; boost?: number }
  | { type: 'prefix'; field: string; value: string; case_insensitive?: boolean }
  | {
      type: 'fuzzy';
      field: string;
      value: string;
      fuzziness?: Fuzziness;
      transpositions?: boolean;
    }
  | { type: 'regexp'; field: string; pattern: string; case_insensitive?: boolean }
  | { type: 'wildcard'; field: string; pattern: string; case_insensitive?: boolean }
  | {
      type: 'bool';
      must?: Query[];
      should?: Query[];
      /** Contributes no score. Prefer this to `must` for pure filtering. */
      filter?: Query[];
      must_not?: Query[];
      minimum_should_match?: number;
    }
  | { type: 'const_score'; query: Query; boost?: number }
  | { type: 'boost'; query: Query; boost: number }
  | {
      type: 'script_score';
      query: Query;
      /** Source of a wagon-expr expression over fast fields, counters and params. */
      expr: string;
      mode?: ScoreMode;
      min_score?: number;
    }
  | { type: 'script_filter'; query: Query; expr: string };

// --------------------------------------------------------------- search ---

export interface SortKey {
  /** Field name, `_score`, or `_expr` with `expr` set. */
  field: string;
  desc?: boolean;
  expr?: string;
  missing_last?: boolean;
}

export interface Collapse {
  field: string;
  /** Also return this many further hits within each group. */
  inner_hits?: number;
}

export interface RangeBucket {
  key?: string;
  from?: number;
  to?: number;
}

export interface FilterBucket {
  key: string;
  query: Query;
}

export type Aggregation =
  | {
      type: 'terms';
      field: string;
      /** Defaults to 10. */
      size?: number;
      /**
       * Aggregations over the documents in each bucket. Leaving this out —
       * the usual case — keeps the fast path that counts terms straight off
       * the column without visiting documents, so the cost of asking for
       * sub-aggregations is visible in the shape of the request.
       */
      aggs?: Record<string, Aggregation>;
    }
  | { type: 'range'; field: string; ranges: RangeBucket[] }
  /** Exact distinct count: Wagon holds the whole dataset, so it does not estimate. */
  | { type: 'cardinality'; field: string }
  | { type: 'value_count'; field: string }
  | { type: 'stats'; field: string }
  /**
   * The rank is exact; the value is rounded to the bucket it fell in. The
   * only approximate aggregation here, because an exact percentile needs
   * every value kept until the end.
   */
  | { type: 'percentiles'; field: string; percents?: number[] }
  /**
   * Counts per fixed-width time bucket, keyed by the bucket's start in epoch
   * milliseconds. Fixed widths only: a calendar month is 28 to 31 days, so a
   * `calendar_interval` would need a civil calendar and a time zone, and the
   * server refuses one by name rather than quietly rounding a month to 30
   * days.
   */
  | {
      type: 'date_histogram';
      field: string;
      interval_ms: number;
      /**
       * `0` (the default) fills the gaps between the first and last
       * non-empty bucket, because a chart with a missing Tuesday draws a
       * line from Monday to Wednesday and hides the outage. `1` returns only
       * the buckets that hold something.
       */
      min_doc_count?: number;
    }
  | { type: 'filter'; query: Query; aggs?: Record<string, Aggregation> }
  /**
   * Several named `filter` buckets over one pass of the matching documents.
   * A document may land in more than one: these are independent predicates,
   * not a partition.
   */
  | {
      type: 'filters';
      buckets: FilterBucket[];
      aggs?: Record<string, Aggregation>;
      /** Answer `buckets` as an array in the order asked for. */
      anonymous?: boolean;
    }
  /**
   * The best documents in a bucket rather than a number about them: what
   * "the three newest per category" needs, without N+1 round trips that also
   * stop seeing the same instant.
   *
   * Ordered as a search with no `sort` is — score descending, id breaking
   * ties. An explicit sort inside `top_hits` is refused rather than ignored.
   */
  | { type: 'top_hits'; size?: number };

export interface HighlightField {
  /** Characters per snippet. The server picks a default when absent. */
  fragment_size?: number;
}

/**
 * Ask for matched snippets, returned per hit in `Hit.highlight`.
 *
 * Highlighting reads the field's term positions, so a `text` field declared
 * `positions: false` cannot be highlighted.
 */
export interface Highlight {
  fields: Record<string, HighlightField>;
  /** Defaults to `<em>`. */
  pre_tag?: string;
  /** Defaults to `</em>`. */
  post_tag?: string;
}

/**
 * A second scoring pass over the top `window` hits of the first.
 *
 * The window is the point: the expression may be expensive — it can read
 * counters, which the first pass does not — so it runs over a bounded
 * prefix rather than every match. A window smaller than `size` leaves the
 * tail unranked without saying so, so keep it at least as large.
 */
export interface Rerank {
  expr: string;
  window: number;
}

export interface SearchRequest {
  /** Filled in from the index argument; supplying a different one is an error. */
  index?: string;
  query?: Query;
  from?: number;
  /** Defaults to 10. */
  size?: number;
  sort?: SortKey[];
  collapse?: Collapse;
  aggs?: Record<string, Aggregation>;
  /** Fields to return. Empty returns the whole stored source. */
  source?: string[];
  /**
   * Fields to drop from the returned source. Applied after `source`, as in
   * Elasticsearch, so a field named in both is left out.
   */
  source_exclude?: string[];
  /** A second scoring pass over the top hits of the first. */
  rerank?: Rerank;
  /** Matched snippets, which arrive in each hit's `highlight`. */
  highlight?: Highlight;
  /** Visible to ranking and filter expressions as `param("name")`. */
  params?: Record<string, Value>;
  timeout_ms?: number;
  /**
   * Defaults to false, in which case `total` is a lower bound rather than the
   * real number of matches.
   */
  track_total_hits?: boolean;
  /** Assertion that the query cannot match documents on other shards. */
  routing?: string;
  /** Point-in-time cursor for deep iteration. */
  cursor?: string;
  /** The last hit's `sort_values`, to get the page after it. Needs `sort`. */
  search_after?: Value[];
  /** Narrows the hits and leaves the aggregations alone. */
  post_filter?: Query;
}

export interface Hit {
  id: string;
  score: number;
  source?: Record<string, Value>;
  sort_values?: Value[];
  inner_hits?: Hit[];
  /** Matched snippets per field, when the request asked for them. */
  highlight?: Record<string, string[]>;
}

export interface SearchResponse {
  took_ms: number;
  total: number;
  /** True when the deadline cut the search short. Results are partial. */
  timed_out: boolean;
  hits: Hit[];
  aggs?: Record<string, unknown>;
  cursor?: string;
}

export interface CountResponse {
  index: string;
  count: number;
}

// --------------------------------------------------------------- writes ---

/** `{id, ...fields}`: the id is lifted out, everything else is a field. */
export type Document = { id: string } & Record<string, Value>;

export type UpdateOp =
  | { kind: 'set'; field: string; value: Value }
  /** Set only when the field is currently absent or null. */
  | { kind: 'set_if_absent'; field: string; value: Value }
  | { kind: 'unset'; field: string }
  | { kind: 'incr'; field: string; by: number }
  /** Append, skipping values already present. */
  | { kind: 'append_unique'; field: string; values: Value[] }
  | { kind: 'remove_values'; field: string; values: Value[] }
  /** Keep at most `max` values, dropping the oldest first. */
  | { kind: 'trim'; field: string; max: number };

export type CounterOp =
  | { kind: 'set'; name: string; value: number }
  | { kind: 'incr'; name: string; by: number }
  | { kind: 'add_to_set'; name: string; values: number[] }
  | { kind: 'remove_from_set'; name: string; values: number[] }
  | { kind: 'trim_set'; name: string; max: number };

/** One line of a `_bulk` body. */
export type WriteOp =
  | { op: 'index'; doc: Document; if_version?: number }
  | { op: 'update'; id: string; ops: UpdateOp[]; upsert?: Document }
  | { op: 'delete'; id: string }
  | { op: 'counters'; id: string; ops: CounterOp[] }
  | { op: 'delete_by_query'; query: Query }
  /** Document-store write, outside the inverted index. */
  | { op: 'doc_put'; id: string; value: unknown; if_version?: number }
  | { op: 'doc_delete'; id: string };

export interface WriteResponse {
  index: string;
  id?: string;
  /** `created`, `updated` or `deleted`. */
  result: string;
  /** Position in the write log. What was made durable. */
  offset: number;
  version?: number;
}

export interface BulkItem {
  item: number;
  op: string;
  status: number;
  id?: string;
  offset?: number;
  version?: number;
  error?: { type: string; message: string };
}

export interface BulkResponse {
  took_ms: number;
  /** True when any item failed. The rest still applied. */
  errors: boolean;
  items: BulkItem[];
}

export interface Refreshed {
  index: string;
  refreshed: boolean;
}

/**
 * `?refresh=` on a write.
 *
 * - `false` — return as soon as the writer has applied the event (the default).
 * - `true` — commit now, so the write is searchable before the response.
 * - `wait_for` — wait for the next scheduled commit.
 */
export type RefreshMode = boolean | 'wait_for';

export interface WriteOptions {
  refresh?: RefreshMode;
  /**
   * Document-store precondition: `0` requires the document be absent, any other
   * value requires the current version to match. A mismatch is a 409.
   */
  ifVersion?: number;
}

// ------------------------------------------------------------ doc store ---

export interface GetDocResponse {
  index: string;
  id: string;
  found: boolean;
  version: number;
  source: unknown;
}

export interface MgetItem {
  id: string;
  found: boolean;
  version?: number;
  source?: unknown;
}

export interface MgetResponse {
  docs: MgetItem[];
}

// -------------------------------------------------- analyze and explain ---

export interface AnalyzeRequest {
  text: string;
  /** Use this field's analyzer. */
  field?: string;
  /** Or name an analyzer directly. */
  analyzer?: string;
}

export interface AnalyzeToken {
  token: string;
  start_offset: number;
  end_offset: number;
  position: number;
}

export interface AnalyzeResponse {
  analyzer: string;
  tokens: AnalyzeToken[];
}

export interface ExplainRequest {
  id: string;
  query?: Query;
  params?: Record<string, Value>;
}

export interface ExplainResponse {
  id: string;
  matched: boolean;
  score: number;
  explanation: unknown;
}

// -------------------------------------------------------- named queries ---

export interface NamedQuery {
  name?: string;
  index?: string;
  description?: string;
  /** Parameter values used when the caller does not supply one. */
  defaults?: Record<string, Value>;
  /** A `SearchRequest` as JSON, with `{{param}}` placeholders. */
  template: Record<string, unknown>;
}

export interface QueryList {
  queries: NamedQuery[];
}

export interface Registered {
  name: string;
  acknowledged: boolean;
}

export interface DeletedQuery {
  name: string;
  deleted: boolean;
}

// -------------------------------------------------------------- cluster ---

export interface RoleResponse {
  role: 'leader' | 'follower';
  /** Log offset this node's leadership was taken at. Absent if never held. */
  epoch_at?: number;
  epoch_by?: string;
}

export interface PromoteRequest {
  index: string;
  /** One shard, or every shard of the index this node could take over. */
  shard?: number;
  /**
   * Promote even though the current leader answers. Split-brain in one word:
   * the caller is asserting the live leader is the wrong one.
   */
  force?: boolean;
}

export interface Promoted {
  index: string;
  shard: number;
  from: string;
  epoch: { at: number; by: string };
}

export interface Skipped {
  index: string;
  shard: number;
  reason: string;
}

export interface PromoteResponse {
  promoted: Promoted[];
  skipped: Skipped[];
}

export interface LoggingResponse {
  level: string;
}

export interface HealthResponse {
  status: string;
}

export interface ReadyResponse {
  ready: boolean;
  indices: number;
  checkpoint: {
    offsets: Record<string, number>;
    /** When the oldest shard was last snapshotted. Null if one never was. */
    taken_at: number | null;
    /** Events a restart would read back from the log. Newer servers only. */
    replay?: Record<string, number>;
  };
}

export interface ClusterHealth {
  cluster_name: string;
  status: 'green' | 'yellow' | 'red';
  timed_out: boolean;
  number_of_nodes: number;
  number_of_data_nodes: number;
  active_primary_shards: number;
  active_shards: number;
  relocating_shards: number;
  initializing_shards: number;
  unassigned_shards: number;
  delayed_unassigned_shards: number;
  number_of_pending_tasks: number;
  number_of_in_flight_fetch: number;
  task_max_waiting_in_queue_millis: number;
  active_shards_percent_as_number: number;
}

// ------------------------------------------------------------- snapshot ---

export interface SnapshotResponse {
  snapshot: string;
}

export interface RepositoryBody {
  /** `fs`, or an object-storage kind the server was built with. */
  type: string;
  settings?: Record<string, unknown>;
  /** Keep at most this many backups, deleting the oldest. */
  retain?: number;
}

export interface BackupResponse {
  snapshot: string;
  repository: string;
  indices: string[];
}

export interface SnapshotEntry {
  snapshot: string;
  indices: string[];
}

export interface SnapshotList {
  snapshots: SnapshotEntry[];
}

export interface RestoreRequest {
  /** Empty or absent means every index the backup holds. */
  indices?: string[];
}

export interface RestoredIndex {
  index: string;
  shards: Record<string, number[]>;
}

export interface RestoreResponse {
  snapshot: string;
  repository: string;
  indices: RestoredIndex[];
}

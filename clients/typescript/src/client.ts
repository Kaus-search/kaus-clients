/**
 * The client.
 *
 * One `WagonClient` owns one connection pool. Make it once and keep it: that is
 * the whole reason this package exists rather than a handful of `fetch` calls.
 */

import { Transport, type TransportOptions } from './http.js';
import type {
  Acknowledged,
  AnalyzeRequest,
  AnalyzeResponse,
  BackupResponse,
  BulkResponse,
  ClusterHealth,
  CountResponse,
  CounterOp,
  DeletedQuery,
  Document,
  ExplainRequest,
  ExplainResponse,
  GetDocResponse,
  HealthResponse,
  IndexInfo,
  IndexSchema,
  LoggingResponse,
  MgetResponse,
  NamedQuery,
  PromoteRequest,
  PromoteResponse,
  Query,
  QueryList,
  ReadyResponse,
  Refreshed,
  Registered,
  RepositoryBody,
  RestoreRequest,
  RestoreResponse,
  RoleResponse,
  SearchRequest,
  SearchResponse,
  SnapshotList,
  SnapshotResponse,
  UpdateOp,
  Value,
  WriteOp,
  WriteOptions,
  WriteResponse,
} from './types.js';

export type WagonClientOptions = TransportOptions;

/** Extra query parameters the native search route accepts. */
export interface SearchOptions {
  /** Which shard to ask. Must agree with `routing` in the body if both are set. */
  routing?: string;
  /** `dfs_query_then_fetch` (default) or `query_then_fetch`. */
  searchType?: 'dfs_query_then_fetch' | 'query_then_fetch';
  /**
   * Answer from the nodes that replied when one did not. Elasticsearch defaults
   * this to true; Wagon defaults it to false, and so does this client.
   */
  allowPartialSearchResults?: boolean;
  timeoutMs?: number;
}

function writeQuery(options?: WriteOptions): Record<string, string | number | undefined> {
  if (!options) return {};
  const query: Record<string, string | number | undefined> = {};
  if (options.refresh !== undefined) {
    query.refresh = options.refresh === true ? 'true' : options.refresh === false ? 'false' : 'wait_for';
  }
  if (options.ifVersion !== undefined) query.if_version = options.ifVersion;
  return query;
}

const enc = encodeURIComponent;

export class WagonClient {
  private readonly transport: Transport;

  constructor(options: WagonClientOptions | string) {
    this.transport = new Transport(typeof options === 'string' ? { url: options } : options);
  }

  /** Close the pool. Every later call throws. */
  close(): void {
    this.transport.close();
  }

  // ----------------------------------------------------------- indices ---

  /** `GET /v1/indices` */
  async listIndices(): Promise<string[]> {
    const out = await this.transport.request<{ indices: string[] }>({
      method: 'GET',
      path: '/v1/indices',
      idempotent: true,
    });
    return out.indices;
  }

  /**
   * `PUT /v1/indices/{index}` — create an index from a schema.
   *
   * Re-sending the identical schema is a no-op and comes back with
   * `created: false`; a different one is a 409. That is why this counts as
   * idempotent and is retried.
   */
  createIndex(index: string, schema: IndexSchema): Promise<Acknowledged> {
    return this.transport.request<Acknowledged>({
      method: 'PUT',
      path: `/v1/indices/${enc(index)}`,
      body: { ...schema, name: schema.name ?? index },
      idempotent: true,
    });
  }

  /** `GET /v1/indices/{index}` — schema and stats. */
  getIndex(index: string): Promise<IndexInfo> {
    return this.transport.request<IndexInfo>({
      method: 'GET',
      path: `/v1/indices/${enc(index)}`,
      idempotent: true,
    });
  }

  /** `DELETE /v1/indices/{index}` */
  deleteIndex(index: string): Promise<Acknowledged> {
    return this.transport.request<Acknowledged>({
      method: 'DELETE',
      path: `/v1/indices/${enc(index)}`,
      idempotent: true,
    });
  }

  /** True when the index exists. Any other error is rethrown. */
  async indexExists(index: string): Promise<boolean> {
    try {
      await this.getIndex(index);
      return true;
    } catch (e) {
      if (isType(e, 'index_not_found')) return false;
      throw e;
    }
  }

  /**
   * `PUT /v1/indices/{index}/_schema` — adopt a new placement.
   *
   * Everything but `shard_nodes` must match the schema already here. This is
   * the one-hop half of a promotion, not a general schema edit.
   */
  putSchema(index: string, schema: IndexSchema): Promise<{ acknowledged: boolean }> {
    return this.transport.request({
      method: 'PUT',
      path: `/v1/indices/${enc(index)}/_schema`,
      body: { ...schema, name: schema.name ?? index },
      idempotent: true,
    });
  }

  // ------------------------------------------------------------ writes ---

  /**
   * `POST /v1/indices/{index}/_doc` — index a document, replacing any with the
   * same id.
   *
   * Not retried: see the README. With `ifVersion` it is a compare-and-set —
   * `0` requires the document be absent.
   */
  indexDocument(
    index: string,
    doc: Document,
    options?: WriteOptions,
  ): Promise<WriteResponse> {
    return this.transport.request<WriteResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_doc`,
      query: writeQuery(options),
      body: doc,
      idempotent: false,
    });
  }

  /** `POST /v1/indices/{index}/_update` — field-level update, optional upsert. */
  update(
    index: string,
    id: string,
    ops: UpdateOp[],
    options?: WriteOptions & { upsert?: Document },
  ): Promise<WriteResponse> {
    const body: { id: string; ops: UpdateOp[]; upsert?: Document } = { id, ops };
    if (options?.upsert) body.upsert = options.upsert;
    return this.transport.request<WriteResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_update`,
      query: writeQuery(options),
      body,
      idempotent: false,
    });
  }

  /**
   * `POST /v1/indices/{index}/_counters` — in-place counter ops.
   *
   * The thing Wagon is for: a like or a view mutates a column, with no reindex
   * and no commit. Never retried — `incr` applied twice is a wrong number that
   * nothing afterwards will correct.
   */
  counters(
    index: string,
    id: string,
    ops: CounterOp[],
    options?: WriteOptions,
  ): Promise<WriteResponse> {
    return this.transport.request<WriteResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_counters`,
      query: writeQuery(options),
      body: { id, ops },
      idempotent: false,
    });
  }

  /** `DELETE /v1/indices/{index}/_doc/{id}` */
  deleteDocument(index: string, id: string, options?: WriteOptions): Promise<WriteResponse> {
    return this.transport.request<WriteResponse>({
      method: 'DELETE',
      path: `/v1/indices/${enc(index)}/_doc/${enc(id)}`,
      query: writeQuery(options),
      // Deleting the same id twice leaves the same state. Safe to repeat.
      idempotent: true,
    });
  }

  /**
   * `POST /v1/indices/{index}/_bulk` — newline-delimited operations.
   *
   * A bad item fails that item only; the response carries a result per item in
   * request order, and `errors` says whether any failed. Check it: the HTTP
   * status is 200 even when half the batch was refused.
   */
  bulk(index: string, ops: WriteOp[], options?: WriteOptions): Promise<BulkResponse> {
    if (ops.length === 0) throw new TypeError('bulk needs at least one operation');
    const content = ops.map((op) => JSON.stringify(op)).join('\n') + '\n';
    return this.transport.request<BulkResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_bulk`,
      query: writeQuery(options),
      rawBody: { content, contentType: 'application/x-ndjson' },
      idempotent: false,
    });
  }

  /** `POST /v1/indices/{index}/_refresh` — commit now. */
  refresh(index: string): Promise<Refreshed> {
    return this.transport.request<Refreshed>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_refresh`,
      idempotent: true,
    });
  }

  // ------------------------------------------------------------- reads ---

  /** `POST /v1/indices/{index}/_search` */
  search(
    index: string,
    request: SearchRequest = {},
    options?: SearchOptions,
  ): Promise<SearchResponse> {
    return this.transport.request<SearchResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_search`,
      query: {
        routing: options?.routing,
        search_type: options?.searchType,
        allow_partial_search_results: options?.allowPartialSearchResults,
      },
      body: { ...request, index },
      idempotent: true,
      timeoutMs: options?.timeoutMs,
    });
  }

  /**
   * Walk every hit of a search, a page at a time, using the server's cursor.
   *
   * An empty cursor opens the iteration; the server returns a token for as long
   * as the page is full. The token carries the reader generation, so **a commit
   * invalidates it**: on an index taking writes with the default 1000ms commit
   * interval a cursor lives about a second, and the next page comes back 400.
   * This is for iterating a quiet index, not for paging a live feed.
   */
  async *scan(
    index: string,
    request: SearchRequest = {},
    options?: SearchOptions & { pageSize?: number },
  ): AsyncGenerator<SearchResponse['hits'][number], void, undefined> {
    // `""` opens an iteration; anything else continues one.
    let cursor = request.cursor ?? '';
    const size = options?.pageSize ?? request.size ?? 100;
    for (;;) {
      const page: SearchResponse = await this.search(
        index,
        { ...request, size, cursor },
        options,
      );
      for (const hit of page.hits) yield hit;
      if (!page.cursor || page.hits.length === 0) return;
      cursor = page.cursor;
    }
  }

  /** `POST /v1/indices/{index}/_count` */
  count(index: string, query?: Query): Promise<CountResponse> {
    return this.transport.request<CountResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_count`,
      body: query ? { query } : {},
      idempotent: true,
    });
  }

  /** `POST /v1/indices/{index}/_analyze` — what the analyzer does to this text. */
  analyze(index: string, request: AnalyzeRequest): Promise<AnalyzeResponse> {
    return this.transport.request<AnalyzeResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_analyze`,
      body: request,
      idempotent: true,
    });
  }

  /** `POST /v1/indices/{index}/_explain` — why a document scored what it did. */
  explain(index: string, request: ExplainRequest): Promise<ExplainResponse> {
    return this.transport.request<ExplainResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_explain`,
      body: request,
      idempotent: true,
    });
  }

  /**
   * `GET /v1/indices/{index}/_doc/{id}` — document-store read.
   *
   * Immediately consistent: it does not wait for a commit. A missing document
   * is a 404 from the server, so this throws `DocNotFoundError`; use
   * `tryGetDocument` if absence is ordinary.
   */
  getDocument(index: string, id: string): Promise<GetDocResponse> {
    return this.transport.request<GetDocResponse>({
      method: 'GET',
      path: `/v1/indices/${enc(index)}/_doc/${enc(id)}`,
      idempotent: true,
    });
  }

  /** `getDocument`, with a missing document as `null` rather than a throw. */
  async tryGetDocument(index: string, id: string): Promise<GetDocResponse | null> {
    try {
      return await this.getDocument(index, id);
    } catch (e) {
      if (isType(e, 'doc_not_found')) return null;
      throw e;
    }
  }

  /** `POST /v1/indices/{index}/_mget`. Missing ids come back `found: false`. */
  mget(index: string, ids: string[]): Promise<MgetResponse> {
    if (ids.length === 0) throw new TypeError('mget needs at least one id');
    return this.transport.request<MgetResponse>({
      method: 'POST',
      path: `/v1/indices/${enc(index)}/_mget`,
      body: { ids },
      idempotent: true,
    });
  }

  // ----------------------------------------------------- named queries ---

  /** `GET /v1/q` */
  async listNamedQueries(): Promise<NamedQuery[]> {
    const out = await this.transport.request<QueryList>({
      method: 'GET',
      path: '/v1/q',
      idempotent: true,
    });
    return out.queries;
  }

  /**
   * `PUT /v1/q/{name}` — register or replace a template.
   *
   * The template is checked against `SearchRequest` here, so a typo fails at
   * registration rather than on the first call.
   */
  putNamedQuery(name: string, query: NamedQuery): Promise<Registered> {
    return this.transport.request<Registered>({
      method: 'PUT',
      path: `/v1/q/${enc(name)}`,
      body: { ...query, name },
      idempotent: true,
    });
  }

  /**
   * `GET /v1/q/{name}?...` — run it.
   *
   * Every parameter is parsed into a typed value, bound into the template's
   * `{{placeholders}}` and also placed in `params`, where ranking expressions
   * read it. `from`, `size`, `timeout_ms` and `cursor` additionally override
   * the template's own values, so those four names are reserved.
   */
  runNamedQuery(
    name: string,
    params?: Record<string, string | number | boolean>,
  ): Promise<SearchResponse> {
    return this.transport.request<SearchResponse>({
      method: 'GET',
      path: `/v1/q/${enc(name)}`,
      query: params,
      idempotent: true,
    });
  }

  /** `DELETE /v1/q/{name}` */
  deleteNamedQuery(name: string): Promise<DeletedQuery> {
    return this.transport.request<DeletedQuery>({
      method: 'DELETE',
      path: `/v1/q/${enc(name)}`,
      idempotent: true,
    });
  }

  // ----------------------------------------------------------- cluster ---

  /** `GET /v1/_cluster/role` — whether this node accepts writes. */
  getRole(): Promise<RoleResponse> {
    return this.transport.request<RoleResponse>({
      method: 'GET',
      path: '/v1/_cluster/role',
      idempotent: true,
    });
  }

  /**
   * `PUT /v1/_cluster/role` — promote or demote without a restart.
   *
   * Not persisted: the role goes back to the deployment's on the next restart.
   */
  setRole(role: 'leader' | 'follower'): Promise<RoleResponse> {
    return this.transport.request<RoleResponse>({
      method: 'PUT',
      path: '/v1/_cluster/role',
      body: { role },
      idempotent: true,
    });
  }

  /**
   * `POST /v1/_cluster/promote` — take over shards whose leader is gone.
   *
   * Refused while the current leader answers a health check, unless `force`.
   * Not retried: promotion moves leadership and the second attempt is not the
   * same question as the first.
   */
  promote(request: PromoteRequest): Promise<PromoteResponse> {
    return this.transport.request<PromoteResponse>({
      method: 'POST',
      path: '/v1/_cluster/promote',
      body: request,
      idempotent: false,
    });
  }

  /** `GET /v1/_logging` — the log filter in force. */
  getLogging(): Promise<LoggingResponse> {
    return this.transport.request<LoggingResponse>({
      method: 'GET',
      path: '/v1/_logging',
      idempotent: true,
    });
  }

  /** `PUT /v1/_logging` — a level, or a full `RUST_LOG`-style directive. */
  setLogging(level: string): Promise<LoggingResponse> {
    return this.transport.request<LoggingResponse>({
      method: 'PUT',
      path: '/v1/_logging',
      body: { level },
      idempotent: true,
    });
  }

  /** `GET /healthz` — liveness. Never touches the engine. */
  health(): Promise<HealthResponse> {
    return this.transport.request<HealthResponse>({
      method: 'GET',
      path: '/healthz',
      idempotent: true,
    });
  }

  /**
   * `GET /readyz` — readiness. 503 until the snapshot is restored and the WAL
   * tail replayed, so this returns `null` rather than throwing on 503.
   */
  async ready(): Promise<ReadyResponse | null> {
    try {
      return await this.transport.request<ReadyResponse>({
        method: 'GET',
        path: '/readyz',
        idempotent: true,
        // A 503 here is the answer, not a failure worth retrying.
      });
    } catch (e) {
      if (e && typeof e === 'object' && (e as { status?: number }).status === 503) return null;
      throw e;
    }
  }

  /**
   * `GET /_cluster/health` — the whole cluster, with one liveness probe per
   * named node. Not the endpoint to poll from a kubelet; `health()` is.
   */
  clusterHealth(index?: string): Promise<ClusterHealth> {
    return this.transport.request<ClusterHealth>({
      method: 'GET',
      path: index ? `/_cluster/health/${enc(index)}` : '/_cluster/health',
      idempotent: true,
    });
  }

  /** `GET /metrics` — Prometheus text. */
  metrics(): Promise<string> {
    return this.transport.requestText({
      method: 'GET',
      path: '/metrics',
      idempotent: true,
    });
  }

  // ---------------------------------------------------------- snapshots ---

  /** `POST /v1/_snapshot` — take a local snapshot now. Returns its id. */
  snapshot(): Promise<SnapshotResponse> {
    return this.transport.request<SnapshotResponse>({
      method: 'POST',
      path: '/v1/_snapshot',
      idempotent: false,
    });
  }

  /** `GET /v1/_snapshot` — every registered repository. */
  listRepositories(): Promise<{ repositories: Record<string, unknown> }> {
    return this.transport.request({
      method: 'GET',
      path: '/v1/_snapshot',
      idempotent: true,
    });
  }

  /** `PUT /v1/_snapshot/{repo}` — register a repository. */
  putRepository(repo: string, body: RepositoryBody): Promise<{ acknowledged: boolean }> {
    return this.transport.request({
      method: 'PUT',
      path: `/v1/_snapshot/${enc(repo)}`,
      body,
      idempotent: true,
    });
  }

  /** `GET /v1/_snapshot/{repo}` */
  getRepository(repo: string): Promise<unknown> {
    return this.transport.request({
      method: 'GET',
      path: `/v1/_snapshot/${enc(repo)}`,
      idempotent: true,
    });
  }

  /**
   * `DELETE /v1/_snapshot/{repo}` — forget a repository.
   *
   * The backups in it are left alone.
   */
  deleteRepository(repo: string): Promise<{ acknowledged: boolean }> {
    return this.transport.request({
      method: 'DELETE',
      path: `/v1/_snapshot/${enc(repo)}`,
      idempotent: true,
    });
  }

  /** `PUT /v1/_snapshot/{repo}/{name}` — back every index up into a repository. */
  backup(repo: string, name: string): Promise<BackupResponse> {
    return this.transport.request<BackupResponse>({
      method: 'PUT',
      path: `/v1/_snapshot/${enc(repo)}/${enc(name)}`,
      idempotent: false,
    });
  }

  /**
   * `GET /v1/_snapshot/{repo}/_all` — what is in a repository.
   *
   * The server ignores the name segment and always lists everything, so this
   * takes no name. Filter the result yourself.
   */
  listBackups(repo: string): Promise<SnapshotList> {
    return this.transport.request<SnapshotList>({
      method: 'GET',
      path: `/v1/_snapshot/${enc(repo)}/_all`,
      idempotent: true,
    });
  }

  /** `DELETE /v1/_snapshot/{repo}/{name}` */
  deleteBackup(repo: string, name: string): Promise<{ acknowledged: boolean }> {
    return this.transport.request({
      method: 'DELETE',
      path: `/v1/_snapshot/${enc(repo)}/${enc(name)}`,
      idempotent: true,
    });
  }

  /**
   * `POST /v1/_snapshot/{repo}/{name}/_restore`.
   *
   * Will not restore over an index that exists: restore under another name, or
   * delete first.
   */
  restore(repo: string, name: string, request: RestoreRequest = {}): Promise<RestoreResponse> {
    return this.transport.request<RestoreResponse>({
      method: 'POST',
      path: `/v1/_snapshot/${enc(repo)}/${enc(name)}/_restore`,
      body: request,
      idempotent: false,
    });
  }

  // --------------------------------------------------------- escape hatch ---

  /**
   * Any route this client does not wrap, including the Elasticsearch-compatible
   * surface at `/{index}/_search` and the `_cat` endpoints.
   *
   * `idempotent` decides whether it is retried, and defaults to false. Say true
   * only when repeating the call cannot change the result.
   */
  raw<T = unknown>(args: {
    method: string;
    path: string;
    query?: Record<string, string | number | boolean | undefined>;
    body?: unknown;
    idempotent?: boolean;
  }): Promise<T> {
    return this.transport.request<T>({
      method: args.method,
      path: args.path,
      query: args.query,
      body: args.body,
      idempotent: args.idempotent ?? false,
    });
  }

  /**
   * `raw`, without parsing the answer as JSON.
   *
   * The `_cat` endpoints and `/metrics` answer in plain text, so `raw` would
   * throw on them.
   */
  rawText(args: {
    method: string;
    path: string;
    query?: Record<string, string | number | boolean | undefined>;
    body?: unknown;
    idempotent?: boolean;
  }): Promise<string> {
    return this.transport.requestText({
      method: args.method,
      path: args.path,
      query: args.query,
      body: args.body,
      idempotent: args.idempotent ?? false,
    });
  }
}

function isType(e: unknown, type: string): boolean {
  return !!e && typeof e === 'object' && (e as { type?: string }).type === type;
}

/** Shorthand for the common counter bump. */
export function incr(name: string, by = 1): CounterOp {
  return { kind: 'incr', name, by };
}

/** Shorthand for setting a counter outright. */
export function setCounter(name: string, value: number): CounterOp {
  return { kind: 'set', name, value };
}

/** Shorthand for a `set` field update. */
export function setField(field: string, value: Value): UpdateOp {
  return { kind: 'set', field, value };
}

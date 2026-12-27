/**
 * Errors.
 *
 * Every failure the server reports arrives as `{"error": {"type": ..., "message": ...}}`
 * with the status taken from the server's own error-to-status table. The `type`
 * is stable — the server documents it as the thing clients switch on — so it is
 * carried through unchanged rather than re-derived from the status code.
 */

/** The `type` discriminants the server can produce. */
export type WagonErrorType =
  | 'index_not_found'
  | 'doc_not_found'
  | 'version_conflict'
  | 'not_leader'
  | 'query_not_found'
  | 'already_exists'
  | 'bad_request'
  | 'schema'
  | 'expr'
  | 'query'
  | 'timeout'
  | 'storage'
  | 'internal'
  | 'unauthenticated'
  | 'forbidden'
  | 'too_costly'
  | 'too_many_requests'
  | 'not_found';

/** Anything this client throws. */
export class WagonError extends Error {
  constructor(message: string) {
    super(message);
    this.name = new.target.name;
  }
}

/** The server answered, and the answer was an error. */
export class WagonApiError extends WagonError {
  /** The server's `error.type`. Switch on this, not on the message. */
  readonly type: string;
  readonly status: number;
  readonly method: string;
  readonly path: string;
  /** The parsed body, when it was JSON. */
  readonly body?: unknown;

  constructor(args: {
    type: string;
    message: string;
    status: number;
    method: string;
    path: string;
    body?: unknown;
  }) {
    super(`${args.status} ${args.type}: ${args.message} (${args.method} ${args.path})`);
    this.type = args.type;
    this.status = args.status;
    this.method = args.method;
    this.path = args.path;
    this.body = args.body;
  }
}

/** No such index. `index_not_found`, 404. */
export class IndexNotFoundError extends WagonApiError {}
/** No such document in the document store. `doc_not_found`, 404. */
export class DocNotFoundError extends WagonApiError {}
/** `if_version` did not match, or a create found a document. 409. */
export class VersionConflictError extends WagonApiError {}
/** The index already exists with a different schema. `already_exists`, 409. */
export class AlreadyExistsError extends WagonApiError {}
/**
 * This node is not the leader of that shard, so the write was not
 * applied — here or anywhere. `not_leader`, 409.
 *
 * A 409 like {@link VersionConflictError}, and the opposite situation. A
 * version conflict means somebody else's write landed and yours did not,
 * so you re-read and decide again. This means *no* write landed: the
 * record was discarded by every node. Sending the same write to the
 * current leader is correct and cannot apply it twice.
 */
export class NotLeaderError extends WagonApiError {}
/** No such stored query. `query_not_found`, 404. */
export class QueryNotFoundError extends WagonApiError {}
/** The request itself is wrong. 400, including `schema`, `expr` and `query`. */
export class BadRequestError extends WagonApiError {}
/** Missing or unusable credentials. 401. */
export class UnauthenticatedError extends WagonApiError {}
/** Authenticated and not permitted. 403. */
export class ForbiddenError extends WagonApiError {}
/**
 * The request asks for more than this server will spend. 400, not 429: the same
 * request will fail again, so ask for less rather than waiting.
 */
export class TooCostlyError extends WagonApiError {}
/** Rate limited. 429. `retryAfterMs` comes from the `Retry-After` header. */
export class TooManyRequestsError extends WagonApiError {
  readonly retryAfterMs?: number;
  constructor(args: ConstructorParameters<typeof WagonApiError>[0] & { retryAfterMs?: number }) {
    super(args);
    this.retryAfterMs = args.retryAfterMs;
  }
}
/** The server gave up on the request. 504. */
export class TimeoutError extends WagonApiError {}
/** The server broke. 500. */
export class ServerError extends WagonApiError {}

/**
 * The request never produced an HTTP answer: DNS, connect, reset, or a
 * client-side deadline. Whether the server applied it is unknown, which is why
 * non-idempotent writes are not retried on this.
 */
export class ConnectionError extends WagonError {
  override readonly cause?: unknown;
  readonly method: string;
  readonly path: string;
  constructor(message: string, method: string, path: string, cause?: unknown) {
    super(`${message} (${method} ${path})`);
    this.method = method;
    this.path = path;
    this.cause = cause;
  }
}

const BY_TYPE: Record<string, typeof WagonApiError> = {
  index_not_found: IndexNotFoundError,
  doc_not_found: DocNotFoundError,
  version_conflict: VersionConflictError,
  // Without these two the status fallback calls a 409 already_exists and
  // a 404 not_found, which is wrong in both cases.
  not_leader: NotLeaderError,
  query_not_found: QueryNotFoundError,
  already_exists: AlreadyExistsError,
  bad_request: BadRequestError,
  schema: BadRequestError,
  expr: BadRequestError,
  query: BadRequestError,
  unauthenticated: UnauthenticatedError,
  forbidden: ForbiddenError,
  too_costly: TooCostlyError,
  too_many_requests: TooManyRequestsError,
  timeout: TimeoutError,
  storage: ServerError,
  internal: ServerError,
};

/**
 * Build the right error from a response.
 *
 * A body that is not the standard envelope — a proxy's HTML, an empty 502 —
 * still has to become a typed error, so the status picks the class and the raw
 * text becomes the message.
 */
export function errorFromResponse(args: {
  status: number;
  method: string;
  path: string;
  text: string;
  retryAfterMs?: number;
}): WagonApiError {
  const { status, method, path, text } = args;
  let type: string | undefined;
  let message = text.trim();
  let body: unknown;
  try {
    body = JSON.parse(text);
    const envelope = body as { error?: { type?: string; message?: string } };
    if (envelope && typeof envelope === 'object' && envelope.error) {
      type = envelope.error.type;
      message = envelope.error.message ?? message;
    }
  } catch {
    // Not JSON. Keep the text.
  }
  if (!type) type = fallbackType(status);
  if (!message) message = `HTTP ${status}`;

  const Ctor = BY_TYPE[type] ?? WagonApiError;
  if (Ctor === TooManyRequestsError) {
    return new TooManyRequestsError({
      type,
      message,
      status,
      method,
      path,
      body,
      retryAfterMs: args.retryAfterMs,
    });
  }
  return new Ctor({ type, message, status, method, path, body });
}

function fallbackType(status: number): string {
  if (status === 401) return 'unauthenticated';
  if (status === 403) return 'forbidden';
  if (status === 404) return 'not_found';
  if (status === 409) return 'already_exists';
  if (status === 429) return 'too_many_requests';
  if (status === 504) return 'timeout';
  if (status >= 500) return 'internal';
  return 'bad_request';
}

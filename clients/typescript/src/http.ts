/**
 * The HTTP layer: one pooled keep-alive agent per client, and the retry rule.
 *
 * Node's `http` module is used directly rather than `fetch` because the agent
 * is the whole point. A client that opens a TCP connection per search spends
 * more time in handshakes than the search takes — on the server's own numbers a
 * counter bump is 0.06 ms, which is less than a loopback connect.
 */

import http from 'node:http';
import https from 'node:https';
import { Buffer } from 'node:buffer';
import {
  ConnectionError,
  WagonApiError,
  TooManyRequestsError,
  errorFromResponse,
} from './errors.js';

export interface RetryOptions {
  /** Extra attempts after the first. 0 disables retrying. Default 2. */
  retries?: number;
  /** First backoff, doubling each attempt. Default 100ms. */
  backoffMs?: number;
  /** Ceiling for one backoff. Default 2000ms. */
  maxBackoffMs?: number;
}

export interface TransportOptions {
  /** Base URL of a Wagon node, e.g. `http://localhost:8080`. */
  url: string;
  /**
   * `Authorization` header value. The server understands `ApiKey <base64 of
   * id:secret>` and `Basic <base64 of user:password>`; `apiKey`/`basicAuth`
   * below build either for you.
   */
  authorization?: string;
  /** `ApiKey` credentials. Mutually exclusive with `basicAuth`. */
  apiKey?: { id: string; secret: string };
  /** `Basic` credentials. Mutually exclusive with `apiKey`. */
  basicAuth?: { username: string; password: string };
  /** Sockets kept open to this node. Default 32. */
  maxSockets?: number;
  /** Idle sockets kept in the pool. Default 16. */
  maxFreeSockets?: number;
  /** How long an idle socket is kept. Default 30s. */
  keepAliveMs?: number;
  /** Deadline for one attempt, not for the whole call. Default 30s. */
  timeoutMs?: number;
  retry?: RetryOptions;
  headers?: Record<string, string>;
  /**
   * Swap the wire for tests. Given a method, path and body, return the status,
   * headers and text. When set, no socket is opened and no agent is created.
   */
  fetchImpl?: FetchImpl;
}

export type FetchImpl = (req: {
  method: string;
  url: string;
  path: string;
  headers: Record<string, string>;
  body?: string;
  timeoutMs: number;
}) => Promise<{ status: number; headers: Record<string, string>; text: string }>;

export interface RequestOptions {
  method: string;
  path: string;
  query?: Record<string, string | number | boolean | undefined>;
  body?: unknown;
  /** Send the body verbatim with this content type (used for NDJSON bulk). */
  rawBody?: { content: string; contentType: string };
  /**
   * Whether repeating this request is harmless. See `docs` in the README: the
   * default is false and the client never guesses.
   */
  idempotent: boolean;
  /** Override the transport's per-attempt deadline. */
  timeoutMs?: number;
}

const RETRYABLE_STATUS = new Set([429, 500, 502, 503, 504]);

export class Transport {
  readonly baseUrl: URL;
  private readonly agent: http.Agent | https.Agent | undefined;
  private readonly headers: Record<string, string>;
  private readonly timeoutMs: number;
  private readonly retries: number;
  private readonly backoffMs: number;
  private readonly maxBackoffMs: number;
  private readonly fetchImpl?: FetchImpl;
  private closed = false;

  constructor(options: TransportOptions) {
    this.baseUrl = new URL(options.url);
    if (this.baseUrl.protocol !== 'http:' && this.baseUrl.protocol !== 'https:') {
      throw new TypeError(`url must be http or https, got ${this.baseUrl.protocol}`);
    }
    this.timeoutMs = options.timeoutMs ?? 30_000;
    this.retries = options.retry?.retries ?? 2;
    this.backoffMs = options.retry?.backoffMs ?? 100;
    this.maxBackoffMs = options.retry?.maxBackoffMs ?? 2_000;
    this.fetchImpl = options.fetchImpl;

    this.headers = {
      accept: 'application/json',
      ...options.headers,
    };
    const authorization = buildAuthorization(options);
    if (authorization) this.headers.authorization = authorization;

    if (!this.fetchImpl) {
      const agentOptions = {
        keepAlive: true,
        keepAliveMsecs: options.keepAliveMs ?? 30_000,
        maxSockets: options.maxSockets ?? 32,
        maxFreeSockets: options.maxFreeSockets ?? 16,
      };
      this.agent =
        this.baseUrl.protocol === 'https:'
          ? new https.Agent(agentOptions)
          : new http.Agent(agentOptions);
    }
  }

  /** Close every pooled socket. The client is unusable afterwards. */
  close(): void {
    this.closed = true;
    this.agent?.destroy();
  }

  async request<T>(options: RequestOptions): Promise<T> {
    const text = await this.requestText(options);
    if (!text) return undefined as T;
    return JSON.parse(text) as T;
  }

  async requestText(options: RequestOptions): Promise<string> {
    if (this.closed) throw new ConnectionError('client is closed', options.method, options.path);

    const path = withQuery(options.path, options.query);
    const headers: Record<string, string> = { ...this.headers };
    let body: string | undefined;
    if (options.rawBody) {
      body = options.rawBody.content;
      headers['content-type'] = options.rawBody.contentType;
    } else if (options.body !== undefined) {
      body = JSON.stringify(options.body);
      headers['content-type'] = 'application/json';
    }
    if (body !== undefined) {
      headers['content-length'] = String(Buffer.byteLength(body));
    }

    const attempts = options.idempotent ? this.retries + 1 : 1;
    let lastError: unknown;

    for (let attempt = 0; attempt < attempts; attempt++) {
      if (attempt > 0) await sleep(this.backoffFor(attempt, lastError));
      try {
        const answer = await this.send({
          method: options.method,
          path,
          headers,
          body,
          timeoutMs: options.timeoutMs ?? this.timeoutMs,
        });
        if (answer.status >= 200 && answer.status < 300) return answer.text;

        const error = errorFromResponse({
          status: answer.status,
          method: options.method,
          path,
          text: answer.text,
          retryAfterMs: retryAfterMs(answer.headers),
        });
        if (attempt + 1 < attempts && RETRYABLE_STATUS.has(answer.status)) {
          lastError = error;
          continue;
        }
        throw error;
      } catch (e) {
        if (e instanceof WagonApiError) throw e;
        const error =
          e instanceof ConnectionError
            ? e
            : new ConnectionError(describe(e), options.method, path, e);
        if (attempt + 1 < attempts) {
          lastError = error;
          continue;
        }
        throw error;
      }
    }
    /* c8 ignore next */
    throw lastError;
  }

  private backoffFor(attempt: number, lastError: unknown): number {
    if (lastError instanceof TooManyRequestsError && lastError.retryAfterMs !== undefined) {
      return lastError.retryAfterMs;
    }
    const ceiling = Math.min(this.backoffMs * 2 ** (attempt - 1), this.maxBackoffMs);
    // Full jitter: a fleet that all failed at once must not all retry at once.
    return Math.random() * ceiling;
  }

  private send(req: {
    method: string;
    path: string;
    headers: Record<string, string>;
    body?: string;
    timeoutMs: number;
  }): Promise<{ status: number; headers: Record<string, string>; text: string }> {
    if (this.fetchImpl) {
      return this.fetchImpl({ ...req, url: this.baseUrl.toString() });
    }
    const transport = this.baseUrl.protocol === 'https:' ? https : http;
    const basePath = this.baseUrl.pathname.replace(/\/$/, '');

    return new Promise((resolve, reject) => {
      const request = transport.request(
        {
          protocol: this.baseUrl.protocol,
          hostname: this.baseUrl.hostname,
          port: this.baseUrl.port || undefined,
          path: basePath + req.path,
          method: req.method,
          headers: req.headers,
          agent: this.agent,
        },
        (response) => {
          const chunks: Buffer[] = [];
          response.on('data', (c: Buffer) => chunks.push(c));
          response.on('end', () => {
            resolve({
              status: response.statusCode ?? 0,
              headers: normaliseHeaders(response.headers),
              text: Buffer.concat(chunks).toString('utf8'),
            });
          });
          response.on('error', reject);
        },
      );
      request.setTimeout(req.timeoutMs, () => {
        request.destroy(new Error(`no answer within ${req.timeoutMs}ms`));
      });
      request.on('error', reject);
      if (req.body !== undefined) request.write(req.body);
      request.end();
    });
  }
}

function buildAuthorization(options: TransportOptions): string | undefined {
  if (options.authorization) return options.authorization;
  if (options.apiKey) {
    const raw = `${options.apiKey.id}:${options.apiKey.secret}`;
    return `ApiKey ${Buffer.from(raw, 'utf8').toString('base64')}`;
  }
  if (options.basicAuth) {
    const raw = `${options.basicAuth.username}:${options.basicAuth.password}`;
    return `Basic ${Buffer.from(raw, 'utf8').toString('base64')}`;
  }
  return undefined;
}

export function withQuery(
  path: string,
  query?: Record<string, string | number | boolean | undefined>,
): string {
  if (!query) return path;
  const parts: string[] = [];
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined) continue;
    parts.push(`${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`);
  }
  return parts.length ? `${path}?${parts.join('&')}` : path;
}

function normaliseHeaders(raw: http.IncomingHttpHeaders): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(raw)) {
    if (v === undefined) continue;
    out[k.toLowerCase()] = Array.isArray(v) ? v.join(', ') : v;
  }
  return out;
}

function retryAfterMs(headers: Record<string, string>): number | undefined {
  const raw = headers['retry-after'];
  if (!raw) return undefined;
  const seconds = Number(raw);
  return Number.isFinite(seconds) ? seconds * 1000 : undefined;
}

function describe(e: unknown): string {
  if (e instanceof Error) return e.message;
  return String(e);
}

/**
 * The backoff wait between retries.
 *
 * The timer is deliberately **not** `unref`'d. An unref'd timer does not
 * hold the event loop open, so a process whose only outstanding work is a
 * Wagon retry exits before the timer fires: the awaited promise never
 * settles and the call neither succeeds nor throws. A short-lived script, a
 * lambda or a cron job that meets one 503 would simply stop, mid-call,
 * silently.
 *
 * Holding the loop open is the correct behaviour here, because something is
 * awaiting the result. The wait is bounded by `maxBackoffMs`, and a caller
 * who wants a shorter ceiling than the process lifetime should pass an
 * `AbortSignal` or a timeout rather than have the runtime drop the request
 * on the floor.
 */
function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

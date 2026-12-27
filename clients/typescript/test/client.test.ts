/**
 * Unit tests. The wire is replaced with `fetchImpl`, so these assert what the
 * client sends and how it reads what comes back — not what the server does.
 */

import assert from 'node:assert/strict';
import test from 'node:test';
import { execFile } from 'node:child_process';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);
import { WagonClient, incr } from '../src/index.js';
import type { FetchImpl } from '../src/index.js';
import {
  ConnectionError,
  DocNotFoundError,
  errorFromResponse,
  IndexNotFoundError,
  NotLeaderError,
  QueryNotFoundError,
  TooManyRequestsError,
  VersionConflictError,
} from '../src/errors.js';

interface Call {
  method: string;
  path: string;
  body?: string;
  headers: Record<string, string>;
}

function recorder(
  answers: Array<{ status: number; body: unknown; headers?: Record<string, string> } | Error>,
): { calls: Call[]; fetchImpl: FetchImpl } {
  const calls: Call[] = [];
  let i = 0;
  const fetchImpl: FetchImpl = async (req) => {
    calls.push({ method: req.method, path: req.path, body: req.body, headers: req.headers });
    const answer = answers[Math.min(i, answers.length - 1)];
    i++;
    if (answer instanceof Error) throw answer;
    return {
      status: answer.status,
      headers: answer.headers ?? {},
      text: typeof answer.body === 'string' ? answer.body : JSON.stringify(answer.body),
    };
  };
  return { calls, fetchImpl };
}

function clientWith(
  answers: Array<{ status: number; body: unknown; headers?: Record<string, string> } | Error>,
  options: Partial<ConstructorParameters<typeof WagonClient>[0] & object> = {},
) {
  const { calls, fetchImpl } = recorder(answers);
  const client = new WagonClient({
    url: 'http://wagon.invalid:8080',
    fetchImpl,
    retry: { retries: 2, backoffMs: 1, maxBackoffMs: 2 },
    ...(options as object),
  });
  return { client, calls };
}

// ------------------------------------------------------------- routes ---

test('createIndex puts the schema with the name filled in from the path', async () => {
  const { client, calls } = clientWith([
    { status: 201, body: { acknowledged: true, index: 'posts', created: true } },
  ]);
  const out = await client.createIndex('posts', {
    fields: [{ name: 'id', type: 'keyword', fast: true }],
    counters: [{ name: 'likes', type: 'i64', default: 0 }],
  });
  assert.equal(calls[0]!.method, 'PUT');
  assert.equal(calls[0]!.path, '/v1/indices/posts');
  assert.equal(JSON.parse(calls[0]!.body!).name, 'posts');
  assert.equal(out.created, true);
});

test('indexDocument sends refresh and if_version as query parameters', async () => {
  const { client, calls } = clientWith([
    { status: 201, body: { index: 'posts', id: 'p1', result: 'created', offset: 1, version: 1 } },
  ]);
  await client.indexDocument('posts', { id: 'p1', title: 'Hello' }, {
    refresh: true,
    ifVersion: 0,
  });
  assert.equal(calls[0]!.path, '/v1/indices/posts/_doc?refresh=true&if_version=0');
  assert.deepEqual(JSON.parse(calls[0]!.body!), { id: 'p1', title: 'Hello' });
});

test('refresh: wait_for is spelled the way the server parses it', async () => {
  const { client, calls } = clientWith([{ status: 200, body: {} }]);
  await client.counters('posts', 'p1', [incr('likes', 1)], { refresh: 'wait_for' });
  assert.equal(calls[0]!.path, '/v1/indices/posts/_counters?refresh=wait_for');
  assert.deepEqual(JSON.parse(calls[0]!.body!), {
    id: 'p1',
    ops: [{ kind: 'incr', name: 'likes', by: 1 }],
  });
});

test('bulk sends newline-delimited operations, not a JSON array', async () => {
  const { client, calls } = clientWith([
    { status: 200, body: { took_ms: 1, errors: false, items: [] } },
  ]);
  await client.bulk('posts', [
    { op: 'index', doc: { id: 'a' } },
    { op: 'counters', id: 'a', ops: [{ kind: 'incr', name: 'views', by: 2 }] },
  ]);
  assert.equal(calls[0]!.headers['content-type'], 'application/x-ndjson');
  const lines = calls[0]!.body!.trimEnd().split('\n');
  assert.equal(lines.length, 2);
  assert.equal(JSON.parse(lines[0]!).op, 'index');
  assert.equal(JSON.parse(lines[1]!).op, 'counters');
});

test('search fills the index into the body and passes routing in the URL', async () => {
  const { client, calls } = clientWith([
    { status: 200, body: { took_ms: 0, total: 0, timed_out: false, hits: [] } },
  ]);
  await client.search(
    'posts',
    { query: { type: 'match', field: 'title', text: 'hello' }, size: 2 },
    { routing: 'tenant-1' },
  );
  assert.equal(calls[0]!.path, '/v1/indices/posts/_search?routing=tenant-1');
  assert.equal(JSON.parse(calls[0]!.body!).index, 'posts');
});

test('runNamedQuery puts every parameter in the query string', async () => {
  const { client, calls } = clientWith([
    { status: 200, body: { took_ms: 0, total: 0, timed_out: false, hits: [] } },
  ]);
  await client.runNamedQuery('home_feed', { user_id: 42, size: 5 });
  assert.equal(calls[0]!.path, '/v1/q/home_feed?user_id=42&size=5');
});

test('index names with slashes and spaces are escaped', async () => {
  const { client, calls } = clientWith([{ status: 200, body: {} }]);
  await client.getDocument('my index', 'a/b');
  assert.equal(calls[0]!.path, '/v1/indices/my%20index/_doc/a%2Fb');
});

test('listBackups asks for _all, because the server ignores the name', async () => {
  const { client, calls } = clientWith([{ status: 200, body: { snapshots: [] } }]);
  await client.listBackups('backups');
  assert.equal(calls[0]!.path, '/v1/_snapshot/backups/_all');
});

// ------------------------------------------------------------- errors ---

test('a 404 index_not_found becomes IndexNotFoundError carrying type and status', async () => {
  const { client } = clientWith([
    { status: 404, body: { error: { type: 'index_not_found', message: 'index not found: no' } } },
  ]);
  await assert.rejects(
    () => client.search('no'),
    (e: unknown) => {
      assert.ok(e instanceof IndexNotFoundError);
      assert.equal(e.type, 'index_not_found');
      assert.equal(e.status, 404);
      assert.match(e.message, /index not found: no/);
      return true;
    },
  );
});

test('a 409 version_conflict becomes VersionConflictError', async () => {
  const { client } = clientWith([
    {
      status: 409,
      body: { error: { type: 'version_conflict', message: 'version conflict on p1' } },
    },
  ]);
  await assert.rejects(
    () => client.indexDocument('posts', { id: 'p1' }, { ifVersion: 3 }),
    VersionConflictError,
  );
});

test('a non-JSON error body still becomes a typed error', async () => {
  const { client } = clientWith([{ status: 502, body: '<html>bad gateway</html>' }]);
  await assert.rejects(
    () => client.listIndices(),
    (e: unknown) => {
      assert.equal((e as { status: number }).status, 502);
      assert.equal((e as { type: string }).type, 'internal');
      return true;
    },
  );
});

test('tryGetDocument turns doc_not_found into null and rethrows anything else', async () => {
  const { client } = clientWith([
    { status: 404, body: { error: { type: 'doc_not_found', message: 'document not found: x' } } },
  ]);
  assert.equal(await client.tryGetDocument('posts', 'x'), null);

  const other = clientWith([
    { status: 403, body: { error: { type: 'forbidden', message: 'no' } } },
  ]);
  await assert.rejects(() => other.client.tryGetDocument('posts', 'x'));
});

test('getDocument throws DocNotFoundError rather than returning found:false', async () => {
  const { client } = clientWith([
    { status: 404, body: { error: { type: 'doc_not_found', message: 'document not found: x' } } },
  ]);
  await assert.rejects(() => client.getDocument('posts', 'x'), DocNotFoundError);
});

// -------------------------------------------------------------- retry ---

test('a read is retried on 503 and succeeds on the second attempt', async () => {
  const { client, calls } = clientWith([
    { status: 503, body: { error: { type: 'internal', message: 'starting' } } },
    { status: 200, body: { indices: ['posts'] } },
  ]);
  assert.deepEqual(await client.listIndices(), ['posts']);
  assert.equal(calls.length, 2);
});

test('a read is retried on a connection failure', async () => {
  const { client, calls } = clientWith([
    new Error('ECONNRESET'),
    { status: 200, body: { took_ms: 0, total: 0, timed_out: false, hits: [] } },
  ]);
  await client.search('posts');
  assert.equal(calls.length, 2);
});

test('a counter bump is never retried, even on a connection failure', async () => {
  const { client, calls } = clientWith([new Error('ECONNRESET')]);
  await assert.rejects(() => client.counters('posts', 'p1', [incr('likes')]), ConnectionError);
  assert.equal(calls.length, 1, 'an incr that may have been applied must not be repeated');
});

test('a bulk is never retried on 503', async () => {
  const { client, calls } = clientWith([
    { status: 503, body: { error: { type: 'internal', message: 'busy' } } },
  ]);
  await assert.rejects(() => client.bulk('posts', [{ op: 'index', doc: { id: 'a' } }]));
  assert.equal(calls.length, 1);
});

test('a delete is retried: deleting twice leaves the same state', async () => {
  const { client, calls } = clientWith([
    { status: 503, body: { error: { type: 'internal', message: 'busy' } } },
    { status: 200, body: { index: 'posts', id: 'p1', result: 'deleted', offset: 9 } },
  ]);
  await client.deleteDocument('posts', 'p1');
  assert.equal(calls.length, 2);
});

test('a 400 is not retried: the same request will fail again', async () => {
  const { client, calls } = clientWith([
    { status: 400, body: { error: { type: 'bad_request', message: 'json: expected value' } } },
  ]);
  await assert.rejects(() => client.listIndices());
  assert.equal(calls.length, 1);
});

test('retries give up after the configured count', async () => {
  const { client, calls } = clientWith(
    [{ status: 500, body: { error: { type: 'internal', message: 'no' } } }],
    { retry: { retries: 3, backoffMs: 1, maxBackoffMs: 1 } },
  );
  await assert.rejects(() => client.listIndices());
  assert.equal(calls.length, 4);
});

test('Retry-After on a 429 is read into the error', async () => {
  const { client } = clientWith(
    [
      {
        status: 429,
        body: { error: { type: 'too_many_requests', message: 'slow down' } },
        headers: { 'retry-after': '1' },
      },
    ],
    { retry: { retries: 0 } },
  );
  await assert.rejects(
    () => client.listIndices(),
    (e: unknown) => {
      assert.ok(e instanceof TooManyRequestsError);
      assert.equal(e.retryAfterMs, 1000);
      return true;
    },
  );
});

// ---------------------------------------------------------------- auth ---

test('apiKey credentials become a base64 ApiKey header', async () => {
  const { client, calls } = clientWith([{ status: 200, body: { indices: [] } }], {
    apiKey: { id: 'ingest', secret: 's3cret' },
  });
  await client.listIndices();
  assert.equal(
    calls[0]!.headers.authorization,
    `ApiKey ${Buffer.from('ingest:s3cret').toString('base64')}`,
  );
});

test('basicAuth credentials become a base64 Basic header', async () => {
  const { client, calls } = clientWith([{ status: 200, body: { indices: [] } }], {
    basicAuth: { username: 'ops', password: 'pw' },
  });
  await client.listIndices();
  assert.equal(calls[0]!.headers.authorization, `Basic ${Buffer.from('ops:pw').toString('base64')}`);
});

// ---------------------------------------------------------------- scan ---

test('scan follows the cursor until the server stops sending one', async () => {
  const { client, calls } = clientWith([
    {
      status: 200,
      body: { took_ms: 0, total: 3, timed_out: false, hits: [{ id: 'a', score: 1 }], cursor: 'c1' },
    },
    {
      status: 200,
      body: { took_ms: 0, total: 3, timed_out: false, hits: [{ id: 'b', score: 1 }], cursor: 'c2' },
    },
    { status: 200, body: { took_ms: 0, total: 3, timed_out: false, hits: [] } },
  ]);
  const ids: string[] = [];
  for await (const hit of client.scan('posts', {}, { pageSize: 1 })) ids.push(hit.id);
  assert.deepEqual(ids, ['a', 'b']);
  assert.equal(calls.length, 3);
  assert.equal(JSON.parse(calls[1]!.body!).cursor, 'c1');
});

// --------------------------------------------------------------- close ---

test('a closed client refuses further calls', async () => {
  const { client } = clientWith([{ status: 200, body: { indices: [] } }]);
  client.close();
  await assert.rejects(() => client.listIndices(), ConnectionError);
});

// A retry must hold the event loop open until it finishes.
//
// This runs in a child process on purpose. Inside the test runner the loop
// is held open by the runner itself, so an unref'd backoff timer still
// fires and every in-process test passes -- which is exactly how this
// shipped. The failure only appears when a Wagon retry is the *only*
// outstanding work: the process exits, the awaited promise never settles,
// and the call neither succeeds nor throws. Worse, the exit status is 0,
// so a script reports success having done nothing.
test('a retry completes in a process with nothing else to do', async () => {
  const program = `
    import { WagonClient } from '${pathToFileURL(resolve('dist/src/index.js')).href}';
    let n = 0;
    const client = new WagonClient({
      url: 'http://127.0.0.1:1',
      retries: 2,
      backoffMs: 120,
      fetchImpl: async () => {
        n++;
        if (n < 3) {
          return { status: 503, headers: {}, text: '{"error":{"type":"internal","message":"later"}}' };
        }
        return { status: 200, headers: {}, text: '[]' };
      },
    });
    await client.listIndices();
    console.log('ATTEMPTS:' + n);
  `;
  const { stdout } = await execFileAsync(process.execPath, ['--input-type=module', '--eval', program]);
  assert.match(
    stdout,
    /ATTEMPTS:3/,
    'the process exited before the retry finished: an unref\u2019d backoff timer does not hold the loop open',
  );
});

test('not_leader is not a version conflict', () => {
  // Both are 409s and they call for opposite recoveries. A version
  // conflict means somebody else's write landed and yours did not:
  // re-read and decide again. `not_leader` means no write landed at all,
  // anywhere, so the same write is correct to send to the current leader
  // — and re-reading would show nothing new.
  const mk = (status: number, type: string, message: string) =>
    errorFromResponse({
      status,
      method: 'POST',
      path: '/p',
      text: JSON.stringify({ error: { type, message } }),
    });

  const notLeader = mk(409, 'not_leader', 'no longer the leader. The write was NOT applied');
  assert.ok(notLeader instanceof NotLeaderError);
  assert.ok(!(notLeader instanceof VersionConflictError));

  const conflict = mk(409, 'version_conflict', 'version 3 != 4');
  assert.ok(conflict instanceof VersionConflictError);
  assert.ok(!(conflict instanceof NotLeaderError));

  assert.ok(mk(404, 'query_not_found', 'no q') instanceof QueryNotFoundError);
});

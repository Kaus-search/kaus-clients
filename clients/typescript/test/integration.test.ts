/**
 * Integration tests against a real `wagond`.
 *
 * Skipped unless one is reachable. Point `WAGON_URL` at it; the default is
 * `http://127.0.0.1:8099`, which is what the repo README tells you to start.
 *
 *   wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 \
 *         --engine tantivy --no-cost-limits
 */

import assert from 'node:assert/strict';
import test from 'node:test';
import { WagonClient, incr } from '../src/index.js';
import type { IndexSchema } from '../src/index.js';

const URL_ = process.env.WAGON_URL ?? 'http://127.0.0.1:8099';

async function reachable(): Promise<boolean> {
  const probe = new WagonClient({ url: URL_, timeoutMs: 1000, retry: { retries: 0 } });
  try {
    await probe.health();
    return true;
  } catch {
    return false;
  } finally {
    probe.close();
  }
}

const SCHEMA: IndexSchema = {
  id_field: 'id',
  commit_interval_ms: 200,
  fields: [
    { name: 'id', type: 'keyword', stored: true, indexed: true, fast: true },
    { name: 'title', type: 'text', analyzer: 'standard', positions: true, stored: true },
    { name: 'author_id', type: 'keyword', stored: true, indexed: true, fast: true },
    { name: 'created_at', type: 'date', stored: true, indexed: true, fast: true },
    { name: 'published', type: 'bool', stored: true, indexed: true, fast: true },
  ],
  counters: [
    { name: 'likes', type: 'i64', default: 0 },
    { name: 'liked_by', type: 'i64_set' },
  ],
};

const up = await reachable();

test('integration', { skip: up ? false : `no wagond at ${URL_}` }, async (t) => {
  const index = `ts_sdk_${Date.now()}`;
  const client = new WagonClient({ url: URL_, maxSockets: 4 });
  t.after(async () => {
    try {
      await client.deleteIndex(index);
    } finally {
      client.close();
    }
  });

  await t.test('create, get and list an index', async () => {
    const created = await client.createIndex(index, SCHEMA);
    assert.equal(created.created, true);

    // Re-sending the identical schema is a no-op, which is why createIndex is
    // safe to retry.
    const again = await client.createIndex(index, SCHEMA);
    assert.equal(again.created, false);

    const info = await client.getIndex(index);
    assert.equal(info.schema.name, index);
    assert.equal(info.stats.num_docs, 0);
    assert.ok((await client.listIndices()).includes(index));
    assert.equal(await client.indexExists(index), true);
    assert.equal(await client.indexExists(`${index}_nope`), false);
  });

  await t.test('index a document and search for it', async () => {
    const ack = await client.indexDocument(
      index,
      {
        id: 'p1',
        title: 'Hello world',
        author_id: 'a1',
        created_at: 1765000000000,
        published: true,
      },
      { refresh: true },
    );
    assert.equal(ack.result, 'created');
    assert.equal(ack.version, 1);
    assert.ok(ack.offset >= 0);

    const found = await client.search(index, {
      query: { type: 'match', field: 'title', text: 'hello' },
      source: ['title'],
    });
    assert.equal(found.total, 1);
    assert.equal(found.hits[0]!.id, 'p1');
    assert.equal(found.hits[0]!.source!.title, 'Hello world');
  });

  await t.test('a counter bump changes the ranking without a reindex', async () => {
    await client.indexDocument(
      index,
      {
        id: 'p2',
        title: 'Hello again',
        author_id: 'a2',
        created_at: 1765000500000,
        published: true,
      },
      { refresh: true },
    );

    const before = await client.search(index, {
      query: { type: 'match', field: 'title', text: 'hello' },
    });
    assert.equal(before.total, 2);

    const bumped = await client.counters(index, 'p2', [incr('likes', 100)]);
    // `created`, not `updated`: result describes the counter record, and p2
    // has no counters until this call makes some. A second bump on the same
    // document reports `updated`.
    assert.equal(bumped.result, 'created');
    const again = await client.counters(index, 'p2', [incr('likes', 0)]);
    assert.equal(again.result, 'updated');

    // No refresh: the counter is read live during scoring.
    const ranked = await client.search(index, {
      query: {
        type: 'script_score',
        query: { type: 'match', field: 'title', text: 'hello' },
        expr: 'score() * saturation(counter("likes"), 50.0)',
        mode: 'replace',
      },
      source: ['title'],
    });
    assert.equal(ranked.hits[0]!.id, 'p2');
    assert.ok(ranked.hits[0]!.score > ranked.hits[1]!.score);
  });

  await t.test('counter sets and params reach the expression', async () => {
    await client.counters(index, 'p1', [{ kind: 'add_to_set', name: 'liked_by', values: [7, 9] }]);
    const out = await client.search(index, {
      query: {
        type: 'script_filter',
        query: { type: 'match_all' },
        expr: 'contains(counter("liked_by"), param("viewer"))',
      },
      params: { viewer: 7 },
    });
    assert.deepEqual(
      out.hits.map((h) => h.id),
      ['p1'],
    );
  });

  await t.test('field updates and upsert', async () => {
    const out = await client.update(index, 'p3', [{ kind: 'set', field: 'title', value: 'Third' }], {
      upsert: {
        id: 'p3',
        title: 'Third',
        author_id: 'a1',
        created_at: 1765001000000,
        published: false,
      },
      refresh: true,
    });
    assert.equal(out.result, 'created');

    await client.update(index, 'p3', [{ kind: 'set', field: 'published', value: true }], {
      refresh: true,
    });
    const doc = await client.getDocument(index, 'p3');
    assert.equal((doc.source as Record<string, unknown>).published, true);
  });

  await t.test('bulk reports a result per item in request order', async () => {
    const out = await client.bulk(
      index,
      [
        { op: 'index', doc: { id: 'b1', title: 'Bulk one', author_id: 'a3', created_at: 1, published: true } },
        { op: 'index', doc: { id: 'b2', title: 'Bulk two', author_id: 'a3', created_at: 2, published: true } },
        { op: 'counters', id: 'b1', ops: [incr('likes', 5)] },
      ],
      { refresh: true },
    );
    assert.equal(out.errors, false);
    assert.equal(out.items.length, 3);
    assert.deepEqual(
      out.items.map((i) => i.item),
      [0, 1, 2],
    );
  });

  await t.test('count, mget and the document store', async () => {
    const counted = await client.count(index, { type: 'term', field: 'published', value: true });
    assert.ok(counted.count >= 3);

    const many = await client.mget(index, ['p1', 'missing']);
    assert.equal(many.docs.length, 2);
    assert.equal(many.docs[0]!.found, true);
    assert.equal(many.docs[1]!.found, false);

    assert.equal(await client.tryGetDocument(index, 'missing'), null);
  });

  await t.test('collapse keeps one hit per group with inner hits', async () => {
    const out = await client.search(index, {
      query: { type: 'match_all' },
      collapse: { field: 'author_id', inner_hits: 2 },
      size: 10,
      source: ['author_id'],
    });
    const authors = out.hits.map((h) => h.source!.author_id);
    assert.equal(new Set(authors).size, authors.length, 'one hit per author');
  });

  await t.test('aggregations', async () => {
    const out = await client.search(index, {
      query: { type: 'match_all' },
      size: 0,
      aggs: {
        by_author: { type: 'terms', field: 'author_id', size: 10 },
        authors: { type: 'cardinality', field: 'author_id' },
      },
    });
    assert.ok(out.aggs!.by_author);
    assert.ok(out.aggs!.authors);
  });

  await t.test('analyze and explain', async () => {
    const tokens = await client.analyze(index, { text: 'Hello World', field: 'title' });
    assert.deepEqual(
      tokens.tokens.map((t2) => t2.token),
      ['hello', 'world'],
    );

    const why = await client.explain(index, {
      id: 'p1',
      query: { type: 'match', field: 'title', text: 'hello' },
    });
    assert.equal(why.id, 'p1');
    assert.equal(why.matched, true);
  });

  await t.test('named queries', async () => {
    const name = `${index}_feed`;
    await client.putNamedQuery(name, {
      index,
      description: 'engagement ranking',
      defaults: { boost: 1 },
      template: {
        index,
        query: {
          type: 'script_score',
          query: { type: 'match_all' },
          expr: 'saturation(counter("likes"), 50.0) * param("boost")',
          mode: 'replace',
        },
        size: 5,
      },
    });
    assert.ok((await client.listNamedQueries()).some((q) => q.name === name));

    const ran = await client.runNamedQuery(name, { boost: 2 });
    assert.ok(ran.hits.length > 0);

    const gone = await client.deleteNamedQuery(name);
    assert.equal(gone.deleted, true);
  });

  await t.test('cursor paging via scan', async () => {
    const ids: string[] = [];
    for await (const hit of client.scan(index, { query: { type: 'match_all' } }, { pageSize: 2 })) {
      ids.push(hit.id);
    }
    assert.ok(ids.length >= 5);
    assert.equal(new Set(ids).size, ids.length, 'no duplicates across pages');
  });

  await t.test('errors carry the server type', async () => {
    await assert.rejects(
      () => client.search(`${index}_nope`),
      (e: unknown) => (e as { type: string }).type === 'index_not_found',
    );
    await assert.rejects(
      () => client.indexDocument(index, { id: 'p1' }, { ifVersion: 0 }),
      (e: unknown) => (e as { status: number }).status === 409,
    );
    await assert.rejects(
      () =>
        client.search(index, {
          query: { type: 'script_score', query: { type: 'match_all' }, expr: 'nope(' },
        }),
      (e: unknown) => (e as { status: number }).status === 400,
    );
  });

  await t.test('health, role, logging and metrics', async () => {
    assert.equal((await client.health()).status, 'ok');
    assert.equal((await client.ready())?.ready, true);
    assert.equal((await client.clusterHealth()).status, 'green');
    assert.ok(['leader', 'follower'].includes((await client.getRole()).role));

    const level = (await client.getLogging()).level;
    await client.setLogging('debug');
    assert.equal((await client.getLogging()).level, 'debug');
    await client.setLogging(level);

    assert.match(await client.metrics(), /# (HELP|TYPE)/);
  });

  await t.test('delete a document', async () => {
    const out = await client.deleteDocument(index, 'b2', { refresh: true });
    assert.equal(out.result, 'deleted');
    assert.equal(await client.tryGetDocument(index, 'b2'), null);
  });

  await t.test('the escape hatch reaches the Elasticsearch-compatible surface', async () => {
    // JSON through `raw`.
    const es = await client.raw<{ hits: { total: { value: number } } }>({
      method: 'POST',
      path: `/${index}/_search`,
      body: { query: { match_all: {} } },
      idempotent: true,
    });
    assert.ok(es.hits.total.value >= 1);

    // Plain text through `rawText`: `_cat` is not JSON.
    const cat = await client.rawText({ method: 'GET', path: '/_cat/health', idempotent: true });
    assert.match(cat, /green|yellow|red/);
  });

  await t.test('snapshot', async () => {
    const out = await client.snapshot();
    assert.ok(out.snapshot.length > 0);
  });
});

/**
 * The parts of the wire format this client's types could not express.
 *
 * `Query` and `Aggregation` are closed discriminated unions, so a missing
 * variant is not an inconvenience you work around with an extra object
 * key — it is a feature of the server that no amount of correct TypeScript
 * can reach. Vector search was unreachable from this client entirely: no
 * `knn` to ask with and no `dense_vector` to declare.
 */
test('vectors and the rest of the aggregations', { skip: up ? false : `no wagond at ${URL_}` }, async (t) => {
  const client = new WagonClient({ url: URL_, maxSockets: 4 });

  await t.test('a dense_vector field round trips through knn', async () => {
    const index = `ts_vec_${Date.now()}`;
    await client.createIndex(index, {
      id_field: 'id',
      fields: [
        { name: 'id', type: 'keyword' },
        // `fast` is required, not optional: the vectors are read per
        // candidate document while scoring. `multi` must stay off.
        { name: 'embedding', type: 'dense_vector', dims: 3, similarity: 'cosine', fast: true },
      ],
    });
    try {
      await client.bulk(
        index,
        [
          { op: 'index', doc: { id: 'near', embedding: [1, 0, 0] } },
          { op: 'index', doc: { id: 'far', embedding: [0, 0, 1] } },
        ],
        { refresh: true },
      );
      const res = await client.search(index, {
        query: { type: 'knn', field: 'embedding', vector: [1, 0, 0], k: 2 },
      });
      assert.equal(res.hits.length, 2);
      assert.equal(res.hits[0].id, 'near', 'knn put the far vector first');
    } finally {
      await client.deleteIndex(index);
    }
  });

  await t.test('percentiles, date_histogram, filters and top_hits', async () => {
    const index = `ts_aggs_${Date.now()}`;
    await client.createIndex(index, {
      id_field: 'id',
      fields: [
        { name: 'id', type: 'keyword' },
        { name: 'topic', type: 'keyword', fast: true },
        { name: 'score', type: 'i64', fast: true },
        { name: 'at', type: 'date', fast: true },
      ],
    });
    try {
      await client.bulk(
        index,
        [1, 2, 3, 4, 5, 6].map((n) => ({
          op: 'index' as const,
          doc: {
            id: `d${n}`,
            topic: n % 2 === 0 ? 'even' : 'odd',
            score: n * 10,
            at: 1_700_000_000_000 + n * 86_400_000,
          },
        })),
        { refresh: true },
      );

      const res = await client.search(index, {
        query: { type: 'match_all' },
        size: 0,
        aggs: {
          spread: { type: 'percentiles', field: 'score', percents: [50, 90] },
          daily: { type: 'date_histogram', field: 'at', interval_ms: 86_400_000 },
          split: {
            type: 'filters',
            buckets: [
              { key: 'low', query: { type: 'range', field: 'score', lte: 30 } },
              { key: 'high', query: { type: 'range', field: 'score', gt: 30 } },
            ],
          },
          // A sub-aggregation on `terms`, which the type also could not say.
          by_topic: {
            type: 'terms',
            field: 'topic',
            aggs: { best: { type: 'top_hits', size: 2 } },
          },
        },
      });

      // Each one keyed by the name it was asked for, and each one answered:
      // an aggregation the server did not recognise is simply absent, so
      // asserting presence is what proves the shape was right.
      for (const name of ['spread', 'daily', 'split', 'by_topic']) {
        assert.ok(res.aggs?.[name], `aggregation ${name} came back empty`);
      }
    } finally {
      await client.deleteIndex(index);
    }
  });

  await t.test('term takes case_insensitive, like its three siblings', async () => {
    // `prefix`, `regexp` and `wildcard` have always taken this. `term`
    // declared no such field server-side, so the key was read off the
    // request and dropped: 200, and the case-sensitive match, which for the
    // lowercased needle anyone would send is zero hits and no explanation.
    const index = `ts_ci_${Date.now()}`;
    await client.createIndex(index, {
      id_field: 'id',
      fields: [
        { name: 'id', type: 'keyword' },
        // `lowercase` is what writes the folded subfield the flag reads.
        { name: 'tag', type: 'keyword', lowercase: true, fast: true },
        { name: 'plain', type: 'keyword' },
      ],
    });
    try {
      await client.bulk(
        index,
        [
          { op: 'index', doc: { id: '1', tag: 'Alpha', plain: 'Alpha' } },
          { op: 'index', doc: { id: '2', tag: 'alpha', plain: 'alpha' } },
        ],
        { refresh: true },
      );

      const sensitive = await client.search(index, {
        query: { type: 'term', field: 'tag', value: 'Alpha' },
      });
      assert.equal(sensitive.hits.length, 1, 'a plain term must stay case-sensitive');

      const folded = await client.search(index, {
        query: { type: 'term', field: 'tag', value: 'ALPHA', case_insensitive: true },
      });
      assert.equal(folded.hits.length, 2);

      // Without `lowercase` there is no folded column, and the server says
      // so by name rather than quietly answering case-sensitively.
      await assert.rejects(
        () =>
          client.search(index, {
            query: { type: 'term', field: 'plain', value: 'ALPHA', case_insensitive: true },
          }),
        /lowercase/,
      );
    } finally {
      await client.deleteIndex(index);
    }
  });

  await t.test('highlight, rerank and source_exclude', async () => {
    // Three parts of the search body `SearchRequest` did not declare. An
    // interface that lacks a property does not make it awkward to set —
    // it makes it a type error — so all three were unreachable.
    const index = `ts_hl_${Date.now()}`;
    await client.createIndex(index, {
      id_field: 'id',
      fields: [
        { name: 'id', type: 'keyword' },
        // Highlighting reads term positions, which text fields keep by default.
        { name: 'body', type: 'text' },
        { name: 'rank', type: 'i64', fast: true },
      ],
      counters: [{ name: 'likes', type: 'i64' }],
    });
    try {
      await client.bulk(
        index,
        [
          {
            op: 'index',
            doc: { id: 'a', rank: 1, body: 'the quick brown fox jumps over the lazy dog' },
          },
          {
            op: 'index',
            doc: { id: 'b', rank: 2, body: 'a quick note about nothing in particular' },
          },
        ],
        { refresh: true },
      );
      // The likes go to the document that loses on text, so a flipped
      // order is the only possible explanation for the rerank.
      await client.counters(index, 'a', [incr('likes', 100)], { refresh: true });

      const query = { type: 'match', field: 'body', text: 'quick' } as const;

      const lit = await client.search(index, {
        query,
        highlight: { fields: { body: {} }, pre_tag: '[', post_tag: ']' },
      });
      assert.equal(lit.hits.length, 2);
      const snippets = lit.hits[0].highlight?.body ?? [];
      assert.ok(
        snippets.some((s) => s.includes('[quick]')),
        `the chosen tags are missing from ${JSON.stringify(snippets)}`,
      );

      const plain = await client.search(index, { query });
      assert.equal(plain.hits[0].id, 'b', 'fixture premise: the shorter document wins');

      const reranked = await client.search(index, {
        query,
        rerank: { expr: 'counter("likes")', window: 10 },
      });
      assert.equal(reranked.hits[0].id, 'a', 'the rerank did not run');

      const trimmed = await client.search(index, {
        query: { type: 'match_all' },
        source_exclude: ['body'],
      });
      assert.equal(trimmed.hits[0].source?.body, undefined, 'source_exclude was ignored');
      assert.notEqual(trimmed.hits[0].source?.rank, undefined, 'it excluded too much');
    } finally {
      await client.deleteIndex(index);
    }
  });

  await t.test('synonyms expand at index time', async () => {
    // `analyzers` was missing from every client, so no client could
    // declare a synonym group — and no query option substitutes, because
    // the expansion happens when the document is indexed, not when it is
    // searched.
    const index = `ts_syn_${Date.now()}`;
    await client.createIndex(index, {
      id_field: 'id',
      analyzers: [
        { name: 'withsyn', base: 'english', synonyms: [['laptop', 'notebook', 'computer']] },
      ],
      fields: [
        { name: 'id', type: 'keyword' },
        { name: 'body', type: 'text', analyzer: 'withsyn' },
        // The control: same words, the stock analyzer.
        { name: 'plain', type: 'text' },
      ],
    });
    try {
      await client.bulk(
        index,
        [
          { op: 'index', doc: { id: '1', body: 'a fast laptop', plain: 'a fast laptop' } },
          { op: 'index', doc: { id: '2', body: 'a slow desktop', plain: 'a slow desktop' } },
        ],
        { refresh: true },
      );

      for (const needle of ['laptop', 'notebook', 'computer']) {
        const res = await client.search(index, {
          query: { type: 'match', field: 'body', text: needle },
        });
        assert.equal(res.hits.length, 1, `${needle} should reach the laptop`);
        assert.equal(res.hits[0].id, '1');
      }

      // Without the analyzer the same word finds nothing, which is what
      // makes the three hits above mean something.
      const control = await client.search(index, {
        query: { type: 'match', field: 'plain', text: 'notebook' },
      });
      assert.equal(control.hits.length, 0, 'the stock analyzer must not expand');

      const info = await client.getIndex(index);
      assert.equal(info.schema?.analyzers?.length, 1);
      assert.equal(info.schema?.analyzers?.[0].name, 'withsyn');
    } finally {
      await client.deleteIndex(index);
    }
  });

  client.close();
});

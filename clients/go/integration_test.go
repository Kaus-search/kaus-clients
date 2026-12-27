//go:build integration

// Integration tests against a real wagond.
//
//	wagond --data-dir /tmp/wagon-go-it --port 19600
//	WAGON_URL=http://127.0.0.1:19600 go test -tags integration ./...
//
// Behind a build tag because it needs a server. Everything in client_test.go
// runs against httptest and needs nothing.
package wagon

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"
)

func itClient(t *testing.T) *Client {
	t.Helper()
	url := os.Getenv("WAGON_URL")
	if url == "" {
		t.Skip("set WAGON_URL to run the integration tests")
	}
	c, err := New(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func uniqueIndex(t *testing.T) string {
	return fmt.Sprintf("go_it_%d", time.Now().UnixNano())
}

// The whole round trip: create, index, search, count, counter, re-rank,
// get, mget, delete, drop.
func TestRoundTrip(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	// id_field must be declared in fields, and sorting or ranking over a
	// field needs fast: true. Both are server rules a first-time caller
	// hits, so the test states them rather than working around them.
	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			{Name: "title", Type: "text"},
			{Name: "topic", Type: "keyword", Fast: true},
		},
		Counters: []CounterDef{{Name: "likes", Type: "i64"}},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	docs := []BulkOp{
		BulkIndex(map[string]any{"id": "1", "title": "the hobbit", "topic": "books"}),
		BulkIndex(map[string]any{"id": "2", "title": "the silmarillion", "topic": "books"}),
		BulkIndex(map[string]any{"id": "3", "title": "a hobbit film", "topic": "film"}),
	}
	bulk, err := c.Bulk(ctx, index, docs, WithRefresh(RefreshTrue))
	if err != nil {
		t.Fatalf("Bulk: %v", err)
	}
	if bulk.Errors {
		t.Fatalf("bulk reported errors: %+v", bulk.Items)
	}

	res, err := c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "match", "field": "title", "text": "hobbit"},
		Size:  Ptr(10),
	})
	if err != nil {
		t.Fatalf("Search: %v", err)
	}
	if res.Total != 2 {
		t.Errorf("Total = %d, want 2", res.Total)
	}
	if len(res.Hits) != 2 {
		t.Fatalf("got %d hits", len(res.Hits))
	}
	if res.Hits[0].Source == nil {
		t.Error("hits came back without _source")
	}

	cnt, err := c.Count(ctx, index, Query{"type": "match_all"})
	if err != nil {
		t.Fatalf("Count: %v", err)
	}
	if cnt.Count != 3 {
		t.Errorf("Count = %d, want 3", cnt.Count)
	}

	// Counters are the engine's reason to exist: no read, no merge, no
	// reindex, no commit, and read live during scoring.
	if _, err := c.Counters(ctx, index, "3", []CounterOp{Incr("likes", 500)}); err != nil {
		t.Fatalf("Counters: %v", err)
	}
	ranked, err := c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "match", "field": "title", "text": "hobbit"},
		Size:  Ptr(10),
		Sort:  []SortKey{SortByExpr(`counter("likes")`, true)},
	})
	if err != nil {
		t.Fatalf("ranked Search: %v", err)
	}
	if len(ranked.Hits) == 0 || ranked.Hits[0].ID != "3" {
		t.Errorf("the liked document did not come first: %+v", ranked.Hits)
	}

	// Names, not objects. This call was declared as []IndexInfo and no
	// test here ever made it, so it had never once decoded a real answer.
	names, err := c.ListIndices(ctx)
	if err != nil {
		t.Fatalf("ListIndices: %v", err)
	}
	found := false
	for _, n := range names {
		if n == index {
			found = true
		}
	}
	if !found {
		t.Errorf("ListIndices did not mention %s: %v", index, names)
	}

	info, err := c.GetIndex(ctx, index)
	if err != nil {
		t.Fatalf("GetIndex: %v", err)
	}
	if info.Stats.NumDocs != 3 {
		t.Errorf("GetIndex NumDocs = %d, want 3", info.Stats.NumDocs)
	}

	got, err := c.Get(ctx, index, "1")
	if err != nil {
		t.Fatalf("Get: %v", err)
	}
	if !got.Found {
		t.Error("document 1 not found")
	}

	mg, err := c.Mget(ctx, index, []string{"1", "2", "nope"})
	if err != nil {
		t.Fatalf("Mget: %v", err)
	}
	if len(mg.Docs) != 3 {
		t.Fatalf("Mget returned %d docs", len(mg.Docs))
	}
	if mg.Docs[2].Found {
		t.Error("a missing id came back found")
	}

	if _, err := c.Delete(ctx, index, "1", WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	after, _ := c.Count(ctx, index, nil)
	if after.Count != 2 {
		t.Errorf("after delete Count = %d, want 2", after.Count)
	}
}

// The typed errors must match what a real server sends, not what the unit
// tests stub.
func TestRealServerErrorsAreTyped(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()

	_, err := c.GetIndex(ctx, "definitely_not_an_index_"+fmt.Sprint(time.Now().UnixNano()))
	if !errors.Is(err, ErrIndexNotFound) {
		t.Errorf("want ErrIndexNotFound from a real server, got %v", err)
	}

	index := uniqueIndex(t)
	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields:  []FieldDef{{Name: "id", Type: "keyword"}},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	defer c.DeleteIndex(ctx, index)

	// A malformed query is `query`, a 400, and must arrive as ErrBadRequest
	// with the server's own type preserved.
	_, err = c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "no_such_clause"},
	})
	if !errors.Is(err, ErrBadRequest) {
		t.Errorf("want ErrBadRequest, got %v", err)
	}
	var apiErr *APIError
	if errors.As(err, &apiErr) {
		t.Logf("server said type=%q status=%d: %s", apiErr.Type, apiErr.Status, apiErr.Message)
	}
}

func TestHealthAndMetrics(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	if err := c.Healthz(ctx); err != nil {
		t.Errorf("Healthz: %v", err)
	}
	if err := c.Readyz(ctx); err != nil {
		t.Errorf("Readyz: %v", err)
	}
	m, err := c.Metrics(ctx)
	if err != nil {
		t.Errorf("Metrics: %v", err)
	}
	if len(m) == 0 {
		t.Error("Metrics returned nothing")
	}
}

// The operations this client had no constructor for, and the one it had
// the wrong payload key for. Every one of these is a per-line failure
// inside an HTTP 200, so a test that only checks the status code passes
// while none of them work.
func TestTheBulkOpsNothingCalled(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			{Name: "title", Type: "text"},
		},
		Counters: []CounterDef{{Name: "seen", Type: "i64_set"}},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	out, err := c.Bulk(ctx, index, []BulkOp{
		BulkIndex(map[string]any{"id": "keep", "title": "stays put"}),
		BulkIndex(map[string]any{"id": "doomed", "title": "deleted by query"}),
		// doc_put takes "value"; this client sent nothing at all before.
		BulkDocPut("side1", map[string]any{"note": "beside the index"}),
		BulkDocPut("side2", map[string]any{"note": "and gone again"}),
		BulkDocDelete("side2"),
		BulkCounters("keep", []CounterOp{
			AddToSet("seen", []int64{1, 2, 3, 4, 5}),
			TrimSet("seen", 2),
		}),
	}, WithRefresh(RefreshTrue))
	if err != nil {
		t.Fatalf("Bulk: %v", err)
	}
	for _, item := range out.Items {
		if item.Status >= 300 {
			t.Errorf("bulk item %d (%s) failed with %d: %v",
				item.Item, item.Op, item.Status, item.Error)
		}
	}
	if out.Errors {
		t.Errorf("bulk reported errors: %+v", out.Items)
	}

	// delete_by_query in its own batch, so the documents above are visible.
	out, err = c.Bulk(ctx, index, []BulkOp{
		BulkDeleteByQuery(Query{"type": "match", "field": "title", "text": "deleted"}),
	}, WithRefresh(RefreshTrue))
	if err != nil {
		t.Fatalf("Bulk delete_by_query: %v", err)
	}
	if out.Errors {
		t.Errorf("delete_by_query failed: %+v", out.Items)
	}
	n, err := c.Count(ctx, index, Query{"type": "match_all"})
	if err != nil {
		t.Fatalf("Count: %v", err)
	}
	if n.Count != 1 {
		t.Errorf("delete_by_query left %d documents, want 1", n.Count)
	}
}

// Both default to true server-side and both were sent with omitempty, so
// neither could be turned off and nothing reported that.
func TestAFieldCanBeIndexedWithoutBeingStored(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			{Name: "body", Type: "text", Stored: Ptr(false)},
			{Name: "shadow", Type: "i64", Indexed: Ptr(false), Fast: true},
		},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	if _, err := c.Index(ctx, index, map[string]any{
		"id": "d1", "body": "findable but not returned", "shadow": 7,
	}, WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Index: %v", err)
	}

	res, err := c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "match", "field": "body", "text": "findable"},
	})
	if err != nil {
		t.Fatalf("Search: %v", err)
	}
	if len(res.Hits) != 1 {
		t.Fatalf("an unstored field stopped being searchable: %d hits", len(res.Hits))
	}
	if _, ok := res.Hits[0].Source["body"]; ok {
		t.Errorf("Stored: Ptr(false) was ignored; source was %v", res.Hits[0].Source)
	}
	// Non-vacuity: a stored field is still there.
	if _, ok := res.Hits[0].Source["id"]; !ok {
		t.Errorf("a stored field went missing; source was %v", res.Hits[0].Source)
	}
}

// Vector search, which this client could not reach at all: no dense_vector
// field type to declare and no dims to declare it with.
func TestAVectorFieldRoundTripsThroughKnn(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			// Fast is required, not optional: the vectors are read per
			// candidate document while scoring. Multi must stay off, since
			// a dense_vector already implies it.
			{Name: "embedding", Type: "dense_vector", Dims: 3, Similarity: "cosine", Fast: true},
		},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	if _, err := c.Bulk(ctx, index, []BulkOp{
		BulkIndex(map[string]any{"id": "near", "embedding": []float64{1, 0, 0}}),
		BulkIndex(map[string]any{"id": "far", "embedding": []float64{0, 0, 1}}),
	}, WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Bulk: %v", err)
	}

	res, err := c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "knn", "field": "embedding", "vector": []float64{1, 0, 0}, "k": 2},
	})
	if err != nil {
		t.Fatalf("knn search: %v", err)
	}
	if len(res.Hits) != 2 {
		t.Fatalf("knn returned %d hits, want 2", len(res.Hits))
	}
	if res.Hits[0].ID != "near" {
		t.Errorf("knn put %q first, want \"near\"", res.Hits[0].ID)
	}
}

// Highlighting, reranking and source_exclude: three parts of the search
// body SearchRequest did not declare. A struct field that does not exist
// is not awkward to set, it cannot be set, so all three were unreachable.
func TestHighlightRerankAndSourceExclude(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			// Highlighting reads term positions.
			{Name: "body", Type: "text"}, // positions default to true
			{Name: "rank", Type: "i64", Fast: true},
		},
		Counters: []CounterDef{{Name: "likes", Type: "i64"}},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	if _, err := c.Bulk(ctx, index, []BulkOp{
		BulkIndex(map[string]any{
			"id": "a", "rank": 1,
			"body": "the quick brown fox jumps over the lazy dog",
		}),
		BulkIndex(map[string]any{
			"id": "b", "rank": 2,
			"body": "a quick note about nothing in particular",
		}),
	}, WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Bulk: %v", err)
	}
	// The likes go to the document that loses on text, so a flipped order
	// is the only possible explanation for the rerank.
	if _, err := c.Counters(ctx, index, "a",
		[]CounterOp{Incr("likes", 100)}, WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Counters: %v", err)
	}

	q := Query{"type": "match", "field": "body", "text": "quick"}

	res, err := c.Search(ctx, index, SearchRequest{
		Query: q,
		Highlight: &Highlight{
			Fields:  map[string]HighlightField{"body": {}},
			PreTag:  "[",
			PostTag: "]",
		},
	})
	if err != nil {
		t.Fatalf("highlighted search: %v", err)
	}
	if len(res.Hits) != 2 {
		t.Fatalf("got %d hits, want 2", len(res.Hits))
	}
	snippets := res.Hits[0].Highlight["body"]
	found := false
	for _, s := range snippets {
		if strings.Contains(s, "[quick]") {
			found = true
		}
	}
	if !found {
		t.Errorf("the chosen tags are missing from %v", snippets)
	}

	plain, err := c.Search(ctx, index, SearchRequest{Query: q})
	if err != nil {
		t.Fatalf("plain search: %v", err)
	}
	if plain.Hits[0].ID != "b" {
		t.Fatalf("fixture premise: the shorter document should win on text, got %q",
			plain.Hits[0].ID)
	}

	reranked, err := c.Search(ctx, index, SearchRequest{
		Query:  q,
		Rerank: &Rerank{Expr: `counter("likes")`, Window: 10},
	})
	if err != nil {
		t.Fatalf("reranked search: %v", err)
	}
	if reranked.Hits[0].ID != "a" {
		t.Errorf("the rerank did not run: order is still %q", reranked.Hits[0].ID)
	}

	trimmed, err := c.Search(ctx, index, SearchRequest{
		Query:         Query{"type": "match_all"},
		SourceExclude: []string{"body"},
	})
	if err != nil {
		t.Fatalf("source_exclude search: %v", err)
	}
	if _, ok := trimmed.Hits[0].Source["body"]; ok {
		t.Errorf("source_exclude was ignored: %v", trimmed.Hits[0].Source)
	}
	if _, ok := trimmed.Hits[0].Source["rank"]; !ok {
		t.Errorf("it excluded too much: %v", trimmed.Hits[0].Source)
	}
}

// Analyzers were missing from every client, so none could declare a
// synonym group -- and no query option substitutes for one, because the
// expansion happens when the document is indexed, not when it is searched.
func TestSynonymsExpandAtIndexTime(t *testing.T) {
	c := itClient(t)
	ctx := context.Background()
	index := uniqueIndex(t)

	if _, err := c.CreateIndex(ctx, index, IndexSchema{
		IDField: "id",
		Analyzers: []AnalyzerDef{{
			Name:     "withsyn",
			Base:     "english",
			Synonyms: [][]string{{"laptop", "notebook", "computer"}},
		}},
		Fields: []FieldDef{
			{Name: "id", Type: "keyword"},
			{Name: "body", Type: "text", Analyzer: "withsyn"},
			// The control: same words, the stock analyzer.
			{Name: "plain", Type: "text"},
		},
	}); err != nil {
		t.Fatalf("CreateIndex: %v", err)
	}
	t.Cleanup(func() { _, _ = c.DeleteIndex(context.Background(), index) })

	if _, err := c.Bulk(ctx, index, []BulkOp{
		BulkIndex(map[string]any{"id": "1", "body": "a fast laptop", "plain": "a fast laptop"}),
		BulkIndex(map[string]any{"id": "2", "body": "a slow desktop", "plain": "a slow desktop"}),
	}, WithRefresh(RefreshTrue)); err != nil {
		t.Fatalf("Bulk: %v", err)
	}

	for _, needle := range []string{"laptop", "notebook", "computer"} {
		res, err := c.Search(ctx, index, SearchRequest{
			Query: Query{"type": "match", "field": "body", "text": needle},
		})
		if err != nil {
			t.Fatalf("search %q: %v", needle, err)
		}
		if len(res.Hits) != 1 || res.Hits[0].ID != "1" {
			t.Errorf("%q should reach the laptop, got %d hits", needle, len(res.Hits))
		}
	}

	// Without the analyzer the same word finds nothing, which is what
	// makes the three hits above mean something.
	control, err := c.Search(ctx, index, SearchRequest{
		Query: Query{"type": "match", "field": "plain", "text": "notebook"},
	})
	if err != nil {
		t.Fatalf("control search: %v", err)
	}
	if len(control.Hits) != 0 {
		t.Errorf("the stock analyzer must not expand, got %d hits", len(control.Hits))
	}
}

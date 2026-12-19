//go:build integration

// Integration tests against a real kausd.
//
//	kausd --data-dir /tmp/kaus-go-it --port 19600
//	KAUS_URL=http://127.0.0.1:19600 go test -tags integration ./...
//
// Behind a build tag because it needs a server. Everything in client_test.go
// runs against httptest and needs nothing.
package kaus

import (
	"context"
	"errors"
	"fmt"
	"os"
	"testing"
	"time"
)

func itClient(t *testing.T) *Client {
	t.Helper()
	url := os.Getenv("KAUS_URL")
	if url == "" {
		t.Skip("set KAUS_URL to run the integration tests")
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
			{Name: "id", Type: "keyword", Stored: true},
			{Name: "title", Type: "text", Stored: true},
			{Name: "topic", Type: "keyword", Stored: true, Fast: true},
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
		Fields:  []FieldDef{{Name: "id", Type: "keyword", Stored: true}},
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

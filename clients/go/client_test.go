package wagon

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// newTestClient returns a client pointed at srv, with sleeping stubbed out so
// a retry test does not actually wait.
func newTestClient(t *testing.T, srv *httptest.Server, opts ...Option) *Client {
	t.Helper()
	all := append([]Option{WithHTTPClient(srv.Client())}, opts...)
	c, err := New(srv.URL, all...)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	c.sleep = func(time.Duration) <-chan time.Time {
		ch := make(chan time.Time, 1)
		ch <- time.Now()
		return ch
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func errorBody(etype, msg string) string {
	return fmt.Sprintf(`{"error":{"type":%q,"message":%q}}`, etype, msg)
}

// ------------------------------------------------------------------ errors --

// The server's error.type is the discriminant, not the status: bad_request,
// schema, expr and query are all 400, and a caller who switched on the status
// could not tell a malformed query from a bad schema.
func TestErrorTypeIsTheDiscriminantNotTheStatus(t *testing.T) {
	cases := []struct {
		etype  string
		status int
		want   error
	}{
		{"index_not_found", 404, ErrIndexNotFound},
		{"doc_not_found", 404, ErrDocNotFound},
		{"version_conflict", 409, ErrVersionConflict},
		{"already_exists", 409, ErrAlreadyExists},
		{"bad_request", 400, ErrBadRequest},
		{"schema", 400, ErrBadRequest},
		{"expr", 400, ErrBadRequest},
		{"query", 400, ErrBadRequest},
		{"too_costly", 400, ErrTooCostly},
		{"unauthenticated", 401, ErrUnauthenticated},
		{"forbidden", 403, ErrForbidden},
		{"too_many_requests", 429, ErrTooManyRequests},
		{"timeout", 504, ErrServerTimeout},
		{"storage", 500, ErrServerError},
		{"internal", 500, ErrServerError},
	}
	for _, tc := range cases {
		t.Run(tc.etype, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				io.WriteString(w, errorBody(tc.etype, "nope"))
			}))
			defer srv.Close()
			c := newTestClient(t, srv, WithRetry(RetryPolicy{}))

			_, err := c.GetIndex(context.Background(), "posts")
			if !errors.Is(err, tc.want) {
				t.Fatalf("errors.Is(%v, %v) = false", err, tc.want)
			}
			var apiErr *APIError
			if !errors.As(err, &apiErr) {
				t.Fatalf("not an *APIError: %v", err)
			}
			if apiErr.Type != tc.etype {
				t.Errorf("Type = %q, want %q", apiErr.Type, tc.etype)
			}
			if apiErr.Status != tc.status {
				t.Errorf("Status = %d, want %d", apiErr.Status, tc.status)
			}
			if apiErr.Method != http.MethodGet || !strings.Contains(apiErr.Path, "posts") {
				t.Errorf("method/path not carried: %s %s", apiErr.Method, apiErr.Path)
			}
		})
	}
}

// A proxy's HTML or an empty 502 is not the server's envelope, and still has
// to become a typed error rather than a decode failure.
func TestANonEnvelopeBodyStillBecomesATypedError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(502)
		io.WriteString(w, "<html>Bad Gateway</html>")
	}))
	defer srv.Close()
	c := newTestClient(t, srv, WithRetry(RetryPolicy{}))

	_, err := c.GetIndex(context.Background(), "posts")
	if !errors.Is(err, ErrServerError) {
		t.Fatalf("errors.Is(..., ErrServerError) = false: %v", err)
	}
	var apiErr *APIError
	errors.As(err, &apiErr)
	if !strings.Contains(apiErr.Message, "Bad Gateway") {
		t.Errorf("raw body did not become the message: %q", apiErr.Message)
	}
}

// ------------------------------------------------------------------- retry --

// The rule the three clients share: retry reads and idempotent writes, never
// a write that may already have been applied.
func TestOnlyIdempotentCallsAreRetried(t *testing.T) {
	cases := []struct {
		name      string
		call      func(*Client) error
		wantTries int32
	}{
		{"search is retried", func(c *Client) error {
			_, err := c.Search(context.Background(), "posts", SearchRequest{})
			return err
		}, 3},
		{"get is retried", func(c *Client) error {
			_, err := c.Get(context.Background(), "posts", "p1")
			return err
		}, 3},
		{"delete is retried", func(c *Client) error {
			_, err := c.Delete(context.Background(), "posts", "p1")
			return err
		}, 3},
		{"index is NOT retried", func(c *Client) error {
			_, err := c.Index(context.Background(), "posts", map[string]any{"id": "p1"})
			return err
		}, 1},
		{"counters is NOT retried", func(c *Client) error {
			_, err := c.Counters(context.Background(), "posts", "p1", []CounterOp{Incr("likes", 1)})
			return err
		}, 1},
		{"update is NOT retried", func(c *Client) error {
			_, err := c.Update(context.Background(), "posts", "p1", []UpdateOp{SetField("a", 1)}, nil)
			return err
		}, 1},
		{"bulk is NOT retried", func(c *Client) error {
			_, err := c.Bulk(context.Background(), "posts", []BulkOp{BulkIndex(map[string]any{"id": "p1"})})
			return err
		}, 1},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var tries int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				atomic.AddInt32(&tries, 1)
				w.WriteHeader(503)
				io.WriteString(w, errorBody("internal", "try later"))
			}))
			defer srv.Close()
			c := newTestClient(t, srv)

			if err := tc.call(c); err == nil {
				t.Fatal("expected an error")
			}
			if got := atomic.LoadInt32(&tries); got != tc.wantTries {
				t.Errorf("server saw %d attempts, want %d", got, tc.wantTries)
			}
		})
	}
}

// A retried request must send its body again. Without http.Request.GetBody
// the second attempt sends an empty body and the server sees a different
// request, which is worse than not retrying at all.
func TestARetriedRequestResendsItsBody(t *testing.T) {
	var bodies []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		bodies = append(bodies, string(b))
		if len(bodies) < 2 {
			w.WriteHeader(503)
			io.WriteString(w, errorBody("internal", "again"))
			return
		}
		io.WriteString(w, `{"took_ms":1,"total":0,"hits":[]}`)
	}))
	defer srv.Close()
	c := newTestClient(t, srv)

	_, err := c.Search(context.Background(), "posts", SearchRequest{
		Query: Query{"match": map[string]any{"title": "hobbit"}},
	})
	if err != nil {
		t.Fatalf("Search: %v", err)
	}
	if len(bodies) != 2 {
		t.Fatalf("got %d attempts, want 2", len(bodies))
	}
	if bodies[0] != bodies[1] {
		t.Errorf("retry sent a different body:\n first: %s\nsecond: %s", bodies[0], bodies[1])
	}
	if !strings.Contains(bodies[1], "hobbit") {
		t.Errorf("retry lost the body: %q", bodies[1])
	}
}

// Only the statuses worth repeating are repeated. A 400 will fail the same
// way however many times it is sent.
func TestANonRetryableStatusIsNotRepeated(t *testing.T) {
	var tries int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&tries, 1)
		w.WriteHeader(400)
		io.WriteString(w, errorBody("query", "unknown clause"))
	}))
	defer srv.Close()
	c := newTestClient(t, srv)

	_, err := c.Search(context.Background(), "posts", SearchRequest{})
	if !errors.Is(err, ErrBadRequest) {
		t.Fatalf("want ErrBadRequest, got %v", err)
	}
	if got := atomic.LoadInt32(&tries); got != 1 {
		t.Errorf("a 400 was retried %d times", got)
	}
}

// Retry-After on a 429 is honoured exactly rather than replaced by backoff.
func TestRetryAfterIsHonoured(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Retry-After", "2.5")
		w.WriteHeader(429)
		io.WriteString(w, errorBody("too_many_requests", "slow down"))
	}))
	defer srv.Close()
	c := newTestClient(t, srv, WithRetry(RetryPolicy{}))

	_, err := c.Search(context.Background(), "posts", SearchRequest{})
	var apiErr *APIError
	if !errors.As(err, &apiErr) {
		t.Fatalf("not an *APIError: %v", err)
	}
	if apiErr.RetryAfter != 2500*time.Millisecond {
		t.Errorf("RetryAfter = %v, want 2.5s", apiErr.RetryAfter)
	}

	p := RetryPolicy{Retries: 2, Backoff: time.Millisecond, MaxBackoff: time.Second}
	if got := p.sleepFor(1, apiErr); got != 2500*time.Millisecond {
		t.Errorf("sleepFor ignored Retry-After: %v", got)
	}
}

// Full jitter: the wait is uniform in [0, ceiling), so a fleet that failed
// together does not retry together.
func TestBackoffIsFullJitterAndCapped(t *testing.T) {
	p := RetryPolicy{Retries: 5, Backoff: 100 * time.Millisecond, MaxBackoff: 2 * time.Second}
	p.rand = func() float64 { return 1 } // the ceiling itself
	for _, tc := range []struct {
		attempt int
		want    time.Duration
	}{
		{1, 100 * time.Millisecond},
		{2, 200 * time.Millisecond},
		{3, 400 * time.Millisecond},
		{10, 2 * time.Second}, // capped
	} {
		if got := p.sleepFor(tc.attempt, nil); got != tc.want {
			t.Errorf("attempt %d: ceiling %v, want %v", tc.attempt, got, tc.want)
		}
	}
	p.rand = func() float64 { return 0 }
	if got := p.sleepFor(3, nil); got != 0 {
		t.Errorf("jitter floor should be 0, got %v", got)
	}
}

// ------------------------------------------------------------------ routes --

func TestRoutesAndBodies(t *testing.T) {
	type seen struct {
		method, path, rawURI, query, body, contentType string
	}
	var got seen
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		// RequestURI is the bytes as they arrived. r.URL.Path is already
		// percent-decoded, so it cannot show whether escaping happened.
		got = seen{r.Method, r.URL.Path, r.RequestURI, r.URL.RawQuery, string(b), r.Header.Get("Content-Type")}
		io.WriteString(w, `{}`)
	}))
	defer srv.Close()
	c := newTestClient(t, srv)
	ctx := context.Background()

	t.Run("counters", func(t *testing.T) {
		_, err := c.Counters(ctx, "posts", "p1", []CounterOp{Incr("likes", 1)}, WithRefresh(RefreshWaitFor))
		if err != nil {
			t.Fatal(err)
		}
		if got.method != "POST" || got.path != "/v1/indices/posts/_counters" {
			t.Errorf("route = %s %s", got.method, got.path)
		}
		if got.query != "refresh=wait_for" {
			t.Errorf("query = %q", got.query)
		}
		if !strings.Contains(got.body, `"kind":"incr"`) || !strings.Contains(got.body, `"by":1`) {
			t.Errorf("body = %s", got.body)
		}
	})

	t.Run("bulk is ndjson", func(t *testing.T) {
		_, err := c.Bulk(ctx, "posts", []BulkOp{
			BulkIndex(map[string]any{"id": "p1", "title": "a"}),
			BulkDelete("p2"),
		})
		if err != nil {
			t.Fatal(err)
		}
		if got.contentType != "application/x-ndjson" {
			t.Errorf("content-type = %q", got.contentType)
		}
		// One line per operation, not the Elasticsearch action/source
		// pair: the native bulk body is tagged objects.
		lines := strings.Split(strings.TrimRight(got.body, "\n"), "\n")
		if len(lines) != 2 {
			t.Fatalf("want 2 ndjson lines, got %d: %q", len(lines), got.body)
		}
		if !strings.Contains(lines[0], `"op":"index"`) {
			t.Errorf("first line is not a tagged index op: %s", lines[0])
		}
		if !strings.Contains(lines[1], `"op":"delete"`) {
			t.Errorf("second line is not a tagged delete op: %s", lines[1])
		}
		for i, line := range lines {
			var v any
			if err := json.Unmarshal([]byte(line), &v); err != nil {
				t.Errorf("line %d is not JSON: %q", i, line)
			}
		}
	})

	t.Run("search sends the index in the body", func(t *testing.T) {
		_, err := c.Search(ctx, "posts", SearchRequest{Size: Ptr(10)}, WithRouting("u1"))
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(got.body, `"index":"posts"`) {
			t.Errorf("index missing from body: %s", got.body)
		}
		if !strings.Contains(got.body, `"size":10`) {
			t.Errorf("size missing: %s", got.body)
		}
		if got.query != "routing=u1" {
			t.Errorf("query = %q", got.query)
		}
	})

	// from=0 and size=0 are meaningful and must survive, which is why they
	// are pointers. A plain int would be dropped by omitempty and the
	// server would page from wherever it defaults to.
	t.Run("a zero from is sent, an unset one is not", func(t *testing.T) {
		if _, err := c.Search(ctx, "posts", SearchRequest{From: Ptr(0)}); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(got.body, `"from":0`) {
			t.Errorf("explicit from=0 was dropped: %s", got.body)
		}
		if _, err := c.Search(ctx, "posts", SearchRequest{}); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(got.body, `"from"`) {
			t.Errorf("unset from was sent: %s", got.body)
		}
	})

	// A document id with a slash in it would otherwise change which route
	// the server sees.
	t.Run("path segments are escaped", func(t *testing.T) {
		if _, err := c.Get(ctx, "my index", "a/b"); err != nil {
			t.Fatal(err)
		}
		// On the wire the id must be one segment: %2F, not a slash that
		// would route the request somewhere else entirely.
		if !strings.Contains(got.rawURI, "a%2Fb") {
			t.Errorf("id was not escaped on the wire: %s", got.rawURI)
		}
		if !strings.Contains(got.rawURI, "my%20index") {
			t.Errorf("index name was not escaped on the wire: %s", got.rawURI)
		}
		// And the server decodes it back to the id that was asked for.
		if !strings.HasSuffix(got.path, "/_doc/a/b") {
			t.Errorf("server decoded to %s", got.path)
		}
	})
}

// ------------------------------------------------------------------- setup --

func TestNewRejectsABadBaseURL(t *testing.T) {
	for _, bad := range []string{"", "localhost:8080", "ftp://localhost", "http://"} {
		if _, err := New(bad); err == nil {
			t.Errorf("New(%q) should have failed", bad)
		}
	}
}

func TestAuthHeaders(t *testing.T) {
	var header string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		header = r.Header.Get("Authorization")
		io.WriteString(w, `{}`)
	}))
	defer srv.Close()

	// base64("id:secret") == "aWQ6c2VjcmV0"
	c := newTestClient(t, srv, WithAuth(APIKeyAuth("id", "secret")))
	if err := c.Healthz(context.Background()); err != nil {
		t.Fatal(err)
	}
	if header != "ApiKey aWQ6c2VjcmV0" {
		t.Errorf("ApiKey header = %q", header)
	}

	c2 := newTestClient(t, srv, WithAuth(BasicAuth("id", "secret")))
	if err := c2.Healthz(context.Background()); err != nil {
		t.Fatal(err)
	}
	if header != "Basic aWQ6c2VjcmV0" {
		t.Errorf("Basic header = %q", header)
	}
}

// The pool is the reason this client exists rather than a bare http.Get.
// net/http's own default for MaxIdleConnsPerHost is 2, which would make a
// pooled client behave like an unpooled one under any real concurrency.
func TestTheDefaultPoolIsBiggerThanNetHTTPsOwn(t *testing.T) {
	c, err := New("http://localhost:8080")
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	tr, ok := c.http.Transport.(*http.Transport)
	if !ok {
		t.Fatal("not an *http.Transport")
	}
	if tr.MaxIdleConnsPerHost < 32 {
		t.Errorf("MaxIdleConnsPerHost = %d, want at least 32", tr.MaxIdleConnsPerHost)
	}
	if tr.MaxIdleConns < 32 {
		t.Errorf("MaxIdleConns = %d, want at least 32", tr.MaxIdleConns)
	}
}

// Connections must actually be reused, which is the claim the README makes.
func TestConnectionsAreReused(t *testing.T) {
	var conns int32
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{}`)
	}))
	srv.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			atomic.AddInt32(&conns, 1)
		}
	}
	srv.Start()
	defer srv.Close()

	c, err := New(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	for i := 0; i < 20; i++ {
		if err := c.Healthz(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if got := atomic.LoadInt32(&conns); got != 1 {
		t.Errorf("20 sequential calls opened %d connections, want 1", got)
	}
}

// A caller who supplied their own client keeps it: Close must not shut down
// a transport we do not own.
func TestCloseLeavesABorrowedClientAlone(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{}`)
	}))
	defer srv.Close()
	hc := srv.Client()
	c := newTestClient(t, srv, WithHTTPClient(hc))
	if err := c.Close(); err != nil {
		t.Fatal(err)
	}
	// Still usable through the borrowed client.
	c2, _ := New(srv.URL, WithHTTPClient(hc))
	if err := c2.Healthz(context.Background()); err != nil {
		t.Errorf("borrowed client was closed: %v", err)
	}
}

func TestContextCancellationIsNotRetried(t *testing.T) {
	var tries int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&tries, 1)
		time.Sleep(50 * time.Millisecond)
		io.WriteString(w, `{}`)
	}))
	defer srv.Close()
	c := newTestClient(t, srv)

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
	defer cancel()
	if _, err := c.Search(ctx, "posts", SearchRequest{}); err == nil {
		t.Fatal("expected a timeout")
	}
	if got := atomic.LoadInt32(&tries); got != 1 {
		t.Errorf("a cancelled context was retried: %d attempts", got)
	}
}

func TestMgetAndCountersRejectEmptyInput(t *testing.T) {
	c, _ := New("http://localhost:8080")
	defer c.Close()
	ctx := context.Background()
	if _, err := c.Mget(ctx, "posts", nil); err == nil {
		t.Error("Mget with no ids should fail before sending")
	}
	if _, err := c.Counters(ctx, "posts", "p1", nil); err == nil {
		t.Error("Counters with no ops should fail before sending")
	}
	if _, err := c.Bulk(ctx, "posts", nil); err == nil {
		t.Error("Bulk with no ops should fail before sending")
	}
}

// Both not_leader and version_conflict are 409s and they call for
// opposite recoveries, so a client that cannot tell them apart gives the
// wrong instruction half the time.
func TestNotLeaderIsNotAVersionConflict(t *testing.T) {
	notLeader := `{"error":{"type":"not_leader",` +
		`"message":"no longer the leader of shard ` + "`t`" + `. The write was NOT applied"}}`
	conflict := `{"error":{"type":"version_conflict","message":"version 3 != 4"}}`

	e1 := errorFromResponse(409, "POST", "/p", notLeader, 0)
	if !errors.Is(e1, ErrNotLeader) {
		t.Errorf("not_leader became %v", e1)
	}
	if errors.Is(e1, ErrVersionConflict) {
		// Re-reading the document would show nothing changed, because
		// nothing was written -- by anyone.
		t.Error("not_leader must not read as a version conflict")
	}

	e2 := errorFromResponse(409, "POST", "/p", conflict, 0)
	if !errors.Is(e2, ErrVersionConflict) {
		t.Errorf("version_conflict became %v", e2)
	}
	if errors.Is(e2, ErrNotLeader) {
		t.Error("version_conflict must not read as not_leader")
	}

	e3 := errorFromResponse(404, "GET", "/p", `{"error":{"type":"query_not_found","message":"no q"}}`, 0)
	if !errors.Is(e3, ErrQueryNotFound) {
		t.Errorf("query_not_found became %v", e3)
	}
}

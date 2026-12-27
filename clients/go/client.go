// Package wagon is the Go client for Wagon, a search engine for the case where
// the whole dataset fits on one machine.
//
// A client holds a connection pool and is safe for concurrent use. Make one
// and share it:
//
//	c, err := wagon.New("http://localhost:8080")
//	if err != nil {
//		return err
//	}
//	defer c.Close()
//
//	res, err := c.Search(ctx, "posts", wagon.SearchRequest{
//		Query: map[string]any{"match": map[string]any{"title": "hobbit"}},
//		Size:  10,
//	})
//
// The pool is the point. A client that opens a TCP connection per search
// spends longer in the handshake than Wagon spends searching: a counter bump
// is 0.06 ms on the server's own benchmark, which is less than a loopback
// connect.
package wagon

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const userAgent = "wagon-client-go"

// Client talks to one Wagon node. It is safe for concurrent use by multiple
// goroutines, and should be reused: the connection pool lives here.
type Client struct {
	baseURL string
	http    *http.Client
	auth    Auth
	retry   RetryPolicy
	headers map[string]string

	// owns says whether Close may shut the transport down. A caller who
	// supplied their own *http.Client keeps control of it.
	owns bool

	// sleep is time.After in production. Tests replace it so a retry test
	// does not actually wait.
	sleep func(time.Duration) <-chan time.Time
}

// Option configures a Client.
type Option func(*options)

type options struct {
	httpClient  *http.Client
	auth        Auth
	retry       RetryPolicy
	headers     map[string]string
	timeout     time.Duration
	poolSize    int
	idleTimeout time.Duration
}

// WithHTTPClient supplies your own *http.Client. You keep ownership: Close
// will not shut its transport down, and pool options are ignored.
func WithHTTPClient(hc *http.Client) Option {
	return func(o *options) { o.httpClient = hc }
}

// WithAuth sets the credentials sent on every request.
func WithAuth(a Auth) Option { return func(o *options) { o.auth = a } }

// WithRetry replaces the retry policy. The rule about which calls are
// retried is not configurable; only how often and how long.
func WithRetry(p RetryPolicy) Option { return func(o *options) { o.retry = p } }

// WithHeader adds a header to every request.
func WithHeader(name, value string) Option {
	return func(o *options) {
		if o.headers == nil {
			o.headers = map[string]string{}
		}
		o.headers[name] = value
	}
}

// WithTimeout sets the per-request deadline. Zero means no client-side
// deadline beyond the context's. A per-call deadline beats this: pass a
// context with one.
func WithTimeout(d time.Duration) Option { return func(o *options) { o.timeout = d } }

// WithPoolSize sets how many idle connections are kept per host. The default
// is 32, which is more than net/http's own default of 2 -- that default is
// wrong for a search client, where the whole point is that the connection is
// already open.
func WithPoolSize(n int) Option { return func(o *options) { o.poolSize = n } }

// WithIdleTimeout sets how long an idle connection is kept.
func WithIdleTimeout(d time.Duration) Option { return func(o *options) { o.idleTimeout = d } }

// New returns a client for the node at baseURL.
func New(baseURL string, opts ...Option) (*Client, error) {
	if baseURL == "" {
		return nil, errors.New("wagon: base URL is empty")
	}
	u, err := url.Parse(baseURL)
	if err != nil {
		return nil, fmt.Errorf("wagon: parsing base URL: %w", err)
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return nil, fmt.Errorf("wagon: base URL needs an http or https scheme, got %q", u.Scheme)
	}
	if u.Host == "" {
		return nil, fmt.Errorf("wagon: base URL has no host: %q", baseURL)
	}

	o := options{
		retry:       DefaultRetryPolicy(),
		poolSize:    32,
		idleTimeout: 90 * time.Second,
		timeout:     30 * time.Second,
	}
	for _, opt := range opts {
		opt(&o)
	}

	c := &Client{
		baseURL: strings.TrimRight(baseURL, "/"),
		auth:    o.auth,
		retry:   o.retry,
		headers: o.headers,
		sleep:   time.After,
	}

	if o.httpClient != nil {
		c.http = o.httpClient
		c.owns = false
	} else {
		c.http = &http.Client{
			Timeout: o.timeout,
			Transport: &http.Transport{
				Proxy: http.ProxyFromEnvironment,
				DialContext: (&net.Dialer{
					Timeout:   10 * time.Second,
					KeepAlive: 30 * time.Second,
				}).DialContext,
				// Both, deliberately. MaxIdleConns alone is a global cap and
				// leaves the per-host limit at 2, which is the default that
				// makes a pooled client behave like an unpooled one.
				MaxIdleConns:          o.poolSize,
				MaxIdleConnsPerHost:   o.poolSize,
				IdleConnTimeout:       o.idleTimeout,
				TLSHandshakeTimeout:   10 * time.Second,
				ExpectContinueTimeout: 1 * time.Second,
				ForceAttemptHTTP2:     true,
			},
		}
		c.owns = true
	}
	return c, nil
}

// Close releases idle connections. It is safe to call more than once, and
// does nothing to an *http.Client you supplied yourself.
func (c *Client) Close() error {
	if !c.owns {
		return nil
	}
	if t, ok := c.http.Transport.(*http.Transport); ok {
		t.CloseIdleConnections()
	}
	return nil
}

// Raw sends a request to any path, wrapping nothing. This is the escape
// hatch for the Elasticsearch-compatible surface -- /{index}/_search,
// /_bulk, /_cat/*, /_search/scroll and the rest -- which this client does not
// wrap, because if you are using Wagon through that surface you are probably
// using an Elasticsearch client already.
//
// The request is treated as non-idempotent unless method is GET or HEAD, so
// it is not retried. Decode into out, or pass nil to discard the body.
func (c *Client) Raw(ctx context.Context, method, path string, body any, out any) error {
	req := request{
		method:     method,
		path:       path,
		idempotent: method == http.MethodGet || method == http.MethodHead,
	}
	if body != nil {
		b, err := encodeJSON(body)
		if err != nil {
			return err
		}
		req.body = b
		req.contentType = "application/json"
	}
	return c.do(ctx, req, out)
}

package wagon

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"math/rand"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// Statuses worth trying again for a request that is safe to repeat.
func retryableStatus(s int) bool {
	switch s {
	case 429, 500, 502, 503, 504:
		return true
	}
	return false
}

// RetryPolicy says how a safe-to-repeat request is retried.
//
// Backoff is exponential with full jitter: a fleet that failed together must
// not retry together. A Retry-After header on a 429 is honoured exactly.
type RetryPolicy struct {
	// Retries is extra attempts after the first. 0 disables retrying.
	Retries int
	// Backoff is the first backoff, doubling each attempt.
	Backoff time.Duration
	// MaxBackoff is the ceiling for one backoff.
	MaxBackoff time.Duration

	// rand, when set, replaces the package source. Tests set it; nothing
	// else should.
	rand func() float64
}

// DefaultRetryPolicy is what a client gets if you do not say otherwise.
func DefaultRetryPolicy() RetryPolicy {
	return RetryPolicy{Retries: 2, Backoff: 100 * time.Millisecond, MaxBackoff: 2 * time.Second}
}

func (p RetryPolicy) sleepFor(attempt int, last error) time.Duration {
	var apiErr *APIError
	if errors.As(last, &apiErr) && apiErr.RetryAfter > 0 {
		return apiErr.RetryAfter
	}
	ceiling := float64(p.Backoff) * math.Pow(2, float64(attempt-1))
	if max := float64(p.MaxBackoff); ceiling > max {
		ceiling = max
	}
	r := rand.Float64
	if p.rand != nil {
		r = p.rand
	}
	return time.Duration(r() * ceiling)
}

// Auth carries credentials in either shape the server understands.
type Auth struct{ header string }

// APIKeyAuth sends Authorization: ApiKey <base64 of id:secret>.
func APIKeyAuth(id, secret string) Auth {
	return Auth{"ApiKey " + b64(id+":"+secret)}
}

// BasicAuth sends Authorization: Basic <base64 of username:password>.
func BasicAuth(username, password string) Auth {
	return Auth{"Basic " + b64(username+":"+password)}
}

// RawAuth sends an Authorization header value you built yourself.
func RawAuth(header string) Auth { return Auth{header} }

func b64(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }

// request is one prepared call, with its retry classification.
type request struct {
	method string
	path   string
	query  url.Values
	body   []byte
	// contentType is empty when there is no body.
	contentType string
	// idempotent says whether repeating this request is safe.
	//
	// Wagon applies every write as an event on an ordered log, there is no
	// idempotency key in the API, and a connection reset cannot tell you
	// whether the request arrived. Repeating an incr gives a number that is
	// wrong and that nothing afterwards will correct.
	idempotent bool
	timeout    time.Duration
}

func (c *Client) do(ctx context.Context, req request, out any) error {
	attempts := 1
	if req.idempotent {
		attempts += c.retry.Retries
	}

	var lastErr error
	for attempt := 0; attempt < attempts; attempt++ {
		if attempt > 0 {
			wait := c.retry.sleepFor(attempt, lastErr)
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-c.sleep(wait):
			}
		}

		body, err, retry := c.attempt(ctx, req, attempt, attempts)
		if err == nil {
			if out == nil || len(body) == 0 {
				return nil
			}
			if err := json.Unmarshal(body, out); err != nil {
				return fmt.Errorf("wagon: decoding %s %s: %w", req.method, req.path, err)
			}
			return nil
		}
		lastErr = err
		if !retry {
			return err
		}
	}
	return lastErr
}

// doRaw is do for a body that is not JSON, such as the Prometheus
// exposition text.
func (c *Client) doRaw(ctx context.Context, req request, out *[]byte) error {
	attempts := 1
	if req.idempotent {
		attempts += c.retry.Retries
	}
	var lastErr error
	for attempt := 0; attempt < attempts; attempt++ {
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-c.sleep(c.retry.sleepFor(attempt, lastErr)):
			}
		}
		body, err, retry := c.attempt(ctx, req, attempt, attempts)
		if err == nil {
			*out = body
			return nil
		}
		lastErr = err
		if !retry {
			return err
		}
	}
	return lastErr
}

func (c *Client) attempt(ctx context.Context, req request, attempt, attempts int) ([]byte, error, bool) {
	u := c.baseURL + req.path
	if len(req.query) > 0 {
		u += "?" + req.query.Encode()
	}

	var rdr io.Reader
	if req.body != nil {
		rdr = bytes.NewReader(req.body)
	}
	httpReq, err := http.NewRequestWithContext(ctx, req.method, u, rdr)
	if err != nil {
		return nil, &ConnectionError{req.method, req.path, err}, false
	}
	httpReq.Header.Set("Accept", "application/json")
	httpReq.Header.Set("User-Agent", userAgent)
	if req.contentType != "" {
		httpReq.Header.Set("Content-Type", req.contentType)
	}
	if c.auth.header != "" {
		httpReq.Header.Set("Authorization", c.auth.header)
	}
	for k, v := range c.headers {
		httpReq.Header.Set(k, v)
	}
	// Re-sending the body on a retry needs it readable again. GetBody is how
	// net/http asks for that, and without it a retried request would send an
	// empty body rather than failing visibly.
	if req.body != nil {
		b := req.body
		httpReq.GetBody = func() (io.ReadCloser, error) {
			return io.NopCloser(bytes.NewReader(b)), nil
		}
		httpReq.ContentLength = int64(len(b))
	}

	hc := c.http
	if req.timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, req.timeout)
		defer cancel()
		httpReq = httpReq.WithContext(ctx)
	}

	resp, err := hc.Do(httpReq)
	if err != nil {
		ce := &ConnectionError{req.method, req.path, err}
		// A connection failure is retried only for an idempotent request,
		// and only when it is the kind that cannot have been applied.
		return nil, ce, req.idempotent && attempt+1 < attempts && retryableTransport(err)
	}
	defer resp.Body.Close()

	text, readErr := io.ReadAll(resp.Body)
	if readErr != nil {
		ce := &ConnectionError{req.method, req.path, readErr}
		return nil, ce, req.idempotent && attempt+1 < attempts
	}

	if resp.StatusCode >= 200 && resp.StatusCode < 300 {
		return text, nil, false
	}

	apiErr := errorFromResponse(resp.StatusCode, req.method, req.path,
		string(text), parseRetryAfter(resp.Header))
	return nil, apiErr, attempt+1 < attempts && retryableStatus(resp.StatusCode)
}

// retryableTransport says whether a transport failure is worth repeating for
// a request that is safe to repeat. A context cancellation is the caller's
// decision and is never retried.
func retryableTransport(err error) bool {
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return false
	}
	var netErr net.Error
	if errors.As(err, &netErr) {
		return true
	}
	return true
}

func boolParam(v bool) string {
	return strconv.FormatBool(v)
}

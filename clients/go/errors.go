package wagon

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Every failure the server reports arrives as
// {"error": {"type": ..., "message": ...}} with the status taken from the
// server's own error-to-status table. The type is stable -- the server
// documents it as the thing clients switch on -- so it is carried through
// unchanged rather than re-derived from the status code.
//
// Go gets sentinel errors and errors.Is rather than an exception hierarchy.
// Switching on a type assertion to a concrete struct would make every
// caller name a type; a sentinel reads as errors.Is(err, wagon.ErrIndexNotFound)
// and composes with wrapping, which is how Go code expects to branch.

// APIError is returned when the server answered and the answer was an error.
// It wraps a sentinel, so errors.Is picks out the kind and a type assertion
// reaches the detail.
type APIError struct {
	// Type is the server's error.type. Switch on this, not on Status:
	// bad_request, schema, expr and query are all 400.
	Type string
	// Message is the server's error.message, or the raw body when the
	// response was not the standard envelope.
	Message string
	Status  int
	Method  string
	Path    string
	// Body is the parsed response body when it was JSON, else nil.
	Body any
	// RetryAfter is set from the Retry-After header on a 429.
	RetryAfter time.Duration

	kind error
}

func (e *APIError) Error() string {
	return fmt.Sprintf("wagon: %d %s: %s (%s %s)", e.Status, e.Type, e.Message, e.Method, e.Path)
}

// Unwrap returns the sentinel for this error's kind, so errors.Is works.
func (e *APIError) Unwrap() error { return e.kind }

// The sentinels. Match with errors.Is.
var (
	// ErrIndexNotFound: no such index. index_not_found, 404.
	ErrIndexNotFound = sentinel("index not found")
	// ErrDocNotFound: no such document in the document store. doc_not_found, 404.
	ErrDocNotFound = sentinel("document not found")
	// ErrVersionConflict: if_version did not match, or a create found a document. 409.
	ErrVersionConflict = sentinel("version conflict")
	// ErrAlreadyExists: the index already exists with a different schema. 409.
	ErrAlreadyExists = sentinel("already exists")
	// ErrNotLeader: this node is not the leader of that shard, so the write
	// was not applied -- here or anywhere. not_leader, 409.
	//
	// A 409 like ErrVersionConflict, and the opposite situation. A version
	// conflict means somebody else's write landed and yours did not, so you
	// re-read and decide again. This means no write landed at all: the
	// record was discarded by every node. Sending the same write to the
	// current leader is correct and cannot apply it twice.
	ErrNotLeader = sentinel("not the leader")
	// ErrQueryNotFound: no such stored query. query_not_found, 404.
	ErrQueryNotFound = sentinel("stored query not found")
	// ErrBadRequest: the request itself is wrong. 400, including schema, expr and query.
	ErrBadRequest = sentinel("bad request")
	// ErrUnauthenticated: missing or unusable credentials. 401.
	ErrUnauthenticated = sentinel("unauthenticated")
	// ErrForbidden: authenticated and not permitted. 403.
	ErrForbidden = sentinel("forbidden")
	// ErrTooCostly: more than this server will spend on one request. 400
	// rather than 429, because the same request will fail again: ask for
	// less rather than waiting.
	ErrTooCostly = sentinel("too costly")
	// ErrTooManyRequests: rate limited. 429. See APIError.RetryAfter.
	ErrTooManyRequests = sentinel("too many requests")
	// ErrServerTimeout: the server gave up on the request. 504.
	ErrServerTimeout = sentinel("server timeout")
	// ErrServerError: the server broke. 500.
	ErrServerError = sentinel("server error")
	// ErrConnectionFailed: the request never produced an HTTP answer -- DNS,
	// connect, reset, or a deadline. Whether the server applied it is
	// unknown, which is why non-idempotent writes are not retried on it.
	ErrConnectionFailed = sentinel("connection failed")
)

type sentinelError struct{ s string }

func (e *sentinelError) Error() string { return e.s }

func sentinel(s string) error { return &sentinelError{s} }

// ConnectionError is returned when no HTTP response was produced.
type ConnectionError struct {
	Method string
	Path   string
	Err    error
}

func (e *ConnectionError) Error() string {
	return fmt.Sprintf("wagon: %v (%s %s)", e.Err, e.Method, e.Path)
}

func (e *ConnectionError) Unwrap() error { return ErrConnectionFailed }

// Cause returns the underlying transport error.
func (e *ConnectionError) Cause() error { return e.Err }

var byType = map[string]error{
	"index_not_found":  ErrIndexNotFound,
	"doc_not_found":    ErrDocNotFound,
	"version_conflict": ErrVersionConflict,
	// Both of these would otherwise fall to the status fallback, which
	// calls a 409 ErrAlreadyExists and a 404 ErrDocNotFound.
	"not_leader":        ErrNotLeader,
	"query_not_found":   ErrQueryNotFound,
	"already_exists":    ErrAlreadyExists,
	"bad_request":       ErrBadRequest,
	"schema":            ErrBadRequest,
	"expr":              ErrBadRequest,
	"query":             ErrBadRequest,
	"unauthenticated":   ErrUnauthenticated,
	"forbidden":         ErrForbidden,
	"too_costly":        ErrTooCostly,
	"too_many_requests": ErrTooManyRequests,
	"timeout":           ErrServerTimeout,
	"storage":           ErrServerError,
	"internal":          ErrServerError,
}

func fallbackType(status int) string {
	switch {
	case status == http.StatusUnauthorized:
		return "unauthenticated"
	case status == http.StatusForbidden:
		return "forbidden"
	case status == http.StatusNotFound:
		return "not_found"
	case status == http.StatusConflict:
		return "already_exists"
	case status == http.StatusTooManyRequests:
		return "too_many_requests"
	case status == http.StatusGatewayTimeout:
		return "timeout"
	case status >= 500:
		return "internal"
	default:
		return "bad_request"
	}
}

// errorFromResponse builds a typed error from any error response.
//
// A body that is not the standard envelope -- a proxy's HTML, an empty 502 --
// still has to become a typed error, so the status picks the kind and the raw
// text becomes the message.
func errorFromResponse(status int, method, path, text string, retryAfter time.Duration) *APIError {
	etype := ""
	message := strings.TrimSpace(text)
	var body any

	if err := json.Unmarshal([]byte(text), &body); err == nil {
		if m, ok := body.(map[string]any); ok {
			if env, ok := m["error"].(map[string]any); ok {
				if t, ok := env["type"].(string); ok {
					etype = t
				}
				if msg, ok := env["message"].(string); ok && msg != "" {
					message = msg
				}
			}
		}
	} else {
		body = nil
	}

	if etype == "" {
		etype = fallbackType(status)
	}
	if message == "" {
		message = fmt.Sprintf("HTTP %d", status)
	}

	kind, ok := byType[etype]
	if !ok {
		// An unknown type still has to be matchable by something, and the
		// status is the only other thing the server told us.
		kind = byType[fallbackType(status)]
	}

	return &APIError{
		Type: etype, Message: message, Status: status,
		Method: method, Path: path, Body: body,
		RetryAfter: retryAfter, kind: kind,
	}
}

// parseRetryAfter reads the header in its delay-seconds form. The HTTP-date
// form is not read: the server sends seconds, and a date would need a clock
// comparison whose answer is worse than the backoff we would use anyway.
func parseRetryAfter(h http.Header) time.Duration {
	raw := h.Get("Retry-After")
	if raw == "" {
		return 0
	}
	secs, err := strconv.ParseFloat(raw, 64)
	if err != nil || secs < 0 {
		return 0
	}
	return time.Duration(secs * float64(time.Second))
}

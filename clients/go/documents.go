package wagon

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
)

// WriteOption configures a single-document write.
type WriteOption func(*writeOpts)

type writeOpts struct {
	refresh   Refresh
	ifVersion *int64
}

// WithRefresh says when the write should become visible.
func WithRefresh(r Refresh) WriteOption {
	return func(o *writeOpts) { o.refresh = r }
}

// WithIfVersion makes the write conditional: it fails with
// ErrVersionConflict unless the document is at this version. Zero means the
// document must not exist.
func WithIfVersion(v int64) WriteOption {
	return func(o *writeOpts) { o.ifVersion = &v }
}

func collectWrite(opts []WriteOption) writeOpts {
	var o writeOpts
	for _, opt := range opts {
		opt(&o)
	}
	return o
}

// Index indexes a document.
//
// NOT retried on a connection failure. The server has no idempotency key and
// applies every write as an event on an ordered log, so a reset cannot tell
// you whether the request arrived; repeating it could index twice.
func (c *Client) Index(ctx context.Context, index string, doc any, opts ...WriteOption) (*WriteResponse, error) {
	o := collectWrite(opts)
	body, err := encodeJSON(doc)
	if err != nil {
		return nil, err
	}
	var out WriteResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_doc",
		query: writeParams(o.refresh, o.ifVersion),
		body:  body, contentType: "application/json", idempotent: false,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Update applies field-level operations to one document.
//
// upsert, when non-nil, is the document to create if none exists.
//
//	_, err := c.Update(ctx, "posts", "p1",
//		[]UpdateOp{SetField("title", "a new title")}, nil)
//
// NOT retried, for the reason Index gives: an Incr applied twice is wrong
// and nothing afterwards corrects it.
func (c *Client) Update(ctx context.Context, index, id string, ops []UpdateOp, upsert map[string]any, opts ...WriteOption) (*WriteResponse, error) {
	if len(ops) == 0 {
		return nil, errors.New("wagon: Update needs at least one operation")
	}
	o := collectWrite(opts)
	payload := map[string]any{"id": id, "ops": ops}
	if upsert != nil {
		payload["upsert"] = upsert
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return nil, err
	}
	var out WriteResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_update",
		query: writeParams(o.refresh, nil),
		body:  body, contentType: "application/json", idempotent: false,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Counters applies in-place counter operations.
//
// This is the engine's reason to exist: a like or a view costs no read, no
// merge, no reindex and no commit, and it is read live during scoring.
//
//	_, err := c.Counters(ctx, "posts", "p1", []wagon.CounterOp{wagon.Incr("likes", 1)})
//
// NOT retried. Repeating an incr gives a number that is wrong and that
// nothing afterwards will correct.
func (c *Client) Counters(ctx context.Context, index, id string, ops []CounterOp, opts ...WriteOption) (*WriteResponse, error) {
	if len(ops) == 0 {
		return nil, errors.New("wagon: Counters needs at least one operation")
	}
	o := collectWrite(opts)
	body, err := encodeJSON(map[string]any{"id": id, "ops": ops})
	if err != nil {
		return nil, err
	}
	var out WriteResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_counters",
		query: writeParams(o.refresh, nil),
		body:  body, contentType: "application/json", idempotent: false,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Delete removes a document. Idempotent: deleting an absent document is not
// an error, so this one is retried.
func (c *Client) Delete(ctx context.Context, index, id string, opts ...WriteOption) (*WriteResponse, error) {
	o := collectWrite(opts)
	var out WriteResponse
	err := c.do(ctx, request{
		method: http.MethodDelete,
		path:   "/v1/indices/" + escape(index) + "/_doc/" + escape(id),
		query:  writeParams(o.refresh, nil), idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// BulkOp is one operation in a bulk request.
//
// The native bulk body is one tagged JSON object per line --
// {"op":"index",...} -- not the Elasticsearch action/source pair. Build
// them with the BulkXxx constructors below rather than by hand, so the tag
// cannot be wrong. There is one per server-side operation; if you cannot
// find the one you want, it is the operation that is missing, not you.
type BulkOp map[string]any

// BulkIndex indexes a full document, replacing any existing one with the
// same id. The id is lifted out of the document server-side, so a field
// named by the schema's id_field is the document id.
func BulkIndex(doc map[string]any) BulkOp {
	return BulkOp{"op": "index", "doc": doc}
}

// BulkIndexIf is BulkIndex with a compare-and-set. version 0 requires
// creation.
func BulkIndexIf(doc map[string]any, version int64) BulkOp {
	return BulkOp{"op": "index", "doc": doc, "if_version": version}
}

// BulkUpdate applies field-level operations. upsert, when non-nil, is the
// document to create if none exists.
func BulkUpdate(id string, ops []UpdateOp, upsert map[string]any) BulkOp {
	op := BulkOp{"op": "update", "id": id, "ops": ops}
	if upsert != nil {
		op["upsert"] = upsert
	}
	return op
}

// BulkDelete removes a document.
func BulkDelete(id string) BulkOp {
	return BulkOp{"op": "delete", "id": id}
}

// BulkCounters applies counter operations: the hot path, applied in place
// with no reindex.
func BulkCounters(id string, ops []CounterOp) BulkOp {
	return BulkOp{"op": "counters", "id": id, "ops": ops}
}

// BulkDeleteByQuery removes every document the query matches. Used for
// retention: one line here replaces a search-then-delete loop that races
// against concurrent writes.
func BulkDeleteByQuery(query Query) BulkOp {
	return BulkOp{"op": "delete_by_query", "query": query}
}

// BulkDocPut writes to the document store, outside the inverted index: a
// body you want to read back by id without paying to index it.
//
// The payload key is "value", not "doc". BulkIndex is the one that takes a
// "doc", and sending that key here is a per-line failure in a response that
// still returns HTTP 200.
func BulkDocPut(id string, value any) BulkOp {
	return BulkOp{"op": "doc_put", "id": id, "value": value}
}

// BulkDocPutIf is BulkDocPut with a compare-and-set. version 0 requires
// creation.
func BulkDocPutIf(id string, value any, version int64) BulkOp {
	return BulkOp{"op": "doc_put", "id": id, "value": value, "if_version": version}
}

// BulkDocDelete removes a document-store record.
func BulkDocDelete(id string) BulkOp {
	return BulkOp{"op": "doc_delete", "id": id}
}

// Bulk sends many operations in one request, as newline-delimited JSON.
//
// NOT retried, for the reason Index gives: the operations that applied
// before a reset are applied.
func (c *Client) Bulk(ctx context.Context, index string, ops []BulkOp, opts ...WriteOption) (*BulkResponse, error) {
	if len(ops) == 0 {
		return nil, errors.New("wagon: Bulk needs at least one operation")
	}
	o := collectWrite(opts)

	// One line per operation. json.Encoder writes the newline itself.
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	for _, op := range ops {
		if err := enc.Encode(op); err != nil {
			return nil, err
		}
	}

	var out BulkResponse
	err := c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_bulk",
		query: writeParams(o.refresh, nil),
		body:  buf.Bytes(), contentType: "application/x-ndjson", idempotent: false,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Get reads a document from the document store.
func (c *Client) Get(ctx context.Context, index, id string) (*GetDocResponse, error) {
	var out GetDocResponse
	err := c.do(ctx, request{
		method:     http.MethodGet,
		path:       "/v1/indices/" + escape(index) + "/_doc/" + escape(id),
		idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Mget reads many documents in one request.
func (c *Client) Mget(ctx context.Context, index string, ids []string) (*MgetResponse, error) {
	if len(ids) == 0 {
		return nil, errors.New("wagon: Mget needs at least one id")
	}
	body, err := encodeJSON(map[string]any{"ids": ids})
	if err != nil {
		return nil, err
	}
	var out MgetResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_mget",
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

package wagon

import (
	"context"
	"net/http"
	"net/url"
	"strconv"
)

// writeParams builds the query string shared by the write routes.
func writeParams(refresh Refresh, ifVersion *int64) url.Values {
	v := url.Values{}
	if refresh != RefreshNone {
		v.Set("refresh", string(refresh))
	}
	if ifVersion != nil {
		v.Set("if_version", strconv.FormatInt(*ifVersion, 10))
	}
	return v
}

// ListIndices returns the name of every index on the node.
//
// Names, not objects: the route answers {"indices": ["books", ...]}. This
// returned []IndexInfo until a Java client was written against the same
// route and found that nothing here ever called it; a list of objects
// cannot decode a list of strings, so it had never worked. Call GetIndex
// for a schema and its stats.
func (c *Client) ListIndices(ctx context.Context) ([]string, error) {
	var out struct {
		Indices []string `json:"indices"`
	}
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/indices", idempotent: true,
	}, &out)
	return out.Indices, err
}

// CreateIndex creates an index from a schema.
//
// Idempotent: creating an index that already exists with the same schema
// succeeds, and with a different one fails with ErrAlreadyExists.
func (c *Client) CreateIndex(ctx context.Context, index string, schema IndexSchema) (*Acknowledged, error) {
	schema.Name = index
	body, err := encodeJSON(schema)
	if err != nil {
		return nil, err
	}
	var out Acknowledged
	err = c.do(ctx, request{
		method: http.MethodPut, path: "/v1/indices/" + escape(index),
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// GetIndex returns an index's schema and stats.
func (c *Client) GetIndex(ctx context.Context, index string) (*IndexInfo, error) {
	var out IndexInfo
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/indices/" + escape(index), idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// DeleteIndex removes an index and everything in it.
func (c *Client) DeleteIndex(ctx context.Context, index string) (*Acknowledged, error) {
	var out Acknowledged
	err := c.do(ctx, request{
		method: http.MethodDelete, path: "/v1/indices/" + escape(index), idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// PutSchema adopts a new shard placement for an existing index.
func (c *Client) PutSchema(ctx context.Context, index string, schema IndexSchema) (*Acknowledged, error) {
	schema.Name = index
	body, err := encodeJSON(schema)
	if err != nil {
		return nil, err
	}
	var out Acknowledged
	err = c.do(ctx, request{
		method: http.MethodPut, path: "/v1/indices/" + escape(index) + "/_schema",
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Refresh commits now rather than at the next scheduled commit.
func (c *Client) Refresh(ctx context.Context, index string) error {
	return c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_refresh",
		idempotent: true,
	}, nil)
}

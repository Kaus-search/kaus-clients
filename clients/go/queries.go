package wagon

import (
	"context"
	"net/http"
	"net/url"
)

// NamedQuery is a registered query template. The template holds the query,
// the ranking expression, the collapse and the sort, so a ranking change
// ships by re-registering the template rather than by releasing every client.
type NamedQuery = map[string]any

// ListNamedQueries returns every registered template.
func (c *Client) ListNamedQueries(ctx context.Context) ([]NamedQuery, error) {
	var out []NamedQuery
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/q", idempotent: true,
	}, &out)
	return out, err
}

// PutNamedQuery registers a template under a name.
func (c *Client) PutNamedQuery(ctx context.Context, name string, query NamedQuery) error {
	payload := map[string]any{}
	for k, v := range query {
		payload[k] = v
	}
	payload["name"] = name
	body, err := encodeJSON(payload)
	if err != nil {
		return err
	}
	return c.do(ctx, request{
		method: http.MethodPut, path: "/v1/q/" + escape(name),
		body: body, contentType: "application/json", idempotent: true,
	}, nil)
}

// RunNamedQuery runs a template with parameters.
func (c *Client) RunNamedQuery(ctx context.Context, name string, params map[string]string) (*SearchResponse, error) {
	q := url.Values{}
	for k, v := range params {
		q.Set(k, v)
	}
	var out SearchResponse
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/q/" + escape(name),
		query: q, idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// DeleteNamedQuery removes a template.
func (c *Client) DeleteNamedQuery(ctx context.Context, name string) error {
	return c.do(ctx, request{
		method: http.MethodDelete, path: "/v1/q/" + escape(name), idempotent: true,
	}, nil)
}

package wagon

import (
	"context"
	"net/http"
	"net/url"
	"time"
)

// SearchOption configures one search.
type SearchOption func(*searchOpts)

type searchOpts struct {
	routing                   string
	searchType                string
	allowPartialSearchResults *bool
	timeout                   time.Duration
}

// WithRouting sends the search to the shard holding this routing value.
func WithRouting(r string) SearchOption {
	return func(o *searchOpts) { o.routing = r }
}

// WithSearchType picks the search type.
func WithSearchType(t string) SearchOption {
	return func(o *searchOpts) { o.searchType = t }
}

// WithAllowPartialSearchResults says whether a shard failure should return
// what the other shards found rather than failing the search.
func WithAllowPartialSearchResults(allow bool) SearchOption {
	return func(o *searchOpts) { o.allowPartialSearchResults = &allow }
}

// WithSearchTimeout sets a deadline for this search alone.
func WithSearchTimeout(d time.Duration) SearchOption {
	return func(o *searchOpts) { o.timeout = d }
}

// Search runs a query.
//
//	res, err := c.Search(ctx, "posts", wagon.SearchRequest{
//		Query: wagon.Query{"match": map[string]any{"title": "hobbit"}},
//		Size:  wagon.Ptr(10),
//	})
func (c *Client) Search(ctx context.Context, index string, req SearchRequest, opts ...SearchOption) (*SearchResponse, error) {
	var o searchOpts
	for _, opt := range opts {
		opt(&o)
	}

	req.Index = index
	body, err := encodeJSON(req)
	if err != nil {
		return nil, err
	}

	q := url.Values{}
	if o.routing != "" {
		q.Set("routing", o.routing)
	}
	if o.searchType != "" {
		q.Set("search_type", o.searchType)
	}
	if o.allowPartialSearchResults != nil {
		q.Set("allow_partial_search_results", boolParam(*o.allowPartialSearchResults))
	}

	var out SearchResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_search",
		query: q, body: body, contentType: "application/json",
		idempotent: true, timeout: o.timeout,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Count returns how many documents match, without fetching any.
// A nil query counts everything.
func (c *Client) Count(ctx context.Context, index string, query Query) (*CountResponse, error) {
	payload := map[string]any{}
	if query != nil {
		payload["query"] = query
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return nil, err
	}
	var out CountResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_count",
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Analyze shows how text is tokenised. Pass field or analyzer, or neither.
func (c *Client) Analyze(ctx context.Context, index, text, field, analyzer string) (*AnalyzeResponse, error) {
	payload := map[string]any{"text": text}
	if field != "" {
		payload["field"] = field
	}
	if analyzer != "" {
		payload["analyzer"] = analyzer
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return nil, err
	}
	var out AnalyzeResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_analyze",
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Explain says why one document scored what it did. params feeds the
// ranking expression, as it would in a search.
func (c *Client) Explain(ctx context.Context, index, id string, query Query, params map[string]any) (*ExplainResponse, error) {
	payload := map[string]any{"id": id}
	if query != nil {
		payload["query"] = query
	}
	if params != nil {
		payload["params"] = params
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return nil, err
	}
	var out ExplainResponse
	err = c.do(ctx, request{
		method: http.MethodPost, path: "/v1/indices/" + escape(index) + "/_explain",
		body: body, contentType: "application/json", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

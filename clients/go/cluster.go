package wagon

import (
	"context"
	"net/http"
)

// RoleResponse says whether this node accepts writes.
type RoleResponse struct {
	Role string `json:"role"`
}

// GetRole returns whether this node accepts writes.
func (c *Client) GetRole(ctx context.Context) (*RoleResponse, error) {
	var out RoleResponse
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/_cluster/role", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// SetRole promotes or demotes the node without a restart.
func (c *Client) SetRole(ctx context.Context, role string) error {
	body, err := encodeJSON(map[string]any{"role": role})
	if err != nil {
		return err
	}
	return c.do(ctx, request{
		method: http.MethodPut, path: "/v1/_cluster/role",
		body: body, contentType: "application/json", idempotent: true,
	}, nil)
}

// Promote takes over shards whose leader is gone. Pass shard < 0 for every
// shard of the index.
//
// NOT retried: taking over a shard twice is not the same as taking it over
// once.
func (c *Client) Promote(ctx context.Context, index string, shard int, force bool) error {
	payload := map[string]any{"index": index, "force": force}
	if shard >= 0 {
		payload["shard"] = shard
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return err
	}
	return c.do(ctx, request{
		method: http.MethodPost, path: "/v1/_cluster/promote",
		body: body, contentType: "application/json", idempotent: false,
	}, nil)
}

// LoggingResponse is the current log filter.
type LoggingResponse struct {
	Level string `json:"level"`
}

// GetLogging returns the current log filter.
func (c *Client) GetLogging(ctx context.Context) (*LoggingResponse, error) {
	var out LoggingResponse
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/_logging", idempotent: true,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// SetLogging changes the log filter at runtime.
func (c *Client) SetLogging(ctx context.Context, level string) error {
	body, err := encodeJSON(map[string]any{"level": level})
	if err != nil {
		return err
	}
	return c.do(ctx, request{
		method: http.MethodPut, path: "/v1/_logging",
		body: body, contentType: "application/json", idempotent: true,
	}, nil)
}

// Healthz is a liveness probe. It never touches the engine, so it answers
// while the engine is busy -- which is the point of it.
func (c *Client) Healthz(ctx context.Context) error {
	return c.do(ctx, request{
		method: http.MethodGet, path: "/healthz", idempotent: true,
	}, nil)
}

// Readyz is a readiness probe.
func (c *Client) Readyz(ctx context.Context) error {
	return c.do(ctx, request{
		method: http.MethodGet, path: "/readyz", idempotent: true,
	}, nil)
}

// ClusterHealth returns the cluster view, one probe per node. Pass an empty
// index for every index.
func (c *Client) ClusterHealth(ctx context.Context, index string) (map[string]any, error) {
	path := "/_cluster/health"
	if index != "" {
		path += "/" + escape(index)
	}
	var out map[string]any
	err := c.do(ctx, request{method: http.MethodGet, path: path, idempotent: true}, &out)
	return out, err
}

// Metrics returns the Prometheus exposition text.
func (c *Client) Metrics(ctx context.Context) (string, error) {
	var raw []byte
	err := c.doRaw(ctx, request{
		method: http.MethodGet, path: "/metrics", idempotent: true,
	}, &raw)
	return string(raw), err
}

package wagon

import (
	"context"
	"net/http"
)

// Snapshot takes a local snapshot.
//
// NOT retried: a second snapshot is work, not a no-op.
func (c *Client) Snapshot(ctx context.Context) (map[string]any, error) {
	var out map[string]any
	err := c.do(ctx, request{
		method: http.MethodPost, path: "/v1/_snapshot", idempotent: false,
	}, &out)
	return out, err
}

// ListRepositories returns every registered snapshot repository.
func (c *Client) ListRepositories(ctx context.Context) (map[string]any, error) {
	var out map[string]any
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/_snapshot", idempotent: true,
	}, &out)
	return out, err
}

// PutRepository registers a snapshot repository.
func (c *Client) PutRepository(ctx context.Context, repo string, settings map[string]any) error {
	body, err := encodeJSON(settings)
	if err != nil {
		return err
	}
	return c.do(ctx, request{
		method: http.MethodPut, path: "/v1/_snapshot/" + escape(repo),
		body: body, contentType: "application/json", idempotent: true,
	}, nil)
}

// GetRepository returns one repository's settings.
func (c *Client) GetRepository(ctx context.Context, repo string) (map[string]any, error) {
	var out map[string]any
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/_snapshot/" + escape(repo), idempotent: true,
	}, &out)
	return out, err
}

// DeleteRepository removes a repository registration.
func (c *Client) DeleteRepository(ctx context.Context, repo string) error {
	return c.do(ctx, request{
		method: http.MethodDelete, path: "/v1/_snapshot/" + escape(repo), idempotent: true,
	}, nil)
}

// Backup backs up into a repository under a name.
//
// NOT retried, for the reason Snapshot gives.
func (c *Client) Backup(ctx context.Context, repo, name string) (map[string]any, error) {
	var out map[string]any
	err := c.do(ctx, request{
		method:     http.MethodPut,
		path:       "/v1/_snapshot/" + escape(repo) + "/" + escape(name),
		idempotent: false,
	}, &out)
	return out, err
}

// ListBackups returns what is in a repository.
func (c *Client) ListBackups(ctx context.Context, repo string) (map[string]any, error) {
	var out map[string]any
	err := c.do(ctx, request{
		method: http.MethodGet, path: "/v1/_snapshot/" + escape(repo) + "/_all",
		idempotent: true,
	}, &out)
	return out, err
}

// DeleteBackup removes one backup from a repository.
func (c *Client) DeleteBackup(ctx context.Context, repo, name string) error {
	return c.do(ctx, request{
		method:     http.MethodDelete,
		path:       "/v1/_snapshot/" + escape(repo) + "/" + escape(name),
		idempotent: true,
	}, nil)
}

// Restore restores from a backup. A nil indices restores everything in it.
//
// NOT retried: a restore that may have half-run is not safe to repeat
// blindly.
func (c *Client) Restore(ctx context.Context, repo, name string, indices []string) (map[string]any, error) {
	payload := map[string]any{}
	if indices != nil {
		payload["indices"] = indices
	}
	body, err := encodeJSON(payload)
	if err != nil {
		return nil, err
	}
	var out map[string]any
	err = c.do(ctx, request{
		method: http.MethodPost,
		path:   "/v1/_snapshot/" + escape(repo) + "/" + escape(name) + "/_restore",
		body:   body, contentType: "application/json", idempotent: false,
	}, &out)
	return out, err
}

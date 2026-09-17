package legacy

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const maxResponseBytes = 1 << 20

var (
	ErrUnauthorized = errors.New("legacy authentication rejected")
	ErrUnavailable  = errors.New("legacy backend unavailable")
)

type Interaction struct {
	LikeCount     int64 `json:"likeCount"`
	FavoriteCount int64 `json:"favoriteCount"`
	Liked         bool  `json:"liked"`
	Faved         bool  `json:"faved"`
}

type Client struct {
	baseURL *url.URL
	http    *http.Client
}

func NewClient(baseURL *url.URL, timeout time.Duration) *Client {
	return &Client{
		baseURL: baseURL,
		http: &http.Client{
			Timeout: timeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

func (c *Client) Authenticate(ctx context.Context, bearer string) error {
	if !validBearer(bearer) {
		return ErrUnauthorized
	}
	req, err := c.request(ctx, http.MethodGet, "/api/auth/me", bearer, nil)
	if err != nil {
		return ErrUnavailable
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return ErrUnavailable
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return ErrUnauthorized
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return ErrUnavailable
	}
	var identity struct {
		ID json.Number `json:"id"`
	}
	decoder := json.NewDecoder(io.LimitReader(resp.Body, maxResponseBytes))
	decoder.UseNumber()
	if err := decoder.Decode(&identity); err != nil || identity.ID == "" {
		return ErrUnauthorized
	}
	return nil
}

func (c *Client) BatchInteractions(ctx context.Context, bearer string, ids []string) (map[string]Interaction, error) {
	if !validBearer(bearer) {
		return nil, ErrUnauthorized
	}
	body, err := json.Marshal(struct {
		IDs []string `json:"ids"`
	}{IDs: ids})
	if err != nil {
		return nil, ErrUnavailable
	}
	req, err := c.request(ctx, http.MethodPost, "/api/counter/knowpost/batch", bearer, bytes.NewReader(body))
	if err != nil {
		return nil, ErrUnavailable
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, ErrUnavailable
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return nil, ErrUnauthorized
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, ErrUnavailable
	}
	var payload struct {
		Items map[string]Interaction `json:"items"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, maxResponseBytes)).Decode(&payload); err != nil || payload.Items == nil {
		return nil, ErrUnavailable
	}
	for _, id := range ids {
		if _, ok := payload.Items[id]; !ok {
			return nil, ErrUnavailable
		}
	}
	return payload.Items, nil
}

func (c *Client) Ready(ctx context.Context) error {
	req, err := c.request(ctx, http.MethodGet, "/actuator/health", "", nil)
	if err != nil {
		return ErrUnavailable
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return ErrUnavailable
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return ErrUnavailable
	}
	return nil
}

func (c *Client) request(ctx context.Context, method, path, bearer string, body io.Reader) (*http.Request, error) {
	target := c.baseURL.ResolveReference(&url.URL{Path: path})
	req, err := http.NewRequestWithContext(ctx, method, target.String(), body)
	if err != nil {
		return nil, fmt.Errorf("create legacy request: %w", err)
	}
	if bearer != "" {
		req.Header.Set("Authorization", bearer)
	}
	return req, nil
}

func validBearer(value string) bool {
	const prefix = "Bearer "
	return strings.HasPrefix(value, prefix) && strings.TrimSpace(strings.TrimPrefix(value, prefix)) != ""
}

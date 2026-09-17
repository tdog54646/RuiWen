package legacy

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"
)

func TestAuthenticateForwardsBearerAndRejectsRedirects(t *testing.T) {
	var authorization string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		authorization = r.Header.Get("Authorization")
		if r.URL.Path != "/api/auth/me" {
			t.Fatalf("path = %q", r.URL.Path)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"id": 7})
	}))
	defer upstream.Close()

	client := newTestClient(t, upstream.URL)
	if err := client.Authenticate(context.Background(), "Bearer abc.def"); err != nil {
		t.Fatalf("Authenticate() error: %v", err)
	}
	if authorization != "Bearer abc.def" {
		t.Fatalf("Authorization = %q", authorization)
	}

	redirect := httptest.NewServer(http.RedirectHandler(upstream.URL, http.StatusFound))
	defer redirect.Close()
	redirectClient := newTestClient(t, redirect.URL)
	if err := redirectClient.Authenticate(context.Background(), "Bearer abc.def"); err == nil {
		t.Fatal("Authenticate() followed redirect")
	}
}

func TestAuthenticateRejectsMissingBearerWithoutCallingUpstream(t *testing.T) {
	called := false
	upstream := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { called = true }))
	defer upstream.Close()

	err := newTestClient(t, upstream.URL).Authenticate(context.Background(), "")
	if err == nil || called {
		t.Fatalf("Authenticate() error=%v called=%v", err, called)
	}
}

func TestBatchInteractionsUsesOneRequestAndRequiresEveryItem(t *testing.T) {
	requests := 0
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests++
		if r.Header.Get("Authorization") != "Bearer token" {
			t.Fatalf("Authorization = %q", r.Header.Get("Authorization"))
		}
		var body struct {
			IDs []string `json:"ids"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		if len(body.IDs) != 2 || body.IDs[0] != "12" || body.IDs[1] != "13" {
			t.Fatalf("ids = %#v", body.IDs)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"items": map[string]any{
			"12": map[string]any{"likeCount": 3, "favoriteCount": 2, "liked": true, "faved": false},
			"13": map[string]any{"likeCount": 1, "favoriteCount": 0, "liked": false, "faved": true},
		}})
	}))
	defer upstream.Close()

	got, err := newTestClient(t, upstream.URL).BatchInteractions(context.Background(), "Bearer token", []string{"12", "13"})
	if err != nil {
		t.Fatalf("BatchInteractions() error: %v", err)
	}
	if requests != 1 || got["12"].LikeCount != 3 || !got["13"].Faved {
		t.Fatalf("requests=%d interactions=%#v", requests, got)
	}
}

func TestErrorsDoNotExposeUpstreamResponseBody(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "database password secret-value", http.StatusInternalServerError)
	}))
	defer upstream.Close()

	err := newTestClient(t, upstream.URL).Authenticate(context.Background(), "Bearer token")
	if err == nil {
		t.Fatal("Authenticate() error = nil")
	}
	if got := err.Error(); got == "" || contains(got, "secret-value") {
		t.Fatalf("error leaked upstream body: %q", got)
	}
}

func newTestClient(t *testing.T, rawURL string) *Client {
	t.Helper()
	u, err := url.Parse(rawURL)
	if err != nil {
		t.Fatal(err)
	}
	return NewClient(u, 500*time.Millisecond)
}

func contains(s, substr string) bool {
	for i := 0; i+len(substr) <= len(s); i++ {
		if s[i:i+len(substr)] == substr {
			return true
		}
	}
	return false
}

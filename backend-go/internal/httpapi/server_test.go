package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/ruiwen/ruiwen/backend-go/internal/legacy"
	"github.com/ruiwen/ruiwen/backend-go/internal/search"
)

type fakeSearch struct {
	page        search.Page
	suggestions []string
	err         error
	queries     []search.Params
}

func (f *fakeSearch) Search(_ context.Context, params search.Params) (search.Page, error) {
	f.queries = append(f.queries, params)
	return f.page, f.err
}

func (f *fakeSearch) Suggest(_ context.Context, prefix string, size int) ([]string, error) {
	return f.suggestions, f.err
}

type fakeLegacy struct {
	authErr        error
	interactions   map[string]legacy.Interaction
	interactionErr error
	readyErr       error
	bearers        []string
	batchCalls     int
}

func (f *fakeLegacy) Authenticate(_ context.Context, bearer string) error {
	f.bearers = append(f.bearers, bearer)
	return f.authErr
}

func (f *fakeLegacy) BatchInteractions(_ context.Context, bearer string, _ []string) (map[string]legacy.Interaction, error) {
	f.batchCalls++
	f.bearers = append(f.bearers, bearer)
	return f.interactions, f.interactionErr
}

func (f *fakeLegacy) Ready(context.Context) error { return f.readyErr }

type fakePinger struct{ err error }

func (f fakePinger) PingContext(context.Context) error { return f.err }

func TestSearchAuthenticatesAndOverlaysBatchInteractions(t *testing.T) {
	engine := &fakeSearch{page: search.Page{Items: []search.FeedItem{{ID: "12", Title: "Go", Tags: []string{}}}}}
	old := &fakeLegacy{interactions: map[string]legacy.Interaction{
		"12": {LikeCount: 3, FavoriteCount: 2, Liked: true},
	}}
	server := NewServer(engine, old, fakePinger{}, http.NotFoundHandler())
	req := httptest.NewRequest(http.MethodGet, "/api/search?q=go&size=1", nil)
	req.Header.Set("Authorization", "Bearer original.jwt")
	res := httptest.NewRecorder()

	server.ServeHTTP(res, req)

	if res.Code != http.StatusOK {
		t.Fatalf("status = %d body=%s", res.Code, res.Body.String())
	}
	var body struct {
		Items []search.FeedItem `json:"items"`
	}
	if err := json.Unmarshal(res.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if len(old.bearers) != 2 || old.bearers[0] != "Bearer original.jwt" || old.bearers[1] != "Bearer original.jwt" {
		t.Fatalf("bearers = %#v", old.bearers)
	}
	if old.batchCalls != 1 || len(body.Items) != 1 || body.Items[0].LikeCount != 3 || !body.Items[0].Liked {
		t.Fatalf("batchCalls=%d items=%#v", old.batchCalls, body.Items)
	}
}

func TestSearchRejectsMissingOrRejectedAuthentication(t *testing.T) {
	for _, tc := range []struct {
		name    string
		bearer  string
		authErr error
	}{
		{name: "missing bearer"},
		{name: "legacy rejected", bearer: "Bearer bad", authErr: legacy.ErrUnauthorized},
	} {
		t.Run(tc.name, func(t *testing.T) {
			engine := &fakeSearch{}
			old := &fakeLegacy{authErr: tc.authErr}
			server := NewServer(engine, old, fakePinger{}, http.NotFoundHandler())
			req := httptest.NewRequest(http.MethodGet, "/api/search?q=go", nil)
			req.Header.Set("Authorization", tc.bearer)
			res := httptest.NewRecorder()
			server.ServeHTTP(res, req)
			if res.Code != http.StatusUnauthorized || len(engine.queries) != 0 {
				t.Fatalf("status=%d queries=%d", res.Code, len(engine.queries))
			}
		})
	}
}

func TestSearchReturns503WhenInteractionBatchFails(t *testing.T) {
	engine := &fakeSearch{page: search.Page{Items: []search.FeedItem{{ID: "12", Tags: []string{}}}}}
	old := &fakeLegacy{interactionErr: legacy.ErrUnavailable}
	server := NewServer(engine, old, fakePinger{}, http.NotFoundHandler())
	req := httptest.NewRequest(http.MethodGet, "/api/search?q=go", nil)
	req.Header.Set("Authorization", "Bearer token")
	res := httptest.NewRecorder()

	server.ServeHTTP(res, req)

	if res.Code != http.StatusServiceUnavailable {
		t.Fatalf("status = %d body=%s", res.Code, res.Body.String())
	}
}

func TestSearchValidationRejectsOversizedAndLegacyCursor(t *testing.T) {
	server := NewServer(&fakeSearch{}, &fakeLegacy{}, fakePinger{}, http.NotFoundHandler())
	for _, target := range []string{
		"/api/search?q=go&size=51",
		"/api/search?q=go&after=MTIuNSwyMDI2LTA5LTE3VDA5OjMwOjAwWiw0LDksMTIz",
	} {
		req := httptest.NewRequest(http.MethodGet, target, nil)
		req.Header.Set("Authorization", "Bearer token")
		res := httptest.NewRecorder()
		server.ServeHTTP(res, req)
		if res.Code != http.StatusBadRequest {
			t.Fatalf("%s status = %d", target, res.Code)
		}
	}
}

func TestSearchErrorsExposeMessageToExistingFrontend(t *testing.T) {
	for _, tc := range []struct {
		name   string
		target string
		bearer string
		err    error
		status int
	}{
		{name: "authentication", target: "/api/search?q=go", status: http.StatusUnauthorized},
		{name: "invalid size", target: "/api/search?q=go&size=51", bearer: "Bearer token", status: http.StatusBadRequest},
		{name: "legacy cursor", target: "/api/search?q=go&after=MTIuNSwyMDI2LTA5LTE3VDA5OjMwOjAwWiw0LDksMTIz", bearer: "Bearer token", status: http.StatusBadRequest},
		{name: "search unavailable", target: "/api/search?q=go", bearer: "Bearer token", err: errors.New("private database detail"), status: http.StatusServiceUnavailable},
		{name: "invalid suggestion", target: "/api/search/suggest?prefix=", bearer: "Bearer token", status: http.StatusBadRequest},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := NewServer(&fakeSearch{err: tc.err}, &fakeLegacy{}, fakePinger{}, http.NotFoundHandler())
			req := httptest.NewRequest(http.MethodGet, tc.target, nil)
			req.Header.Set("Authorization", tc.bearer)
			res := httptest.NewRecorder()
			server.ServeHTTP(res, req)
			if res.Code != tc.status {
				t.Fatalf("status=%d body=%s", res.Code, res.Body.String())
			}
			var body struct {
				Message string `json:"message"`
			}
			if err := json.Unmarshal(res.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if body.Message == "" || body.Message == "private database detail" {
				t.Fatalf("expected a frontend-readable public message, got %s", res.Body.String())
			}
		})
	}
}

func TestSuggestCapsSizeAndReturnsArray(t *testing.T) {
	engine := &fakeSearch{suggestions: []string{"golang"}}
	server := NewServer(engine, &fakeLegacy{}, fakePinger{}, http.NotFoundHandler())
	for _, target := range []string{"/api/search/suggest?prefix=go&size=21", "/api/search/suggest?prefix="} {
		req := httptest.NewRequest(http.MethodGet, target, nil)
		req.Header.Set("Authorization", "Bearer token")
		res := httptest.NewRecorder()
		server.ServeHTTP(res, req)
		if res.Code != http.StatusBadRequest {
			t.Fatalf("%s status=%d", target, res.Code)
		}
	}
}

func TestHealthAndReadinessHaveDifferentSemantics(t *testing.T) {
	old := &fakeLegacy{readyErr: errors.New("down")}
	server := NewServer(&fakeSearch{}, old, fakePinger{}, http.NotFoundHandler())
	health := httptest.NewRecorder()
	server.ServeHTTP(health, httptest.NewRequest(http.MethodGet, "/healthz", nil))
	if health.Code != http.StatusOK {
		t.Fatalf("health status=%d", health.Code)
	}
	ready := httptest.NewRecorder()
	server.ServeHTTP(ready, httptest.NewRequest(http.MethodGet, "/readyz", nil))
	if ready.Code != http.StatusServiceUnavailable {
		t.Fatalf("ready status=%d", ready.Code)
	}

	dbDown := NewServer(&fakeSearch{}, &fakeLegacy{}, fakePinger{err: sql.ErrConnDone}, http.NotFoundHandler())
	ready = httptest.NewRecorder()
	dbDown.ServeHTTP(ready, httptest.NewRequest(http.MethodGet, "/readyz", nil))
	if ready.Code != http.StatusServiceUnavailable {
		t.Fatalf("db-down ready status=%d", ready.Code)
	}
}

func TestUnmigratedRouteUsesProxy(t *testing.T) {
	proxy := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Proxied", r.URL.Path)
		w.WriteHeader(http.StatusAccepted)
	})
	server := NewServer(&fakeSearch{}, &fakeLegacy{}, fakePinger{}, proxy)
	res := httptest.NewRecorder()
	server.ServeHTTP(res, httptest.NewRequest(http.MethodPost, "/api/action/like", nil))
	if res.Code != http.StatusAccepted || res.Header().Get("X-Proxied") != "/api/action/like" {
		t.Fatalf("status=%d header=%q", res.Code, res.Header().Get("X-Proxied"))
	}
}

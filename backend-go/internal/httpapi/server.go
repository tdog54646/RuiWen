package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/ruiwen/ruiwen/backend-go/internal/legacy"
	"github.com/ruiwen/ruiwen/backend-go/internal/search"
)

type SearchEngine interface {
	Search(context.Context, search.Params) (search.Page, error)
	Suggest(context.Context, string, int) ([]string, error)
}

type LegacyGateway interface {
	Authenticate(context.Context, string) error
	BatchInteractions(context.Context, string, []string) (map[string]legacy.Interaction, error)
	Ready(context.Context) error
}

type Pinger interface {
	PingContext(context.Context) error
}

type Server struct {
	search SearchEngine
	legacy LegacyGateway
	db     Pinger
	proxy  http.Handler
}

func NewServer(searchEngine SearchEngine, legacyGateway LegacyGateway, db Pinger, proxy http.Handler) http.Handler {
	server := &Server{search: searchEngine, legacy: legacyGateway, db: db, proxy: proxy}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", server.health)
	mux.HandleFunc("GET /readyz", server.readiness)
	mux.HandleFunc("GET /api/search", server.searchPosts)
	mux.HandleFunc("GET /api/search/suggest", server.suggest)
	mux.Handle("/", proxy)
	return mux
}

func (s *Server) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) readiness(w http.ResponseWriter, r *http.Request) {
	if err := s.db.PingContext(r.Context()); err != nil {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}
	if err := s.legacy.Ready(r.Context()); err != nil {
		writeError(w, http.StatusServiceUnavailable, "legacy backend unavailable")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ready"})
}

func (s *Server) searchPosts(w http.ResponseWriter, r *http.Request) {
	bearer, ok := authenticateRequest(w, r, s.legacy)
	if !ok {
		return
	}
	params, err := search.NormalizeParams(r.URL.Query().Get("q"), r.URL.Query().Get("size"), r.URL.Query().Get("tags"), r.URL.Query().Get("after"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	page, err := s.search.Search(r.Context(), params)
	if err != nil {
		writeError(w, http.StatusServiceUnavailable, "search unavailable")
		return
	}
	if len(page.Items) > 0 {
		ids := make([]string, len(page.Items))
		for i := range page.Items {
			ids[i] = page.Items[i].ID
		}
		interactions, err := s.legacy.BatchInteractions(r.Context(), bearer, ids)
		if err != nil {
			writeError(w, http.StatusServiceUnavailable, "interaction data unavailable")
			return
		}
		for i := range page.Items {
			interaction, exists := interactions[page.Items[i].ID]
			if !exists {
				writeError(w, http.StatusServiceUnavailable, "interaction data unavailable")
				return
			}
			page.Items[i].LikeCount = interaction.LikeCount
			page.Items[i].FavoriteCount = interaction.FavoriteCount
			page.Items[i].Liked = interaction.Liked
			page.Items[i].Faved = interaction.Faved
		}
	}
	writeJSON(w, http.StatusOK, page)
}

func (s *Server) suggest(w http.ResponseWriter, r *http.Request) {
	if _, ok := authenticateRequest(w, r, s.legacy); !ok {
		return
	}
	prefix := strings.TrimSpace(r.URL.Query().Get("prefix"))
	if prefix == "" || utf8.RuneCountInString(prefix) > 200 {
		writeError(w, http.StatusBadRequest, "prefix must contain between 1 and 200 characters")
		return
	}
	size := 10
	if raw := r.URL.Query().Get("size"); raw != "" {
		parsed, err := strconv.Atoi(raw)
		if err != nil || parsed < 1 || parsed > 20 {
			writeError(w, http.StatusBadRequest, "size must be between 1 and 20")
			return
		}
		size = parsed
	}
	items, err := s.search.Suggest(r.Context(), prefix, size)
	if err != nil {
		writeError(w, http.StatusServiceUnavailable, "suggestions unavailable")
		return
	}
	if items == nil {
		items = []string{}
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

func authenticateRequest(w http.ResponseWriter, r *http.Request, gateway LegacyGateway) (string, bool) {
	bearer := r.Header.Get("Authorization")
	if !strings.HasPrefix(bearer, "Bearer ") || strings.TrimSpace(strings.TrimPrefix(bearer, "Bearer ")) == "" {
		writeError(w, http.StatusUnauthorized, "authentication required")
		return "", false
	}
	if err := gateway.Authenticate(r.Context(), bearer); err != nil {
		if errors.Is(err, legacy.ErrUnauthorized) {
			writeError(w, http.StatusUnauthorized, "authentication required")
		} else {
			writeError(w, http.StatusServiceUnavailable, "authentication service unavailable")
		}
		return "", false
	}
	return bearer, true
}

func writeError(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]string{"message": message})
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

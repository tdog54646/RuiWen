# RuiWen Go API

This service owns the public search endpoints and proxies all other HTTP, SSE, and WebSocket routes to the legacy Spring service.

Required configuration:

- `MYSQL_DSN`: Go MySQL driver DSN. The process exits when it is absent.

Optional configuration:

- `LISTEN_ADDR`: listener address, default `:8080`.
- `LEGACY_BACKEND_URL`: absolute HTTP(S) URL, default `http://legacy-backend:8080`.

Endpoints:

- `GET /api/search?q=&size=&tags=&after=`: authenticated MySQL `LIKE` search.
- `GET /api/search/suggest?prefix=&size=`: authenticated public-title suggestions.
- `GET /healthz`: process liveness.
- `GET /readyz`: checks MySQL and the legacy backend.

Search forwards the request's bearer token to `/api/auth/me` and sends one authenticated batch request for the returned posts' interaction state. An authentication or interaction dependency failure is reported explicitly; it is never converted to an empty result.

Run checks from this directory:

```sh
go test -race ./...
go vet ./...
go build ./cmd/api
```

Set `TEST_MYSQL_DSN` to enable the integration test. It creates and removes only the disposable `ruiwen_go_search_test` database.

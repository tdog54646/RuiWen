package config

import "testing"

func TestLoadRequiresMySQLDSN(t *testing.T) {
	t.Setenv("MYSQL_DSN", "")
	t.Setenv("LEGACY_BACKEND_URL", "")

	if _, err := Load(); err == nil {
		t.Fatal("Load() error = nil, want missing MYSQL_DSN error")
	}
}

func TestLoadAppliesSafeDefaults(t *testing.T) {
	t.Setenv("MYSQL_DSN", "user:pass@tcp(mysql:3306)/ruiwen?parseTime=true")
	t.Setenv("LEGACY_BACKEND_URL", "")
	t.Setenv("LISTEN_ADDR", "")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() error: %v", err)
	}
	if cfg.ListenAddr != ":8080" {
		t.Fatalf("ListenAddr = %q, want :8080", cfg.ListenAddr)
	}
	if got := cfg.LegacyBackendURL.String(); got != "http://legacy-backend:8080" {
		t.Fatalf("LegacyBackendURL = %q", got)
	}
}

func TestLoadRejectsNonHTTPLegacyURL(t *testing.T) {
	t.Setenv("MYSQL_DSN", "user:pass@tcp(mysql:3306)/ruiwen")
	t.Setenv("LEGACY_BACKEND_URL", "file:///etc/passwd")

	if _, err := Load(); err == nil {
		t.Fatal("Load() error = nil, want invalid legacy URL error")
	}
}

package config

import (
	"errors"
	"net/url"
	"os"
	"strings"
)

const (
	defaultListenAddr = ":8080"
	defaultLegacyURL  = "http://legacy-backend:8080"
)

type Config struct {
	ListenAddr       string
	MySQLDSN         string
	LegacyBackendURL *url.URL
}

func Load() (Config, error) {
	dsn := strings.TrimSpace(os.Getenv("MYSQL_DSN"))
	if dsn == "" {
		return Config{}, errors.New("MYSQL_DSN is required")
	}
	listenAddr := strings.TrimSpace(os.Getenv("LISTEN_ADDR"))
	if listenAddr == "" {
		listenAddr = defaultListenAddr
	}
	legacyRaw := strings.TrimSpace(os.Getenv("LEGACY_BACKEND_URL"))
	if legacyRaw == "" {
		legacyRaw = defaultLegacyURL
	}
	legacyURL, err := url.Parse(legacyRaw)
	if err != nil || legacyURL.Host == "" || (legacyURL.Scheme != "http" && legacyURL.Scheme != "https") {
		return Config{}, errors.New("LEGACY_BACKEND_URL must be an absolute HTTP URL")
	}
	return Config{ListenAddr: listenAddr, MySQLDSN: dsn, LegacyBackendURL: legacyURL}, nil
}

package main

import (
	"context"
	"database/sql"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	_ "github.com/go-sql-driver/mysql"

	"github.com/ruiwen/ruiwen/backend-go/internal/config"
	"github.com/ruiwen/ruiwen/backend-go/internal/httpapi"
	"github.com/ruiwen/ruiwen/backend-go/internal/legacy"
	"github.com/ruiwen/ruiwen/backend-go/internal/search"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	cfg, err := config.Load()
	if err != nil {
		logger.Error("invalid configuration", "error", err)
		os.Exit(1)
	}

	db, err := sql.Open("mysql", cfg.MySQLDSN)
	if err != nil {
		logger.Error("open mysql", "error", err)
		os.Exit(1)
	}
	defer db.Close()
	db.SetConnMaxLifetime(5 * time.Minute)
	db.SetMaxOpenConns(20)
	db.SetMaxIdleConns(10)

	legacyClient := legacy.NewClient(cfg.LegacyBackendURL, 2*time.Second)
	handler := httpapi.NewServer(
		search.NewRepository(db),
		legacyClient,
		db,
		legacy.NewProxy(cfg.LegacyBackendURL),
	)
	server := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       2 * time.Minute,
		// Do not set WriteTimeout: proxied SSE responses may be long-lived.
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	logger.Info("Go API listening", "address", cfg.ListenAddr)
	if err := serveUntilSignal(ctx, server, server.ListenAndServe, 10*time.Second); err != nil {
		logger.Error("HTTP server failed", "error", err)
		os.Exit(1)
	}
}

func serveUntilSignal(
	ctx context.Context,
	server *http.Server,
	serve func() error,
	shutdownTimeout time.Duration,
) error {
	serveDone := make(chan error, 1)
	go func() {
		serveDone <- serve()
	}()

	select {
	case err := <-serveDone:
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	case <-ctx.Done():
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
	defer cancel()
	shutdownErr := server.Shutdown(shutdownCtx)
	serveErr := <-serveDone
	if shutdownErr != nil {
		return shutdownErr
	}
	if serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
		return serveErr
	}
	return nil
}

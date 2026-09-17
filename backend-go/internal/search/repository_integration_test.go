package search

import (
	"context"
	"database/sql"
	"os"
	"testing"
	"time"

	"github.com/go-sql-driver/mysql"
)

const integrationDatabase = "ruiwen_go_search_test"

func TestRepositoryAgainstMySQL(t *testing.T) {
	dsn := os.Getenv("TEST_MYSQL_DSN")
	if dsn == "" {
		t.Skip("TEST_MYSQL_DSN is not set")
	}
	db := createIntegrationDatabase(t, dsn)
	repo := NewRepository(db)
	ctx := context.Background()

	t.Run("literal wildcard escaping", func(t *testing.T) {
		page, err := repo.Search(ctx, Params{Text: "50%_!", Size: 20})
		if err != nil {
			t.Fatal(err)
		}
		assertIDs(t, page.Items, "101")
	})

	t.Run("current publication and visibility", func(t *testing.T) {
		page, err := repo.Search(ctx, Params{Text: "permission-needle", Size: 20})
		if err != nil {
			t.Fatal(err)
		}
		assertIDs(t, page.Items, "104")
	})

	t.Run("body requires current fingerprint", func(t *testing.T) {
		page, err := repo.Search(ctx, Params{Text: "body-needle", Size: 20})
		if err != nil {
			t.Fatal(err)
		}
		assertIDs(t, page.Items, "107")
		if page.Items[0].Description != "body-needle current" {
			t.Fatalf("description = %q", page.Items[0].Description)
		}
	})

	t.Run("tags use OR semantics", func(t *testing.T) {
		page, err := repo.Search(ctx, Params{Text: "tag-query", Size: 20, Tags: []string{"alpha", "beta"}})
		if err != nil {
			t.Fatal(err)
		}
		assertIDs(t, page.Items, "109", "108")
	})

	t.Run("cursor pagination is stable", func(t *testing.T) {
		first, err := repo.Search(ctx, Params{Text: "page-query", Size: 2})
		if err != nil {
			t.Fatal(err)
		}
		if !first.HasMore || first.NextAfter == nil || *first.NextAfter == "" {
			t.Fatalf("first page = %#v", first)
		}
		second, err := repo.Search(ctx, Params{Text: "page-query", Size: 2, After: *first.NextAfter})
		if err != nil {
			t.Fatal(err)
		}
		if second.HasMore {
			t.Fatalf("second.HasMore = true")
		}
		all := append(append([]FeedItem{}, first.Items...), second.Items...)
		assertIDs(t, all, "112", "111", "110")
	})

	t.Run("suggestions enforce current public state", func(t *testing.T) {
		items, err := repo.Suggest(ctx, "Sug", 10)
		if err != nil {
			t.Fatal(err)
		}
		if len(items) != 1 || items[0] != "Suggestion Public" {
			t.Fatalf("suggestions = %#v", items)
		}
	})
}

func createIntegrationDatabase(t *testing.T, dsn string) *sql.DB {
	t.Helper()
	cfg, err := mysql.ParseDSN(dsn)
	if err != nil {
		t.Fatal(err)
	}
	adminCfg := cfg.Clone()
	adminCfg.DBName = ""
	admin, err := sql.Open("mysql", adminCfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := admin.Exec("DROP DATABASE IF EXISTS " + integrationDatabase); err != nil {
		t.Fatal(err)
	}
	if _, err := admin.Exec("CREATE DATABASE " + integrationDatabase + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = admin.Close()
		cleanup, openErr := sql.Open("mysql", adminCfg.FormatDSN())
		if openErr == nil {
			_, _ = cleanup.Exec("DROP DATABASE IF EXISTS " + integrationDatabase)
			_ = cleanup.Close()
		}
	})
	cfg.DBName = integrationDatabase
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	statements := []string{
		`CREATE TABLE users (id BIGINT UNSIGNED PRIMARY KEY, nickname VARCHAR(64) NOT NULL, avatar TEXT NULL, tags_json JSON NULL)`,
		`CREATE TABLE know_posts (
			id BIGINT UNSIGNED PRIMARY KEY, title VARCHAR(256), description VARCHAR(50), tags JSON, img_urls JSON,
			content_sha256 CHAR(64), creator_id BIGINT UNSIGNED NOT NULL, is_top TINYINT(1) NOT NULL DEFAULT 0,
			visible VARCHAR(32) NOT NULL, status VARCHAR(16) NOT NULL, publish_time TIMESTAMP(3) NULL
		)`,
		`CREATE TABLE search_documents (
			post_id BIGINT UNSIGNED PRIMARY KEY, title VARCHAR(256), body MEDIUMTEXT NOT NULL,
			content_sha256 CHAR(64), updated_at TIMESTAMP(3)
		)`,
		`INSERT INTO users(id,nickname,avatar,tags_json) VALUES (1,'Tester',NULL,JSON_ARRAY('author'))`,
	}
	for _, statement := range statements {
		if _, err := db.Exec(statement); err != nil {
			t.Fatal(err)
		}
	}
	insertFixtureRows(t, db)
	return db
}

func insertFixtureRows(t *testing.T, db *sql.DB) {
	t.Helper()
	now := time.Date(2026, 9, 17, 8, 0, 0, 0, time.UTC)
	type fixture struct {
		id          uint64
		title       string
		tags        string
		visible     string
		status      string
		publishedAt time.Time
		hash        string
		body        string
		docHash     string
	}
	rows := []fixture{
		{101, "Literal 50%_!", `["literal"]`, "public", "published", now.Add(1 * time.Minute), "h101", "none", "h101"},
		{102, "Literal 50ABC", `["literal"]`, "public", "published", now, "h102", "none", "h102"},
		{103, "permission-needle private", `[]`, "private", "published", now, "h103", "", "h103"},
		{104, "permission-needle public", `[]`, "public", "published", now, "h104", "", "h104"},
		{105, "permission-needle deleted", `[]`, "public", "deleted", now, "h105", "", "h105"},
		{106, "old body", `[]`, "public", "published", now, "new-hash", "body-needle stale", "old-hash"},
		{107, "current body", `[]`, "public", "published", now, "same-hash", "<b>body-needle</b> current", "same-hash"},
		{108, "tag-query alpha", `["alpha"]`, "public", "published", now.Add(1 * time.Minute), "h108", "", "h108"},
		{109, "tag-query beta", `["beta"]`, "public", "published", now.Add(2 * time.Minute), "h109", "", "h109"},
		{110, "page-query one", `[]`, "public", "published", now.Add(3 * time.Minute), "h110", "", "h110"},
		{111, "page-query two", `[]`, "public", "published", now.Add(3 * time.Minute), "h111", "", "h111"},
		{112, "page-query three", `[]`, "public", "published", now.Add(4 * time.Minute), "h112", "", "h112"},
		{113, "Suggestion Public", `[]`, "public", "published", now, "h113", "", "h113"},
		{114, "Suggestion Private", `[]`, "private", "published", now, "h114", "", "h114"},
	}
	for _, row := range rows {
		_, err := db.Exec(`INSERT INTO know_posts
			(id,title,description,tags,img_urls,content_sha256,creator_id,visible,status,publish_time)
			VALUES (?,?,?,CAST(? AS JSON),JSON_ARRAY(),?,1,?,?,?)`,
			row.id, row.title, "description", row.tags, row.hash, row.visible, row.status, row.publishedAt)
		if err != nil {
			t.Fatalf("insert post %d: %v", row.id, err)
		}
		_, err = db.Exec(`INSERT INTO search_documents(post_id,title,body,content_sha256,updated_at) VALUES (?,?,?,?,?)`,
			row.id, row.title, row.body, row.docHash, row.publishedAt)
		if err != nil {
			t.Fatalf("insert document %d: %v", row.id, err)
		}
	}
}

func assertIDs(t *testing.T, items []FeedItem, want ...string) {
	t.Helper()
	got := make([]string, 0, len(items))
	for _, item := range items {
		got = append(got, item.ID)
	}
	if len(got) != len(want) {
		t.Fatalf("ids=%v want=%v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("ids=%v want=%v", got, want)
		}
	}
}
